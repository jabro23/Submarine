package app.submarine

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

class AttachmentCacheJob : JobService() {
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val repo=(application as SubmarineApp).repository
        work=CoroutineScope(Dispatchers.IO).launch {
            try {
                if(withTimeoutOrNull(20_000) { repo.ready.first { it } } == null) {
                    jobFinished(params,true)
                    return@launch
                }
                val policy=repo.state.value
                repo.attachmentCache.prune(policy.attachmentCacheRetentionHours,repo.persistentOriginalsAllowed(),policy.attachmentStoragePolicy.preserveGifCache)
                if((policy.attachmentStoragePolicy.autoCleanUnused || policy.attachmentStoragePolicy.emergencyEnabled) && repo.attachmentStorageLow())
                    repo.attachmentCache.clear(policy.attachmentStoragePolicy.preserveGifCache)
                repo.cleanUnusedAttachments()
                jobFinished(params,false)
            } catch(e: CancellationException) {
                throw e
            } catch(_: Exception) {
                jobFinished(params,true)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        work=null
        return true
    }

    companion object {
        private const val JOB_ID=3102

        internal fun schedule(context: Context, hours: Int) {
            val scheduler=context.getSystemService(JobScheduler::class.java)
            val interval=hours.takeIf { it>0 }?.coerceAtMost(24)?.times(60*60*1000L) ?: 24*60*60*1000L
            if(scheduler.getPendingJob(JOB_ID)?.intervalMillis!=interval) {
                scheduler.schedule(JobInfo.Builder(JOB_ID,ComponentName(context,AttachmentCacheJob::class.java))
                    .setPeriodic(interval).setPersisted(true).build())
            }
        }
    }
}
