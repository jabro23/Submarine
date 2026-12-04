package app.submarine

import app.submarine.net.historyPacketTime
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DiskHistoryTimeTest {
    @Test fun onlyOlderMessagePacketsAreRestoredAsHistory() {
        val cutoff=Instant.parse("2026-12-04T08:00:00Z").toEpochMilli()
        val packet="55361354-f3f8-45d7-9c18-ab23cb00f233.meta"
        assertEquals(cutoff-1000,historyPacketTime(packet,"2026-12-04T10:59:59+03:00",cutoff))
        assertEquals(cutoff,historyPacketTime(packet,"2026-12-04T08:00:00Z",cutoff))
        assertNull(historyPacketTime(packet,"2026-12-04T08:00:01Z",cutoff))
        assertNull(historyPacketTime(packet,"invalid",cutoff))
        assertNull(historyPacketTime("ack-"+packet,"2026-12-04T07:59:59Z",cutoff))
        assertNull(historyPacketTime("call-"+packet,"2026-12-04T07:59:59Z",cutoff))
    }
}
