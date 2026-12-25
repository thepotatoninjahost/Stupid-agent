package host.vorv.linux

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 0.9.4 shipped to the phone without this file because the whole
 * assets/forge/linux folder was git-ignored, so the installer said
 * "this build carries no toolchain plan". The plan is source: pin it here.
 */
class ToolchainPlanTest {

    private val plan = File("src/main/assets/forge/linux/toolchain.json")

    @Test
    fun `the toolchain plan is committed, parses, and pins every package`() {
        assertTrue("toolchain.json is missing from the source tree", plan.isFile)
        val root = JsonParser.parseString(plan.readText()).asJsonObject
        val packages = root.getAsJsonArray("packages")
        assertTrue("expected the real Debian dependency closure, found ${packages.size()}", packages.size() >= 80)
        val names = packages.map { it.asJsonObject["name"].asString }
        listOf("openjdk-17-jdk-headless", "aapt").forEach {
            assertTrue("$it is not in the plan", names.contains(it))
        }
        listOf("zipalign", "apksigner", "default-jre", "openjdk-17-jre", "libgtk2.0-0").forEach {
            assertTrue("$it is an unused package and must not be in the plan", !names.contains(it))
        }
        val digests = packages.map { it.asJsonObject["sha256"].asString }
        assertEquals(
            "two packages share a digest, so one file is pinned by the wrong hash",
            digests.size,
            digests.toSet().size,
        )
        packages.forEach { p ->
            val o = p.asJsonObject
            // A-161: a 64-character length accepts zeros, letters above f, or
            // another package's hash. The download trusts this value.
            assertTrue(
                "${o["name"].asString} has no usable sha256: ${o["sha256"].asString}",
                o["sha256"].asString.matches(Regex("^[0-9a-f]{64}$")),
            )
            assertTrue(
                "${o["name"].asString} is fetched over ${o["url"].asString}, not https",
                o["url"].asString.startsWith("https://"),
            )
            assertTrue(o["size"].asLong > 0)
        }
    }
}
