package app.submarine

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import app.submarine.net.*

/** Periodic background recovery; Android controls the actual execution time. */
class DiskSyncJob : JobService() {
    private var work: Job? = null
    override fun onStartJob(params: JobParameters): Boolean {
        val app=application as SubmarineApp
        if(BackgroundConnection.active.value && app.repository.ready.value && app.repository.state.value.sharedFileDays==0) return false
        work = CoroutineScope(SupervisorJob()+Dispatchers.IO).launch {
            var retry = false
            try {
                withTimeout(20000) { app.repository.ready.first { it } }
                if(!BackgroundConnection.active.value) withTimeout(120000) { app.disk.syncOnce() }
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
            } catch(_: CancellationException) { retry = true }
            catch(_: Exception) { retry = true }
            finally { jobFinished(params,retry) }
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean { work?.cancel(); work = null; return true }
    companion object {
        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if(scheduler.getPendingJob(3101) == null) scheduler.schedule(JobInfo.Builder(3101,ComponentName(context,DiskSyncJob::class.java)).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPeriodic(15*60*1000L).setPersisted(true).build())
        }
    }
}
