package app.submarine

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.PersistableBundle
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
        if(app.profileSession.signedOut.value) return false
        val oneShot=params.jobId==SHORT_FIRST || params.jobId==SHORT_SECOND
        val minutes=params.extras.getInt(EXTRA_INTERVAL,10)
        if(oneShot && scheduledMinutes(this)!=minutes) return false
        if(!oneShot && BackgroundConnection.active.value && app.repository.ready.value && app.repository.state.value.sharedFileDays==0) return false
        work[params.jobId]=scope.launch {
            var retry = false
            try {
                withContext(Dispatchers.IO) {
                    withTimeout(20000) { app.repository.ready.first { it } }
                    app.pushRelay.scheduleMaintenance()
                    if(!BackgroundConnection.active.value) coroutineScope {
                        launch {
                            if(economy.value==null || !BackgroundConnection.visible)
                                withTimeout(120_000) { app.disk.syncOnce() }
                        }
                        launch { refreshInvitations { app.publicGroupJoin.refresh() } }
                        launch { refreshInvitations { app.publicGroupJoin.refreshContacts() } }
                        launch { refreshInvitations { app.publicGroupJoin.refreshHosting() } }
                    }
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
                        if(scheduledMinutes(this@DiskSyncJob)==minutes) {
                            val next=if(params.jobId==SHORT_FIRST) SHORT_SECOND else SHORT_FIRST
                            scheduleJob(this@DiskSyncJob,next,minutes)
                        }
                        jobFinished(params,false)
                    } else jobFinished(params,retry && economy.value==null)
                }
            }
        }
        return true
    }
    private suspend fun refreshInvitations(refresh:suspend ()->Unit) {
        try {
            withTimeoutOrNull(60_000) { refresh() }
        } catch(e:CancellationException) {
            throw e
        } catch(e:Exception) {
            Diagnostics.warning { "Background invitation refresh failed: ${e.javaClass.simpleName}" }
        }
    }

    override fun onStopJob(params: JobParameters): Boolean { work.remove(params.jobId)?.cancel(); return true }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    companion object {
        private const val PERIODIC=3101
        private const val SHORT_FIRST=3130
        private const val SHORT_SECOND=3131
        private const val EXTRA_INTERVAL="economy_interval"
        private const val DEFAULT_ECONOMY_MINUTES=15
        internal val economyMinutes=listOf(5,10,15,20,25,30)
        internal val economy=MutableStateFlow<Int?>(null)

        private fun preferences(context:Context)=context.getSharedPreferences("background-connection",Context.MODE_PRIVATE)
        private fun economyInterval(context:Context):Int? = preferences(context).let {
            if(it.getBoolean("economy",!BuildConfig.GROUP_BOT && !BackgroundConnection.enabled(context))) savedInterval(context) else null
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
            if((context.applicationContext as? SubmarineApp)?.profileSession?.signedOut?.value==true) {
                pause(context)
                return
            }
            val minutes=scheduledMinutes(context)
            val scheduler=context.getSystemService(JobScheduler::class.java)
            if(minutes*60_000L<JobInfo.getMinPeriodMillis()) {
                scheduler.cancel(PERIODIC)
                val pending=listOf(SHORT_FIRST,SHORT_SECOND).mapNotNull(scheduler::getPendingJob)
                if(pending.size!=1 || pending.single().extras.getInt(EXTRA_INTERVAL,10)!=minutes) {
                    pending.forEach { scheduler.cancel(it.id) }
                    scheduleJob(context,SHORT_FIRST,minutes)
                }
            } else {
                scheduler.cancel(SHORT_FIRST)
                scheduler.cancel(SHORT_SECOND)
                if(scheduler.getPendingJob(PERIODIC)?.intervalMillis!=minutes*60_000L)
                    scheduleJob(context,PERIODIC,minutes)
            }
        }

        internal fun pause(context:Context) {
            val scheduler=context.getSystemService(JobScheduler::class.java)
            listOf(PERIODIC,SHORT_FIRST,SHORT_SECOND).forEach(scheduler::cancel)
        }

        private fun scheduleJob(context:Context,id:Int,minutes:Int) {
            val builder=JobInfo.Builder(id,ComponentName(context,DiskSyncJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true)
            if(id==PERIODIC) builder.setPeriodic(minutes*60_000L)
            else builder.setMinimumLatency(minutes*60_000L).setExtras(PersistableBundle().apply {
                putInt(EXTRA_INTERVAL,minutes)
            })
            context.getSystemService(JobScheduler::class.java).schedule(builder.build())
        }
    }
}
