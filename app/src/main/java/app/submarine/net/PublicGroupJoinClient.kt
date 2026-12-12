package app.submarine.net

import app.submarine.core.*
import app.submarine.data.Repository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64

private const val RETENTION_SECONDS=30*24*3600L

internal data class GroupJoinPreview(val address:GroupJoinAddress,val descriptor:PublicGroupDescriptor,val expires:Long?)
internal data class GroupJoinReview(val url:String,val request:String,val guest:Invitation)

internal class GroupJoinHttpError(val code:Int,reason:String):IllegalStateException(when {
    code==410 -> "Срок ссылки истёк или администратор её отозвал"
    code==404 -> "Ссылка или заявка больше недоступна"
    code==429 -> "Приёмник занят. Попробуйте позже"
    reason=="provisioning_required" -> "Проверьте ключ создания ссылок"
    reason=="application_exists" -> "У этого профиля уже есть заявка на вступление"
    else -> "Приёмник отклонил запрос (HTTP $code)"
})

internal class PublicGroupJoinClient(
    private val repo:Repository,
    private val notify:(String,List<GroupJoinReview>)->Unit={_,_->}
) {
    private val mutation=Mutex()
    private val polling=Mutex()
    private var cursor=0
    private var applicantCursor=0
    private val reviews=MutableStateFlow<Map<String,List<GroupJoinReview>>>(emptyMap())
    val pending=reviews.asStateFlow()
    private fun now()=System.currentTimeMillis()/1000

    suspend fun configureReceiver(group:String,origin:String,provision:String?=null,renewalDay:Long?=null):String {
        val server=checkReceiver(origin)
        repo.savePublicGroupReceiver(group,server,provision,renewalDay)
        return server
    }

    suspend fun checkReceiver(origin:String):String {
        val server=groupJoinOrigin(origin)
        exchange("$server/health",healthOrigin=server)
        return server
    }

    suspend fun saveReceiverRenewal(group:String,origin:String,day:Long?) {
        repo.savePublicGroupReceiverRenewal(group,origin,day)
    }

    suspend fun preview(url:String):GroupJoinPreview {
        val address=groupJoinAddress(url) ?: error("Нужна ссылка на вступление в группу Submarine")
        val reply=exchange(address.url)
        val descriptor=descriptor(address,reply.text("descriptor"))
        val expires=reply["expires"]?.jsonPrimitive?.longOrNull
        require(expires==null || expires>now()) { "Срок ссылки истёк" }
        return GroupJoinPreview(address,descriptor,expires)
    }

    suspend fun create(group:String,origin:String,duration:GroupLinkDuration,provision:String):PublicGroupLink = mutation.withLock {
        val server=groupJoinOrigin(origin)
        val state=repo.state.value
        val stored=state.groups.firstOrNull { it.id==group }
        require(stored?.admin==repo.identity.id && !stored.closed && !stored.invited) { "Ссылку создаёт администратор группы" }
        require(state.diskUrl.isNotEmpty()) { "Подключите Яндекс Диск, чтобы принять нового участника" }
        require(state.publicGroupLinks.none { it.group==group && it.active(now()) && groupJoinAddress(it.url)?.origin!=server }) {
            "Сначала отзовите ссылку на прежнем приёмнике"
        }
        require(provision.length in 32..256 && provision.all { it in '!'..'~' }) { "Введите ключ приёмника" }
        val draft=state.publicGroupLinks.lastOrNull { it.group==group && it.creating }
        val link=if(draft!=null) {
            require(groupJoinAddress(draft.url)?.origin==server && draft.duration==duration.id) {
                "Сначала повторите создание ссылки с прежним сроком и адресом"
            }
            draft
        } else {
            val id=compactGroupId(newId())
            val admin=repo.cloudCrypto.invitation(state.name,state.diskUrl)
            val bytes=codec.encodeToString(PublicGroupDescriptor(group,id,stored.title,server,admin)).encodeToByteArray()
            val signed=wrap(SignedGroupDescriptor(groupJoinBase64(bytes),signature(bytes)))
            PublicGroupLink(group,GroupJoinAddress(server,id).url,signed,duration.id,creating=true).also {
                repo.savePublicGroupLink(it)
            }
        }
        val address=checkNotNull(groupJoinAddress(link.url))
        val result=try {
            command(address,"create",mapOf("descriptor" to link.descriptor,"duration" to link.duration,"group" to compactGroupId(group)),provision)
        } catch(e:GroupJoinHttpError) {
            if(e.code==403) repo.discardPublicGroupLinkDraft(link.url)
            throw e
        }
        link.copy(creating=false,expires=result["expires"]?.jsonPrimitive?.longOrNull).also {
            repo.savePublicGroupLink(it)
        }
    }

    suspend fun revoke(link:PublicGroupLink) = mutation.withLock {
        if(link.revoked) return@withLock
        val address=checkNotNull(groupJoinAddress(link.url))
        command(address,"revoke")
        repo.savePublicGroupLink(link.copy(revoked=true,reviewUntil=now()+RETENTION_SECONDS))
    }

    suspend fun apply(invite:GroupJoinPreview) = mutation.withLock {
        val state=repo.state.value
        require(state.diskUrl.isNotEmpty()) { "Подключите Яндекс Диск для обмена с группой" }
        require(invite.expires==null || invite.expires>now()) { "Срок ссылки истёк" }
        val link=invite.descriptor
        val existing=state.outgoingGroupJoins.firstOrNull { it.descriptor.group==link.group && !it.declined }
        val join=if(existing!=null) existing else {
            val id=compactGroupId(newId())
            val guest=repo.cloudCrypto.invitation(state.name,state.diskUrl)
            val payload=codec.encodeToString(PublicGroupRequest(link.group,link.link,id,guest)).encodeToByteArray()
            val encrypted=repo.cloudCrypto.encrypt(link.admin.joinPeer(),payload)
            val envelope=wrap(PublicGroupEnvelope(guest.signingKey,groupJoinBase64(encrypted)))
            OutgoingGroupJoin(link,invite.address.url,id,envelope,now()).also { repo.queuePublicGroupJoin(it) }
        }
        updateOutgoing(join)
    }

    suspend fun decide(group:String,review:GroupJoinReview,approve:Boolean) = polling.withLock { mutation.withLock {
        val address=checkNotNull(groupJoinAddress(review.url))
        require(repo.state.value.publicGroupLinks.any { it.group==group && it.url==review.url })
        if(approve) repo.approvePublicGroupJoin(group,review.guest)
        command(address,"decide",mapOf("request" to review.request,"decision" to if(approve) "approved" else "declined"))
        reviews.value=reviews.value.mapValues { (_,items) -> items.filterNot { it.url==review.url && it.request==review.request } }
        notify(group,reviews.value[group].orEmpty())
    } }

    suspend fun refresh(group:String?=null) = polling.withLock {
        val state=repo.state.value
        val joins=state.outgoingGroupJoins.filterNot { it.declined }
        val scheduled=if(group!=null) emptyList() else if(joins.size<=4) joins else
            List(4) { joins[(applicantCursor+it)%joins.size] }
        if(group==null) applicantCursor=if(joins.isEmpty()) 0 else (applicantCursor+scheduled.size)%joins.size
        for(join in scheduled) {
            if(state.groups.any { it.id==join.descriptor.group && !it.invited && !it.closed && repo.identity.id in it.members }) {
                repo.updatePublicGroupJoin(join.request,completed=true)
            } else {
                attempt { mutation.withLock { updateOutgoing(join) } }
            }
        }
        val links=state.publicGroupLinks.filter { link ->
            !link.creating && (group==null || group==link.group) &&
                ((link.reviewUntil ?: link.expires?.plus(RETENTION_SECONDS) ?: Long.MAX_VALUE)>now())
        }
        val list=if(group!=null || links.size<=4) links else List(4) { links[(cursor+it)%links.size] }
        cursor=if(links.isEmpty()) 0 else (cursor+list.size)%links.size
        var firstFailure:Exception?=null
        for(link in list) {
            try {
                val owned=state.groups.firstOrNull { it.id==link.group && it.admin==repo.identity.id }
                if(owned==null || owned.closed) {
                    if(!link.revoked && owned!=null) revoke(link)
                    reviews.value=reviews.value-link.group
                    notify(link.group,emptyList())
                    continue
                }
                val items=fetch(link)
                val current=reviews.value[link.group].orEmpty().filterNot { it.url==link.url }
                reviews.value=reviews.value+(link.group to (current+items))
                notify(link.group,reviews.value.getValue(link.group))
            } catch(e:CancellationException) { throw e }
            catch(e:Exception) {
                if(firstFailure==null) firstFailure=e
            }
        }
        if(group!=null) firstFailure?.let { throw it }
    }

    private suspend fun updateOutgoing(join:OutgoingGroupJoin) {
        val address=checkNotNull(groupJoinAddress(join.url))
        val reply=try {
            if(join.submitted) command(address,"status")
            else command(address,"apply",mapOf("envelope" to join.envelope,"request" to join.request))
        } catch(e:GroupJoinHttpError) {
            if(e.code==410 || e.code==404 && join.created+RETENTION_SECONDS<=now()) {
                repo.updatePublicGroupJoin(join.request,declined=true)
            }
            throw e
        }
        require(reply.text("request")==join.request)
        repo.updatePublicGroupJoin(join.request,declined=reply.text("state")=="declined")
    }

    private suspend fun fetch(link:PublicGroupLink):List<GroupJoinReview> {
        val address=checkNotNull(groupJoinAddress(link.url))
        val result=command(address,"list")["applications"]?.jsonArray.orEmpty()
        return result.take(30).mapNotNull { item ->
            runCatching {
                val obj=item.jsonObject
                val requester=obj.text("guest")
                val id=obj.text("request")
                require(groupJoinId(id) && requester.matches(Regex("[a-f0-9]{64}")))
                val sealed=unwrap<PublicGroupEnvelope>(obj.text("envelope"),16000)
                val credential=Peer(requester,"","",signingKey=sealed.key)
                val bytes=repo.cloudCrypto.decrypt(credential,groupJoinUnbase64(sealed.data,12000))
                val application=codec.decodeFromString<PublicGroupRequest>(bytes.decodeToString())
                require(application.group==link.group && application.link==address.id && application.request==id &&
                    application.guest.fingerprint==requester && application.guest.signingKey==sealed.key &&
                    verifyCloudInvitation(application.guest))
                GroupJoinReview(link.url,id,application.guest)
            }.getOrNull()
        }
    }

    private fun descriptor(address:GroupJoinAddress,encoded:String):PublicGroupDescriptor {
        val signed=unwrap<SignedGroupDescriptor>(encoded,9000)
        val bytes=groupJoinUnbase64(signed.data,7500)
        val body=codec.decodeFromString<PublicGroupDescriptor>(bytes.decodeToString())
        require(body.link==address.id && body.origin==address.origin && validId(body.group) && body.title.length in 1..64 &&
            body.admin.fingerprint!=repo.identity.id &&
            verifyInvitationIdentitySignature(body.admin,bytes,signed.signature)) { "Подпись ссылки не подтверждена" }
        return body
    }

    private suspend fun command(address:GroupJoinAddress,action:String,data:Map<String,String> = emptyMap(),provision:String?=null):JsonObject {
        val values=JsonObject(data.toSortedMap().mapValues { JsonPrimitive(it.value) })
        val timestamp=now()
        val bytes=listOf("submarine-group-join/v1",action,address.id,timestamp.toString(),
            digest(values.toString().encodeToByteArray())).joinToString("\n").encodeToByteArray()
        val body=buildJsonObject {
            put("action",action); put("time",timestamp); put("key",groupJoinBase64(repo.identity.publicKeyBytes))
            put("sig",groupJoinBase64(repo.identity.sign(bytes))); put("data",values)
        }
        return exchange("${address.origin}/v1/group-joins/${address.id}",body.toString(),provision)
    }

    private suspend fun exchange(url:String,body:String?=null,provision:String?=null,healthOrigin:String?=null):JsonObject=withContext(Dispatchers.IO) {
        val connection=URL(url).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects=false
            connection.connectTimeout=5_000; connection.readTimeout=7_000
            connection.setRequestProperty("Accept","application/json")
            if(healthOrigin!=null) {
                connection.useCaches=false
                connection.setRequestProperty("Cache-Control","no-cache")
            }
            if(body!=null) {
                connection.requestMethod="POST"
                connection.doOutput=true
                connection.setRequestProperty("Content-Type","application/json")
                provision?.let { connection.setRequestProperty("Authorization","Bearer $it") }
                val data=body.encodeToByteArray()
                connection.setFixedLengthStreamingMode(data.size)
                connection.outputStream.use { it.write(data) }
            }
            val code=connection.responseCode
            val response=(if(code==200) connection.inputStream else connection.errorStream)?.use { input ->
                val out=java.io.ByteArrayOutputStream()
                val buffer=ByteArray(8192)
                while(true) {
                    val count=input.read(buffer)
                    if(count<0) break
                    require(out.size()+count<=512*1024) { "Слишком большой ответ приёмника" }
                    out.write(buffer,0,count)
                }
                out.toString(Charsets.UTF_8.name())
            }.orEmpty()
            if(healthOrigin!=null) return@withContext groupJoinHealthResponse(healthOrigin,code,connection.contentType,response)
            if(code!=200) {
                val reason=runCatching { codec.parseToJsonElement(response).jsonObject.text("error") }.getOrDefault("")
                throw GroupJoinHttpError(code,reason)
            }
            codec.parseToJsonElement(response).jsonObject
        } finally { connection.disconnect() }
    }

    private fun Invitation.joinPeer()=Peer(fingerprint,name,"",diskUrl=diskUrl,signingKey=signingKey,encryptionKey=encryptionKey)
    private fun signature(bytes:ByteArray)=Base64.getEncoder().encodeToString(repo.identity.sign(bytes))
    private inline fun <reified T> wrap(value:T)=groupJoinBase64(codec.encodeToString(value).encodeToByteArray())
    private inline fun <reified T> unwrap(value:String,limit:Int)=codec.decodeFromString<T>(groupJoinUnbase64(value,limit).decodeToString())
    private fun JsonObject.text(name:String)=getValue(name).jsonPrimitive.content
    private suspend fun attempt(block:suspend ()->Unit) {
        try { block() } catch(e:CancellationException) { throw e } catch(_:Exception) { /* Retry during the next sync. */ }
    }
}
