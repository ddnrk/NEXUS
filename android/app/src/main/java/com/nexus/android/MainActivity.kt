package com.nexus.android

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.nexus.android.ui.theme.NEXUSTheme
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private val Background = Color(0xFF0D0D14)
private val CardColor = Color(0xFF191925)
private val Purple = Color(0xFF9275FF)
private val Muted = Color(0xFF9999AA)
private val Green = Color(0xFF4DD69A)
private val Red = Color(0xFFFF6B7A)

private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    return try {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        powerManager.isIgnoringBatteryOptimizations(context.packageName)
    } catch (_: Exception) {
        false
    }
}

private fun openBatteryOptimizationSettings(context: Context) {
    val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
        context.startActivity(intent)
    } catch (e: Exception) {
        Log.w("NEXUS", "Failed opening battery optimization settings", e)
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d("NEXUS", "MainActivity onCreate")
        enableEdgeToEdge()

        setContent {
            NEXUSTheme {
                NexusDashboard()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        Log.d("NEXUS", "MainActivity onStart")
    }

    override fun onResume() {
        super.onResume()
        Log.d("NEXUS", "MainActivity onResume")
    }

    override fun onPause() {
        super.onPause()
        Log.d("NEXUS", "MainActivity onPause")
    }

    override fun onStop() {
        super.onStop()
        Log.d("NEXUS", "MainActivity onStop")
    }

    override fun onDestroy() {
        Log.d(
            "NEXUS",
            "MainActivity onDestroy (isFinishing=$isFinishing, isChangingConfigurations=$isChangingConfigurations)"
        )
        super.onDestroy()
    }
}

@Composable
fun NexusDashboard() {
    var selectedTab by remember { mutableStateOf("Home") }

    val context = LocalContext.current
    val lifecycleOwner = context as? LifecycleOwner
    val view = LocalView.current

    val backgroundClipboardSupported = remember {
        SyncPowerPolicy.isBackgroundClipboardSupported(Build.VERSION.SDK_INT)
    }

    var syncSnapshot by remember {
        val enabled = NexusSyncService.isBackgroundSyncEnabled(context)
        mutableStateOf(
            SyncUiSnapshot(
                serviceRunning = false,
                backgroundSyncEnabled = enabled,
                desktopConnection = if (enabled) {
                    DesktopConnectionState()
                } else {
                    DesktopConnectionState(
                        status = ConnectionStatus.DISCONNECTED,
                        statusText = "Paused",
                        detailText = "Background sync paused.",
                    )
                },
                localRegistrationStatus = if (enabled) {
                    "Starting NEXUS sync service..."
                } else {
                    "Android service paused"
                },
                clipboardSyncStatus = if (enabled) {
                    "No clipboard sent yet."
                } else {
                    "Background sync is paused."
                },
                backgroundClipboardSupported = backgroundClipboardSupported,
            )
        )
    }

    var ignoringBatteryOpt by remember {
        mutableStateOf(isIgnoringBatteryOptimizations(context))
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        Log.d("NEXUS", "POST_NOTIFICATIONS granted=$granted")
    }

    fun requestNotificationPermissionIfNeeded() {
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val boundServiceRef = remember { AtomicReference<NexusSyncService?>(null) }
    val bindAndStartTrigger = remember { mutableStateOf<((Boolean) -> Unit)?>(null) }

    DisposableEffect(context, lifecycleOwner, view) {
        Log.d("NEXUS", "NexusDashboard DisposableEffect entered")

        val disposed = AtomicBoolean(false)
        var serviceBound = false

        lateinit var snapshotListener: (SyncUiSnapshot) -> Unit
        lateinit var serviceConnection: ServiceConnection

        fun unbindFromService() {
            val service = boundServiceRef.getAndSet(null)
            service?.removeSnapshotListener(snapshotListener)
            if (serviceBound) {
                serviceBound = false
                try {
                    context.unbindService(serviceConnection)
                } catch (_: Exception) {}
            }
        }

        snapshotListener = { snapshot ->
            if (!disposed.get()) {
                syncSnapshot = snapshot
                if (!snapshot.serviceRunning && !snapshot.backgroundSyncEnabled && serviceBound) {
                    unbindFromService()
                }
            }
        }

        serviceConnection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val localBinder = service as? NexusSyncService.LocalBinder ?: return
                val syncService = localBinder.getService()
                boundServiceRef.set(syncService)
                syncService.addSnapshotListener(snapshotListener)
                val isVisible = lifecycleOwner == null ||
                    lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                syncService.setActivityVisible(isVisible)
                Log.d("NEXUS", "Bound to NexusSyncService (activityVisible=$isVisible)")
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                Log.w("NEXUS", "Disconnected unexpectedly from NexusSyncService")
                boundServiceRef.set(null)
            }
        }

        fun ensureServiceStartedAndBound(forceStart: Boolean) {
            if (disposed.get()) return
            val enabled = if (forceStart) {
                true
            } else {
                NexusSyncService.isBackgroundSyncEnabled(context)
            }
            if (!enabled) return

            if (boundServiceRef.get() == null) {
                val started = if (forceStart) {
                    NexusSyncService.start(context)
                } else {
                    NexusSyncService.ensureStartedIfEnabled(context)
                }
                if (!started) {
                    syncSnapshot = syncSnapshot.copy(
                        serviceRunning = false,
                        desktopConnection = DesktopConnectionState(
                            status = ConnectionStatus.DISCONNECTED,
                            statusText = "Unavailable",
                            detailText = "Could not start foreground sync service.",
                        ),
                    )
                    return
                }
            }

            if (!serviceBound) {
                val bindIntent = Intent(context, NexusSyncService::class.java)
                try {
                    serviceBound = context.bindService(
                        bindIntent,
                        serviceConnection,
                        Context.BIND_AUTO_CREATE,
                    )
                } catch (e: Exception) {
                    Log.e("NEXUS", "Failed binding to NexusSyncService", e)
                }
            }
        }

        bindAndStartTrigger.value = { enabled ->
            if (enabled) {
                requestNotificationPermissionIfNeeded()
                ensureServiceStartedAndBound(forceStart = true)
            } else {
                val activeService = boundServiceRef.get()
                if (activeService != null) {
                    activeService.stopSyncFromUi()
                } else {
                    NexusSyncService.stop(context)
                    syncSnapshot = SyncUiSnapshot(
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
                }
            }
        }

        // Focus-based clipboard check remains active as a safety fallback (and
        // is required on Android 10+ where background clipboard reads are blocked).
        val windowFocusListener =
            ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
                if (hasFocus && !disposed.get()) {
                    Log.d("NEXUS", "Window regained focus; checking clipboard fallback")
                    boundServiceRef.get()?.checkClipboardNow("focus")
                }
            }

        val initialViewTreeObserver = view.viewTreeObserver
        if (initialViewTreeObserver.isAlive) {
            initialViewTreeObserver.addOnWindowFocusChangeListener(windowFocusListener)
            Log.d("NEXUS", "Window focus clipboard fallback listener registered")
        } else {
            Log.w("NEXUS", "ViewTreeObserver not alive; window focus clipboard fallback not registered")
        }

        val lifecycleObserver = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    if (!disposed.get()) {
                        ignoringBatteryOpt = isIgnoringBatteryOptimizations(context)
                        if (NexusSyncService.isBackgroundSyncEnabled(context)) {
                            ensureServiceStartedAndBound(forceStart = false)
                            boundServiceRef.get()?.setActivityVisible(true)
                        }
                    }
                }

                Lifecycle.Event.ON_RESUME -> {
                    if (!disposed.get()) {
                        ignoringBatteryOpt = isIgnoringBatteryOptimizations(context)
                    }
                }

                Lifecycle.Event.ON_STOP -> {
                    boundServiceRef.get()?.setActivityVisible(false)
                }

                else -> {}
            }
        }

        lifecycleOwner?.lifecycle?.addObserver(lifecycleObserver)

        if (NexusSyncService.isBackgroundSyncEnabled(context)) {
            requestNotificationPermissionIfNeeded()
            ensureServiceStartedAndBound(forceStart = false)
        }

        onDispose {
            disposed.set(true)
            bindAndStartTrigger.value = null
            lifecycleOwner?.lifecycle?.removeObserver(lifecycleObserver)
            val currentViewTreeObserver = view.viewTreeObserver
            if (currentViewTreeObserver.isAlive) {
                currentViewTreeObserver.removeOnWindowFocusChangeListener(windowFocusListener)
                Log.d("NEXUS", "Window focus clipboard fallback listener removed")
            }
            boundServiceRef.get()?.setActivityVisible(false)
            // Unbind only: NexusSyncService continues running in the background while enabled.
            unbindFromService()
            Log.d("NEXUS", "NexusDashboard DisposableEffect cleanup completed")
        }
    }

    val desktopConnection = syncSnapshot.desktopConnection
    val androidPort = syncSnapshot.androidPort
    val clipboardSyncStatus = syncSnapshot.clipboardSyncStatus
    val onToggleBackgroundSync: (Boolean) -> Unit = { enabled ->
        bindAndStartTrigger.value?.invoke(enabled)
    }

    Scaffold(
        containerColor = Background,
        bottomBar = {
            NavigationBar(
                containerColor = CardColor,
                contentColor = Color.White
            ) {
                listOf(
                    "Home" to "⌂",
                    "Devices" to "▣",
                    "Clipboard" to "▤",
                    "Settings" to "⚙"
                ).forEach { (name, symbol) ->
                    NavigationBarItem(
                        selected = selectedTab == name,
                        onClick = { selectedTab = name },
                        icon = {
                            Text(symbol, fontSize = 21.sp)
                        },
                        label = {
                            Text(name, fontSize = 10.sp)
                        },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = Purple,
                            selectedTextColor = Purple,
                            unselectedIconColor = Muted,
                            unselectedTextColor = Muted,
                            indicatorColor = Color(0xFF30294A)
                        )
                    )
                }
            }
        }
    ) { padding ->

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
        ) {

            Spacer(modifier = Modifier.height(24.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .background(Purple, RoundedCornerShape(13.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            "N",
                            color = Color.White,
                            fontSize = 25.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    Spacer(modifier = Modifier.width(11.dp))

                    Column {
                        Text(
                            "NEXUS",
                            color = Color.White,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 2.sp
                        )

                        Text(
                            "DEVICE ECOSYSTEM",
                            color = Muted,
                            fontSize = 8.sp,
                            letterSpacing = 1.5.sp
                        )
                    }
                }

                Spacer(modifier = Modifier.weight(1f))

                StatusBadge(
                    status = desktopConnection.status,
                    text = when {
                        !syncSnapshot.backgroundSyncEnabled && !syncSnapshot.serviceRunning -> "PAUSED"
                        desktopConnection.status == ConnectionStatus.CONNECTED -> "CONNECTED"
                        desktopConnection.status == ConnectionStatus.DISCONNECTED -> "DISCONNECTED"
                        else -> "SEARCHING"
                    }
                )
            }

            Spacer(modifier = Modifier.height(35.dp))

            when (selectedTab) {
                "Home" -> HomeContent(
                    syncSnapshot = syncSnapshot,
                    onDevicesClick = {
                        selectedTab = "Devices"
                    },
                    onClipboardClick = {
                        selectedTab = "Clipboard"
                    }
                )

                "Devices" -> DevicesContent(
                    desktopConnection = desktopConnection,
                    androidPort = androidPort
                )

                "Clipboard" -> OtherContent(
                    selectedTab = "Clipboard",
                    syncSnapshot = syncSnapshot,
                    ignoringBatteryOpt = ignoringBatteryOpt,
                    onToggleBackgroundSync = onToggleBackgroundSync,
                    onOpenBatterySettings = { openBatteryOptimizationSettings(context) },
                )

                "Settings" -> OtherContent(
                    selectedTab = "Settings",
                    syncSnapshot = syncSnapshot,
                    ignoringBatteryOpt = ignoringBatteryOpt,
                    onToggleBackgroundSync = onToggleBackgroundSync,
                    onOpenBatterySettings = { openBatteryOptimizationSettings(context) },
                )
            }

            Spacer(modifier = Modifier.height(25.dp))
        }
    }
}

