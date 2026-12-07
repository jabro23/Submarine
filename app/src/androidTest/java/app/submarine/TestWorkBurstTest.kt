package app.submarine

import android.util.Log
import android.view.WindowManager
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.Kind
import app.submarine.core.MessageRoute
import app.submarine.core.groupDiskPeer
import app.submarine.core.isGroupWire
import app.submarine.net.ServiceReachability
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicitly opted-in test against the three prepared profiles. It never runs in CI. */
class TestWorkBurstTest {
    @Test fun receiveWithoutAdministrator() = runBlocking<Unit> {
        val args=InstrumentationRegistry.getArguments()
        val run=args.getString("submarine_offline_admin", "")
        assumeTrue(run.matches(Regex("admin[0-9]{6,12}")))
        val app=InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as SubmarineApp
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            activity.onActivity { it.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            val repo=app.repository
            withTimeout(75_000) {
                repo.ready.first { it }
                while(MessageNotifications.protected(app) || !BackgroundConnection.visible) delay(250)
            }
            val state=repo.state.value
            val self=repo.identity.id
            val label=state.name
            require(label in setOf("S9","S22"))
            val group=state.groups.single { it.title=="TestWork" && !it.invited && !it.closed && self in it.members }
            require(group.members.size==3 && state.peers.any { it.id==group.admin && it.name=="X300" })
            val peer=(group.members-self-group.admin).single()
            withTimeout(240_000) {
                repo.state.first { snapshot ->
                    val latest=snapshot.groups.single { it.id==group.id }
                    latest.deliveryRoster?.active==true && latest.deliveryRoster.members==latest.members &&
                        latest.groupDiskPeer(self,peer)!=null
                }
            }
            Log.i(TAG,"$label mesh-ready $run")
            val go=java.io.File(app.filesDir,"testwork-$run")
            withTimeout(60_000) { while(!go.exists()) delay(250) }
            go.delete()
            val message="$run-$label"
            repo.sendGroup(group.id,message,emptyList())
            val outbound=repo.state.value.events.single { it.chatId==peer && it.isGroupWire("meshLine") && message in it.text }
            val other=if(label=="S9") "S22" else "S9"
            withTimeout(120_000) {
                repo.state.first { snapshot ->
                    outbound.id !in snapshot.outbox &&
                        snapshot.groups.single { it.id==group.id }.lines.any { it.author==peer && it.text=="$run-$other" }
                }
            }
            Log.i(TAG,"$label received-without-admin $run")
        }
    }

    @Test fun sendAndObserveLiveGroup() = runBlocking<Unit> {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("submarine_live_group")=="TestWork")
        val run=requireNotNull(args.getString("submarine_live_run")).also { require(it.matches(Regex("burst[0-9]{6,12}"))) }
        val startAt=requireNotNull(args.getString("submarine_live_start")).toLong()
        val batch=100
        val labels=setOf("S9","S22","X300")
        val app=InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as SubmarineApp
        val report=java.io.File(app.filesDir,"testwork-report-$run")
        val reportLock=Any()
        fun record(line:String) = synchronized(reportLock) {
            Log.i(TAG,line)
            report.appendText(line+"\n")
        }
        record("starting run=$run")
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            activity.onActivity { it.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            val repo=app.repository
            withTimeout(90_000) {
                repo.ready.first { it }
                while(MessageNotifications.protected(app) || !BackgroundConnection.visible) {
                    record("waiting locked=${MessageNotifications.protected(app)} foreground=${BackgroundConnection.visible} run=$run")
                    delay(5_000)
                }
            }
            val state=repo.state.value
            val label=state.name.also { require(it in labels) }
            val group=state.groups.single { it.title=="TestWork" && !it.invited && !it.closed && repo.identity.id in it.members }
            require(group.members.size==labels.size)
            val members=group.members.map { id ->
                if(id==repo.identity.id) label else state.peers.firstOrNull { it.id==id }?.name
                    ?: group.memberNames[id] ?: group.lines.lastOrNull { it.author==id }?.name
            }.toSet()
            require(members==labels) { "TestWork membership does not match the three prepared profiles" }
            val marker="$run-"
            require(group.lines.none { it.text.startsWith(marker) })
            val initialBacklog=state.outbox.size
            val active=group.deliveryRoster?.active==true
            val diagnostics=Diagnostics.enabled.value
            Diagnostics.enabled.value=true
            val network=launch(Dispatchers.IO) {
                val access=ServiceReachability(app).checkOnce()
                record("$label network=$access run=$run")
            }
            record("$label ready batch=$batch active=$active oldOutbox=$initialBacklog run=$run")
            val go=java.io.File(app.filesDir,"testwork-go-$run")
            withTimeout(90_000) { while(!go.exists()) delay(100) }
            go.delete()
            delay((startAt-System.currentTimeMillis()).coerceAtLeast(0))
            check(!MessageNotifications.protected(app))
            val started=android.os.SystemClock.elapsedRealtime()
            val sent=java.util.concurrent.atomic.AtomicInteger()
            val writer=launch(Dispatchers.IO) {
                repeat(batch) { index ->
                    repo.sendGroup(group.id,"$marker$label-${index+1}",emptyList())
                    sent.incrementAndGet()
                }
            }
            try {
                val complete=withTimeoutOrNull(300_000) {
                    while(true) {
                        val now=repo.state.value
                        val attempts=now.events.filter { it.kind==Kind.GROUP && it.origin==repo.identity.id &&
                            it.text.contains(marker) }
                        val outgoing=attempts.filter { it.id in now.outbox }
                        val published=app.disk.uploaded.value
                        val awaiting=outgoing.count { it.id in published }
                        val remote=now.groups.first { it.id==group.id }.lines
                            .count { it.author!=repo.identity.id && it.text.startsWith(marker) }
                        val seconds=(android.os.SystemClock.elapsedRealtime()-started)/1_000
                        val routes=attempts.groupingBy { now.messageRoutes[it.id] }.eachCount()
                        val direct=(routes[MessageRoute.WEBRTC] ?: 0)+(routes[MessageRoute.LAN] ?: 0)
                        val disk=routes[MessageRoute.DISK] ?: 0
                        record("$label t=${seconds}s sent=${sent.get()} remote=$remote waiting=${outgoing.size-awaiting} onDisk=$awaiting diskAck=$disk directAck=$direct oldOutbox=${now.outbox.size-outgoing.size} run=$run")
                        if(sent.get()==batch && remote==(labels.size-1)*batch && outgoing.isEmpty()) return@withTimeoutOrNull true
                        delay(5_000)
                    }
                    @Suppress("UNREACHABLE_CODE")
                    false
                } ?: false
                record("$label finished complete=$complete sent=${sent.get()} run=$run")
                val release=java.io.File(app.filesDir,"testwork-release-$run")
                withTimeoutOrNull(300_000) { while(!release.exists()) delay(250) }
                release.delete()
            } finally {
                writer.cancelAndJoin()
                network.cancelAndJoin()
                Diagnostics.enabled.value=diagnostics
                activity.onActivity { it.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            }
        }
    }

    private companion object {
        const val TAG="SubmarineTestWork"
    }
}
