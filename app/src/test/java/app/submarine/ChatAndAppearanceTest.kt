package app.submarine

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.luminance
import app.submarine.core.HolidayMode
import app.submarine.core.GlassHighlight
import app.submarine.core.ConversationChrome
import app.submarine.core.ConnectionBezelRange
import app.submarine.core.ContactFolder
import app.submarine.core.HeaderEqualizerEffect
import app.submarine.core.VaultState
import app.submarine.core.CONVERSATION_PANEL_OPACITY
import app.submarine.core.conversationPanelOpacity
import app.submarine.core.codec
import app.submarine.core.migrateConversationChrome
import app.submarine.core.nextUnreadChat
import app.submarine.core.unreadChatNavigationOrder
import app.submarine.core.reactionChoices
import app.submarine.core.withReactionUpdate
import app.submarine.core.withUnreadReactions
import app.submarine.net.reachabilityInterval
import app.submarine.net.ConnectionUptime
import app.submarine.net.ServiceAccess
import app.submarine.ui.HistorySearchRow
import app.submarine.ui.findHistoryRows
import app.submarine.ui.holidayActive
import app.submarine.ui.scrollDateLabel
import app.submarine.ui.circleBubbleStrength
import app.submarine.ui.joinedWallpaperSampleOrigin
import app.submarine.ui.lazyScrollItemCoordinate
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.util.Locale

class ChatAndAppearanceTest {
    @Test fun popupButtonFillSeparatesFromBothLightAndDarkPanels() {
        val samples=listOf(
            androidx.compose.ui.graphics.Color(0xff1d3035) to androidx.compose.ui.graphics.Color(0xffedf5f7),
            androidx.compose.ui.graphics.Color(0xfff0f4f6) to androidx.compose.ui.graphics.Color(0xff181e24)
        )
        for((panel,ink) in samples) {
            val fill=app.submarine.ui.popupControlFill(panel.copy(alpha=.86f),ink)
            assertEquals(1f,fill.alpha,0f)
            assertTrue(kotlin.math.abs(fill.luminance()-panel.luminance())>.035f)
            val lighter=maxOf(fill.luminance(),ink.luminance())
            val darker=minOf(fill.luminance(),ink.luminance())
            assertTrue((lighter+.05f)/(darker+.05f)>=4.5f)
        }
    }

    @Test fun messageTintsKeepLegacyDefaultsAndPersistIndependently() {
        val legacy=codec.decodeFromString<VaultState>("{}")
        assertEquals(-1,legacy.outgoingBubbleTint)
        assertEquals(-1,legacy.incomingBubbleTint)
        val custom=legacy.copy(outgoingBubbleTint=0x3177dc,incomingBubbleTint=0xcc527b)
        val saved=codec.encodeToString(VaultState.serializer(),custom)
        val restored=codec.decodeFromString<VaultState>(saved)
        assertEquals(custom.outgoingBubbleTint,restored.outgoingBubbleTint)
        assertEquals(custom.incomingBubbleTint,restored.incomingBubbleTint)
        assertFalse(codec.encodeToString(VaultState.serializer(),legacy).contains("BubbleTint"))
    }

    @Test fun scrollThumbCountsTheSpaceAfterTheLastChatRow() {
        val edgePositions=listOf(301,321,361,381).map { edge ->
            lazyScrollItemCoordinate(index=19,offset=300,size=1,viewportEdge=edge,before=0,after=80)
        }
        assertTrue(edgePositions.zipWithNext().all { (first,second) -> first<second })
        assertTrue(edgePositions[2]<20f)
        assertEquals(20f,edgePositions.last(),.001f)
        assertEquals(0f,lazyScrollItemCoordinate(index=0,offset=0,size=50,viewportEdge=-20,before=20,after=8),.001f)
    }

    @Test fun unreadChatJumpFollowsCategoryOrderAndWrapsPastVisibleCards() {
        val folders=listOf(
            ContactFolder("work","Work","📁",setOf("group","carol"),listOf("group")),
            ContactFolder("friends","Friends","📁",setOf("carol","bob")))
        val order=unreadChatNavigationOrder(listOf("bob","carol","alice","group"),listOf("bob","alice"),folders)
        assertEquals(listOf("alice","group","carol","bob"),order)
        assertEquals("group",nextUnreadChat(order,setOf("group","carol","bob"),null))
        assertEquals("carol",nextUnreadChat(order,setOf("alice","carol","bob"),"group"))
        assertEquals("bob",nextUnreadChat(order,setOf("alice","bob"),"carol"))
        assertEquals("alice",nextUnreadChat(order,setOf("alice","group"),"bob"))
        assertNull(nextUnreadChat(order,emptySet(),"alice"))
    }

    @Test fun anUpgradeSelectsModernChromeOnlyOnce() {
        val upgraded=VaultState(conversationChrome=ConversationChrome.CLASSIC).migrateConversationChrome()
        assertEquals(ConversationChrome.FLOATING,upgraded.conversationChrome)
        val chosen=upgraded.copy(conversationChrome=ConversationChrome.CLASSIC)
        assertSame(chosen,chosen.migrateConversationChrome())
    }

