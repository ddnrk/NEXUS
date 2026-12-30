
use mdns_sd::{ServiceDaemon, ServiceEvent, ServiceInfo};
use serde::Serialize;
use std::collections::{HashMap, VecDeque};
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::process::{Command, Stdio};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Duration;
use tauri::Manager;

const NEXUS_SERVICE: &str = "_nexus._tcp.local.";
const NEXUS_PORT: u16 = 47621;
const MAX_CLIPBOARD_SIZE: usize = 1_000_000;
const MAX_CLIPBOARD_QUEUE: usize = 16;

#[derive(Serialize)]
struct SystemDevice {
    name: String,
    os: String,
    status: String,
}

#[derive(Serialize)]
struct AndroidDevice {
    id: String,
    status: String,
    connection_type: String,
}

#[derive(Clone, Serialize)]
struct NexusDevice {
    id: String,
    name: String,
    hostname: String,
    addresses: String,
    port: u16,
}

#[derive(Serialize)]
struct ConnectionTestResult {
    device_name: String,
    address: String,
    response: String,
}

struct NexusState {
    devices: Arc<Mutex<HashMap<String, NexusDevice>>>,
    last_working_addrs: Arc<Mutex<HashMap<String, SocketAddr>>>,
    clipboard: Arc<Mutex<VecDeque<String>>>,
    _mdns: ServiceDaemon,
}

#[tauri::command]
fn get_system_device() -> SystemDevice {
    SystemDevice {
        name: std::env::var("COMPUTERNAME")
            .unwrap_or_else(|_| "Unknown PC".to_string()),
        os: "Windows".to_string(),
        status: "Connected".to_string(),
    }
}

#[cfg(windows)]
fn configure_hidden_window(command: &mut Command) {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    command.creation_flags(CREATE_NO_WINDOW);
}

#[cfg(not(windows))]
fn configure_hidden_window(_command: &mut Command) {}

#[tauri::command]
async fn get_android_devices() -> Result<Vec<AndroidDevice>, String> {
    tauri::async_runtime::spawn_blocking(|| {
        let mut command = Command::new("adb");
        command
            .args(["devices", "-l"])
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        configure_hidden_window(&mut command);

        let output = command
            .output()
            .map_err(|e| format!("Could not run ADB: {}", e))?;

        if !output.status.success() {
            return Err("ADB command failed".to_string());
        }

        let response = String::from_utf8_lossy(&output.stdout);

        let devices = response
            .lines()
            .skip(1)
            .filter_map(|line| {
                let parts: Vec<&str> = line.split_whitespace().collect();

                if parts.len() < 2 || parts[1] != "device" {
                    return None;
                }

                let id = parts[0].to_string();

                let connection_type = if id.contains(':') {
                    "Wireless"
                } else {
                    "USB"
                };

                Some(AndroidDevice {
                    id,
                    status: "device".to_string(),
                    connection_type: connection_type.to_string(),
                })
            })
            .collect();

        Ok(devices)
    })
    .await
    .map_err(|e| format!("ADB detection task failed: {}", e))?
}

#[tauri::command]
fn get_nexus_devices(
    state: tauri::State<'_, NexusState>,
) -> Result<Vec<NexusDevice>, String> {
    let devices = state.devices.lock().map_err(|e| e.to_string())?;
    Ok(devices.values().cloned().collect())
}
fn is_android_device(device: &NexusDevice) -> bool {
    device.name.to_ascii_uppercase().starts_with("NEXUS-ANDROID")
}

fn is_link_local_ipv6(ip: Ipv6Addr) -> bool {
    (ip.segments()[0] & 0xffc0) == 0xfe80
}

fn routed_local_ipv4_for(target: Ipv4Addr) -> Option<Ipv4Addr> {
    let socket = UdpSocket::bind("0.0.0.0:0").ok()?;
    socket.connect(SocketAddr::new(IpAddr::V4(target), 9)).ok()?;
    match socket.local_addr().ok()?.ip() {
        IpAddr::V4(local) => Some(local),
        IpAddr::V6(_) => None,
    }
}

fn same_slash24(a: Ipv4Addr, b: Ipv4Addr) -> bool {
    a.octets()[..3] == b.octets()[..3]
}

