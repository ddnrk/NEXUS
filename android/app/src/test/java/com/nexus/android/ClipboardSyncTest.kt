package com.nexus.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.ServerSocket

class ClipboardSyncTest {

    @Test
    fun outboundSendsNewTextAndDeduplicatesRepeats() {
        val coordinator = ClipboardSyncCoordinator()

        assertEquals(
            OutboundClipboardDecision.Send("hello"),
            coordinator.evaluateOutbound("hello", true, "192.0.2.10", 47621),
        )
        assertEquals(
            OutboundClipboardDecision.SkipDuplicate,
            coordinator.evaluateOutbound("hello", true, "192.0.2.10", 47621),
        )
        assertEquals(
            OutboundClipboardDecision.Send("world"),
            coordinator.evaluateOutbound("world", true, "192.0.2.10", 47621),
        )
    }

    @Test
    fun outboundFailureAllowsRetryWithoutClobberingNewerText() {
        val coordinator = ClipboardSyncCoordinator()

        assertEquals(
            OutboundClipboardDecision.Send("first"),
            coordinator.evaluateOutbound("first", true, "192.0.2.10", 47621),
        )
        coordinator.onOutboundSendFailed("first")
        assertEquals(
            OutboundClipboardDecision.Send("first"),
            coordinator.evaluateOutbound("first", true, "192.0.2.10", 47621),
        )

        // Newer inbound clipboard arrives before stale outbound failure runs.
        coordinator.prepareInboundApply("from-windows")
        coordinator.onOutboundSendFailed("first")
        assertEquals(
            OutboundClipboardDecision.SkipEchoSuppressed,
            coordinator.evaluateOutbound("from-windows", true, "192.0.2.10", 47621),
        )
    }

    @Test
    fun bidirectionalEchoSuppressionBlocksListenerAndFocusDoubleFire() {
        val coordinator = ClipboardSyncCoordinator()

        coordinator.prepareInboundApply("remote-copy")
        // Background listener fires once -> suppressed.
        assertEquals(
            OutboundClipboardDecision.SkipEchoSuppressed,
            coordinator.evaluateOutbound("remote-copy", true, "192.0.2.10", 47621),
        )
        // Samsung clipboard double-fire or focus fallback -> duplicate skipped.
        assertEquals(
            OutboundClipboardDecision.SkipDuplicate,
            coordinator.evaluateOutbound("remote-copy", true, "192.0.2.10", 47621),
        )
        // User copies different text on Android -> sent normally.
        assertEquals(
            OutboundClipboardDecision.Send("local-copy"),
            coordinator.evaluateOutbound("local-copy", true, "192.0.2.10", 47621),
        )
    }

    @Test
    fun rollbackInboundApplyRestoresPreviousState() {
        val coordinator = ClipboardSyncCoordinator()

        assertEquals(
            OutboundClipboardDecision.Send("already-sent"),
            coordinator.evaluateOutbound("already-sent", true, "192.0.2.10", 47621),
        )
        val token = coordinator.prepareInboundApply("failed-remote")
        coordinator.rollbackInboundApply(token)

        assertEquals(
            OutboundClipboardDecision.SkipDuplicate,
            coordinator.evaluateOutbound("already-sent", true, "192.0.2.10", 47621),
        )
        assertEquals(
            OutboundClipboardDecision.Send("failed-remote"),
            coordinator.evaluateOutbound("failed-remote", true, "192.0.2.10", 47621),
        )
    }

    @Test
    fun disconnectedPreservesSuppressionAndSkipsSend() {
        val coordinator = ClipboardSyncCoordinator()

        coordinator.prepareInboundApply("from-windows")
        coordinator.onDisconnected()

        assertEquals(
            OutboundClipboardDecision.SkipDisconnected,
            coordinator.evaluateOutbound("from-windows", false, "", 47621),
        )
        // Reconnect: delayed echo of the remote clipboard is still suppressed.
        assertEquals(
            OutboundClipboardDecision.SkipEchoSuppressed,
            coordinator.evaluateOutbound("from-windows", true, "192.0.2.10", 47621),
        )
    }

    @Test
    fun disconnectedClearsLastSentSoLocalCopyCanResendAfterReconnect() {
        val coordinator = ClipboardSyncCoordinator()

        assertEquals(
            OutboundClipboardDecision.Send("local-text"),
            coordinator.evaluateOutbound("local-text", true, "192.0.2.10", 47621),
        )
        coordinator.onDisconnected()

        assertEquals(
            OutboundClipboardDecision.Send("local-text"),
            coordinator.evaluateOutbound("local-text", true, "192.0.2.10", 47621),
        )
    }

