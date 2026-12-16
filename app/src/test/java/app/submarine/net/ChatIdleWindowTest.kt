package app.submarine.net

import app.submarine.core.ChatIdlePolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatIdleWindowTest {
    @Test fun bothPeersUseTheLargerSettingIndependentlyForEachChatState() {
        val first=ChatIdlePolicy(closedMinutes=4,openMinutes=30)
        val second=ChatIdlePolicy(closedMinutes=10,openMinutes=15)
        for((local,remote) in listOf(first to second,second to first)) {
            val closed=ChatIdleWindow(0)
            assertFalse(closed.expired(599_999,false,false,local,remote))
            assertTrue(closed.expired(600_000,false,false,local,remote))
            val open=ChatIdleWindow(0)
            assertFalse(open.expired(1_799_999,false,true,local,remote))
            assertTrue(open.expired(1_800_000,false,true,local,remote))
        }
    }

    @Test fun eitherOpenChatKeepsConnectionUntilFifteenMinutesOfInactivity() {
        for(localOpen in listOf(false,true)) {
            val window=ChatIdleWindow(0)
            assertFalse(window.expired(240_000,localOpen,!localOpen))
            assertFalse(window.expired(899_999,localOpen,!localOpen))
            assertTrue(window.expired(900_000,localOpen,!localOpen))
        }
    }

    @Test fun closingBothChatsAllowsFourMoreMinutesWithTheSameIdleLimit() {
        val window=ChatIdleWindow(0)
        assertFalse(window.expired(360_000,true,false))
        assertFalse(window.expired(420_000,false,false))
        assertFalse(window.expired(659_999,false,false))
        assertTrue(window.expired(660_000,false,false))

        val lateClose=ChatIdleWindow(0)
        assertFalse(lateClose.expired(700_000,false,true))
        assertFalse(lateClose.expired(800_000,false,false))
        assertTrue(lateClose.expired(900_000,false,false))
    }

    @Test fun aDeliveredMessageRestartsTheIdleWindow() {
        val window=ChatIdleWindow(0)
        assertFalse(window.expired(230_000,false,false))
        window.activity(230_000)
        assertFalse(window.expired(469_999,false,false))
        assertTrue(window.expired(470_000,false,false))
    }
}
