package host.vorv.watchdog

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicInteger

/**
 * #35: the claim marker was read and written with no lock, by two processes
 * (main and `:watchdog`) that both run the detector. Both could read "not
 * handled" and both handle the same death, which is two reports and two
 * relaunches for one crash.
 *
 * Two processes cannot be started here, but the same read-then-write race is
 * reproduced with threads released together: exactly one may claim each death.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class CrashEventsClaimTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `detectors racing for one death produce exactly one claim`() {
        val racers = 8
        repeat(20) { round ->
            CrashEvents.file(context).delete()
            val barrier = CyclicBarrier(racers)
            val claims = AtomicInteger()
            val threads = (1..racers).map { i ->
                Thread {
                    barrier.await()
                    if (CrashEvents.claim(context, "racer-$i")) claims.incrementAndGet()
                }
            }
            threads.forEach { it.start() }
            threads.forEach { it.join() }

            assertEquals(
                "round $round: one death must produce one claim",
                1,
                claims.get(),
            )
        }
    }

    @Test
    fun `a claim that cannot be recorded is not a claim`() {
        val marker = CrashEvents.file(context)
        marker.parentFile?.mkdirs()
        marker.delete()
        assertTrue("fixture: the marker path is a directory", marker.mkdir())

        assertFalse(
            "nothing was recorded, so this caller does not own the death",
            CrashEvents.claim(context, "unwritable"),
        )
    }
}