fn rank_candidate_addresses(
    addresses: &str,
    port: u16,
    preferred: Option<SocketAddr>,
) -> Vec<SocketAddr> {
    let mut parsed_ips: Vec<IpAddr> = Vec::new();

    for raw in addresses.split(',') {
        if let Ok(ip) = raw.trim().parse::<IpAddr>() {
            let usable = match ip {
                IpAddr::V4(v4) => {
                    !(v4.is_loopback() || v4.is_link_local() || v4.is_unspecified())
                }
                IpAddr::V6(v6) => {
                    !(v6.is_loopback() || v6.is_unspecified() || is_link_local_ipv6(v6))
                }
            };
            if usable && !parsed_ips.contains(&ip) {
                parsed_ips.push(ip);
            }
        }
    }

    let mut ranked: Vec<(u8, SocketAddr)> = parsed_ips
        .into_iter()
        .map(|ip| {
            let addr = SocketAddr::new(ip, port);
            let tier = match ip {
                IpAddr::V4(v4) => {
                    let on_local_subnet = routed_local_ipv4_for(v4)
                        .map(|local| same_slash24(local, v4))
                        .unwrap_or(false);
                    let is_gateway_dot1 = v4.octets()[3] == 1;

                    if v4.is_private() && on_local_subnet && !is_gateway_dot1 {
                        1
                    } else if v4.is_private() && on_local_subnet {
                        2
                    } else if v4.is_private() && !is_gateway_dot1 {
                        3
                    } else if v4.is_private() {
                        4
                    } else {
                        5
                    }
                }
                IpAddr::V6(_) => 6,
            };
            (tier, addr)
        })
        .collect();

    ranked.sort_by(|(tier_a, addr_a), (tier_b, addr_b)| {
        tier_a
            .cmp(tier_b)
            .then_with(|| addr_a.to_string().cmp(&addr_b.to_string()))
    });

    let mut ordered: Vec<SocketAddr> = Vec::new();
    if let Some(pref) = preferred {
        if ranked.iter().any(|(_, addr)| *addr == pref) {
            ordered.push(pref);
        }
    }

    for (_, addr) in ranked {
        if !ordered.contains(&addr) {
            ordered.push(addr);
        }
    }

    ordered
}

fn find_android_targets(
    state: &tauri::State<'_, NexusState>,
) -> Result<Vec<(String, String, Vec<SocketAddr>)>, String> {
    let devices = state.devices.lock().map_err(|e| e.to_string())?;
    let cached_addrs = state.last_working_addrs.lock().map_err(|e| e.to_string())?;

    let targets: Vec<(String, String, Vec<SocketAddr>)> = devices
        .values()
        .filter(|d| is_android_device(d))
        .map(|d| {
            let preferred = cached_addrs.get(&d.id).copied();
            let addrs = rank_candidate_addresses(&d.addresses, d.port, preferred);
            (d.id.clone(), d.name.clone(), addrs)
        })
        .collect();

    if targets.is_empty() {
        if devices.is_empty() {
            eprintln!(
                "NEXUS find_android_targets: no Android target found; NexusState.devices is empty (0 entries)."
            );
        } else {
            let discovered: Vec<String> = devices
                .values()
                .map(|d| {
                    format!(
                        "{{id='{}', name='{}', addresses=[{}], port={}}}",
                        d.id, d.name, d.addresses, d.port
                    )
                })
                .collect();
            eprintln!(
                "NEXUS find_android_targets: no Android target found among {} device(s): {}",
                devices.len(),
                discovered.join("; ")
            );
        }
        return Err("Android device not found on the local network".to_string());
    }

    Ok(targets)
}

