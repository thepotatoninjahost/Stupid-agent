package host.vorv.learn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class AtomicFilesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /**
     * Two writers, one target, released together, three times over. With a
     * single fixed part name both writers open and truncate the same file, so
     * whichever renames first publishes bytes the other is still writing, and
     * the loser's rename finds no part file at all. A name per writer means
     * every rename publishes one writer's complete text.
     *
     * The claim covered here is that the published file is never a mixture and
     * that neither writer fails. It does not cover read-modify-write lost
     * updates in [GenerationStore.add]: two writers can still each write from a
     * stale index and the later rename wins, which needs a lock, not a name.
     */
    @Test
    fun concurrentWritersNeverPublishAMixedFile() {
        val dir = tmp.newFolder("index")
        val target = File(dir, "generations.json")
        val one = "1".repeat(4 * 1024 * 1024)
        val two = "2".repeat(4 * 1024 * 1024)
        val barrier = CyclicBarrier(2)
        val thrown = AtomicReference<Throwable?>(null)
        val mixedRead = AtomicReference<String?>(null)

        val writers = listOf(one, two).map { payload ->
            Thread {
                try {
                    repeat(3) {
                        barrier.await(5, TimeUnit.SECONDS)
                        writeAtomically(target, payload)
                        val read = target.readText()
                        if (read != one && read != two) {
                            mixedRead.compareAndSet(null, "read ${read.length} bytes: ${read.take(12)}")
                        }
                    }
                } catch (t: Throwable) {
                    thrown.compareAndSet(null, t)
                }
            }.also {
                it.isDaemon = true
                it.start()
            }
        }
        writers.forEach { it.join(20_000) }

        thrown.get()?.let { throw AssertionError("a concurrent writer failed", it) }
        assertNull("a reader saw a file that was neither writer's text: ${mixedRead.get()}", mixedRead.get())
        assertEquals(listOf("generations.json"), dir.list()!!.toList())
    }
}
