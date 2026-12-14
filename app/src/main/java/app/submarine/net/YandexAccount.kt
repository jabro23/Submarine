package app.submarine.net

import app.submarine.R.string as LocalizedStrings
import android.content.Context
import app.submarine.data.EncryptedFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URL
import java.net.URLEncoder
import javax.net.ssl.HttpsURLConnection

/** Pending PKCE state and tokens never reach UI or diagnostic logs. */
class YandexAccount(context: Context) {
    private val context=context.applicationContext
    companion object {
        private val lock=Mutex()
        private val reauthentication=kotlinx.coroutines.flow.MutableStateFlow(false)
        internal val reauthenticationRequired:kotlinx.coroutines.flow.StateFlow<Boolean> = reauthentication
    }
    private val record="yandex-account"
    private val scope=YandexAuthorization.SCOPE
    private fun read(files: EncryptedFiles) = if(files.exists(record)) JSONObject(files.read(record).toString(Charsets.UTF_8)) else JSONObject()
    private fun save(files: EncryptedFiles, value: JSONObject) = files.write(record,value.toString().toByteArray())
    private fun needsSignIn(state:JSONObject):Boolean {
        val indicator=state.optString("access_token").isNotEmpty() &&
            (state.optBoolean("rejected") || state.optLong("expires_in")>0 &&
                (System.currentTimeMillis()-state.optLong("received_at"))/1000>=state.optLong("expires_in"))
        reauthentication.value=indicator
        return indicator
    }

    private fun requiredToken(state:JSONObject):String {
        val requiresSignIn=needsSignIn(state)
        val token=state.optString("access_token")
        check(token.isNotEmpty()) { "Сначала войдите через Яндекс" }
        check(!requiresSignIn) { "Диск: войдите в аккаунт заново" }
        return token
    }

    internal suspend fun accessToken():String = withContext(Dispatchers.IO) { lock.withLock {
        requiredToken(read(EncryptedFiles(context)))
    } }

    internal suspend fun rejectToken(token:String) = withContext(Dispatchers.IO) { lock.withLock {
        val files=EncryptedFiles(context)
        val state=read(files)
        if(token!=state.optString("access_token") || state.optBoolean("rejected")) return@withLock
        save(files,state.put("rejected",true))
        needsSignIn(state)
        Unit
    } }

    suspend fun isSignedIn():Boolean = withContext(Dispatchers.IO) { lock.withLock {
        val state=read(EncryptedFiles(context))
        val requiresSignIn=needsSignIn(state)
        state.optString("access_token").isNotEmpty() && !requiresSignIn
    } }
    suspend fun status(): String = withContext(Dispatchers.IO) { lock.withLock {
        val state = read(EncryptedFiles(context))
        when {
            needsSignIn(state) -> context.getString(LocalizedStrings.disk_reauth_title)
            state.optString("access_token").isNotEmpty() -> context.getString(LocalizedStrings.ui_signed_in_check_access_to_the_app)
            state.optLong("pending_until") > System.currentTimeMillis() -> "Ожидаем код со страницы Яндекса"
            else -> context.getString(LocalizedStrings.ui_yandex_is_not_connected)
        }
    } }
    suspend fun begin(): String {
        return begin(YandexAuthorization.CLIENT_ID)
    }

    internal suspend fun beginDiskStorageInfo():String {
        return begin(YandexAuthorization.CLIENT_ID,"$scope ${YandexAuthorization.DISK_INFO_SCOPE}")
    }

    internal suspend fun begin(clientId: String): String = begin(clientId,scope)

    private suspend fun begin(clientId:String,requestedScope:String):String = withContext(Dispatchers.IO) { lock.withLock {
        val files = EncryptedFiles(context); val state = read(files)
        val verifier = YandexAuthorization.verifier()
        val url = if(requestedScope==scope) YandexAuthorization.url(clientId,verifier)
            else YandexAuthorization.scopedUrl(clientId,verifier,requestedScope)
        state.put("verifier",verifier).put("pending_until",System.currentTimeMillis()+600_000).put("pending_client",clientId)
            .put("pending_scope",requestedScope)
        save(files,state)
        url
    } }
    internal suspend fun hasPendingSignIn():Boolean = withContext(Dispatchers.IO) { lock.withLock {
        read(EncryptedFiles(context)).optLong("pending_until")>System.currentTimeMillis()
    } }

