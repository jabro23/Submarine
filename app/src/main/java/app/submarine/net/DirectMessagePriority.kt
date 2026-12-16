package app.submarine.net

import app.submarine.core.DirectMessagePriority

internal suspend fun sendPreferredDirectMessage(
    priority:DirectMessagePriority,webRtc:suspend ()->Boolean,yggdrasil:suspend ()->Boolean
):Boolean = when(priority) {
    DirectMessagePriority.WEBRTC -> webRtc() || yggdrasil()
    DirectMessagePriority.YGGDRASIL -> yggdrasil() || webRtc()
}
