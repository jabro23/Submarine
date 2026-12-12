package app.submarine

import app.submarine.data.LockStatus
import app.submarine.data.hideNotificationContent
import org.junit.Assert.*
import org.junit.Test

class NotificationLockPolicyTest {
    @Test fun previewsRespectTheSubmarineLock() {
        assertTrue(LockStatus().hideNotificationContent(appVisible=true))
        val unlocked=LockStatus(ready=true,enabled=true,locked=false)
        assertTrue(unlocked.copy(locked=true).hideNotificationContent(appVisible=true))
        assertTrue(unlocked.copy(covered=true).hideNotificationContent(appVisible=true))
        assertTrue(unlocked.hideNotificationContent(appVisible=false))
        assertFalse(unlocked.hideNotificationContent(appVisible=true))
        assertFalse(unlocked.copy(enabled=false).hideNotificationContent(appVisible=false))
    }
}
