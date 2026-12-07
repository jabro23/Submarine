package app.submarine

import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.newId
import app.submarine.net.DiskReceipts
import org.junit.Assert.*
import org.junit.Test

class DiskReceiptsTest {
    @Test fun migratedReceiptsGrowPastTheOldLimitAndRemainScopedToTheirMailbox() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val name="disk-receipts-test-${newId()}.db"
        try {
            DiskReceipts(context,name).use { receipts ->
                receipts.open("first",(1..20_000).mapTo(hashSetOf()) { "packet-$it" })
                receipts.record("packet-20001")
                assertTrue("packet-1" in receipts)
                assertTrue("packet-20001" in receipts)
                receipts.open("second",emptySet())
                assertFalse("packet-20001" in receipts)
            }
            DiskReceipts(context,name).use { receipts ->
                receipts.open("first",emptySet())
                assertTrue("packet-1" in receipts)
                assertTrue("packet-20001" in receipts)
                receipts.clear()
                receipts.open("first",emptySet())
                assertFalse("packet-1" in receipts)
            }
        } finally { context.deleteDatabase(name) }
    }
}
