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
internal class GroupJoinHttpError(val code:Int,val reason:String):IllegalStateException(when {
    code==410 -> "Срок ссылки истёк или администратор её отозвал"
    code==404 -> "Ссылка или заявка больше недоступна"
    code==429 -> "Сервер приглашений занят. Попробуйте позже"
    reason=="provisioning_required" -> "Проверьте ключ создания ссылок"
    reason=="application_exists" -> "У этого профиля уже есть заявка на вступление"
    else -> "Сервер приглашений отклонил запрос (HTTP $code)"
})

internal class PublicGroupJoinClient(
    private val repo:Repository,
    private val openConnection:(URL)->HttpURLConnection={ it.openConnection() as HttpURLConnection },
    private val notify:(String,List<GroupJoinReview>)->Unit={_,_->}
) {
    private val mutation=Mutex()
    private val polling=Mutex()
    private var cursor=0
    private var applicantCursor=0
    private var groupDecisionCursor=0
    private var contactDecisionCursor=0
    private val reviews=MutableStateFlow<Map<String,List<GroupJoinReview>>>(emptyMap())
    val pending=reviews.asStateFlow()
    private val contactPolling=Mutex()
    private var contactCursor=0
    private var contactApplicantCursor=0
    private val contactReviews=MutableStateFlow<List<GroupJoinReview>>(emptyList())
    val pendingContacts=contactReviews.asStateFlow()
    var notifyContacts:(List<GroupJoinReview>)->Unit={}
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

    suspend fun configureContactReceiver(origin:String,provision:String?=null,renewalDay:Long?=null):String {
        val server=checkContactReceiver(checkReceiver(origin))
        repo.savePublicContactHosting(server,provision,renewalDay)
        return server
    }

    suspend fun checkContactReceiver(origin:String):String {
        val server=groupJoinOrigin(origin)
        exchange("$server/contact-health",healthOrigin=server)
        return server
    }

    suspend fun signOutContactHosting(origin:String) { repo.signOutPublicContactHosting(origin) }
    suspend fun saveContactHostingRenewal(origin:String,day:Long?) { repo.saveContactHostingRenewal(origin,day) }

    suspend fun saveReceiverRenewal(group:String,origin:String,day:Long?) {
        repo.savePublicGroupReceiverRenewal(group,origin,day)
    }

    suspend fun signOutHosting(group:String,origin:String) {
        repo.signOutPublicGroupHosting(group,origin)
    }

    suspend fun preview(url:String):GroupJoinPreview {
        val address=groupJoinAddress(url) ?: contactJoinAddress(url) ?: error("Нужна ссылка приглашения Submarine")
        val reply=exchange(address.url)
        val descriptor=descriptor(address,reply.text("descriptor"))
        val expires=reply["expires"]?.jsonPrimitive?.longOrNull
        require(expires==null || expires>now()) { "Срок ссылки истёк" }
        return GroupJoinPreview(address,descriptor,expires)
    }

    suspend fun create(group:String,origin:String,duration:GroupLinkDuration,provision:String):PublicGroupLink = mutation.withLock {
        val state=repo.state.value
        val stored=state.groups.firstOrNull { it.id==group }
        require(stored?.admin==repo.identity.id && !stored.closed && !stored.invited) { "Ссылку создаёт администратор группы" }
        createLink(group,stored.title,origin,duration,provision,contact=false)
    }

    suspend fun createContactLink(origin:String,duration:GroupLinkDuration,provision:String):PublicGroupLink = mutation.withLock {
        require(repo.state.value.publicContactOrigin==groupJoinOrigin(origin)) { "Подключите сервер приглашений" }
        createLink(repo.identity.id.take(32),repo.state.value.name,origin,duration,provision,contact=true)
    }

    private suspend fun saveLink(link:PublicGroupLink,contact:Boolean) {
        if(contact) repo.savePublicContactLink(link) else repo.savePublicGroupLink(link)
    }

    private suspend fun createLink(group:String,title:String,origin:String,duration:GroupLinkDuration,provision:String,contact:Boolean):PublicGroupLink {
        val state=repo.state.value
        val server=groupJoinOrigin(origin)
        val links=if(contact) state.publicContactLinks else state.publicGroupLinks
        require(state.diskUrl.isNotEmpty()) { "Подключите Яндекс Диск для обмена приглашениями" }
        require(links.none { it.group==group && it.active(now()) && groupJoinAddress(it.url,contact=contact)?.origin!=server }) {
            "Сначала отзовите ссылку на прежнем сервере приглашений"
        }
        require(provision.length in 32..256 && provision.all { it in '!'..'~' }) { "Введите ключ создания ссылок" }
        val draft=links.lastOrNull { it.group==group && it.creating }
        val link=if(draft!=null) {
            require(groupJoinAddress(draft.url,contact=contact)?.origin==server && draft.duration==duration.id) {
                "Сначала повторите создание ссылки с прежним сроком и адресом"
            }
            draft
        } else {
            val id=compactGroupId(newId())
            val admin=repo.cloudCrypto.invitation(state.name,state.diskUrl)
            val bytes=codec.encodeToString(PublicGroupDescriptor(group,id,title,server,admin,contact)).encodeToByteArray()
            val signed=wrap(SignedGroupDescriptor(groupJoinBase64(bytes),signature(bytes)))
            PublicGroupLink(group,GroupJoinAddress(server,id,contact).url,signed,duration.id,creating=true).also {
                saveLink(it,contact)
            }
        }
        val address=checkNotNull(groupJoinAddress(link.url,contact=contact))
        val result=try {
            command(address,"create",mapOf("descriptor" to link.descriptor,"duration" to link.duration,"group" to compactGroupId(group)),provision)
        } catch(e:GroupJoinHttpError) {
            if(e.code==403) {
                if(contact) repo.discardPublicContactDraft(link.url) else repo.discardPublicGroupLinkDraft(link.url)
            }
            throw e
        }
        return link.copy(creating=false,expires=result["expires"]?.jsonPrimitive?.longOrNull).also {
            saveLink(it,contact)
        }
    }

    suspend fun revoke(link:PublicGroupLink) = mutation.withLock {
        if(link.revoked) return@withLock
        val address=checkNotNull(groupJoinAddress(link.url) ?: contactJoinAddress(link.url))
        command(address,"revoke")
        saveLink(link.copy(revoked=true,reviewUntil=now()+RETENTION_SECONDS),address.contact)
    }

    suspend fun apply(invite:GroupJoinPreview) = mutation.withLock {
        val state=repo.state.value
        require(state.diskUrl.isNotEmpty()) { "Подключите Яндекс Диск для обмена сообщениями" }
        require(invite.expires==null || invite.expires>now()) { "Срок ссылки истёк" }
        val link=invite.descriptor
        val outgoing=if(link.contact) state.outgoingContactJoins else state.outgoingGroupJoins
        require(!link.contact || outgoing.none { it.url==invite.address.url && it.declined }) {
            "Заявка по этой ссылке уже была отклонена"
        }
        val existing=outgoing.firstOrNull { it.descriptor.group==link.group && !it.declined }
        val join=if(existing!=null) existing else {
            val id=compactGroupId(newId())
            val guest=repo.cloudCrypto.invitation(state.name,state.diskUrl)
            val payload=codec.encodeToString(PublicGroupRequest(link.group,link.link,id,guest)).encodeToByteArray()
            val encrypted=repo.cloudCrypto.encrypt(link.admin.joinPeer(),payload)
            val envelope=wrap(PublicGroupEnvelope(guest.signingKey,groupJoinBase64(encrypted)))
            OutgoingGroupJoin(link,invite.address.url,id,envelope,now()).also {
                if(link.contact) repo.queuePublicContactJoin(it) else repo.queuePublicGroupJoin(it)
            }
        }
        updateOutgoing(join)
    }

    suspend fun decideContact(review:GroupJoinReview,approve:Boolean) = contactPolling.withLock {
        require(repo.state.value.diskUrl.isNotEmpty() || !approve) { "Подключите Яндекс Диск для обмена сообщениями" }
        val choice=InvitationDecision(review,approve)
        repo.queueInvitationDecision(choice)
        attempt { sendDecision(choice) }
    }

    private suspend fun sendDecision(choice:InvitationDecision) {
        if(!repo.canSubmitGroupDecision(choice)) return
        val (url,request,guest)=choice.review
        val address=checkNotNull(groupJoinAddress(url,contact=choice.group==null))
        try {
            val decision=if(choice.approved) "approved" else "declined"
            val fields=mapOf("request" to request,"decision" to decision)
            val payload=if(address.contact) {
                val receipt=groupJoinBase64(repo.identity.sign(contactDecisionBytes(address,request,guest.fingerprint,decision)))
                fields+("receipt" to receipt)
            } else fields
            val reply=command(address,"decide",payload)
            require(reply.text("request")==request)
            require(reply.text("state")==decision)
            repo.finishInvitationDecision(choice)
            if(address.contact) publishContactReviews() else publishGroupReviews()
        } catch(e:GroupJoinHttpError) {
            if(e.reason in setOf("application_not_found","link_not_found","link_inactive","decision_conflict","owner_required")) {
                repo.refuseInvitationDecision(choice)
            }
            throw e
        }
    }

    private fun decisionBatch(decisions:List<InvitationDecision>,cursor:Int):List<InvitationDecision> =
        List(minOf(10,decisions.size)) { decisions[(cursor+it)%decisions.size] }

    internal fun restoreReviews() {
        publishGroupReviews()
        publishContactReviews()
    }

    private fun publishContactReviews() {
        val state=repo.state.value
        val value=state.publicContactLinks.flatMap { state.invitationReviews[it.url].orEmpty() }
        contactReviews.value=value
        notifyContacts(value)
    }

    private fun publishGroupReviews() {
        val state=repo.state.value
        val owned=state.groups.filter { it.admin==repo.identity.id && !it.closed && !it.invited }.map { it.id }.toSet()
        val value=state.publicGroupLinks.filter { it.group in owned }.groupBy { it.group }.mapValues { (_,links) ->
            links.flatMap { state.invitationReviews[it.url].orEmpty() }
        }
        val knownGroups=reviews.value.keys+state.publicGroupLinks.map { it.group }
        reviews.value=value
        for(group in knownGroups) notify(group,value[group].orEmpty())
    }

    suspend fun refreshContacts(reportErrors:Boolean=false) = contactPolling.withLock {
        publishContactReviews()
        val state=repo.state.value
        val decisions=state.invitationDecisions.filter { it.group==null && !it.refused }
        val due=decisionBatch(decisions,contactDecisionCursor)
        if(decisions.isNotEmpty()) contactDecisionCursor=(contactDecisionCursor+due.size)%decisions.size
        for(choice in due) attempt { sendDecision(choice) }
        val joins=state.outgoingContactJoins.filterNot { it.declined }
        val scheduled=if(joins.size<=4) joins else List(4) { joins[(contactApplicantCursor+it)%joins.size] }
        contactApplicantCursor=if(joins.isEmpty()) 0 else (contactApplicantCursor+scheduled.size)%joins.size
        for(join in scheduled) attempt {
            mutation.withLock { updateOutgoing(join) }
        }
        val time=now()
        val links=state.publicContactLinks.filter { !it.creating &&
            (it.reviewUntil ?: it.expires?.plus(RETENTION_SECONDS) ?: Long.MAX_VALUE)>time }
        var failure:Exception?=null
        val batch=if(reportErrors || links.size<=4) links else List(4) { links[(contactCursor+it)%links.size] }
        contactCursor=if(links.isEmpty()) 0 else (contactCursor+batch.size)%links.size
        for(link in batch) {
            try { repo.saveInvitationReviews(link.url,fetch(link,contact=true)) }
            catch(e:CancellationException) { throw e }
            catch(e:Exception) { if(failure==null) failure=e }
        }
        publishContactReviews()
        if(reportErrors) failure?.let { throw it }
    }

    suspend fun decide(group:String,review:GroupJoinReview,approve:Boolean) = polling.withLock { mutation.withLock {
        val choice=InvitationDecision(review,approve,group)
        repo.queueInvitationDecision(choice)
        attempt { sendDecision(choice) }
    } }

    suspend fun refresh(group:String?=null) = polling.withLock {
        publishGroupReviews()
        val state=repo.state.value
        val decisions=state.invitationDecisions.filter { it.group!=null && !it.refused &&
            (group==null || group==it.group) }
        val due=decisionBatch(decisions,if(group==null) groupDecisionCursor else 0)
        if(group==null && decisions.isNotEmpty()) groupDecisionCursor=(groupDecisionCursor+due.size)%decisions.size
        for(choice in due) attempt { mutation.withLock { sendDecision(choice) } }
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
        val groupLinks=state.publicGroupLinks.filter { group==null || group==it.group }
        val reviewTime=now()
        val links=groupLinks.filter { link ->
            !link.creating && ((link.reviewUntil ?: link.expires?.plus(RETENTION_SECONDS) ?: Long.MAX_VALUE)>reviewTime)
        }
        val list=if(group!=null || links.size<=4) links else List(4) { links[(cursor+it)%links.size] }
        if(group==null) cursor=if(links.isEmpty()) 0 else (cursor+list.size)%links.size
        var firstFailure:Exception?=null
        for(link in list) {
            try {
                val owned=state.groups.firstOrNull { it.id==link.group && it.admin==repo.identity.id }
                if(owned==null || owned.closed) {
                    if(!link.revoked && owned!=null) revoke(link)
                    continue
                }
                repo.saveInvitationReviews(link.url,fetch(link))
            } catch(e:CancellationException) { throw e }
            catch(e:Exception) {
                if(firstFailure==null) firstFailure=e
            }
        }
        publishGroupReviews()
        if(group!=null) firstFailure?.let { throw it }
    }

    private suspend fun updateOutgoing(join:OutgoingGroupJoin) {
        val address=checkNotNull(groupJoinAddress(join.url,contact=join.descriptor.contact))
        val reply=try {
            if(join.submitted) command(address,"status")
            else command(address,"apply",mapOf("envelope" to join.envelope,"request" to join.request))
        } catch(e:GroupJoinHttpError) {
            if(e.code==410 || e.code==404 && join.created+RETENTION_SECONDS<=now() || address.contact && !join.submitted && e.code==409) {
                if(address.contact) repo.updatePublicContactJoin(join.request,declined=true)
                else repo.updatePublicGroupJoin(join.request,declined=true)
            }
            throw e
        }
        require(reply.text("request")==join.request)
        val decision=reply.text("state")
        if(address.contact) {
            if(decision=="approved" || decision=="declined") {
                val receipt=Base64.getEncoder().encodeToString(groupJoinUnbase64(reply.text("receipt"),2200))
                require(verifyInvitationIdentitySignature(join.descriptor.admin,
                    contactDecisionBytes(address,join.request,repo.identity.id,decision),receipt)) {
                    "Подпись решения по заявке не подтверждена"
                }
            }
            repo.updatePublicContactJoin(join.request,approved=decision=="approved",declined=decision=="declined")
        } else repo.updatePublicGroupJoin(join.request,declined=decision=="declined")
    }

    private suspend fun fetch(link:PublicGroupLink,contact:Boolean=false):List<GroupJoinReview> {
        val address=checkNotNull(groupJoinAddress(link.url,contact=contact))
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
        require(body.link==address.id && body.origin==address.origin && body.contact==address.contact &&
            (if(address.contact) body.group==body.admin.fingerprint.take(32) else validId(body.group)) && body.title.length in 1..64 &&
            body.admin.fingerprint!=repo.identity.id &&
            verifyInvitationIdentitySignature(body.admin,bytes,signed.signature)) { "Подпись ссылки не подтверждена" }
        return body
    }

    private suspend fun command(address:GroupJoinAddress,action:String,data:Map<String,String> = emptyMap(),provision:String?=null):JsonObject {
        val values=JsonObject(data.toSortedMap().mapValues { JsonPrimitive(it.value) })
        val timestamp=now()
        val protocol=if(address.contact) "submarine-contact-join/v1" else "submarine-group-join/v1"
        val bytes=listOf(protocol,action,address.id,timestamp.toString(),
            digest(values.toString().encodeToByteArray())).joinToString("\n").encodeToByteArray()
        val body=buildJsonObject {
            put("action",action); put("time",timestamp); put("key",groupJoinBase64(repo.identity.publicKeyBytes))
            put("sig",groupJoinBase64(repo.identity.sign(bytes))); put("data",values)
        }
        val endpoint=if(address.contact) "contact-joins" else "group-joins"
        return exchange("${address.origin}/v1/$endpoint/${address.id}",body.toString(),provision)
    }

    private suspend fun exchange(url:String,body:String?=null,provision:String?=null,healthOrigin:String?=null):JsonObject=withContext(Dispatchers.IO) {
        val connection=openConnection(URL(url))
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
                    require(out.size()+count<=512*1024) { "Слишком большой ответ сервера приглашений" }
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
    private fun contactDecisionBytes(address:GroupJoinAddress,request:String,guest:String,decision:String):ByteArray =
        listOf("submarine-contact-decision/v1",address.origin,address.id,request,guest,decision).joinToString("\n").encodeToByteArray()
    private fun signature(bytes:ByteArray)=Base64.getEncoder().encodeToString(repo.identity.sign(bytes))
    private inline fun <reified T> wrap(value:T)=groupJoinBase64(codec.encodeToString(value).encodeToByteArray())
    private inline fun <reified T> unwrap(value:String,limit:Int)=codec.decodeFromString<T>(groupJoinUnbase64(value,limit).decodeToString())
    private fun JsonObject.text(name:String)=getValue(name).jsonPrimitive.content
    private suspend fun attempt(block:suspend ()->Unit) {
        try { block() } catch(e:CancellationException) { throw e } catch(_:Exception) { /* Retry during the next sync. */ }
    }
}
