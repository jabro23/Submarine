package app.submarine

import org.junit.Assert.assertEquals
import org.junit.Test

class StatusEmojiTest {
    @Test fun showsFirstThreeWholeEmojiInStatusOrder() {
        assertEquals("", statusEmoji("В сети до 18:00 #1"))
        assertEquals(" 🌊", statusEmoji("На связи 🌊"))
        assertEquals(" 👍🏽🇷🇺👨‍👩‍👧‍👦", statusEmoji("Привет 👍🏽 из 🇷🇺 с семьёй 👨‍👩‍👧‍👦 🌊"))
        assertEquals(" 1️⃣🔥🔥", statusEmoji("1️⃣ 🔥🔥 🔥"))
    }
}
