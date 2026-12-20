package app.submarine.net

internal data class CallPresence(val online:Boolean,val direct:Boolean)

internal fun LinkState?.confirmedDirectForCall():Boolean =
    this!=null && connected && (viaYggdrasil || lastLanActivity>0 || internetDetails?.relayed==false)

internal fun callPresence(call:CallState, participant:String, directChat:Boolean):CallPresence {
    val primary=call.continuingWith?.id ?: call.peer
    val additional=call.member?.id==participant && participant!=primary
    val online=call.phase==CallPhase.ACTIVE && (participant==primary || additional && call.memberOnline)
    val direct=if(online) {
        if(additional) call.memberViaRelay==false else call.viaYggdrasil || call.viaRelay==false
    } else directChat
    return CallPresence(online,direct)
}

internal fun CallState.primaryMember()=continuingWith ?: RoomMember(peer,"")