    @Test
    fun powerPolicyRespectsApiLevelScreenAndConnectionState() {
        assertTrue(SyncPowerPolicy.isBackgroundClipboardSupported(28))
        assertFalse(SyncPowerPolicy.isBackgroundClipboardSupported(29))
        assertFalse(SyncPowerPolicy.isBackgroundClipboardSupported(37))

        assertEquals(5_000L, SyncPowerPolicy.heartbeatIntervalMs(activityVisible = true))
        assertEquals(20_000L, SyncPowerPolicy.heartbeatIntervalMs(activityVisible = false))

        assertEquals(20_000L, SyncPowerPolicy.discoveryRetryDelayMs(true, 5))
        assertEquals(20_000L, SyncPowerPolicy.discoveryRetryDelayMs(false, 0))
        assertEquals(40_000L, SyncPowerPolicy.discoveryRetryDelayMs(false, 1))
        assertEquals(60_000L, SyncPowerPolicy.discoveryRetryDelayMs(false, 2))
        assertEquals(60_000L, SyncPowerPolicy.discoveryRetryDelayMs(false, 10))

        assertFalse(SyncPowerPolicy.shouldRunActiveNetworking(false, true, true))
        assertFalse(SyncPowerPolicy.shouldRunActiveNetworking(true, false, false))
        assertTrue(SyncPowerPolicy.shouldRunActiveNetworking(true, false, true))

        // MulticastLock must be released when connected in background or screen off.
        assertFalse(SyncPowerPolicy.shouldHoldMulticastLock(true, false, true, true, true))
        assertFalse(SyncPowerPolicy.shouldHoldMulticastLock(true, false, true, false, false))
        assertTrue(SyncPowerPolicy.shouldHoldMulticastLock(true, false, true, false, true))
        assertTrue(SyncPowerPolicy.shouldHoldMulticastLock(true, true, false, true, false))
        assertFalse(SyncPowerPolicy.shouldHoldMulticastLock(false, true, true, false, true))
    }

    @Test
    fun protocolParsingAndAddressFilteringMatchExistingContract() {
        assertEquals(0, NexusProtocol.parseClipboardLength("NEXUS_CLIPBOARD 0"))
        assertEquals(42, NexusProtocol.parseClipboardLength("NEXUS_CLIPBOARD 42"))
        assertNull(NexusProtocol.parseClipboardLength("NEXUS_CLIPBOARD -1"))
        assertNull(NexusProtocol.parseClipboardLength("NEXUS_CLIPBOARD abc"))
        assertNull(NexusProtocol.parseClipboardLength("NEXUS_PING"))

        assertEquals(
            "NEXUS_PING",
            NexusProtocol.readHeaderLine(ByteArrayInputStream("NEXUS_PING\n".toByteArray())),
        )
        assertNull(
            NexusProtocol.readHeaderLine(ByteArrayInputStream("A".repeat(120).toByteArray())),
        )
        val payload = "hello 🚀".toByteArray(Charsets.UTF_8)
        assertArrayEquals(payload, NexusProtocol.readExactBytes(ByteArrayInputStream(payload), payload.size))
        assertNull(NexusProtocol.readExactBytes(ByteArrayInputStream(payload), payload.size + 1))

        val sig = extractIpSignatureFromAddresses(
            listOf(
                InetAddress.getByName("127.0.0.1"),
                InetAddress.getByName("169.254.1.5"),
                InetAddress.getByName("198.51.100.12"),
                InetAddress.getByName("192.0.2.24"),
                InetAddress.getByName("192.0.2.24"),
            )
        )
        assertEquals("192.0.2.24,198.51.100.12", sig)
    }

    @Test
    fun loopbackPingAndClipboardTransferPreserveTcpWireFormat() {
        ServerSocket(0, 4, InetAddress.getLoopbackAddress()).use { server ->
            val port = server.localPort
            val serverThread = Thread {
                // First request: NEXUS_PING -> NEXUS_PONG
                server.accept().use { client ->
                    val req = NexusProtocol.readHeaderLine(client.getInputStream())
                    assertEquals("NEXUS_PING", req)
                    client.getOutputStream().write("NEXUS_PONG\n".toByteArray(Charsets.UTF_8))
                    client.getOutputStream().flush()
                }
                // Second request: NEXUS_CLIPBOARD <len>\n<utf8> -> NEXUS_OK
                server.accept().use { client ->
                    val input = client.getInputStream()
                    val req = NexusProtocol.readHeaderLine(input)!!
                    val len = NexusProtocol.parseClipboardLength(req)!!
                    val body = NexusProtocol.readExactBytes(input, len)!!
                    assertEquals("sync-text-✓", String(body, Charsets.UTF_8))
                    client.getOutputStream().write("NEXUS_OK\n".toByteArray(Charsets.UTF_8))
                    client.getOutputStream().flush()
                }
            }
            serverThread.start()

            assertTrue(NexusProtocol.sendNexusPing("127.0.0.1", port, 2000, 2000))
            val reply = NexusProtocol.sendNexusClipboard(
                "127.0.0.1",
                port,
                "sync-text-✓".toByteArray(Charsets.UTF_8),
            )
            assertEquals("NEXUS_OK", reply)
            serverThread.join(2000)
        }
    }
}
