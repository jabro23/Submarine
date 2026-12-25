package app.submarine.push

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.submarine.AlertSettings
import app.submarine.BuildConfig
import app.submarine.Diagnostics
import app.submarine.LauncherIcons
import app.submarine.MainActivity
import app.submarine.MessageNotifications
import app.submarine.R
import app.submarine.SubmarineApp
import app.submarine.core.Peer
import app.submarine.core.codec
import app.submarine.data.EncryptedFiles
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.json.JSONObject
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal const val PAIR_REQUEST_FILE="push-pair-request.bin"
internal const val PAIR_REPLY_FILE="push-pair-reply.bin"
private val pairingMetadataName=Regex("push-pair-(request|reply)-[a-f0-9]{32}\\.meta")
internal fun pairingFileKind(name:String):String? = when(name) {
    PAIR_REQUEST_FILE,PAIR_REPLY_FILE -> name
    else -> pairingMetadataName.matchEntire(name)?.groupValues?.get(1)?.let { "push-pair-$it.bin" }
}
internal fun pairingMetadataFile(file:String,nonce:String)="${file.removeSuffix(".bin")}-$nonce.meta"
private const val RECORD="push-pairing-v1"
private const val REPLY_RETRY_INTERVAL=10*60_000L
private const val MAX_REQUEST_RENEWALS=2

internal enum class PairingNotice { NONE, EXPIRED, FAILED, DECLINED }
internal data class PairingState(val canRequest:Boolean=false,val waiting:Boolean=false,val incomingName:String="",
    val requestId:String="",val operatorBusy:Boolean=false,val queued:Int=0,val canCancel:Boolean=false,
    val notice:PairingNotice=PairingNotice.NONE,val relayQueued:Int=0)
internal data class PairingDelivery(val file:String,val data:String,val nonce:String)
internal data class PairingReplyPoll(val peer:String,val nonce:String)

private val canonicalKeys=listOf("expires","nonce","profile","relay","replyKey")
private fun canonical(request:JSONObject):String = canonicalKeys.joinToString(",",prefix="{",postfix="}") { key ->
    val value=if(key=="expires") request.getLong(key).toString() else JSONObject.quote(request.getString(key))
    "${JSONObject.quote(key)}:$value"
}
private fun context(domain:String,request:JSONObject)="$domain\n${sprEncode(canonical(request).toByteArray())}".toByteArray()
private fun PendingPair.restore():PendingPair? = runCatching {
    val value=JSONObject(request)
    copy(nonce=value.getString("nonce"),expires=value.getLong("expires"))
}.getOrNull()

internal class PushPairing(private val app:SubmarineApp) {
    private val repo get()=app.repository
    private val relay get()=app.pushRelay
    private val operator=BuildConfig.PUSH_PAIRING_OPERATOR
    private val files by lazy { EncryptedFiles(app) }
    private val random=SecureRandom()
    private val lock=Mutex()
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private var record=PairRecord()
    private var loaded=false
    private var notice=PairingNotice.NONE
    private var relayQueued=0
    private var reviewIds:Set<String>?=null
    private var notified:PendingPair?=null
    private var nextQueueCheck=0L
    private var nextReplyProbe=0L
    private val ui=MutableStateFlow(PairingState())
    val state=ui.asStateFlow()
    @Volatile var exchangePeers:Set<String> = emptySet()
        private set
    @Volatile var replyPoll:PairingReplyPoll?=null
        private set

    fun start() {
        if(!operator.isHex(64) || relay.standard==null || !relay.supported) return
        scope.launch {
            repo.ready.first { it }
            while(isActive) {
                try { refreshQueueCount(); advance() }
                catch(e:CancellationException) { throw e }
                catch(_:Exception) { /* The persisted attempt budget and expiry drive the next step. */ }
                delay(5_000)
            }
        }
    }

