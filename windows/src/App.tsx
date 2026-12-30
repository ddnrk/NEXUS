
import { useEffect, useRef, useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import {
  readText,
  writeText,
} from "@tauri-apps/plugin-clipboard-manager";
import "./App.css";

const navigation = [
  { icon: "◈", name: "Overview" },
  { icon: "▣", name: "Devices" },
  { icon: "⇄", name: "File Transfer" },
  { icon: "▤", name: "Clipboard" },
  { icon: "◉", name: "Notifications" },
];
const devices = [
  {
    name: "Windows PC",
    type: "Primary Computer",
    icon: "▣",
    status: "This device",
    color: "purple",
  },
  {
    name: "Android Phone",
    type: "Android Phone",
    icon: "▯",
    status: "Not connected",
    color: "blue",
  },
  {
    name: "Secondary Laptop",
    type: "Laptop",
    icon: "▣",
    status: "Not connected",
    color: "orange",
  },
  {
    name: "Smartwatch",
    type: "Smartwatch",
    icon: "◷",
    status: "Not connected",
    color: "green",
  },
  {
    name: "Tablet",
    type: "Tablet",
    icon: "▯",
    status: "Not connected",
    color: "pink",
  },
];




function App() {
  const [activePage, setActivePage] = useState("Overview");
  const [clipboardText, setClipboardText] = useState("");
  const [clipboardStatus, setClipboardStatus] = useState("");
  const [clipboardMonitoring, setClipboardMonitoring] = useState(true);
const lastObservedClipboard = useRef<string | null>(null);
const ignoreNextClipboardText = useRef<string | null>(null);
const isApplyingRemoteClipboard = useRef(false);
const isReceivingRemoteClipboard = useRef(false);
const isCheckingClipboard = useRef(false);
const remoteClipboardVersion = useRef(0);
const pendingRemoteClipboard = useRef<string | null>(null);
const failedClipboardSend = useRef<{
  text: string;
  nextRetryAt: number;
} | null>(null);

  const [androidDevices, setAndroidDevices] = useState<
    { id: string; status: string; connection_type: string }[]
  >([]);

  const [systemDevice, setSystemDevice] = useState<{
    name: string;
    os: string;
    status: string;
  } | null>(null);

  const [nexusDevices, setNexusDevices] = useState<
    {
      id: string;
      name: string;
      hostname: string;
      addresses: string;
      port: number;
    }[]
  >([]);
  const [connectionTestStatus, setConnectionTestStatus] = useState("");
  const [isTestingConnection, setIsTestingConnection] = useState(false);
  const [adbRefreshStatus, setAdbRefreshStatus] = useState("");
  const [isRefreshingAdb, setIsRefreshingAdb] = useState(false);
  const [androidConnection, setAndroidConnection] = useState({
    deviceName: "",
    address: "",
    connected: false,
  });

  const inFlightConnectionCheck = useRef<Promise<{
    device_name: string;
    address: string;
    response: string;
  }> | null>(null);
  const inFlightAdbRefresh = useRef<Promise<
    { id: string; status: string; connection_type: string }[]
  > | null>(null);


  // Detect connected NEXUS devices on the local network.
  useEffect(() => {
    const detectDevices = () => {
      invoke<
        {
          id: string;
          name: string;
          hostname: string;
          addresses: string;
          port: number;
        }[]
      >("get_nexus_devices")
        .then((foundDevices) => {
          console.log("NEXUS devices detected:", foundDevices);
          setNexusDevices(foundDevices);
        })
        .catch((error) =>
          console.error("NEXUS discovery failed:", error)
        );

      invoke<{
        name: string;
        os: string;
        status: string;
      }>("get_system_device")
        .then((device) => setSystemDevice(device))
        .catch((error) =>
          console.error("Device detection failed:", error)
        );
    };

    detectDevices();

    const interval = setInterval(detectDevices, 3000);

    return () => clearInterval(interval);
  }, []);
      

  // Automatically verify Android connectivity every 5 seconds.
  useEffect(() => {
    let active = true;

    const checkConnection = async () => {
      if (!active) return;

      try {
        await verifyAndroidConnection();
      } catch (error) {
        console.log("Android connection check failed:", error);
      }
    };

    checkConnection();

    const interval = setInterval(checkConnection, 5000);

    return () => {
      active = false;
      clearInterval(interval);
    };
  }, []);



// Receive clipboard text sent from Android.
useEffect(() => {
  let active = true;

  const receiveClipboard = async () => {
    if (isReceivingRemoteClipboard.current) {
      return;
    }

    isReceivingRemoteClipboard.current = true;

    try {
      try {
        if (pendingRemoteClipboard.current === null) {
          const remoteText = await invoke<string | null>(
            "take_remote_clipboard"
          );

          if (remoteText !== null) {
            pendingRemoteClipboard.current = remoteText;
          }
        }
      } catch (error) {
        console.error("Remote clipboard poll failed:", error);
      }

      if (!active || pendingRemoteClipboard.current === null) {
        return;
      }

      const textToApply = pendingRemoteClipboard.current;
      const previousLastObserved = lastObservedClipboard.current;
      const previousIgnoreNext = ignoreNextClipboardText.current;

      isApplyingRemoteClipboard.current = true;
      ignoreNextClipboardText.current = textToApply;
      lastObservedClipboard.current = textToApply;

      try {
        await writeText(textToApply);
        pendingRemoteClipboard.current = null;
        failedClipboardSend.current = null;
        remoteClipboardVersion.current += 1;

        if (active) {
          setClipboardText(textToApply);
          setClipboardStatus("Received clipboard from Android.");
        }
      } catch (error) {
        lastObservedClipboard.current = previousLastObserved;
        ignoreNextClipboardText.current = previousIgnoreNext;
        console.error("Remote clipboard apply failed (will retry):", error);

        if (active) {
          setClipboardStatus(
            `Failed to apply clipboard from Android (retrying): ${String(error)}`
          );
        }
      } finally {
        isApplyingRemoteClipboard.current = false;
      }
    } finally {
      isReceivingRemoteClipboard.current = false;
    }
  };

  const interval = setInterval(receiveClipboard, 500);
  receiveClipboard();

  return () => {
    active = false;
    clearInterval(interval);
  };
}, []);
// Monitor Windows clipboard and send changes to Android.
useEffect(() => {
  if (!clipboardMonitoring) return;

  let active = true;
  let initialized = false;

  const tryReadClipboardText = async (): Promise<string | null> => {
    try {
      const text = await readText();
      return text.length > 0 ? text : null;
    } catch {
      // Clipboard may be empty or contain non-text content (e.g., images/files).
      return null;
    }
  };

  const checkClipboard = async () => {
    if (
      !active ||
      !initialized ||
      isApplyingRemoteClipboard.current ||
      isCheckingClipboard.current
    ) {
      return;
    }

    isCheckingClipboard.current = true;

    try {
      const currentText = await tryReadClipboardText();

      if (!active || isApplyingRemoteClipboard.current) {
        return;
      }

      if (currentText === null) {
        lastObservedClipboard.current = null;
        failedClipboardSend.current = null;
        return;
      }

      if (currentText === lastObservedClipboard.current) {
        failedClipboardSend.current = null;
        return;
      }

      if (currentText === ignoreNextClipboardText.current) {
        ignoreNextClipboardText.current = null;
        lastObservedClipboard.current = currentText;
        failedClipboardSend.current = null;
        return;
      }

      const failed = failedClipboardSend.current;
      const isRetry = failed !== null && failed.text === currentText;
      if (isRetry && Date.now() < failed.nextRetryAt) {
        return;
      }

      const remoteVersionBeforeSend = remoteClipboardVersion.current;

      ignoreNextClipboardText.current = null;
      setClipboardText(currentText);
      setClipboardStatus(
        isRetry
          ? "Retrying clipboard sync to Android..."
          : "Sending clipboard to Android..."
      );

      try {
        await invoke("send_clipboard_to_android", {
          text: currentText,
        });

        if (failedClipboardSend.current?.text === currentText) {
          failedClipboardSend.current = null;
        }

        if (remoteClipboardVersion.current === remoteVersionBeforeSend) {
          lastObservedClipboard.current = currentText;

          if (active) {
            setClipboardStatus("Clipboard synced to Android.");
          }
        }
      } catch (error) {
        console.error("Clipboard sync failed (will retry):", error);

        if (remoteClipboardVersion.current === remoteVersionBeforeSend) {
          failedClipboardSend.current = {
            text: currentText,
            nextRetryAt: Date.now() + 3000,
          };

          if (active) {
            setClipboardStatus(
              `Clipboard sync failed (retrying): ${String(error)}`
            );
          }
        }
      }
    } finally {
      isCheckingClipboard.current = false;
    }
  };

  const initialize = async () => {
    const remoteVersionBeforeInit = remoteClipboardVersion.current;
    const currentText = await tryReadClipboardText();

    if (active && remoteClipboardVersion.current === remoteVersionBeforeInit) {
      lastObservedClipboard.current = currentText;
    }

    initialized = true;
  };

  initialize();

  const interval = setInterval(checkClipboard, 1000);

  return () => {
    active = false;
    clearInterval(interval);
  };
}, [clipboardMonitoring]);

  
  const isAndroidMdnsName = (name: string) =>
    name.toUpperCase().startsWith("NEXUS-ANDROID");

  const androidMdnsDevice = nexusDevices.find((device) =>
    isAndroidMdnsName(device.name)
  );

  const isAndroidTcpConnected =
    Boolean(androidMdnsDevice) &&
    androidConnection.connected &&
    androidConnection.deviceName === androidMdnsDevice?.name;

  const otherNexusPeers = nexusDevices.filter(
    (device) => !isAndroidMdnsName(device.name)
  );

  const displayedDevices = [
    ...devices.map((device, index) => {
      if (index === 0) {
        return {
          ...device,
          name: systemDevice ? systemDevice.name : device.name,
          isConnected: true,
          footer: "● Current device",
        };
      }

      if (device.name === "Android Phone") {
        const hasUsbAdb = androidDevices.some(
          (adb) => adb.connection_type === "USB"
        );
        const hasWirelessAdb = androidDevices.some(
          (adb) => adb.connection_type === "Wireless"
        );
        const hasAdb = androidDevices.length > 0;

        const methods: string[] = [];
        if (hasUsbAdb) methods.push("USB (ADB)");
        if (hasWirelessAdb) methods.push("Wireless (ADB)");
        if (isAndroidTcpConnected) {
          methods.push(`Wi-Fi (${androidConnection.address})`);
        } else if (androidMdnsDevice) {
          methods.push(`Wi-Fi (mDNS port ${androidMdnsDevice.port})`);
        }

        const status = isAndroidTcpConnected
          ? "Connected"
          : hasAdb
            ? "ADB Only"
            : androidMdnsDevice
              ? "Discovered"
              : "Not connected";

        const footer = isAndroidTcpConnected
          ? hasUsbAdb
            ? "● Connected via USB & Wi-Fi"
            : "● Connected via Wi-Fi (NEXUS)"
          : androidMdnsDevice && hasAdb
            ? "○ ADB active · Wi-Fi TCP unverified"
            : androidMdnsDevice
              ? "○ mDNS discovered · TCP unverified"
              : hasAdb
                ? `○ ADB (${androidDevices[0].id}) · NEXUS Wi-Fi inactive`
                : "○ Not connected";

        return {
          ...device,
          type:
            methods.length > 0
              ? `Android Phone • ${methods.join(" + ")}`
              : device.type,
          status,
          color: isAndroidTcpConnected ? "green" : "blue",
          isConnected: isAndroidTcpConnected,
          footer,
        };
      }

      return {
        ...device,
        isConnected: false,
        footer: "○ Not paired",
      };
    }),

    ...otherNexusPeers.map((device) => ({
      name: device.name,
      type: `NEXUS mDNS • ${device.hostname}:${device.port}`,
      icon: "▣",
      status: "Discovered",
      color: "blue",
      isConnected: false,
      footer: "○ Discovered via mDNS",
    })),
  ];

  const connectedDevicesCount = displayedDevices.filter(
    (device) => device.isConnected
  ).length;

  async function verifyAndroidConnection() {
    if (inFlightConnectionCheck.current) {
      return inFlightConnectionCheck.current;
    }

    const checkPromise = (async () => {
      try {
        const result = await invoke<{
          device_name: string;
          address: string;
          response: string;
        }>("test_android_connection");

        setAndroidConnection({
          deviceName: result.device_name,
          address: result.address,
          connected: true,
        });

        return result;
      } catch (error) {
        setAndroidConnection((previous) => ({
          ...previous,
          connected: false,
        }));

        throw error;
      } finally {
        inFlightConnectionCheck.current = null;
      }
    })();

    inFlightConnectionCheck.current = checkPromise;
    return checkPromise;
  }

  async function refreshAdbDevices() {
    if (inFlightAdbRefresh.current) {
      return inFlightAdbRefresh.current;
    }

    setIsRefreshingAdb(true);
    setAdbRefreshStatus("Checking ADB devices...");

    const refreshPromise = (async () => {
      try {
        const foundDevices = await invoke<
          { id: string; status: string; connection_type: string }[]
        >("get_android_devices");

        console.log("ADB devices detected:", foundDevices);
        setAndroidDevices(foundDevices);
        setAdbRefreshStatus(
          foundDevices.length === 0
            ? "No ADB devices detected."
            : foundDevices.length === 1
              ? `Found 1 ADB device (${foundDevices[0].id}).`
              : `Found ${foundDevices.length} ADB devices.`
        );

        return foundDevices;
      } catch (error) {
        console.error("Android detection failed:", error);
        setAdbRefreshStatus(`ADB check failed: ${String(error)}`);
        throw error;
      } finally {
        inFlightAdbRefresh.current = null;
        setIsRefreshingAdb(false);
      }
    })();

    inFlightAdbRefresh.current = refreshPromise;
    return refreshPromise;
  }

  async function runConnectionTest() {
    setIsTestingConnection(true);
    setConnectionTestStatus("Sending NEXUS_TEST to Android...");
    console.log("Sending NEXUS_TEST to Android...");

    try {
      const result = await verifyAndroidConnection();

      console.log("NEXUS_TEST succeeded:", result);
      setConnectionTestStatus(
        `${result.response} received from ${result.device_name} (${result.address})`
      );
    } catch (error) {
      console.error("NEXUS_TEST failed:", error);
      setConnectionTestStatus(`Test failed: ${String(error)}`);
    } finally {
      setIsTestingConnection(false);
    }
  }

  async function readClipboard() {
    try {
      const text = await readText();
      setClipboardText(text || "");
      setClipboardStatus("Clipboard loaded successfully.");
    } catch (error) {
      console.error("Clipboard read failed:", error);
      setClipboardStatus("Could not read clipboard.");
    }
  }

  async function copyToClipboard() {
    try {
      await writeText(clipboardText);
      setClipboardStatus("Text copied successfully!");
    } catch (error) {
      console.error("Clipboard write failed:", error);
      setClipboardStatus("Could not write to clipboard.");
    }
  }

  return (
    <div className="app-shell">
      <aside className="sidebar">
        <div className="brand">
          <div className="brand-icon">N</div>
          <div>
            <h2>NEXUS</h2>
            <span>DEVICE ECOSYSTEM</span>
          </div>
        </div>

        <div className="nav-section">
          <p className="section-label">WORKSPACE</p>

          {navigation.map((item) => (
            <button
              key={item.name}
              className={`nav-item ${
                activePage === item.name ? "active" : ""
              }`}
              onClick={() => setActivePage(item.name)}
            >
              <span className="nav-icon">{item.icon}</span>
              {item.name}
            </button>
          ))}
        </div>

        <div className="sidebar-bottom">
          <button
            className={`nav-item ${
              activePage === "Settings" ? "active" : ""
            }`}
            onClick={() => setActivePage("Settings")}
          >
            <span className="nav-icon">⚙</span>
            Settings
          </button>

          <div className="profile">
            <div className="profile-avatar">N</div>
            <div>
              <strong>NEXUS User</strong>
              <span>Local workspace</span>
            </div>
          </div>
        </div>
      </aside>

      <main className="main-content">
        <header className="topbar">
          <div className="breadcrumb">
            Workspace <span>/</span> {activePage}
          </div>

          <div className="topbar-right">
            <div className="system-status">
              <span className="status-dot"></span>
              Desktop ready
            </div>
            <div className="topbar-avatar">N</div>
          </div>
        </header>

        <div className="page-content">
          {activePage === "Overview" ? (
            <>
              <section className="welcome">
                <div>
                  <p className="eyebrow">YOUR CONNECTED WORLD</p>
                  <h1>
                    Everything, <span>connected.</span>
                  </h1>
                  <p className="welcome-description">
                    One ecosystem. All your devices. Seamlessly connected.
                  </p>
                </div>

                <button
                  className="add-device-button"
                  onClick={() => setActivePage("Devices")}
                >
                  + Add device
                </button>
              </section>

              <section className="stats-grid">
                <div className="stat-card">
                  <span className="stat-icon">◈</span>
                  <p>Registered devices</p>
                  <h2>{displayedDevices.length}</h2>
                  <span className="stat-caption">
                    Devices in your ecosystem
                  </span>
                </div>

                <div className="stat-card">
                  <span className="stat-icon">⌘</span>
                  <p>Connected devices</p>
                  <h2>{connectedDevicesCount}</h2>
                  <span className="stat-caption">
                    {connectedDevicesCount <= 1
                      ? "Current computer"
                      : `${connectedDevicesCount - 1} additional device(s) connected`}
                  </span>
                </div>

                <div className="stat-card">
                  <span className="stat-icon">⇄</span>
                  <p>Active transfers</p>
                  <h2>0</h2>
                  <span className="stat-caption">
                    No transfers running
                  </span>
                </div>
              </section>

              <section className="devices-section">
                <div className="section-heading">
                  <div>
                    <h2>Your devices</h2>
                    <p>Manage your personal device ecosystem.</p>
                  </div>

                  <button
                    className="text-button"
                    onClick={() => setActivePage("Devices")}
                  >
                    View all →
                  </button>
                </div>

                <div className="device-grid">
                  {displayedDevices.map((device, index) => (
                    <div className="device-card" key={`${device.type}-${device.name}-${index}`}>
                      <div className="device-card-top">
                        <div className={`device-icon ${device.color}`}>
                          {device.icon}
                        </div>

                        <span
                          className={
                            device.status === "This device" ||
                            device.isConnected
                              ? "device-badge connected"
                              : "device-badge"
                          }
                        >
                          {device.status}
                        </span>
                      </div>

                      <div className="device-info">
                        <h3>{device.name}</h3>
                        <p>{device.type}</p>
                      </div>

                      <div className="device-card-footer">
                        <span>{device.footer}</span>
                        <span>→</span>
                      </div>
                    </div>
                  ))}
                </div>
              </section>

              <section className="bottom-grid">
                <div className="activity-panel">
                  <div className="section-heading">
                    <div>
                      <h2>Recent activity</h2>
                      <p>Your ecosystem activity will appear here.</p>
                    </div>
                  </div>

                  <div className="empty-state">
                    <div className="empty-icon">⌘</div>
                    <h3>No activity yet</h3>
                    <p>
                      Connect another device to start using NEXUS.
                    </p>
                  </div>
                </div>

                <div className="quick-panel">
                  <h2>Quick actions</h2>
                  <p>Access your essential tools.</p>

                  <button onClick={() => setActivePage("File Transfer")}>
                    <span>⇄</span>
                    Send a file
                    <b>→</b>
                  </button>

                  <button onClick={() => setActivePage("Clipboard")}>
                    <span>▤</span>
                    Universal clipboard
                    <b>→</b>
                  </button>

                  <button onClick={() => setActivePage("Devices")}>
                    <span>◈</span>
                    Manage devices
                    <b>→</b>
                  </button>
                </div>
              </section>

              <footer className="footer">
                <span>NEXUS Desktop · Version 0.1.0</span>
                <span>Built for seamless connectivity.</span>
              </footer>
            </>
          ) : activePage === "Devices" ? (
            <section className="devices-section">
              <div className="section-heading">
                <div>
                  <h2>All devices</h2>
                  <p>Manage your connected NEXUS ecosystem.</p>
                </div>
              </div>

              <div className="device-grid">
                {displayedDevices.map((device, index) => (
                  <div className="device-card" key={`${device.type}-${device.name}-${index}`}>
                    <div className="device-card-top">
                      <div className={`device-icon ${device.color}`}>
                        {device.icon}
                      </div>
                      <span
                        className={
                          device.status === "This device" ||
                          device.isConnected
                            ? "device-badge connected"
                            : "device-badge"
                        }
                      >
                        {device.status}
                      </span>
                    </div>

                    <div className="device-info">
                      <h3>{device.name}</h3>
                      <p>{device.type}</p>
                    </div>

                    <div className="device-card-footer">
                      <span>{device.footer}</span>
                      <span>→</span>
                    </div>
                  </div>
                ))}
              </div>

              <p style={{ marginTop: "16px" }}>
                Connected devices: {connectedDevicesCount} · Android Phone:{" "}
                {isAndroidTcpConnected
                  ? `Connected (${androidConnection.address})`
                  : androidMdnsDevice
                    ? "mDNS discovered (TCP unverified)"
                    : androidDevices.length > 0
                      ? "ADB detected only"
                      : "Not connected"}{" "}
                · ADB: {androidDevices.length} · mDNS peers:{" "}
                {nexusDevices.length}
              </p>

              <div
                style={{
                  display: "flex",
                  alignItems: "center",
                  flexWrap: "wrap",
                  gap: "16px",
                  marginTop: "20px",
                }}
              >
                <button
                  className="add-device-button"
                  onClick={runConnectionTest}
                  disabled={isTestingConnection}
                >
                  {isTestingConnection
                    ? "Testing..."
                    : "Test Android connection"}
                </button>

                <button
                  className="add-device-button"
                  onClick={() => {
                    refreshAdbDevices().catch(() => {});
                  }}
                  disabled={isRefreshingAdb}
                >
                  {isRefreshingAdb
                    ? "Checking ADB..."
                    : "Refresh ADB devices"}
                </button>

                {connectionTestStatus && (
                  <span>{connectionTestStatus}</span>
                )}

                {adbRefreshStatus && (
                  <span>{adbRefreshStatus}</span>
                )}
              </div>
            </section>
          ) : activePage === "Clipboard" ? (
            <section className="devices-section">
              <div className="section-heading">
                <div>
                  <h2>Universal Clipboard</h2>
                  <p>Access and manage your copied text.</p>
                </div>
              </div>

              <div className="activity-panel">
                <h3>Clipboard content</h3>

                <button
                  onClick={() =>
                    setClipboardMonitoring((previous) => !previous)
                  }
                >
                  {clipboardMonitoring
                    ? "Stop monitoring"
                    : "Start monitoring"}
                </button>

                <p>
                  {clipboardMonitoring
                    ? "Monitoring clipboard automatically."
                    : "Clipboard monitoring is paused."}
                </p>

                <textarea
                  value={clipboardText}
                  onChange={(e) => setClipboardText(e.target.value)}
                  placeholder="Your clipboard text will appear here..."
                  rows={8}
                  style={{
                    width: "100%",
                    padding: "16px",
                    marginTop: "16px",
                    borderRadius: "10px",
                    resize: "vertical",
                    fontSize: "14px",
                  }}
                />

                <div
                  style={{
                    display: "flex",
                    gap: "12px",
                    marginTop: "16px",
                  }}
                >
                  <button onClick={readClipboard}>
                    Read clipboard
                  </button>

                  <button onClick={copyToClipboard}>
                    Copy to clipboard
                  </button>
                </div>

                <p style={{ marginTop: "16px" }}>
                  {clipboardStatus}
                </p>
              </div>
            </section>
          ) : (
            <section className="devices-section">
              <h2>{activePage}</h2>
              <p>This section is coming soon.</p>
            </section>
          )}
        </div>
      </main>
    </div>
  );
}

export default App;
