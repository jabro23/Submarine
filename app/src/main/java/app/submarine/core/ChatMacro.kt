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
    val description:String="",
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val emoji:String?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val unit:String?=null
) {
    internal fun validate() {
        macroRequire(name.isNotBlank() && name.length<=48,MacroProblem.NAME)
        macroRequire(description.length<=2500,MacroProblem.DESCRIPTION)
        macroRequire(emoji==null || emoji.length<=16 && macroEmojiPattern.matches(emoji),MacroProblem.EMOJI)
        macroRequire(unit==null || validMacroUnit(unit),MacroProblem.UNIT)
        macroRequire(command.isEmpty() || command.matches(Regex("/[a-z][a-z0-9_-]{0,23}")),MacroProblem.COMMAND)
        macroRequire(reply.length<=500 && !reply.trimStart().startsWith('/') && (command.isEmpty() || reply.isNotBlank()),MacroProblem.REPLY)
        macroRequire(command.isNotEmpty() || variable!=null,MacroProblem.VARIABLE)
        macroRequire(command.isEmpty() || direct || groups,MacroProblem.SCOPE)
        macroRequire(variable==null || validMacroVariable(variable) && source!=null,MacroProblem.VARIABLE)
        macroRequire(cooldownSeconds in 30..3600,MacroProblem.COOLDOWN)
        source?.validate()
    }
}

@Serializable data class ChatMacroSource(val file:String,val field:String,val refreshSeconds:Int=0) {
    internal fun validate() {
        macroRequire(validMacroFilename(file),MacroProblem.SOURCE_FILE)
        macroRequire(validMacroField(field),MacroProblem.SOURCE_FIELD)
        macroRequire(refreshSeconds==0 || refreshSeconds in MACRO_MIN_REFRESH_SECONDS..MACRO_MAX_REFRESH_SECONDS,MacroProblem.REFRESH_INTERVAL)
    }
}

@Serializable data class InstalledChatMacro(
    val definition:ChatMacro,val enabled:Boolean=false,val lastReplyAt:Long=0,
    val number:String?=null,val publishedNumber:String?=null,val id:String="",
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val publishedText:String?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val showCommandInComposer:Boolean=true
) {
    val key get()=definition.command.ifEmpty { id }
}

internal const val MACRO_STATUS_INTERVAL_MS=300_000L
private val statusMacro=Regex("\\{macro:([a-z][a-z0-9_-]{0,23})\\}")
private val macroEmojiPattern=Regex("\\p{So}[\\p{So}\\p{Sk}\\uFE0F\\u200D]*|[0-9#*]\\uFE0F?\\u20E3")
private val macroUnitPattern=Regex("[\\p{L}\\p{N}°%‰/²³·^ -]{1,16}")
internal fun validMacroUnit(value:String)=value==value.trim() && macroUnitPattern.matches(value)
internal fun macroStatusToken(command:String)="{macro:${command.removePrefix("/")}}"
internal fun VaultState.publishedStatus():String = renderLegacyStatus(status).renderMacros(localMacroValues()).text.take(80)
internal fun VaultState.renderLegacyStatus(template:String):String = statusMacro.replace(template) { match ->
    val macro=chatMacros.firstOrNull { it.enabled && it.definition.command=="/${match.groupValues[1]}" }
    if(macro==null) "—" else (macro.publishedText ?: macro.publishedNumber)?.let { raw ->
        val unit=macro.definition.measurementUnit(raw,autoMacroUnits)
        macro.definition.displayValue(raw,autoMacroEmoji).appendMacroUnit(unit,template,match.range.last+1)
    } ?: "—"
}

internal fun ChatMacro.measurementUnit(raw:String?,enabled:Boolean):String? {
    if(!enabled || raw==null || !validMacroNumber(raw.trim())) return null
    return unit ?: when(source?.cacheKey) {
        "radiation.json/dose" -> "мкР/ч"
        "weather.json/temperature" -> "°C"
        "weather.json/wind" -> "м/с"
        else -> null
    }
}

internal fun String.appendMacroUnit(unit:String?,template:String="",following:Int=0):String {
    if(unit==null) return this
    var start=following
    while(start<template.length && template[start].isWhitespace() && template[start] !in "\r\n") start++
    val end=start+unit.length
    if(template.startsWith(unit,start) && template.getOrNull(end)?.let { it.isLetterOrDigit() || it=='/' }!=true) return this
    return "$this $unit"
}

internal fun ChatMacro.displayValue(value:String,withEmoji:Boolean):String {
    if(!withEmoji) return value
    val prefix=emoji ?: when(source?.cacheKey) {
        "radiation.json/dose","radiation.json/text","radiation.json/history_text" -> "☢️"
        "weather.json/temperature" -> "🌡️"
        "weather.json/wind" -> "💨"
        "weather.json/text","weather.json/hourly_text","weather.json/daily_text" -> "🌦️"
        "radiation.json/updated","radiation.json/timestamp","weather.json/updated","weather.json/timestamp" -> "🕒"
        else -> return value
    }
    // Raw forecasts from Aqwa sometimes already start with an emoji.
    val leading=value.trimStart()
    if(leading.isEmpty()) return value
    val first=String(Character.toChars(leading.codePointAt(0)))
    if(leading.startsWith(prefix.trimEnd('\uFE0F')) || macroEmojiPattern.matches(first)) return value
    val decorated="$prefix $value"
    return if(decorated.length<=MACRO_MAX_VALUE_LENGTH) decorated else value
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
