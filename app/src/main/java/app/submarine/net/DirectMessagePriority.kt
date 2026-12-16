package app.submarine.net

import app.submarine.core.DirectMessagePriority

internal fun DirectMessagePriority.prefersYggdrasil(directWebRtc:Boolean):Boolean =
    this==DirectMessagePriority.YGGDRASIL || this==DirectMessagePriority.AUTO && !directWebRtc

internal suspend fun sendPreferredDirectMessage(
    priority:DirectMessagePriority,webRtc:suspend ()->Boolean,yggdrasil:suspend ()->Boolean,directWebRtc:Boolean=false
):Boolean = if(priority.prefersYggdrasil(directWebRtc)) yggdrasil() || webRtc() else webRtc() || yggdrasil()
