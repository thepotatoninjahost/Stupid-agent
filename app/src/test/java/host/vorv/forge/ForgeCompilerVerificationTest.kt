package host.vorv.forge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * A-46: `toolchainProblems()` only asked whether each jar existed, so a
 * replaced compiler or dexer in filesDir was executed with the app's own
 * privileges. The bytes must match the inventory shipped in the APK; a
 * compiler that has no inventory must not run at all.
 */
class ForgeCompilerVerificationTest {

    private val jars = listOf(
        "kotlin-compiler-embeddable-2.4.21.jar",
        "kotlin-stdlib-2.4.21.jar",
        "kotlinx-coroutines-core-jvm-1.11.0.jar",
        "annotations-26.0.2.jar",
        "d8.jar",
    )

    private fun tempDir(): File =
        Files.createTempDirectory("vorv-compiler").toFile().apply { deleteOnExit() }

    private fun populated(): File = tempDir().apply {
        jars.forEach { File(this, it).writeText("payload for $it") }
    }

    @Test
    fun `an existing but unverified toolchain is refused before exec`() {
        val dir = populated()
        var asked: List<File> = emptyList()
        val compiler = ForgeCompiler(
            javaCommand = listOf("/definitely/not/a/java"),
            toolchainLibDir = dir,
            androidJar = null,
            workRoot = dir,
            toolchainVerifier = { files ->
                asked = files
                listOf("sha256 mismatch: d8.jar")
            },
        )

        assertEquals(listOf("unverified: sha256 mismatch: d8.jar"), compiler.toolchainProblems())
        assertEquals("all five executed jars must be checked", 5, asked.size)

        val result = kotlinx.coroutines.runBlocking {
            compiler.compileAndDex("run1", listOf(File("/s.kt")), emptyList(), 31)
        }
        assertTrue("a replaced jar must stop the compile", result is ForgeCompiler.Result.Failed)
        val detail = (result as ForgeCompiler.Result.Failed).detail
        assertTrue(detail.startsWith("toolchain incomplete"))
        assertTrue(detail.contains("unverified"))
    }

    @Test
    fun `a compiler with no pinned inventory refuses to run`() {
        val compiler = ForgeCompiler(
            javaCommand = listOf("/definitely/not/a/java"),
            toolchainLibDir = populated(),
            androidJar = null,
            workRoot = tempDir(),
        )
        val problems = compiler.toolchainProblems()
        assertEquals(5, problems.size)
        assertTrue(problems.all { it.startsWith("unverified: no pinned inventory") })
    }

    @Test
    fun `a missing file is reported before any hashing`() {
        val dir = tempDir()
        var asked = false
        val compiler = ForgeCompiler(
            javaCommand = listOf("/definitely/not/a/java"),
            toolchainLibDir = dir,
            androidJar = null,
            workRoot = dir,
            toolchainVerifier = { asked = true; emptyList() },
        )
        assertEquals(5, compiler.toolchainProblems().size)
        assertTrue("nothing should be hashed when a file is absent", !asked)
    }
}