    private suspend fun refreshQueueCount() {
        val now=android.os.SystemClock.elapsedRealtime()
        if(now<nextQueueCheck) return
        nextQueueCheck=now+30_000
        val visible=withContext(Dispatchers.Main.immediate) {
            ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        }
        val summary=if(visible && repo.identity.id==operator && !app.profileSession.signedOut.value &&
            relay.status.value.stage==RelayStage.REGISTERED) {
            try { relay.enrollmentSummary() }
            catch(e:CancellationException) { throw e }
            catch(_:Exception) { null }
        } else null
        lock.withLock {
            refresh()
            relayQueued=summary?.optInt("pending") ?: 0
            reviewIds=summary?.optJSONArray("review")?.let { ids ->
                (0 until ids.length()).map { ids.getString(it) }.toSet()
            }
            publish()
        }
        // The signed summary only lists profiles that already exist in the relay.
        // Populate their labels from the operator's own trusted contacts when the mailbox is idle.
        val idle=lock.withLock { record.operator==null && record.waiting.none { !it.submitted || it.decision.isNotEmpty() } }
        val missing=summary?.optJSONArray("missingLabels") ?: return
        if(!idle) return
        val labels=JSONObject()
        for(index in 0 until minOf(missing.length(),64)) {
            val profile=missing.optString(index)
            if(profile.isHex(64)) contactLabel(profile)?.let { labels.put(profile,it) }
            if(labels.length()>=8) break
        }
        if(labels.length()>0) {
            try { relay.submitPairing(JSONObject().put("intent","labels").put("labels",labels).toString()) }
            catch(e:CancellationException) { throw e }
            catch(_:Exception) { /* Busy mailbox. Retry on the next signed summary. */ }
        }
    }

    private fun save(value:PairRecord) {
        if(value!=record) {
            files.write(RECORD,codec.encodeToString(value).toByteArray())
            record=value
        }
        publish()
    }

    private fun refresh() {
        if(!loaded) {
            loaded=true
            if(files.exists(RECORD)) record=runCatching {
                val value=codec.decodeFromString<PairRecord>(files.read(RECORD).decodeToString())
                value.copy(requester=value.requester?.restore(),operator=value.operator?.restore(),
                    waiting=value.waiting.mapNotNull { it.restore() })
            }.getOrDefault(PairRecord())
        }
        val now=System.currentTimeMillis()
        val profile=repo.identity.id
        val signedIn=!app.profileSession.signedOut.value
        if(signedIn && !relay.status.value.enabled && record.requester?.let { !it.fresh(profile,now) && it.profile==profile }==true)
            notice=PairingNotice.EXPIRED
        val current=record.prune(profile,operator,signedIn,relay.status.value.enabled,now)
        if(current.requester?.let { contact(it.peer)==null }==true) notice=PairingNotice.FAILED
        save(current.copy(
            requester=current.requester?.takeIf { contact(it.peer)!=null },
            operator=current.operator?.takeIf { contact(it.peer)!=null },
            waiting=current.waiting.filter { contact(it.peer)!=null }
        ))
    }

    private fun contact(uid:String)=repo.state.value.peers.firstOrNull {
        it.id==uid && it.diskUrl.isNotEmpty() && it.signingKey.isNotEmpty() && it.encryptionKey.isNotEmpty()
    }

    private fun contactLabel(uid:String)=contact(uid)?.displayName?.filter { it.code>=32 && it.code!=127 }
        ?.trim()?.take(80)?.takeIf { it.isNotBlank() }

