package com.snowyghost.ovenlight

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Work Android's JobScheduler runs once there's a network, with Ovenlight closed too: settling
 * a Pilot Light purchase this phone made ([PilotLightStore.settle]). A job that isn't done goes
 * again later, Android choosing when.
 */
class BackgroundJobs : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val running = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val model = OvenlightApp.model
        running[params.jobId] = scope.launch {
            val done = when (params.jobId) {
                SETTLE -> model.pilotLight.settle()
                else -> true
            }
            running.remove(params.jobId)
            jobFinished(params, !done)
        }
        return true
    }

    /** Android ended the job early: it goes again later. */
    override fun onStopJob(params: JobParameters): Boolean {
        running.remove(params.jobId)?.cancel()
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val SETTLE = 1

        /** Has [PilotLightStore.settle] run, unless it's waiting or running already. */
        fun settle(context: Context) {
            val jobs = context.getSystemService(JobScheduler::class.java) ?: return
            // Scheduling the same job again would stop it while it runs.
            if (jobs.getPendingJob(SETTLE) != null) return
            val job = JobInfo.Builder(SETTLE, ComponentName(context, BackgroundJobs::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setBackoffCriteria(10 * 60_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build()
            systemCall("schedule the Pilot Light job", 0) { jobs.schedule(job) }
        }
    }
}
