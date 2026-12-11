package app.submarine

import app.submarine.core.MorseTimeline
import app.submarine.core.RADIOGRAM_PREFIX
import app.submarine.core.chatPreview
import app.submarine.core.radiogramText
import app.submarine.ui.ComposerMode
import app.submarine.ui.RadioSpeed
import app.submarine.ui.composerModes
import app.submarine.ui.nextComposerMode
import org.junit.Assert.*
import org.junit.Test

class RadiogramTest {
    @Test fun composerCyclesOnlyThroughAvailableModes() {
        val modes=composerModes(voice=true,video=true,radio=true)
        assertEquals(ComposerMode.VIDEO,nextComposerMode(modes,ComposerMode.VOICE))
        assertEquals(ComposerMode.RADIO,nextComposerMode(modes,ComposerMode.VIDEO))
        assertEquals(ComposerMode.VOICE,nextComposerMode(modes,ComposerMode.RADIO))
        val noCamera=composerModes(voice=true,video=false,radio=true)
        assertEquals(ComposerMode.RADIO,nextComposerMode(noCamera,ComposerMode.VOICE))
        val editing=composerModes(voice=true,video=true,radio=false)
        assertEquals(ComposerMode.VOICE,nextComposerMode(editing,ComposerMode.VIDEO))
        assertEquals(1000,RadioSpeed.FASTER.elapsed(1500))
        assertEquals(RadioSpeed.FASTER,RadioSpeed.NORMAL.next())
        assertEquals(RadioSpeed.DOUBLE,RadioSpeed.FASTER.next())
        assertEquals(RadioSpeed.NORMAL,RadioSpeed.DOUBLE.next())
        assertEquals(750,RadioSpeed.DOUBLE.elapsed(1500))
    }

    @Test fun timingAndAlphabets() {
        val timeline=MorseTimeline.encode("А E")
        assertEquals(listOf(".-","."),timeline.letters.map { it.code })
        assertEquals(listOf(0 to 80,160 to 400,960 to 1040),timeline.pulses.map { it.start to it.end })
        assertEquals(1040,timeline.duration)
        assertEquals(240,MorseTimeline.encode("EE").letters.zipWithNext().single().let { (a,b) -> b.start-a.end })
        assertNull(timeline.pulseAt(80))
        assertNull(timeline.lastLetterAt(399))
        assertEquals(1,timeline.lastLetterAt(400)?.textEnd)
        assertEquals(listOf(".----",".-.-.-"),MorseTimeline.encode("1.").letters.map { it.code })
        assertEquals(listOf(".","......"),MorseTimeline.encode("Е.").letters.map { it.code })
    }

    @Test fun unicodeRemainsIntactAndUnsupportedSymbolsAreSilent() {
        val text="е\u0308👩‍🚀\nA"
        val timeline=MorseTimeline.encode(text)
        assertEquals(listOf(".","",".-"),timeline.letters.map { it.code })
        val emoji=timeline.letters[1]
        assertEquals("👩‍🚀",text.substring(emoji.textStart,emoji.textEnd))
        assertNull(timeline.pulseAt(emoji.start))
        assertEquals(text.length,timeline.lastLetterAt(timeline.duration)?.textEnd)
    }

    @Test fun compatibilityAndPreview() {
        val wire=RADIOGRAM_PREFIX+"Не показывать в уведомлении"
        assertEquals("Не показывать в уведомлении",radiogramText(wire))
        assertEquals("Радиограмма",chatPreview(wire,null))
        assertNull(radiogramText("Обычный текст"))
        assertEquals("Обычный текст",chatPreview("Обычный текст",null))
    }
}
