package com.sangiorgisrl.screenlink.ui

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The notification permission is only asked where it has a purpose and only
 * once. Asking at app start was the bug; this pins the replacement rule.
 */
class NotificationPermissionPolicyTest {

    @Test
    fun `older Android has no runtime permission to ask for`() {
        assertFalse(NotificationPermissionPolicy.shouldAsk(sdkInt = 32, granted = false, askedBefore = false))
    }

    @Test
    fun `an already granted permission is never asked again`() {
        assertFalse(NotificationPermissionPolicy.shouldAsk(sdkInt = 33, granted = true, askedBefore = false))
    }

    @Test
    fun `a previous refusal is respected`() {
        assertFalse(NotificationPermissionPolicy.shouldAsk(sdkInt = 33, granted = false, askedBefore = true))
    }

    @Test
    fun `the first session on Android 13 or newer asks once`() {
        assertTrue(NotificationPermissionPolicy.shouldAsk(sdkInt = 33, granted = false, askedBefore = false))
        assertTrue(NotificationPermissionPolicy.shouldAsk(sdkInt = 35, granted = false, askedBefore = false))
    }
}
