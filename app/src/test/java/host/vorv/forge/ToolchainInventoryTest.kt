package host.vorv.forge

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A-255, A-257, A-259, A-260: the payload is described in three places —
 * `tools/forge/runtime-manifest.json` (build authority),
 * `tools/forge/toolchain-packages.json` (the recorded apt closure) and
 * `app/src/main/assets/forge/linux/toolchain.json` (what the phone downloads).
 * They must be one set, in one shape, with one set of compiler names.
 *
 * This reads the files, so a pin bumped in one place and not the other fails
 * here instead of on the phone at the first `javac`.
 */
class ToolchainInventoryTest {

    @Test
    fun `the three package inventories are the same set`() {
        val runtime = packages(runtimeManifest()["linuxSystem"].asJsonObject["toolchain"].asJsonObject)
        val recorded = recordedClosure()
        val asset = packages(assetToolchain())

        assertTrue("the closure is suspiciously small: ${runtime.size()}", runtime.size() >= 80)
        assertTrue("the old GUI/JRE closure is back: ${runtime.size()}", runtime.size() < 120)
        assertEquals("runtime-manifest and the asset disagree", rows(runtime), rows(asset))
        assertEquals("runtime-manifest and the recorded closure disagree", rows(runtime), rows(recorded["packages"].asJsonArray))
        assertEquals("the recorded total must count its own rows", recorded["total"].asInt, runtime.size())
    }

    @Test
    fun `totalBytes is the sum of the listed package sizes`() {
        val toolchain = runtimeManifest()["linuxSystem"].asJsonObject["toolchain"].asJsonObject
        val sum = packages(toolchain).sumOf { it.asJsonObject["size"].asLong }
        assertEquals(toolchain["totalBytes"].asLong, sum)
    }

    /** A-259: one shape for every reader — a source-to-destination map. */
    @Test
    fun `every take is a source-to-destination map`() {
        for (pkg in runtimeManifest()["packages"].asJsonArray) {
            assertTrue(
                "top-level take must be a map: ${pkg.asJsonObject["name"].asString}",
                pkg.asJsonObject["take"].isJsonObject,
            )
        }
        for (pkg in runtimeManifest()["linuxSystem"].asJsonObject["packages"].asJsonArray) {
            assertTrue(
                "linuxSystem take must be a map: ${pkg.asJsonObject["name"].asString}",
                pkg.asJsonObject["take"].isJsonObject,
            )
        }
    }

    /**
     * A JVM home that boots needs lib/modules, lib/jvm.cfg and libjimage.so;
     * libandroid-spawn needs libc++_shared. A payload without them copies
     * fine, passes every older check, then dies on the first build.
     */
    @Test
    fun `the JVM payload ships every file needed to boot`() {
        val packages = runtimeManifest()["packages"].asJsonArray.map { it.asJsonObject }
        val jdk = packages.first { it["name"].asString == "openjdk-17" }
        val jdkTake = jdk["take"].asJsonObject.keySet()
        for (needed in listOf("lib/modules", "lib/jvm.cfg", "lib/libjimage.so")) {
            assertTrue("openjdk-17 take is missing $needed", needed in jdkTake)
        }
        assertEquals(
            "modules belongs under the JVM home's lib/",
            "lib/modules",
            jdk["take"].asJsonObject["lib/modules"].asString,
        )
        val cxx = packages.firstOrNull { it["name"].asString == "libc++" }
        assertTrue("the payload has no libc++ package for libandroid-spawn", cxx != null)
        val cxxTake = cxx!!["take"].asJsonObject
        assertEquals("libc++_shared.so", cxxTake["lib/libc++_shared.so"].asString)
    }

    /** A-257: the app's jar names are the manifest's jar names. */
    @Test
    fun `the compiler and tool jar names match the manifest`() {
        val manifest = runtimeManifest()
        val maven = manifest["mavenFiles"].asJsonArray
            .map { it.asJsonObject["as"].asString }
            .toSet()
        val sdk = manifest["sdkFiles"].asJsonArray
            .map { it.asJsonObject["as"].asString }
            .toSet()
        assertEquals(
            "a manifest bump without a ForgeJars change would fetch one jar and look for another",
            maven,
            ForgeJars.MAVEN.toSet(),
        )
        assertEquals("the SDK-copied jars must be named too", sdk, ForgeJars.SDK.toSet())
        assertEquals(ForgeJars.ALL.toSet(), maven + sdk)
    }

    /** A-260: the recorded closure says what it is, not only what it holds. */
    @Test
    fun `the recorded closure carries its suite, date, generator and architecture`() {
        val recorded = recordedClosure()
        for (key in listOf("what", "suite", "recorded", "generator", "architecture", "total", "packages")) {
            assertTrue("toolchain-packages.json is missing '$key'", recorded.has(key))
        }
        assertEquals("debian-12-bookworm", recorded["suite"].asString)
        assertEquals("arm64", recorded["architecture"].asString)
        assertTrue(recorded["generator"].asString.isNotBlank())
        assertTrue(recorded["recorded"].asString.matches(Regex("""\d{4}-\d{2}-\d{2}""")))
        assertEquals(recorded["packages"].asJsonArray.size(), recorded["total"].asInt)
    }

    private fun rows(array: JsonArray): Set<Triple<String, String, Long>> =
        array.map {
            val o = it.asJsonObject
            Triple(o["name"].asString, o["sha256"].asString, o["size"].asLong)
        }.toSet()

    private fun packages(o: JsonObject): JsonArray = o["packages"].asJsonArray

    private fun runtimeManifest(): JsonObject = json("tools/forge/runtime-manifest.json")
    private fun recordedClosure(): JsonObject = json("tools/forge/toolchain-packages.json")
    private fun assetToolchain(): JsonObject = json("app/src/main/assets/forge/linux/toolchain.json")

    /** Gradle runs from the module dir; accept the repo root too. */
    private fun json(path: String): JsonObject {
        val candidates = listOf(File("../$path"), File(path))
        val file = candidates.firstOrNull { it.isFile }
            ?: error("no $path under ${candidates.joinToString { it.absolutePath }}")
        return JsonParser.parseString(file.readText()).asJsonObject
    }
}