    private fun notifyEnrollment(peer:Peer) {
        val manager=app.getSystemService(NotificationManager::class.java)
        if(!manager.areNotificationsEnabled() || Build.VERSION.SDK_INT>=33 &&
            ContextCompat.checkSelfPermission(app,Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED) return
        val channel="push_enrollment_requests"
        if(manager.getNotificationChannel(channel)==null) manager.createNotificationChannel(
            NotificationChannel(channel,app.getString(R.string.push_pair_review),NotificationManager.IMPORTANCE_HIGH))
        val intent=Intent(app,MainActivity::class.java).setData(Uri.parse("submarine://push-requests"))
            .putExtra("push-requests",true).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val open=PendingIntent.getActivity(app,0,intent,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val title=app.getString(R.string.push_pair_review)
        val generic=app.getString(R.string.push_pair_notice_text)
        val icon=LauncherIcons.notificationIcon(app)
        val public=NotificationCompat.Builder(app,channel).setSmallIcon(icon).setContentTitle(title).setContentText(generic).build()
        val preview=!MessageNotifications.protected(app) && AlertSettings.showMessageContent(app)
        val notice=NotificationCompat.Builder(app,channel).setSmallIcon(icon).setContentTitle(title)
            .setContentText(if(preview) app.getString(R.string.push_pair_from,peer.displayName) else generic)
            .setPriority(NotificationCompat.PRIORITY_HIGH).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(public).setContentIntent(open).setAutoCancel(true).setTimeoutAfter(5*60_000L).build()
        try { manager.notify("push-enrollment/${peer.id}",8,notice) }
        catch(_:SecurityException) { /* Notification permission can change during enrollment. */ }
    }
    private fun publish() {
        val active=record.operator
        val incoming=if(signedInForQueue()) record.needingReview(reviewIds,relayQueued) else null
        val deciding=active?.takeIf { it==incoming }
        if(notified?.nonce!=incoming?.nonce) {
            notified?.let { app.getSystemService(NotificationManager::class.java).cancel("push-enrollment/${it.peer}",8) }
            notified=incoming
            incoming?.let { contact(it.peer)?.let(::notifyEnrollment) }
        }
        exchangePeers=listOfNotNull(record.requester?.takeIf { it.reply.isEmpty() }?.peer,
            active?.takeIf { it.reply.isNotEmpty() && !it.sent }?.peer).toSet()
        replyPoll=record.requester?.takeIf { it.sent && it.reply.isEmpty() }?.let { PairingReplyPoll(it.peer,it.nonce) }
        ui.value=PairingState(canRequest=relay.supported && relay.standard!=null && operator.isHex(64) &&
            repo.identity.id!=operator && repo.state.value.diskPath.isNotEmpty() && contact(operator)!=null &&
            !app.profileSession.signedOut.value,
            waiting=record.requester!=null,incomingName=incoming?.let { contact(it.peer)?.displayName }.orEmpty(),
            requestId=incoming?.nonce.orEmpty(),operatorBusy=active!=null && deciding==null,
            queued=if(incoming!=null) 1 else 0,
            canCancel=record.requester?.reply?.isEmpty()==true,notice=notice,
            relayQueued=if(repo.identity.id==operator && signedInForQueue()) relayQueued else 0)
    }

    private fun signedInForQueue() = !app.profileSession.signedOut.value && relay.status.value.stage==RelayStage.REGISTERED

    suspend fun request()=withContext(Dispatchers.IO) {
        relay.clearUnavailableRegistration()
        lock.withLock {
            refresh()
            if(!ui.value.canRequest || relay.status.value.enabled || record.requester!=null) return@withLock
            notice=PairingNotice.NONE
            save(record.copy(requester=newRequest(0)))
        }
        app.disk.wakePairing()
    }

    private fun newRequest(renewals:Int):PendingPair {
        val key=X25519PrivateKeyParameters(random)
        val request=JSONObject().put("relay",checkNotNull(relay.standard).relayId)
            .put("profile",repo.identity.id).put("nonce",ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it.toInt() and 255) })
            .put("expires",System.currentTimeMillis()+PAIRING_TTL).put("replyKey",sprEncode(key.generatePublicKey().encoded))
        request.put("signature",sprEncode(repo.identity.sign(context("submarine-push/pair/request/v1",request))))
        return checkNotNull(PendingPair(repo.identity.id,operator,request.toString(),sprEncode(key.encoded),renewals=renewals).restore())
    }

