package app.submarine.net

import app.submarine.core.ChatIdlePolicy

internal class ChatIdleWindow(connectedAt:Long) {
    private var lastActivity=connectedAt
    private var bothClosedSince:Long?=connectedAt

    fun activity(now:Long) {
        lastActivity=now
    }

    fun expired(now:Long,localOpen:Boolean,remoteOpen:Boolean,
        localPolicy:ChatIdlePolicy=ChatIdlePolicy(),remotePolicy:ChatIdlePolicy?=null):Boolean {
        val policy=localPolicy.withPeer(remotePolicy)
        if(localOpen || remoteOpen) bothClosedSince=null
        else if(bothClosedSince==null) bothClosedSince=now
        return now-lastActivity>=policy.openMinutes*60_000L ||
            bothClosedSince?.let { now-maxOf(it,lastActivity)>=policy.closedMinutes*60_000L }==true
    }
}
