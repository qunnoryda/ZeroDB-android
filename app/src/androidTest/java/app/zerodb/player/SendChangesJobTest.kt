package app.zerodb.player

import android.app.job.JobScheduler
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Uses the account and the network of the phone, as opening the app does. Run it with nothing left to send. */
@RunWith(AndroidJUnit4::class)
class SendChangesJobTest {
    @Test fun runsWithoutAScreenAndIsNotRepeated() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as ZeroApplication
        val jobs = app.getSystemService(JobScheduler::class.java)
        instrumentation.runOnMainSync {
            assertNull("a fresh process", app.collection.owner)
            SendChangesJob.schedule(app)
        }
        assertEquals(1, jobs.allPendingJobs.size)
        val until = System.nanoTime() + 40_000_000_000
        while (jobs.allPendingJobs.isNotEmpty()) {
            check(System.nanoTime() < until) { "the job has not finished" }
            Thread.sleep(100)
        }
        instrumentation.runOnMainSync { assertNotNull("signed in", app.collection.owner) }
    }
}
