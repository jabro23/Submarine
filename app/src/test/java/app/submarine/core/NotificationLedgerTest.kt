package app.submarine.core

import org.junit.Assert.*
import org.junit.Test

class NotificationLedgerTest {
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