    suspend fun cancel()=withContext(Dispatchers.IO) { lock.withLock {
        if(record.requester?.reply?.isNotEmpty()==true) return@withLock
        notice=PairingNotice.NONE
        save(record.copy(requester=null))
    } }

    suspend fun decide(id:String,approve:Boolean)=withContext(Dispatchers.IO) {
        lock.withLock {
            refresh()
            val next=record.decide(id,approve,System.currentTimeMillis())
            if(next!=record) notice=PairingNotice.NONE
            save(next)
        }
        app.disk.wakePairing()
    }

    suspend fun outbound(peer:String):PairingDelivery? {
        if(!operator.isHex(64) || !relay.supported) return null
        return lock.withLock {
            refresh()
            val now=System.currentTimeMillis()
            record.requester?.takeIf { it.peer==peer && !it.sent && it.ready(now) }?.let {
                save(record.copy(requester=it.attempted(now)))
                return@withLock PairingDelivery(PAIR_REQUEST_FILE,it.request,it.nonce)
            }
            val active=record.operator?.takeIf { it.peer==peer && !it.sent && it.reply.isNotEmpty() && it.ready(now) }
                ?: return@withLock null
            save(record.copy(operator=active.attempted(now)))
            PairingDelivery(PAIR_REPLY_FILE,if(active.approved) active.reply else decline(active.nonce),active.nonce)
        }
    }

    suspend fun sent(peer:String,delivery:PairingDelivery) = lock.withLock {
        refresh()
        if(delivery.file==PAIR_REQUEST_FILE) {
            val pending=record.requester?.takeIf { it.peer==peer && it.request==delivery.data } ?: return@withLock
            save(record.copy(requester=pending.copy(sent=true,sentAt=System.currentTimeMillis()).nextStage()))
            Diagnostics.info { "push pairing request uploaded" }
        } else {
            val pending=record.operator?.takeIf { it.peer==peer &&
                (if(it.approved) it.reply else decline(it.nonce))==delivery.data } ?: return@withLock
            save(record.copy(operator=if(pending.approved) pending.copy(sent=true).nextStage() else null))
            Diagnostics.info { "push pairing reply uploaded" }
        }
    }

    private fun decline(nonce:String)=JSONObject().put("declined",nonce).toString()

