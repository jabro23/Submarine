package app.submarine.net

import android.content.Context
import app.submarine.core.*
import app.submarine.data.EncryptedFiles
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.json.JSONObject
import java.net.URL
import javax.net.ssl.HttpsURLConnection

internal const val VK_LINK_EXPIRED = "Ссылка на звонок VK больше не действует. Создайте новый звонок в VK и замените ссылку."
internal const val VK_MOBILE_LOGIN = "https://m.vk.com/login"
internal class VkLinkExpired : IllegalStateException(VK_LINK_EXPIRED)
internal class VkSessionMissing(val hasCallLink:Boolean) : IllegalStateException(
    if(hasCallLink) "Откройте VK и присоединитесь к звонку."
    else "Добавьте ссылку на звонок VK и присоединитесь по ней."
)
internal class VkVerificationRequired(val page:String):IllegalStateException("VK запрашивает подтверждение")
internal class VkLoginRequired(val page:String?=null):IllegalStateException("VK просит войти в аккаунт для продолжения звонка")
internal fun trustedVkPage(value:String):Boolean=runCatching {
    val uri=java.net.URI(value)
    uri.scheme=="https" && uri.rawUserInfo==null && uri.port in listOf(-1,443) &&
        uri.host?.let { it=="vk.ru" || it=="vk.com" || it.endsWith(".vk.ru") || it.endsWith(".vk.com") }==true
}.getOrDefault(false)
private val vkAuthSteps=setOf("login","signin","sign-in","auth","authcheck","oauth","authorize")

internal fun isVkLoginPage(value:String):Boolean = runCatching {
    val uri=java.net.URI(value)
    if(!trustedVkPage(value)) return@runCatching false
    val path=uri.path.orEmpty().lowercase(java.util.Locale.ROOT)
    if(path.startsWith("/call/join/")) return@runCatching false
    val host=uri.host
    val authHost=host.substringBefore('.') in setOf("id","login","oauth","connect")
    val action=uri.rawQuery.orEmpty().split('&').firstOrNull { it.startsWith("act=",ignoreCase=true) }
        ?.substringAfter('=')?.lowercase(java.util.Locale.ROOT)
    authHost || path.split('/').any { it in vkAuthSteps } || action in vkAuthSteps
}.getOrDefault(false)

private fun loginPage(value:String?):String? = value?.takeIf(::isVkLoginPage)
private fun looksLikeLoginError(value:String?):Boolean =
    Regex("""(?i)(auth|login|signin|session|token|unauthorized|войти|авториз|сесси|логин)""").containsMatchIn(value.orEmpty())
