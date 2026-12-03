package app.submarine

import app.submarine.net.currentCloudProfileFiles
import org.junit.Assert.assertEquals
import org.junit.Test

class CloudProfileSelectionTest {
    private val live="00000000-0000-0000-0000-000000000000.bin"
    private val fresh="00000000-1000-1100-1110-111111111111.bin"
    private val old="00000000-2000-2200-2220-222222222222.meta"

    @Test fun recentAvatarSnapshotTakesPriorityOverAnOlderOnlinePulse() {
        assertEquals(setOf(fresh),currentCloudProfileFiles(listOf(fresh,live,old),
            mapOf(fresh to "2026-12-03T10:01:00Z",live to "2026-12-03T10:00:00Z",old to "2026-12-03T09:00:00Z")))
    }

    @Test fun laterPulseCanStillUpdateOnlineState() {
        assertEquals(setOf(fresh,live),currentCloudProfileFiles(listOf(live,fresh,old),
            mapOf(fresh to "2026-12-03T10:01:00Z",live to "2026-12-03T10:02:00Z",old to "2026-12-03T09:00:00Z")))
        assertEquals(setOf(live),currentCloudProfileFiles(listOf(live),emptyMap()))
    }
}