    @Test fun unreadReactionsCountAdditionsAndDiscardRemovedReactions() {
        val (first,second)=reactionChoices
        val unread=VaultState().withReactionUpdate("chat","message","actor",null,first)
        assertEquals(listOf(first),unread.unreadReactions.getValue("chat").map { it.emoji })
        val read=unread.withUnreadReactions("chat",emptyList())
        val later=read.withReactionUpdate("chat","message","actor",first,"$first $second")
        assertEquals(listOf(second),later.unreadReactions.getValue("chat").map { it.emoji })
        assertTrue(later.withReactionUpdate("chat","message","actor","$first $second",first).unreadReactions.isEmpty())
    }

    @Test fun connectionTimeSurvivesAHandoverButResetsAfterTenSecondsOffline() {
        val connected=ConnectionUptime().observe(ServiceAccess.GOOGLE,1000L)
        val handover=connected.observe(ServiceAccess.CHECKING,2000L)
            .observe(ServiceAccess.UNREACHABLE,3000L).observe(ServiceAccess.DISK_ONLY,9000L)
        assertEquals(8000L,handover.elapsed(9000L))
        val interrupted=handover.observe(ServiceAccess.UNREACHABLE,10_000L)
        assertEquals(18_999L,interrupted.elapsed(19_999L))
        assertNull(interrupted.elapsed(20_000L))
        assertEquals(500L,interrupted.observe(ServiceAccess.GOOGLE,21_000L).elapsed(21_500L))
    }

    @Test fun resettingTheBezelDoesNotResetTheConnection() {
        val connected=ConnectionUptime().observe(ServiceAccess.GOOGLE,1000L)
        val resetAt=4_000L
        assertEquals(0L,connected.bezelElapsed(resetAt,resetAt))
        val transferred=connected.observe(ServiceAccess.DISK_ONLY,5_000L)
        assertEquals(5_000L,transferred.elapsed(6_000L))
        assertEquals(2_000L,transferred.bezelElapsed(6_000L,resetAt))
        val offline=transferred.observe(ServiceAccess.UNREACHABLE,7_000L)
        assertNull(offline.bezelElapsed(17_000L,resetAt))
        val reconnected=offline.observe(ServiceAccess.GOOGLE,18_000L)
        assertEquals(500L,reconnected.bezelElapsed(18_500L,resetAt))
    }

    @Test fun conversationAppearanceDefaults() {
        val settings=codec.decodeFromString<VaultState>("{}")
        assertTrue(settings.attachmentInsideComposer)
        assertEquals("Пузырьки",settings.deliveryMode)
        assertTrue(settings.blurMessageBubbles)
        assertFalse(settings.contactSubmarineRim)
        assertTrue(settings.contactSubmarineTimer)
        assertEquals(ConnectionBezelRange.HOURS_3,settings.connectionBezelRange)
        assertTrue(settings.contactSubmarineShine)
        assertFalse(settings.contactSubmarinePorthole)
        assertEquals(ConversationChrome.FLOATING,settings.conversationChrome)
        assertTrue(settings.glassOutline)
        assertEquals(GlassHighlight.VOLUME,settings.glassHighlight)
    }

    @Test fun audioHeaderSettingsDefaultOnAndKeepExplicitChoices() {
        val defaults=codec.decodeFromString<VaultState>("{}")
        assertTrue(defaults.showHeaderEqualizer)
        assertEquals(.80f,defaults.headerEqualizerIntensity)
        assertEquals(3f,defaults.headerEqualizerBlur)
        assertTrue(defaults.showHeaderTrackDetails)
        assertFalse(defaults.showHeaderTrackBitrate)
        assertEquals(HeaderEqualizerEffect.SHIMMER,defaults.headerEqualizerEffect)
        val settings=defaults.copy(showHeaderEqualizer=false,headerEqualizerBlur=8f,
            showHeaderTrackDetails=false,showHeaderTrackBitrate=true,headerEqualizerEffect=HeaderEqualizerEffect.WAVE)
        assertEquals(settings,codec.decodeFromString<VaultState>(codec.encodeToString(VaultState.serializer(),settings)))
    }

    @Test fun mergedGlassKeepsItsSamplingGridFixedToTheWallpaper() {
        val wallpaper=Offset(3f,5f)
        val message=Rect(21f,31f,101f,151f)
        assertEquals(Offset(21f,31f),joinedWallpaperSampleOrigin(message,wallpaper))
        assertEquals(Offset(21f,31f),joinedWallpaperSampleOrigin(message.translate(Offset(0f,1f)),wallpaper))
        assertEquals(Offset(21f,33f),joinedWallpaperSampleOrigin(message.translate(Offset(0f,2f)),wallpaper))
        assertEquals(Offset(21f,29f),joinedWallpaperSampleOrigin(message.translate(Offset(0f,-1f)),wallpaper))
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
        assertEquals(.62f,VaultState().conversationPanelOpacity)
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