    private suspend fun advance() {
        val forward=lock.withLock {
            refresh()
            record.operator==null && record.waiting.any { it.ready(System.currentTimeMillis()) }
        }
        if(forward && relay.hasPairingQueue()) lock.withLock {
            refresh()
            save(record.moveToRelay(System.currentTimeMillis()))
        }
        val probe=replyPoll
        val elapsed=android.os.SystemClock.elapsedRealtime()
        if(probe!=null && elapsed>=nextReplyProbe) {
            nextReplyProbe=elapsed+20_000L
            app.disk.fetchPairingReply(probe)
        } else if(repo.identity.id==operator && elapsed>=nextReplyProbe) {
            nextReplyProbe=elapsed+20_000L
            app.disk.fetchFocusedPairingRequest()
        }
        val work=lock.withLock {
            refresh()
            val now=System.currentTimeMillis()
            val pending=record.requester
            val active=record.operator
            if(pending!=null && (!pending.sent || pending.reply.isNotEmpty()) &&
                pending.attempts>=MAX_PAIRING_ATTEMPTS && now>=pending.nextAttempt) {
                notice=PairingNotice.FAILED
                save(record.copy(requester=null))
            }
            if(pending!=null && pending.sent && pending.reply.isEmpty() && pending.renewals<MAX_REQUEST_RENEWALS &&
                now-(pending.sentAt.takeIf { it>0 } ?: (pending.expires-PAIRING_TTL))>=REPLY_RETRY_INTERVAL*(pending.renewals+1)) {
                // A server-side approval can expire while its encrypted reply is delayed by the disk.
                // Renew with a fresh nonce and reply key; the relay deduplicates the previous request.
                save(record.copy(requester=newRequest(pending.renewals+1)))
                app.disk.wakePairing()
            }
            if(active!=null && active.attempts>=MAX_PAIRING_ATTEMPTS && now>=active.nextAttempt) {
                if(active.relayQueued && active.submitted && active.reply.isEmpty()) {
                    save(record.copy(operator=active.copy(attempts=0,nextAttempt=now+120_000L)))
                } else {
                    notice=PairingNotice.FAILED
                    save(record.copy(operator=null))
                }
            }
            record.requester?.takeIf { it.reply.isNotEmpty() && it.ready(now) }?.let {
                return@withLock it.attempted(now).also { work -> save(record.copy(requester=work)) }
            }
            record.operator?.takeIf { it.approved && (it.reply.isEmpty() || it.sent) && it.ready(now) }?.let {
                return@withLock it.attempted(now).also { work -> save(record.copy(operator=work)) }
            }
            null
        } ?: return
        if(work.key.isNotEmpty()) {
            activate(work)
        } else {
            val response=relay.pairingReply()
            if(work.sent) {
                if(response?.optString("nonce")==work.nonce) relay.clearPairingReply()
                updateOperator(work,null)
            } else if(response!=null) {
                val nonce=response.getString("nonce")
                val payload=response.getString("data")
                val decoded=readRelayRecord(checkNotNull(relay.standard),JSONObject(payload))
                require(decoded.getString("request")==nonce)
                val accepted=lock.withLock {
                    if(record.operator!=work) return@withLock false
                    val next=record.takeReply(nonce,payload,System.currentTimeMillis())
                    val found=next!=record
                    if(found) save(next)
                    found
                }
                if(accepted) {
                    Diagnostics.info { "push pairing relay reply received" }
                    app.disk.wakePairing()
                }
                else if(lock.withLock { nonce in record.reviewed && nonce!=record.operator?.nonce &&
                        record.waiting.none { it.nonce==nonce } }) relay.clearPairingReply()
            } else if(!work.submitted) {
                val spki=android.util.Base64.decode(checkNotNull(contact(work.peer)).signingKey,android.util.Base64.DEFAULT)
                val request=JSONObject().put("spki",sprEncode(spki)).put("request",JSONObject(work.request))
                val envelope=if(work.relayQueued) JSONObject().put("intent","queue").put("envelope",request).apply {
                    contactLabel(work.peer)?.let { put("label",it) }
                } else request
                relay.submitPairing(envelope.toString())
                updateOperator(work,work.copy(submitted=true).nextStage())
                nextQueueCheck=0L
            } else if(work.relayQueued && work.decision.isNotEmpty() && !work.decisionSent) {
                relay.submitPairing(JSONObject().put("intent",work.decision).put("nonce",work.nonce).toString())
                updateOperator(work,work.copy(decisionSent=true).nextStage())
            } else if(work.relayQueued && work.submitted) {
                lock.withLock {
                    if(record.operator==work) save(record.deferOperator(System.currentTimeMillis()))
                }
            }
        }
    }

    private suspend fun updateOperator(previous:PendingPair,next:PendingPair?)=lock.withLock {
        refresh()
        if(record.operator==previous) {
            notice=PairingNotice.NONE
            save(record.copy(operator=next))
        }
    }