@Composable
private fun StatusBadge(
    status: ConnectionStatus,
    text: String
) {
    val backgroundColor = when (status) {
        ConnectionStatus.CONNECTED -> Color(0xFF19392F)
        ConnectionStatus.DISCONNECTED -> Color(0xFF3A1E26)
        ConnectionStatus.SEARCHING -> Color(0xFF30294A)
    }
    val contentColor = when (status) {
        ConnectionStatus.CONNECTED -> Green
        ConnectionStatus.DISCONNECTED -> Red
        ConnectionStatus.SEARCHING -> Purple
    }

    Box(
        modifier = Modifier
            .background(backgroundColor, RoundedCornerShape(20.dp))
            .padding(horizontal = 11.dp, vertical = 7.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .background(contentColor, CircleShape)
            )

            Spacer(modifier = Modifier.width(6.dp))

            Text(
                text,
                color = contentColor,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun HomeContent(
    syncSnapshot: SyncUiSnapshot,
    onDevicesClick: () -> Unit,
    onClipboardClick: () -> Unit
) {
    val desktopConnection = syncSnapshot.desktopConnection
    val androidPort = syncSnapshot.androidPort
    val clipboardSyncStatus = syncSnapshot.clipboardSyncStatus
    val desktopConnected = desktopConnection.connected
    val desktopStatusColor = when (desktopConnection.status) {
        ConnectionStatus.CONNECTED -> Green
        ConnectionStatus.DISCONNECTED -> Red
        ConnectionStatus.SEARCHING -> Muted
    }
    val desktopDetailColor = when (desktopConnection.status) {
        ConnectionStatus.CONNECTED -> Green
        ConnectionStatus.DISCONNECTED -> Muted
        ConnectionStatus.SEARCHING -> Purple
    }
    val backgroundSyncLabel = when {
        !syncSnapshot.backgroundSyncEnabled && !syncSnapshot.serviceRunning -> "Paused"
        syncSnapshot.serviceRunning && syncSnapshot.backgroundClipboardSupported ->
            "Active (foreground service + focus fallback)"
        syncSnapshot.serviceRunning ->
            "Receive active (Android 10+ limits background copy reads)"
        else -> "Starting..."
    }

    Text(
        "YOUR CONNECTED WORLD",
        color = Purple,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 2.sp
    )

    Spacer(modifier = Modifier.height(12.dp))

    Text(
        "Everything,",
        color = Color.White,
        fontSize = 34.sp,
        fontWeight = FontWeight.Bold
    )

    Text(
        "connected.",
        color = Purple,
        fontSize = 34.sp,
        fontWeight = FontWeight.Bold
    )

    Spacer(modifier = Modifier.height(10.dp))

    Text(
        "One ecosystem. All your devices.",
        color = Muted,
        fontSize = 14.sp
    )

    Spacer(modifier = Modifier.height(27.dp))

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(17.dp),
        colors = CardDefaults.cardColors(containerColor = CardColor)
    ) {
        Column(modifier = Modifier.padding(17.dp)) {
            Text(
                "Windows connection",
                color = Color.White,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold
            )

            Spacer(modifier = Modifier.height(12.dp))

            Text(
                desktopConnection.statusText,
                color = desktopStatusColor,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium
            )

            if (desktopConnected && desktopConnection.address.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    "${desktopConnection.name} · ${desktopConnection.address}",
                    color = Muted,
                    fontSize = 12.sp
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                "Android listener: port $androidPort",
                color = Muted,
                fontSize = 11.sp
            )

            Spacer(modifier = Modifier.height(12.dp))

            Text(
                desktopConnection.detailText,
                color = desktopDetailColor,
                fontSize = 12.sp
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                "Background sync: $backgroundSyncLabel",
                color = if (syncSnapshot.serviceRunning) Green else Muted,
                fontSize = 11.sp
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                "Clipboard: $clipboardSyncStatus",
                color = Muted,
                fontSize = 11.sp
            )
        }
    }

    Spacer(modifier = Modifier.height(25.dp))

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        StatCard(
            modifier = Modifier.weight(1f),
            number = "01",
            label = "This device"
        )

        StatCard(
            modifier = Modifier.weight(1f),
            number = if (desktopConnected) "01" else "00",
            label = "Other devices"
        )
    }

    Spacer(modifier = Modifier.height(30.dp))

    SectionHeader(
        "Your devices",
        "View all",
        onDevicesClick
    )

    Spacer(modifier = Modifier.height(14.dp))

    DeviceCard(
        "This Android device",
        "Android companion",
        "This device",
        "▯",
        ConnectionStatus.CONNECTED
    )

    Spacer(modifier = Modifier.height(12.dp))

    DeviceCard(
        if (desktopConnected) desktopConnection.name else "Windows PC",
        "Windows computer",
        when (desktopConnection.status) {
            ConnectionStatus.CONNECTED -> "Connected"
            ConnectionStatus.DISCONNECTED -> "Disconnected"
            ConnectionStatus.SEARCHING -> "Searching"
        },
        "▣",
        desktopConnection.status
    )

    Spacer(modifier = Modifier.height(30.dp))

    SectionHeader("Quick actions", "", {})

    Spacer(modifier = Modifier.height(14.dp))

    QuickAction(
        "▤",
        "Universal clipboard",
        "Share text across your devices",
        onClipboardClick
    )

    Spacer(modifier = Modifier.height(12.dp))

    QuickAction(
        "⇄",
        "File transfer",
        "Send files between devices",
        {}
    )

    Spacer(modifier = Modifier.height(12.dp))

    QuickAction(
        "◈",
        "Device management",
        "Manage your ecosystem",
        onDevicesClick
    )
}

@Composable
private fun DevicesContent(
    desktopConnection: DesktopConnectionState,
    androidPort: Int
) {
    val desktopConnected = desktopConnection.connected

    Text(
        "Your devices",
        color = Color.White,
        fontSize = 30.sp,
        fontWeight = FontWeight.Bold
    )

    Spacer(modifier = Modifier.height(20.dp))

    DeviceCard(
        "This Android device",
        "NEXUS Android companion · Port $androidPort",
        "Active",
        "▯",
        ConnectionStatus.CONNECTED
    )

    Spacer(modifier = Modifier.height(12.dp))

    DeviceCard(
        if (desktopConnected) desktopConnection.name else "Windows PC",
        if (desktopConnected && desktopConnection.address.isNotEmpty()) desktopConnection.address else "Windows computer",
        desktopConnection.statusText,
        "▣",
        desktopConnection.status
    )
}

@Composable
fun StatCard(
    modifier: Modifier = Modifier,
    number: String,
    label: String
) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = CardColor)
    ) {
        Column(modifier = Modifier.padding(17.dp)) {
            Text(
                number,
                color = Purple,
                fontSize = 27.sp,
                fontWeight = FontWeight.Bold
            )

            Spacer(modifier = Modifier.height(7.dp))

            Text(
                label,
                color = Muted,
                fontSize = 11.sp
            )
        }
    }
}

