package app.submarine.net

import app.submarine.core.codec
import java.net.URI
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

internal class GroupJoinHealthError(message:String,val hostingPanel:String?=null):IllegalStateException(message)

private val pythonAnywhereSite=Regex("[a-z0-9-]+(?:\\.eu)?\\.pythonanywhere\\.com")

internal fun pythonAnywherePanel(origin:String):String? {
    val url=runCatching { URI(origin) }.getOrNull() ?: return null
    val host=url.host?.lowercase().orEmpty()
    if(url.scheme!="https" || url.port !in listOf(-1,443) || !pythonAnywhereSite.matches(host)) return null
    val panel=if(host.endsWith(".eu.pythonanywhere.com")) "eu.pythonanywhere.com" else "www.pythonanywhere.com"
    return "https://$panel/web_app_setup/"
}

internal fun groupJoinHealthResponse(origin:String,code:Int,contentType:String?,body:String):JsonObject {
    val json=runCatching { codec.parseToJsonElement(body) as? JsonObject }.getOrNull()
    if(code==200 && json!=null && runCatching {
            json["service"]?.jsonPrimitive?.content=="submarine-group-join" &&
                json["version"]?.jsonPrimitive?.intOrNull==1
        }.getOrDefault(false)) return json

    val panel=pythonAnywherePanel(origin)
    if(panel!=null && contentType?.substringBefore(';')?.trim()?.equals("text/html",ignoreCase=true)==true &&
        body.contains("Coming Soon!",ignoreCase=true) &&
        body.contains("another great website hosted by",ignoreCase=true) &&
        body.contains("PythonAnywhere",ignoreCase=true)) {
        throw GroupJoinHealthError("PythonAnywhere показывает страницу-заглушку. Возможно, сайт нужно продлить.",panel)
    }

    val message=when(code) {
        in 500..599 -> "Сервер приглашений временно недоступен (HTTP $code)."
        429 -> "Сервер приглашений занят. Попробуйте позже."
        else -> "По этому адресу нет совместимого сервера приглашений Submarine. Проверьте адрес и установку."
    }
    throw GroupJoinHealthError(message)
}
