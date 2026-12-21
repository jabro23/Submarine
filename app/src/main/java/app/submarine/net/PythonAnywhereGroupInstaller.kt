package app.submarine.net

import android.content.res.AssetManager
import app.submarine.core.codec
import app.submarine.core.groupJoinBase64
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

internal data class InstalledGroupReceiver(val origin:String,val provision:String,val renewalDay:Long?)

internal class PythonAnywhereGroupInstaller(private val assets:AssetManager) {
    suspend fun install(user:String,token:String,europe:Boolean,upgrade:Boolean=false):InstalledGroupReceiver=withContext(Dispatchers.IO) {
        val name=user.trim().lowercase()
        val credential=token.trim()
        require(name.matches(Regex("[a-z0-9]{1,32}"))) { "Введите имя аккаунта PythonAnywhere." }
        require(credential.matches(Regex("[a-fA-F0-9]{40}"))) { "Вставьте API-токен из настроек PythonAnywhere." }
        val region=if(europe) "eu" else "www"
        val domain=if(europe) "$name.eu.pythonanywhere.com" else "$name.pythonanywhere.com"
        val origin="https://$domain"
        val root="/home/$name/submarine-invites"
        val site="webapps/$domain/"
        val wsgi="/var/www/${domain.replace('.','_')}_wsgi.py"
        val pending="$root/.setup-wsgi"
        val loader=assets.open("group_join_pythonanywhere.py").use { it.readBytes() }
        val api=HostingApi("https://$region.pythonanywhere.com/api/v0/user/$name/",credential)

        val existingSite=api.get(site)
        val existed=existingSite!=null
        val current=if(existed) api.get("files/path$wsgi") else null
        val installed=current?.let { compatibleHostingLoader(it,loader) }==true
        if(existed && !installed) {
            val saved=api.get("files/path$pending")?.decodeToString()
            require(current!=null && saved==digest(current)) {
                "По этому адресу уже есть сайт. Выберите отдельный адрес для сервера приглашений."
            }
        }

        val configFile="$root/settings.json"
        val persisted=api.get("files/path$configFile")
        val key=if(persisted!=null) {
            val settings=runCatching { codec.parseToJsonElement(persisted.decodeToString()).jsonObject }.getOrNull()
            val saved=settings?.get("SUBMARINE_GROUP_JOIN_PROVISION_KEY")?.jsonPrimitive?.content.orEmpty()
            require(settings?.get("SUBMARINE_GROUP_JOIN_PUBLIC_ORIGIN")?.jsonPrimitive?.content==origin &&
                saved.length in 32..256 && saved.all { it in '!'..'~' }) {
                "На сервере уже есть настройки с другими параметрами."
            }
            saved
        } else {
            require(!installed) { "Файл настроек ранее установленного сервера недоступен." }
            groupJoinBase64(ByteArray(32).also { SecureRandom().nextBytes(it) })
        }

        if(!installed || upgrade) {
            val archive=assets.open("submarine-invites.pyz").use { it.readBytes() }
            api.upload("$root/submarine-invites.pyz",archive)
            if(persisted==null) api.upload(configFile,buildJsonObject {
                put("SUBMARINE_GROUP_JOIN_DB","$root/queue.sqlite")
                put("SUBMARINE_GROUP_JOIN_PUBLIC_ORIGIN",origin)
                put("SUBMARINE_GROUP_JOIN_PROVISION_KEY",key)
            }.toString().encodeToByteArray())
            if(!existed) {
                api.post("webapps/","domain_name=$domain&python_version=python313")
                val initial=checkNotNull(api.get("files/path$wsgi")) { "Не удалось получить конфигурацию нового сайта." }
                api.upload(pending,digest(initial).encodeToByteArray())
            }
            if(!installed) api.upload(wsgi,loader)
            api.post("${site}reload/","")
        }
        val details=api.get(site) ?: existingSite
        val renewalDay=details?.let { response ->
            runCatching {
                val expiry=codec.parseToJsonElement(response.decodeToString()).jsonObject["expiry"]?.jsonPrimitive?.contentOrNull
                expiry?.let { LocalDate.parse(it).toEpochDay() }
            }.getOrNull()
        }
        InstalledGroupReceiver(origin,key,renewalDay)
    }

    private class HostingApi(private val base:String,private val token:String) {
        fun get(path:String)=request(path,null,null)

        fun post(path:String,fields:String) {
            request(path,fields.encodeToByteArray(),"application/x-www-form-urlencoded")
        }

        fun upload(path:String,content:ByteArray) {
            val boundary=UUID.randomUUID().toString()
            val head=("--$boundary\r\nContent-Disposition: form-data; name=\"content\"; filename=\"submarine\"\r\n"+
                "Content-Type: application/octet-stream\r\n\r\n").encodeToByteArray()
            val end="\r\n--$boundary--\r\n".encodeToByteArray()
            request("files/path$path",head+content+end,"multipart/form-data; boundary=$boundary")
        }

        private fun request(path:String,data:ByteArray?,contentType:String?):ByteArray? {
            val connection=URL(base+path).openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects=false
                connection.useCaches=false
                connection.connectTimeout=10_000
                connection.readTimeout=20_000
                connection.setRequestProperty("Authorization","Token $token")
                if(data!=null) {
                    connection.requestMethod="POST"
                    connection.doOutput=true
                    connection.setRequestProperty("Content-Type",contentType)
                    connection.setFixedLengthStreamingMode(data.size)
                    connection.outputStream.use { it.write(data) }
                }
                val code=connection.responseCode
                if(code==404 && data==null) return null
                check(code in 200..299) {
                    when(code) {
                        401,403 -> "Проверьте API-токен, имя аккаунта и регион PythonAnywhere."
                        429 -> "PythonAnywhere занят. Повторите чуть позже."
                        else -> "PythonAnywhere отклонил действие (HTTP $code). Проверьте раздел Web."
                    }
                }
                return connection.inputStream.use { input ->
                    val result=ByteArrayOutputStream()
                    val buffer=ByteArray(4096)
                    while(true) {
                        val count=input.read(buffer)
                        if(count<0) break
                        check(result.size()+count<=64*1024) { "Слишком большой ответ PythonAnywhere." }
                        result.write(buffer,0,count)
                    }
                    result.toByteArray()
                }
            } finally { connection.disconnect() }
        }
    }
}

/** Android and iOS ship the same WSGI source with different line endings. */
internal fun compatibleHostingLoader(current:ByteArray,expected:ByteArray):Boolean =
    current.decodeToString().replace("\r\n","\n").trimEnd('\n')==
        expected.decodeToString().replace("\r\n","\n").trimEnd('\n')
