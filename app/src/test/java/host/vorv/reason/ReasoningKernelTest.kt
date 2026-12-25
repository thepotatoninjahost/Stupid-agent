package host.vorv.reason

import com.google.gson.JsonObject
import host.vorv.data.entity.ToolCall
import host.vorv.kernel.CognitiveKernel
import host.vorv.kernel.KernelApi
import host.vorv.kernel.KernelEventSink
import host.vorv.kernel.ToolExecutor
import host.vorv.kernel.TraceStep
import host.vorv.llm.Llm
import host.vorv.tools.Tool
import host.vorv.tools.ToolContext
import host.vorv.tools.ToolResult
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** ReasoningKernel: proof answers, model delegation, verified procedure reuse. */
class ReasoningKernelTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeSink : KernelEventSink {
        val episodes = mutableListOf<Pair<String, String>>()
        val calls = mutableListOf<ToolCall>()
        override suspend fun logEpisode(kind: String, summary: String, detailsJson: String) {
            episodes += kind to summary
        }
        override suspend fun insertToolCall(call: ToolCall) { calls += call }
        override suspend fun recordSkillResult(toolName: String, ok: Boolean) {}
        override suspend fun setTaskIterations(taskId: String, iterations: Int) {}
    }

    private class FakeWrapped(private val answer: String = "wrapped answer") : KernelApi {
        var calls = 0
        private val flow = MutableSharedFlow<TraceStep>()
        override val trace: SharedFlow<TraceStep> = flow
        override suspend fun emitTelemetry(tokensPerSecond: Float, generateMs: Long, engine: String) {}
        override suspend fun run(
            taskId: String,
            prompt: String,
            llm: Llm,
            workspaceUri: String?,
            confirm: (suspend (String) -> Boolean)?,
            decide: (suspend (String) -> host.vorv.agent.ConsentDecision)?,
            decidePlan: (suspend (host.vorv.agent.ConsentRequest) -> host.vorv.agent.ConsentDecision)?,
        ): KernelApi.TaskResult {
            calls++
            return KernelApi.TaskResult(true, answer, 1, emptyList(), 0)
        }
    }

    private class NoLlm : Llm {
        override val label = "must-not-run"
        override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>): Llm.LlmResponse {
            error("the model must not be called for a proof or a reused procedure")
        }
    }

    private class ScriptedLlm(private val script: List<Llm.LlmResponse>) : Llm {
        override val label = "scripted"
        private var index = 0
        override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>): Llm.LlmResponse =
            script[index++]
    }

    private class ProbeTool(
        override val name: String = "probe",
        private val failOnRun: Int = -1,
    ) : Tool {
        var runs = 0
        override val description = "records one probe run"
        override fun schema() = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("x", JsonObject().apply { addProperty("type", "string") })
            })
            add("required", com.google.gson.JsonArray().apply { add("x") })
        }
        override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult {
            runs++
            return if (runs == failOnRun) {
                ToolResult(false, "", 1, error = "probe failed on purpose")
            } else {
                ToolResult(true, "probe output ${input.get("x").asString}", 1)
            }
        }
    }

    private fun toolUse(name: String, args: String): Llm.LlmResponse.ToolUse =
        Llm.LlmResponse.ToolUse(
            toolCalls = listOf(Llm.ToolCall("call-1", name, args)),
            reasoning = "run $name",
        )

    @Test
    fun `proof answer skips the wrapped kernel and carries evidence citations`() = runTest {
        val core = ReasoningCore()
        core.ingestUserMessage("The spare key is in the red drawer.", now = 1_000L)
        val wrapped = FakeWrapped()
        val sink = FakeSink()
        val executor = ToolExecutor(emptyList(), sink, tmp.newFolder("out"))
        val kernel = ReasoningKernel(wrapped, core, emptyList(), executor, null, sink)

        val result = kernel.run("t-proof", "Where is the spare key?", NoLlm(), null, null, null, null)

        assertTrue(result.ok)
        assertTrue(result.answer.contains("red drawer"))
        assertEquals("no model or wrapped kernel call", 0, wrapped.calls)
        assertEquals(0, result.toolCalls)
        assertEquals(1, result.citations.size)
        assertEquals("memory", result.citations.single().type)
        assertTrue("episode records the proof", sink.episodes.any { it.first == "reasoning_answer" })
    }

    @Test
    fun `no proof delegates to the wrapped kernel`() = runTest {
        val wrapped = FakeWrapped("delegated result")
        val sink = FakeSink()
        val executor = ToolExecutor(emptyList(), sink, tmp.newFolder("out"))
        val kernel = ReasoningKernel(wrapped, ReasoningCore(), emptyList(), executor, null, sink)

        val result = kernel.run("t-delegate", "tell me a joke", NoLlm(), null, null, null, null)

        assertTrue(result.ok)
        assertEquals("delegated result", result.answer)
        assertEquals(1, wrapped.calls)
    }

    @Test
    fun `a verified task promotes a procedure and the next similar task reuses it without the model`() = runTest {
        val sink = FakeSink()
        val skill = SkillLibrary()
        val tool = ProbeTool()
        val tools = listOf(tool)
        val executor = ToolExecutor(tools, sink, tmp.newFolder("out"), skill)
        val cognitive = CognitiveKernel(sink, tools, tmp.newFolder("cog"), executor)
        val kernel = ReasoningKernel(cognitive, ReasoningCore(), tools, executor, skill, sink)
        val llm = ScriptedLlm(listOf(
            toolUse("probe", """{"x":"first"}"""),
            Llm.LlmResponse.Text("finished the probe", done = true),
        ))

        val first = kernel.run("task-1", "run probe first", llm, null, null, null, null)

        assertTrue(first.answer, first.ok)
        assertEquals(1, tool.runs)
        val procedure = skill.all().single()
        assertEquals("run probe first", procedure.name)
        assertEquals("task-1", procedure.verifiedTaskId)

        val second = kernel.run("task-2", "run probe first", NoLlm(), null, null, null, null)

        assertTrue(second.answer, second.ok)
        assertTrue("reuse must name the verifying task", second.answer.contains("task-1"))
        assertEquals("the tool ran again through the shared executor", 2, tool.runs)
        assertEquals("one reused tool step", 1, second.toolCalls)
        assertTrue(second.citations.any { it.ref == "task-1" })
        val uses = skill.usesFor(procedure.id)
        assertEquals(1, uses.size)
        assertTrue(uses.single().ok)
        assertEquals("task-2", uses.single().taskId)
    }

    @Test
    fun `failed procedure step demotes it and falls back to the wrapped kernel`() = runTest {
        val sink = FakeSink()
        val skill = SkillLibrary()
        val tool = ProbeTool(failOnRun = 1)
        val tools = listOf(tool)
        val exactFingerprint = SkillLibrary.toolFingerprint(tool)
        skill.recordToolStep("task-1", "probe", """{"x":"one"}""", true, exactFingerprint)
        val procedure = skill.completeTask("task-1", "run probe one", taskOk = true)!!
        val executor = ToolExecutor(tools, sink, tmp.newFolder("out"), skill)
        val wrapped = FakeWrapped("fallback answer")
        val kernel = ReasoningKernel(wrapped, ReasoningCore(), tools, executor, skill, sink)

        val second = kernel.run("task-2", "run probe one", NoLlm(), null, null, null, null)

        assertTrue(second.ok)
        assertEquals("fallback answer", second.answer)
        assertEquals(1, wrapped.calls)
        assertEquals("the failed reuse step ran once", 1, tool.runs)
        assertEquals("the failed reuse step demoted the procedure",
            Procedure.STATUS_DEMOTED, skill.all().single().status)
        assertTrue(skill.usesFor(procedure.id).any { !it.ok && it.reason.contains("failed") })
    }
}
