package host.vorv.tools

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import host.vorv.agent.ConsentPlan
import host.vorv.computer.ComputerProbe
import host.vorv.forge.PhoneBuilder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * build_app must tell the truth about the real builder, and it must not say
 * BUILD OK from a signed APK alone.
 *
 * docs/RULES.md: "a build is not done until Vorv has run it and seen it work."
 * The payload builder takes Kotlin sources, AndroidManifest.xml and res/
 * resources (it does not need Main.java), so the description has to say that,
 * and the tool has to run native_test and report what the phone test saw.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BuildAppContractTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun `the description matches the real builder and names native_test`() {
        val tool = BuildAppTool(context)
        val text = tool.description
        assertTrue("the description must name AndroidManifest.xml: $text", text.contains("AndroidManifest.xml"))
        assertTrue("the description must say Kotlin sources: $text", text.contains("Kotlin"))
        assertTrue("the description must name res/ resources: $text", text.contains("res/"))
        assertTrue("the description must say native_test runs: $text", text.contains("native_test"))
        assertFalse("the builder does not require Main.java: $text", text.contains("Main.java"))
        assertFalse("layouts are real XML resources, not built in code: $text", text.contains("built in code"))
    }

    @Test
    fun `the schema asks for the test steps and the consent plan`() {
        val tool = BuildAppTool(context)
        val schema = tool.schema()
        val required = schema.getAsJsonArray("required").map { it.asString }
        assertTrue("project must be required: $required", required.contains("project"))
        assertTrue("steps must be required so native_test has work to do: $required", required.contains("steps"))
        assertTrue("the consent plan must be required: $required", required.contains(ConsentPlan.FIELD))
        val props = schema.getAsJsonObject("properties")
        assertTrue("properties must describe steps", props.has("steps"))
        assertTrue("properties must describe the consent plan", props.has(ConsentPlan.FIELD))
    }

    private fun steps(): JsonArray = JsonArray().apply {
        add(JsonObject().apply {
            addProperty("op", "click")
            addProperty("text", "Todos")
        })
    }

    private fun input() = JsonObject().apply {
        addProperty("project", "todo")
        add("steps", steps())
    }

    private fun project(): File = File(ComputerProbe.home(context).projectsDir, "todo").apply { mkdirs() }

    @Test
    fun `a signed APK whose phone test fails is not ok and reports what native_test saw`() = runBlocking {
        val project = project()
        val apk = File(project, "app.apk").apply { writeBytes(ByteArray(16)) }
        var built = false
        var seen: JsonObject? = null
        val tool = BuildAppTool(
            appContext = context,
            buildProject = {
                built = true
                PhoneBuilder.Build(true, apk, listOf("kotlinc: ok", "apksigner: verified"), null, "host.vorv.app.todo", "Todo")
            },
            runNativeTest = { testInput, _ ->
                seen = testInput
                ToolResult(
                    ok = false,
                    output = "FAIL — 1 of 1 checks failed (host.vorv.app.todo)\nFAIL #1 click 'Todos'  (nothing clickable matched)",
                    durationMs = 1,
                    error = "#1 click 'Todos'  (nothing clickable matched)",
                    stderr = "",
                )
            },
        )
        val result = tool.run(input(), ToolContext(taskId = "b1", iteration = 1, workspaceUri = null))
        assertTrue("the build must have run", built)
        assertFalse("a signed APK alone must never be ok", result.ok)
        assertTrue("the build log must be reported: ${result.output}", result.output.contains("apksigner: verified"))
        assertTrue("the phone test output must be reported: ${result.output}", result.output.contains("FAIL — 1 of 1 checks failed"))
        assertTrue("the phone test output must be marked: ${result.output}", result.output.contains("NATIVE TEST"))
        assertTrue("the error must say the phone test failed: ${result.error}", result.error.orEmpty().contains("phone test failed"))
        val sent = requireNotNull(seen) { "native_test was never called" }
        assertEquals("todo", sent.get("project").asString)
        assertEquals("app.apk", sent.get("apk").asString)
        assertEquals("the steps must reach native_test", 1, sent.getAsJsonArray("steps").size())
        assertEquals("Todos", sent.getAsJsonArray("steps").get(0).asJsonObject.get("text").asString)
    }

    @Test
    fun `a build is ok only when the phone test passes and the output shows both`() = runBlocking {
        val project = project()
        val apk = File(project, "app.apk").apply { writeBytes(ByteArray(16)) }
        var seen: JsonObject? = null
        val tool = BuildAppTool(
            appContext = context,
            buildProject = {
                PhoneBuilder.Build(true, apk, listOf("kotlinc: ok"), null, "host.vorv.app.todo", "Todo")
            },
            runNativeTest = { testInput, _ ->
                seen = testInput
                ToolResult(
                    ok = true,
                    output = "PASS — app installed, opened and every step behaved (host.vorv.app.todo)\nok   #1 click 'Todos'",
                    durationMs = 1,
                )
            },
        )
        val result = tool.run(input(), ToolContext(taskId = "b2", iteration = 1, workspaceUri = null))
        assertTrue("the phone test passed, so the build is ok: ${result.error}", result.ok)
        assertTrue("the output must start with BUILD OK: ${result.output}", result.output.startsWith("BUILD OK"))
        assertTrue("the build log must be shown", result.output.contains("kotlinc: ok"))
        assertTrue("the phone test result must be shown", result.output.contains("PASS — app installed, opened and every step behaved"))
        assertEquals("the apk path must be the built one", "app.apk", requireNotNull(seen).get("apk").asString)
    }

    @Test
    fun `a failed build never runs the phone test`() = runBlocking {
        project()
        var tested = false
        val tool = BuildAppTool(
            appContext = context,
            buildProject = {
                PhoneBuilder.Build(false, null, listOf("kotlinc: error"), "compile failed", "host.vorv.app.todo", "Todo")
            },
            runNativeTest = { _, _ ->
                tested = true
                error("native_test must not run after a failed build")
            },
        )
        val result = tool.run(input(), ToolContext(taskId = "b3", iteration = 1, workspaceUri = null))
        assertFalse(result.ok)
        assertTrue(result.output.startsWith("BUILD FAILED"))
        assertFalse("native_test must not run", tested)
    }
}
