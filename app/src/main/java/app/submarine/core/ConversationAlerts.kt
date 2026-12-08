package app.submarine.core

import kotlinx.serialization.Serializable

@Serializable
enum class MessageRoute { DISK, WEBRTC, LAN, WEBRTC_RELAY }

@Serializable
data class ConversationAlert(
    val silent: Boolean = false,
    val disabled: Boolean = false,
    val mutedUntil: Long = 0
) {
    fun suppress(now: Long) = disabled || mutedUntil > now
}

internal fun VaultState.unreadGroupLines(group: SubGroup): List<GroupLine> {
    val ids = groupUnread[group.id].orEmpty()
    return if (ids.isEmpty()) emptyList() else group.lines.filter { it.id in ids && it.id !in group.hiddenLines }
}
