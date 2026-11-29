package com.enterprise.syncpro.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingTokenTest {
    private val hub = PairingToken("pixel", "Pixel Hub", "", "photos.example", 49210, "", "")

    @Test fun hubQrIsOnlyUsedForTheHubRoleOnItsOwnDevice() {
        assertEquals(DeviceRole.SECONDARY_HUB, hub.roleOnDevice("pixel"))
        assertEquals(DeviceRole.PRIMARY_SENDER, hub.roleOnDevice("phone"))
    }

    @Test fun remoteOnlyPairingKeepsItsSingleConfiguredDestination() {
        assertTrue(hub.remoteHostOnly)
        assertEquals(listOf("photos.example"), hub.configuredHosts)
    }
}
