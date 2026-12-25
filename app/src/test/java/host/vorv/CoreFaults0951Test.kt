package host.vorv

import com.google.gson.JsonObject
import host.vorv.data.entity.ToolCall
import host.vorv.kernel.CognitiveKernel
import host.vorv.kernel.ConversationPrompt
import host.vorv.kernel.KernelEventSink
import host.vorv.llm.BrainChoice
import host.vorv.llm.BrainFacts
import host.vorv.llm.Llm
import host.vorv.tools.Tool
import host.vorv.tools.ToolContext
import host.vorv.tools.ToolResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 0.9.51: the faults that made a good answer look dead, and a stuck task look alive. */
class CoreFaults0951Test {

    @get:Rule
    val tmp = TemporaryFolder()

    private class Sink : KernelEventSink {
        override suspend fun logEpisode(kind: String, summary: String, detailsJson: String) {}
        override suspend fun insertToolCall(call: ToolCall) {}
        override suspend fun recordSkillResult(toolName: String, ok: Boolean) {}
        override suspend fun setTaskIterations(taskId: String, iterations: Int) {}
    }

    private class CountingTool(
        override val name: String,
        private val ok: Boolean,
        override val maxCallsPerTask: Int = 10,
    ) : Tool {
        override val description = "test tool"
        override fun schema(): JsonObject = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("n", JsonObject().apply { addProperty("type", "integer") })
            })
        }
        override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult =
            if (ok) ToolResult(true, "ok", 0L)
            else ToolResult(false, "", 0L, error = "the same wall")
    }

    private class ScriptedLlm(private val replies: List<Llm.LlmResponse>) : Llm {
        var index = 0
        override val label = "scripted"
        override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>): Llm.LlmResponse =
            replies[minOf(index++, replies.lastIndex)]
    }

    private fun call(name: String, args: String) =
        Llm.LlmResponse.ToolUse(listOf(Llm.ToolCall("id-$name-${args.hashCode()}", name, args)), null)

    @Test
    fun `a streamed answer saved as plain text still counts as answered`() {
        val facts = BrainFacts(
            llmMode = "cloud",
            providerId = "nvidia",
            providerLabel = "NVIDIA build",
            baseUrl = "https://integrate.api.nvidia.com/v1",
            modelId = "nvidia/nemotron-3-ultra-550b-a55b",
            keyPresent = true,
            lastExchange = BrainFacts.Exchange(
                url = "https://integrate.api.nvidia.com/v1/chat/completions",
                model = "nvidia/nemotron-3-ultra-550b-a55b",
                authorizationSent = true,
                code = 200,
                body = "Hello — this is the real answer.",
            ),
        )

        assertTrue("a 200 with real text is an answer", facts.lastExchange!!.answered)
        val resolved = BrainChoice.resolve(facts)
        assertTrue("a good answer must not be called retired: ${resolved.notice}", resolved.usable)
    }

    @Test
    fun `a cut history turn says it was cut`() {
        val prompt = ConversationPrompt.build(
            "now",
            listOf(ConversationPrompt.Turn("user", "x".repeat(5000))),
            localEngine = true,
        )
        assertTrue("the cut must be labelled: $prompt", prompt.contains("cut at 200 chars"))
        assertTrue("the omitted count must be exact: $prompt", prompt.contains("4800 of 5000 omitted"))
    }

    @Test
    fun `a tool whose budget is used up stops the task after three calls`() = runBlocking {
        val tool = CountingTool("once", ok = true, maxCallsPerTask = 1)
        val llm = ScriptedLlm(
            listOf(
                call("once", """{"n":1}"""),
                call("once", """{"n":2}"""),
                call("once", """{"n":3}"""),
                call("once", """{"n":4}"""),
                Llm.LlmResponse.Text("never reached", true),
            ),
        )
        val result = CognitiveKernel(Sink(), listOf(tool), tmp.newFolder("out"))
            .run("stuck-exhausted", "do it", llm, null)

        assertFalse("a closed tool must not spin forever", result.ok)
        assertTrue("the stop must say it is stuck: ${result.answer}", result.answer.contains("stuck"))
        assertTrue("the reason must be named: ${result.error}", result.error == "stuck_exhausted")
    }

    @Test
    fun `the same failed call stops the task even when other calls sit between`() = runBlocking {
        val bad = CountingTool("bad", ok = false)
        val good = CountingTool("good", ok = true)
        val llm = ScriptedLlm(
            listOf(
                call("bad", """{"n":1}"""),
                call("good", """{"n":1}"""),
                call("bad", """{"n":1}"""),
                call("good", """{"n":2}"""),
                call("bad", """{"n":1}"""),
                Llm.LlmResponse.Text("never reached", true),
            ),
        )
        val result = CognitiveKernel(Sink(), listOf(bad, good), tmp.newFolder("out"))
            .run("stuck-failed", "do it", llm, null)

        assertFalse("a repeated failed call must stop", result.ok)
        assertTrue("the reason must be named: ${result.error}", result.error == "stuck_failed_call")
    }

    @Test
    fun `an Error from the engine becomes a failed task, not an escape`() = runBlocking {
        val llm = object : Llm {
            override val label = "broken"
            override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>): Llm.LlmResponse =
                throw AssertionError("engine blew up")
        }
        val result = CognitiveKernel(Sink(), emptyList(), tmp.newFolder("out"))
            .run("error", "hi", llm, null)

        assertFalse("an Error must not be reported as success", result.ok)
        assertTrue("the failure must name the cause: ${result.answer}", result.answer.contains("AssertionError"))
    }
}