    private suspend fun activate(pending:PendingPair) {
        val descriptor=checkNotNull(relay.standard)
        val response=readRelayRecord(descriptor,JSONObject(pending.reply))
        if(response.optString("error").isNotEmpty()) {
            lock.withLock {
                if(record.requester==pending) {
                    notice=if(response.optString("error")=="declined") PairingNotice.DECLINED else PairingNotice.FAILED
                    save(record.copy(requester=null))
                }
            }
            return
        }
        val request=JSONObject(pending.request)
        val box=sprDecode(response.getString("box"))
        require(box.size>60)
        val shared=ByteArray(32)
        X25519Agreement().apply {
            init(X25519PrivateKeyParameters(sprDecode(pending.key),0))
            calculateAgreement(X25519PublicKeyParameters(box,0),shared,0)
        }
        val associated=context("submarine-push/pair/response/v1",request)
        val mac=Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(ByteArray(32),"HmacSHA256"))
        mac.init(SecretKeySpec(mac.doFinal(shared),"HmacSHA256"))
        val aes=mac.doFinal(associated+byteArrayOf(1))
        val raw=Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE,SecretKeySpec(aes,"AES"),GCMParameterSpec(128,box.copyOfRange(32,44)))
            updateAAD(associated)
            doFinal(box,44,box.size-44).decodeToString()
        }
        val decoded=codec.decodeFromString<RelayTicket>(raw)
        val now=System.currentTimeMillis()
        require(decoded.descriptor==descriptor && decoded.until<=pending.expires && pending.fresh(repo.identity.id,now))
        if(decoded.until<=now) {
            lock.withLock {
                if(record.requester==pending) {
                    if(pending.renewals<MAX_REQUEST_RENEWALS) {
                        save(record.copy(requester=newRequest(pending.renewals+1)))
                        app.disk.wakePairing()
                    } else {
                        notice=PairingNotice.EXPIRED
                        save(record.copy(requester=null))
                    }
                }
            }
            return
        }
        val ticket=relay.preview(raw,true)
        relay.enable(ticket,requireUnused=true)
        if(relay.status.value.enabled) lock.withLock {
            if(record.requester==pending) {
                notice=PairingNotice.NONE
                save(record.copy(requester=null))
            }
        }
    }

    suspend fun receive(peer:Peer,file:String,data:String):Boolean {
        if(!operator.isHex(64) || !relay.supported || data.length>8192) return true
        val kind=pairingFileKind(file) ?: return true
        return lock.withLock {
            refresh()
            if(app.profileSession.signedOut.value) return@withLock true
            val descriptor=relay.standard ?: return@withLock true
            try {
                val value=JSONObject(data)
                val now=System.currentTimeMillis()
                if(kind==PAIR_REQUEST_FILE && repo.identity.id==operator && contact(peer.id)!=null) {
                    val identifier=value.getString("nonce")
                    if(value.getString("relay")==descriptor.relayId &&
                        value.getString("profile")==peer.id && identifier.isHex(32) &&
                        value.getLong("expires")-now in 1L..(PAIRING_TTL+PAIRING_CLOCK_MARGIN)) {
                        val item=checkNotNull(PendingPair(operator,peer.id,data).restore())
                        val next=record.enqueue(item)
                        if(next==record && record.waiting.size+(if(record.operator==null) 0 else 1)>=MAX_PAIRING_WAITING &&
                            identifier !in record.reviewed && record.waiting.none { it.peer==peer.id } &&
                            record.operator?.peer!=peer.id) return@withLock false
                        if(next!=record) {
                            save(next)
                            Diagnostics.info { "push pairing request downloaded" }
                            nextQueueCheck=0L
                        }
                    }
                } else if(kind==PAIR_REPLY_FILE && peer.id==operator && contact(peer.id)!=null) {
                    val pending=record.requester ?: return@withLock true
                    if(value.optString("declined")==pending.nonce && pending.reply.isEmpty()) {
                        notice=PairingNotice.DECLINED
                        save(record.copy(requester=null))
                        return@withLock true
                    }
                    val response=readRelayRecord(descriptor,value)
                    if(response.getString("request")==pending.nonce && pending.reply.isEmpty()) {
                        save(record.copy(requester=pending.copy(reply=data).nextStage()))
                        Diagnostics.info { "push pairing reply downloaded" }
                    } else if(pending.reply.isEmpty()) Diagnostics.info { "push pairing reply belongs to an earlier request" }
                }
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) { /* An invalid or unrelated packet must not replace a waiting request. */ }
            true
        }
    }
}
