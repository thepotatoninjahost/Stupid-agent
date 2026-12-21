package host.vorv.forge

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Order 10: CI fetched a 404 libtalloc pin. The manifest must point at the
 * current Termux aarch64 package and its real published sha256, and the take
 * map must name the versioned library inside that package.
 */
class RuntimeManifestLibtallocTest {

    private fun manifestFile(): File {
        val candidates = listOf(
            File("../tools/forge/runtime-manifest.json"),
            File("tools/forge/runtime-manifest.json"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("runtime-manifest.json not found from ${File(".").absolutePath}")
    }

    @Test
    fun `libtalloc pin is the current Termux package with its published sha256`() {
        val root = JsonParser.parseString(manifestFile().readText()).asJsonObject
        val packages = root.getAsJsonObject("linuxSystem").getAsJsonArray("packages")
        val talloc = packages.map { it.asJsonObject }.first { it.get("name").asString == "libtalloc" }
        assertEquals(
            "https://packages.termux.dev/apt/termux-main/pool/main/libt/libtalloc/libtalloc_2.6.0_aarch64.deb",
            talloc.get("url").asString,
        )
        assertEquals(
            "9e1a28ccd53d96cf3f45ee51275f006f642cada4ee551dc38a1a96d4978d753d",
            talloc.get("sha256").asString,
        )
        val take = talloc.getAsJsonObject("take")
        assertTrue("take must carry the versioned .so", take.has("libtalloc.so.2.6.0"))
        assertEquals("libtalloc.so", take.get("libtalloc.so.2.6.0").asString)
    }
}
