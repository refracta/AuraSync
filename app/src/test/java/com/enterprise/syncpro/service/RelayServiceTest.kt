package com.enterprise.syncpro.service

import com.enterprise.syncpro.data.DeviceRole
import com.enterprise.syncpro.network.TransferLiveTelemetry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayServiceTest {
    private val sender = DeviceRole.PRIMARY_SENDER
    private val idle = TransferLiveTelemetry()

    @Test
    fun idleSenderWatchesOnlyWhenInstantCaptureIsEnabled() {
        assertTrue(idle.needsRelayService(sender, instantCapture = true))
        assertFalse(idle.needsRelayService(sender, instantCapture = false))
    }

    @Test
    fun transfersAndHubStillRunWithInstantCaptureDisabled() {
        assertTrue(idle.needsRelayService(DeviceRole.SECONDARY_HUB, instantCapture = false))
        assertTrue(idle.copy(isRunning = true).needsRelayService(sender, false))
        assertTrue(idle.copy(isPaused = true, queuedFileCount = 1).needsRelayService(sender, false))
        assertTrue(idle.copy(completedSessionFiles = 1).needsRelayService(sender, false))
    }
}
