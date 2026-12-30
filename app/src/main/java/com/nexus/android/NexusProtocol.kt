package com.nexus.android

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

internal object NexusProtocol {
    const val NEXUS_SERVICE_TYPE = "_nexus._tcp."
    const val CLIPBOARD_PORT = 47621
    const val SERVICE_NAME_ANDROID = "NEXUS-ANDROID"
    const val TXT_APP = "NEXUS"
    const val TXT_VERSION = "0.1.0"

    const val MAX_CLIPBOARD_BYTES = 256 * 1024
    const val MAX_DRAIN_BYTES = 1_000_000
    const val MAX_HEADER_LENGTH = 100
    const val CLIPBOARD_APPLY_TIMEOUT_MS = 2_000L

    const val CMD_PING = "NEXUS_PING"
    const val REPLY_PONG = "NEXUS_PONG"
    const val CMD_TEST = "NEXUS_TEST"
    const val REPLY_TEST_ACK = "NEXUS_TEST_ACK"
    const val CMD_CLIPBOARD_PREFIX = "NEXUS_CLIPBOARD "
    const val REPLY_OK = "NEXUS_OK"

    const val ERR_INVALID_LENGTH = "NEXUS_ERROR invalid_length"
    const val ERR_PAYLOAD_TOO_LARGE = "NEXUS_ERROR payload_too_large"
    const val ERR_TRUNCATED_PAYLOAD = "NEXUS_ERROR truncated_payload"
    const val ERR_UNAVAILABLE = "NEXUS_ERROR unavailable"
    const val ERR_HANDLER_UNAVAILABLE = "NEXUS_ERROR handler_unavailable"
    const val ERR_APPLY_TIMEOUT = "NEXUS_ERROR apply_timeout"
    const val ERR_APPLY_FAILED = "NEXUS_ERROR apply_failed"

    const val CLIENT_READ_TIMEOUT_MS = 3_000
    const val SEND_CONNECT_TIMEOUT_MS = 3_000
    const val SEND_READ_TIMEOUT_MS = 3_000

    const val FOREGROUND_HEARTBEAT_INTERVAL_MS = 5_000L
    const val BACKGROUND_HEARTBEAT_INTERVAL_MS = 20_000L
    const val HEARTBEAT_RETRY_INTERVAL_MS = 2_000L
    const val HEARTBEAT_CONNECT_TIMEOUT_MS = 2_000
    const val HEARTBEAT_READ_TIMEOUT_MS = 2_000
    const val HEARTBEAT_FAILURE_THRESHOLD = 3

    const val INITIAL_PING_CONNECT_TIMEOUT_MS = 3_000
    const val INITIAL_PING_READ_TIMEOUT_MS = 3_000

    const val DISCOVERY_RESTART_COOLDOWN_MS = 2_000L
    const val DISCOVERY_STOP_TIMEOUT_MS = 2_000L
    const val FOREGROUND_DISCOVERY_REFRESH_INTERVAL_MS = 20_000L
    const val BACKGROUND_DISCOVERY_WINDOW_MS = 10_000L
    const val DISCOVERY_RETRY_AFTER_ERROR_MS = 5_000L

    fun readHeaderLine(input: InputStream, maxLength: Int = MAX_HEADER_LENGTH): String? {
        val header = StringBuilder()
        while (true) {
            val ch = input.read()
            if (ch == -1 || ch == '\n'.code) break
            if (header.length > maxLength) return null
            header.append(ch.toChar())
        }
        return header.toString().trim()
    }

    fun readExactBytes(input: InputStream, length: Int): ByteArray? {
        val contents = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(contents, offset, length - offset)
            if (count == -1) return null
            offset += count
        }
        return contents
    }

    fun drainBytes(input: InputStream, length: Int, maxDrainBytes: Int = MAX_DRAIN_BYTES) {
        if (length > maxDrainBytes) return
        val discard = ByteArray(8192)
        var remaining = length
        while (remaining > 0) {
            val read = input.read(discard, 0, minOf(discard.size, remaining))
            if (read == -1) break
            remaining -= read
        }
    }

    fun formatClipboardHeader(byteLength: Int): ByteArray {
        return "$CMD_CLIPBOARD_PREFIX$byteLength\n".toByteArray(Charsets.UTF_8)
    }

    fun parseClipboardLength(request: String): Int? {
        if (!request.startsWith(CMD_CLIPBOARD_PREFIX)) return null
        val length = request.removePrefix(CMD_CLIPBOARD_PREFIX).toIntOrNull() ?: return null
        return if (length >= 0) length else null
    }

    fun sendNexusPing(
        host: String,
        port: Int,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        logger: ((level: String, message: String, error: Throwable?) -> Unit)? = null,
    ): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
                socket.soTimeout = readTimeoutMs

                val output = socket.getOutputStream()
                output.write("$CMD_PING\n".toByteArray(Charsets.UTF_8))
                output.flush()

                val reader = BufferedReader(
                    InputStreamReader(socket.getInputStream(), Charsets.UTF_8)
                )
                val response = reader.readLine()?.trim()
                val matched = response == REPLY_PONG
                if (matched) {
                    logger?.invoke("d", "NEXUS_PONG received from $host:$port", null)
                } else {
                    logger?.invoke(
                        "w",
                        "Unexpected response to NEXUS_PING from $host:$port: $response",
                        null
                    )
                }
                matched
            }
        } catch (e: java.net.SocketTimeoutException) {
            logger?.invoke("w", "NEXUS_PING/PONG timed out for $host:$port (${e.message})", null)
            false
        } catch (e: Exception) {
            logger?.invoke(
                "w",
                "NEXUS_PING failed for $host:$port: ${e.javaClass.simpleName}: ${e.message}",
                null
            )
            false
        }
    }

    fun sendNexusClipboard(
        host: String,
        port: Int,
        bytes: ByteArray,
        connectTimeoutMs: Int = SEND_CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = SEND_READ_TIMEOUT_MS,
    ): String? {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            socket.soTimeout = readTimeoutMs

            val output = socket.getOutputStream()
            output.write(formatClipboardHeader(bytes.size))
            output.write(bytes)
            output.flush()

            return BufferedReader(
                InputStreamReader(socket.getInputStream(), Charsets.UTF_8)
            ).readLine()?.trim()
        }
    }
}

internal fun isUsablePeerAddress(address: InetAddress?): Boolean {
    if (address == null) return false
    return !address.isLoopbackAddress &&
        !address.isAnyLocalAddress &&
        !address.isMulticastAddress &&
        !address.isLinkLocalAddress
}

internal fun extractIpSignatureFromAddresses(addresses: List<InetAddress>): String {
    val usable = addresses.filter { isUsablePeerAddress(it) }
    val ipv4 = usable
        .filter { it is java.net.Inet4Address }
        .mapNotNull { it.hostAddress?.substringBefore('%') }
        .distinct()
        .sorted()
    if (ipv4.isNotEmpty()) {
        return ipv4.joinToString(",")
    }
    return usable
        .mapNotNull { it.hostAddress?.substringBefore('%') }
        .distinct()
        .sorted()
        .joinToString(",")
}
