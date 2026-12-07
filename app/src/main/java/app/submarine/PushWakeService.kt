package app.submarine

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.job.JobParameters
import android.app.job.JobService
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import app.submarine.net.CallPhase
import app.submarine.core.CALL_RING_TIMEOUT_MS
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

private suspend fun SubmarineApp.processPush(wake:PushWake) {
    if(!push.enabled || !wake.valid()) return
    withTimeoutOrNull(8_000L) { repository.ready.first { it } } ?: return
    val peer=disk.pushPeer(wake.hint) ?: return
    if(!wake.call) {
        withTimeoutOrNull(30_000L) {
            var backoff=1_000L
            while(push.enabled && wake.valid()) {
                if(withTimeoutOrNull(5_000L) { disk.receiveForPush(peer,onlyCalls=false) }==true) break
                delay(backoff)
                backoff=(backoff*2).coerceAtMost(8_000L)
            }
        }
        return
    }

    if(!repository.state.value.callsEnabled) return
    withTimeoutOrNull(CALL_RING_TIMEOUT_MS+8_000L) {
        var ringing=false
        while(isActive && push.enabled && (ringing || wake.valid())) {
            withTimeoutOrNull(5_000L) { disk.receiveForPush(peer,onlyCalls=true) }
            val state=calls.state.value
            if(state?.peer==peer.id && state.phase==CallPhase.INCOMING) ringing=true
            else if(ringing || state!=null && state.phase!=CallPhase.ENDED) {
                withTimeoutOrNull(4_000L) { disk.sendForPush(peer) }
                break
            }
            delay(2_000L)
        }
    }
}

class PushCallWakeService:Service() {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val active=mutableMapOf<String,Job>()
    private var latestStart=0

    override fun onBind(intent:Intent?):IBinder?=null

    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        latestStart=startId
        val app=application as SubmarineApp
        val wake=intent?.let(PushWake::from)?.takeIf { it.call && app.push.enabled }
        if(wake==null) {
            if(active.isEmpty()) stopSelf(startId)
            return START_NOT_STICKY
        }
        if(wake.hint in active) return START_NOT_STICKY
        if(active.size>=4) return START_NOT_STICKY
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("push-call-check",getString(R.string.push_check_call),NotificationManager.IMPORTANCE_LOW)
                .apply { setSound(null,null); enableVibration(false) })
        val notification=NotificationCompat.Builder(this,"push-call-check")
            .setSmallIcon(LauncherIcons.notificationIcon(this)).setContentTitle(getString(R.string.push_check_call))
            .setOngoing(true).setOnlyAlertOnce(true).setSilent(true).setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .build()
        try {
            if(Build.VERSION.SDK_INT>=34) startForeground(3122,notification,ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(3122,notification)
        } catch(_:RuntimeException) {
            app.push.enqueue(wake)
            if(active.isEmpty()) stopSelf(startId)
            return START_NOT_STICKY
        }
        active[wake.hint]=scope.launch(start=CoroutineStart.LAZY) {
            try { app.processPush(wake) }
            finally {
                active.remove(wake.hint)
                if(active.isEmpty()) stopSelf(latestStart)
            }
        }
        active[wake.hint]?.start()
        return START_NOT_STICKY
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}

class PushWakeJob:JobService() {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main)
    private val jobs=mutableMapOf<Int,Job>()

    override fun onStartJob(params:JobParameters):Boolean {
        val app=application as SubmarineApp
        jobs[params.jobId]=scope.launch {
            try {
                while(isActive) {
                    val work=params.dequeueWork() ?: break
                    PushWake.from(work.intent)?.let { app.processPush(it) }
                    params.completeWork(work)
                }
            } finally {
                jobs.remove(params.jobId)
                if(isActive) jobFinished(params,false)
            }
        }
        return true
    }

    override fun onStopJob(params:JobParameters):Boolean {
        jobs.remove(params.jobId)?.cancel()
        return true
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
