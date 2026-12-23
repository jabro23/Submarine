package app.submarine

import android.content.ContextWrapper
import app.submarine.core.encodeInvitationLink
import app.submarine.net.signedDirectInvitation
import android.os.SystemClock
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.ChatIdlePolicy
import app.submarine.core.CallSignal
import app.submarine.core.DirectMessagePriority
import app.submarine.core.Kind
import app.submarine.core.MessageRoute
import app.submarine.core.newId
import app.submarine.core.messages
import app.submarine.data.Repository
import app.submarine.net.EmbeddedYggdrasil
import app.submarine.net.DirectAttachmentAttempt
import app.submarine.net.Identity
import app.submarine.net.YggdrasilTransport
import app.submarine.net.YggRtcControl
import app.submarine.net.DirectReadiness
import app.submarine.net.isYggNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.KeyStore

class TwoPhoneYggdrasilTest {
    @Test fun exchangesMessagesUsingOnlySignedInvitations()=runBlocking<Unit> {
        val role=InstrumentationRegistry.getArguments().getString("rtcRole")
        assumeTrue(role=="offer" || role=="answer")
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        check(app.packageName.endsWith(".audit3101") || app.packageName.endsWith(".conversationtest"))
        assertTrue("The test APK must bundle the ARM64 Yggdrasil engine",EmbeddedYggdrasil.available)
        val application=app.applicationContext as SubmarineApp
        val foreground=if(InstrumentationRegistry.getArguments().getString("rtcForeground")=="true") {
            ActivityScenario.launch(MainActivity::class.java).also {
                withTimeout(15_000) { application.repository.ready.first { ready -> ready } }
                it.onActivity { _ -> application.transport.stop() }
            }
        } else null
        application.stopService(Intent(application,ConnectionService::class.java))
        application.transport.stop()
        val connectivity=app.getSystemService(ConnectivityManager::class.java)
        val alias="ygg-test-"+newId()
        val folder=File(app.cacheDir,alias).apply { mkdirs() }
        val localInvite=File(app.cacheDir,"ygg-test-$role.invite")
        val remoteInvite=File(app.cacheDir,"ygg-test-$role.remote")
        val progress=File(app.cacheDir,"ygg-test-$role.progress")
        fun stage(name:String) {
            progress.appendText(name+"\n")
        }
        progress.writeText("")
        val context=object:ContextWrapper(app) {
            override fun getFilesDir()=folder
            override fun getDatabasePath(name:String)=File(folder,name)
        }
        val repo=Repository(context,Identity(alias))
        repo.load()
        repo.profile("Ygg test","")
        val offer=role=="offer"
        repo.directMessagePriority(if(offer) DirectMessagePriority.YGGDRASIL else DirectMessagePriority.WEBRTC)
        repo.chatIdlePolicy(if(offer) ChatIdlePolicy(4,20) else ChatIdlePolicy(8,10))
        val bootstrap=InstrumentationRegistry.getArguments().getString("rtcBootstrap")?.toInt()
            ?.let { EmbeddedYggdrasil.bootstrap.lines()[it] } ?: EmbeddedYggdrasil.bootstrap
        val signals=Channel<CallSignal>(8)
        val rtcControls=Channel<YggRtcControl>(8)
        val seen=java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val transport=YggdrasilTransport(repo,bootstrap,acceptCall={ _,signal ->
            if(!seen.add(signal.id) || signals.trySend(signal).isSuccess) signal.id else null
        },acceptRtcControl={ _,control -> rtcControls.trySend(control).isSuccess }) {
            connectivity.getNetworkCapabilities(connectivity.activeNetwork)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)==true
        }
        val listener=launch(Dispatchers.IO) { transport.listen() }
        val allowDispatch=java.util.concurrent.atomic.AtomicBoolean(true)
        val uploaded=java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val sender=launch(Dispatchers.IO) { transport.sendQueued(alreadyUploaded={ uploaded.toSet() }) { allowDispatch.get() } }
        val typing=launch(Dispatchers.IO) { transport.sendTypingUpdates() }
        try {
            withTimeout(25_000) { repo.yggdrasilInvitationHost.first { it!=null } }
            stage("local-node-started")
            // The test runner moves only invitations between devices. The messages use the overlay.
            withContext(Dispatchers.IO) {
                val asymmetric=InstrumentationRegistry.getArguments().getString("rtcOneSided")=="true"
                val invite=if(asymmetric && offer) encodeInvitationLink(
                    signedDirectInvitation(repo.identity,repo.state.value.name,emptyList(),
                        encryptionKey=repo.cloudCrypto.publicKey())) else repo.invitation(direct=true)
                localInvite.writeText(invite)
            }
            withTimeout(60_000) { while(!remoteInvite.isFile) delay(250) }
            val invitation=withContext(Dispatchers.IO) { repo.parseInvitation(remoteInvite.readText().trim()) }
            repo.addPeer(invitation,"")
            val peer=invitation.fingerprint
            stage("peer-invitation-accepted")
            withTimeout(45_000) { while(transport.localAddress()==null) delay(500) }
            stage("public-peer-connected")
            // A recent message was already delivered by Disk. A focused chat should still
            // establish Yggdrasil independently, without transmitting that confirmed event.
            allowDispatch.set(false)
            repo.send(peer,"warm-confirmed-$role")
            val warmEvent=repo.state.value.events.last()
            repo.acknowledge(warmEvent,MessageRoute.DISK)
            check(warmEvent.id !in repo.state.value.outbox)
            transport.focus(peer)
            val burst=if(InstrumentationRegistry.getArguments().getString("rtcOneSided")=="true") {
                (1..8).map { index ->
                    repo.send(peer,"early-$role-$index")
                    repo.state.value.events.last().id
                }
            } else emptyList()
            allowDispatch.set(true)
            withTimeout(80_000) { transport.activePeers.first { peer in it } }
            val oppositeRole=if(offer) "answer" else "offer"
            check(repo.state.value.events.none { it.origin==peer && it.text=="warm-confirmed-$oppositeRole" })
            stage("focused-route-opened-without-resending-confirmed-event")
            val readiness=DirectReadiness(newId(),System.currentTimeMillis())
            check(transport.sendRtcControl(repo.state.value.peers.first { it.id==peer },YggRtcControl(readiness=readiness)) { true })
            val incoming=withTimeout(10_000) { rtcControls.receive() }
            check(incoming.readiness?.available==null && incoming.id!=readiness.nonce)
            stage("authenticated-webrtc-readiness-exchanged-over-yggdrasil")
            if(burst.isNotEmpty()) {
                withTimeout(60_000) {
                    repo.state.first { state ->
                        burst.all { state.messageRoutes[it]==MessageRoute.YGGDRASIL } &&
                            state.events.count { it.origin==peer && it.text.startsWith("early-$oppositeRole-") }==8
                    }
                }
                stage("one-sided-route-established-under-burst")
            }
            repo.send(peer,"yggdrasil-$role")
            stage("message-queued")
            val original=repo.state.value.events.last { it.kind==Kind.MESSAGE && it.origin==repo.identity.id }
            val expected=if(role=="offer") "yggdrasil-answer" else "yggdrasil-offer"
            withTimeout(80_000) {
                repo.state.first { state ->
                    state.messageRoutes[original.id]==MessageRoute.YGGDRASIL &&
                        state.events.any { it.origin==peer && it.text==expected }
                }
            }
            stage("message-and-acknowledgment-confirmed")
            check(transport.activePeers.value[peer]?.since!=null)
            stage("verified-yggdrasil-peer-active")
            repo.send(peer,"yggdrasil-repeat-$role")
            val repeat=repo.state.value.events.last { it.kind==Kind.MESSAGE && it.origin==repo.identity.id }
            val expectedRepeat=if(role=="offer") "yggdrasil-repeat-answer" else "yggdrasil-repeat-offer"
            withTimeout(30_000) {
                repo.state.first { state ->
                    state.messageRoutes[repeat.id]==MessageRoute.YGGDRASIL &&
                        state.events.any { it.origin==peer && it.text==expectedRepeat }
                }
            }
            stage("repeat-message-and-acknowledgment-confirmed")
            if(InstrumentationRegistry.getArguments().getString("rtcReconnect")=="true") {
                val field=transport.javaClass.getDeclaredField("recentSockets").apply { isAccessible=true }
                val sockets=field.get(transport) as Map<*,*>
                val old=withTimeout(20_000) {
                    while(sockets[peer]==null) delay(100)
                    checkNotNull(sockets[peer])
                }
                (old.javaClass.getDeclaredField("socket").apply { isAccessible=true }.get(old) as java.net.Socket).close()
                val start=SystemClock.elapsedRealtime()
                withTimeout(45_000) {
                    while(sockets[peer]==null || sockets[peer]===old) delay(100)
                }
                stage("outbound-socket-recovered-ms="+(SystemClock.elapsedRealtime()-start))
            }
            // Pretend the next three entries were published to Disk, but are still unacknowledged.
            allowDispatch.set(false)
            val pending=(1..3).map { index ->
                repo.send(peer,"rescue-$role-$index")
                repo.state.value.events.last().id.also(uploaded::add)
            }
            allowDispatch.set(true)
            val otherRole=if(offer) "answer" else "offer"
            val expectedRescue=(1..3).map { "rescue-$otherRole-$it" }
            withTimeout(25_000) {
                repo.state.first { state ->
                    pending.all { state.messageRoutes[it]==MessageRoute.YGGDRASIL } &&
                        state.events.count { it.origin==peer && it.text in expectedRescue }==3
                }
            }
            val rescued=messages(repo.state.value,peer,repo.identity.id)
                .filter { it.base.origin==peer && it.text in expectedRescue }.map { it.text }
            check(rescued==expectedRescue)
            stage("already-uploaded-backlog-drained-in-order")
            if(InstrumentationRegistry.getArguments().getString("rtcAttachment")=="true") {
                val remote=repo.state.value.peers.single { it.id==peer }
                transport.observe(peer,invitation.hosts.single(::isYggNode)+"|"+System.currentTimeMillis(),attachments=true)
                val fixture=File(folder,"fixture.bin").apply {
                    writeBytes(kotlin.random.Random(if(offer) 1321 else 1322).nextBytes(128_000))
                }
                val attachment=repo.importFile(android.net.Uri.fromFile(fixture))
                repo.send(peer,"yggdrasil-attachment-$role",attachment=attachment)
                val event=repo.state.value.events.last()
                withTimeout(25_000) {
                    while(transport.sendAttachment(remote,event)!=DirectAttachmentAttempt.DELIVERED) delay(500)
                }
                val incoming=withTimeout(35_000) {
                    repo.state.first { state -> state.events.any { it.origin==peer && it.attachment!=null } }
                        .events.last { it.origin==peer && it.attachment!=null }
                }
                val expectedBytes=kotlin.random.Random(if(offer) 1322 else 1321).nextBytes(128_000)
                assertTrue(repo.attachmentBytes(peer,requireNotNull(incoming.attachment)).contentEquals(expectedBytes))
                assertTrue(repo.state.value.messageRoutes[event.id]==MessageRoute.YGGDRASIL)
                stage("attachment-and-hash-confirmed")
            }
            if(InstrumentationRegistry.getArguments().getString("rtcIdleTyping")=="true") {
                val initiallyConnected=transport.activePeers.value.getValue(peer).since
                transport.focus(peer)
                withTimeout(20_000) {
                    while(true) {
                        transport.noteTyping(peer,true)
                        if(transport.activePeers.value[peer]?.typingUntil?.let { it>SystemClock.elapsedRealtime() }==true) break
                        delay(700)
                    }
                }
                delay(1_500)
                transport.noteTyping(peer,false)
                withTimeout(10_000) {
                    while(transport.activePeers.value[peer]?.typingUntil?.let { it>SystemClock.elapsedRealtime() }==true) delay(150)
                }
                stage("typing-start-and-stop-confirmed")
                delay(105_000)
                repo.send(peer,"yggdrasil-after-idle-$role")
                val sent=repo.state.value.events.last { it.kind==Kind.MESSAGE && it.origin==repo.identity.id }
                val afterIdle=if(offer) "yggdrasil-after-idle-answer" else "yggdrasil-after-idle-offer"
                withTimeout(25_000) { repo.state.first { state ->
                    state.messageRoutes[sent.id]==MessageRoute.YGGDRASIL &&
                        state.events.any { it.origin==peer && it.text==afterIdle }
                } }
                check(transport.activePeers.value.getValue(peer).since==initiallyConnected)
                stage("direct-delivery-after-idle-confirmed")
            }
            if(InstrumentationRegistry.getArguments().getString("rtcMedia")=="true") {
                val call=java.util.UUID.nameUUIDFromBytes(listOf(repo.identity.id,peer).sorted().joinToString(":").encodeToByteArray()).toString()
                val target=repo.state.value.peers.single { it.id==peer }
                verifyYggVideoPath(app,requireNotNull(role),call,invitation.hosts.single(::isYggNode),
                    repo.addresses().toSet(),::stage,
                    verifyHandoff=InstrumentationRegistry.getArguments().getString("rtcHandoff")=="true",
                    sendSignal={ transport.sendCall(target,it,waitForRoute=true) },
                    receiveSignal={ kind ->
                        val received=signals.receive()
                        check(received.kind==kind) { "Expected $kind, got ${received.kind}" }
                        received
                    })
            }
        } finally {
            val state=repo.state.value
            stage("received="+state.events.any { it.kind==Kind.MESSAGE && it.origin!=repo.identity.id })
            stage("acknowledged="+state.messageRoutes.values.any { it==MessageRoute.YGGDRASIL })
            typing.cancelAndJoin()
            sender.cancelAndJoin()
            listener.cancelAndJoin()
            localInvite.delete()
            remoteInvite.delete()
            check(folder.canonicalFile.parentFile==app.cacheDir.canonicalFile)
            folder.deleteRecursively()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
            foreground?.close()
        }
    }
}
