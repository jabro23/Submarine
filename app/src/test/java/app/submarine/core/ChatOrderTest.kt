package app.submarine.core

import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatOrderTest {
    @Test fun mixedOrderSurvivesReloadAndMembershipChanges() {
        val order=listOf("alice","group-a","bob","group-b")
        val stored=codec.decodeFromString<VaultState>(codec.encodeToString(VaultState(chatOrder=order)))
        assertEquals(order,orderedChatKeys(listOf("group-b","group-a","alice","bob"),stored.chatOrder))
        assertEquals(listOf("alice","group-a","group-b","carol"),orderedChatKeys(listOf("group-a","group-b","alice","carol"),stored.chatOrder))
        assertEquals(listOf("alice","bob"),orderedChatKeys(listOf("bob","alice"),stored.chatOrder))
    }

    @Test fun existingProfilesKeepTheirInitialListOrder() {
        val visible=listOf("group-a","alice","bob")
        assertEquals(visible,orderedChatKeys(visible,codec.decodeFromString<VaultState>("{}").chatOrder))
    }

    @Test fun savedChatVisibilityDefaultsToShownAndSurvivesReload() {
        val legacy=codec.decodeFromString<VaultState>("{}")
        assertTrue(legacy.showSavedChat)
        val hidden=legacy.copy(showSavedChat=false,chatOrder=listOf("alice","group-a"))
        val restored=codec.decodeFromString<VaultState>(codec.encodeToString(hidden))
        assertFalse(restored.showSavedChat)
        assertEquals(hidden.chatOrder,restored.chatOrder)
    }
}
