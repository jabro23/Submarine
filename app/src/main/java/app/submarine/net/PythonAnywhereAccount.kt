package app.submarine.net

import app.submarine.core.codec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.HttpCookie
import java.net.URLEncoder
import java.time.LocalDate

internal class PythonAnywhereApiDenied:IllegalStateException("Доступ к API отклонён. Обновите API-токен.")

internal class PythonAnywhereSessionExpired:IllegalStateException("Веб-сессия не подтверждена или форма продления изменилась")

internal data class PythonAnywhereAccount(val name:String,val europe:Boolean) {
    val host=if(europe) "eu.pythonanywhere.com" else "www.pythonanywhere.com"
    val portal="https://$host"
    val domain=if(europe) "$name.eu.pythonanywhere.com" else "$name.pythonanywhere.com"
    val panel="$portal/user/$name/webapps/"
    val extendPath="/user/$name/webapps/$domain/extend"
    val api="$portal/api/v0/user/$name/webapps/$domain/"

    suspend fun expiry(token:String):Long?=withContext(Dispatchers.IO) {
        require(token.matches(Regex("[a-fA-F0-9]{40}"))) { "Введите API-токен PythonAnywhere" }
        val result=request(URI(api),authorization="Token $token")
        val value=codec.parseToJsonElement(result.body).jsonObject["expiry"]?.jsonPrimitive?.contentOrNull
        value?.let { LocalDate.parse(it).toEpochDay() }
    }

    suspend fun verify(cookie:String):String=withContext(Dispatchers.IO) {
        val response=request(URI(panel),cookie=cookie)
        renewalForm(response.body)
        mergeCookies(cookie,response.cookies)
    }

    suspend fun extend(cookie:String):String=withContext(Dispatchers.IO) {
        val page=request(URI(panel),cookie=cookie)
        val form=renewalForm(page.body)
        val updated=mergeCookies(cookie,page.cookies)
        val response=request(form.first,cookie=updated,form="csrfmiddlewaretoken="+URLEncoder.encode(form.second,"UTF-8"),
            referer=panel)
        if(response.redirect!=null) {
            val redirect=form.first.resolve(response.redirect)
            if(!(redirect.scheme=="https" && redirect.host==host && redirect.port in listOf(-1,443) &&
                redirect.userInfo==null && redirect.path.startsWith("/user/$name/webapps/"))) throw PythonAnywhereSessionExpired()
        }
        mergeCookies(updated,response.cookies)
    }

    internal fun renewalForm(html:String):Pair<URI,String> {
        fun attribute(tag:String,name:String):String? =
            Regex("(?i)(?:^|\\s)"+Regex.escape(name)+"\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))").find(tag)
                ?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }
        val candidates=Regex("(?is)<form\\b[^>]*>.*?</form\\s*>").findAll(html).mapNotNull { match ->
            val form=match.value
            val head=form.substringBefore('>')
            if(!attribute(head,"method").equals("post",true)) return@mapNotNull null
            val action=attribute(head,"action") ?: return@mapNotNull null
            val url=runCatching { URI(panel).resolve(action) }.getOrNull() ?: return@mapNotNull null
            if(url.scheme!="https" || url.host!=host || url.port !in listOf(-1,443) ||
                url.userInfo!=null || url.query!=null || url.fragment!=null ||
                url.path.trimEnd('/')!=extendPath) return@mapNotNull null
            val csrf=Regex("(?is)<input\\b[^>]*>").findAll(form).mapNotNull { input ->
                if(attribute(input.value,"name")=="csrfmiddlewaretoken") attribute(input.value,"value") else null
            }.toList()
            if(csrf.size!=1 || !csrf[0].matches(Regex("[A-Za-z0-9_-]{16,256}"))) return@mapNotNull null
            url to csrf[0]
        }.toList()
        return candidates.singleOrNull() ?: throw PythonAnywhereSessionExpired()
    }

    private fun mergeCookies(previous:String,headers:List<String>):String {
        val values=previous.split(';').mapNotNull { item ->
            val split=item.trim().split('=',limit=2)
            if(split.size==2) split[0] to split[1] else null
        }.toMap().toMutableMap()
        for(header in headers) for(cookie in runCatching { HttpCookie.parse(header) }.getOrDefault(emptyList())) {
            if(cookie.domain!=null && cookie.domain.trimStart('.') !in setOf(host,"pythonanywhere.com")) continue
            if(cookie.hasExpired() || cookie.maxAge==0L) values.remove(cookie.name) else values[cookie.name]=cookie.value
        }
        return values.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private data class Response(val body:String,val redirect:String?=null,val cookies:List<String> = emptyList())
    private fun request(uri:URI,authorization:String?=null,cookie:String?=null,form:String?=null,referer:String?=null):Response {
        require(uri.scheme=="https" && uri.host==host && uri.userInfo==null && uri.port in listOf(-1,443))
        require(uri.path.startsWith("/user/$name/") || uri.path.startsWith("/api/v0/user/$name/"))
        val connection=uri.toURL().openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects=false
            connection.connectTimeout=10_000
            connection.readTimeout=15_000
            connection.useCaches=false
            authorization?.let { connection.setRequestProperty("Authorization",it) }
            cookie?.let {
                require(it.length in 1..16_384 && it.none { char -> char=='\r' || char=='\n' })
                connection.setRequestProperty("Cookie",it)
            }
            if(form!=null) {
                connection.requestMethod="POST"
                connection.doOutput=true
                connection.setRequestProperty("Content-Type","application/x-www-form-urlencoded")
                connection.setRequestProperty("Origin",portal)
                connection.setRequestProperty("Referer",requireNotNull(referer))
                val bytes=form.encodeToByteArray()
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val code=connection.responseCode
            val cookies=connection.headerFields.filterKeys { it.equals("Set-Cookie",true) }.values.flatten()
            if(code in 300..399 && form!=null) return Response("",connection.getHeaderField("Location") ?: error("Нет ответа о продлении"),cookies)
            if(authorization!=null && (code==401 || code==403)) throw PythonAnywhereApiDenied()
            if(cookie!=null && (code in 300..399 || code==401 || code==403)) throw PythonAnywhereSessionExpired()
            require(code in 200..299) { if(code==429) "PythonAnywhere занят, повторите позже" else "PythonAnywhere: HTTP $code" }
            val body=connection.inputStream.use { input ->
                val out=ByteArrayOutputStream()
                val buffer=ByteArray(8192)
                while(true) {
                    val count=input.read(buffer)
                    if(count<0) break
                    require(out.size()+count<=512*1024) { "Слишком большой ответ PythonAnywhere" }
                    out.write(buffer,0,count)
                }
                out.toString(Charsets.UTF_8.name())
            }
            return Response(body,cookies=cookies)
        } finally { connection.disconnect() }
    }

    companion object {
        fun from(origin:String):PythonAnywhereAccount? {
            if(pythonAnywherePanel(origin)==null) return null
            val host=URI(origin).host ?: return null
            val europe=host.endsWith(".eu.pythonanywhere.com")
            return PythonAnywhereAccount(host.substringBefore('.'),europe)
        }
    }
}