    internal suspend fun cancelPendingSignIn() = withContext(Dispatchers.IO) { lock.withLock {
        val files=EncryptedFiles(context)
        val state=read(files)
        for(key in listOf("verifier","pending_until","pending_client","pending_scope")) state.remove(key)
        save(files,state)
    } }

    suspend fun complete(code: String) = complete(code,expectedDisk=null)

    internal suspend fun complete(code:String,expectedDisk:Pair<String,String>?) = withContext(Dispatchers.IO) { lock.withLock {
        require(code.isNotEmpty() && YandexAuthorization.normalizeCodeInput(code) == code) { "Введите код подтверждения Яндекса, не токен или ссылку" }
        val files = EncryptedFiles(context); val state = read(files)
        check(state.optLong("pending_until") > System.currentTimeMillis() && state.optString("verifier").isNotEmpty()) { "Вход устарел. Начните вход заново." }
        val body = linkedMapOf("grant_type" to "authorization_code", "code" to code,
            "client_id" to state.optString("pending_client",YandexAuthorization.CLIENT_ID), "code_verifier" to state.getString("verifier"))
            .entries.joinToString("&") { URLEncoder.encode(it.key,"UTF-8") + "=" + URLEncoder.encode(it.value,"UTF-8") }
        val requestedScopes=state.optString("pending_scope",scope).split(' ')
        val reply = request("https://oauth.yandex.ru/token",body = body,
            storagePermissionRequested=YandexAuthorization.DISK_INFO_SCOPE in requestedScopes)
        check(reply.optString("access_token").isNotEmpty()) { "Яндекс не вернул токен. Повторите вход." }
        check(reply.optString("token_type").equals("bearer",true)) { "Неожиданный тип авторизации" }
        val scopes = reply.optString("scope")
        check(scopes.isEmpty() || scopes.split(' ').containsAll(requestedScopes)) { "Яндекс не выдал запрошенное разрешение" }
        val token=reply.getString("access_token")
        expectedDisk?.let { (path,url) ->
            val resource=try {
                botDiskResource(path,token)
            } catch(e:IllegalStateException) {
                throw IllegalStateException("Яндекс не подтвердил папку бота. Проверьте, что выбрали прежний аккаунт, и начните вход заново.",e)
            }
            check(resource.optString("type")=="dir" && resource.optString("public_url")==url) {
                "Эта папка отличается от сохранённой папки бота. Выберите прежний аккаунт Яндекса."
            }
        }
        val authorized=JSONObject().put("access_token",token)
            .put("received_at",System.currentTimeMillis()).put("expires_in",reply.optLong("expires_in",0))
        save(files,authorized)
        reauthentication.value=false
    } }
    suspend fun checkFolder(): String = withContext(Dispatchers.IO) { lock.withLock {
        val files=EncryptedFiles(context)
        val state=read(files)
        val token=requiredToken(state)
        val result=try {
            request("https://cloud-api.yandex.net/v1/disk/resources?path=app%3A%2F&fields=type",token=token)
        } catch(e:DiskHttpException) {
            if(e.status==401) {
                save(files,state.put("rejected",true))
                needsSignIn(state)
            }
            throw e
        }
        check(result.optString("type") == "dir") { "Папка приложения не подтверждена" }
        "Доступ к папке приложения подтверждён. Загрузка и обмен сообщениями ещё не проверены."
    } }
    suspend fun disconnect() = withContext(Dispatchers.IO) { lock.withLock {
        save(EncryptedFiles(context),JSONObject())
        reauthentication.value=false
    } }

    internal fun botDiskUrl(path:String,token:String):String {
        val resource=botDiskResource(path,token)
        val url=resource.optString("public_url")
        check(resource.optString("type")=="dir" && validPublicDiskUrl(url)) { "Папка бота недоступна на Диске" }
        return url
    }

