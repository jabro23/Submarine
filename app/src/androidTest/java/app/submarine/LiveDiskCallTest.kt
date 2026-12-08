package app.submarine

import android.Manifest
import android.content.pm.PackageManager
import android.os.SystemClock
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.net.CallPhase
import app.submarine.net.YandexAccount
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in test for the two paired audit profiles only. Uses their actual Disk mailboxes. */
class LiveDiskCallTest {
    @Test fun placeAndAnswerOnPreparedPhones() = runBlocking {
        val args=InstrumentationRegistry.getArguments()
        val run=args.getString("submarine_call_run","")
        assumeTrue(run.matches(Regex("call[0-9]{6,12}")))
        val role=checkNotNull(args.getString("submarine_call_role"))
        val mode=checkNotNull(args.getString("submarine_call_mode"))
        require(role in setOf("caller","recipient") && mode in setOf("probe","direct","disk"))
        val instrument=InstrumentationRegistry.getInstrumentation()
        val app=instrument.targetContext.applicationContext as SubmarineApp
        check(app.packageName=="app.submarine.audit")
        val expectedSelf=args.getString("submarine_call_self","")
        val counterpart=args.getString("submarine_call_peer","")
        val status=File(app.filesDir,"test-$run-status")
        val go=File(app.filesDir,"test-$run-go")
        fun report(message:String) {
            status.appendText("$message\n")
        }
        status.writeText("")
        val repo=app.repository
        withTimeout(20_000L) { repo.ready.first { it } }
        val state=repo.state.value
        val peer=state.peers.singleOrNull { it.id==counterpart }
        val signedIn=YandexAccount(app).isSignedIn()
        val microphone=ContextCompat.checkSelfPermission(app,Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED
        report("expectedProfile=${repo.identity.id==expectedSelf} paired=${peer!=null} diskSignedIn=$signedIn " +
            "ownMailbox=${state.diskUrl.isNotEmpty()} peerMailbox=${peer?.diskUrl?.isNotEmpty()==true} microphone=$microphone")
        if(mode=="probe") {
            File(app.filesDir,"test-$run-id").writeText(repo.identity.id)
            return@runBlocking
        }
        check(repo.identity.id==expectedSelf && peer!=null && signedIn && microphone && state.diskUrl.isNotEmpty() && peer.diskUrl.isNotEmpty())
        check(state.callsEnabled && !state.callRecordingEnabled)
        val internet=state.internetMessages
        try {
            if(mode=="direct" && !internet) repo.internetMessages(true)
            if(mode=="disk" && internet) repo.internetMessages(false)
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                activity.onActivity { it.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
                withTimeout(40_000L) {
                    while(MessageNotifications.protected(app) || !BackgroundConnection.visible) delay(200)
                }
                check(app.calls.state.value?.phase.let { it==null || it==CallPhase.ENDED }) { "Audit profile already has an active call" }
                if(mode=="direct") {
                    app.disk.focusInternetChat(peer.id)
                    withTimeout(75_000L) { app.transport.links.first { it[peer.id]?.connected==true } }
                }
                report("ready mode=$mode")
                if(role=="caller") {
                    withTimeout(65_000L) { while(!go.exists()) delay(100) }
                    go.delete()
                    withContext(Dispatchers.Main.immediate) { app.calls.start(peer.id); app.calls.microphoneGranted() }
                } else {
                    withTimeout(100_000L) {
                        app.calls.state.first { it?.peer==peer.id && it.incoming && it.phase==CallPhase.INCOMING }
                    }
                    report("incoming")
                    withContext(Dispatchers.Main.immediate) { app.calls.accept(); app.calls.microphoneGranted() }
                }
                val active=withTimeout(50_000L) {
                    app.calls.state.first { it?.peer==peer.id && it.phase==CallPhase.ACTIVE }
                }!!
                withContext(Dispatchers.Main.immediate) { if(!active.muted) app.calls.toggleMute() }
                val sample=withTimeoutOrNull(6_000L) {
                    app.calls.state.first { it?.id==active.id && it.rttMs!=null }
                }
                report("active call=${active.id} rttMs=${sample?.rttMs ?: "unavailable"}")
                if(role=="caller") {
                    delay(2_000L)
                    withContext(Dispatchers.Main.immediate) { app.calls.end() }
                } else withTimeout(30_000L) {
                    app.calls.state.first { it?.id==active.id && it.phase==CallPhase.ENDED }
                }
                report("finished at=${SystemClock.elapsedRealtime()}")
            }
        } finally {
            withContext(NonCancellable) {
                go.delete()
                withContext(Dispatchers.Main.immediate) {
                    if(app.calls.state.value?.let { it.peer==peer.id && it.phase!=CallPhase.ENDED }==true) app.calls.end()
                    app.disk.focusInternetChat(null)
                }
                if(repo.state.value.internetMessages!=internet) repo.internetMessages(internet)
            }
        }
    }
}
