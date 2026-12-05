package host.vorv.forge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileNotFoundException

/**
 * #78: AssetManager.list() returns an empty array for BOTH a file and an empty
 * directory; the old copyAssets then opened every empty listing as a file, so
 * an empty directory in the assets tree threw FileNotFoundException out of
 * provision(). The walker is now driven through injectable list/open, which
 * lets this test describe an empty asset directory exactly.
 *
 * #79: the payload revision was a hardcoded constant, so a repackaged toolchain
 * that forgot to bump it was never re-extracted. The revision is derived from
 * the shipped inventory, so any change to the payload changes it.
 */
class ForgeRuntimeAssetTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `an empty asset directory is created instead of opened as a file`() {
        val dest = File(tmp.root, "payload")
        val files = mapOf("forge/tools/d8.jar" to "dexer-bytes")
        val list: (String) -> Array<String>? = { path ->
            when (path) {
                "forge/tools" -> arrayOf("d8.jar", "empty")
                "forge/tools/d8.jar" -> null
                // A directory lists as an empty array, even when it is empty.
                "forge/tools/empty" -> emptyArray()
                else -> null
            }
        }
        val open: (String) -> java.io.InputStream = { path ->
            val body = files[path] ?: throw FileNotFoundException("$path is a directory")
            body.byteInputStream()
        }

        copyAssetTree("forge/tools", dest, list, open)

        assertTrue("the empty asset directory must exist", File(dest, "empty").isDirectory)
        assertEquals("dexer-bytes", File(dest, "d8.jar").readText())
    }

    @Test
    fun `a file whose listing is empty is still copied as a file`() {
        val dest = File(tmp.root, "one")
        val list: (String) -> Array<String>? = { emptyArray() }
        val open: (String) -> java.io.InputStream = { "single".byteInputStream() }

        copyAssetTree("forge/tools/android.jar", dest, list, open)

        assertEquals("a leaf asset path names the destination file itself", "single", dest.readText())
    }

    @Test
    fun `the shipped revision follows the manifest bytes`() {
        val first = shippedRevision("android.jar aaaa 1\n")
        assertEquals("the same inventory is the same payload", first, shippedRevision("android.jar aaaa 1\n"))
        assertNotEquals(
            "a repackaged payload must get a new revision without anyone bumping a constant",
            first,
            shippedRevision("android.jar bbbb 2\n"),
        )
        assertEquals("null manifest is its own state", "no-manifest", shippedRevision(null))
        assertEquals("no-manifest", shippedRevision("   "))
        assertTrue("the revision names its source", first.startsWith("manifest-"))
    }
}
