package app.submarine

import android.app.Activity
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.Packet
import app.submarine.core.CallSignal
import app.submarine.core.CallSignalKind
import app.submarine.core.messages
import app.submarine.core.newId
import app.submarine.data.Repository
import app.submarine.net.Identity
import app.submarine.net.InternetMessages
import app.submarine.net.DirectReadiness
import app.submarine.net.ServiceReachability
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class InternetMessagesTest {
    @Test fun encryptedDirectDeliveryAndCloudReplayUseTheSameEvent()=runBlocking<Unit> {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val context=instrumentation.targetContext
        val testId=newId()
        val root=File(context.cacheDir,"internet-messages-$testId").apply { mkdirs() }
        val before=BackgroundConnection.visible
        val diagnosticsBefore=Diagnostics.enabled.value
        val aliasA="internet-messages-a-$testId"
        val aliasB="internet-messages-b-$testId"
        suspend fun client(label:String,alias:String):Repository {
            val directory=File(root,label).apply { mkdirs() }
            val sandbox=object:ContextWrapper(context) { override fun getFilesDir()=directory }
            return Repository(sandbox,Identity(alias)).also {
                it.load()
                it.profile(label,"")
                it.configureDisk("app:/submarine-${newId()}","https://disk.yandex.ru/d/test-$label")
                it.internetMessages(true)
            }
        }
        val alice=client("Alice",aliasA)
        val bob=client("Bob",aliasB)
        alice.chatIdlePolicy(app.submarine.core.ChatIdlePolicy(4,20))
        bob.chatIdlePolicy(app.submarine.core.ChatIdlePolicy(8,10))
        alice.addPeer(alice.parseInvitation(bob.invitation()),"")
        bob.addPeer(bob.parseInvitation(alice.invitation()),"")
        val aliceLink=MutableStateFlow<Boolean?>(null)
        val bobLink=MutableStateFlow<Boolean?>(null)
        val requested=MutableStateFlow<Pair<String,DirectReadiness>?>(null)
        val aliceNetwork=MutableStateFlow<Boolean?>(true)
        val bobNetwork=MutableStateFlow<Boolean?>(null)
        val timeOffset=AtomicLong()
        val clock={android.os.SystemClock.elapsedRealtime()+timeOffset.get()}
        val aliceAttempts=AtomicInteger()
        val probeCount=AtomicInteger()
        val receivedOffer=MutableStateFlow<CallSignal?>(null)
        val retainBackground=java.util.concurrent.atomic.AtomicBoolean(false)
        lateinit var one:InternetMessages
        lateinit var two:InternetMessages
        one=InternetMessages(context,alice,{ _,signal -> launch { two.accept(alice.identity.id,signal) } },
            probePeer={ peer,probe -> probeCount.incrementAndGet(); launch {
                requested.value=peer to probe
                two.answerProbe(alice.identity.id,probe)?.let { proof ->
                    one.acceptProof(peer,proof)
                }
            } },
            online={ _,typing -> aliceLink.value=typing },connecting={ aliceAttempts.incrementAndGet() },
            localReadiness={aliceNetwork.value},elapsedNow=clock,retainBackgroundLink=retainBackground::get)
        two=InternetMessages(context,bob,{ _,signal -> launch { one.accept(bob.identity.id,signal) } },
            probePeer={ peer,probe -> launch {
                one.answerProbe(bob.identity.id,probe)?.let { proof -> two.acceptProof(peer,proof) }
            } },online={ _,typing -> bobLink.value=typing },
            callOffer={ peer,signal ->
                assertEquals(alice.identity.id,peer)
                receivedOffer.value=signal
                signal.id
            },localReadiness={bobNetwork.value},elapsedNow=clock)
        var foregroundActivity:Activity?=null
        try {
            foregroundActivity=instrumentation.startActivitySync(Intent(context,MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            BackgroundConnection.visible=true
            Diagnostics.enabled.value=true
            if(InstrumentationRegistry.getArguments().getString("reportNetwork")=="true") {
                val access=withTimeoutOrNull(12_000) { ServiceReachability(context).checkOnce() }
                Diagnostics.info { "direct messages: device network access=${access ?: "timeout"}" }
            }
            one.focus(bob.identity.id).join()
            one.visibilityChanged(true)
            one.typing(bob.identity.id,true).join()
            one.typing(bob.identity.id,false).join()
            one.tick(emptySet())
            assertEquals("The default must wait until a message is sent",0,probeCount.get())
            assertTrue(one.probingPeers.first().isEmpty())
            alice.send(bob.identity.id,"Direct message on both routes")
            val original=alice.state.value.events.single()
            aliceNetwork.value=false
            assertFalse(one.dispatch(bob.identity.id,original))
            assertEquals(0,probeCount.get())
            aliceNetwork.value=true
            assertFalse(one.dispatch(bob.identity.id,original))
            val (_,probe)=withTimeout(5_000) { requested.first { it!=null }!! }
            assertEquals("The check is visible while waiting for the peer",setOf(bob.identity.id),one.probingPeers.first())
            assertNull("Checking is not a negative answer",two.answerProbe(alice.identity.id,probe))
            bobNetwork.value=false
            one.acceptProof(bob.identity.id,requireNotNull(two.answerProbe(alice.identity.id,probe)))
            assertEquals("A negative reply must leave WebRTC idle",0,aliceAttempts.get())
            assertTrue("A completed check must clear its status",one.probingPeers.first().isEmpty())
            assertNull(aliceLink.value)
            assertFalse(one.dispatch(bob.identity.id,original))
            assertEquals("A negative answer suppresses repeated probes",1,probeCount.get())
            // Disk delivers the message before the direct route is ready.
            assertEquals(original.id,bob.receive(alice.identity.id,Packet(name="Alice",status="",event=original)).acknowledgment)
            alice.acknowledge(original,app.submarine.core.MessageRoute.DISK)
            assertTrue(alice.state.value.outbox.isEmpty())
            bobNetwork.value=true
            timeOffset.addAndGet(3_000)
            one.tick(emptySet())
            assertEquals("A focused route recovers even after Disk has confirmed delivery",2,probeCount.get())
            assertTrue("The peers should establish WebRTC after the positive readiness reply",withTimeoutOrNull(25_000) {
                aliceLink.first { it!=null }
                bobLink.first { it!=null }
                true
            }==true)
            assertTrue("The running channel no longer needs a readiness check",one.probingPeers.first().isEmpty())
            repeat(15) {
                timeOffset.addAndGet(46_000)
                one.tick(emptySet())
                delay(110)
                two.tick(emptySet())
            }
            assertNotNull("The focused channel survives the ordinary idle timeout",aliceLink.value)
            assertNotNull("The other peer stays open past its own ten-minute setting",bobLink.value)
            val offer=CallSignal(callId=newId(),kind=CallSignalKind.OFFER,body="offer over the encrypted channel")
            assertTrue(one.dispatchCallOffer(bob.identity.id,offer))
            assertEquals(offer,receivedOffer.value)
            one.typing(bob.identity.id,true).join()
            withTimeout(5_000) { bobLink.first { it==true } }
            one.typing(bob.identity.id,false).join()
            withTimeout(5_000) { bobLink.first { it==false } }
            BackgroundConnection.visible=false
            one.visibilityChanged(false)
            one.tick(emptySet())
            assertNotNull("A brief pause should preserve the open channel",aliceLink.value)
            BackgroundConnection.visible=true
            one.visibilityChanged(true)
            one.typing(bob.identity.id,true).join()
            withTimeout(5_000) { bobLink.first { it==true } }
            one.typing(bob.identity.id,false).join()
            withTimeout(5_000) { bobLink.first { it==false } }
            assertTrue(one.dispatch(bob.identity.id,original))
            withTimeout(5_000) { alice.state.first { original.id in it.delivered } }
            assertEquals(original.id,bob.receive(alice.identity.id,Packet(name="Alice",status="",event=original)).acknowledgment)
            assertEquals(listOf("Direct message on both routes"),messages(bob.state.value,alice.identity.id,bob.identity.id).map { it.text })
            // Exercise the new encrypted, bounded multi-frame attachment path.
            val fixture=File(root,"attachment.bin").apply { writeBytes(kotlin.random.Random(918).nextBytes(80_000)) }
            val attachment=alice.importFile(android.net.Uri.fromFile(fixture))
            alice.send(bob.identity.id,"Direct attachment",attachment=attachment)
            val attachmentEvent=alice.state.value.events.last()
            val recipient=alice.state.value.peers.single { it.id==bob.identity.id }
            assertEquals("Direct attachment transfer failed",app.submarine.net.DirectAttachmentAttempt.DELIVERED,one.sendAttachment(recipient,attachmentEvent))
            assertEquals(app.submarine.core.MessageRoute.WEBRTC,alice.state.value.messageRoutes[attachmentEvent.id])
            assertArrayEquals(fixture.readBytes(),bob.attachmentBytes(alice.identity.id,attachment))
            val batch=(1..3).map { index ->
                val next=alice.importFile(android.net.Uri.fromFile(fixture))
                alice.send(bob.identity.id,"Queued attachment $index",attachment=next)
                alice.state.value.events.last() to next
            }
            val busyCount=AtomicInteger()
            coroutineScope {
                batch.map { (event,_) -> async {
                    withTimeout(25_000) {
                        while(true) when(val result=one.sendAttachment(recipient,event)) {
                            app.submarine.net.DirectAttachmentAttempt.DELIVERED -> break
                            app.submarine.net.DirectAttachmentAttempt.BUSY,
                            app.submarine.net.DirectAttachmentAttempt.IN_PROGRESS -> { busyCount.incrementAndGet();delay(100) }
                            else -> error("Attachment queue failed: $result")
                        }
                    }
                } }.awaitAll()
            }
            assertTrue("The test must exercise a busy attachment slot",busyCount.get()>0)
            batch.forEach { (event,file) ->
                assertEquals(app.submarine.core.MessageRoute.WEBRTC,alice.state.value.messageRoutes[event.id])
                assertArrayEquals(fixture.readBytes(),bob.attachmentBytes(alice.identity.id,file))
            }
            alice.send(bob.identity.id,"Receipt over direct route")
            val diskEvent=alice.state.value.events.last()
            assertEquals(diskEvent.id,bob.receive(alice.identity.id,Packet(name="Alice",status="",event=diskEvent)).acknowledgment)
            assertTrue(two.sendDiskReceipts(alice.identity.id,listOf(diskEvent.id)))
            assertEquals(app.submarine.core.MessageRoute.DISK,alice.state.value.messageRoutes[diskEvent.id])

            // The Disk already has these event IDs; one recipient received the last event,
            // but the sender still has no receipt. The open channel rescues the entire queue.
            val pendingText=listOf("rescue first","rescue second","rescue third")
            val pendingEvents=pendingText.map { text ->
                alice.send(bob.identity.id,text)
                alice.state.value.events.last()
            }
            val last=pendingEvents.last()
            assertEquals(last.id,bob.receive(alice.identity.id,Packet(name="Alice",status="",event=last)).acknowledgment)
            val uploaded=pendingEvents.map { it.id }.toSet()
            withTimeout(10_000) {
                while(!alice.state.value.delivered.containsAll(uploaded)) {
                    one.tick(uploaded)
                    delay(100)
                }
            }
            assertEquals(pendingText,messages(bob.state.value,alice.identity.id,bob.identity.id)
                .filter { it.base.id in uploaded }.map { it.text })
            assertTrue(uploaded.none { it in alice.state.value.outbox })
            val beforeResume=probeCount.get()
            retainBackground.set(true)
            BackgroundConnection.visible=false
            one.visibilityChanged(false)
            timeOffset.addAndGet(16_000)
            one.tick(emptySet())
            assertNotNull("A foreground service keeps the established link past the background grace",aliceLink.value)
            retainBackground.set(false)
            one.tick(emptySet())
            assertNull("A long pause closes the previous channel",aliceLink.value)
            assertEquals("The app must not probe while in the background",beforeResume,probeCount.get())
            BackgroundConnection.visible=true
            one.visibilityChanged(true)
            assertEquals("Returning to the same conversation starts a fresh readiness check",beforeResume+1,probeCount.get())
            assertNotNull("The channel should restore without waiting for a new message",
                withTimeoutOrNull(25_000) { aliceLink.first { it!=null } })

            aliceNetwork.value=false
            one.tick(emptySet())
            assertNull("Loss of local access closes an existing direct channel",aliceLink.value)
            aliceNetwork.value=true
            one.stop().join()
            assertFalse(one.dispatchCallOffer(bob.identity.id,offer))
            alice.send(bob.identity.id,"Eligible for Disk after disconnect")
            BackgroundConnection.visible=false
            assertFalse(one.dispatch(bob.identity.id,alice.state.value.events.last()))
            BackgroundConnection.visible=true
            one.visibilityChanged(true)
            assertFalse(one.dispatch(bob.identity.id,alice.state.value.events.last()))
            assertNotNull("Sending a new message should restore the WebRTC route",
                withTimeoutOrNull(25_000) { aliceLink.first { it!=null } })
            one.typing(bob.identity.id,true).join()
            withTimeout(5_000) { bobLink.first { it==true } }
            // Finish the focused recovery window before testing idle polling.
            one.tick(emptySet())
            timeOffset.addAndGet(121_000)
            one.tick(emptySet())
            one.stop().join()
            one.focus(null).join()
            alice.directProbeOnOpen(true)
            aliceNetwork.value=false
            bobNetwork.value=false
            val beforeOpen=probeCount.get()
            val previousNonce=requested.value?.second?.nonce
            one.focus(bob.identity.id).join()
            one.tick(emptySet())
            assertEquals("Opening mode still waits for local access",beforeOpen,probeCount.get())
            aliceNetwork.value=true
            one.tick(emptySet())
            assertEquals("Opening mode sends a readiness probe without a message",beforeOpen+1,probeCount.get())
            val openingProbe=withTimeout(5_000) { requested.first { it!=null && it.second.nonce!=previousNonce }!!.second }
            one.acceptProof(bob.identity.id,requireNotNull(two.answerProbe(alice.identity.id,openingProbe)))
            assertNull("Peer readiness is still required",aliceLink.value)
            timeOffset.addAndGet(90_000)
            one.tick(emptySet())
            assertEquals("An idle open conversation does not retry early",beforeOpen+1,probeCount.get())
            timeOffset.addAndGet(511_000)
            one.tick(emptySet())
            assertEquals("An idle open conversation may retry after ten minutes",beforeOpen+2,probeCount.get())
        } finally {
            one.stop().join()
            two.stop().join()
            BackgroundConnection.visible=before
            Diagnostics.enabled.value=diagnosticsBefore
            instrumentation.runOnMainSync { foregroundActivity?.finish() }
            delay(50)
            check(root.canonicalFile.parentFile==context.cacheDir.canonicalFile)
            root.deleteRecursively()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(aliasA); deleteEntry(aliasB) }
        }
    }
}
