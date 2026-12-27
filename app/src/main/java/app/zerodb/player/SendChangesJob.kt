package app.zerodb.player

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import kotlinx.coroutines.*

private const val JOB_ID = 1

/**
 * Sends the changes left when the app went to the background: the system keeps the process running meanwhile, starts it
 * again if it was killed and waits for the network.
 */
class SendChangesJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        work = scope.launch {
            val sent = (application as ZeroApplication).sendChanges()
            jobFinished(params, !sent)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        fun schedule(context: Context) {
            val job = JobInfo.Builder(JOB_ID, ComponentName(context, SendChangesJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) job.setExpedited(true)
            context.getSystemService(JobScheduler::class.java).schedule(job.build())
        }
    }
}
