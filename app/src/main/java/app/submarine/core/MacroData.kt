package app.submarine.core

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal const val MACRO_MIN_REFRESH_SECONDS=300
internal const val MACRO_MAX_REFRESH_SECONDS=86400
internal const val MACRO_MAX_VALUE_LENGTH=3000
private val filename=Regex("[a-zA-Z0-9][a-zA-Z0-9_-]{0,47}\\.json")
private val fieldname=Regex("[a-zA-Z][a-zA-Z0-9_]{0,47}")
internal fun validMacroFilename(value:String)=filename.matches(value)
internal fun validMacroField(value:String)=fieldname.matches(value)
internal fun validMacroText(value:String)=value.isNotBlank() && value.length<=MACRO_MAX_VALUE_LENGTH &&
    value.none { it.isISOControl() && it !in "\r\n\t" }

internal enum class MacroProblem {
    INVALID_JSON, NAME, COMMAND, REPLY, SCOPE, COOLDOWN, VARIABLE, DESCRIPTION, EMOJI, UNIT, SOURCE_FILE, SOURCE_FIELD, REFRESH_INTERVAL,
    DUPLICATE_COMMAND, DUPLICATE_VARIABLE, LIMIT, FILE_NOT_FOUND, ACCESS_DENIED, AUTHORIZATION, NETWORK, SERVER, RATE_LIMIT,
    MISSING_FIELD, EMPTY_VALUE, UNSUPPORTED_VALUE, NO_SOURCE
}

internal class MacroFailure(val problem:MacroProblem,val stage:String?=null,val status:Int?=null):
    IllegalArgumentException(problem.name)

internal fun macroRequire(condition:Boolean,problem:MacroProblem) {
    if(!condition) throw MacroFailure(problem)
}

internal data class MacroFields(val values:Map<String,String>,val errors:Map<String,MacroProblem>)

internal fun parseMacroFields(bytes:ByteArray,fields:Set<String>):MacroFields {
    val document=try {
        Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence=true).removePrefix("\uFEFF"))
    } catch(_:SerializationException) {
        throw MacroFailure(MacroProblem.INVALID_JSON)
    } catch(_:java.nio.charset.CharacterCodingException) {
        throw MacroFailure(MacroProblem.INVALID_JSON)
    }
    if(document !is JsonObject) throw MacroFailure(MacroProblem.INVALID_JSON)
    val values=linkedMapOf<String,String>()
    val errors=linkedMapOf<String,MacroProblem>()
    for(field in fields) {
        val element=document[field]
        when {
            element==null -> errors[field]=MacroProblem.MISSING_FIELD
            element==JsonNull -> errors[field]=MacroProblem.EMPTY_VALUE
            element !is JsonPrimitive -> errors[field]=MacroProblem.UNSUPPORTED_VALUE
            element.content.isBlank() -> errors[field]=MacroProblem.EMPTY_VALUE
            !validMacroText(element.content) -> errors[field]=MacroProblem.UNSUPPORTED_VALUE
            element.isString || element.content=="true" || element.content=="false" || isMacroJsonNumber(element.content) ->
                values[field]=element.content
            else -> throw MacroFailure(MacroProblem.INVALID_JSON)
        }
    }
    return MacroFields(values,errors)
}

internal fun parseMacroDefinition(json:String):ChatMacro = try {
    codec.decodeFromString<ChatMacro>(json.removePrefix("\uFEFF")).also(ChatMacro::validate)
} catch(_:SerializationException) {
    throw MacroFailure(MacroProblem.INVALID_JSON)
}
