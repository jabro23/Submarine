package app.submarine.core

import org.junit.Assert.assertEquals
import org.junit.Test

class GroupLineOrderTest {
    @Test fun deliveryOrderDoesNotOverrideMessageTime() {
        val first=GroupLine("z","peer","Sender","First",1_000L)
        val second=GroupLine("a","peer","Sender","Second",1_001L)
        assertEquals(listOf(first,second),groupTimelineRows(listOf(second,first)).flatten())
        val group=SubGroup("group","admin","Family",setOf("admin"),lines=listOf(first,second))
        assertEquals(1_002L,nextGroupLineTime(group,now=1_000L))
    }
}