@Composable
fun SectionHeader(
    title: String,
    action: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            title,
            color = Color.White,
            fontSize = 19.sp,
            fontWeight = FontWeight.Bold
        )

        Spacer(modifier = Modifier.weight(1f))

        if (action.isNotEmpty()) {
            Text(
                action,
                color = Purple,
                fontSize = 12.sp,
                modifier = Modifier.clickable { onClick() }
            )
        }
    }
}

@Composable
private fun DeviceCard(
    name: String,
    description: String,
    status: String,
    symbol: String,
    connectionStatus: ConnectionStatus
) {
    val statusColor = when (connectionStatus) {
        ConnectionStatus.CONNECTED -> Green
        ConnectionStatus.DISCONNECTED -> Red
        ConnectionStatus.SEARCHING -> Muted
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(17.dp),
        colors = CardDefaults.cardColors(containerColor = CardColor)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .background(
                        Color(0xFF30294A),
                        RoundedCornerShape(14.dp)
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    symbol,
                    color = Purple,
                    fontSize = 24.sp
                )
            }

            Spacer(modifier = Modifier.width(13.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    name,
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )

                Spacer(modifier = Modifier.height(4.dp))

                Text(
                    description,
                    color = Muted,
                    fontSize = 11.sp
                )
            }

            Text(
                status,
                color = statusColor,
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

@Composable
fun QuickAction(
    symbol: String,
    title: String,
    description: String,
    onClick: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() },
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = CardColor)
    ) {
        Row(
            modifier = Modifier.padding(17.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                symbol,
                color = Purple,
                fontSize = 25.sp
            )

            Spacer(modifier = Modifier.width(15.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    title,
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )

                Spacer(modifier = Modifier.height(4.dp))

                Text(
                    description,
                    color = Muted,
                    fontSize = 11.sp
                )
            }

            Text(
                "→",
                color = Purple,
                fontSize = 20.sp
            )
        }
    }
}

