package app.submarine.core

import kotlinx.serialization.Serializable

@Serializable data class ChatMacro(
    val name:String,
    val command:String="",
    val reply:String="",
    val direct:Boolean=true,
    val groups:Boolean=false,
    val cooldownSeconds:Int=60,
    val source:ChatMacroSource?=null,
    val variable:String?=null,
    val description:String=""
) {
    internal fun validate() {
        require(name.isNotBlank() && name.length<=48)
        require(description.length<=2500)
        require(command.isEmpty() || command.matches(Regex("/[a-z][a-z0-9_-]{0,23}")))
        require(reply.length<=500 && !reply.trimStart().startsWith('/'))
        require(command.isNotEmpty() || variable!=null)
        require(command.isEmpty() || reply.isNotBlank() && (direct || groups))
        require(variable==null || validMacroVariable(variable) && source!=null)
        require(cooldownSeconds in 30..3600)
        source?.validate()
    }
}

@Serializable data class ChatMacroSource(val file:String,val field:String,val refreshSeconds:Int=0) {
    internal fun validate() {
        require(file.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9_-]{0,47}\\.json")))
        require(field.matches(Regex("[a-zA-Z][a-zA-Z0-9_]{0,47}")))
        require(refreshSeconds==0 || refreshSeconds in 300..86400)
    }
}

@Serializable data class InstalledChatMacro(
    val definition:ChatMacro,val enabled:Boolean=false,val lastReplyAt:Long=0,
    val number:String?=null,val publishedNumber:String?=null,val id:String=""
) {
    val key get()=definition.command.ifEmpty { id }
}

internal const val MACRO_STATUS_INTERVAL_MS=300_000L
private val statusMacro=Regex("\\{macro:([a-z][a-z0-9_-]{0,23})\\}")
internal fun macroStatusToken(command:String)="{macro:${command.removePrefix("/")}}"
internal fun VaultState.publishedStatus():String = renderLegacyStatus(status).renderMacros(localMacroValues()).text.take(80)
internal fun VaultState.renderLegacyStatus(template:String):String = statusMacro.replace(template) { match ->
    chatMacros.firstOrNull { it.enabled && it.definition.command=="/${match.groupValues[1]}" }?.publishedNumber ?: "—"
}

internal fun matchingMacro(state:VaultState,text:String,group:Boolean,timestamp:Long,now:Long):InstalledChatMacro? {
    if(timestamp !in (now-120_000L)..(now+30_000L)) return null
    if(state.lastMacroReplyAt>0 && now-state.lastMacroReplyAt<10_000) return null
    return state.chatMacros.firstOrNull {
        it.enabled && it.definition.command.isNotEmpty() && it.definition.command==text.trim() &&
            (if(group) it.definition.groups else it.definition.direct) &&
            (it.lastReplyAt==0L || now-it.lastReplyAt>=it.definition.cooldownSeconds*1000L)
    }
}
