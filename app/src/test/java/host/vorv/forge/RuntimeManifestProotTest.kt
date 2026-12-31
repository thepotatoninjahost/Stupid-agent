package host.vorv.forge

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The proot pin must name the package Termux actually serves.
 *
 * On 2026-12-31 a CodeQL build on `main` went red: `packages.termux.dev`
 * answered 404 for `proot_5.1.107.106_aarch64.deb` because upstream had
 * rotated the package to `5.1.107.107` and removed the old file from the
 * pool. The build workflow survived on its payload cache; a clean checkout
 * could not fetch the computer at all.
 *
 * The apt index of the seed mirror is the authority for what is published:
 *
 *   https://packages.termux.dev/apt/termux-main/dists/stable/main/binary-aarch64/Packages.gz
 *     Package: proot
 *     Version: 5.1.107.107
 *     Filename: pool/main/p/proot/proot_5.1.107.107_aarch64.deb
 *     SHA256: 5436ecca1fa271ec1dfb8e48dd5df9bd2a6eba4e29c7f5066a07bddc7906beb3
 *
 * This test pins that version and its hash, so the next rotation fails here
 * with a clear message instead of as a 404 in a CI log.
 */
class RuntimeManifestProotTest {

    private fun manifestFile(): File {
        val candidates = listOf(
            File("../tools/forge/runtime-manifest.json"),
            File("tools/forge/runtime-manifest.json"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("runtime-manifest.json not found from ${File(".").absolutePath}")
    }

    @Test
    fun `proot pin is the current Termux package with its published sha256`() {
        val root = JsonParser.parseString(manifestFile().readText()).asJsonObject
        val packages = root.getAsJsonObject("linuxSystem").getAsJsonArray("packages")
        val proot = packages.map { it.asJsonObject }.first { it.get("name").asString == "proot" }
        assertEquals(
            "proot must be pinned to the version the Termux apt index publishes",
            "https://packages.termux.dev/apt/termux-main/pool/main/p/proot/proot_5.1.107.107_aarch64.deb",
            proot.get("url").asString,
        )
        assertEquals(
            "the pin must be the sha256 the Termux apt index publishes for that file",
            "5436ecca1fa271ec1dfb8e48dd5df9bd2a6eba4e29c7f5066a07bddc7906beb3",
            proot.get("sha256").asString,
        )
        val take = proot.getAsJsonObject("take")
        assertTrue("take must carry proot itself", take.has("bin/proot"))
        assertEquals("libforge-proot.so", take.get("bin/proot").asString)
        assertTrue("take must carry proot's loader", take.has("libexec/proot/loader"))
        assertEquals("libforge-proot-loader.so", take.get("libexec/proot/loader").asString)
    }
}