@Composable
private fun BackgroundSyncControlCard(
    syncSnapshot: SyncUiSnapshot,
    ignoringBatteryOpt: Boolean,
    onToggleBackgroundSync: (Boolean) -> Unit,
    onOpenBatterySettings: () -> Unit,
) {
    val toggleChecked = syncSnapshot.backgroundSyncEnabled || syncSnapshot.serviceRunning
    val subtitle = when {
        !toggleChecked -> "Paused. Tap switch or open notification controls to resume."
        syncSnapshot.backgroundClipboardSupported ->
            "Runs a foreground service with an ongoing notification so copies sync automatically."
        else ->
            "Android 10+ limits background clipboard reads. Receive works in background; send uses focus fallback."
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(17.dp),
        colors = CardDefaults.cardColors(containerColor = CardColor)
    ) {
        Column(modifier = Modifier.padding(17.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Background clipboard sync",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )

                    Spacer(modifier = Modifier.height(4.dp))

                    Text(
                        subtitle,
                        color = Muted,
                        fontSize = 12.sp
                    )
                }

                Spacer(modifier = Modifier.width(12.dp))

                Switch(
                    checked = toggleChecked,
                    onCheckedChange = onToggleBackgroundSync,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = Purple,
                    )
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            Text(
                text = if (ignoringBatteryOpt) {
                    "Battery optimization: Unrestricted"
                } else {
                    "Battery optimization: Optimized (may pause on Samsung One UI)"
                },
                color = if (ignoringBatteryOpt) Green else Muted,
                fontSize = 11.sp
            )

            if (!ignoringBatteryOpt) {
                Spacer(modifier = Modifier.height(8.dp))

                TextButton(
                    onClick = onOpenBatterySettings,
                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp)
                ) {
                    Text(
                        "Open battery optimization settings →",
                        color = Purple,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }
    }
}

@Composable
private fun OtherContent(
    selectedTab: String,
    syncSnapshot: SyncUiSnapshot,
    ignoringBatteryOpt: Boolean,
    onToggleBackgroundSync: (Boolean) -> Unit,
    onOpenBatterySettings: () -> Unit,
) {
    Text(
        selectedTab,
        color = Color.White,
        fontSize = 30.sp,
        fontWeight = FontWeight.Bold
    )

    Spacer(modifier = Modifier.height(12.dp))

    when (selectedTab) {
        "Clipboard" -> {
            Text(
                "Clipboard synchronization",
                color = Purple,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold
            )

            Spacer(modifier = Modifier.height(12.dp))

            Text(
                if (syncSnapshot.backgroundClipboardSupported) {
                    "Copy text anywhere on this Android device while background sync is enabled to send it to Windows automatically. Returning to NEXUS also runs a focus-based safety check."
                } else {
                    "Android 10+ restricts background clipboard reads. Incoming Windows clipboard updates still arrive in the background, and opening NEXUS triggers a focus-based send check."
                },
                color = Muted,
                fontSize = 14.sp
            )

            Spacer(modifier = Modifier.height(18.dp))

            BackgroundSyncControlCard(
                syncSnapshot = syncSnapshot,
                ignoringBatteryOpt = ignoringBatteryOpt,
                onToggleBackgroundSync = onToggleBackgroundSync,
                onOpenBatterySettings = onOpenBatterySettings,
            )

            Spacer(modifier = Modifier.height(14.dp))

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(17.dp),
                colors = CardDefaults.cardColors(containerColor = CardColor)
            ) {
                Column(modifier = Modifier.padding(17.dp)) {
                    Text(
                        "Latest clipboard status",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    Text(
                        syncSnapshot.clipboardSyncStatus,
                        color = Muted,
                        fontSize = 13.sp
                    )
                }
            }
        }

        "Settings" -> {
            Text(
                "Manage your NEXUS preferences.",
                color = Muted,
                fontSize = 14.sp
            )

            Spacer(modifier = Modifier.height(18.dp))

            BackgroundSyncControlCard(
                syncSnapshot = syncSnapshot,
                ignoringBatteryOpt = ignoringBatteryOpt,
                onToggleBackgroundSync = onToggleBackgroundSync,
                onOpenBatterySettings = onOpenBatterySettings,
            )
        }
    }
}
