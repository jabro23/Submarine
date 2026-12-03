package app.submarine

import app.submarine.net.diskRetryDelayMillis
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

class DiskRetryDelayTest {
    @Test fun supportsSecondsAndHttpDates() {
        val now = Instant.parse("2026-12-03T18:00:00Z").toEpochMilli()
        assertEquals(17_000L, diskRetryDelayMillis("17", now))
        assertEquals(45_000L, diskRetryDelayMillis("Thu, 03 Dec 2026 18:00:45 GMT", now))
        assertEquals(1_000L, diskRetryDelayMillis("Thu, 03 Dec 2026 17:00:00 GMT", now))
        assertEquals(30_000L, diskRetryDelayMillis(null, now))
        assertEquals(30_000L, diskRetryDelayMillis("invalid", now))
    }
}
