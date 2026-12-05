package app.submarine

import app.submarine.core.HolidayMode
import app.submarine.core.VaultState
import app.submarine.core.CONVERSATION_PANEL_OPACITY
import app.submarine.core.conversationPanelOpacity
import app.submarine.net.reachabilityInterval
import app.submarine.ui.HistorySearchRow
import app.submarine.ui.findHistoryRows
import app.submarine.ui.holidayActive
import app.submarine.ui.scrollDateLabel
import app.submarine.ui.circleBubbleStrength
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.util.Locale

class ChatAndAppearanceTest {
    @Test fun conversationAppearanceDefaults() {
        val settings=VaultState()
        assertTrue(settings.attachmentInsideComposer)
        assertEquals("Пузырьки",settings.deliveryMode)
        assertTrue(settings.blurMessageBubbles)
    }

    @Test fun historySearchMatchesTextAndFileNamesInNewestFirstOrder() {
        val rows=listOf(HistorySearchRow("a","Вечер на море","IMG_0001.jpg",10),HistorySearchRow("b","Это море","Вечер.png",20))
        assertEquals(listOf("b","a"),findHistoryRows(rows," вечер   МОРЕ ").map {it.id})
        assertTrue(findHistoryRows(rows,"  ").isEmpty())
    }

    @Test fun holidayAutoUsesCalendarBoundaries() {
        assertFalse(holidayActive(HolidayMode.AUTO,LocalDate.of(2026,11,30)))
        assertTrue(holidayActive(HolidayMode.AUTO,LocalDate.of(2026,12,1)))
        assertTrue(holidayActive(HolidayMode.AUTO,LocalDate.of(2027,1,1)))
        assertTrue(holidayActive(HolidayMode.AUTO,LocalDate.of(2027,1,15)))
        assertFalse(holidayActive(HolidayMode.AUTO,LocalDate.of(2027,1,16)))
        assertTrue(holidayActive(HolidayMode.CUSTOM,LocalDate.of(2027,3,1)))
        assertFalse(holidayActive(HolidayMode.OFF,LocalDate.of(2027,1,1)))
    }

    @Test fun conversationPanelOpacityUsesTheLegacyHeaderUntilAUnifiedValueIsSaved() {
        val settings=VaultState(wallpaperPanelOpacity=mapOf("chat-top" to .7f,"group-top" to .2f,"chat-bottom" to .3f))
        assertEquals(.64f,VaultState().conversationPanelOpacity)
        assertEquals(.7f,settings.conversationPanelOpacity)
        assertEquals(0f,settings.copy(wallpaperPanelOpacity=settings.wallpaperPanelOpacity+(CONVERSATION_PANEL_OPACITY to 0f)).conversationPanelOpacity)
    }

    @Test fun reactiveBubblesAreSilentBelowTheNoiseFloorAndReachFullStrengthOnLoudAudio() {
        assertEquals(0f,circleBubbleStrength(.009f))
        assertTrue(circleBubbleStrength(.043f)>circleBubbleStrength(.018f))
        assertEquals(1f,circleBubbleStrength(.12f))
    }

    @Test fun reachabilityRetriesFailuresSoonerThanStableInternet() {
        assertEquals(listOf(60_000L,5_000L,10_000L,20_000L,30_000L), (0..4).map(::reachabilityInterval))
    }

    @Test fun scrollingDateNamesTodayYesterdayAndOlderDates() {
        val today=LocalDate.of(2026,12,3)
        val ru=Locale.forLanguageTag("ru")
        assertEquals("Сегодня",scrollDateLabel(today,today,ru))
        assertEquals("Вчера",scrollDateLabel(today.minusDays(1),today,ru))
        assertEquals("28 ноября",scrollDateLabel(LocalDate.of(2026,11,28),today,ru))
        assertEquals("31 декабря",scrollDateLabel(LocalDate.of(2025,12,31),today,ru))
    }
}
