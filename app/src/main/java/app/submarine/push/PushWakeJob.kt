package app.submarine.push

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import app.submarine.SubmarineApp
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

class PushMessageService:FirebaseMessagingService() {
    override fun onNewToken(token:String) {
        (application as SubmarineApp).pushRelay.scheduleMaintenance(force=true)
    }
    override fun onMessageReceived(message:RemoteMessage) {
        (application as SubmarineApp).pushRelay.receive(message)
    }
}

class PushWakeJob:JobService() {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main)
    private val running=mutableMapOf<Int,Job>()

    override fun onStartJob(params:JobParameters):Boolean {
        val app=application as SubmarineApp
        val expiry=params.extras.getLong("expiry")
        val call=params.jobId==CALL
        if(!app.pushRelay.acceptsWake() || expiry<=System.currentTimeMillis()) return false
        running[params.jobId]=scope.launch {
            try {
                withTimeout((expiry-System.currentTimeMillis()).coerceIn(1L,if(call) 25_000L else 90_000L)) {
                    app.repository.ready.first { it }
                    if(app.pushRelay.acceptsWake()) {
                        when(params.jobId) {
                            CALL -> app.disk.pollRecentCalls()
                            INFO -> app.pushRelay.refreshDeviceStatisticsFromPush()
                            else -> app.pushRelay.checkMessagesFromPush()
                        }
                    }
                }
            } catch(_:TimeoutCancellationException) { }
            catch(e:CancellationException) { throw e }
            catch(_:Exception) { /* The ordinary transport schedule still applies. */ }
            finally {
                if(isActive) {
                    running.remove(params.jobId)
                    jobFinished(params,false)
                }
            }
        }
        return true
    }

    override fun onStopJob(params:JobParameters):Boolean {
        running.remove(params.jobId)?.cancel()
        return params.extras.getLong("expiry")>System.currentTimeMillis() && (application as SubmarineApp).pushRelay.acceptsWake()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val WAKE=39270
        private const val CALL=39271
        private const val INFO=39272
        fun enqueue(context:Context,call:Boolean,highPriority:Boolean,expiry:Long):Boolean =
            enqueue(context,if(call) CALL else WAKE,call && highPriority,expiry)
        fun enqueueInfo(context:Context,expiry:Long):Boolean=enqueue(context,INFO,false,expiry)
        private fun enqueue(context:Context,id:Int,highPriority:Boolean,expiry:Long):Boolean {
            val scheduler=context.getSystemService(JobScheduler::class.java)
            if(scheduler.getPendingJob(id)?.extras?.getLong("expiry")?.let { it>System.currentTimeMillis() }==true) return true
            fun submit(expedited:Boolean):Boolean {
                val info=JobInfo.Builder(id,ComponentName(context,PushWakeJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setExtras(PersistableBundle().apply { putLong("expiry",expiry) })
                if(expedited && Build.VERSION.SDK_INT>=31) info.setExpedited(true)
                return runCatching { scheduler.schedule(info.build())==JobScheduler.RESULT_SUCCESS }.getOrDefault(false)
            }
            return (highPriority && Build.VERSION.SDK_INT>=31 && submit(true)) || submit(false)
        }
        fun cancel(context:Context) {
            val scheduler=context.getSystemService(JobScheduler::class.java)
            scheduler.cancel(WAKE)
            scheduler.cancel(CALL)
            scheduler.cancel(INFO)
        }
    }
}
