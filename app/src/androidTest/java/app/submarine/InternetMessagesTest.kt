package app.submarine

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.Packet
import app.submarine.core.CallSignal
import app.submarine.core.CallSignalKind
import app.submarine.core.messages
import app.submarine.core.newId
import app.submarine.data.Repository
import app.submarine.net.Identity
import app.submarine.net.InternetMessages
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicInteger

class InternetMessagesTest {
    @Test fun encryptedDirectDeliveryAndCloudReplayUseTheSameEvent()=runBlocking<Unit> {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val testId=newId()
        val root=File(context.cacheDir,"internet-messages-$testId").apply { mkdirs() }
        val before=BackgroundConnection.visible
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
        alice.addPeer(alice.parseInvitation(bob.invitation()),"")
        bob.addPeer(bob.parseInvitation(alice.invitation()),"")
        val aliceLink=MutableStateFlow<Boolean?>(null)
        val bobLink=MutableStateFlow<Boolean?>(null)
        val readiness=MutableStateFlow<Boolean?>(null)
        val aliceAttempts=AtomicInteger()
        val probeCount=AtomicInteger()
        val receivedOffer=MutableStateFlow<CallSignal?>(null)
        lateinit var one:InternetMessages
        lateinit var two:InternetMessages
        one=InternetMessages(context,alice,{ _,signal -> launch { two.accept(alice.identity.id,signal) } },
            probePeer={ peer,probe -> probeCount.incrementAndGet(); launch {
                two.answerProbe(alice.identity.id,probe)?.let { proof ->
                    one.acceptProof(peer,proof)
                    readiness.value=proof.available
                }
            } },
            online={ _,typing -> aliceLink.value=typing },connecting={ aliceAttempts.incrementAndGet() })
        two=InternetMessages(context,bob,{ _,signal -> launch { one.accept(bob.identity.id,signal) } },
            probePeer={ peer,probe -> launch {
                one.answerProbe(bob.identity.id,probe)?.let { proof -> two.acceptProof(peer,proof) }
            } },online={ _,typing -> bobLink.value=typing },
            callOffer={ peer,signal ->
                assertEquals(alice.identity.id,peer)
                receivedOffer.value=signal
                signal.id
            })
        try {
            BackgroundConnection.visible=true
            bob.internetMessages(false)
            one.focus(bob.identity.id).join()
            one.visibilityChanged(true)
            one.typing(bob.identity.id,true).join()
            one.typing(bob.identity.id,false).join()
            assertEquals("Opening the chat, returning to it and typing must not probe",0,probeCount.get())
            alice.send(bob.identity.id,"Direct message on both routes")
            val original=alice.state.value.events.single()
            assertFalse(one.dispatch(bob.identity.id,original))
            withTimeout(5_000) { readiness.first { it==false } }
            assertEquals("A negative reply must leave WebRTC idle",0,aliceAttempts.get())
            assertNull(aliceLink.value)
            bob.internetMessages(true)
            one.stop().join()
            one.visibilityChanged(true)
            assertFalse(one.dispatch(bob.identity.id,original))
            withTimeout(25_000) {
                aliceLink.first { it!=null }
                bobLink.first { it!=null }
            }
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
            assertEquals(original.id,bob.receive(alice.identity.id,Packet(name="Alice",status="",event=original)))
            assertEquals(listOf("Direct message on both routes"),messages(bob.state.value,alice.identity.id,bob.identity.id).map { it.text })
            one.stop().join()
            assertFalse(one.dispatchCallOffer(bob.identity.id,offer))
            alice.send(bob.identity.id,"Eligible for Disk after disconnect")
            BackgroundConnection.visible=false
            assertFalse(one.dispatch(bob.identity.id,alice.state.value.events.last()))
            BackgroundConnection.visible=true
            one.visibilityChanged(true)
            assertFalse(one.dispatch(bob.identity.id,alice.state.value.events.last()))
            withTimeout(25_000) { aliceLink.first { it!=null } }
            one.typing(bob.identity.id,true).join()
            withTimeout(5_000) { bobLink.first { it==true } }
        } finally {
            one.stop().join()
            two.stop().join()
            BackgroundConnection.visible=before
            delay(50)
            check(root.canonicalFile.parentFile==context.cacheDir.canonicalFile)
            root.deleteRecursively()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(aliasA); deleteEntry(aliasB) }
        }
    }
}
