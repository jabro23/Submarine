package app.submarine.net

import org.junit.Assert.assertEquals
import org.junit.Test

class YggdrasilRouteHistoryTest {
    private val first="key:"+"a".repeat(64)
    private val second="key:"+"b".repeat(64)
    private val contacts=setOf("first","second")

    @Test fun bestConfirmedRoutesComeFirstAndExpire() {
        val now=1_000_000L
        val history=listOf(
            YggdrasilRouteSuccess("first",first,now-30L,3),
            YggdrasilRouteSuccess("second",second,now-10L,1),
            YggdrasilRouteSuccess("removed",first,now-1L,30)
        )
        assertEquals(listOf(first,second),confirmedYggdrasilRoutes(history,contacts,now).map { it.destination })
        assertEquals(emptyList<YggdrasilRouteSuccess>(),confirmedYggdrasilRoutes(history,contacts,now+49*60*60_000L))
    }

    @Test fun confirmedAddressChangeReplacesOldAddressAndResetsScore() {
        val now=1_000_000L
        val history=listOf(YggdrasilRouteSuccess("first",first,now-10L,3))
        assertEquals(history,rememberYggdrasilRoute(history,contacts,"first",first,now))
        assertEquals(
            listOf(YggdrasilRouteSuccess("first",second,now,1)),
            rememberYggdrasilRoute(history,contacts,"first",second,now)
        )
    }
}
