package host.vorv.tools

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The owner's rule: nothing fails silently. `runCatching { … }` whose result is
 * dropped is the usual way a failure disappears without a word.
 *
 * A real rule (detekt) would need a rules jar and a plugin download in every
 * build; this is the cheap version with most of the value.
 *
 * #220: a single total was not a guard — deleting one swallowed failure and
 * adding another in its place kept the number and passed. The count is now
 * pinned PER FILE, so a site may only disappear; a new file, a new site, or a
 * move between files fails. This baseline never rises: convert the site to
 * [Attempt.of] instead of editing the numbers below.
 */
class SilentFailureGuardTest {

    /** Discarded `runCatching` sites at 451a094, by path under `src/main/java`. */
    private val baselineByFile = mapOf(
        "host/vorv/AgentViewModel.kt" to 47,
        "host/vorv/BootTracer.kt" to 13,
        "host/vorv/CrashReportWorker.kt" to 1,
        "host/vorv/MainActivity.kt" to 5,
        "host/vorv/VorvApplication.kt" to 16,
        "host/vorv/computer/ComputerProbe.kt" to 1,
        "host/vorv/data/SecretsStore.kt" to 2,
        "host/vorv/forge/ForgeCompiler.kt" to 1,
        "host/vorv/healer/CrashRepair.kt" to 1,
        "host/vorv/healer/HealingAgent.kt" to 13,
        "host/vorv/healer/NativeCrashHistory.kt" to 2,
        "host/vorv/kernel/CognitiveKernel.kt" to 1,
        "host/vorv/kernel/ToolCallValidator.kt" to 2,
        "host/vorv/knowledge/MemoryLearner.kt" to 3,
        "host/vorv/learn/GpuImport.kt" to 1,
        "host/vorv/learn/GpuIntake.kt" to 1,
        "host/vorv/learn/Trainer.kt" to 1,
        "host/vorv/linux/LinuxPayload.kt" to 2,
        "host/vorv/linux/LinuxSystem.kt" to 10,
        "host/vorv/linux/LinuxToolchain.kt" to 2,
        "host/vorv/llm/BrainFacts.kt" to 2,
        "host/vorv/llm/BrainState.kt" to 2,
        "host/vorv/llm/FallbackLlm.kt" to 1,
        "host/vorv/llm/LocalLlm.kt" to 1,
        "host/vorv/llm/ToolCallParser.kt" to 3,
        "host/vorv/llm/provider/ModelCatalog.kt" to 1,
        "host/vorv/nativeapp/AppInstaller.kt" to 2,
        "host/vorv/service/AgentService.kt" to 2,
        "host/vorv/tools/Attempt.kt" to 1,
        "host/vorv/tools/BrowserAutomateTool.kt" to 1,
        "host/vorv/tools/MemoryTools.kt" to 2,
        "host/vorv/tools/NetworkGuard.kt" to 2,
        "host/vorv/tools/ScheduleTool.kt" to 1,
        "host/vorv/tools/SessionGrants.kt" to 1,
        "host/vorv/watchdog/CrashEvents.kt" to 1,
        "host/vorv/watchdog/HotPatcher.kt" to 11,
        "host/vorv/watchdog/PatchKeys.kt" to 5,
        "host/vorv/watchdog/WatchdogService.kt" to 8,
        "host/vorv/web/LocalAppServer.kt" to 1,
    )

    @Test
    fun `no new silently swallowed failures`() {
        val sources = listOf(File("src/main/java"), File("app/src/main/java"))
            .firstOrNull { it.isDirectory }
            ?: error("cannot find the Java sources from ${File(".").absolutePath}")

        val counts = HashMap<String, Int>()
        sources.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { f ->
                val key = sources.toPath().relativize(f.toPath()).toString()
                    .replace(File.separatorChar, '/')
                counts[key] = Regex("""runCatching\s*\{""").findAll(f.readText()).count()
            }

        for ((path, count) in counts) {
            val allowed = baselineByFile[path] ?: 0
            assertTrue(
                "$path has $count swallowed failures; its pinned baseline is $allowed. " +
                    "A new failure is being thrown away without a word. Use " +
                    "Attempt.of(\"what was being done\") { … } so the failure is logged. " +
                    "This baseline only goes down; never raise it.",
                count <= allowed,
            )
        }
        val total = counts.values.sum()
        assertTrue(
            "swallowed failures are $total, above the pinned ${baselineByFile.values.sum()}",
            total <= baselineByFile.values.sum(),
        )
    }
}
