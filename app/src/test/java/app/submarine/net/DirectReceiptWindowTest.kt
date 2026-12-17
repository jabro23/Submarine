package app.submarine.net

import org.junit.Assert.*
import org.junit.Test

class DirectReceiptWindowTest {
    @Test fun lateReceiptStaysValidAfterTheThreeSecondSendSlotCloses() {
        val receipts=DirectReceiptWindow()
        receipts.record("sent",1000L)
        receipts.expire(5000L)
        assertTrue(receipts.accepts("sent",5000L))
        assertFalse(receipts.accepts("never-sent",5000L))
        receipts.remove("sent")
        assertFalse(receipts.accepts("sent",5000L))
    }
}