async fn send_android_command(
    state: tauri::State<'_, NexusState>,
    header: Vec<u8>,
    payload: Option<Vec<u8>>,
    expected_ack: &'static str,
    action_label: &'static str,
) -> Result<ConnectionTestResult, String> {
    let targets = find_android_targets(&state)?;
    let last_working_addrs = state.last_working_addrs.clone();

    tauri::async_runtime::spawn_blocking(move || {
        const MAX_ATTEMPTS: usize = 2;
        let mut last_error: Option<String> = None;

        for (device_id, device_name, addrs) in targets {
            if addrs.is_empty() {
                last_error = Some(format!(
                    "No valid IP address found for {}",
                    device_name
                ));
                continue;
            }

            let addr_list = addrs
                .iter()
                .map(|a| a.to_string())
                .collect::<Vec<_>>()
                .join(", ");
            println!(
                "NEXUS {}: candidate addresses for {} = [{}]",
                action_label, device_name, addr_list
            );

            for attempt in 1..=MAX_ATTEMPTS {
                let mut retryable_failure = false;

                for &address in &addrs {
                    println!(
                        "NEXUS {}: attempt {}/{} connecting to {} at {}",
                        action_label, attempt, MAX_ATTEMPTS, device_name, address
                    );

                    match TcpStream::connect_timeout(&address, Duration::from_secs(2)) {
                        Ok(mut stream) => {
                            let _ = stream.set_read_timeout(Some(Duration::from_secs(3)));
                            let _ = stream.set_write_timeout(Some(Duration::from_secs(3)));

                            if let Err(e) = stream.write_all(&header) {
                                let msg = format!(
                                    "Failed writing header to {}: {}",
                                    address, e
                                );
                                eprintln!("NEXUS {}: {}", action_label, msg);
                                last_error = Some(msg);
                                retryable_failure = true;
                                continue;
                            }

                            if let Some(ref body) = payload {
                                if let Err(e) = stream.write_all(body) {
                                    let msg = format!(
                                        "Failed sending payload to {}: {}",
                                        address, e
                                    );
                                    eprintln!("NEXUS {}: {}", action_label, msg);
                                    last_error = Some(msg);
                                    retryable_failure = true;
                                    continue;
                                }
                            }

                            if let Err(e) = stream.flush() {
                                let msg = format!(
                                    "Failed flushing stream to {}: {}",
                                    address, e
                                );
                                eprintln!("NEXUS {}: {}", action_label, msg);
                                last_error = Some(msg);
                                retryable_failure = true;
                                continue;
                            }

                            let mut reader = BufReader::new(&stream);
                            let mut response = String::new();

                            match reader.read_line(&mut response) {
                                Ok(0) => {
                                    let msg = format!(
                                        "{} closed connection without {} acknowledgement",
                                        address, expected_ack
                                    );
                                    eprintln!("NEXUS {}: {}", action_label, msg);
                                    last_error = Some(msg);
                                }
                                Ok(_) => {
                                    let trimmed = response.trim().to_string();
                                    if trimmed == expected_ack {
                                        if let Ok(mut cached) = last_working_addrs.lock() {
                                            cached.insert(device_id.clone(), address);
                                        }
                                        println!(
                                            "NEXUS {}: received {} from {} ({})",
                                            action_label, trimmed, device_name, address
                                        );
                                        return Ok(ConnectionTestResult {
                                            device_name,
                                            address: address.to_string(),
                                            response: trimmed,
                                        });
                                    }
                                    let msg = format!(
                                        "Unexpected acknowledgement from {}: {}",
                                        address, trimmed
                                    );
                                    eprintln!("NEXUS {}: {}", action_label, msg);
                                    last_error = Some(msg);
                                }
                                Err(e) => {
                                    let msg = format!(
                                        "Timed out waiting for {} from {}: {}",
                                        expected_ack, address, e
                                    );
                                    eprintln!("NEXUS {}: {}", action_label, msg);
                                    last_error = Some(msg);
                                    retryable_failure = true;
                                }
                            }
                        }
                        Err(e) => {
                            let msg = format!(
                                "Android unreachable at {}: {}",
                                address, e
                            );
                            eprintln!("NEXUS {}: {}", action_label, msg);
                            if matches!(
                                e.kind(),
                                std::io::ErrorKind::TimedOut
                                    | std::io::ErrorKind::WouldBlock
                                    | std::io::ErrorKind::ConnectionReset
                            ) {
                                retryable_failure = true;
                            }
                            last_error = Some(msg);
                        }
                    }
                }

                if !retryable_failure || attempt == MAX_ATTEMPTS {
                    break;
                }

                thread::sleep(Duration::from_millis(250));
            }

            if let Ok(mut cached) = last_working_addrs.lock() {
                cached.remove(&device_id);
            }
        }

        Err(last_error.unwrap_or_else(|| "Android device is unreachable".to_string()))
    })
    .await
    .map_err(|e| format!("{} task failed: {}", action_label, e))?
}

