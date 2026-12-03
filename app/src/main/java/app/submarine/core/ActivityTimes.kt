package app.submarine.core

const val RECENT_ACTIVITY_MS = 5 * 60_000L
const val IDLE_ACTIVITY_MS = 15 * 60_000L

fun activityTimes(state: VaultState): Map<String,Long> = buildMap {
    fun record(actor:String,time:Long) { if(time>(get(actor) ?: 0L)) put(actor,time) }
    for((actor,time) in state.statusActivity) record(actor,time)
    val admins=state.groups.associate { it.id to it.admin }
    for(event in state.events) {
        if(event.kind!=Kind.GROUP) record(event.origin,event.timestamp)
        else {
            val wire=runCatching { codec.decodeFromString<GroupWire>(event.text) }.getOrNull() ?: continue
            when(wire.op) {
                "line" -> if(admins[wire.group]==event.origin) wire.line?.let { record(it.author,it.time) }
                "mark" -> if(admins[wire.group]==event.origin) record(wire.author,event.timestamp)
                "say","react","invite","status","join","leave","delete" -> record(event.origin,event.timestamp)
            }
        }
    }
    for(call in state.callHistory) if(call.incoming || call.connected) record(call.peer,call.timestamp+call.durationSeconds*1000)
}
