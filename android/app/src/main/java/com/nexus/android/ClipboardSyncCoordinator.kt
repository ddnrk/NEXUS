package com.nexus.android

internal enum class ConnectionStatus {
    SEARCHING,
    CONNECTED,
    DISCONNECTED,
}

internal data class DesktopConnectionState(
    val status: ConnectionStatus = ConnectionStatus.SEARCHING,
    val statusText: String = "Searching for Windows PC...",
    val detailText: String = "Automatic discovery is active.",
    val name: String = "Not discovered",
    val address: String = "",
    val port: Int = NexusProtocol.CLIPBOARD_PORT,
) {
    val connected: Boolean
        get() = status == ConnectionStatus.CONNECTED
}

internal data class SyncUiSnapshot(
    val serviceRunning: Boolean = false,
    val backgroundSyncEnabled: Boolean = true,
    val desktopConnection: DesktopConnectionState = DesktopConnectionState(),
    val localRegistrationStatus: String = "Starting NEXUS sync service...",
    val androidPort: Int = 0,
    val clipboardSyncStatus: String = "No clipboard sent yet.",
    val backgroundClipboardSupported: Boolean = true,
)

internal sealed class OutboundClipboardDecision {
    data object SkipEmpty : OutboundClipboardDecision()
    data object SkipDisconnected : OutboundClipboardDecision()
    data object SkipEchoSuppressed : OutboundClipboardDecision()
    data object SkipDuplicate : OutboundClipboardDecision()
    data class Send(val text: String) : OutboundClipboardDecision()
}

internal data class InboundClipboardToken(
    val text: String,
    val previousSuppressed: String?,
    val previousLastSent: String?,
)

/**
 * Thread-safe state machine preserving NEXUS deduplication and bidirectional
 * echo suppression across background listener events, window-focus fallback
 * checks, and remote clipboard applications.
 */
internal class ClipboardSyncCoordinator {
    private val lock = Any()
    private var lastSentText: String? = null
    private var suppressedRemoteText: String? = null

    fun evaluateOutbound(
        clipboardText: String,
        desktopConnected: Boolean,
        host: String,
        port: Int,
    ): OutboundClipboardDecision {
        if (clipboardText.isEmpty()) {
            return OutboundClipboardDecision.SkipEmpty
        }
        if (!desktopConnected || host.isBlank() || port <= 0) {
            return OutboundClipboardDecision.SkipDisconnected
        }

        synchronized(lock) {
            if (clipboardText == suppressedRemoteText) {
                suppressedRemoteText = null
                lastSentText = clipboardText
                return OutboundClipboardDecision.SkipEchoSuppressed
            }

            suppressedRemoteText = null

            if (clipboardText == lastSentText) {
                return OutboundClipboardDecision.SkipDuplicate
            }

            lastSentText = clipboardText
            return OutboundClipboardDecision.Send(clipboardText)
        }
    }

    fun onOutboundSendFailed(text: String) {
        synchronized(lock) {
            if (lastSentText == text) {
                lastSentText = null
            }
        }
    }

    fun prepareInboundApply(text: String): InboundClipboardToken {
        synchronized(lock) {
            val token = InboundClipboardToken(
                text = text,
                previousSuppressed = suppressedRemoteText,
                previousLastSent = lastSentText,
            )
            suppressedRemoteText = text
            lastSentText = text
            return token
        }
    }

    fun rollbackInboundApply(token: InboundClipboardToken) {
        synchronized(lock) {
            if (suppressedRemoteText == token.text) {
                suppressedRemoteText = token.previousSuppressed
            }
            if (lastSentText == token.text) {
                lastSentText = token.previousLastSent
            }
        }
    }

    fun onDisconnected() {
        synchronized(lock) {
            // Preserve suppressedRemoteText so a just-applied remote clipboard
            // is not echoed back if a delayed listener fires across reconnect.
            lastSentText = null
        }
    }

    fun reset() {
        synchronized(lock) {
            lastSentText = null
            suppressedRemoteText = null
        }
    }
}

internal object SyncPowerPolicy {
    private val BACKGROUND_DISCOVERY_BACKOFF_MS = longArrayOf(20_000L, 40_000L, 60_000L)

    /**
     * Android 9 (API 28) and below allow reading global clipboard changes from
     * a background/foreground service. Android 10 (API 29+) restricts reads to
     * the focused app or default IME.
     */
    fun isBackgroundClipboardSupported(sdkInt: Int): Boolean {
        return sdkInt <= 28
    }

    fun heartbeatIntervalMs(activityVisible: Boolean): Long {
        return if (activityVisible) {
            NexusProtocol.FOREGROUND_HEARTBEAT_INTERVAL_MS
        } else {
            NexusProtocol.BACKGROUND_HEARTBEAT_INTERVAL_MS
        }
    }

    fun discoveryRetryDelayMs(activityVisible: Boolean, consecutiveEmptyCycles: Int): Long {
        if (activityVisible) {
            return NexusProtocol.FOREGROUND_DISCOVERY_REFRESH_INTERVAL_MS
        }
        val idx = consecutiveEmptyCycles.coerceIn(0, BACKGROUND_DISCOVERY_BACKOFF_MS.lastIndex)
        return BACKGROUND_DISCOVERY_BACKOFF_MS[idx]
    }

    fun shouldRunActiveNetworking(
        networkAvailable: Boolean,
        activityVisible: Boolean,
        screenInteractive: Boolean,
    ): Boolean {
        return networkAvailable && (activityVisible || screenInteractive)
    }

    fun shouldHoldMulticastLock(
        networkAvailable: Boolean,
        activityVisible: Boolean,
        screenInteractive: Boolean,
        connected: Boolean,
        discoveryWindowActive: Boolean,
    ): Boolean {
        if (!shouldRunActiveNetworking(networkAvailable, activityVisible, screenInteractive)) {
            return false
        }
        return activityVisible || (!connected && discoveryWindowActive)
    }
}
