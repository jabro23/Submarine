package app.submarine.core

import kotlinx.serialization.Serializable

@Serializable
enum class MessageRoute { DISK, WEBRTC, LAN, WEBRTC_RELAY, YGGDRASIL }

@Serializable
enum class DirectMessagePriority { WEBRTC, YGGDRASIL, AUTO }

@Serializable
data class ChatIdlePolicy(val closedMinutes:Int=4,val openMinutes:Int=15) {
    internal fun normalized():ChatIdlePolicy {
        val closed=closedMinutes.coerceIn(1,30)
        return ChatIdlePolicy(closed,openMinutes.coerceIn(closed,30))
    }

    internal fun withPeer(peer:ChatIdlePolicy?):ChatIdlePolicy {
        val local=normalized()
        val remote=peer?.normalized() ?: return local
        return ChatIdlePolicy(maxOf(local.closedMinutes,remote.closedMinutes),maxOf(local.openMinutes,remote.openMinutes))
    }
}

@Serializable
data class UnreadReaction(val message:String,val actor:String,val emoji:String)

internal fun VaultState.withReactionUpdate(chat:String,message:String,actor:String,previous:String?,current:String?):VaultState {
    val before=previous.reactionSet()
    val after=current.reactionSet()
    if(before==after) return this
    val retained=unreadReactions[chat].orEmpty().filterNot {
        it.message==message && it.actor==actor && it.emoji !in after
    }
    val added=(after-before).map { UnreadReaction(message,actor,it) }
    return withUnreadReactions(chat,(retained+added).takeLast(512))
}

internal fun VaultState.withUnreadReactions(chat:String,remaining:List<UnreadReaction>):VaultState =
    copy(unreadReactions=if(remaining.isEmpty()) unreadReactions-chat else unreadReactions+(chat to remaining))

internal fun VaultState.migrateConversationChrome():VaultState =
    if(conversationChromeMigrated) this
    else copy(conversationChrome=ConversationChrome.FLOATING,conversationChromeMigrated=true)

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
