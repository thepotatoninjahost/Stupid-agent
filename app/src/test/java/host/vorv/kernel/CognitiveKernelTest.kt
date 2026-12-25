package host.vorv.kernel

import com.google.gson.JsonObject
import host.vorv.data.entity.ToolCall
import host.vorv.llm.Llm
import host.vorv.tools.Citation
import host.vorv.tools.Tool
import host.vorv.tools.ToolContext
import host.vorv.tools.ToolResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * End-to-end kernel tests with a scripted fake LLM, a fake event sink and
 * fake tools (audit finding H-6). No Room, no Android — pure JVM.
 */
class CognitiveKernelTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ---------------------------------------------------- fakes

    /** Scripted LLM: returns queued responses in order, records what it was asked. */
    private class FakeLlm(private val script: List<Llm.LlmResponse>) : Llm {
        override val label = "fake"
        val steps = mutableListOf<List<Llm.Message>>()
        private var i = 0
        override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>): Llm.LlmResponse {
            steps.add(messages.toList())
            return script[i++]
        }
    }

    /** Never answers at all: the kernel's own call budget (C-2) must stop it. */
    private class SilentLlm : Llm {
        override val label = "silent"
        override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>): Llm.LlmResponse {
            delay(Long.MAX_VALUE)
            error("unreachable")
        }
    }

    private class FakeTool(
        override val name: String,
        private val result: ToolResult = ToolResult(true, "did $name", 1),
        override val timeoutMs: Long = 60_000L,
        override val maxCallsPerTask: Int = 20,
        private val onRun: (JsonObject) -> Unit = {},
        /** Description size and schema padding model the real 24-tool roster. */
        override val description: String = "fake $name",
        private val schemaPad: Int = 0,
    ) : Tool {
        override fun schema() = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("x", JsonObject().apply { addProperty("type", "string") })
                if (schemaPad > 0) {
                    add("pad", JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "x".repeat(schemaPad))
                    })
                }
            })
            add("required", com.google.gson.JsonArray().apply { add("x") })
        }
        override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult {
            onRun(input)
            return result
        }
    }

    private class FakeSink : KernelEventSink {
        val episodes = mutableListOf<Triple<String, String, String>>()
        val toolCalls = mutableListOf<ToolCall>()
        val skillResults = mutableListOf<Pair<String, Boolean>>()
        val iterationUpdates = mutableListOf<Pair<String, Int>>()
        override suspend fun logEpisode(kind: String, summary: String, detailsJson: String) {
            // A-53: the production sink suspends on a Room insert. Yielding
            // here gives a cancelled coroutine a real suspension point, so the
            // stop test can tell NonCancellable from a write that never lands.
            yield()
            episodes.add(Triple(kind, summary, detailsJson))
        }
        override suspend fun insertToolCall(call: ToolCall) { toolCalls.add(call) }
        override suspend fun recordSkillResult(toolName: String, ok: Boolean) { skillResults.add(toolName to ok) }
        override suspend fun setTaskIterations(taskId: String, iterations: Int) {
            iterationUpdates.add(taskId to iterations)
        }
    }

    private fun toolUse(name: String, argsJson: String = "{}"): Llm.LlmResponse.ToolUse =
        Llm.LlmResponse.ToolUse(
            toolCalls = listOf(Llm.ToolCall(id = "call-1", name = name, arguments = argsJson)),
            reasoning = "need $name",
        )

    /** #33: the task_started log write fails; run() must still return a result. */
    private class ThrowingStartSink : KernelEventSink {
        val episodes = mutableListOf<String>()
        override suspend fun logEpisode(kind: String, summary: String, detailsJson: String) {
            if (kind == "task_started") throw IllegalStateException("database closed")
            episodes.add(kind)
        }
        override suspend fun insertToolCall(call: ToolCall) {}
        override suspend fun recordSkillResult(toolName: String, ok: Boolean) {}
        override suspend fun setTaskIterations(taskId: String, iterations: Int) {}
    }

    @Test
    fun `a failing task_started log does not escape run without a result`() = runTest {
        val sink = ThrowingStartSink()
        val llm = FakeLlm(listOf(Llm.LlmResponse.Text("done", done = true)))

        val result = CognitiveKernel(sink, emptyList(), tmp.newFolder("start-log"))
            .run("t-start", "q", llm, null)

        assertTrue("the task must still answer", result.ok)
        // The answer is still subject to the citation gate; the claim here is
        // that run() returned a result at all after the log write failed.
        assertTrue("the task answered: ${result.answer}", result.answer.endsWith("done"))
        assertTrue("the task still completes", sink.episodes.contains("task_completed"))
    }

    private fun kernel(sink: FakeSink, tools: List<Tool>): CognitiveKernel =
        CognitiveKernel(sink, tools, tmp.newFolder("outputs"))

    // ---------------------------------------------------- tests

    /**
     * C-2 (code review, 2026-11-20): nothing wrapped `llm.step` before — only
     * tools had timeouts — so a model that stopped answering left the task
     * spinning forever. `runTest` advances virtual time, so the 240 s budget
     * is exercised without waiting for it.
     */
    @Test
    fun `a model that never answers stops and asks after three timeouts`() = runTest {
        val sink = FakeSink()
        val result = kernel(sink, emptyList()).run("t1", "q", SilentLlm(), null)

        assertFalse("a dead model must not leave a spinner", result.ok)
        assertEquals("model_timeout", result.error)
        assertTrue(
            "the stop must say what happened: ${result.answer}",
            result.answer.contains("did not answer 3 requests in a row"),
        )
        assertTrue("it must ask the owner", result.answer.contains("Do you want me to continue?"))
        assertEquals(
            "every timed-out request must be recorded",
            3,
            sink.episodes.count { it.first == "llm_timeout" },
        )
    }

    @Test
    fun `immediate text answer is returned and flagged uncited`() = runTest {
        val sink = FakeSink()
        val llm = FakeLlm(listOf(Llm.LlmResponse.Text("Paris is the capital of France.", done = true)))
        val result = kernel(sink, emptyList()).run("t1", "q", llm, null)

        assertTrue(result.ok)
        assertTrue(result.answer.startsWith("[uncited]"))
        assertEquals(0, result.toolCalls)
        assertEquals("task_completed", sink.episodes.last().first)
        assertTrue(sink.episodes.last().second.contains("uncited"))
    }

    /** An engine failure is shown in the engine's own words, never a guessed cause. */
    private class ThrowingLlm(private val message: String) : Llm {
        override val label = "on-device"
        override suspend fun step(
            messages: List<Llm.Message>,
            tools: List<Llm.ToolSpec>,
        ): Llm.LlmResponse = throw IllegalStateException(message)
    }

    @Test
    fun `an engine error is reported verbatim, not translated into a guess`() = runTest {
        val sink = FakeSink()
        val result = kernel(sink, emptyList())
            .run("t1", "q", ThrowingLlm("GenieX said: Input prompt too long"), null)

        assertFalse(result.ok)
        assertTrue(
            "the engine's words must survive to the chat bubble: ${result.answer}",
            result.answer.contains("Input prompt too long"),
        )
        assertFalse(
            "no invented cause: ${result.answer}",
            result.answer.contains("task is too large"),
        )
        assertTrue(result.answer.contains("iteration 1"))
    }

    /** Screenshot field failure: 25 tools, "continue", prompt too long on iteration 1. */
    private class PromptTooLongLlm : Llm {
        override val label = "OmniCoder-9B (NPU, offline)"
        var calls = 0
            private set
        override suspend fun step(
            messages: List<Llm.Message>,
            tools: List<Llm.ToolSpec>,
        ): Llm.LlmResponse {
            calls++
            throw IllegalStateException("GenieX said: LLM generate failed: Input prompt too long")
        }
    }

    @Test
    fun `a phone prompt-too-long failure says plainly what to do instead of LLM error`() = runTest {
        val sink = FakeSink()
        val tools = (0 until 25).map { FakeTool("tool_$it") }
        val llm = PromptTooLongLlm()

        val result = kernel(sink, tools).run("t-continue", "continue", llm, null)

        assertFalse(result.ok)
        assertTrue(
            "the phone model must be named plainly: ${result.answer}",
            result.answer.contains("phone model cannot fit", ignoreCase = true),
        )
        assertTrue("it must say what to do: ${result.answer}", result.answer.contains("What to do"))
        assertTrue(
            "the engine's own words survive: ${result.answer}",
            result.answer.contains("Input prompt too long"),
        )
        assertTrue("iteration 1 is named: ${result.answer}", result.answer.contains("iteration 1"))
        assertFalse(
            "not the old raw LLM error bubble: ${result.answer}",
            result.answer.startsWith("LLM error"),
        )
        assertEquals("prompt_too_large", result.error)
        assertEquals("prompt-too-long must not burn three identical retries", 1, llm.calls)
        assertTrue(
            "the plain failure is logged",
            sink.episodes.any { it.first == "prompt_too_large" },
        )
    }

    @Test
    fun `answer with inline citation is not flagged uncited`() = runTest {
        val sink = FakeSink()
        // Night session 2026-11-08: the citation gate changed this test's
        // premise. The old version cited [cite:web:...] with ZERO tool
        // activity and expected a proof chip — that was exactly the
        // forged-citation exploit. Now the cite must be backed: the web
        // tool's output really contains the URL.
        val tool = FakeTool("web_search", ToolResult(true, "top result: https://x.fr", 1))
        val llm = FakeLlm(listOf(
            toolUse("web_search", """{"x":"q"}"""),
            Llm.LlmResponse.Text("Paris [cite:web:https://x.fr] is in France.", done = true),
        ))
        val result = kernel(sink, listOf(tool)).run("t1", "q", llm, null)

        assertTrue(result.ok)
        assertFalse(result.answer.startsWith("[uncited]"))
        assertEquals(1, result.citations.size)
        assertEquals("web", result.citations[0].type)
        assertTrue(result.answer.contains("[1]"))
    }

    // ------------- night session 2026-11-08: the citation gate -------------

    @Test
    fun `unbacked inline citation is stripped to uncited and logged as forged`() = runTest {
        val sink = FakeSink()
        // Real memory ids are UUIDs — memory_recall prints "[id=<first 8
        // chars>]". M-4's evidence gate requires >= 4 chars, so the toy id
        // "42" of the pre-fix version would now (correctly) be unbackable.
        val tool = FakeTool("memory_recall", ToolResult(true, "[id=f81d4fae] topic: porch light", 1))
        val llm = FakeLlm(listOf(
            toolUse("memory_recall", """{"x":"porch"}"""),
            Llm.LlmResponse.Text("Porch light [cite:memory:f81d4fae], and Mars [cite:memory:deadbeef] too.", done = true),
        ))
        val result = kernel(sink, listOf(tool)).run("t1", "q", llm, null)

        assertTrue(result.ok)
        assertEquals("only the backed cite survives", 1, result.citations.size)
        assertEquals("f81d4fae", result.citations[0].ref)
        assertTrue("backed cite is numbered", result.answer.contains("[1]"))
        assertTrue("forged cite becomes the honesty marker",
            result.answer.contains("Mars [uncited]"))
        assertFalse("one valid cite means the answer is not uncited-flagged",
            result.answer.startsWith("[uncited]"))
        assertTrue("the forgery is in the verifiable log",
            sink.episodes.any { it.first == "citation_forged" && it.second.contains("memory:deadbeef") })
    }

    @Test
    fun `answer whose only citation is forged gets the uncited flag`() = runTest {
        val sink = FakeSink()
        val llm = FakeLlm(listOf(Llm.LlmResponse.Text(
            "Trust me [cite:memory:does-not-exist].", done = true)))
        val result = kernel(sink, emptyList()).run("t1", "q", llm, null)

        assertTrue(result.ok)
        assertTrue("no real evidence → the flag is back",
            result.answer.startsWith("[uncited]"))
        assertTrue(result.citations.isEmpty())
        assertTrue(sink.episodes.any { it.first == "citation_forged" })
    }

    @Test
    fun `exec citation is backed by a real exec round-trip`() = runTest {
        val sink = FakeSink()
        val tool = FakeTool("shell", ToolResult(true, "ok", 1))
        val llm = FakeLlm(listOf(
            toolUse("shell", """{"x":"ls"}"""),
            // The tool-call id lives in message metadata, not output text —
            // the gate backs exec cites on the round-trip itself.
            Llm.LlmResponse.Text("Ran it [cite:exec:call-1].", done = true),
        ))
        val result = kernel(sink, listOf(tool)).run("t1", "q", llm, null)

        assertEquals(1, result.citations.size)
        assertFalse(result.answer.startsWith("[uncited]"))
        assertTrue(sink.episodes.none { it.first == "citation_forged" })
    }

    /** A-125: the positive exec case existed; an exec cite with no round-trip is a forgery. */
    @Test
    fun `an exec citation with no exec round-trip is forged`() = runTest {
        val sink = FakeSink()
        val llm = FakeLlm(listOf(Llm.LlmResponse.Text(
            "It ran [cite:exec:call-1].", done = true)))
        val result = kernel(sink, emptyList()).run("t1", "q", llm, null)

        assertTrue(result.citations.isEmpty())
        assertTrue("no exec evidence → the flag is back", result.answer.startsWith("[uncited]"))
        assertTrue("the forge must be logged",
            sink.episodes.any { it.first == "citation_forged" && it.second.contains("exec:call-1") })
    }

    @Test
    fun `failed tool output is not citation evidence`() = runTest {
        val sink = FakeSink()
        // A read that FAILED names the file in its error — that must not
        // make the file citable (citing a file you never read is the
        // hallucination the gate exists for).
        val tool = FakeTool("file_read", ToolResult(false, "", 1, error = "No such file: notes.txt"))
        val llm = FakeLlm(listOf(
            toolUse("file_read", """{"x":"notes.txt"}"""),
            Llm.LlmResponse.Text("The notes [cite:file:notes.txt] say hi.", done = true),
        ))
        val result = kernel(sink, listOf(tool)).run("t1", "q", llm, null)

        assertTrue(result.citations.isEmpty())
        assertTrue(result.answer.startsWith("[uncited]"))
        assertTrue(sink.episodes.any { it.first == "citation_forged" })
    }

    @Test
    fun `tool call executes the tool and feeds the real result back`() = runTest {
        val sink = FakeSink()
        val executed = mutableListOf<String>()
        val tool = FakeTool("memory_write", onRun = { executed.add(it.toString()) })
        val llm = FakeLlm(listOf(
            toolUse("memory_write", """{"x":"v"}"""),
            Llm.LlmResponse.Text("Stored it. [cite:memory:abc]", done = true),
        ))
        val result = kernel(sink, listOf(tool)).run("t1", "q", llm, null)

        assertEquals(1, executed.size)
        assertEquals(1, sink.toolCalls.size)
        assertEquals("memory_write", sink.toolCalls[0].toolName)
        assertEquals("did memory_write", sink.toolCalls[0].outputJson)
        // The second LLM call must contain the REAL tool output in a tool message.
        val toolMsg = llm.steps[1].last()
        assertEquals("tool", toolMsg.role)
        assertTrue(toolMsg.content.contains("did memory_write"))
        assertTrue(result.ok)
        assertEquals(1, result.toolCalls)
    }

    @Test
    fun `tool citation suppresses the uncited flag`() = runTest {
        val sink = FakeSink()
        val tool = FakeTool("web_fetch", ToolResult(true, "page text", 1, citation = Citation("web", "https://x", "web")))
        val llm = FakeLlm(listOf(
            toolUse("web_fetch", """{"x":"u"}"""),
            Llm.LlmResponse.Text("Based on the page, yes.", done = true),
        ))
        val result = kernel(sink, listOf(tool)).run("t1", "q", llm, null)

        assertFalse(result.answer.startsWith("[uncited]"))
        assertEquals(1, result.citations.size)
    }

    @Test
    fun `unknown tool produces an honest error message to the llm`() = runTest {
        val sink = FakeSink()
        val llm = FakeLlm(listOf(
            toolUse("does_not_exist"),
            Llm.LlmResponse.Text("That tool doesn't exist, so I can't.", done = true),
        ))
        val result = kernel(sink, emptyList()).run("t1", "q", llm, null)

        val toolMsg = llm.steps[1].last()
        assertTrue(toolMsg.content.contains("Unknown tool"))
        assertEquals(0, sink.toolCalls.size)
        assertTrue(result.ok)
    }

    @Test
    fun `invalid arguments are rejected by the validator before dispatch`() = runTest {
        val sink = FakeSink()
        var ran = false
        val tool = FakeTool("memory_write", onRun = { ran = true })
        val llm = FakeLlm(listOf(
            toolUse("memory_write", """{"wrong":1}"""),   // missing required "x"
            Llm.LlmResponse.Text("ok", done = true),
        ))
        kernel(sink, listOf(tool)).run("t1", "q", llm, null)

        assertFalse("tool must NOT run with invalid args", ran)
        val toolMsg = llm.steps[1].last()
        assertTrue(toolMsg.content.contains("missing required argument 'x'"))
    }

    @Test
    fun `tool exception is caught and reported honestly`() = runTest {
        val sink = FakeSink()
        val tool = object : Tool {
            override val name = "boom"
            override val description = "always throws"
            override fun schema() = JsonObject().apply { addProperty("type", "object") }
            override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult =
                throw IllegalStateException("kaboom")
        }
        val llm = FakeLlm(listOf(
            toolUse("boom"),
            Llm.LlmResponse.Text("It failed with kaboom.", done = true),
        ))
        val result = kernel(sink, listOf(tool)).run("t1", "q", llm, null)

        val toolMsg = llm.steps[1].last()
        assertTrue(toolMsg.content.contains("kaboom"))
        assertEquals(1, sink.toolCalls.size)
        assertEquals("kaboom", sink.toolCalls[0].errorMessage)
    }

    @Test
    fun `per-tool rate limit is enforced with an honest message`() = runTest {
        val sink = FakeSink()
        val tool = FakeTool("ping", maxCallsPerTask = 2)
        // Args must satisfy FakeTool's schema (required "x") — otherwise the
        // validator (correctly) rejects the calls and nothing executes.
        val args = """{"x":"v"}"""
        val llm = FakeLlm(listOf(
            toolUse("ping", args), toolUse("ping", args), toolUse("ping", args), toolUse("ping", args),
            Llm.LlmResponse.Text("done", done = true),
        ))
        kernel(sink, listOf(tool)).run("t1", "q", llm, null)

        assertEquals("only 2 of 4 calls may execute", 2, sink.toolCalls.size)
        val thirdMsg = llm.steps[3].last()
        assertTrue(thirdMsg.content.contains("Rate limit"))
    }

    @Test
    fun `tool exceeding its wall-clock timeout gets a timeout error`() = runTest {
        val sink = FakeSink()
        val tool = object : Tool {
            override val name = "slow"
            override val description = "sleeps"
            override val timeoutMs: Long get() = 100L
            override fun schema() = JsonObject().apply { addProperty("type", "object") }
            override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult {
                kotlinx.coroutines.delay(5_000)
                return ToolResult(true, "never", 0)
            }
        }
        val llm = FakeLlm(listOf(
            toolUse("slow"),
            Llm.LlmResponse.Text("it timed out", done = true),
        ))
        kernel(sink, listOf(tool)).run("t1", "q", llm, null)

        assertEquals(1, sink.toolCalls.size)
        assertNotNull(sink.toolCalls[0].errorMessage)
        assertTrue(sink.toolCalls[0].errorMessage!!.contains("timed out"))
    }

    @Test
    fun `long outputs are persisted to a file with a preview in the db`() = runTest {
        val sink = FakeSink()
        val big = "z".repeat(5_000)
        val tool = FakeTool("file_read", ToolResult(true, big, 1))
        val llm = FakeLlm(listOf(
            toolUse("file_read", """{"x":"f"}"""),
            Llm.LlmResponse.Text("read it", done = true),
        ))
        val k = CognitiveKernel(sink, listOf(tool), tmp.newFolder("full"))
        k.run("t-long", "q", llm, null)

        assertEquals(1, sink.toolCalls.size)
        val call = sink.toolCalls[0]
        assertEquals(2000, call.outputJson.length)
        assertNotNull(call.outputFilePath)
        val file = File(call.outputFilePath!!)
        assertTrue(file.exists())
        assertEquals(5_000, file.readText().length)
        // The first call in a task is call 1, not call 2 (finding 32).
        assertEquals(
            "filename must number the first call 1: ${file.name}",
            "1",
            file.name.removeSuffix(".txt").split("_")[1],
        )
    }

    /**
     * N-M2 (VRA-2026-1103): two calls to the SAME tool within one assistant
     * turn (parallel tool calls) must persist to two DISTINCT files — the old
     * `<iteration>_<tool>.txt` name let the second call overwrite the first
     * while both DB rows pointed at the same file.
     */
    @Test
    fun `parallel calls to the same tool persist distinct output files`() = runTest {
        val sink = FakeSink()
        val bigA = "A".repeat(5_000)
        val bigB = "B".repeat(5_000)
        val scripted = object : Llm {
            override val label = "scripted"
            private var i = 0
            override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>): Llm.LlmResponse {
                return when (i++) {
                    0 -> Llm.LlmResponse.ToolUse(
                        listOf(
                            Llm.ToolCall("c1", "file_read", """{"x":"a"}"""),
                            Llm.ToolCall("c2", "file_read", """{"x":"b"}"""),
                        ), reasoning = "both")
                    else -> Llm.LlmResponse.Text("done", done = true)
                }
            }
        }
        // Returns output A for the first invocation, B for the second.
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val countingTool = object : Tool {
            override val name = "file_read"
            override val description = "counting"
            override fun schema() = JsonObject().apply {
                addProperty("type", "object")
                add("properties", JsonObject().apply {
                    add("x", JsonObject().apply { addProperty("type", "string") })
                })
                add("required", com.google.gson.JsonArray().apply { add("x") })
            }
            override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult {
                return if (calls.getAndIncrement() == 0) ToolResult(true, bigA, 1)
                else ToolResult(true, bigB, 1)
            }
        }
        val k = CognitiveKernel(sink, listOf(countingTool), tmp.newFolder("parallel"))
        k.run("t-parallel", "q", scripted, null)

        assertEquals(2, sink.toolCalls.size)
        val paths = sink.toolCalls.mapNotNull { it.outputFilePath }
        assertEquals("both long outputs must be persisted", 2, paths.size)
        assertNotEquals("the two calls must NOT share one file", paths[0], paths[1])
        val contents = paths.map { File(it).readText() }
        assertTrue("first file holds call A output", contents.any { it.startsWith("A") })
        assertTrue("second file holds call B output", contents.any { it.startsWith("B") })
    }

    @Test
    fun `confirm bridge is passed through to tools`() = runTest {
        val sink = FakeSink()
        var confirmSeen: (suspend (String) -> Boolean)? = null
        val tool = object : Tool {
            override val name = "ask"
            override val description = "asks"
            override fun schema() = JsonObject().apply { addProperty("type", "object") }
            override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult {
                confirmSeen = ctx.confirm
                return if (ctx.confirm?.invoke("do it?") == true) ToolResult(true, "approved", 1)
                else ToolResult(false, "", 1, error = "denied")
            }
        }
        val llm = FakeLlm(listOf(toolUse("ask"), Llm.LlmResponse.Text("done", true)))
        val result = kernel(sink, listOf(tool)).run("t1", "q", llm, null, confirm = { true })

        assertNotNull("confirm must reach the tool", confirmSeen)
        assertTrue(result.ok)
    }

    @Test
    fun `llm failure breaks the loop with an error result`() = runTest {
        val sink = FakeSink()
        val llm = object : Llm {
            override val label = "failing"
            override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>) =
                throw RuntimeException("network down")
        }
        val result = kernel(sink, emptyList()).run("t1", "q", llm, null)

        assertFalse(result.ok)
        assertEquals("network down", result.error)
    }

    @Test
    fun `system prompt contains the untrusted-data rule and tool list`() = runTest {
        val sink = FakeSink()
        val llm = FakeLlm(listOf(Llm.LlmResponse.Text("ok", true)))
        kernel(sink, listOf(FakeTool("alpha"))).run("t1", "q", llm, null)

        val systemMsg = llm.steps[0].first()
        assertEquals("system", systemMsg.role)
        assertTrue(systemMsg.content.contains("UNTRUSTED DATA"))
        // Names only: the engine renders the schemas, and repeating the
        // descriptions here cost the local prompt the room it needed to answer
        // (see `the real 24-tool roster leaves room to answer on the 8192 window`).
        assertTrue(systemMsg.content.contains("Tools (schemas supplied with this request): alpha"))
        assertTrue(systemMsg.content.contains("confirmation"))
        // v0.6.13: the act-don't-advise rule is part of the standing prompt.
        assertTrue(systemMsg.content.contains("code block is NOT doing it"))
        // v0.6.14: raw tool output/JSON must never be pasted into the
        // user-facing answer (field finding: the model quoted
        // {"ok":true,"output":"No memories matched..."} verbatim in chat).
        assertTrue(systemMsg.content.contains("Never paste raw tool"))
        assertTrue(systemMsg.content.contains("plain English"))
        // v0.6.19: the anti-lecture rule and the package-manager fact
        // (field finding #8). R-1 (review 2026-11-14): the guest is Debian, so the
        // prompt must name apt-get and must not tell the model to run apk — the
        // package manager Alpine had and Debian does not.
        assertTrue(systemMsg.content.contains("Never answer an action request with a lecture"))
        assertTrue(systemMsg.content.contains("apt-get install -y <name>"))
        assertFalse("the prompt still tells the model to use apk", systemMsg.content.contains("apk add"))
        // v0.7.3: the never-guess rule — the standing principle, pinned.
        assertTrue(systemMsg.content.contains("NEVER guess"))
        assertTrue(systemMsg.content.contains("file_list before file_read"))
        assertTrue(systemMsg.content.contains("\"should work\" claims are failures"))
    }

    // ------------------------------------------------ nudge (v0.6.13):
    // local coder models sometimes PROPOSE commands in a code block instead
    // of CALLING the tool. The kernel must correct that ONCE, and only when
    // nothing has been executed yet.

    @Test
    fun `bash-block answer with no tool call gets one nudge then the tool call runs`() = runTest {
        val sink = FakeSink()
        val executed = mutableListOf<String>()
        val tool = FakeTool("shell", onRun = { executed.add(it.toString()) })
        val llm = FakeLlm(listOf(
            // The exact failure from the user's screenshot: advice + ```bash,
            // no tool call.
            Llm.LlmResponse.Text(
                "You can run:\n```bash\npkg update && pkg upgrade\npkg install git\n```",
                done = true,
            ),
            // After the nudge the model does the right thing.
            toolUse("shell", """{"x":"pkg update"}"""),
            Llm.LlmResponse.Text("Installed. [cite:exec:shell]", done = true),
        ))
        val result = kernel(sink, listOf(tool)).run("t1", "install packages", llm, null)

        assertTrue(result.ok)
        assertEquals(1, result.toolCalls)
        assertEquals(1, executed.size)
        // The nudge episode is logged for the verifiable record.
        assertTrue(sink.episodes.any { it.first == "nudge" && it.second == "code-block-without-tool-call" })
        // The corrective message was actually sent to the model.
        assertEquals(3, llm.steps.size)
        val lastStep = llm.steps.last()
        assertTrue(lastStep.any { it.role == "user" && it.content.contains("no tool call") })
        // The final answer is cited (a tool really ran).
        assertFalse(result.answer.startsWith("[uncited]"))
    }

    @Test
    fun `a second code-block answer is nudged again, not delivered as final`() = runTest {
        val sink = FakeSink()
        val block = Llm.LlmResponse.Text("```bash\npkg update\n```", done = true)
        val llm = FakeLlm(listOf(block, block, block, block))
        val result = kernel(sink, emptyList()).run("t1", "q", llm, null)

        // More than one nudge: the kernel does not give up after the first.
        assertTrue(CognitiveKernel.MAX_NUDGES > 1)
        assertEquals(CognitiveKernel.MAX_NUDGES, sink.episodes.count { it.first == "nudge" })
        assertEquals(CognitiveKernel.MAX_NUDGES + 1, llm.steps.size)
        assertTrue(result.ok)
        assertTrue(result.answer.startsWith("[uncited]"))
    }

    @Test
    fun `no nudge when a tool already ran — code in the final summary is legitimate`() = runTest {
        val sink = FakeSink()
        val tool = FakeTool("shell")
        val llm = FakeLlm(listOf(
            toolUse("shell", """{"x":"ls"}"""),
            // Final answer after the tool ran, quoting what it did.
            Llm.LlmResponse.Text("Ran it. For reference: ```bash\nls\n```", done = true),
        ))
        val result = kernel(sink, listOf(tool)).run("t1", "q", llm, null)

        assertEquals(2, llm.steps.size)
        assertTrue(sink.episodes.none { it.first == "nudge" })
        assertTrue(result.ok)
    }

    @Test
    fun `no nudge for a plain text answer without code blocks`() = runTest {
        val sink = FakeSink()
        val llm = FakeLlm(listOf(Llm.LlmResponse.Text("Just an answer.", done = true)))
        kernel(sink, emptyList()).run("t1", "q", llm, null)

        assertEquals(1, llm.steps.size)
        assertTrue(sink.episodes.none { it.first == "nudge" })
    }

    @Test
    fun `python code block also triggers the nudge`() = runTest {
        val sink = FakeSink()
        val llm = FakeLlm(listOf(
            Llm.LlmResponse.Text("```python\nprint('hi')\n```", done = true),
            Llm.LlmResponse.Text("Final advice, no code.", done = true),
        ))
        val result = kernel(sink, emptyList()).run("t1", "q", llm, null)

        assertEquals(2, llm.steps.size)
        assertEquals(1, sink.episodes.count { it.first == "nudge" })
        assertTrue(result.ok)
    }

    // ================== v0.6.19 lecture blind spot (field finding #8):
    // the verbatim field recording (a user's own words) was answered with an essay
    // about "learning language" — no tool call, no code block. The nudge
    // must catch PROSE non-answers to action requests too.

    @Test
    fun `prose lecture answering an action request gets nudged with the real job then the tool runs`() = runTest {
        val sink = FakeSink()
        val tool = FakeTool("shell")
        val llm = FakeLlm(listOf(
            // The exact field failure: an essay, no tool call, no code block.
            Llm.LlmResponse.Text(
                "Let's begin with learning about language.\n\n" +
                    "### Step 1: Understanding Syntax\n" +
                    "Syntax refers to the rules that govern the structure of sentences " +
                    "in a language. Example: \"The cat eats fish.\"", done = true),
            // After the nudge the model does the right thing.
            toolUse("shell", """{"x":"apt-get install -y git"}"""),
            Llm.LlmResponse.Text("Installed git. [cite:exec:shell]", done = true),
        ))
        val result = kernel(sink, listOf(tool)).run(
            "t1", "termux works install the tools you need", llm, null)

        // The corrective message was sent (3 LLM calls, not 1).
        assertEquals(3, llm.steps.size)
        val lastStep = llm.steps.last()
        assertTrue(lastStep.any { it.role == "user" && it.content.contains("no tool call") })
        // The nudge names the REAL job, not a canned package-manager example.
        assertTrue(
            "the nudge must name the real job",
            lastStep.any {
                it.role == "user" && it.content.contains("termux works install the tools you need")
            },
        )
        assertFalse(
            "the nudge must not hard-code an apt-get example",
            lastStep.any { it.role == "user" && it.content.contains("apt-get install -y git") },
        )
        assertFalse("the nudge names apk, which Debian does not have",
            lastStep.any { it.role == "user" && it.content.contains("apk add") })
        // The lecture nudge is logged under its own name.
        assertTrue(sink.episodes.any {
            it.first == "nudge" && it.second == "action-request-without-tool-call" })
        // The tool actually ran and the answer is cited.
        assertEquals(1, result.toolCalls)
        assertFalse(result.answer.startsWith("[uncited]"))
    }

    @Test
    fun `a second lecture is nudged again, and the job stops honestly as not done after the nudge limit`() = runTest {
        val sink = FakeSink()
        val llm = FakeLlm(List(4) { i ->
            Llm.LlmResponse.Text("Step ${i + 1}: Understanding Syntax. The cat eats fish.", done = true)
        })
        val result = kernel(sink, emptyList()).run("t1", "install the tools", llm, null)

        assertEquals(CognitiveKernel.MAX_NUDGES, sink.episodes.count { it.first == "nudge" })
        assertEquals(CognitiveKernel.MAX_NUDGES + 1, llm.steps.size)
        assertFalse("a text-only reply must not be delivered as a finished job", result.ok)
        assertEquals("not_done", result.error)
        assertTrue(result.answer.contains("install the tools"))
    }

    @Test
    fun `questions ending in a question mark never get the lecture nudge`() = runTest {
        val sink = FakeSink()
        val llm = FakeLlm(listOf(Llm.LlmResponse.Text("Alpine ships python3 as a package.", done = true)))
        kernel(sink, emptyList()).run("t1", "how do I install python in termux?", llm, null)

        assertEquals(1, llm.steps.size)
        assertTrue(sink.episodes.none { it.first == "nudge" })
    }

    @Test
    fun `action-request heuristic matches the field transcript and rejects chat`() {
        // The exact message from the field recording.
        assertTrue(CognitiveKernel.looksLikeActionRequest("termux works install the tools you need."))
        assertTrue(CognitiveKernel.looksLikeActionRequest("run ls for me"))
        assertTrue(CognitiveKernel.looksLikeActionRequest("please set up the workspace"))
        // Questions are information requests, not action orders.
        assertFalse(CognitiveKernel.looksLikeActionRequest("how do I install python?"))
        assertFalse(CognitiveKernel.looksLikeActionRequest("what is your name?"))
        assertFalse(CognitiveKernel.looksLikeActionRequest("tell me about termux"))
        // Word boundaries: "install" must not fire inside "installation".
        assertFalse(CognitiveKernel.looksLikeActionRequest("I love your installation of android"))
    }

    @Test
    fun `context sections appended after the new message are not judged as the user's words`() {
        // Real-screen 0.9.52 fault: the composed prompt appends the knowledge
        // web and project sections AFTER [New message]. "No project folder is
        // open" contains "open", so plain chat became an action request and
        // the kernel nudged 3 times instead of showing the model's answer.
        val base = ConversationPrompt.build(
            "Hello Vorv",
            emptyList(),
            localEngine = false,
        )
        val withContext = base +
            "\n\n[Knowledge web — associative memory, auto-learned; NOT a linear history]\n" +
            "You have exactly one operator (this device's owner); their name is not yet learned.\n" +
            "- 12345678 | fact | greeting: Hello means hello" +
            "\n\n## Project\nNo project folder is open. Until the owner picks one, you cannot " +
            "read their code — say so instead of guessing what it contains."

        assertFalse(
            "context after [New message] must not make plain chat look like an order",
            CognitiveKernel.looksLikeActionRequest(withContext),
        )

        val actionWithContext = ConversationPrompt.build(
            "run ls for me",
            emptyList(),
            localEngine = false,
        ) + "\n\n## Project\nNo project folder is open. Say so instead of guessing."
        assertTrue(
            "a real order is still an order when context follows it",
            CognitiveKernel.looksLikeActionRequest(actionWithContext),
        )
    }

    @Test
    fun `a composed prompt is judged by its new message, not its history`() {
        val statementAfterHistory = ConversationPrompt.build(
            "the app runs slowly",
            listOf(ConversationPrompt.Turn("user", "install the tools you need")),
            localEngine = false,
        )
        assertFalse(
            "a verb in the history block must not turn a statement into an order",
            CognitiveKernel.looksLikeActionRequest(statementAfterHistory),
        )

        val requestAfterHistory = ConversationPrompt.build(
            "install git",
            listOf(ConversationPrompt.Turn("user", "the app runs slowly")),
            localEngine = false,
        )
        assertTrue(
            "the new message is still an order",
            CognitiveKernel.looksLikeActionRequest(requestAfterHistory),
        )
    }

    @Test
    fun `L1 - statements about a subject are never action requests`() {
        // The code-review examples: ordinary statements that mention action
        // verbs. The old anywhere-match nudged them into "call the tool NOW".
        assertFalse(CognitiveKernel.looksLikeActionRequest("the app runs slowly"))
        assertFalse(CognitiveKernel.looksLikeActionRequest("it won't update"))
        assertFalse(CognitiveKernel.looksLikeActionRequest("the phone gets hot when I run the camera"))
        assertFalse(CognitiveKernel.looksLikeActionRequest("my build pipeline fails on deploy"))
        // 0.9.54 real-screen: a plain sentence ending in a noun that looks
        // like a verb ("server fix") was classified as an action order.
        assertFalse(CognitiveKernel.looksLikeActionRequest("plain sanity after server fix"))
    }

    @Test
    fun `L1 - imperative position and lead-ins still fire`() {
        assertTrue(CognitiveKernel.looksLikeActionRequest("update the dependencies"))
        assertTrue(CognitiveKernel.looksLikeActionRequest("please install git"))
        assertTrue(CognitiveKernel.looksLikeActionRequest("vorv, delete the temp files"))
        assertTrue(CognitiveKernel.looksLikeActionRequest("i want you to clean the workspace"))
        // "you" is deliberately NOT a subject-statement opener: addressing
        // the agent IS a request.
        assertTrue(CognitiveKernel.looksLikeActionRequest("you should install git"))
        // No subject opener + verb mid-sentence = the field shape, still fires.
        assertTrue(CognitiveKernel.looksLikeActionRequest("termux works install the tools you need."))
    }

    // -------------------------------------- M2: honest truncation marker

    @Test
    fun `finish_reason length answer is delivered with an honest truncation marker`() = runTest {
        val sink = FakeSink()
        // done=false == the engine ran out of tokens (finish_reason=length).
        val llm = FakeLlm(listOf(Llm.LlmResponse.Text("The capital of France is Par", done = false)))
        val result = kernel(sink, emptyList()).run("t1", "what is the capital of france", llm, null)

        assertTrue("task completes (degraded, not dead)", result.ok)
        assertTrue(
            "answer must carry the truncation marker",
            result.answer.contains("truncated by the model's token limit"),
        )
        assertTrue(
            "episode log records the truncation",
            sink.episodes.any { it.first == "task_completed" && it.third.contains("\"truncated\":true") },
        )
    }

    @Test
    fun `complete answer carries no truncation marker`() = runTest {
        val sink = FakeSink()
        val llm = FakeLlm(listOf(Llm.LlmResponse.Text("The capital of France is Paris.", done = true)))
        val result = kernel(sink, emptyList()).run("t1", "what is the capital of france", llm, null)

        assertTrue(result.ok)
        assertFalse(
            "done=true must not be marked truncated",
            result.answer.contains("truncated"),
        )
    }

    // -------------------------------------- M14: budget charged on dispatch

    @Test
    fun `invalid calls do not consume the per-tool rate budget`() = runTest {
        val ran = mutableListOf<String>()
        val tool = FakeTool(
            name = "needs_x",
            maxCallsPerTask = 2,
            onRun = { ran.add("ran") },
        ) // schema REQUIRES string "x"
        val bad = toolUse("needs_x", "{}")            // missing required x
        val good = toolUse("needs_x", """{"x":"1"}""")
        val llm = FakeLlm(listOf(bad, bad, good, Llm.LlmResponse.Text("done", done = true)))
        val sink = FakeSink()

        val result = kernel(sink, listOf(tool)).run("t1", "do it", llm, null)

        // Pre-M14: the two invalid attempts charged the budget (max 2), so
        // the VALID third call was rate-limited and the tool never ran.
        assertEquals("the valid call must dispatch despite two prior invalid ones", 1, ran.size)
        assertTrue(result.ok)
    }

    // ========================= v0.6.16 retry-loop backstop (field finding #4)

    /** A tool with a programmable per-call result — fail N times, then pass. */
    private class ScriptedTool(
        override val name: String,
        private val results: List<ToolResult>,
    ) : Tool {
        override val description = "scripted $name"
        private var i = 0
        override fun schema() = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("x", JsonObject().apply { addProperty("type", "string") })
            })
            add("required", com.google.gson.JsonArray().apply { add("x") })
        }
        override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult =
            results[i++ % results.size]
    }

    private fun wallResult() = ToolResult(false, "", 1, error = "the wall: manual setup needed")

    @Test
    fun `three consecutive failures inject one corrective - three more after it force-finalize`() = runTest {
        val sink = FakeSink()
        // The model ignores the corrective and keeps calling the dead tool —
        // the recording's exact behavior, minus the 30s-per-retry cost (the
        // shell circuit breaker makes retries instant in production).
        val llm = FakeLlm(listOf(
            toolUse("shell", """{"x":"a"}"""),
            toolUse("shell", """{"x":"b"}"""),
            toolUse("shell", """{"x":"c"}"""),
            toolUse("shell", """{"x":"d"}"""),
            toolUse("shell", """{"x":"e"}"""),
            toolUse("shell", """{"x":"f"}"""),
            Llm.LlmResponse.Text("never reached", done = true),
        ))
        val tool = ScriptedTool("shell", List(6) { wallResult() })
        val result = kernel(sink, listOf(tool)).run("t1", "q", llm, null)

        // Six LLM calls: a,b,c fail (streak 3 → corrective, counters reset);
        // d,e,f fail (streak 3 again, corrective already used → force-final).
        assertEquals(6, llm.steps.size)
        // The first call AFTER the corrective must see the order in history.
        val fourthStepMessages = llm.steps[3]
        assertTrue(
            "the corrective must be in the 4th step's history",
            fourthStepMessages.any { m -> m.role == "user" && m.content.contains("STOP calling shell") },
        )
        assertEquals("retry_corrective episode logged once", 1, sink.episodes.count { it.first == "retry_corrective" })

        // The 6th failure (after the corrective) force-finalizes.
        assertFalse(result.ok)
        assertEquals("retry_loop", result.error)
        assertTrue("answer names the tool and the honest last error",
            result.answer.contains("shell") && result.answer.contains("the wall"))
    }

    @Test
    fun `a success in between resets the consecutive-failure counter`() = runTest {
        val sink = FakeSink()
        val llm = FakeLlm(listOf(
            toolUse("shell", """{"x":"1"}"""),
            toolUse("shell", """{"x":"2"}"""),
            toolUse("shell", """{"x":"3"}"""),
            toolUse("shell", """{"x":"4"}"""),
            toolUse("shell", """{"x":"5"}"""),
            Llm.LlmResponse.Text("done", done = true),
        ))
        // fail, fail, SUCCESS (resets), fail, fail — never 3 in a row.
        val tool = ScriptedTool("shell", listOf(
            wallResult(), wallResult(),
            ToolResult(true, "ok", 1),
            wallResult(), wallResult(),
        ))
        val result = kernel(sink, listOf(tool)).run("t1", "q", llm, null)

        assertEquals("all 5 calls + final answer", 6, llm.steps.size)
        assertTrue("no corrective — no 3-in-a-row streak", sink.episodes.none { it.first == "retry_corrective" })
        assertTrue(result.ok)
    }

    // ========================= A-54: a cut result is labelled as cut

    @Test
    fun `a truncated tool result names its full length and path`() = runTest {
        val sink = FakeSink()
        val full = "x".repeat(5_000)
        val llm = FakeLlm(listOf(toolUse("big", """{"x":"1"}"""), Llm.LlmResponse.Text("done", done = true)))
        val kernel = CognitiveKernel(
            sink, listOf(FakeTool("big", ToolResult(true, full, 1))), tmp.newFolder("cut"),
        )

        val result = kernel.run("t-cut", "q", llm, null)
        assertTrue(result.ok)
        val toolMessage = llm.steps.last().last { it.role == "tool" }
        val json = com.google.gson.JsonParser.parseString(toolMessage.content).asJsonObject

        assertTrue(json.get("output_truncated").asBoolean)
        assertEquals(full.length, json.get("output_chars").asInt)
        assertTrue(json.get("output").asString.length <= 2_000)
        val path = File(json.get("output_path").asString)
        assertTrue("the full output is on disk", path.isFile)
        assertEquals(full, path.readText())
    }

    // ========================= v0.6.16 stop-button cancellation propagation

    /** A tool that suspends forever — the user presses STOP mid-tool. */
    private class StuckTool : Tool {
        override val name = "stuck"
        override val description = "never returns"
        override fun schema() = JsonObject().apply { addProperty("type", "object") }
        override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult {
            delay(Long.MAX_VALUE)
            return ToolResult(true, "late", 1)
        }
    }

    /** Streams one delta, then hangs — the user presses STOP mid-reply. */
    private class SlowStreamingLlm : Llm {
        override val label = "slow-stream"
        val deltas = mutableListOf<String>()
        override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>): Llm.LlmResponse {
            error("streaming path expected")
        }
        override suspend fun stepStreaming(
            messages: List<Llm.Message>,
            tools: List<Llm.ToolSpec>,
            onDelta: suspend (String) -> Unit,
        ): Llm.LlmResponse {
            deltas.add("slow token 1 ")
            onDelta("slow token 1 ")
            delay(Long.MAX_VALUE)
            error("unreachable")
        }
    }

    @Test
    fun `user stop during a streaming reply propagates and logs task_stopped`() = runTest {
        val sink = FakeSink()
        val llm = SlowStreamingLlm()
        val kernel = kernel(sink, emptyList())

        var rethrown = false
        val job = launch {
            try {
                kernel.run("t-stream-stop", "Count slowly then STOP", llm, null)
            } catch (e: kotlinx.coroutines.CancellationException) {
                rethrown = true
            }
        }
        runCurrent()
        job.cancel()
        joinAll(job)

        assertEquals(listOf("slow token 1 "), llm.deltas)
        assertTrue("STOP during a stream must propagate", rethrown)
        assertTrue("stopped stream task is logged",
            sink.episodes.any { it.first == "task_stopped" && it.second.contains("cancelled by user") })
    }

    @Test
    fun `user stop propagates out of the kernel instead of being swallowed`() = runTest {
        val sink = FakeSink()
        val llm = FakeLlm(listOf(toolUse("stuck", """{"x":"1"}""")))
        val kernel = kernel(sink, listOf(StuckTool()))

        var rethrown = false
        val job = launch {
            try {
                kernel.run("t1", "q", llm, null)
            } catch (e: kotlinx.coroutines.CancellationException) {
                rethrown = true // the ONLY acceptable outcome
            }
        }
        runCurrent()          // advance to the tool's suspension point
        job.cancel()          // the user presses STOP
        joinAll(job)          // wait for the cancellation to settle

        assertTrue("cancellation must PROPAGATE — a swallowed stop is the v0.6.15 bug", rethrown)
        assertTrue("stopped task is logged",
            sink.episodes.any { it.first == "task_stopped" && it.second.contains("cancelled by user") })
    }

    // ------------------------------------------- R3: pairing-safe compaction
    //
    // compactHistoryIfNeeded is internal on purpose: these tests pin the
    // window boundary directly, without a scripted LLM.

    private fun bigMsg(role: String, id: Int) =
        Llm.Message(role, "payload $id ".repeat(120)) // ~1 KB each

    /** R3 tests drive the kernel instance — compactHistoryIfNeeded is an
     *  internal instance function, not a companion member. */
    private fun compactor(): CognitiveKernel = kernel(FakeSink(), emptyList())

    @Test
    fun `compaction window never opens on a tool result`() {
        val call = Llm.ToolCall("c1", "file_read", "{\"path\":\"a\"}")
        val messages = mutableListOf(
            Llm.Message("system", "SYS"),
            Llm.Message("user", "THE-TASK"),
        )
        // Tuned so the NAIVE boundary (size - COMPACT_KEEP_RECENT) lands
        // exactly ON the tool result: the pair is followed by exactly
        // COMPACT_KEEP_RECENT-1 = 5 messages.
        repeat(20) { messages.add(bigMsg("assistant", it)) }
        messages.add(Llm.Message("assistant", "calling", listOf(call)))
        messages.add(Llm.Message("tool", "RESULT-BODY", toolCallId = "c1"))
        repeat(4) { messages.add(bigMsg("user", 100 + it)) }
        messages.add(Llm.Message("assistant", "THE-FINAL"))

        // Sanity: without the pairing fix the window opened on the tool msg.
        assertEquals(
            "test tuning: naive boundary must land on the tool result",
            "tool", messages[messages.size - CognitiveKernel.COMPACT_KEEP_RECENT].role,
        )

        compactor().compactHistoryIfNeeded(messages, 1_000)

        // The first kept message (index 3, after [system, task, digest]) must
        // NOT be a tool result — templates reject orphans (root cause RC-3).
        assertNotEquals("kept window must not start on an orphaned tool result", "tool", messages[3].role)
        assertTrue("digest must be present", messages[2].content.contains("digest"))
        assertTrue("recent turns survive", messages.size >= 4)
        assertTrue("the final answer survives",
            messages.any { it.role == "assistant" && it.content == "THE-FINAL" })
    }

    @Test
    fun `kept tool result still has its calling assistant adjacent`() {
        val call = Llm.ToolCall("c9", "shell", "{\"cmd\":\"ls\"}")
        val messages = mutableListOf(
            Llm.Message("system", "SYS"),
            Llm.Message("user", "THE-TASK"),
        )
        repeat(20) { messages.add(bigMsg("assistant", it)) }
        messages.add(Llm.Message("assistant", "calling", listOf(call)))
        messages.add(Llm.Message("tool", "RESULT-BODY", toolCallId = "c9"))
        // Again tuned: 5 messages after the pair put the tool result at the
        // naive boundary — the pre-R3 window kept it WITHOUT its caller.
        repeat(4) { messages.add(bigMsg("user", 100 + it)) }
        messages.add(Llm.Message("assistant", "final answer"))

        assertEquals(
            "test tuning: naive boundary must land on the tool result",
            "tool", messages[messages.size - CognitiveKernel.COMPACT_KEEP_RECENT].role,
        )

        compactor().compactHistoryIfNeeded(messages, 1_000)

        // Whatever the window, a kept tool result must be immediately
        // preceded by the assistant that called it.
        messages.forEachIndexed { i, m ->
            if (m.role == "tool") {
                assertTrue("tool result cannot be the first kept message", i >= 3)
                val prev = messages[i - 1]
                assertTrue(
                    "tool result (toolCallId=${m.toolCallId}) must follow its caller, got ${prev.role}",
                    prev.role == "assistant" && prev.toolCalls.any { it.id == m.toolCallId },
                )
            }
        }
        assertTrue("compaction must have folded the bulk", messages.size < 28)
    }

    @Test
    fun `under-budget history is untouched`() {
        val messages = mutableListOf(
            Llm.Message("system", "SYS"),
            Llm.Message("user", "small"),
            Llm.Message("assistant", "answer"),
        )
        compactor().compactHistoryIfNeeded(messages, 1_000_000)
        assertEquals(3, messages.size)
    }

    // -------- night session 2026-11-08, screen recording 20:32 --------
    // "did you see the crash report?" → "I don't have any crash report
    // information" ([uncited]) — no tool could reach the crash artifacts,
    // and the prompt never told the model to check. Two pins below: the
    // crash_logs tool is citable evidence, and rule 13 exists.

    @Test
    fun `crash_logs evidence backs a file citation`() = runTest {
        val sink = FakeSink()
        val reportPath = "crash_logs/crash_2026-11-07_20-31-00-000pid1234.txt"
        val tool = FakeTool("crash_logs", ToolResult(true, "newest: $reportPath (2 KB)", 1))
        val llm = FakeLlm(listOf(
            toolUse("crash_logs", """{"x":"list"}"""),
            Llm.LlmResponse.Text(
                "My last crash report [cite:file:$reportPath] shows what happened.",
                done = true,
            ),
        ))
        val result = kernel(sink, listOf(tool)).run("t1", "q", llm, null)

        assertTrue(result.ok)
        assertFalse(result.answer.startsWith("[uncited]"))
        assertEquals(1, result.citations.size)
        assertEquals("file", result.citations[0].type)
    }

    @Test
    fun `system prompt carries rule 13 - check before claiming absence`() = runTest {
        val sink = FakeSink()
        val llm = FakeLlm(listOf(Llm.LlmResponse.Text("ok", done = true)))
        kernel(sink, emptyList()).run("t1", "q", llm, null)

        val systemPrompt = llm.steps.first().first().content
        assertTrue(systemPrompt.contains("13."))
        assertTrue(systemPrompt.contains("crash_logs"))
        assertTrue(systemPrompt.contains("never ask the user to paste something a tool should provide"))
    }

    /**
     * An engine whose real budget is far below its flat budget, the way the
     * local engine is: promptBudget() is what the kernel must compact to, and
     * it must be asked AFTER prepare() and with the same tools step() gets.
     */
    private class RosterBudgetLlm(
        private val budget: Int,
        private val script: List<Llm.LlmResponse>,
    ) : Llm {
        override val label = "on-device"
        override val contextTokenBudget = 100_000
        val events = mutableListOf<String>()
        val steps = mutableListOf<List<Llm.Message>>()
        var budgetToolCount = -1
        private var i = 0

        override suspend fun prepare() { events.add("prepare") }

        override fun promptBudget(tools: List<Llm.ToolSpec>): Int {
            events.add("budget")
            budgetToolCount = tools.size
            return budget
        }

        override suspend fun step(
            messages: List<Llm.Message>,
            tools: List<Llm.ToolSpec>,
        ): Llm.LlmResponse {
            events.add("step")
            steps.add(messages.toList())
            return script[i++]
        }
    }

    @Test
    fun `run compacts to promptBudget, after prepare, with the tools step will get`() = runTest {
        val sink = FakeSink()
        // 40 000 chars of tool output is 10 000 tokens at the kernel's rule:
        // over the 4000-token budget, nowhere near the 100 000 flat one.
        val huge = "x".repeat(40_000)
        val tool = FakeTool("big", ToolResult(true, huge, 1))
        val llm = RosterBudgetLlm(
            budget = 4_000,
            script = listOf(toolUse("big", "{}"), Llm.LlmResponse.Text("done", done = true)),
        )

        val result = kernel(sink, listOf(tool)).run("t1", "q", llm, null)

        assertTrue(result.ok)
        // prepare() before every budget ask, so the window is real.
        assertEquals(listOf("prepare", "budget", "step", "prepare", "budget", "step"), llm.events)
        // The budget is asked for exactly the roster step() is called with.
        assertEquals(1, llm.budgetToolCount)
        // The second call's history fits the budget it was compacted for.
        val secondTurnChars = llm.steps[1].sumOf { it.content.length }
        assertTrue(
            "second call must fit the 4000-token budget, was ${secondTurnChars / 4} tokens",
            secondTurnChars / 4 <= 4_000,
        )
        // Folding keeps the task and the system prompt.
        assertEquals("system", llm.steps[1].first().role)
    }

    // ------------------------------- the budget includes the tool roster
    //
    // Field report 2026-11-22: "prompt budget 5896 tokens after compaction" and
    // then "the prompt is about 7971 tokens" on an 8192 window. Compaction
    // counted message text only; the local engine also renders the tool schemas
    // into the prompt. The kernel now asks the engine for the budget of THIS
    // call, roster included.

    @Test
    fun `a roster-heavy budget folds the history below it`() {
        val messages = mutableListOf(
            Llm.Message("system", "SYS"),
            Llm.Message("user", "THE-TASK"),
        )
        repeat(40) { messages.add(bigMsg("user", it)) } // ~48 KB, way over budget

        // 4000 tokens = 16 000 chars: reachable once the tail is folded.
        compactor().compactHistoryIfNeeded(messages, 4_000)

        val chars = messages.sumOf { it.content.length }
        assertTrue("the kept prompt must fit the roster-aware budget, was $chars chars", chars <= 16_000)
        assertTrue("the task survives", messages.any { it.content == "THE-TASK" })
        assertTrue("what was folded is still readable as a digest", messages[2].content.contains("digest"))
    }

    @Test
    fun `a budget smaller than the system prompt still folds instead of crashing`() {
        // The real failure mode: the roster alone eats most of the window.
        // Compaction cannot remove the system prompt, so the honest outcome is
        // "as small as it goes", never a crash and never a silently dropped task.
        val messages = mutableListOf(
            Llm.Message("system", "SYS"),
            Llm.Message("user", "THE-TASK"),
        )
        repeat(40) { messages.add(bigMsg("user", it)) }

        compactor().compactHistoryIfNeeded(messages, 400)

        assertTrue("the task is never folded away", messages.any { it.content == "THE-TASK" })
        assertTrue("the system prompt is never folded away", messages.first().content == "SYS")
        assertTrue("the history is folded", messages.size < 40)
        assertTrue("what was folded is still readable", messages[2].content.contains("digest"))
    }

    /**
     * The field numbers of 2026-11-23, pinned as a test.
     *
     * On the phone the kernel reported "prompt budget 1508 tokens for messages
     * with 24 tools rendered" and the engine then measured "about 8034 tokens"
     * on the same 8192-token window: 8034 = 3398 of messages + 4388 of rendered
     * tool schemas + 248 of template. 1508 = 8192 - 2048 reply - 248 template
     * - 4388 roster. So the messages had 1508 tokens to live in while the
     * system prompt alone was ~3400 — the history could never be compacted
     * small enough, and every task, a three-word question included, died at
     * iteration 1 with "there is no room to answer".
     *
     * The system prompt was paying for the whole tool roster twice: once as the
     * schemas the engine renders and once as "Available tools: - name: long
     * description" lines. This test builds the roster at the sizes the phone
     * measured and demands that the fixed part of the prompt leaves the reply
     * its full reserve on the smallest window the app can load (8192).
     */
    @Test
    fun `the real 24-tool roster leaves room to answer on the 8192 window`() = runTest {
        val sink = FakeSink()
        // 24 tools, ~7.5 KB of descriptions and ~9 KB of schema text: the
        // roster the phone measured at 4388 prompt tokens.
        val tools = (0 until 24).map { i ->
            FakeTool(
                "tool_$i",
                description = "Tool $i. ".repeat(42), // ~336 chars, the real average
                schemaPad = 190,
            )
        }
        val llm = FakeLlm(listOf(Llm.LlmResponse.Text("ok", done = true)))
        kernel(sink, tools).run("t1", "what does that mean?", llm, null)

        val specs = tools.map { Llm.ToolSpec(it.name, it.description, it.schema()) }
        val roster = host.vorv.llm.LocalLlm.toolRosterTokens(specs)
        val window = 8_192
        val sent = llm.steps.first()
        val messageTokens = sent.sumOf { it.content.length } / 4

        val budget = host.vorv.llm.LocalLlm.promptBudgetFor(
            window, host.vorv.llm.LocalLlm.MAX_OUTPUT_TOKENS,
            host.vorv.llm.LocalLlm.TEMPLATE_MARGIN, roster,
        )
        assertTrue(
            "the messages must fit the budget they are compacted to: system + task are " +
                "${messageTokens} tokens, budget is $budget",
            messageTokens <= budget,
        )
        assertEquals(
            "the prompt must leave the full reply reserve on the 8192 window: " +
                "messages $messageTokens + roster $roster + template",
            host.vorv.llm.LocalLlm.MAX_OUTPUT_TOKENS,
            host.vorv.llm.LocalLlm.replyTokensFor(
                messageTokens + roster + host.vorv.llm.LocalLlm.TEMPLATE_MARGIN, window,
            ),
        )
        assertFalse(
            "the system prompt must not repeat descriptions the engine already renders",
            sent.first().content.contains("Tool 0. Tool 0."),
        )
        assertTrue(
            "it still names every tool, so a provider that drops the schemas is not blind",
            (0 until 24).all { sent.first().content.contains("tool_$it") },
        )
    }

    /** The error line names the budget that was really used, not the flat one. */
    @Test
    fun `an engine failure reports the roster-aware budget, not the flat context budget`() = runTest {
        val sink = FakeSink()
        val llm = object : Llm {
            override val label = "on-device"
            override val contextTokenBudget = 5_896
            override fun promptBudget(tools: List<Llm.ToolSpec>): Int = 3_821
            override suspend fun step(
                messages: List<Llm.Message>,
                tools: List<Llm.ToolSpec>,
            ): Llm.LlmResponse = throw IllegalStateException("The prompt is about 7971 tokens")
        }
        val result = kernel(sink, listOf(FakeTool("t1"))).run("t1", "q", llm, null)

        assertFalse(result.ok)
        assertTrue(
            "the budget shown must be the one used: ${result.answer}",
            result.answer.contains("3821"),
        )
        assertFalse(
            "the flat 5896 was the number that hid the bug: ${result.answer}",
            result.answer.contains("5896"),
        )
        assertTrue("the engine's words survive", result.answer.contains("7971"))
        assertTrue("the roster is named", result.answer.contains("1 tools rendered"))
    }

    // ------------- review 2026-11-20: truncation is refused, not executed
    // The engine stops at its output ceiling; ToolCallParser recovers the
    // call from incomplete JSON and flags it. Executing it wrote half a file
    // and reported ok = true, so the kernel refuses and asks for pieces.

    private fun truncatedToolUse(name: String, argsJson: String): Llm.LlmResponse.ToolUse =
        Llm.LlmResponse.ToolUse(
            toolCalls = listOf(Llm.ToolCall(id = "call-1", name = name, arguments = argsJson)),
            reasoning = "need $name",
            truncated = true,
        )

    @Test
    fun `truncated tool call is refused and never reaches the tool`() = runTest {
        val sink = FakeSink()
        var ran = false
        val tool = FakeTool("file_write", onRun = { ran = true })
        val llm = FakeLlm(listOf(
            truncatedToolUse("file_write", """{"x":"half a file"}"""),
            Llm.LlmResponse.Text("Wrote it in pieces.", done = true),
        ))
        val result = kernel(sink, listOf(tool)).run("t1", "q", llm, null)

        assertFalse("a truncated call must not overwrite a file", ran)
        assertEquals(0, result.toolCalls)
        val toolReply = llm.steps.last().last { it.role == "tool" }
        assertTrue(toolReply.content.contains("output ceiling"))
        assertTrue("the model is told how to split the work", toolReply.content.contains("append=true"))
        assertTrue("the refusal is traced", sink.episodes.isNotEmpty())
    }

    @Test
    fun `one truncated reply with two calls costs a single retry`() = runTest {
        val sink = FakeSink()
        var ran = 0
        val tool = FakeTool("file_write", onRun = { ran++ })
        val reply = Llm.LlmResponse.ToolUse(
            toolCalls = listOf(
                Llm.ToolCall(id = "call-1", name = "file_write", arguments = """{"x":"a"}"""),
                Llm.ToolCall(id = "call-2", name = "file_write", arguments = """{"x":"b"}"""),
            ),
            reasoning = null,
            truncated = true,
        )
        val llm = FakeLlm(listOf(
            reply,
            reply,
            Llm.LlmResponse.Text("Now I know to write in pieces.", done = true),
        ))
        val result = kernel(sink, listOf(tool)).run("t1", "q", llm, null)

        assertEquals("no truncated call runs", 0, ran)
        assertTrue("two replies are tolerated; the budget counts replies, not calls", result.ok)
    }

    @Test
    fun `repeated truncation ends the task honestly as output_truncated`() = runTest {
        val sink = FakeSink()
        var ran = false
        val tool = FakeTool("file_write", onRun = { ran = true })
        val llm = FakeLlm(listOf(
            truncatedToolUse("file_write", """{"x":"one"}"""),
            truncatedToolUse("file_write", """{"x":"two"}"""),
            truncatedToolUse("file_write", """{"x":"three"}"""),
        ))
        val result = kernel(sink, listOf(tool)).run("t1", "q", llm, null)

        assertFalse(ran)
        assertFalse(result.ok)
        assertEquals("output_truncated", result.error)
        assertTrue(result.answer.contains("output ceiling"))
    }
}
