package com.enterprise.syncpro.service

import android.app.Activity
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager

/** Wakes the dedicated hub for the Photos activity. Never requests a PIN or unlock gesture. */
class PhotosSpaceLauncher : Activity() {
    private var opening = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
    }

    override fun onPostResume() {
        super.onPostResume()
        if (opening) return
        opening = true
        val lock = getSystemService(KeyguardManager::class.java)
        when {
            !lock.isKeyguardLocked -> openPhotos()
            lock.isDeviceSecure -> finish()
            else -> lock.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = openPhotos()
                override fun onDismissCancelled() = finish()
                override fun onDismissError() = finish()
            })
        }
    }

    private fun openPhotos() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://photos.google.com/link/freeupspace"))
                .setPackage(PhotosSpaceService.PHOTOS_PACKAGE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            // Photos must handle this link itself. The worker records an unavailable screen.
        } finally {
            finish()
        }
    }
}
