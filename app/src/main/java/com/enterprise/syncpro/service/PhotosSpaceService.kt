package com.enterprise.syncpro.service

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.enterprise.syncpro.data.DeviceRole
import com.enterprise.syncpro.data.DiagnosticLogEntity
import com.enterprise.syncpro.data.SyncDatabase
import com.enterprise.syncpro.data.VaultManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

class PhotosSpaceService : AccessibilityService() {
    companion object {
        const val PHOTOS_PACKAGE = "com.google.android.apps.photos"
        private const val WORK_NAME = "hourly-google-photos-space"
        internal var connected: PhotosSpaceService? = null
            private set

        internal fun isSelected(context: Context): Boolean {
            val selected = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            val name = ComponentName(context, PhotosSpaceService::class.java)
            return selected.orEmpty().split(':').any { ComponentName.unflattenFromString(it) == name }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var cleanupJob: Job? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        connected = this
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            WORK_NAME, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<PhotosSpaceWorker>(1, TimeUnit.HOURS).build()
        )
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (connected === this) connected = null
        cleanupJob?.cancel()
        // Android can temporarily unbind an enabled service. Preserve its existing hourly schedule.
        if (!isSelected(this)) WorkManager.getInstance(this).cancelUniqueWork(WORK_NAME)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (connected === this) connected = null
        scope.cancel()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    private fun AccessibilityNodeInfo.control(id: String): AccessibilityNodeInfo? =
        findAccessibilityNodeInfosByViewId("$PHOTOS_PACKAGE:id/$id").singleOrNull()?.takeIf { it.isVisibleToUser }

    internal fun startScheduledCleanup() {
        if (cleanupJob?.isActive == true) return
        cleanupJob = scope.launch {
            if (VaultManager.getInstance(applicationContext).loadedDeviceRole() != DeviceRole.SECONDARY_HUB) return@launch
            val message = try {
                runCleanup()
            } catch (error: SecurityException) {
                "Android denied access to the cleanup screen"
            }
            Log.i("AuraSyncPhotosSpace", message)
            SyncDatabase.getInstance(applicationContext).syncDao().insertLog(
                DiagnosticLogEntity(level = "INFO", tag = "PhotosSpace", message = message)
            )
        }
    }

    private suspend fun runCleanup(): String {
        val lock = getSystemService(KeyguardManager::class.java)
        if (lock.isKeyguardLocked && lock.isDeviceSecure) return "Deferred while hub is securely locked"
        // Keep the Photos confirmation visible on hubs with a short display timeout.
        @Suppress("DEPRECATION")
        val screen = getSystemService(PowerManager::class.java).newWakeLock(
            PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "AuraSync:PhotosSpace"
        )
        screen.acquire(65_000)
        return try {
            runPhotosScreen()
        } finally {
            if (screen.isHeld) screen.release()
        }
    }

    private suspend fun runPhotosScreen(): String {
        startActivity(Intent(this, PhotosSpaceLauncher::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val deadline = SystemClock.elapsedRealtime() + 60_000
        var requested: String? = null
        while (SystemClock.elapsedRealtime() < deadline && connected === this) {
            delay(500)
            val root = rootInActiveWindow ?: continue
            if (root.packageName != PHOTOS_PACKAGE) continue
            val completed = root.control("free_up_space_completed_title")?.text?.toString()
            if (!completed.isNullOrBlank() && root.control("done_button") != null) {
                root.control("done_button")?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                return "Google Photos: $completed"
            }
            val title = root.control("title")?.text?.toString() ?: continue
            val safety = root.control("safetyTip")?.text?.toString().orEmpty()
            val button = root.control("free_up_button")
            val label = button?.text?.toString().orEmpty()
            if (requested == null && VaultManager.getInstance(this).deviceRole.value == DeviceRole.SECONDARY_HUB &&
                button != null && button.isEnabled && button.isClickable &&
                PhotosSpaceLabels.canConfirm(title, safety, label)) {
                if (button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) requested = label
            } else if (requested == null && PhotosSpaceLabels.nothingToFree(title)) {
                root.control("close_button")?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                return "Google Photos has no eligible copies"
            }
        }
        return requested?.let { "Requested cleanup ($it); completion screen not observed" }
            ?: "No recognized Google Photos cleanup action"
    }
}

internal object PhotosSpaceLabels {
    private val amount = Regex("""(?:기기에서 )?여유 공간 ([0-9.,]+)\s*(?:[KMGT]?B|바이트) 확보|Free up ([0-9.,]+)\s*(?:[KMGT]?B|bytes?)""", RegexOption.IGNORE_CASE)

    private val englishBackupNotice = Regex(
        """^(?:These items|Items) (?:are|have been) (?:already )?safely backed up\b""", RegexOption.IGNORE_CASE
    )

    fun canConfirm(title: String, safety: String, label: String): Boolean {
        val cleanup = title == "이 기기의 여유 공간 확보" || title.equals("Free up space on this device", true) ||
            title.equals("Free up space", true)
        val backedUp = safety.startsWith("이 항목은 선택한 화질로 이미 안전하게 백업되었습니다.") ||
            englishBackupNotice.containsMatchIn(safety.trim())
        val match = amount.matchEntire(label.replace('\u00a0', ' ').trim())
        return cleanup && backedUp && match != null && match.value.any { it in '1'..'9' }
    }

    fun nothingToFree(title: String): Boolean =
        title == "공간 확보가 필요한 항목이 없습니다." || title.equals("Nothing to free up", true)
}

class PhotosSpaceWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.Main) {
        // Android may stop the scheduler job as the display wakes. The bound service owns the UI session.
        val service = PhotosSpaceService.connected
        if (service == null && PhotosSpaceService.isSelected(applicationContext)) return@withContext Result.retry()
        service?.startScheduledCleanup()
        Result.success()
    }
}
