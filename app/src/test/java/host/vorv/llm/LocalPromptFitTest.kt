package host.vorv.llm

import com.google.gson.JsonObject
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Field screenshots from the Galaxy S25 (2026-12-09):
 *   window 16384, reply allowance 2048, prompt ~7543 tokens, 25 tools,
 *   "GenieX said: LLM generate failed: Input prompt too long".
 *
 * 7543 + 2048 = 9591 fits 16384, so the arithmetic was never the whole story.
 * The on-device engine must shorten tool descriptions, keep only the tools
 * that fit, trim old history and cap the reply to the room left, so a
 * "continue" never dies on iteration 1.
 */
class LocalPromptFitTest {

    private fun tool(name: String, descChars: Int, schemaChars: Int) = Llm.ToolSpec(
        name = name,
        description = buildString {
            while (length < descChars) append("Does $name safely and reports the result. ")
        }.take(descChars),
        parameters = JsonObject().apply {
            addProperty("type", "object")
            addProperty("pad", "x".repeat(schemaChars))
        },
    )

    private val twentyFiveTools = (0 until 25).map { tool("tool_$it", 250, 420) }

    private fun messageTokens(messages: List<Llm.Message>): Int {
        val chars = messages.sumOf { m ->
            m.content.length + m.toolCalls.sumOf { it.arguments.length + it.name.length }
        }
        return kotlin.math.ceil(chars / LocalLlm.CHARS_PER_TOKEN).toInt()
    }

    @Test
    fun `the screenshot numbers fit - 7543 prompt tokens with 25 tools on a 16384 window`() {
        val roster = LocalLlm.toolRosterTokens(twentyFiveTools)
        assertTrue("fixture roster must be substantial: $roster", roster > 3_000)
        val wantedMessageTokens = 7_543 - roster - LocalLlm.TEMPLATE_MARGIN
        assertTrue("fixture must leave positive message room: $wantedMessageTokens", wantedMessageTokens > 500)
        val system = "S".repeat(4_000) // 1000 tokens
        val user = "U".repeat(4 * (wantedMessageTokens - 1_000))
        val messages = listOf(Llm.Message("system", system), Llm.Message("user", user))
        assertEquals(
            7_543,
            messageTokens(messages) + roster + LocalLlm.TEMPLATE_MARGIN,
        )

        val fit = LocalLlm.planCall(16_384, messages, twentyFiveTools)

        assertNotNull("7543 prompt tokens + 2048 reply traffic must not fail on 16384", fit)
        fit!!
        assertEquals("the full reply reserve is kept when there is room", 2_048, fit.replyTokens)
        assertTrue(
            "fitted call must fit: ${fit.promptTokens} + ${fit.replyTokens} + safety",
            fit.promptTokens + fit.replyTokens + LocalLlm.PROMPT_SAFETY <= 16_384,
        )
        assertEquals("all 25 tools went in", 25, twentyFiveTools.size)
        assertTrue("only the tools that fit are kept", fit.tools.size in 1 until 25)
        assertTrue("some tools were dropped", fit.toolsDropped > 0)
        assertTrue(
            "every kept description is shortened",
            fit.tools.all { it.description.length <= LocalLlm.MAX_TOOL_DESCRIPTION_CHARS + 1 },
        )
    }

    @Test
    fun `an oversized prompt is trimmed to fit instead of failing`() {
        val old = (0 until 30).map { Llm.Message("user", "old turn $it ".repeat(300)) }
        val messages = buildList {
            add(Llm.Message("system", "S".repeat(4_000)))
            add(Llm.Message("user", "continue"))
            addAll(old)
            add(Llm.Message("user", "continue"))
        }
        assertTrue(messageTokens(messages) > 16_384)

        val fit = LocalLlm.planCall(16_384, messages, twentyFiveTools)

        assertNotNull("an oversized history must be fitted, not refused", fit)
        fit!!
        assertTrue("old history must be dropped", fit.messagesTrimmed > 0)
        assertEquals("the system prompt survives", "system", fit.messages.first().role)
        assertTrue("the user's continue survives", fit.messages.any { it.content == "continue" })
        assertTrue(
            "fitted prompt + reply must fit the window",
            fit.promptTokens + fit.replyTokens + LocalLlm.PROMPT_SAFETY <= 16_384,
        )
        assertTrue("reply keeps at least the minimum", fit.replyTokens >= LocalLlm.MIN_OUTPUT_TOKENS)
    }

    @Test
    fun `the reply allowance is capped to the room left`() {
        // 14200 message tokens + 248 template = 14448 prompt tokens.
        // Room = 16384 - 14448 - 64 = 1872, below the 2048 ceiling.
        val messages = listOf(
            Llm.Message("system", "S"),
            Llm.Message("user", "x".repeat(4 * 14_200 - 1)),
        )
        val fit = LocalLlm.planCall(16_384, messages, emptyList())

        assertNotNull(fit)
        fit!!
        assertEquals(1_872, fit.replyTokens)
        assertEquals(16_384, fit.promptTokens + fit.replyTokens + LocalLlm.PROMPT_SAFETY)
    }