    private fun botDiskResource(path:String,token:String):JSONObject =
        request("https://cloud-api.yandex.net/v1/disk/resources?path=${URLEncoder.encode(path,"UTF-8")}&fields=type%2Cpublic_url",token=token)

    private fun request(address: String, body: String? = null, token: String? = null,
        storagePermissionRequested:Boolean=false): JSONObject {
        val connection = URL(address).openConnection() as HttpsURLConnection
        try {
            connection.connectTimeout = 10_000; connection.readTimeout = 10_000
            connection.instanceFollowRedirects = false; connection.useCaches = false
            connection.setRequestProperty("Accept","application/json")
            if(token != null) connection.setRequestProperty("Authorization","OAuth $token")
            if(body != null) {
                connection.requestMethod = "POST"; connection.doOutput = true
                connection.setRequestProperty("Content-Type","application/x-www-form-urlencoded")
                val payload = body.toByteArray()
                connection.outputStream.use { it.write(payload) }
            }
            val status = connection.responseCode
            if(status !in 200..299) {
                if(token!=null && status==401) throw DiskHttpException(status,"Диск: войдите в аккаунт заново")
                val error = runCatching {
                    connection.errorStream?.use { stream ->
                        val buffer = ByteArray(4096); val count = stream.read(buffer)
                        if(count > 0) JSONObject(String(buffer,0,count,Charsets.UTF_8)).optString("error") else ""
                    }
                }.getOrNull()
                // Only known provider error identifiers are shown. Never expose raw responses.
                val detail = when(error) {
                    "invalid_grant" -> "Код неверный, уже использован или истёк. Начните новый вход именно с кнопки Submarine; код из тестового скрипта не подходит."
                    "bad_verification_code" -> "Яндекс не принял формат кода. Скопируйте код из последнего входа, открытого Submarine."
                    "invalid_client" -> "Яндекс не распознал OAuth-приложение. Нужно проверить ClientID и настройки приложения."
                    "unauthorized_client" -> "Яндекс не разрешил вход этому приложению: оно может ожидать модерации или быть заблокировано."
                    "invalid_scope" -> if(storagePermissionRequested) context.getString(LocalizedStrings.disk_quota_scope_hint)
                        else "Яндекс не выдал запрошенные права. Проверьте разрешение cloud_api:disk.app_folder и начните вход заново."
                    "invalid_request" -> "Яндекс отклонил параметры запроса. Проверьте Redirect URI и повторите вход."
                    else -> null
                }
                if(detail != null) throw IllegalStateException("$detail\nОшибка Яндекса: $error (HTTP $status)")
                throw IllegalStateException(when(status) {
                400 -> "Яндекс отклонил код или настройки приложения. Проверьте Redirect URI и повторите вход."
                401 -> "Яндекс отклонил авторизацию. Войдите заново."
                403 -> "Нет разрешения на папку приложения. Проверьте права в Яндекс OAuth."
                404 -> "Папка приложения пока не найдена. Её создание будет следующим этапом."
                429 -> "Яндекс ограничил запросы. Подождите перед повторной проверкой."
                else -> "Яндекс вернул HTTP $status. Повторите позже."
                })
            }
            val output = java.io.ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(4096)
                while(true) { val count = input.read(buffer); if(count < 0) break
                    check(output.size()+count <= 65_536) { "Слишком большой ответ Яндекса" }; output.write(buffer,0,count) }
            }
            return JSONObject(output.toString("UTF-8"))
        } catch(e: IllegalStateException) { throw e }
        catch(_: java.net.SocketTimeoutException) { throw IllegalStateException("Яндекс не ответил вовремя. Проверьте сеть и повторите. Код мог истечь — при необходимости начните вход заново.") }
        catch(_: java.net.UnknownHostException) { throw IllegalStateException("Не удалось найти сервер Яндекса (DNS). Проверьте доступ к сети.") }
        catch(_: javax.net.ssl.SSLException) { throw IllegalStateException("Не удалось подтвердить защищённое соединение с Яндексом. Проверьте дату и время телефона и сетевое подключение.") }
        catch(_: Exception) { throw IllegalStateException("Не удалось связаться с Яндексом или прочитать его ответ. Проверьте сеть и повторите.") }
        finally { connection.disconnect() }
    }
}
