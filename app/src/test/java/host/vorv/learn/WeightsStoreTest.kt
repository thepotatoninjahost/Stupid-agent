package host.vorv.learn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.zip.CRC32

class WeightsStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val cfg = VorvCore.CoreConfig(vocab = 12, d = 8, layers = 1, heads = 2, kvHeads = 1, ff = 16, ctx = 8, name = "TINY")

    private fun meta(gen: Int) = WeightsStore.Meta(
        generation = gen, created = 1_700_000_000_000, trainLoss = 1.25, valLoss = 1.5,
        corpusRows = 40, steps = 100, seed = 3, note = "first run",
    )

    @Test
    fun aSavedGenerationLoadsBackByteForByte() {
        val root = tmp.newFolder("brain")
        val core = VorvCore(cfg, seed = 9)
        val saved = WeightsStore.save(root, core, meta(1))
        assertTrue(saved.sha256.length == 64)
        assertTrue(File(saved.dir, WeightsStore.MANIFEST).readText().contains("\"params\": ${core.parameterCount}"))
        val loaded = WeightsStore.load(root, 1)
        assertEquals(core.parameterCount, loaded.parameterCount)
        for ((a, b) in core.params.zip(loaded.params)) {
            assertTrue(a.data.contentEquals(b.data))
        }
        val ids = intArrayOf(1, 2, 3)
        assertEquals(core.lossValue(ids), loaded.lossValue(ids), 0f)
        assertEquals(listOf(1), WeightsStore.generations(root))
    }

    @Test
    fun activePointerOnlyPointsAtARealGeneration() {
        val root = tmp.newFolder("brain")
        assertNull(WeightsStore.active(root))
        WeightsStore.save(root, VorvCore(cfg, seed = 1), meta(1))
        WeightsStore.save(root, VorvCore(cfg, seed = 2), meta(2))
        WeightsStore.setActive(root, 2)
        assertEquals(2, WeightsStore.active(root))
        assertEquals(listOf(1, 2), WeightsStore.generations(root))
        File(WeightsStore.dirFor(root, 2), WeightsStore.WEIGHTS).delete()
        assertNull("a deleted champion must not be reported as active", WeightsStore.active(root))
    }

    @Test
    fun aMalformedPointerIsNoActiveGeneration() {
        val root = tmp.newFolder("brain")
        WeightsStore.save(root, VorvCore(cfg, seed = 1), meta(1))
        val pointer = File(root, WeightsStore.ACTIVE)
        // 0 and negatives are outside dirFor's contract and used to throw out
        // of active(); a pointer truncated to nothing parses as no number at
        // all. All three mean "no active generation", like a missing pointer.
        for (bad in listOf("0", "-3", "")) {
            pointer.writeText(bad)
            assertNull("\"$bad\" must not be reported as active", WeightsStore.active(root))
        }
        WeightsStore.setActive(root, 1)
        assertEquals(1, WeightsStore.active(root))
    }

    @Test
    fun anUnreadablePointerIsNoActiveGeneration() {
        val root = tmp.newFolder("brain")
        WeightsStore.save(root, VorvCore(cfg, seed = 1), meta(1))
        // A directory in the pointer's place is a pointer that exists but
        // cannot be read: File.readText throws instead of returning text.
        assertTrue(File(root, WeightsStore.ACTIVE).mkdirs())
        assertNull("an unreadable pointer must not crash active()", WeightsStore.active(root))
    }

    @Test
    fun savingTwiceReplacesWithoutLeavingParts() {
        val root = tmp.newFolder("brain")
        val first = VorvCore(cfg, seed = 1)
        WeightsStore.save(root, first, meta(1))
        val second = VorvCore(cfg, seed = 4)
        WeightsStore.save(root, second, meta(1))
        val dir = WeightsStore.dirFor(root, 1)
        assertTrue(dir.listFiles()!!.none { it.name.endsWith(".part") })
        assertEquals(second.lossValue(intArrayOf(2, 3)), WeightsStore.load(root, 1).lossValue(intArrayOf(2, 3)), 0f)
    }

    @Test
    fun aTruncatedGenerationIsRefused() {
        val root = tmp.newFolder("brain")
        WeightsStore.save(root, VorvCore(cfg, seed = 1), meta(1))
        val file = File(WeightsStore.dirFor(root, 1), WeightsStore.WEIGHTS)
        val bytes = file.readBytes()
        file.writeBytes(bytes.copyOfRange(0, bytes.size / 2))
        val failure = runCatching { WeightsStore.load(root, 1) }.exceptionOrNull()
        assertTrue("expected a refusal, got $failure", failure is WeightsStore.BadGeneration)
    }

    @Test
    fun oneFlippedByteIsRefused() {
        val root = tmp.newFolder("brain")
        WeightsStore.save(root, VorvCore(cfg, seed = 1), meta(1))
        val file = File(WeightsStore.dirFor(root, 1), WeightsStore.WEIGHTS)
        val bytes = file.readBytes()
        bytes[40] = (bytes[40].toInt() xor 0x01).toByte()
        file.writeBytes(bytes)
        val failure = runCatching { WeightsStore.load(root, 1) }.exceptionOrNull()
        assertTrue("expected a checksum refusal, got $failure", failure is WeightsStore.BadGeneration)
        assertTrue(failure!!.message!!.contains("checksum"))
    }

    @Test
    fun aMissingGenerationSaysWhichOne() {
        val root = tmp.newFolder("brain")
        val failure = runCatching { WeightsStore.load(root, 7) }.exceptionOrNull()
        assertTrue(failure is WeightsStore.BadGeneration)
        assertTrue(failure!!.message!!.contains("generation 7"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun generationZeroIsNotAThing() {
        WeightsStore.dirFor(tmp.newFolder("brain"), 0)
    }

    /**
     * #149: the manifest was written in place after the weights landed, so a
     * kill there could truncate it. It now goes through a part file and one
     * rename. Writing a manifest *through a symlink* is the observable
     * difference: an in-place write follows the link and leaves it in place,
     * an atomic replace puts a new file at the manifest path.
     */
    @Test
    fun `the manifest is replaced, never written through its path`() {
        val root = tmp.newFolder("brain")
        val dir = WeightsStore.dirFor(root, 1)
        assertTrue(dir.mkdirs())
        val outside = File(root, "outside.json")
        outside.writeText("the previous complete manifest")
        val manifest = File(dir, WeightsStore.MANIFEST)
        Files.createSymbolicLink(manifest.toPath(), outside.toPath())
        WeightsStore.save(root, VorvCore(cfg, seed = 1), meta(1))
        assertFalse(
            "an in-place write leaves the symlink and overwrites its target",
            Files.isSymbolicLink(manifest.toPath()),
        )
        assertEquals("the previous manifest must not be written through", "the previous complete manifest", outside.readText())
        assertTrue("the new manifest is a complete file", manifest.readText().contains("\"generation\": 1"))
    }

    private fun craftGeneration(root: File, generation: Int, dims: IntArray) {
        val dir = WeightsStore.dirFor(root, generation)
        assertTrue(dir.mkdirs())
        val body = ByteArrayOutputStream()
        DataOutputStream(body).use { out ->
            out.writeInt(WeightsStore.MAGIC)
            out.writeInt(WeightsStore.FORMAT)
            out.writeUTF("ABSURD")
            for (v in dims) out.writeInt(v)
            out.writeInt(0) // tensors; never reached by a refused config
            out.flush()
        }
        val bytes = body.toByteArray()
        val crc = CRC32().apply { update(bytes) }
        File(dir, WeightsStore.WEIGHTS).writeBytes(bytes + ByteBuffer.allocate(8).putLong(crc.value).array())
    }

    /**
     * #150: a valid CRC only says the bytes are intact. A hand-made generation
     * could still declare dimensions that allocate until the app dies; the
     * dimensions are now refused before VorvCore is constructed. On the old
     * code this file reaches VorvCore and throws NegativeArraySizeException.
     */
    @Test
    fun `absurd dimensions are refused before anything is allocated`() {
        val root = tmp.newFolder("brain")
        craftGeneration(root, 3, intArrayOf(4, 1_000_000, 1, 2, 1, 1, 8))
        val failure = runCatching { WeightsStore.load(root, 3) }.exceptionOrNull()
        assertTrue("expected a bounds refusal, got $failure", failure is WeightsStore.BadGeneration)
        val message = failure!!.message.orEmpty()
        assertTrue("must name the offending dimension: $message", message.contains("d=1000000"))
        assertTrue("must say nothing was allocated: $message", message.contains("before allocating"))
    }

    /** A zero head count is an impossible config, not an ArithmeticException out of load. */
    @Test
    fun `a zero head count is a bad generation, not a crash`() {
        val root = tmp.newFolder("brain")
        craftGeneration(root, 4, intArrayOf(12, 8, 1, 0, 1, 16, 8))
        val failure = runCatching { WeightsStore.load(root, 4) }.exceptionOrNull()
        assertTrue("expected a refusal, got $failure", failure is WeightsStore.BadGeneration)
        assertTrue(failure!!.message.orEmpty().contains("heads=0"))
    }
}