    @Test
    fun `a prompt larger than the window is trimmed down to the minimum reply room`() {
        val messages = listOf(
            Llm.Message("system", "S".repeat(4_000)),
            Llm.Message("user", "x".repeat(4 * 18_000)),
        )

        val fit = LocalLlm.planCall(16_384, messages, twentyFiveTools)

        assertNotNull(fit)
        fit!!
        assertTrue(
            "prompt must leave at least the minimum reply: ${fit.promptTokens}",
            fit.promptTokens + LocalLlm.MIN_OUTPUT_TOKENS + LocalLlm.PROMPT_SAFETY <= 16_384,
        )
        assertTrue(fit.replyTokens >= LocalLlm.MIN_OUTPUT_TOKENS)
        assertTrue("the oversized user message is trimmed", fit.messages.last().content.length < 4 * 18_000)
    }

    @Test
    fun `a system prompt that cannot fit even with the minimum reply returns null`() {
        val messages = listOf(
            Llm.Message("system", "S".repeat(4 * 17_000)),
            Llm.Message("user", "continue"),
        )
        assertNull(LocalLlm.planCall(16_384, messages, emptyList()))
    }

    @Test
    fun `the engine is reset unless the new prompt extends the cached one`() {
        assertTrue("first call needs a reset", LocalLlm.needsEngineReset("", "", "first prompt"))
        assertFalse(
            "an extended prompt keeps the cached prefix",
            LocalLlm.needsEngineReset("PROMPT-1", "answer-1", "PROMPT-1answer-1PROMPT-2"),
        )
        assertTrue(
            "a different prompt must reset stale KV/recurrent state",
            LocalLlm.needsEngineReset("PROMPT-1", "answer-1", "PROMPT-2"),
        )
        assertTrue(
            "a changed prefix must reset stale KV/recurrent state",
            LocalLlm.needsEngineReset("PROMPT-1", "answer-1", "PROMPT-1different"),
        )
    }

    @Test
    fun `prompt-too-long is recognised from the engine's own words`() {
        assertTrue(
            IllegalStateException("GenieX said: LLM generate failed: Input prompt too long")
                .isPromptTooLargeError(),
        )
        assertTrue(PromptTooLargeException("phone model cannot fit").isPromptTooLargeError())
        assertTrue(
            IllegalStateException("The prompt is about 17000 tokens and this model's window is 4096, " +
                "so there is no room to answer (needs at least 256).").isPromptTooLargeError(),
        )
        assertFalse(IllegalStateException("LLM HTTP 529: busy").isPromptTooLargeError())
        assertFalse(IllegalStateException("the engine produced no text").isPromptTooLargeError())
    }

    @Test
    fun `the phone prompt-too-long error says plainly what to do`() {
        val message = LocalLlm.tooBigMessage(
            window = 16_384,
            promptTokens = 7_543,
            replyTokens = 2_048,
            toolsKept = 12,
            toolsDropped = 13,
            engineSaid = "LLM generate failed: Input prompt too long",
        )
        assertTrue(message.contains("phone model cannot fit", ignoreCase = true))
        assertTrue(message.contains("Input prompt too long"))
        assertTrue(message.contains("What to do"))
        assertTrue(message.contains("16384") || message.contains("16,384"))
    }

    @Test
    fun `a local prompt-too-long failure can be rescued by the online provider`() = runTest {
        val local = object : Llm {
            override val label = "OmniCoder-9B (NPU, offline)"
            override suspend fun step(
                messages: List<Llm.Message>,
                tools: List<Llm.ToolSpec>,
            ): Llm.LlmResponse = throw IllegalStateException(
                "GenieX said: LLM generate failed: Input prompt too long",
            )
        }
        val online = object : Llm {
            override val label = "nvidia model (cloud)"
            var calls = 0
            override suspend fun step(
                messages: List<Llm.Message>,
                tools: List<Llm.ToolSpec>,
            ): Llm.LlmResponse {
                calls++
                return Llm.LlmResponse.Text("online answer", done = true)
            }
        }

        val rescued = ModelRepository.rescueWithOnline(local, online)
        val response = rescued.step(
            listOf(Llm.Message("system", "SYS"), Llm.Message("user", "continue")),
            twentyFiveTools,
        )

        assertEquals("online answer", (response as Llm.LlmResponse.Text).content)
        assertEquals(1, online.calls)
        assertTrue(rescued is FallbackLlm)
        assertEquals("nvidia model (cloud)", (rescued as FallbackLlm).lastEngineUsed)
        assertEquals("no online provider leaves the local engine alone", local, ModelRepository.rescueWithOnline(local, null))
    }
}
