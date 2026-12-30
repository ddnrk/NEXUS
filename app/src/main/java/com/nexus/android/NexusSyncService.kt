package com.nexus.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class NexusSyncService : Service() {

    companion object {
        private const val TAG = "NEXUS"
        private const val PREFS_NAME = "nexus_sync_prefs"
        private const val KEY_BACKGROUND_SYNC_ENABLED = "background_sync_enabled"

        const val ACTION_START = "com.nexus.android.action.START_SYNC"
        const val ACTION_STOP = "com.nexus.android.action.STOP_SYNC"

        private const val NOTIFICATION_CHANNEL_ID = "nexus_sync_channel"
        private const val NOTIFICATION_ID = 47621
        private const val REQUEST_CODE_OPEN_APP = 1001
        private const val REQUEST_CODE_STOP_SYNC = 1002

        fun isBackgroundSyncEnabled(context: Context): Boolean {
            return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_BACKGROUND_SYNC_ENABLED, true)
        }

        fun setBackgroundSyncEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_BACKGROUND_SYNC_ENABLED, enabled)
                .apply()
        }

        fun start(context: Context): Boolean {
            setBackgroundSyncEnabled(context, true)
            val intent = Intent(context, NexusSyncService::class.java).apply {
                action = ACTION_START
            }
            return try {
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (e: IllegalStateException) {
                Log.e(TAG, "Unable to start NexusSyncService in foreground", e)
                false
            } catch (e: SecurityException) {
                Log.e(TAG, "Permission denied starting NexusSyncService", e)
                false
            }
        }

        fun ensureStartedIfEnabled(context: Context): Boolean {
            if (!isBackgroundSyncEnabled(context)) {
                return false
            }
            return start(context)
        }

        fun stop(context: Context) {
            setBackgroundSyncEnabled(context, false)
            val intent = Intent(context, NexusSyncService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.stopService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "stopService failed", e)
            }
        }
    }

    internal inner class LocalBinder : Binder() {
        fun getService(): NexusSyncService = this@NexusSyncService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<(SyncUiSnapshot) -> Unit>()
    private val backgroundClipboardSupported =
        SyncPowerPolicy.isBackgroundClipboardSupported(Build.VERSION.SDK_INT)

    private lateinit var notificationManager: NotificationManager
    private var foregroundPromoted = false
    private var lastNotificationText: String? = null
    private var activityVisible = false
    private var activeEngine: SyncEngine? = null

    @Volatile
    private var currentSnapshot = SyncUiSnapshot(
        serviceRunning = false,
        backgroundSyncEnabled = true,
        backgroundClipboardSupported = backgroundClipboardSupported,
    )

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "NexusSyncService onCreate (API ${Build.VERSION.SDK_INT})")
        notificationManager =
            getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureNotificationChannel()
        val enabled = isBackgroundSyncEnabled(this)
        currentSnapshot = currentSnapshot.copy(
            backgroundSyncEnabled = enabled,
            backgroundClipboardSupported = backgroundClipboardSupported,
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        Log.d(TAG, "NexusSyncService onStartCommand (action=$action, flags=$flags, startId=$startId)")

        if (action == ACTION_STOP) {
            stopSyncAndSelf("notification/intent ACTION_STOP")
            return START_NOT_STICKY
        }

        if (!isBackgroundSyncEnabled(this)) {
            Log.d(TAG, "NexusSyncService background sync disabled; stopping")
            stopSyncAndSelf("background sync disabled")
            return START_NOT_STICKY
        }

        // Must promote immediately to satisfy Android 8/9 5-second startForeground rule.
        promoteToForeground(buildNotificationText(currentSnapshot.desktopConnection, true))
        ensureEngineRunning()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.d(
            TAG,
            "NexusSyncService onTaskRemoved (backgroundSyncEnabled=${isBackgroundSyncEnabled(this)}, engineRunning=${activeEngine != null})"
        )
        // Intentionally keep the foreground service running when the user swipes the task away.
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        Log.d(TAG, "NexusSyncService onDestroy")
        disposeEngine()
        foregroundPromoted = false
        lastNotificationText = null
        publishSnapshot(
            currentSnapshot.copy(
                serviceRunning = false,
                backgroundSyncEnabled = isBackgroundSyncEnabled(this),
                desktopConnection = DesktopConnectionState(
                    status = ConnectionStatus.DISCONNECTED,
                    statusText = "Paused",
                    detailText = if (isBackgroundSyncEnabled(this)) {
                        "Sync service stopped."
                    } else {
                        "Background sync paused."
                    },
                ),
                localRegistrationStatus = "Android service stopped",
                androidPort = 0,
            )
        )
        super.onDestroy()
    }

    internal fun addSnapshotListener(listener: (SyncUiSnapshot) -> Unit) {
        listeners.add(listener)
        listener(currentSnapshot)
    }

    internal fun removeSnapshotListener(listener: (SyncUiSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    internal fun setActivityVisible(visible: Boolean) {
        mainHandler.post {
            activityVisible = visible
            activeEngine?.onActivityVisibilityChanged(visible)
        }
    }

    internal fun checkClipboardNow(source: String) {
        mainHandler.post {
            val engine = activeEngine
            if (engine != null) {
                engine.processClipboardChange(source)
            } else {
                Log.d(TAG, "Clipboard check skipped (source=$source): sync service engine not running")
            }
        }
    }

    internal fun stopSyncFromUi() {
        stopSyncAndSelf("UI toggle off")
    }

    private fun stopSyncAndSelf(reason: String) {
        Log.d(TAG, "Stopping NexusSyncService ($reason)")
        setBackgroundSyncEnabled(this, false)
        disposeEngine()
        if (foregroundPromoted) {
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (e: Exception) {
                Log.w(TAG, "stopForeground failed", e)
            }
            foregroundPromoted = false
        }
        lastNotificationText = null
        publishSnapshot(
            SyncUiSnapshot(
                serviceRunning = false,
                backgroundSyncEnabled = false,
                desktopConnection = DesktopConnectionState(
                    status = ConnectionStatus.DISCONNECTED,
                    statusText = "Paused",
                    detailText = "Background sync paused.",
                ),
                localRegistrationStatus = "Android service paused",
                androidPort = 0,
                clipboardSyncStatus = "Background sync is paused.",
                backgroundClipboardSupported = backgroundClipboardSupported,
            )
        )
        stopSelf()
    }

    private fun ensureEngineRunning() {
        if (activeEngine != null) {
            activeEngine?.onActivityVisibilityChanged(activityVisible)
            publishSnapshot(
                currentSnapshot.copy(
                    serviceRunning = true,
                    backgroundSyncEnabled = true,
                    backgroundClipboardSupported = backgroundClipboardSupported,
                )
            )
            return
        }
        val engine = SyncEngine()
        activeEngine = engine
        engine.start(initialActivityVisible = activityVisible)
    }

    private fun disposeEngine() {
        val engine = activeEngine ?: return
        activeEngine = null
        engine.dispose()
    }

    private fun publishSnapshot(snapshot: SyncUiSnapshot) {
        currentSnapshot = snapshot
        mainHandler.post {
            for (listener in listeners) {
                listener(snapshot)
            }
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                getString(R.string.sync_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.sync_channel_description)
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                setSound(null, null)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun buildNotificationText(
        state: DesktopConnectionState,
        networkAvailable: Boolean,
    ): String {
        val base = when {
            state.connected -> "Connected to ${state.name}"
            !networkAvailable -> "Waiting for Wi-Fi connection"
            state.status == ConnectionStatus.DISCONNECTED -> "Desktop unreachable · retrying..."
            else -> "Searching for Windows PC..."
        }
        return if (backgroundClipboardSupported) {
            base
        } else {
            "$base · focus needed to send copies"
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openAppPendingIntent = PendingIntent.getActivity(
            this,
            REQUEST_CODE_OPEN_APP,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = Intent(this, NexusSyncService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            REQUEST_CODE_STOP_SYNC,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_nexus)
            .setContentTitle(getString(R.string.sync_notification_title))
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(openAppPendingIntent)
            .addAction(
                0,
                getString(R.string.sync_notification_action_stop),
                stopPendingIntent,
            )
            .build()
    }

    private fun promoteToForeground(contentText: String) {
        val notification = buildNotification(contentText)
        if (!foregroundPromoted) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            foregroundPromoted = true
            lastNotificationText = contentText
        } else if (contentText != lastNotificationText) {
            notificationManager.notify(NOTIFICATION_ID, notification)
            lastNotificationText = contentText
        }
    }

    private fun updateNotificationIfNeeded(
        state: DesktopConnectionState,
        networkAvailable: Boolean,
    ) {
        if (!foregroundPromoted) return
        val contentText = buildNotificationText(state, networkAvailable)
        if (contentText == lastNotificationText) return
        lastNotificationText = contentText
        notificationManager.notify(NOTIFICATION_ID, buildNotification(contentText))
    }

    private inner class SyncEngine {
        private val nsdManager =
            getSystemService(Context.NSD_SERVICE) as NsdManager
        private val connectivityManager =
            getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        private val wifiManager =
            applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        private val powerManager =
            getSystemService(Context.POWER_SERVICE) as PowerManager
        private val clipboardManager =
            getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        private val multicastLock = wifiManager.createMulticastLock("NEXUS-mDNS").apply {
            setReferenceCounted(false)
        }

        private val disposed = AtomicBoolean(false)
        private val networkAvailable = AtomicBoolean(false)
        private val networkEpoch = AtomicLong(0L)
        private val latestDesktopConnection = AtomicReference(DesktopConnectionState())
        private val clipboardCoordinator = ClipboardSyncCoordinator()
        private val resolveTokenCounter = AtomicLong(0L)
        private val resolving = ConcurrentHashMap<String, Long>()
        private val heartbeatInFlight = AtomicBoolean(false)

        private var serverSocket: ServerSocket? = null
        private var serverThread: Thread? = null
        private var androidPort = 0

        private var desktopConnection = DesktopConnectionState()
        private var localRegistrationStatus = "Registering Android service..."
        private var clipboardSyncStatus = "No clipboard sent yet."

        private var visible = false
        private var screenInteractive = true
        private var networkStateInitialized = false
        private var activeNetworkSignature = ""
        private val trackedWifiNetworks = mutableMapOf<Network, String>()
        private var networkCallbackRegistered = false
        private var screenReceiverRegistered = false

        private var connectionGeneration = 0L
        private var consecutiveHeartbeatFailures = 0
        private var consecutiveEmptyDiscoveryCycles = 0

        private var activeDiscoveryListener: NsdManager.DiscoveryListener? = null
        private var discoveryStarted = false
        private var discoveryStopping = false
        private var pendingDiscoveryRestart = false
        private var discoveryWindowActive = false
        private var lastDiscoveryRestartAtMs = 0L
        private var pendingRestartReason = "scheduled restart"

        private var registrationStarted = false
        private var registrationActive = false
        private var registrationInFlight = false
        private var pendingReregister = false
        private var lastInactiveAtMs = 0L

        private val clipboardListener =
            ClipboardManager.OnPrimaryClipChangedListener {
                if (!disposed.get()) {
                    processClipboardChange("listener")
                }
            }

        private val screenStateReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                mainHandler.post {
                    if (disposed.get()) return@post
                    when (action) {
                        Intent.ACTION_SCREEN_OFF -> {
                            Log.d(TAG, "Screen OFF; pausing background heartbeat and discovery")
                            screenInteractive = false
                            if (!visible) {
                                lastInactiveAtMs = SystemClock.elapsedRealtime()
                            }
                            syncNetworkingForPowerState("ACTION_SCREEN_OFF")
                        }

                        Intent.ACTION_SCREEN_ON -> {
                            Log.d(TAG, "Screen ON; resuming background sync checks")
                            screenInteractive = true
                            val inactiveMs = consumeInactiveMs()
                            evaluateNetworkState("ACTION_SCREEN_ON")
                            if (networkAvailable.get()) {
                                if (!registrationActive && !registrationInFlight) {
                                    registerAndroidService()
                                } else if (inactiveMs > 30_000L) {
                                    refreshAndroidRegistration("screen on after ${inactiveMs}ms")
                                }
                                consecutiveEmptyDiscoveryCycles = 0
                                syncNetworkingForPowerState("ACTION_SCREEN_ON", immediateHeartbeat = true)
                            }
                        }
                    }
                }
            }
        }

        private val wifiNetworkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                mainHandler.post {
                    if (disposed.get()) return@post
                    val lp = try {
                        connectivityManager.getLinkProperties(network)
                    } catch (_: Exception) {
                        null
                    }
                    trackedWifiNetworks[network] = extractIpSignature(lp)
                    evaluateNetworkState("onAvailable")
                }
            }

            override fun onLinkPropertiesChanged(
                network: Network,
                linkProperties: LinkProperties,
            ) {
                mainHandler.post {
                    if (disposed.get()) return@post
                    trackedWifiNetworks[network] = extractIpSignature(linkProperties)
                    evaluateNetworkState("onLinkPropertiesChanged")
                }
            }

            override fun onLost(network: Network) {
                mainHandler.post {
                    if (disposed.get()) return@post
                    trackedWifiNetworks.remove(network)
                    evaluateNetworkState("onLost")
                }
            }
        }

        private lateinit var registrationListener: NsdManager.RegistrationListener
        private lateinit var heartbeatRunnable: Runnable
        private lateinit var discoveryRestartRunnable: Runnable
        private lateinit var discoveryRefreshRunnable: Runnable
        private lateinit var discoveryBurstTimeoutRunnable: Runnable
        private lateinit var discoveryStopFallbackRunnable: Runnable

        fun start(initialActivityVisible: Boolean) {
            visible = initialActivityVisible
            screenInteractive = try {
                powerManager.isInteractive
            } catch (_: Exception) {
                true
            }

            initRunnables()
            initRegistrationListener()

            try {
                val socket = ServerSocket(0)
                serverSocket = socket
                androidPort = socket.localPort
                Log.d(TAG, "Android TCP server started on port $androidPort")
                startTcpServer(socket)
            } catch (e: Exception) {
                Log.e(TAG, "Failed starting Android TCP server", e)
                val next = DesktopConnectionState(
                    status = ConnectionStatus.DISCONNECTED,
                    statusText = "Listener error",
                    detailText = "TCP server failed: ${e.message ?: e.javaClass.simpleName}",
                )
                updateDesktopConnection(next)
                emitSnapshot()
                return
            }

            clipboardManager.addPrimaryClipChangedListener(clipboardListener)
            Log.d(
                TAG,
                "Service clipboard listener registered (backgroundSupported=$backgroundClipboardSupported)"
            )

            try {
                val screenFilter = IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                }
                ContextCompat.registerReceiver(
                    this@NexusSyncService,
                    screenStateReceiver,
                    screenFilter,
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                screenReceiverRegistered = true
            } catch (e: Exception) {
                Log.w(TAG, "Failed registering screen state receiver", e)
            }

            emitSnapshot()

            try {
                trackedWifiNetworks.putAll(getInitialWifiNetworkMap(connectivityManager))
                val wifiRequest = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build()
                connectivityManager.registerNetworkCallback(wifiRequest, wifiNetworkCallback)
                networkCallbackRegistered = true
                evaluateNetworkState("service start")
            } catch (e: Exception) {
                Log.e(TAG, "Network/NSD setup failed", e)
                if (!desktopConnection.connected) {
                    val previous = desktopConnection
                    val next = desktopConnection.copy(
                        detailText = "Network error: ${e.message}"
                    )
                    updateDesktopConnection(next)
                    logConnectionTransition("NSD setup exception", previous, next)
                }
            }
        }

        fun onActivityVisibilityChanged(nowVisible: Boolean) {
            if (disposed.get() || visible == nowVisible) return
            visible = nowVisible
            if (nowVisible) {
                val inactiveMs = consumeInactiveMs()
                consecutiveEmptyDiscoveryCycles = 0
                evaluateNetworkState("activity ON_START")
                if (networkAvailable.get()) {
                    if (!registrationActive && !registrationInFlight) {
                        registerAndroidService()
                    } else if (inactiveMs > 30_000L) {
                        refreshAndroidRegistration("inactivity ${inactiveMs}ms")
                    }
                    syncNetworkingForPowerState("activity ON_START", immediateHeartbeat = true)
                    if (!desktopConnection.connected && inactiveMs > 5_000L && activeDiscoveryListener != null && !discoveryStopping) {
                        scheduleDiscoveryRestart("activity ON_START after ${inactiveMs}ms")
                    }
                }
            } else {
                lastInactiveAtMs = SystemClock.elapsedRealtime()
                Log.d(TAG, "Activity backgrounded; keeping foreground service sync active")
                syncNetworkingForPowerState("activity ON_STOP")
            }
        }

        fun dispose() {
            if (!disposed.compareAndSet(false, true)) return
            pendingReregister = false
            pendingDiscoveryRestart = false
            discoveryWindowActive = false
            latestDesktopConnection.set(
                DesktopConnectionState(
                    status = ConnectionStatus.DISCONNECTED,
                    statusText = "Disconnected",
                    detailText = "Service stopped.",
                )
            )
            clipboardCoordinator.reset()
            stopHeartbeatLoop()
            stopDiscoveryTimers()
            mainHandler.removeCallbacks(discoveryStopFallbackRunnable)

            if (screenReceiverRegistered) {
                screenReceiverRegistered = false
                try {
                    unregisterReceiver(screenStateReceiver)
                } catch (_: Exception) {}
            }

            if (networkCallbackRegistered) {
                networkCallbackRegistered = false
                try {
                    connectivityManager.unregisterNetworkCallback(wifiNetworkCallback)
                } catch (_: Exception) {}
            }

            Log.d(
                TAG,
                "SyncEngine cleanup started (discoveryStarted=$discoveryStarted, registrationStarted=$registrationStarted, port=$androidPort)"
            )
            try {
                clipboardManager.removePrimaryClipChangedListener(clipboardListener)
            } catch (_: Exception) {}

            stopDiscovery(reason = "dispose", restartAfterStop = false)

            if (registrationStarted) {
                registrationStarted = false
                try {
                    nsdManager.unregisterService(registrationListener)
                } catch (_: Exception) {}
            }

            releaseMulticastLock("dispose")

            try {
                serverSocket?.close()
            } catch (_: Exception) {}
            serverSocket = null
            Log.d(TAG, "SyncEngine cleanup completed")
        }

        private fun consumeInactiveMs(): Long {
            val inactiveMs = if (lastInactiveAtMs > 0L) {
                SystemClock.elapsedRealtime() - lastInactiveAtMs
            } else {
                0L
            }
            lastInactiveAtMs = 0L
            return inactiveMs
        }

        private fun emitSnapshot() {
            if (disposed.get()) return
            val snapshot = SyncUiSnapshot(
                serviceRunning = true,
                backgroundSyncEnabled = true,
                desktopConnection = desktopConnection,
                localRegistrationStatus = localRegistrationStatus,
                androidPort = androidPort,
                clipboardSyncStatus = clipboardSyncStatus,
                backgroundClipboardSupported = backgroundClipboardSupported,
            )
            publishSnapshot(snapshot)
            updateNotificationIfNeeded(desktopConnection, networkAvailable.get())
        }

        private fun updateDesktopConnection(next: DesktopConnectionState) {
            latestDesktopConnection.set(next)
            desktopConnection = next
            emitSnapshot()
        }

        private fun updateClipboardSyncStatus(message: String) {
            mainHandler.post {
                if (!disposed.get()) {
                    clipboardSyncStatus = message
                    emitSnapshot()
                }
            }
        }

        private fun logConnectionTransition(
            reason: String,
            previous: DesktopConnectionState,
            next: DesktopConnectionState,
        ) {
            Log.d(
                TAG,
                "Connection state transition ($reason): " +
                    "[status=${previous.status}, statusText='${previous.statusText}', detail='${previous.detailText}', name='${previous.name}', address='${previous.address}', port=${previous.port}] -> " +
                    "[status=${next.status}, statusText='${next.statusText}', detail='${next.detailText}', name='${next.name}', address='${next.address}', port=${next.port}]"
            )
        }

        private fun acquireMulticastLock(reason: String) {
            try {
                if (!multicastLock.isHeld) {
                    multicastLock.acquire()
                    Log.d(TAG, "MulticastLock acquired ($reason)")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to acquire MulticastLock ($reason)", e)
            }
        }

        private fun releaseMulticastLock(reason: String) {
            try {
                if (multicastLock.isHeld) {
                    multicastLock.release()
                    Log.d(TAG, "MulticastLock released ($reason)")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to release MulticastLock ($reason)", e)
            }
        }

        private fun updateMulticastLock(reason: String) {
            val shouldHold = SyncPowerPolicy.shouldHoldMulticastLock(
                networkAvailable = networkAvailable.get(),
                activityVisible = visible,
                screenInteractive = screenInteractive,
                connected = desktopConnection.connected,
                discoveryWindowActive = discoveryWindowActive,
            )
            if (shouldHold) {
                acquireMulticastLock(reason)
            } else {
                releaseMulticastLock(reason)
            }
        }

        private fun shouldRunActiveNetworking(): Boolean {
            return SyncPowerPolicy.shouldRunActiveNetworking(
                networkAvailable = networkAvailable.get(),
                activityVisible = visible,
                screenInteractive = screenInteractive,
            )
        }

        private fun stopHeartbeatLoop() {
            mainHandler.removeCallbacks(heartbeatRunnable)
        }

        private fun scheduleNextHeartbeat(delayMs: Long) {
            mainHandler.removeCallbacks(heartbeatRunnable)
            if (disposed.get() || !shouldRunActiveNetworking() || !desktopConnection.connected) {
                return
            }
            if (delayMs <= 0L) {
                mainHandler.post(heartbeatRunnable)
            } else {
                mainHandler.postDelayed(heartbeatRunnable, delayMs)
            }
        }

        private fun stopDiscoveryTimers() {
            mainHandler.removeCallbacks(discoveryRestartRunnable)
            mainHandler.removeCallbacks(discoveryRefreshRunnable)
            mainHandler.removeCallbacks(discoveryBurstTimeoutRunnable)
        }

        private fun scheduleDiscoveryRefresh(reason: String, delayMs: Long) {
            mainHandler.removeCallbacks(discoveryRefreshRunnable)
            if (disposed.get() || !shouldRunActiveNetworking() || desktopConnection.connected) {
                return
            }
            Log.d(TAG, "Scheduling NSD discovery refresh ($reason) in ${delayMs}ms")
            mainHandler.postDelayed(discoveryRefreshRunnable, delayMs)
        }

        private fun startBackgroundDiscoveryBurst(reason: String) {
            if (disposed.get() || visible || !shouldRunActiveNetworking() || desktopConnection.connected) {
                return
            }
            mainHandler.removeCallbacks(discoveryRefreshRunnable)
            mainHandler.removeCallbacks(discoveryBurstTimeoutRunnable)
            discoveryWindowActive = true
            updateMulticastLock("discovery burst ($reason)")
            if (!discoveryStarted && !discoveryStopping) {
                startDiscovery("background burst ($reason)")
            }
            mainHandler.postDelayed(
                discoveryBurstTimeoutRunnable,
                NexusProtocol.BACKGROUND_DISCOVERY_WINDOW_MS,
            )
        }

        private fun syncNetworkingForPowerState(
            reason: String,
            immediateHeartbeat: Boolean = false,
        ) {
            if (disposed.get()) return
            if (!shouldRunActiveNetworking()) {
                stopHeartbeatLoop()
                stopDiscoveryTimers()
                discoveryWindowActive = false
                stopDiscovery(reason = "paused ($reason)", restartAfterStop = false)
                updateMulticastLock("paused ($reason)")
                return
            }

            if (desktopConnection.connected) {
                mainHandler.removeCallbacks(discoveryBurstTimeoutRunnable)
                mainHandler.removeCallbacks(discoveryRefreshRunnable)
                discoveryWindowActive = false
                if (visible) {
                    if (!discoveryStarted && !discoveryStopping) {
                        startDiscovery("$reason while connected (foreground)")
                    }
                } else {
                    stopDiscovery(reason = "$reason while connected (background)", restartAfterStop = false)
                }
                val delay = if (immediateHeartbeat) 0L else SyncPowerPolicy.heartbeatIntervalMs(visible)
                scheduleNextHeartbeat(delay)
                updateMulticastLock("connected ($reason)")
            } else {
                stopHeartbeatLoop()
                if (visible) {
                    mainHandler.removeCallbacks(discoveryBurstTimeoutRunnable)
                    discoveryWindowActive = true
                    updateMulticastLock("foreground discovery ($reason)")
                    if (activeDiscoveryListener == null && !discoveryStopping) {
                        startDiscovery("$reason while disconnected (foreground)")
                    } else {
                        scheduleDiscoveryRefresh(
                            reason = "foreground refresh ($reason)",
                            delayMs = NexusProtocol.FOREGROUND_DISCOVERY_REFRESH_INTERVAL_MS,
                        )
                    }
                } else if (!discoveryWindowActive) {
                    startBackgroundDiscoveryBurst(reason)
                }
            }
        }

        private fun nudgeDiscoveryFromInboundTraffic(requestType: String) {
            mainHandler.post {
                if (disposed.get() || desktopConnection.connected || !shouldRunActiveNetworking()) {
                    return@post
                }
                Log.d(TAG, "Inbound $requestType received while disconnected; triggering discovery")
                consecutiveEmptyDiscoveryCycles = 0
                if (visible) {
                    if (!discoveryStarted && !discoveryStopping) {
                        discoveryWindowActive = true
                        updateMulticastLock("inbound $requestType")
                        startDiscovery("inbound $requestType")
                    }
                } else if (!discoveryWindowActive) {
                    startBackgroundDiscoveryBurst("inbound $requestType")
                }
            }
        }

        fun processClipboardChange(source: String) {
            val isFocusCheck = source == "focus"
            val state = latestDesktopConnection.get()
            val host = state.address
            val port = state.port

            val primaryClip = try {
                clipboardManager.primaryClip
            } catch (e: SecurityException) {
                Log.w(TAG, "Clipboard read denied (source=$source): ${e.message}")
                if (!isFocusCheck) {
                    updateClipboardSyncStatus(
                        "Skipped: Android restricted background clipboard access."
                    )
                }
                return
            } catch (e: Exception) {
                Log.w(TAG, "Clipboard read failed (source=$source)", e)
                if (!isFocusCheck) {
                    updateClipboardSyncStatus(
                        "Clipboard read failed (${e.javaClass.simpleName})."
                    )
                }
                return
            }

            val clipboardText = if (primaryClip != null && primaryClip.itemCount > 0) {
                try {
                    primaryClip.getItemAt(0)
                        ?.coerceToText(this@NexusSyncService)
                        ?.toString()
                        ?: ""
                } catch (e: Exception) {
                    Log.w(TAG, "Failed coercing clipboard item to text (source=$source)", e)
                    ""
                }
            } else {
                ""
            }

            Log.d(
                TAG,
                "Clipboard check (source=$source): clipPresent=${primaryClip != null}, itemCount=${primaryClip?.itemCount ?: 0}, textLen=${clipboardText.length}, desktopStatus=${state.status}, host='$host', port=$port"
            )

            when (
                val decision = clipboardCoordinator.evaluateOutbound(
                    clipboardText = clipboardText,
                    desktopConnected = state.connected,
                    host = host,
                    port = port,
                )
            ) {
                OutboundClipboardDecision.SkipEmpty -> {
                    Log.d(
                        TAG,
                        "Clipboard skipped (source=$source): primary clip is null, empty, or non-text (clipPresent=${primaryClip != null}, itemCount=${primaryClip?.itemCount ?: 0})"
                    )
                    if (!isFocusCheck) {
                        updateClipboardSyncStatus("Skipped: clipboard is empty or non-text.")
                    }
                    return
                }

                OutboundClipboardDecision.SkipDisconnected -> {
                    Log.d(
                        TAG,
                        "Clipboard skipped (source=$source, ${clipboardText.length} chars): desktop is not connected (status=${state.status}, host='$host', port=$port)"
                    )
                    if (!isFocusCheck) {
                        updateClipboardSyncStatus("Skipped: desktop is not connected.")
                    }
                    return
                }

                OutboundClipboardDecision.SkipEchoSuppressed -> {
                    Log.d(
                        TAG,
                        "Clipboard skipped (source=$source): suppressed echo for remote clipboard (${clipboardText.length} chars)"
                    )
                    updateClipboardSyncStatus("Received clipboard from Windows (echo suppressed).")
                    return
                }

                OutboundClipboardDecision.SkipDuplicate -> {
                    Log.d(
                        TAG,
                        "Clipboard skipped (source=$source): duplicate of lastSentText (${clipboardText.length} chars)"
                    )
                    if (!isFocusCheck) {
                        updateClipboardSyncStatus("Skipped: duplicate of last sent clipboard text.")
                    }
                    return
                }

                is OutboundClipboardDecision.Send -> sendClipboardToDesktop(decision.text, host, port, source)
            }
        }

        private fun sendClipboardToDesktop(
            clipboardText: String,
            host: String,
            port: Int,
            source: String,
        ) {
            Thread({
                val bytes = clipboardText.toByteArray(Charsets.UTF_8)

                if (bytes.size > NexusProtocol.MAX_CLIPBOARD_BYTES) {
                    clipboardCoordinator.onOutboundSendFailed(clipboardText)
                    Log.w(
                        TAG,
                        "Clipboard skipped (source=$source): oversized outbound payload to $host:$port (${bytes.size} bytes > ${NexusProtocol.MAX_CLIPBOARD_BYTES})"
                    )
                    updateClipboardSyncStatus(
                        "Skipped: clipboard too large (${bytes.size} bytes > ${NexusProtocol.MAX_CLIPBOARD_BYTES})."
                    )
                    return@Thread
                }

                Log.d(
                    TAG,
                    "Sending NEXUS_CLIPBOARD (source=$source) to $host:$port (${bytes.size} bytes)"
                )
                updateClipboardSyncStatus("Sending ${bytes.size} bytes to $host:$port...")

                try {
                    val response = NexusProtocol.sendNexusClipboard(
                        host = host,
                        port = port,
                        bytes = bytes,
                    )
                    if (response == NexusProtocol.REPLY_OK) {
                        Log.d(
                            TAG,
                            "Clipboard transfer acknowledged (source=$source) by $host:$port (${bytes.size} bytes): $response"
                        )
                        updateClipboardSyncStatus(
                            "Sent ${bytes.size} bytes to $host:$port (${NexusProtocol.REPLY_OK})."
                        )
                    } else {
                        clipboardCoordinator.onOutboundSendFailed(clipboardText)
                        Log.e(
                            TAG,
                            "Clipboard transfer not acknowledged (source=$source) by $host:$port (${bytes.size} bytes); response=$response"
                        )
                        updateClipboardSyncStatus(
                            "Send failed: unexpected reply '$response' from $host:$port."
                        )
                        triggerImmediateHealthCheckAfterSendFailure()
                    }
                } catch (e: Exception) {
                    clipboardCoordinator.onOutboundSendFailed(clipboardText)
                    Log.e(
                        TAG,
                        "Clipboard transfer failed (source=$source) to $host:$port (${bytes.size} bytes)",
                        e
                    )
                    updateClipboardSyncStatus(
                        "Send failed (${e.javaClass.simpleName}): ${e.message ?: "unknown error"} [$host:$port]"
                    )
                    triggerImmediateHealthCheckAfterSendFailure()
                }
            }, "NEXUS-ClipboardSend").start()
        }

        private fun triggerImmediateHealthCheckAfterSendFailure() {
            mainHandler.post {
                if (!disposed.get() && desktopConnection.connected && shouldRunActiveNetworking()) {
                    scheduleNextHeartbeat(0L)
                }
            }
        }

        private fun startTcpServer(socket: ServerSocket) {
            val thread = Thread({
                while (!socket.isClosed) {
                    try {
                        val client = socket.accept()
                        Thread({
                            client.use {
                                handleTcpClient(it)
                            }
                        }, "NEXUS-TcpClient").start()
                    } catch (e: Exception) {
                        Log.d(
                            TAG,
                            "Android TCP server stopped on port ${socket.localPort} (closed=${socket.isClosed}, reason=${e.message})"
                        )
                        break
                    }
                }
                if (socket.isClosed) {
                    Log.d(TAG, "Android TCP server stopped on port ${socket.localPort}")
                }
            }, "NEXUS-TcpServer").apply {
                isDaemon = true
            }
            serverThread = thread
            thread.start()
        }

        private fun handleTcpClient(socket: java.net.Socket) {
            try {
                socket.soTimeout = NexusProtocol.CLIENT_READ_TIMEOUT_MS
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                val remoteAddr = socket.inetAddress?.hostAddress ?: "unknown"

                fun writeReply(reply: String) {
                    output.write("$reply\n".toByteArray(Charsets.UTF_8))
                    output.flush()
                }

                val request = NexusProtocol.readHeaderLine(input) ?: return

                when {
                    request == NexusProtocol.CMD_PING -> {
                        writeReply(NexusProtocol.REPLY_PONG)
                        Log.d(TAG, "Received NEXUS_PING from $remoteAddr, sent NEXUS_PONG")
                        nudgeDiscoveryFromInboundTraffic(NexusProtocol.CMD_PING)
                    }

                    request == NexusProtocol.CMD_TEST -> {
                        writeReply(NexusProtocol.REPLY_TEST_ACK)
                        Log.d(TAG, "Received NEXUS_TEST from $remoteAddr, sent NEXUS_TEST_ACK")
                        nudgeDiscoveryFromInboundTraffic(NexusProtocol.CMD_TEST)
                    }

                    request.startsWith(NexusProtocol.CMD_CLIPBOARD_PREFIX) -> {
                        val length = NexusProtocol.parseClipboardLength(request)
                        if (length == null) {
                            Log.w(TAG, "Rejected invalid NEXUS_CLIPBOARD length from $remoteAddr: '$request'")
                            writeReply(NexusProtocol.ERR_INVALID_LENGTH)
                            return
                        }

                        if (length > NexusProtocol.MAX_CLIPBOARD_BYTES) {
                            Log.w(
                                TAG,
                                "Rejected oversized NEXUS_CLIPBOARD from $remoteAddr ($length bytes > ${NexusProtocol.MAX_CLIPBOARD_BYTES})"
                            )
                            NexusProtocol.drainBytes(input, length)
                            writeReply(NexusProtocol.ERR_PAYLOAD_TOO_LARGE)
                            return
                        }

                        val contents = NexusProtocol.readExactBytes(input, length)
                        if (contents == null) {
                            Log.w(
                                TAG,
                                "Truncated NEXUS_CLIPBOARD payload from $remoteAddr (<$length bytes)"
                            )
                            writeReply(NexusProtocol.ERR_TRUNCATED_PAYLOAD)
                            return
                        }

                        val text = String(contents, Charsets.UTF_8)
                        Log.d(TAG, "Received NEXUS_CLIPBOARD from $remoteAddr ($length bytes)")
                        nudgeDiscoveryFromInboundTraffic("NEXUS_CLIPBOARD")

                        if (disposed.get()) {
                            Log.w(TAG, "Ignoring NEXUS_CLIPBOARD from $remoteAddr ($length bytes): service disposed")
                            writeReply(NexusProtocol.ERR_UNAVAILABLE)
                            return
                        }

                        // 0 = pending, 1 = running on main thread, 2 = timed out before start
                        val applyState = AtomicInteger(0)
                        val applyError = AtomicReference<Exception?>(null)
                        val latch = CountDownLatch(1)

                        val posted = mainHandler.post {
                            if (!applyState.compareAndSet(0, 1)) {
                                latch.countDown()
                                return@post
                            }
                            var token: InboundClipboardToken? = null
                            try {
                                if (disposed.get()) {
                                    throw IllegalStateException("NEXUS clipboard receiver disposed")
                                }
                                token = clipboardCoordinator.prepareInboundApply(text)
                                clipboardManager.setPrimaryClip(
                                    ClipData.newPlainText("NEXUS", text)
                                )
                                Log.d(TAG, "Applied remote clipboard from $remoteAddr ($length bytes)")
                                clipboardSyncStatus = "Received clipboard from Windows ($length bytes)."
                                emitSnapshot()
                            } catch (e: Exception) {
                                token?.let { clipboardCoordinator.rollbackInboundApply(it) }
                                applyError.set(e)
                                Log.e(
                                    TAG,
                                    "Failed to apply remote clipboard from $remoteAddr ($length bytes)",
                                    e
                                )
                            } finally {
                                latch.countDown()
                            }
                        }

                        if (!posted) {
                            Log.e(
                                TAG,
                                "Failed to post remote clipboard from $remoteAddr ($length bytes) to main thread"
                            )
                            writeReply(NexusProtocol.ERR_HANDLER_UNAVAILABLE)
                            return
                        }

                        val finished = latch.await(
                            NexusProtocol.CLIPBOARD_APPLY_TIMEOUT_MS,
                            TimeUnit.MILLISECONDS,
                        )

                        if (!finished) {
                            val skipped = applyState.compareAndSet(0, 2)
                            Log.e(
                                TAG,
                                "Timed out applying remote clipboard from $remoteAddr ($length bytes, skipped=$skipped)"
                            )
                            writeReply(NexusProtocol.ERR_APPLY_TIMEOUT)
                        } else if (applyError.get() != null) {
                            writeReply(NexusProtocol.ERR_APPLY_FAILED)
                        } else {
                            writeReply(NexusProtocol.REPLY_OK)
                            Log.d(TAG, "Sent NEXUS_OK for clipboard from $remoteAddr ($length bytes)")
                        }
                    }

                    else -> {
                        Log.w(TAG, "Unknown TCP request from $remoteAddr: $request")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "TCP client handler failed for ${socket.inetAddress?.hostAddress}", e)
            }
        }

        private fun registerAndroidService() {
            if (disposed.get() || !networkAvailable.get() || registrationInFlight || registrationActive || androidPort <= 0) {
                return
            }
            try {
                val androidService = NsdServiceInfo().apply {
                    serviceName = NexusProtocol.SERVICE_NAME_ANDROID
                    serviceType = NexusProtocol.NEXUS_SERVICE_TYPE
                    port = androidPort
                    setAttribute("app", NexusProtocol.TXT_APP)
                    setAttribute("version", NexusProtocol.TXT_VERSION)
                }
                registrationStarted = true
                registrationInFlight = true
                Log.d(
                    TAG,
                    "Starting NSD registration (${NexusProtocol.SERVICE_NAME_ANDROID} on port $androidPort)"
                )
                nsdManager.registerService(
                    androidService,
                    NsdManager.PROTOCOL_DNS_SD,
                    registrationListener,
                )
            } catch (e: Exception) {
                registrationStarted = false
                registrationInFlight = false
                registrationActive = false
                Log.e(TAG, "NSD registration call failed", e)
            }
        }

        private fun refreshAndroidRegistration(reason: String) {
            if (disposed.get() || !networkAvailable.get()) return
            if (!registrationActive && !registrationInFlight) {
                Log.d(TAG, "Registering Android NSD service ($reason)")
                registerAndroidService()
            } else if (registrationInFlight) {
                Log.d(TAG, "NSD registration in flight; deferring re-register ($reason)")
                pendingReregister = true
            } else if (registrationStarted && !pendingReregister) {
                Log.d(TAG, "Refreshing NSD advertisement ($reason)")
                pendingReregister = true
                try {
                    nsdManager.unregisterService(registrationListener)
                } catch (e: Exception) {
                    pendingReregister = false
                    registrationStarted = false
                    registrationActive = false
                    Log.e(TAG, "Failed unregistering stale NSD service", e)
                    registerAndroidService()
                }
            }
        }

        private fun markDisconnected(
            reason: String,
            detailText: String,
            shouldRestartDiscovery: Boolean,
        ) {
            connectionGeneration += 1
            consecutiveHeartbeatFailures = 0
            stopHeartbeatLoop()
            clipboardCoordinator.onDisconnected()
            val previous = desktopConnection
            val next = DesktopConnectionState(
                status = ConnectionStatus.DISCONNECTED,
                statusText = "Disconnected",
                detailText = detailText,
                name = "Not discovered",
                address = "",
                port = NexusProtocol.CLIPBOARD_PORT,
            )
            updateDesktopConnection(next)
            if (previous != next) {
                logConnectionTransition(reason, previous, next)
            }
            if (shouldRestartDiscovery && !disposed.get() && shouldRunActiveNetworking()) {
                if (visible) {
                    discoveryWindowActive = true
                    updateMulticastLock("reconnect ($reason)")
                    scheduleDiscoveryRestart(reason)
                } else {
                    consecutiveEmptyDiscoveryCycles = 0
                    startBackgroundDiscoveryBurst(reason)
                }
            } else {
                discoveryWindowActive = false
                updateMulticastLock("disconnected ($reason)")
            }
        }

        private fun markConnected(
            name: String,
            host: String,
            port: Int,
            reason: String,
        ) {
            val previous = desktopConnection
            val sameEndpoint = previous.connected &&
                previous.name == name &&
                previous.address == host &&
                previous.port == port
            consecutiveHeartbeatFailures = 0
            consecutiveEmptyDiscoveryCycles = 0
            if (sameEndpoint) {
                Log.d(TAG, "Active endpoint re-verified ($reason): $name at $host:$port")
                return
            }
            connectionGeneration += 1
            stopDiscoveryTimers()
            discoveryWindowActive = false
            val next = DesktopConnectionState(
                status = ConnectionStatus.CONNECTED,
                statusText = "Connected!",
                detailText = if (visible) {
                    "Live heartbeat active."
                } else {
                    "Connected in background."
                },
                name = name,
                address = host,
                port = port,
            )
            updateDesktopConnection(next)
            logConnectionTransition(reason, previous, next)
            if (!disposed.get() && networkAvailable.get()) {
                if (!registrationActive && !registrationInFlight) {
                    registerAndroidService()
                }
                if (visible) {
                    scheduleNextHeartbeat(SyncPowerPolicy.heartbeatIntervalMs(true))
                } else {
                    stopDiscovery(reason = "connected in background", restartAfterStop = false)
                    scheduleNextHeartbeat(SyncPowerPolicy.heartbeatIntervalMs(false))
                }
                updateMulticastLock("connected ($reason)")
            }
        }

        private fun createDiscoveryListener(): NsdManager.DiscoveryListener {
            return object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) {
                    val listener = this
                    mainHandler.post {
                        if (listener !== activeDiscoveryListener || disposed.get()) return@post
                        discoveryStarted = true
                        discoveryStopping = false
                        Log.d(TAG, "NSD discovery started for $serviceType")
                        val previous = desktopConnection
                        val next = when {
                            !networkAvailable.get() -> previous
                            previous.status == ConnectionStatus.SEARCHING -> previous.copy(
                                statusText = "Searching for Windows PC...",
                                detailText = "Automatic discovery is active.",
                            )
                            previous.status == ConnectionStatus.DISCONNECTED -> previous.copy(
                                detailText = "Desktop unreachable · searching for Windows PC...",
                            )
                            else -> previous
                        }
                        if (next != previous) {
                            updateDesktopConnection(next)
                            logConnectionTransition("onDiscoveryStarted", previous, next)
                        }
                    }
                }

                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    val listener = this
                    mainHandler.post {
                        if (listener !== activeDiscoveryListener || disposed.get() || !networkAvailable.get()) {
                            return@post
                        }
                        Log.d(
                            TAG,
                            "NSD service discovered: name=${serviceInfo.serviceName}, type=${serviceInfo.serviceType}"
                        )
                        if (serviceInfo.serviceName.startsWith(NexusProtocol.SERVICE_NAME_ANDROID)) {
                            Log.d(TAG, "Ignoring own Android NSD service: ${serviceInfo.serviceName}")
                            return@post
                        }

                        val serviceId = serviceInfo.serviceName + serviceInfo.serviceType
                        val token = resolveTokenCounter.incrementAndGet()
                        if (resolving.putIfAbsent(serviceId, token) != null) {
                            Log.d(TAG, "Resolution already in progress for $serviceId")
                            return@post
                        }

                        val resolveNetworkEpoch = networkEpoch.get()
                        try {
                            nsdManager.resolveService(
                                serviceInfo,
                                object : NsdManager.ResolveListener {
                                    override fun onResolveFailed(
                                        failedInfo: NsdServiceInfo,
                                        errorCode: Int,
                                    ) {
                                        Log.e(
                                            TAG,
                                            "NSD resolve failed: name=${failedInfo.serviceName}, errorCode=$errorCode"
                                        )
                                        resolving.remove(serviceId, token)
                                    }

                                    override fun onServiceResolved(resolvedInfo: NsdServiceInfo) {
                                        val resolvedAddress = resolvedInfo.host
                                        val host = resolvedAddress?.hostAddress?.substringBefore('%')
                                        val port = resolvedInfo.port
                                        Log.d(
                                            TAG,
                                            "Windows service resolved: name=${resolvedInfo.serviceName}, ip=$host, port=$port"
                                        )

                                        if (disposed.get() || !networkAvailable.get() || resolveNetworkEpoch != networkEpoch.get()) {
                                            Log.d(
                                                TAG,
                                                "Ignoring resolved service from stale network epoch: name=${resolvedInfo.serviceName}, ip=$host, port=$port"
                                            )
                                            resolving.remove(serviceId, token)
                                            return
                                        }

                                        if (!isUsablePeerAddress(resolvedAddress) || host.isNullOrBlank() || port <= 0) {
                                            Log.w(
                                                TAG,
                                                "Ignoring unusable resolved service endpoint: ip=$host, port=$port"
                                            )
                                            resolving.remove(serviceId, token)
                                            return
                                        }

                                        Thread({
                                            val matched = try {
                                                Log.d(TAG, "Sending initial NEXUS_PING to $host:$port")
                                                NexusProtocol.sendNexusPing(
                                                    host = host,
                                                    port = port,
                                                    connectTimeoutMs = NexusProtocol.INITIAL_PING_CONNECT_TIMEOUT_MS,
                                                    readTimeoutMs = NexusProtocol.INITIAL_PING_READ_TIMEOUT_MS,
                                                    logger = ::logProtocolMessage,
                                                )
                                            } finally {
                                                resolving.remove(serviceId, token)
                                            }

                                            mainHandler.post {
                                                if (disposed.get() || !networkAvailable.get() || resolveNetworkEpoch != networkEpoch.get()) {
                                                    Log.d(
                                                        TAG,
                                                        "Discarding initial ping result from stale network epoch for $host:$port"
                                                    )
                                                    return@post
                                                }
                                                if (matched) {
                                                    markConnected(
                                                        name = resolvedInfo.serviceName,
                                                        host = host,
                                                        port = port,
                                                        reason = "NEXUS_PONG verified",
                                                    )
                                                } else {
                                                    Log.d(
                                                        TAG,
                                                        "Connection state unchanged after failed ping (status=${desktopConnection.status}, statusText='${desktopConnection.statusText}')"
                                                    )
                                                }
                                            }
                                        }, "NEXUS-ResolvePing").start()
                                    }
                                },
                            )
                        } catch (e: Exception) {
                            resolving.remove(serviceId, token)
                            Log.e(TAG, "NSD resolveService call failed for $serviceId", e)
                        }
                    }
                }

                override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                    val listener = this
                    mainHandler.post {
                        if (listener !== activeDiscoveryListener || disposed.get()) return@post
                        Log.d(
                            TAG,
                            "NSD service lost: name=${serviceInfo.serviceName}, type=${serviceInfo.serviceType}"
                        )
                        if (
                            desktopConnection.connected &&
                            desktopConnection.name == serviceInfo.serviceName
                        ) {
                            markDisconnected(
                                reason = "onServiceLost",
                                detailText = "Desktop unreachable · searching for Windows PC...",
                                shouldRestartDiscovery = true,
                            )
                        }
                    }
                }

                override fun onDiscoveryStopped(serviceType: String) {
                    val listener = this
                    mainHandler.post {
                        if (listener !== activeDiscoveryListener) {
                            Log.d(TAG, "Ignoring onDiscoveryStopped from stale listener ($serviceType)")
                            return@post
                        }
                        mainHandler.removeCallbacks(discoveryStopFallbackRunnable)
                        activeDiscoveryListener = null
                        discoveryStarted = false
                        discoveryStopping = false
                        Log.d(TAG, "NSD discovery stopped for $serviceType")
                        if (pendingDiscoveryRestart && !disposed.get() && shouldRunActiveNetworking()) {
                            pendingDiscoveryRestart = false
                            resolving.clear()
                            startDiscovery("restart after stop")
                        }
                    }
                }

                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    val listener = this
                    mainHandler.post {
                        if (listener !== activeDiscoveryListener) return@post
                        activeDiscoveryListener = null
                        discoveryStarted = false
                        discoveryStopping = false
                        Log.e(TAG, "NSD start discovery failed: serviceType=$serviceType, errorCode=$errorCode")
                        if (!desktopConnection.connected && shouldRunActiveNetworking()) {
                            val previous = desktopConnection
                            val next = previous.copy(
                                detailText = "Discovery failed ($errorCode) · retrying..."
                            )
                            updateDesktopConnection(next)
                            logConnectionTransition("onStartDiscoveryFailed", previous, next)
                            scheduleDiscoveryRefresh(
                                reason = "retry after start failure ($errorCode)",
                                delayMs = NexusProtocol.DISCOVERY_RETRY_AFTER_ERROR_MS,
                            )
                        }
                    }

                    try {
                        nsdManager.stopServiceDiscovery(listener)
                    } catch (_: Exception) {}
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                    val listener = this
                    mainHandler.post {
                        if (listener !== activeDiscoveryListener) return@post
                        mainHandler.removeCallbacks(discoveryStopFallbackRunnable)
                        activeDiscoveryListener = null
                        discoveryStarted = false
                        discoveryStopping = false
                        Log.e(TAG, "NSD stop discovery failed: serviceType=$serviceType, errorCode=$errorCode")
                        if (pendingDiscoveryRestart && !disposed.get() && shouldRunActiveNetworking()) {
                            pendingDiscoveryRestart = false
                            resolving.clear()
                            startDiscovery("restart after stop failed")
                        }
                    }
                }
            }
        }

        private fun startDiscovery(reason: String) {
            if (disposed.get() || !shouldRunActiveNetworking() || discoveryStarted || discoveryStopping) {
                return
            }
            val listener = createDiscoveryListener()
            activeDiscoveryListener = listener
            discoveryStarted = true
            discoveryStopping = false
            Log.d(TAG, "Starting NSD discovery (${NexusProtocol.NEXUS_SERVICE_TYPE}, reason=$reason)")
            try {
                nsdManager.discoverServices(
                    NexusProtocol.NEXUS_SERVICE_TYPE,
                    NsdManager.PROTOCOL_DNS_SD,
                    listener,
                )
                if (!desktopConnection.connected && visible) {
                    scheduleDiscoveryRefresh(
                        reason = "periodic refresh while disconnected",
                        delayMs = NexusProtocol.FOREGROUND_DISCOVERY_REFRESH_INTERVAL_MS,
                    )
                }
            } catch (e: Exception) {
                activeDiscoveryListener = null
                discoveryStarted = false
                discoveryStopping = false
                Log.e(TAG, "NSD discovery call failed ($reason)", e)
                if (!desktopConnection.connected) {
                    scheduleDiscoveryRefresh(
                        reason = "retry after discoverServices exception",
                        delayMs = NexusProtocol.DISCOVERY_RETRY_AFTER_ERROR_MS,
                    )
                }
            }
        }

        private fun stopDiscovery(reason: String, restartAfterStop: Boolean) {
            mainHandler.removeCallbacks(discoveryStopFallbackRunnable)
            if (!restartAfterStop) {
                pendingDiscoveryRestart = false
                stopDiscoveryTimers()
            }
            val existing = activeDiscoveryListener
            if (existing == null || !discoveryStarted) {
                activeDiscoveryListener = null
                discoveryStarted = false
                discoveryStopping = false
                if (restartAfterStop && !disposed.get() && shouldRunActiveNetworking()) {
                    pendingDiscoveryRestart = false
                    startDiscovery(reason)
                }
                return
            }
            if (discoveryStopping) {
                pendingDiscoveryRestart = restartAfterStop
                return
            }
            discoveryStopping = true
            pendingDiscoveryRestart = restartAfterStop
            if (restartAfterStop) {
                mainHandler.postDelayed(
                    discoveryStopFallbackRunnable,
                    NexusProtocol.DISCOVERY_STOP_TIMEOUT_MS,
                )
            }
            Log.d(TAG, "Stopping NSD discovery (reason=$reason, restartAfterStop=$restartAfterStop)")
            try {
                nsdManager.stopServiceDiscovery(existing)
            } catch (e: Exception) {
                mainHandler.removeCallbacks(discoveryStopFallbackRunnable)
                activeDiscoveryListener = null
                discoveryStarted = false
                discoveryStopping = false
                Log.w(TAG, "stopServiceDiscovery threw ($reason): ${e.message}")
                if (restartAfterStop && !disposed.get() && shouldRunActiveNetworking()) {
                    pendingDiscoveryRestart = false
                    startDiscovery("$reason (after stop exception)")
                }
            }
        }

        private fun performDiscoveryRestart(reason: String) {
            if (disposed.get() || !shouldRunActiveNetworking()) return
            lastDiscoveryRestartAtMs = SystemClock.elapsedRealtime()
            resolving.clear()
            stopDiscovery(reason = reason, restartAfterStop = true)
        }

        private fun scheduleDiscoveryRestart(reason: String) {
            if (disposed.get() || !shouldRunActiveNetworking()) return
            stopDiscoveryTimers()
            pendingRestartReason = reason
            val now = SystemClock.elapsedRealtime()
            val elapsed = if (lastDiscoveryRestartAtMs > 0L) {
                now - lastDiscoveryRestartAtMs
            } else {
                NexusProtocol.DISCOVERY_RESTART_COOLDOWN_MS
            }
            val delayMs = (NexusProtocol.DISCOVERY_RESTART_COOLDOWN_MS - elapsed).coerceAtLeast(0L)
            if (delayMs == 0L) {
                performDiscoveryRestart(reason)
            } else {
                Log.d(TAG, "Coalescing NSD discovery restart ($reason) in ${delayMs}ms")
                mainHandler.postDelayed(discoveryRestartRunnable, delayMs)
            }
        }

        private fun evaluateNetworkState(reason: String) {
            if (disposed.get()) return
            val wifiEntries = trackedWifiNetworks
                .filterValues { it.isNotEmpty() }
                .entries
                .sortedBy { it.key.toString() }
            val newSignature = if (wifiEntries.isNotEmpty()) {
                "wifi:" + wifiEntries.joinToString("|") { "${it.key}:${it.value}" }
            } else {
                getHotspotIpSignature()
            }

            if (!networkStateInitialized) {
                networkStateInitialized = true
                activeNetworkSignature = newSignature
                val initialAvailable = newSignature.isNotEmpty()
                networkAvailable.set(initialAvailable)
                Log.d(
                    TAG,
                    "Initial network state ($reason): signature='$activeNetworkSignature', available=$initialAvailable"
                )
                if (!initialAvailable) {
                    val previous = desktopConnection
                    val next = DesktopConnectionState(
                        status = ConnectionStatus.DISCONNECTED,
                        statusText = "Disconnected",
                        detailText = "Wi-Fi disconnected · waiting for Wi-Fi...",
                    )
                    updateDesktopConnection(next)
                    logConnectionTransition("initial no Wi-Fi", previous, next)
                    updateMulticastLock("initial no Wi-Fi")
                } else {
                    registerAndroidService()
                    syncNetworkingForPowerState("initial Wi-Fi ready")
                }
            } else if (newSignature != activeNetworkSignature) {
                val previousSignature = activeNetworkSignature
                val wasAvailable = networkAvailable.get()
                activeNetworkSignature = newSignature
                val nowAvailable = newSignature.isNotEmpty()
                networkAvailable.set(nowAvailable)
                val epoch = networkEpoch.incrementAndGet()
                resolving.clear()
                consecutiveEmptyDiscoveryCycles = 0
                Log.d(
                    TAG,
                    "Network state changed ($reason): '$previousSignature' -> '$newSignature' (available=$nowAvailable, epoch=$epoch)"
                )

                if (!nowAvailable) {
                    markDisconnected(
                        reason = "Wi-Fi disconnected ($reason)",
                        detailText = "Wi-Fi disconnected · waiting for Wi-Fi...",
                        shouldRestartDiscovery = false,
                    )
                    stopDiscovery(reason = "Wi-Fi disconnected", restartAfterStop = false)
                } else {
                    if (desktopConnection.connected) {
                        markDisconnected(
                            reason = "network changed ($reason)",
                            detailText = "Network changed · rediscovering Windows PC...",
                            shouldRestartDiscovery = false,
                        )
                    } else if (desktopConnection.status == ConnectionStatus.DISCONNECTED) {
                        val previous = desktopConnection
                        val next = previous.copy(
                            detailText = if (wasAvailable) {
                                "Network changed · rediscovering Windows PC..."
                            } else {
                                "Searching for Windows PC on Wi-Fi..."
                            }
                        )
                        if (next != previous) {
                            updateDesktopConnection(next)
                            logConnectionTransition("network restored/changed", previous, next)
                        }
                    } else {
                        val previous = desktopConnection
                        val next = previous.copy(
                            statusText = "Searching for Windows PC...",
                            detailText = "Automatic discovery is active.",
                        )
                        if (next != previous) {
                            updateDesktopConnection(next)
                            logConnectionTransition("network ready", previous, next)
                        }
                    }

                    refreshAndroidRegistration("network change ($reason)")
                    if (shouldRunActiveNetworking()) {
                        if (visible) {
                            discoveryWindowActive = true
                            updateMulticastLock("network change ($reason)")
                            scheduleDiscoveryRestart("network change ($reason)")
                        } else {
                            startBackgroundDiscoveryBurst("network change ($reason)")
                        }
                    }
                }
            }
        }

        private fun initRunnables() {
            discoveryStopFallbackRunnable = Runnable {
                if (!disposed.get() && discoveryStopping) {
                    Log.w(TAG, "Timed out waiting for NSD onDiscoveryStopped; resetting discovery state")
                    activeDiscoveryListener = null
                    discoveryStarted = false
                    discoveryStopping = false
                    if (pendingDiscoveryRestart && shouldRunActiveNetworking()) {
                        pendingDiscoveryRestart = false
                        resolving.clear()
                        startDiscovery("restart after stop timeout")
                    }
                }
            }

            discoveryRestartRunnable = Runnable {
                performDiscoveryRestart(pendingRestartReason)
            }

            discoveryBurstTimeoutRunnable = Runnable {
                if (!disposed.get() && !visible && !desktopConnection.connected) {
                    discoveryWindowActive = false
                    stopDiscovery(reason = "background burst timeout", restartAfterStop = false)
                    updateMulticastLock("background burst timeout")
                    if (shouldRunActiveNetworking()) {
                        val delayMs = SyncPowerPolicy.discoveryRetryDelayMs(
                            activityVisible = false,
                            consecutiveEmptyCycles = consecutiveEmptyDiscoveryCycles,
                        )
                        consecutiveEmptyDiscoveryCycles += 1
                        scheduleDiscoveryRefresh(
                            reason = "background discovery backoff (cycle $consecutiveEmptyDiscoveryCycles)",
                            delayMs = delayMs,
                        )
                    }
                }
            }

            discoveryRefreshRunnable = Runnable {
                if (!disposed.get() && shouldRunActiveNetworking() && !desktopConnection.connected) {
                    if (visible) {
                        Log.d(TAG, "Refreshing NSD discovery while desktop is unavailable")
                        performDiscoveryRestart("periodic refresh while disconnected")
                    } else {
                        startBackgroundDiscoveryBurst("periodic backoff retry")
                    }
                }
            }

            heartbeatRunnable = Runnable {
                if (disposed.get() || !shouldRunActiveNetworking() || !desktopConnection.connected) {
                    return@Runnable
                }
                val targetName = desktopConnection.name
                val targetHost = desktopConnection.address
                val targetPort = desktopConnection.port
                if (targetHost.isBlank() || targetPort <= 0) {
                    markDisconnected(
                        reason = "empty desktop address during heartbeat",
                        detailText = "Desktop unreachable · searching for Windows PC...",
                        shouldRestartDiscovery = true,
                    )
                    return@Runnable
                }
                if (!heartbeatInFlight.compareAndSet(false, true)) {
                    Log.d(TAG, "Skipping heartbeat for $targetHost:$targetPort: previous heartbeat still in flight")
                    scheduleNextHeartbeat(NexusProtocol.HEARTBEAT_RETRY_INTERVAL_MS)
                    return@Runnable
                }

                val capturedConnectionGen = connectionGeneration
                val capturedNetworkEpoch = networkEpoch.get()

                Thread({
                    val matched = try {
                        NexusProtocol.sendNexusPing(
                            host = targetHost,
                            port = targetPort,
                            connectTimeoutMs = NexusProtocol.HEARTBEAT_CONNECT_TIMEOUT_MS,
                            readTimeoutMs = NexusProtocol.HEARTBEAT_READ_TIMEOUT_MS,
                            logger = ::logProtocolMessage,
                        )
                    } finally {
                        heartbeatInFlight.set(false)
                    }

                    mainHandler.post {
                        if (disposed.get()) return@post
                        if (
                            capturedNetworkEpoch != networkEpoch.get() ||
                            capturedConnectionGen != connectionGeneration ||
                            !desktopConnection.connected
                        ) {
                            Log.d(TAG, "Ignoring stale heartbeat result for $targetHost:$targetPort (matched=$matched)")
                            return@post
                        }

                        if (matched) {
                            if (consecutiveHeartbeatFailures > 0) {
                                Log.d(
                                    TAG,
                                    "Heartbeat recovered for $targetName ($targetHost:$targetPort) after $consecutiveHeartbeatFailures failure(s)"
                                )
                            }
                            consecutiveHeartbeatFailures = 0
                            if (shouldRunActiveNetworking()) {
                                scheduleNextHeartbeat(SyncPowerPolicy.heartbeatIntervalMs(visible))
                            }
                        } else {
                            consecutiveHeartbeatFailures += 1
                            Log.w(
                                TAG,
                                "Heartbeat failed ($consecutiveHeartbeatFailures/${NexusProtocol.HEARTBEAT_FAILURE_THRESHOLD}) for $targetName ($targetHost:$targetPort)"
                            )
                            evaluateNetworkState("heartbeat failure")
                            if (
                                capturedNetworkEpoch != networkEpoch.get() ||
                                !networkAvailable.get() ||
                                !desktopConnection.connected
                            ) {
                                return@post
                            }
                            if (consecutiveHeartbeatFailures >= NexusProtocol.HEARTBEAT_FAILURE_THRESHOLD) {
                                markDisconnected(
                                    reason = "heartbeat failed $consecutiveHeartbeatFailures/${NexusProtocol.HEARTBEAT_FAILURE_THRESHOLD}",
                                    detailText = "Desktop unreachable · searching for Windows PC...",
                                    shouldRestartDiscovery = true,
                                )
                            } else if (shouldRunActiveNetworking()) {
                                scheduleNextHeartbeat(NexusProtocol.HEARTBEAT_RETRY_INTERVAL_MS)
                            }
                        }
                    }
                }, "NEXUS-Heartbeat").start()
            }
        }

        private fun initRegistrationListener() {
            registrationListener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                    mainHandler.post {
                        registrationInFlight = false
                        registrationActive = true
                        localRegistrationStatus = "Registered as ${serviceInfo.serviceName}"
                        Log.d(
                            TAG,
                            "NSD registration succeeded: serviceName=${serviceInfo.serviceName}, port=$androidPort"
                        )
                        emitSnapshot()
                        if (pendingReregister && !disposed.get() && networkAvailable.get()) {
                            Log.d(TAG, "Executing deferred NSD re-registration")
                            try {
                                nsdManager.unregisterService(registrationListener)
                            } catch (e: Exception) {
                                pendingReregister = false
                                registrationActive = false
                                registrationStarted = false
                                Log.e(TAG, "Deferred NSD unregister failed", e)
                                registerAndroidService()
                            }
                        }
                    }
                }

                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    mainHandler.post {
                        registrationInFlight = false
                        registrationActive = false
                        registrationStarted = false
                        pendingReregister = false
                        localRegistrationStatus = "Android registration failed: $errorCode"
                        Log.e(
                            TAG,
                            "NSD registration failed: serviceName=${serviceInfo.serviceName}, errorCode=$errorCode"
                        )
                        emitSnapshot()
                    }
                }

                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                    mainHandler.post {
                        registrationActive = false
                        registrationStarted = false
                        localRegistrationStatus = "Android service unregistered"
                        Log.d(TAG, "NSD service unregistered: serviceName=${serviceInfo.serviceName}")
                        emitSnapshot()
                        if (pendingReregister && !disposed.get() && networkAvailable.get()) {
                            pendingReregister = false
                            registerAndroidService()
                        } else {
                            pendingReregister = false
                        }
                    }
                }

                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    mainHandler.post {
                        registrationActive = false
                        registrationStarted = false
                        val shouldReregister = pendingReregister
                        pendingReregister = false
                        localRegistrationStatus = "Android unregistration failed: $errorCode"
                        Log.e(
                            TAG,
                            "NSD unregistration failed: serviceName=${serviceInfo.serviceName}, errorCode=$errorCode"
                        )
                        emitSnapshot()
                        if (shouldReregister && !disposed.get() && networkAvailable.get()) {
                            registerAndroidService()
                        }
                    }
                }
            }
        }

        private fun logProtocolMessage(level: String, message: String, error: Throwable?) {
            when (level) {
                "d" -> Log.d(TAG, message)
                "w" -> Log.w(TAG, message, error)
                else -> Log.e(TAG, message, error)
            }
        }
    }

    private fun extractIpSignature(linkProperties: LinkProperties?): String {
        if (linkProperties == null) return ""
        return extractIpSignatureFromAddresses(
            linkProperties.linkAddresses.mapNotNull { it.address }
        )
    }

    private fun getHotspotIpSignature(): String {
        return try {
            val addresses = mutableListOf<InetAddress>()
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return ""
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                val name = iface.name?.lowercase() ?: continue
                val isWifiOrAp = name.startsWith("wlan") ||
                    name.startsWith("swlan") ||
                    name.startsWith("ap") ||
                    name.startsWith("softap")
                if (!isWifiOrAp || !iface.isUp || iface.isLoopback) continue
                val inetAddresses = iface.inetAddresses
                while (inetAddresses.hasMoreElements()) {
                    val addr = inetAddresses.nextElement()
                    if (addr is java.net.Inet4Address && addr.isSiteLocalAddress) {
                        addresses.add(addr)
                    }
                }
            }
            val sig = extractIpSignatureFromAddresses(addresses)
            if (sig.isNotEmpty()) "hotspot:$sig" else ""
        } catch (e: Exception) {
            Log.w(TAG, "Failed checking hotspot interfaces", e)
            ""
        }
    }

    @Suppress("DEPRECATION")
    private fun getInitialWifiNetworkMap(
        connectivityManager: ConnectivityManager,
    ): MutableMap<Network, String> {
        val result = mutableMapOf<Network, String>()
        try {
            for (network in connectivityManager.allNetworks) {
                val caps = connectivityManager.getNetworkCapabilities(network) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    val lp = connectivityManager.getLinkProperties(network)
                    result[network] = extractIpSignature(lp)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed inspecting initial Wi-Fi networks", e)
        }
        return result
    }
}
