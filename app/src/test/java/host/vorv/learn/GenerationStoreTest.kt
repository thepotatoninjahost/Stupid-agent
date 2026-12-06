package host.vorv.learn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CyclicBarrier

/** Step 10: the champion pointer, and the rollback that must never re-download. */
class GenerationStoreTest {

    private val root: File = Files.createTempDirectory("gens").toFile()

    private fun artifact(name: String, body: String): Pair<String, String> {
        val file = File(root, name)
        file.writeText(body)
        return name to GenerationStore.sha256(file)
    }

    private fun store() = GenerationStore(root)

    private fun generation(
        id: Int,
        name: String,
        body: String,
        accepted: Boolean = true,
        origin: String = "phone",
    ): GenerationStore.Generation {
        val (path, hash) = artifact(name, body)
        return GenerationStore.Generation(
            id = id, createdAt = id.toLong(), origin = origin,
            artifactPath = path, artifactSha256 = hash, sizeBytes = 0,
            valLoss = 1.0 - id / 10.0, accepted = accepted,
            decision = if (accepted) "won" else "refused: loss up",
            corpusSha256 = "abc", config = "lr=3e-4,steps=200",
        )
    }

    @Test
    fun `an accepted generation becomes the champion and is recorded`() {
        val result = store().add(generation(1, "g1.bin", "weights one"), accept = true)
        assertTrue((result as GenerationStore.Result.Ok).message, result.message.contains("champion"))
        assertEquals(1, store().champion()?.id)
        assertEquals(1, store().generations().size)
    }

    @Test
    fun `a refused generation is kept for inspection but never serves`() {
        val s = store()
        s.add(generation(1, "g1.bin", "one"), accept = true)
        val refused = s.add(generation(2, "g2.bin", "two", accepted = false), accept = false)
        assertTrue((refused as GenerationStore.Result.Ok).message.contains("not promoted"))
        assertEquals(1, s.champion()?.id)
        assertEquals(2, s.generations().size)
        assertTrue(s.promote(2) is GenerationStore.Result.Refused)
    }

    @Test
    fun `rollback returns to the previous accepted generation and keeps the newer one`() {
        val s = store()
        s.add(generation(1, "g1.bin", "one"), accept = true)
        s.add(generation(2, "g2.bin", "two"), accept = true)
        assertEquals(2, s.champion()?.id)
        val back = s.rollback()
        assertTrue((back as GenerationStore.Result.Ok).message.contains("generation 1"))
        assertEquals(1, s.champion()?.id)
        assertEquals(2, s.generations().size)
    }

    @Test
    fun `rollback with nothing older says so in words`() {
        val s = store()
        s.add(generation(1, "g1.bin", "one"), accept = true)
        val refused = s.rollback()
        assertTrue(refused is GenerationStore.Result.Refused)
        assertTrue((refused as GenerationStore.Result.Refused).message.contains("nothing to go back to"))
    }

    @Test
    fun `a file whose bytes changed cannot be promoted`() {
        val s = store()
        s.add(generation(1, "g1.bin", "one"), accept = true)
        s.add(generation(2, "g2.bin", "two"), accept = true)
        File(root, "g1.bin").writeText("tampered")
        val back = s.rollback()
        assertTrue(back is GenerationStore.Result.Refused)
        assertTrue((back as GenerationStore.Result.Refused).message.contains("changed"))
        assertEquals(2, s.champion()?.id)
    }

    @Test
    fun `a missing file is refused instead of being downloaded again`() {
        val s = store()
        s.add(generation(1, "g1.bin", "one"), accept = true)
        s.add(generation(2, "g2.bin", "two"), accept = true)
        File(root, "g1.bin").delete()
        val back = s.rollback()
        assertTrue((back as GenerationStore.Result.Refused).message.contains("missing"))
    }

    @Test
    fun `adding a generation with the wrong hash is refused before anything is written`() {
        val s = store()
        val bad = generation(1, "g1.bin", "one").copy(artifactSha256 = "0".repeat(64))
        val result = s.add(bad, accept = true)
        assertTrue(result is GenerationStore.Result.Refused)
        assertNull(s.champion())
        assertEquals(0, s.generations().size)
    }

    @Test
    fun `a generation whose file never arrived is refused`() {
        val s = store()
        val ghost = generation(1, "g1.bin", "one").copy(artifactPath = "never-written.bin")
        val result = s.add(ghost, accept = true)
        assertTrue((result as GenerationStore.Result.Refused).message.contains("missing"))
        assertNull(s.champion())
    }

    @Test
    fun `the same id cannot be recorded twice`() {
        val s = store()
        s.add(generation(1, "g1.bin", "one"), accept = true)
        val again = s.add(generation(1, "g1b.bin", "other"), accept = true)
        assertTrue(again is GenerationStore.Result.Refused)
        assertEquals(1, s.generations().size)
    }

    @Test
    fun `the index survives being reopened and keeps the pointer`() {
        store().add(generation(1, "g1.bin", "one"), accept = true)
        store().add(generation(2, "g2.bin", "two"), accept = true)
        val fresh = GenerationStore(root)
        assertEquals(2, fresh.champion()?.id)
        assertEquals(listOf(1, 2), fresh.generations().map { it.id })
        assertEquals("phone", fresh.champion()?.origin)
    }

