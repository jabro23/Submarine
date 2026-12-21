package app.submarine.port

import app.submarine.net.prioritizedStun
import app.submarine.net.readStunHints
import app.submarine.net.relayOnly
import app.submarine.net.withStunHints

class AppleCallPolicy {
    fun stunServers(remoteSdp: String): List<String> =
        prioritizedStun(null, readStunHints(remoteSdp), null, false)

    fun advertiseStun(sdp: String): String = withStunHints(sdp)

    fun useRelayOnly(incoming: Boolean, hasTurn: Boolean): Boolean =
        relayOnly(restricted = false, incoming = incoming, hasTurn = hasTurn)
}
