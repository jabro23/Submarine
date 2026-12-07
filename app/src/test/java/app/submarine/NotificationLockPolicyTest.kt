package app.submarine

import app.submarine.data.LockStatus
import app.submarine.data.hideNotificationContent
import org.junit.Assert.*
import org.junit.Test

class NotificationLockPolicyTest {
    @Test fun previewsRequireAnUnlockedDeviceAndVisibleProtectedApp() {
        assertTrue(LockStatus().hideNotificationContent(deviceLocked=false,appVisible=true))
        val unlocked=LockStatus(ready=true,enabled=true,locked=false)
        assertTrue(unlocked.copy(locked=true).hideNotificationContent(deviceLocked=false,appVisible=true))
        assertTrue(unlocked.copy(covered=true).hideNotificationContent(deviceLocked=false,appVisible=true))
        assertTrue(unlocked.hideNotificationContent(deviceLocked=true,appVisible=true))
        assertTrue(unlocked.hideNotificationContent(deviceLocked=false,appVisible=false))
        assertFalse(unlocked.hideNotificationContent(deviceLocked=false,appVisible=true))
        assertFalse(unlocked.copy(enabled=false).hideNotificationContent(deviceLocked=false,appVisible=false))
    }
}
