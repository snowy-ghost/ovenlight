package com.snowyghost.ovenlight

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.minutes

/**
 * Work Android's JobScheduler runs once there's a network, with Ovenlight closed too: settling
 * a Pilot Light purchase this phone made ([PilotLightStore.settle]), and the copies a wake
 * brings that didn't fit in its message's time ([MailboxRefresh.backgroundWork]). A job that
 * isn't done goes again later, Android choosing when.
 */
class BackgroundJobs : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val running = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val model = OvenlightApp.model
        running[params.jobId] = scope.launch {
            val done = when (params.jobId) {
                SETTLE -> model.pilotLight.settle()
                FETCH_COPIES -> {
                    // Ended by its time, it resumes at the next wake or look.
                    model.mailbox.backgroundWork(3.minutes)
                    true
                }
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
        private const val FETCH_COPIES = 2

        /** Has [PilotLightStore.settle] run, unless it's waiting or running already. */
        fun settle(context: Context) {
            val jobs = context.getSystemService(JobScheduler::class.java) ?: return
            // Scheduling the same job again would stop it while it runs.
            if (jobs.getPendingJob(SETTLE) != null) return
            // Kept across a restart of the phone (RECEIVE_BOOT_COMPLETED): Play refunds a purchase not acknowledged in 3 days.
            val job = JobInfo.Builder(SETTLE, ComponentName(context, BackgroundJobs::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .setBackoffCriteria(10 * 60_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build()
            systemCall("schedule the Pilot Light job", 0) { jobs.schedule(job) }
        }

        /** Has [MailboxRefresh.backgroundWork] run soon, expedited where Android allows it. */
        fun fetchCopies(context: Context) {
            val jobs = context.getSystemService(JobScheduler::class.java) ?: return
            if (jobs.getPendingJob(FETCH_COPIES) != null) return
            fun job(expedited: Boolean) = JobInfo.Builder(FETCH_COPIES, ComponentName(context, BackgroundJobs::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .apply { if (expedited && Build.VERSION.SDK_INT >= 31) setExpedited(true) }
                .build()
            // Out of expedited time, it goes as an ordinary job.
            val scheduled = systemCall("schedule the copies job", JobScheduler.RESULT_FAILURE) { jobs.schedule(job(expedited = true)) }
            if (scheduled != JobScheduler.RESULT_SUCCESS) systemCall("schedule the copies job", 0) { jobs.schedule(job(expedited = false)) }
        }
    }
}
