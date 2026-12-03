package com.enterprise.syncpro.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import android.util.Log
import androidx.core.app.NotificationCompat
import com.enterprise.syncpro.data.DeviceRole
import com.enterprise.syncpro.data.VaultManager
import com.enterprise.syncpro.media.MediaAndQrEngine
import com.enterprise.syncpro.network.NetworkAndSafetyMonitor
import com.enterprise.syncpro.network.RelayTransferEngine
import com.enterprise.syncpro.network.TransferLiveTelemetry
import com.enterprise.syncpro.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal fun TransferLiveTelemetry.needsRelayService(role: DeviceRole, instantCapture: Boolean): Boolean =
    role == DeviceRole.SECONDARY_HUB || instantCapture || isRunning || queuedFileCount > 0 || completedSessionFiles > 0

class HubForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var vault: VaultManager
    private lateinit var relayEngine: RelayTransferEngine
    private lateinit var networkMonitor: NetworkAndSafetyMonitor
    private lateinit var notificationManager: NotificationManager

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var watchdogJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        vault = VaultManager.getInstance(applicationContext)
        relayEngine = RelayTransferEngine.getInstance(applicationContext)
        networkMonitor = NetworkAndSafetyMonitor.getInstance(applicationContext)
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        createNotificationChannels()
        initializeHardwareLocks()
        registerMediaStoreInstantCaptureObserver()

        relayEngine.onLowStorageEmergencyCallback = {
            postLowStorageEmergencyNotification()
        }

        ensureForegroundNotification()

        observeRoleAndTelemetry()
        startHardwareSafetyWatchdog()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SERVICE -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
                notificationManager.cancel(NOTIFICATION_ID_FOREGROUND)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TRIGGER_IMMEDIATE_SCAN -> {
                ensureForegroundNotification()
                serviceScope.launch {
                    val buckets = vault.enabledBuckets.value
                    val weight = vault.devicePriorityWeight.value
                    val tasks = MediaAndQrEngine.scanEnabledBucketsForRelay(
                        applicationContext,
                        buckets,
                        weight
                    )
                    relayEngine.enqueueTasks(tasks, isUrgentInstantUpload = false)
                }
            }
            else -> {
                ensureForegroundNotification()
            }
        }
        return START_STICKY
    }

    private fun ensureForegroundNotification() {
        val state = relayEngine.telemetry.value
        val isHub = vault.deviceRole.value == DeviceRole.SECONDARY_HUB
        val watching = !isHub && vault.instantCaptureSync.value
        val isSyncActive = state.isRunning || state.queuedFileCount > 0
        val isSyncPaused = state.isPaused && (state.queuedFileCount > 0 || state.isRunning)
        val isSyncCompleted = !watching && state.completedSessionFiles > 0 && state.queuedFileCount == 0 && !state.isRunning

        val roleLabel = if (isHub) "Secondary Hub (Receiver)" else "Primary Node (Sender)"
        val progressPercent = (state.activeFileProgress * 100f).roundToInt().coerceIn(0, 100)
        val speedFormatted = String.format(java.util.Locale.US, "%.2f MB/s", state.currentSpeedMbps)
        val bodyText = when {
            isSyncCompleted -> "Sync Completed • ${state.completedSessionFiles} files transferred"
            isSyncPaused -> "Sync Paused • Queue: ${state.queuedFileCount}"
            state.isRunning && state.activeFileName != "Idle" -> "${state.activeFileName} • $speedFormatted • Queue: ${state.queuedFileCount}"
            isHub -> "Hub Ready • Listening on TCP :${NetworkAndSafetyMonitor.DEFAULT_HUB_PORT}"
            watching && !isSyncActive -> "Watching selected folders for new photos and videos"
            else -> state.statusBanner
        }

        val notification = buildTelemetryNotification(
            title = if (isSyncCompleted) "AuraSync • Sync Completed" else "AuraSync • $roleLabel",
            statusText = bodyText,
            progress = progressPercent,
            isIndeterminate = !isSyncActive && !isSyncPaused && !isSyncCompleted,
            isPaused = isSyncPaused,
            isCompleted = isSyncCompleted
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID_FOREGROUND,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID_FOREGROUND, notification)
        }
    }

    private fun observeRoleAndTelemetry() {
        serviceScope.launch {
            vault.loadedDeviceRole()
            vault.deviceRole.collectLatest { role ->
                if (role == DeviceRole.SECONDARY_HUB) {
                    networkMonitor.stopMdnsDiscovery()
                    relayEngine.startSecondaryHubServer(NetworkAndSafetyMonitor.DEFAULT_HUB_PORT)
                } else {
                    relayEngine.stopSecondaryHubServer()
                    networkMonitor.startMdnsDiscovery(vault.pairingToken.value)
                }
            }
        }

        serviceScope.launch {
            vault.loadedDeviceRole()
            combine(relayEngine.telemetry, vault.deviceRole, vault.instantCaptureSync) { state, role, instant ->
                Triple(state, role, instant)
            }.collectLatest { (state, role, instant) ->
                updateHardwareLocks()
                if (!state.needsRelayService(role, instant)) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    ensureForegroundNotification()
                }
            }
        }
    }

    private fun startHardwareSafetyWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = serviceScope.launch {
            while (isActive) {
                updateHardwareLocks()
                val safety = networkMonitor.evaluateHardwareSafetyGuards(
                    batteryCutoff = vault.batteryCutoffPercent.value
                )
                if (safety.isLowStorageTripped && vault.deviceRole.value == DeviceRole.SECONDARY_HUB) {
                    postLowStorageEmergencyNotification()
                }
                delay(15_000L)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun initializeHardwareLocks() {
        runCatching {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "SyncPro::UnstoppableRelayWakeLock"
            ).apply {
                setReferenceCounted(false)
            }

            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wifiManager.createWifiLock(lockMode, "SyncPro::HighPerfWifiLock").apply {
                setReferenceCounted(false)
            }
        }
    }

    @Synchronized
    private fun updateHardwareLocks() {
        val active = vault.deviceRole.value == DeviceRole.SECONDARY_HUB || relayEngine.telemetry.value.isRunning
        wakeLock?.let { lock ->
            if (active && !lock.isHeld) lock.acquire(12 * 60 * 60 * 1000L)
            else if (!active && lock.isHeld) lock.release()
        }
        wifiLock?.let { lock ->
            if (active && !lock.isHeld) lock.acquire()
            else if (!active && lock.isHeld) lock.release()
        }
    }

    private fun registerMediaStoreInstantCaptureObserver() {
        val changes = Channel<Unit>(Channel.CONFLATED)
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                if (vault.deviceRole.value == DeviceRole.PRIMARY_SENDER && vault.instantCaptureSync.value) {
                    changes.trySend(Unit)
                }
            }
        }
        serviceScope.launch {
            vault.loadedDeviceRole()
            val volumes = mutableSetOf("external")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                volumes += MediaStore.getExternalVolumeNames(applicationContext)
            }
            // Providers can publish a collection notification on the physical volume or its aggregate alias.
            val uris = buildSet {
                add(Uri.parse("content://${MediaStore.AUTHORITY}"))
                for (volume in volumes) {
                    add(MediaStore.Images.Media.getContentUri(volume))
                    add(MediaStore.Video.Media.getContentUri(volume))
                    add(MediaStore.Files.getContentUri(volume))
                }
            }
            try {
                for (uri in uris) contentResolver.registerContentObserver(uri, true, observer)
                if (vault.deviceRole.value == DeviceRole.PRIMARY_SENDER && vault.instantCaptureSync.value) {
                    relayEngine.logEvent("INFO", "InstantCapture", "Camera watcher started")
                }
                changes.trySend(Unit)
                var lastQueued = emptyMap<String, Pair<Long, Long>>()
                for (change in changes) {
                    if (vault.deviceRole.value != DeviceRole.PRIMARY_SENDER || !vault.instantCaptureSync.value) continue
                    delay(350)
                    val recent = MediaAndQrEngine.queryRecentCaptures(applicationContext)
                    if (vault.deviceRole.value != DeviceRole.PRIMARY_SENDER || !vault.instantCaptureSync.value) continue
                    val buckets = vault.enabledBuckets.value
                    val selected = recent.filter { task -> buckets.any { it.equals(task.bucketName, ignoreCase = true) } }
                    val versions = selected.associate { it.filePath to (it.fileSize to it.lastModified) }
                    val newCaptures = selected.filter { lastQueued[it.filePath] != versions[it.filePath] }
                    lastQueued = versions
                    if (newCaptures.isNotEmpty()) {
                        relayEngine.enqueueTasks(newCaptures, isUrgentInstantUpload = true)
                        relayEngine.logEvent("INFO", "InstantCapture", "Queued ${newCaptures.size} recent captures from selected folders")
                    }
                }
            } catch (e: SecurityException) {
                relayEngine.logEvent("ERROR", "InstantCapture", "Cannot watch MediaStore: ${e.javaClass.simpleName}")
            } finally {
                contentResolver.unregisterContentObserver(observer)
                changes.close()
            }
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val relayChannel = NotificationChannel(
                CHANNEL_ID_RELAY,
                "AuraSync 24/7 Relay Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Live transfer telemetry and interactive relay controls"
                setShowBadge(false)
            }

            val emergencyChannel = NotificationChannel(
                CHANNEL_ID_EMERGENCY,
                "AuraSync Storage & Safety Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Critical alerts when Hub storage drops below 1GB"
                enableVibration(true)
            }

            notificationManager.createNotificationChannel(relayChannel)
            notificationManager.createNotificationChannel(emergencyChannel)
        }
    }

    private fun buildTelemetryNotification(
        title: String,
        statusText: String,
        progress: Int,
        isIndeterminate: Boolean,
        isPaused: Boolean,
        isCompleted: Boolean = false
    ): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            100,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val syncNowIntent = Intent(this, SyncNotificationReceiver::class.java).apply {
            action = SyncNotificationReceiver.ACTION_SYNC_NOW
        }
        val syncNowPending = PendingIntent.getBroadcast(
            this, 101, syncNowIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val pauseResumeIntent = Intent(this, SyncNotificationReceiver::class.java).apply {
            action = SyncNotificationReceiver.ACTION_PAUSE_RESUME
        }
        val pauseResumePending = PendingIntent.getBroadcast(
            this, 102, pauseResumeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopSyncIntent = Intent(this, SyncNotificationReceiver::class.java).apply {
            action = SyncNotificationReceiver.ACTION_STOP_SYNC
        }
        val stopSyncPending = PendingIntent.getBroadcast(
            this, 103, stopSyncIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val exitIntent = Intent(this, SyncNotificationReceiver::class.java).apply {
            action = SyncNotificationReceiver.ACTION_EXIT
        }
        val exitPending = PendingIntent.getBroadcast(
            this, 104, exitIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val isTransferring = relayEngine.telemetry.value.isRunning && relayEngine.telemetry.value.queuedFileCount > 0
        val pauseActionLabel = if (isPaused) "Resume" else "Pause"

        val builder = NotificationCompat.Builder(this, CHANNEL_ID_RELAY)
            .setSmallIcon(if (isCompleted) android.R.drawable.stat_sys_upload_done else android.R.drawable.stat_sys_upload)
            .setContentTitle(title)
            .setContentText(statusText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(statusText))
            .setContentIntent(contentPendingIntent)
            .setOngoing(!isCompleted)
            .setAutoCancel(isCompleted)
            .setOnlyAlertOnce(true)

        if (isCompleted) {
            builder.setProgress(0, 0, false)
            builder.addAction(android.R.drawable.ic_lock_power_off, "Exit", exitPending)
        } else {
            builder.setProgress(100, progress, isIndeterminate)
            if (isTransferring) {
                builder.addAction(android.R.drawable.ic_media_pause, pauseActionLabel, pauseResumePending)
                builder.addAction(android.R.drawable.ic_delete, "Stop", stopSyncPending)
            } else {
                builder.addAction(android.R.drawable.ic_popup_sync, "Sync Now", syncNowPending)
            }
            builder.addAction(android.R.drawable.ic_lock_power_off, "Exit", exitPending)
        }

        return builder.build()
    }

    private fun postLowStorageEmergencyNotification() {
        val alert = NotificationCompat.Builder(this, CHANNEL_ID_EMERGENCY)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("Emergency: Hub Free Storage Below 1 GB")
            .setContentText("Incoming media transfers are automatically blocked to prevent system corruption. Free up space on Secondary Hub.")
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    "Secondary Hub available storage has dropped below the 1 GB safety floor. " +
                            "AuraSync has paused incoming payloads until Google Photos Free-Up-Space is run."
                )
            )
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()

        notificationManager.notify(NOTIFICATION_ID_EMERGENCY, alert)
    }

    override fun onDestroy() {
        watchdogJob?.cancel()
        relayEngine.stopSecondaryHubServer()
        networkMonitor.stopMdnsDiscovery()
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID_RELAY = "sync_pro_relay_channel"
        const val CHANNEL_ID_EMERGENCY = "sync_pro_emergency_channel"
        const val NOTIFICATION_ID_FOREGROUND = 4901
        const val NOTIFICATION_ID_EMERGENCY = 4902

        const val ACTION_START_SERVICE = "com.enterprise.syncpro.ACTION_START_SERVICE"
        const val ACTION_STOP_SERVICE = "com.enterprise.syncpro.ACTION_STOP_SERVICE"
        const val ACTION_TRIGGER_IMMEDIATE_SCAN = "com.enterprise.syncpro.ACTION_TRIGGER_IMMEDIATE_SCAN"

        fun startOrUpdate(context: Context, action: String = ACTION_START_SERVICE) {
            val vault = VaultManager.getInstance(context)
            val relay = RelayTransferEngine.getInstance(context)
            if (action == ACTION_START_SERVICE &&
                !relay.telemetry.value.needsRelayService(vault.deviceRole.value, vault.instantCaptureSync.value)
            ) {
                return
            }

            val intent = Intent(context, HubForegroundService::class.java).apply {
                this.action = action
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                Log.w("AuraSync", "Could not start relay service for action $action", e)
            }
        }
    }
}

class SyncNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val relayEngine = RelayTransferEngine.getInstance(context)
        when (intent?.action) {
            ACTION_SYNC_NOW -> {
                relayEngine.setPaused(false)
                HubForegroundService.startOrUpdate(
                    context,
                    HubForegroundService.ACTION_TRIGGER_IMMEDIATE_SCAN
                )
            }
            ACTION_PAUSE_RESUME -> {
                relayEngine.togglePause()
            }
            ACTION_STOP_SYNC -> {
                relayEngine.clearQueueAndStop()
            }
            ACTION_EXIT -> {
                runCatching {
                    context.stopService(Intent(context, HubForegroundService::class.java))
                    relayEngine.clearQueueAndStop()
                    relayEngine.stopSecondaryHubServer()
                    val networkMonitor = NetworkAndSafetyMonitor.getInstance(context)
                    networkMonitor.stopMdnsDiscovery()
                    val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    notificationManager.cancelAll()
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        android.os.Process.killProcess(android.os.Process.myPid())
                    }, 500)
                }
            }
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                val pending = goAsync()
                val app = context.applicationContext
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        VaultManager.getInstance(app).loadedDeviceRole()
                        HubForegroundService.startOrUpdate(app)
                        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
                            SyncWorkers.scheduleDailyAutomatedSync(app)
                        }
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }

    companion object {
        const val ACTION_SYNC_NOW = "com.enterprise.syncpro.ACTION_SYNC_NOW"
        const val ACTION_PAUSE_RESUME = "com.enterprise.syncpro.ACTION_PAUSE_RESUME"
        const val ACTION_STOP_SYNC = "com.enterprise.syncpro.ACTION_STOP_SYNC"
        const val ACTION_EXIT = "com.enterprise.syncpro.ACTION_EXIT"
    }
}