private val expiredInvitation = Regex("""(?:call|conference|invitation|join)[ _-]+link[ _-]+(?:has[ _-]+)?expired|(?:call|conference)[ _-]+has[ _-]+ended|срок действия ссылки на звонок ист[её]к|ссылка на звонок (?:устарела|недействительна)""",RegexOption.IGNORE_CASE)
@Serializable private data class VkTurnRecord(val enabled: Boolean=false,val link: String="",val request: String="",val configuration: TurnConfiguration?=null,val expiredLink:Boolean=false,val sharing:Boolean=false,val shareRevision:Long=0,val shareWith:Set<String> = emptySet())
data class VkTurnStatus(val ready: Boolean=false,val enabled: Boolean=false,val link: String="",val prepared: Boolean=false,val message: String="Загружаем настройки VK TURN…",val sharing:Boolean=false,val invite:SharedVkInvite=SharedVkInvite(),val shareWith:Set<String> = emptySet()) {
    internal fun sharesOnOffer(peer: String, kind: CallSignalKind, incoming: Boolean): Boolean =
        kind == CallSignalKind.OFFER && !incoming && sharing && peer in shareWith
}
class VkTurn(context: Context) {
    private val files by lazy { EncryptedFiles(context) }
    private val json=Json { ignoreUnknownKeys=true; encodeDefaults=true }
    private val mutex=Mutex()
    private var loaded=false
    private var record=VkTurnRecord()
    private val mutable=MutableStateFlow(VkTurnStatus())
    val state=mutable.asStateFlow()
    private suspend fun loadLocked() {
        if(loaded) return
        if(files.exists("vk-turn")) record=json.decodeFromString<VkTurnRecord>(files.read("vk-turn").decodeToString())
        loaded=true; publish("Для исходящих звонков подготовьте VK TURN. Для входящих параметры может передать собеседник.")
    }
    private fun publish(message: String) { mutable.value=VkTurnStatus(true,record.enabled,record.link,record.request.isNotEmpty() && record.configuration!=null,if(record.expiredLink) VK_LINK_EXPIRED else message,record.sharing,SharedVkInvite(record.shareRevision,record.link.takeIf {record.sharing && !record.expiredLink}.orEmpty()),record.shareWith) }
    private fun markExpired() {
        record=record.copy(expiredLink=true,request="",configuration=null,shareRevision=if(record.sharing) nextShareRevision() else record.shareRevision)
        save(VK_LINK_EXPIRED)
    }
    suspend fun expired(link:String)=withContext(Dispatchers.IO) { mutex.withLock {
        loadLocked()
        if(link==record.link && !record.expiredLink) markExpired()
    } }
    private fun save(message: String) { files.write("vk-turn",json.encodeToString(VkTurnRecord.serializer(),record).toByteArray()); publish(message) }
    suspend fun load()=withContext(Dispatchers.IO) { mutex.withLock { loadLocked() } }
    suspend fun configure(enabled: Boolean,link: String)=withContext(Dispatchers.IO) { mutex.withLock {
        loadLocked(); require(link.isEmpty() || validVkCallLink(link)) { "Нужна ссылка https://vk.ru/call/join/…" }
        record=if(link==record.link) record.copy(enabled=enabled) else VkTurnRecord(enabled,link,sharing=record.sharing && link.isNotEmpty(),shareRevision=if(record.sharing) nextShareRevision() else record.shareRevision,shareWith=record.shareWith)
        save("Настройки VK TURN сохранены")
    } }
    private fun nextShareRevision()=maxOf(System.currentTimeMillis(),record.shareRevision+1)
    suspend fun shareLink(enabled:Boolean)=withContext(Dispatchers.IO) { mutex.withLock {
        loadLocked()
        require(!enabled || (validVkCallLink(record.link) && !record.expiredLink))
        if(enabled!=record.sharing) {
            record=record.copy(sharing=enabled,shareRevision=nextShareRevision())
            save(if(enabled) "Обмен ссылкой включён" else "Обмен ссылкой отключён")
        }
    } }
    suspend fun setShareWith(contacts:Set<String>)=withContext(Dispatchers.IO) { mutex.withLock {
        loadLocked()
        val clean=contacts.filter { it.length in 1..128 }.toSet()
        require(clean.size<=500)
        if(clean!=record.shareWith) {
            record=record.copy(shareWith=clean,shareRevision=if(record.sharing) nextShareRevision() else record.shareRevision)
            save(if(clean.isEmpty()) "Ссылка не отправляется: доверенные контакты не выбраны" else "Доверенные контакты обновлены")
        }
    } }
    suspend fun forget()=withContext(Dispatchers.IO) { mutex.withLock { loadLocked(); record=VkTurnRecord(shareRevision=if(record.sharing) nextShareRevision() else record.shareRevision); save("Данные VK TURN удалены") } }
    suspend fun capture(link: String,data: JSONObject)=withContext(Dispatchers.IO) { mutex.withLock {
        loadLocked(); if(link!=record.link) return@withLock
        when(data.optString("kind")) {
            "refreshRequest" -> {
                val body=data.getString("body")
                require(body.length in 1..32768)
                val form=body.split('&').associate { val p=it.split('=',limit=2); java.net.URLDecoder.decode(p[0],"UTF-8") to java.net.URLDecoder.decode(p.getOrElse(1){""},"UTF-8") }
                require(form["method"]=="vchat.joinConversationByLink" && form["joinLink"]?.substringAfterLast('/')==java.net.URI(link).path.substringAfterLast('/'))
                record=record.copy(request=body); save("Сессия VK получена. Ожидаем параметры серверов…")
            }
            "servers" -> { record=record.copy(configuration=parseServers(data.getJSONArray("servers"))); save("✓ VK TURN подготовлен. Параметры обновляются перед звонком.") }
        }
    } }
    private fun parseServers(array: org.json.JSONArray): TurnConfiguration {
        require(array.length() in 1..4)
        val list=(0 until array.length()).map { index ->
            val item=array.getJSONObject(index); val raw=item.get("urls")
            val urls=if(raw is org.json.JSONArray) (0 until raw.length()).map { raw.getString(it) } else listOf(raw.toString())
            TurnServer(urls.filter { it.startsWith("turn:") || it.startsWith("turns:") }.distinct(),item.getString("username"),item.getString("credential"))
        }.filter { it.urls.isNotEmpty() }
        val now=System.currentTimeMillis()
        return TurnConfiguration(list,now,now+600_000).also { require(validTurnConfiguration(it)) { "VK вернул неподдерживаемую конфигурацию TURN" } }
    }
    suspend fun outgoing(): TurnConfiguration?=withContext(Dispatchers.IO) { mutex.withLock {
        loadLocked(); if(!record.enabled) return@withLock null
        refreshLocked(false)
    } }
    suspend fun enabled(): Boolean=withContext(Dispatchers.IO) { mutex.withLock { loadLocked(); record.enabled } }
    suspend fun refresh()=withContext(Dispatchers.IO) { mutex.withLock { loadLocked(); refreshLocked(true); Unit } }
    private fun refreshLocked(force: Boolean): TurnConfiguration {
        if(record.expiredLink) throw VkLinkExpired()
        // An offer can wait for the full ringing interval before the recipient answers.
        val now=System.currentTimeMillis()
        if(!force) record.configuration?.takeIf { validTurnConfiguration(it,now) && it.validUntil-now>CALL_RING_TIMEOUT_MS }?.let { return it }
        if(record.request.isEmpty()) throw VkSessionMissing(validVkCallLink(record.link))
        publish("Обновляем параметры VK TURN…")
        val connection=URL("https://calls.okcdn.ru/fb.do").openConnection() as HttpsURLConnection
        try {
            connection.requestMethod="POST"; connection.doOutput=true; connection.instanceFollowRedirects=false
            connection.connectTimeout=12_000; connection.readTimeout=12_000
            connection.setRequestProperty("Content-Type","application/x-www-form-urlencoded")
            connection.setRequestProperty("Origin","https://vk.ru")
            connection.outputStream.use { it.write(record.request.toByteArray()) }
            val status=connection.responseCode
            if(status==401) {
                throw VkLoginRequired(loginPage(connection.getHeaderField("Location")))
            }
            if(status==418 || status==403) {
                val body=connection.errorStream?.use { input ->
                    val buffer=ByteArray(16_384)
                    var size=0
                    while(size<buffer.size) {
                        val n=input.read(buffer,size,buffer.size-size)
                        if(n<=0) break
                        size+=n
                    }
                    buffer.decodeToString(0,size)
                }.orEmpty()
                val jsonBody=runCatching { JSONObject(body) }.getOrNull()
                val problem=jsonBody?.optJSONObject("error") ?: jsonBody
                val page=listOfNotNull(problem?.optString("captcha_url"),problem?.optString("redirect_uri"),connection.getHeaderField("Location"))
                    .firstOrNull { trustedVkPage(it) && !validVkCallLink(it) }.orEmpty()
                val login=loginPage(page) ?: loginPage(connection.getHeaderField("Location"))
                if(login!=null || looksLikeLoginError(body) && !body.contains("captcha",ignoreCase=true)) throw VkLoginRequired(login)
                if(status==418 || page.isNotEmpty() || body.contains("captcha",ignoreCase=true)) throw VkVerificationRequired(page)
            }
            check(status==200) { "VK TURN: HTTP $status. Повторите подключение в настройках." }
            val text=connection.inputStream.use { input -> val out=java.io.ByteArrayOutputStream(); val buffer=ByteArray(4096); while(true) { val n=input.read(buffer); if(n<0) break; check(out.size()+n<=131072); out.write(buffer,0,n) }; out.toByteArray() }.decodeToString()
            val response=runCatching { JSONObject(text) }.getOrNull()
            if(response==null) {
                throw if(looksLikeLoginError(text)) VkLoginRequired(loginPage(connection.getHeaderField("Location"))) else IllegalStateException("VK TURN вернул неожиданный ответ")
            }
            val server=response.optJSONObject("turn_server")
            if(server==null) {
                val problem=response.optJSONObject("error") ?: response
                val captcha=problem.optString("captcha_url").takeIf(::trustedVkPage)
                    ?: problem.optString("redirect_uri").takeIf { problem.optInt("error_code")==14 && trustedVkPage(it) }
                if(captcha!=null) throw VkVerificationRequired(captcha)
                val login=loginPage(problem.optString("redirect_uri"))
                    ?: loginPage(connection.getHeaderField("Location"))
                    ?: loginPage(problem.optString("captcha_url"))
                val errorText=problem.optString("error_msg")+" "+response.optString("error_msg")
                if(login!=null || looksLikeLoginError(errorText)) throw VkLoginRequired(login)
                if(trustedVkPage(problem.optString("redirect_uri"))) error("VK запросил повторное подключение. Откройте настройки звонков.")
            }
            if(server==null && expiredInvitation.containsMatchIn(response.optString("error_msg"))) {
                markExpired()
                throw VkLinkExpired()
            }
            if(server==null) {
                record=record.copy(request="",configuration=null)
                save("Требуется повторное подключение к VK")
                error("Подготовьте подключение к VK в настройках звонков.")
            }
            val config=parseServers(org.json.JSONArray().put(server))
            record=record.copy(configuration=config); save("✓ Параметры VK TURN обновлены")
            return config
        } catch(e: Exception) {
            if(e is VkLoginRequired) {
                record=record.copy(configuration=null)
                save("Повторите вход в VK")
                throw e
            }
            if(e is VkLinkExpired || e is VkVerificationRequired) throw e
            if (!force && (e is java.net.SocketTimeoutException || e is java.net.SocketException || e is java.net.UnknownHostException)) {
                record.configuration?.takeIf { validTurnConfiguration(it) }?.let { cached ->
                    publish("Сеть недоступна для обновления. Используем действующие параметры звонка.")
                    return cached
                }
            }
            publish("Не удалось обновить VK TURN. Проверьте сеть или повторно пройдите подключение / CAPTCHA.")
            throw IllegalStateException("VK TURN не готов. Проверьте раздел «Соединение → VK TURN».")
        } finally { connection.disconnect() }
    }
}


