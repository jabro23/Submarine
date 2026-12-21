package app.submarine.core

enum class DirectMessagePriority { WEBRTC, YGGDRASIL, AUTO }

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