    @Test
    fun `the index is hand-written json, so shrinking the app cannot rename its keys`() {
        store().add(generation(1, "g1.bin", "one"), accept = true)
        val text = File(root, "generations.json").readText()
        for (key in listOf("generations", "championId", "artifactPath", "artifactSha256", "valLoss", "config")) {
            assertTrue("index lost key $key", text.contains("\"$key\""))
        }
    }

    @Test
    fun `a corrupt index reports no champion rather than inventing one`() {
        store().add(generation(1, "g1.bin", "one"), accept = true)
        File(root, "generations.json").writeText("{not json")
        assertNull(store().champion())
        assertTrue(store().generations().isEmpty())
        // The broken file is left in place for a human to look at.
        assertTrue(File(root, "generations.json").exists())
    }

    @Test
    fun `a gpu champion is what the engine loads`() {
        store().add(generation(1, "g1.gguf", "trained one", origin = GenerationStore.ORIGIN_GPU), accept = true)
        assertEquals(1, store().servingGpuModel()?.id)
    }

    @Test
    fun `a phone champion is not offered to the gpu loader`() {
        store().add(generation(1, "g1.bin", "phone weights"), accept = true)
        assertNull(store().servingGpuModel())
    }

    @Test
    fun `a damaged index is never replaced with one holding only the new record`() {
        val s = store()
        s.add(generation(1, "g1.bin", "one"), accept = true)
        val index = File(root, "generations.json")
        index.writeText("{not json")
        val result = s.add(generation(2, "g2.bin", "two"), accept = true)
        assertTrue("a write built on an unreadable index must be refused", result is GenerationStore.Result.Refused)
        assertEquals("the unreadable index must be left for repair", "{not json", index.readText())
    }

    @Test
    fun `the previous index is kept beside the live one and read when the live one is damaged`() {
        val s = store()
        s.add(generation(1, "g1.bin", "one"), accept = true)
        s.add(generation(2, "g2.bin", "two"), accept = true)
        assertTrue(File(root, "generations.json.bak").isFile)
        File(root, "generations.json").writeText("")
        assertEquals(listOf(1), s.generations().map { it.id })
        assertEquals(1, s.champion()?.id)
    }

    @Test
    fun `a gpu champion whose file changed is not served`() {
        store().add(generation(1, "g1.gguf", "trained one", origin = GenerationStore.ORIGIN_GPU), accept = true)
        File(root, "g1.gguf").writeText("trained two")
        assertNull(store().servingGpuModel())
        // The record still exists, so the owner can see what broke.
        assertEquals(1, store().champion()?.id)
    }

    /**
     * #146: add() was a read-modify-write with no lock, so two callers could
     * both read the index and the later write silently drop the other's
     * record. The trainer and a GPU import each build their own store, so this
     * uses separate instances on one root, exactly like production.
     */
    @Test
    fun `two stores adding at the same time lose no generation`() {
        val seed = store()
        for (i in 1..80) seed.add(generation(i, "seed$i.bin", "seed $i"), accept = true)
        val concurrent = (1..12).map { generation(100 + it, "c$it.bin", "concurrent $it") }
        val barrier = CyclicBarrier(concurrent.size)
        val errors = ConcurrentLinkedQueue<Throwable>()
        val threads = concurrent.map { g ->
            Thread {
                try {
                    barrier.await()
                    store().add(g, accept = true)
                } catch (t: Throwable) {
                    errors += t
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(30_000) }
        val ids = store().generations().map { it.id }.toSet()
        val missing = concurrent.map { it.id }.filter { it !in ids }
        assertTrue("concurrent writes dropped generations $missing", missing.isEmpty())
        assertTrue("no caller may fail: $errors", errors.isEmpty())
        assertEquals(92, ids.size)
    }

    /** #147: one missing file blocked rollback even when an older one was intact. */
    @Test
    fun `rollback steps past a damaged generation to an older intact one`() {
        val s = store()
        s.add(generation(1, "g1.bin", "one"), accept = true)
        s.add(generation(2, "g2.bin", "two"), accept = true)
        s.add(generation(3, "g3.bin", "three"), accept = true)
        File(root, "g2.bin").delete()
        val back = s.rollback()
        assertTrue("one missing file must not block going back: $back", back is GenerationStore.Result.Ok)
        assertEquals(1, s.champion()?.id)
    }

    /** #148: a storage failure escaped as an exception instead of a refusal. */
    @Test
    fun `a storage failure is refused, not thrown`() {
        val s = store()
        s.add(generation(1, "g1.bin", "one"), accept = true)
        // A non-empty directory in the backup's place cannot be replaced by
        // the backup copy, so the write fails after the new index was built.
        val backup = File(root, "generations.json.bak")
        assertTrue(backup.mkdirs())
        File(backup, "cannot-be-replaced").writeText("x")
        val attempt = runCatching { s.add(generation(2, "g2.bin", "two"), accept = true) }
        assertNull(
            "a storage failure must be a result, not an exception: ${attempt.exceptionOrNull()}",
            attempt.exceptionOrNull(),
        )
        val refused = attempt.getOrThrow()
        assertTrue("must be a refusal in words: $refused", refused is GenerationStore.Result.Refused)
        assertTrue(
            "must name the failure: ${(refused as GenerationStore.Result.Refused).message}",
            refused.message.contains("could not be written"),
        )
        assertEquals("the live index must be untouched", listOf(1), s.generations().map { it.id })
    }
}
