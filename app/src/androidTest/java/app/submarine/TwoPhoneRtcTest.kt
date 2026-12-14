package app.submarine

import android.content.ContextWrapper
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.Repository
import app.submarine.net.*
import java.io.*
import java.net.*
import java.security.KeyStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.encodeToString
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Two opt-in, disposable profiles. USB carries only the handshake, never messages or receipts. */
class TwoPhoneRtcTest {
    @Test fun encryptedRoundTrip() = runBlocking<Unit> {
        val role=InstrumentationRegistry.getArguments().getString("rtcRole")
        assumeTrue(role=="offer" || role=="answer")
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        check(ctx.packageName.endsWith(".audit3101"))
        val alias="rtc-"+newId()
        val dir=File(ctx.cacheDir,alias).apply { mkdirs() }
        val context=object:ContextWrapper(ctx) {
            override fun getFilesDir()=dir
            override fun getDatabasePath(name:String)=File(dir,name)
        }
        val caller=role=="offer"
        val previous=BackgroundConnection.visible
        val previousDiagnostics=Diagnostics.enabled.value
        val scenario=ActivityScenario.launch(MainActivity::class.java)
        val repo=Repository(context,Identity(alias))
        var transport:InternetMessages?=null
        try {
            repo.load()
            repo.profile("RTC","")
            repo.configureDisk("app:/rtc-"+newId(),"https://disk.yandex.ru/d/rtc-"+newId())
            repo.internetMessages(true)
            BackgroundConnection.visible=true
            Diagnostics.enabled.value=true
            val loop=InetAddress.getByName("127.0.0.1")
            val socket=withContext(Dispatchers.IO) {
                if(caller) ServerSocket(39643,1,loop).use { it.soTimeout=45000; it.accept() }
                else Socket(loop,39643)
            }
            val online=MutableStateFlow(false)
            val probe=CompletableDeferred<DirectReadiness>()
            val signal=CompletableDeferred<InternetSignal>()
            val link=InternetMessages(context,repo,{ _,s -> signal.complete(s) },
                { _,p -> probe.complete(p) },{ _,status -> online.value=status!=null },localReadiness={true})
            transport=link
            val peer=socket.use {
                it.soTimeout=30000
                val output=DataOutputStream(it.getOutputStream())
                val input=DataInputStream(it.getInputStream())
                fun put(value:String) { output.writeUTF(value); output.flush() }
                put(repo.invitation())
                val invite=repo.parseInvitation(input.readUTF())
                repo.addPeer(invite,"")
                val id=invite.fingerprint
                if(caller) {
                    repo.directProbeOnOpen(true)
                    link.focus(id).join()
                    put(codec.encodeToString(withTimeout(5000) { probe.await() }))
                    link.acceptProof(id,codec.decodeFromString<DirectReadiness>(input.readUTF()))
                    put(codec.encodeToString(withTimeout(15000) { signal.await() }))
                    check(link.accept(id,codec.decodeFromString<InternetSignal>(input.readUTF())))
                } else {
                    val request=codec.decodeFromString<DirectReadiness>(input.readUTF())
                    put(codec.encodeToString(checkNotNull(link.answerProbe(id,request))))
                    check(link.accept(id,codec.decodeFromString<InternetSignal>(input.readUTF())))
                    put(codec.encodeToString(withTimeout(15000) { signal.await() }))
                }
                id
            }
            withTimeout(30000) { online.first { it } }
            repo.send(peer,"rtc-$role")
            val event=repo.state.value.events.last { it.kind==Kind.MESSAGE && it.origin==repo.identity.id }
            check(link.dispatch(peer,event))
            val expected=if(caller) "rtc-answer" else "rtc-offer"
            withTimeout(12000) {
                repo.state.first { state -> event.id in state.delivered &&
                    state.messageRoutes[event.id]==MessageRoute.WEBRTC &&
                    state.events.any { it.origin==peer && it.text==expected } }
            }
            delay(1000)
            for(server in publicStun) {
                val rtt=withContext(Dispatchers.IO) { List(3) { stunLatency(server) } }
                InstrumentationRegistry.getInstrumentation().sendStatus(0,android.os.Bundle().apply {
                    putString("stream","$server = $rtt ms\n")
                })
            }
        } finally {
            transport?.stop()?.join()
            scenario.close()
            BackgroundConnection.visible=previous
            Diagnostics.enabled.value=previousDiagnostics
            check(dir.canonicalFile.parentFile==ctx.cacheDir.canonicalFile)
            dir.deleteRecursively()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
        }
    }
}
