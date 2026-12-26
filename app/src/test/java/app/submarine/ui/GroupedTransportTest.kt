package app.submarine.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class GroupedTransportTest {
    @Test fun queuedTailDoesNotInheritPreviousRoute() {
        val disk=MessageTransportMarker.YANDEX
        val direct=MessageTransportMarker.DIRECT
        assertEquals(emptyList<MessageTransportMarker>(),confirmedRunRoutes(emptyList()) { listOf(disk) })
        assertEquals(listOf(disk,direct),confirmedRunRoutes(listOf(direct)) { listOf(disk,disk,direct) })
    }
}
