package host.vorv.llm

import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a request really costs.
 *
 * The old accounting counted the MESSAGES and nothing else, so an app that
 * rendered 27 tool schemas into every request believed it had its whole
 * window for the conversation. The phone showed the result: "the prompt
 * budget was 100000 tokens with 27 tools rendered" — a budget that had never
 * counted the 27 tools.
 */
class PromptBudgetTest {

    private fun spec(name: String, description: String = "does a thing") = Llm.ToolSpec(
        name = name,
        description = description,
        parameters = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("path", JsonObject().apply { addProperty("type", "string") })
            })
        },
    )

    @Test
    fun `no tools cost nothing`() {
        assertEquals(0, PromptBudget.toolTokens(emptyList()))
    }

    @Test
    fun `the tools of a request are charged against the budget`() {
        val one = PromptBudget.toolTokens(listOf(spec("file_read")))
        val many = PromptBudget.toolTokens(
            (1..27).map { spec("tool_$it", "tool number $it does a thing with a path") },
        )

        assertTrue("one tool must cost something: $one", one > 0)
        assertTrue("27 tools must cost far more than one: $one vs $many", many > one * 10)
    }

    @Test
    fun `the message text is charged at four characters per token`() {
        val messages = listOf(Llm.Message("user", "x".repeat(400)))

        assertEquals(100, PromptBudget.messageTokens(messages))
    }

    @Test
    fun `the arguments of a tool call are charged too`() {
        val plain = listOf(Llm.Message("assistant", "hi"))
        val withCall = listOf(
            Llm.Message("assistant", "hi", toolCalls = listOf(Llm.ToolCall("c1", "file_read", "y".repeat(400)))),
        )

        assertTrue(
            "the arguments travel as text: ${PromptBudget.messageTokens(plain)} vs " +
                "${PromptBudget.messageTokens(withCall)}",
            PromptBudget.messageTokens(withCall) > PromptBudget.messageTokens(plain),
        )
    }
}