#[tauri::command]
async fn send_clipboard_to_android(
    state: tauri::State<'_, NexusState>,
    text: String,
) -> Result<(), String> {
    let contents = text.into_bytes();

    if contents.len() > MAX_CLIPBOARD_SIZE {
        return Err("Clipboard text is too large".to_string());
    }

    let header = format!("NEXUS_CLIPBOARD {}\n", contents.len()).into_bytes();

    send_android_command(
        state,
        header,
        Some(contents),
        "NEXUS_OK",
        "clipboard",
    )
    .await
    .map(|_| ())
}

#[tauri::command]
async fn test_android_connection(
    state: tauri::State<'_, NexusState>,
) -> Result<ConnectionTestResult, String> {
    println!("NEXUS connection test: sending NEXUS_TEST to Android");

    send_android_command(
        state,
        b"NEXUS_TEST\n".to_vec(),
        None,
        "NEXUS_TEST_ACK",
        "connection test",
    )
    .await
}

fn write_tcp_reply<W: Write>(stream: &mut W, reply: &str, peer: &str) {
    if let Err(e) = stream.write_all(reply.as_bytes()).and_then(|_| stream.flush()) {
        eprintln!(
            "NEXUS TCP failed sending reply '{}' to {}: {}",
            reply.trim(),
            peer,
            e
        );
    }
}

fn handle_tcp_connection<S: Read + Write>(
    stream: &mut S,
    shared_clipboard: &Arc<Mutex<VecDeque<String>>>,
    peer: &str,
) {
    let mut reader = BufReader::new(&mut *stream);
    let mut request = String::new();

    if let Err(e) = reader.read_line(&mut request) {
        eprintln!("NEXUS TCP failed reading header from {}: {}", peer, e);
        return;
    }

    let request = request.trim();

    if request == "NEXUS_PING" {
        println!("NEXUS TCP received NEXUS_PING; replying NEXUS_PONG");
        drop(reader);
        write_tcp_reply(stream, "NEXUS_PONG\n", peer);
    } else if let Some(length_text) = request.strip_prefix("NEXUS_CLIPBOARD ") {
        let length = match length_text.parse::<usize>() {
            Ok(value) if value <= MAX_CLIPBOARD_SIZE => value,
            Ok(value) => {
                eprintln!(
                    "NEXUS clipboard rejected from {}: length {} exceeds max {}",
                    peer, value, MAX_CLIPBOARD_SIZE
                );
                drop(reader);
                write_tcp_reply(stream, "NEXUS_ERROR payload_too_large\n", peer);
                return;
            }
            Err(e) => {
                eprintln!(
                    "NEXUS clipboard rejected from {}: invalid length '{}': {}",
                    peer, length_text, e
                );
                drop(reader);
                write_tcp_reply(stream, "NEXUS_ERROR invalid_length\n", peer);
                return;
            }
        };

        let mut contents = vec![0; length];

        if let Err(e) = reader.read_exact(&mut contents) {
            eprintln!(
                "NEXUS clipboard rejected from {}: failed reading {} byte(s): {}",
                peer, length, e
            );
            drop(reader);
            write_tcp_reply(stream, "NEXUS_ERROR truncated_payload\n", peer);
            return;
        }

        drop(reader);

        let text = match String::from_utf8(contents) {
            Ok(text) => text,
            Err(e) => {
                eprintln!(
                    "NEXUS clipboard rejected from {}: invalid UTF-8 in {} byte(s): {}",
                    peer, length, e
                );
                write_tcp_reply(stream, "NEXUS_ERROR invalid_utf8\n", peer);
                return;
            }
        };

        match shared_clipboard.lock() {
            Ok(mut clipboard) => {
                if clipboard.len() >= MAX_CLIPBOARD_QUEUE {
                    clipboard.pop_front();
                }
                clipboard.push_back(text);
                println!(
                    "NEXUS clipboard received from {}: queued {} byte(s) (queue_len={})",
                    peer,
                    length,
                    clipboard.len()
                );
            }
            Err(e) => {
                eprintln!(
                    "NEXUS clipboard failed from {}: could not lock queue for {} byte(s): {}",
                    peer, length, e
                );
                write_tcp_reply(stream, "NEXUS_ERROR queue_unavailable\n", peer);
                return;
            }
        }

        write_tcp_reply(stream, "NEXUS_OK\n", peer);
    } else if !request.is_empty() {
        eprintln!("NEXUS TCP received unknown request from {}: '{}'", peer, request);
    }
}

