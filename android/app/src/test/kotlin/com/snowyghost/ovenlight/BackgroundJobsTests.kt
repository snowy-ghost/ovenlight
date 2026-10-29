package com.snowyghost.ovenlight

import android.Manifest
import android.app.job.JobScheduler
import android.content.pm.PackageManager
import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment

@RunWith(AndroidJUnit4::class)
class BackgroundJobsTests {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    /** Play refunds a purchase not acknowledged in 3 days, so the job that asks again outlives a restart of the phone. */
    @Test
    fun testTheSettleJobSurvivesARestartOfThePhone() {
        BackgroundJobs.settle(context)
        val job = context.getSystemService(JobScheduler::class.java).allPendingJobs.singleOrNull()
        assertNotNull("the job is scheduled", job)
        assertTrue(job!!.isPersisted)
        val asked = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()
        assertTrue("and Android is told it may be", Manifest.permission.RECEIVE_BOOT_COMPLETED in asked)
    }
}
