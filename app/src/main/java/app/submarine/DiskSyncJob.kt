package app.submarine

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import app.submarine.net.*

/** Periodic background recovery; Android controls the actual execution time. */
class DiskSyncJob : JobService() {
    private val work=mutableMapOf<Int,Job>()
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main)

    override fun onStartJob(params: JobParameters): Boolean {
        val app=application as SubmarineApp
        val oneShot=params.jobId==SHORT_FIRST || params.jobId==SHORT_SECOND
        if(oneShot && scheduledMinutes(this)!=10) return false
        if(!oneShot && BackgroundConnection.active.value && app.repository.ready.value && app.repository.state.value.sharedFileDays==0) return false
        work[params.jobId]=scope.launch {
            var retry = false
            try {
                withContext(Dispatchers.IO) {
                    withTimeout(20000) { app.repository.ready.first { it } }
                    if(!BackgroundConnection.active.value &&
                        (economy.value==null || !BackgroundConnection.visible)) withTimeout(120000) { app.disk.syncOnce() }
                    val policy=app.repository.state.value
                    if(policy.sharedFileDays>0 && YandexAccount(app).isSignedIn()) {
                        val api=DiskApi(YandexAccount(app))
                        val listing=api.sharedFiles()
                        if(listing.folder==policy.sharedFileFolder) {
                            for(file in listing.files) {
                                ensureActive()
                                val current=app.repository.state.value
                                if(current.sharedFileFolder!=listing.folder || current.sharedFileDays==0) break
                                if(file.expired(current.sharedFileDays,System.currentTimeMillis())) {
                                    try { api.removeSharedFile(file.key) }
                                    catch(e:DiskHttpException) { if(e.status!=423) throw e; retry=true }
                                }
                            }
                        }
                    }
                }
            } catch(_: TimeoutCancellationException) { retry = true }
            catch(e:CancellationException) { throw e }
            catch(_: Exception) { retry = true }
            finally {
                if(isActive) {
                    work.remove(params.jobId)
                    if(oneShot) {
                        if(scheduledMinutes(this@DiskSyncJob)==10) {
                            val next=if(params.jobId==SHORT_FIRST) SHORT_SECOND else SHORT_FIRST
                            scheduleJob(this@DiskSyncJob,next,10)
                        }
                        jobFinished(params,false)
                    } else jobFinished(params,retry && economy.value==null)
                }
            }
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean { work.remove(params.jobId)?.cancel(); return true }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    companion object {
        private const val PERIODIC=3101
        private const val SHORT_FIRST=3130
        private const val SHORT_SECOND=3131
        private const val DEFAULT_ECONOMY_MINUTES=20
        internal val economyMinutes=listOf(10,15,20,25,30)
        internal val economy=MutableStateFlow<Int?>(null)

        private fun preferences(context:Context)=context.getSharedPreferences("background-connection",Context.MODE_PRIVATE)
        private fun economyInterval(context:Context):Int? = preferences(context).let {
            if(it.getBoolean("economy",false)) savedInterval(context) else null
        }
        private fun scheduledMinutes(context:Context)=economyInterval(context) ?: 15
        internal fun savedInterval(context:Context)=preferences(context).getInt("economy_minutes",DEFAULT_ECONOMY_MINUTES)
            .takeIf { it in economyMinutes } ?: DEFAULT_ECONOMY_MINUTES

        internal fun setEconomy(context:Context,minutes:Int?) {
            require(minutes==null || minutes in economyMinutes)
            if(economyInterval(context)==minutes) return
            preferences(context).edit().putBoolean("economy",minutes!=null).apply {
                if(minutes!=null) putInt("economy_minutes",minutes)
            }.apply()
            if(minutes!=null && BackgroundConnection.enabled(context)) BackgroundConnection.setEnabled(context,false)
            schedule(context)
        }

        fun schedule(context: Context) {
            economy.value=economyInterval(context)
            val minutes=scheduledMinutes(context)
            val scheduler=context.getSystemService(JobScheduler::class.java)
            if(minutes==10) {
                scheduler.cancel(PERIODIC)
                if(scheduler.getPendingJob(SHORT_FIRST)==null && scheduler.getPendingJob(SHORT_SECOND)==null)
                    scheduleJob(context,SHORT_FIRST,minutes)
            } else {
                scheduler.cancel(SHORT_FIRST)
                scheduler.cancel(SHORT_SECOND)
                if(scheduler.getPendingJob(PERIODIC)?.intervalMillis!=minutes*60_000L)
                    scheduleJob(context,PERIODIC,minutes)
            }
        }

        private fun scheduleJob(context:Context,id:Int,minutes:Int) {
            val builder=JobInfo.Builder(id,ComponentName(context,DiskSyncJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true)
            if(id==PERIODIC) builder.setPeriodic(minutes*60_000L)
            else builder.setMinimumLatency(minutes*60_000L)
            context.getSystemService(JobScheduler::class.java).schedule(builder.build())
        }
    }
}
