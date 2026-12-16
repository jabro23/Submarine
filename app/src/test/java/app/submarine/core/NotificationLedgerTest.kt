package app.submarine.core

import org.junit.Assert.*
import org.junit.Test

class NotificationLedgerTest {
    @Test fun delayedHistoryDoesNotAlertAgainWithAnAlreadyShownHeadline() {
        val ledger=NotificationLedger("")
        val headline="shown-message"
        ledger.record(listOf(headline))
        val restored=NotificationLedger(ledger.serialize())
        val delayed=listOf("delayed-message",headline)
        assertEquals(NotificationPresentation.SILENT,restored.presentation(delayed,true,false,headline))
        assertEquals(NotificationPresentation.SILENT,restored.presentation(delayed,false,false,headline))
        val newHeadline="new-message"
        assertEquals(NotificationPresentation.ALERT,restored.presentation(delayed+newHeadline,true,false,newHeadline))
    }

    @Test fun dismissedAlertsStayDismissedAfterRestart() {
        val ledger=NotificationLedger("")
        val old=listOf("first","second")
        assertEquals(NotificationPresentation.ALERT,ledger.presentation(old,false,false))
        ledger.record(old)
        val restored=NotificationLedger(ledger.serialize())
        assertEquals(NotificationPresentation.SKIP,restored.presentation(old,false,false))
        assertEquals(NotificationPresentation.SILENT,restored.presentation(old,true,false))
        assertEquals(NotificationPresentation.ALERT,restored.presentation(old+"third",true,false))
    }

    @Test fun installingTheLedgerSilentlyAdoptsAnExistingNotification() {
        val ledger=NotificationLedger(null,2)
        ledger.migratePreviouslyReceived(listOf("old-dismissed"))
        assertEquals(NotificationPresentation.SKIP,ledger.presentation(listOf("old-dismissed"),false,false))
        assertEquals(NotificationPresentation.SILENT,ledger.presentation(listOf("already-visible"),true,false))
        ledger.record(listOf("already-visible"))
        ledger.persisted()
        assertEquals(NotificationPresentation.ALERT,ledger.presentation(listOf("new"),true,false))
        ledger.record(listOf("new","last"))
        assertEquals("new\nlast",ledger.serialize())
    }
}
