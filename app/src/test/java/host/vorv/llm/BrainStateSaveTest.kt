package host.vorv.llm

import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * #111: `update` serialised the whole facts object and wrote the file on the
 * thread that called it, so every cloud exchange paid a synchronous disk write
 * on a UI/IO thread. The write now runs on one background thread and only the
 * newest snapshot is kept while one is in flight.
 */
class BrainStateSaveTest {

    private val saves = CopyOnWriteArrayList<String>()
    private val threads = CopyOnWriteArrayList<String>()
    private val firstSave = CountDownLatch(1)

    @Before
    fun attachRecordingStore() {
        BrainState.resetForTest()
        saves.clear()
        threads.clear()
        BrainState.attachStore(
            save = { json ->
                saves += json
                threads += Thread.currentThread().name
                firstSave.countDown()
            },
            load = { null },
        )
    }

    @After
    fun detach() {
        BrainState.attachStore(save = {}, load = { null })
        BrainState.resetForTest()
    }

    @Test
    fun `a burst of facts is written off the caller thread and coalesced`() {
        val caller = Thread.currentThread().name

        repeat(200) { i ->
            BrainState.recordExchange(
                BrainFacts.Exchange(
                    url = "https://api.test/$i",
                    model = "model",
                    authorizationSent = true,
                    code = 200,
                    body = """{"id":"$i"}""",
                ),
            )
        }

        assertTrue("a save must happen", firstSave.await(10, TimeUnit.SECONDS))

        // A-260: wait for the coalesced write that carries the NEWEST fact
        // instead of stopping at 50 ms of quiet. A busy machine produces that
        // quiet between two writes, and the old loop then read an older state
        // and failed — once in a while, on a loaded runner.
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline && saves.none { it.contains("https://api.test/199") }) {
            Thread.sleep(10)
        }

        assertTrue("every write must run on the facts thread, not $caller: $threads",
            threads.isNotEmpty() && threads.all { it == "vorv-brain-facts-save" })
        assertTrue(
            "200 updates must not cost 200 synchronous writes (got ${saves.size})",
            saves.size < 200,
        )
        assertTrue(
            "the last written state must be the newest fact: ${saves.last()}",
            saves.last().contains("https://api.test/199"),
        )
    }
}