#[tauri::command]
fn take_remote_clipboard(
    state: tauri::State<'_, NexusState>,
) -> Result<Option<String>, String> {
    let mut clipboard = state.clipboard.lock().map_err(|e| e.to_string())?;
    Ok(clipboard.pop_front())
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .plugin(tauri_plugin_opener::init())
        .plugin(tauri_plugin_clipboard_manager::init())
        .setup(|app| {
            let computer_name = std::env::var("COMPUTERNAME")
                .unwrap_or_else(|_| "NEXUS-PC".to_string());

            let safe_name: String = computer_name
                .chars()
                .filter(|c| c.is_ascii_alphanumeric() || *c == '-')
                .take(50)
                .collect();

            let safe_name = if safe_name.is_empty() {
                "nexus-pc".to_string()
            } else {
                safe_name.to_lowercase()
            };

            let instance_suffix: String = safe_name
                .chars()
                .filter(|c| c.is_ascii_alphanumeric())
                .take(8)
                .collect();

            let instance_name = format!("NEXUS-{}", instance_suffix);
            let hostname = format!("{}.local.", safe_name);

            let mdns = ServiceDaemon::new()?;

            let service = ServiceInfo::new(
                NEXUS_SERVICE,
                &instance_name,
                &hostname,
                "",
                NEXUS_PORT,
                &[("app", "NEXUS"), ("version", "0.1.0")][..],
            )?
            .enable_addr_auto();

            mdns.register(service)?;

            let receiver = mdns.browse(NEXUS_SERVICE)?;

            let shared_devices =
                Arc::new(Mutex::new(HashMap::<String, NexusDevice>::new()));

            let shared_working_addrs =
                Arc::new(Mutex::new(HashMap::<String, SocketAddr>::new()));

            let shared_clipboard = Arc::new(Mutex::new(VecDeque::<String>::new()));

            app.manage(NexusState {
                devices: shared_devices.clone(),
                last_working_addrs: shared_working_addrs.clone(),
                clipboard: shared_clipboard.clone(),
                _mdns: mdns,
            });

            let own_instance_name = instance_name.clone();

            thread::spawn(move || {
                while let Ok(event) = receiver.recv() {
                    match event {
                        ServiceEvent::ServiceResolved(info) => {
                            let id = info.fullname.clone();
                            let name = mdns_sd::instance_name_unescaped(&id);

                            if name == own_instance_name {
                                println!(
                                    "NEXUS mDNS ServiceResolved (self ignored): fullname={}",
                                    id
                                );
                                continue;
                            }

                            let raw_addresses = info
                                .get_addresses()
                                .iter()
                                .map(|addr| addr.to_string())
                                .collect::<Vec<String>>()
                                .join(", ");

                            let ranked_addresses =
                                rank_candidate_addresses(&raw_addresses, info.port, None);
                            let addresses = if ranked_addresses.is_empty() {
                                raw_addresses
                            } else {
                                ranked_addresses
                                    .into_iter()
                                    .map(|addr| addr.ip().to_string())
                                    .collect::<Vec<String>>()
                                    .join(", ")
                            };

                            let device = NexusDevice {
                                id: id.clone(),
                                name: name.clone(),
                                hostname: info.host.clone(),
                                addresses: addresses.clone(),
                                port: info.port,
                            };

                            if let Ok(mut devices) = shared_devices.lock() {
                                devices.insert(id.clone(), device);
                                println!(
                                    "NEXUS mDNS ServiceResolved: fullname={}, name={}, host={}, addresses=[{}], port={}, device_count={}",
                                    id, name, info.host, addresses, info.port, devices.len()
                                );
                            }
                        }

                        ServiceEvent::ServiceRemoved(service_type, fullname) => {
                            if let Ok(mut cached) = shared_working_addrs.lock() {
                                cached.remove(&fullname);
                            }
                            if let Ok(mut devices) = shared_devices.lock() {
                                let existed = devices.remove(&fullname).is_some();
                                println!(
                                    "NEXUS mDNS ServiceRemoved: service_type={}, fullname={}, existed={}, device_count={}",
                                    service_type, fullname, existed, devices.len()
                                );
                            }
                        }

                        _ => {}
                    }
                }
            });

            let listener = TcpListener::bind(("0.0.0.0", NEXUS_PORT))?;

            thread::spawn(move || {
                for connection in listener.incoming() {
                    if let Ok(mut stream) = connection {
                        let shared_clipboard = shared_clipboard.clone();

                        thread::spawn(move || {
                            let peer = stream
                                .peer_addr()
                                .map(|addr| addr.to_string())
                                .unwrap_or_else(|_| "unknown".to_string());
                            let _ = stream.set_read_timeout(
                                Some(Duration::from_secs(3)),
                            );
                            let _ = stream.set_write_timeout(
                                Some(Duration::from_secs(3)),
                            );

                            handle_tcp_connection(&mut stream, &shared_clipboard, &peer);
                        });
                    }
                }
            });

            println!("NEXUS network discovery started.");
            println!("NEXUS connection listener started.");
            println!("NEXUS clipboard receiver started.");

            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
    get_system_device,
    get_android_devices,
    get_nexus_devices,
    take_remote_clipboard,
    send_clipboard_to_android,
    test_android_connection
])
        
        .run(tauri::generate_context!())
        .expect("error while running tauri application");
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn filters_loopback_and_link_local_and_keeps_ipv6_fallback() {
        let ranked = rank_candidate_addresses(
            "127.0.0.1, 169.254.10.20, fe80::1%1, 2001:db8::80, 192.0.2.10",
            43838,
            None,
        );

        assert_eq!(ranked.len(), 2);
        assert_eq!(ranked[0], "192.0.2.10:43838".parse::<SocketAddr>().unwrap());
        assert_eq!(
            ranked[1],
            "[2001:db8::80]:43838".parse::<SocketAddr>().unwrap()
        );
    }

    #[test]
    fn prefers_cached_working_addr_and_non_gateway_ipv4() {
        let cached: SocketAddr = "203.0.113.10:43838".parse().unwrap();
        let ranked = rank_candidate_addresses(
            "198.51.100.1, 203.0.113.10",
            43838,
            Some(cached),
        );

        assert_eq!(ranked[0], cached);
        assert_eq!(ranked[1], "198.51.100.1:43838".parse::<SocketAddr>().unwrap());

        let ranked_without_cache =
            rank_candidate_addresses("198.51.100.1, 203.0.113.10", 43838, None);
        assert!(ranked_without_cache.contains(&cached));
    }

    #[test]
    fn ignores_stale_cached_addr_not_in_mdns_list() {
        let stale: SocketAddr = "203.0.113.10:43838".parse().unwrap();
        let ranked = rank_candidate_addresses("198.51.100.1", 43838, Some(stale));

        assert_eq!(ranked, vec!["198.51.100.1:43838".parse::<SocketAddr>().unwrap()]);
    }

    struct MockStream {
        read: std::io::Cursor<Vec<u8>>,
        written: Vec<u8>,
    }

    impl MockStream {
        fn new(bytes: Vec<u8>) -> Self {
            Self {
                read: std::io::Cursor::new(bytes),
                written: Vec::new(),
            }
        }

        fn reply_text(&self) -> String {
            String::from_utf8_lossy(&self.written).to_string()
        }
    }

    impl Read for MockStream {
        fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
            self.read.read(buf)
        }
    }

    impl Write for MockStream {
        fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
            self.written.write(buf)
        }

        fn flush(&mut self) -> std::io::Result<()> {
            Ok(())
        }
    }

    #[test]
    fn clipboard_framing_utf8_and_newlines_enqueues_and_replies_ok() {
        let queue = Arc::new(Mutex::new(VecDeque::new()));
        let text = "Hello 🌍\nLine 2\r\nLine 3";
        let mut payload = format!("NEXUS_CLIPBOARD {}\n", text.len()).into_bytes();
        payload.extend_from_slice(text.as_bytes());
        let mut stream = MockStream::new(payload);

        handle_tcp_connection(&mut stream, &queue, "127.0.0.1:12345");

        assert_eq!(stream.reply_text(), "NEXUS_OK\n");
        let queued: Vec<String> = queue.lock().unwrap().iter().cloned().collect();
        assert_eq!(queued, vec![text.to_string()]);
    }

    #[test]
    fn clipboard_queue_evicts_oldest_when_full() {
        let queue = Arc::new(Mutex::new(VecDeque::new()));

        for i in 0..(MAX_CLIPBOARD_QUEUE + 3) {
            let text = format!("item-{}", i);
            let mut payload = format!("NEXUS_CLIPBOARD {}\n", text.len()).into_bytes();
            payload.extend_from_slice(text.as_bytes());
            let mut stream = MockStream::new(payload);
            handle_tcp_connection(&mut stream, &queue, "127.0.0.1:12345");
            assert_eq!(stream.reply_text(), "NEXUS_OK\n");
        }

        let queued: Vec<String> = queue.lock().unwrap().iter().cloned().collect();
        assert_eq!(queued.len(), MAX_CLIPBOARD_QUEUE);
        assert_eq!(queued.first().map(String::as_str), Some("item-3"));
        assert_eq!(
            queued.last().map(String::as_str),
            Some(&format!("item-{}", MAX_CLIPBOARD_QUEUE + 2)[..])
        );
    }

    #[test]
    fn clipboard_rejects_invalid_and_oversized_length() {
        let queue = Arc::new(Mutex::new(VecDeque::new()));

        let mut invalid = MockStream::new(b"NEXUS_CLIPBOARD abc\nhello".to_vec());
        handle_tcp_connection(&mut invalid, &queue, "127.0.0.1:12345");
        assert_eq!(invalid.reply_text(), "NEXUS_ERROR invalid_length\n");

        let mut oversized = MockStream::new(
            format!("NEXUS_CLIPBOARD {}\n", MAX_CLIPBOARD_SIZE + 1).into_bytes(),
        );
        handle_tcp_connection(&mut oversized, &queue, "127.0.0.1:12345");
        assert_eq!(oversized.reply_text(), "NEXUS_ERROR payload_too_large\n");

        assert!(queue.lock().unwrap().is_empty());
    }

    #[test]
    fn clipboard_rejects_truncated_payload() {
        let queue = Arc::new(Mutex::new(VecDeque::new()));
        let mut stream = MockStream::new(b"NEXUS_CLIPBOARD 10\nhi".to_vec());

        handle_tcp_connection(&mut stream, &queue, "127.0.0.1:12345");

        assert_eq!(stream.reply_text(), "NEXUS_ERROR truncated_payload\n");
        assert!(queue.lock().unwrap().is_empty());
    }

    #[test]
    fn clipboard_rejects_invalid_utf8_payload() {
        let queue = Arc::new(Mutex::new(VecDeque::new()));
        let mut payload = b"NEXUS_CLIPBOARD 2\n".to_vec();
        payload.extend_from_slice(&[0xff, 0xfe]);
        let mut stream = MockStream::new(payload);

        handle_tcp_connection(&mut stream, &queue, "127.0.0.1:12345");

        assert_eq!(stream.reply_text(), "NEXUS_ERROR invalid_utf8\n");
        assert!(queue.lock().unwrap().is_empty());
    }

    #[test]
    fn ping_replies_pong_without_touching_clipboard_queue() {
        let queue = Arc::new(Mutex::new(VecDeque::new()));
        let mut stream = MockStream::new(b"NEXUS_PING\n".to_vec());

        handle_tcp_connection(&mut stream, &queue, "127.0.0.1:12345");

        assert_eq!(stream.reply_text(), "NEXUS_PONG\n");
        assert!(queue.lock().unwrap().is_empty());
    }
}
