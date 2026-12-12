package app.submarine.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioPlayheadPreferenceTest {
    @Test fun playheadDefaultsToHiddenWhenNoPreferenceWasSaved() {
        assertFalse(codec.decodeFromString<VaultState>("{}").showAudioPlayhead)
    }

    @Test fun keepsTheEnabledPlayheadInSavedProfiles() {
        assertTrue(codec.decodeFromString<VaultState>("""{"showAudioPlayhead":true}""").showAudioPlayhead)
    }
}
