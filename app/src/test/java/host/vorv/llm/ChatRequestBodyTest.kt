package host.vorv.llm

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 0.9.91: one place builds the chat request body, and it says the right thing
 * about the tool conversation.
 *
 * Three claims:
 *
 *  1. the plain body — a request that carries no tool schemas — must still
 *     carry the tool CALLS and their RESULTS, because the work of earlier
 *     rounds has to survive the trip to the next provider;
 *  2. the STRIPPED body — the retry a provider asked for after it refused
 *     the tool schemas — must carry neither, because a provider that cannot
 *     take a tool call cannot be shown one;
 *  3. the streaming body and the plain body must agree about everything
 *     except the `stream` flag, or the same task behaves differently
 *     depending on how the answer is fetched.
 */
class ChatRequestBodyTest {

    private val conversation = listOf(
        Llm.Message("system", "You are Vorv."),
        Llm.Message("user", "read the readme"),
        Llm.Message(
            "assistant",
            "",
            toolCalls = listOf(Llm.ToolCall("call-1", "file_read", """{"path":"README.md"}""")),
        ),
        Llm.Message("tool", "the readme says hello", toolCallId = "call-1"),
    )

    private val tool = Llm.ToolSpec(
        name = "file_read",
        description = "read a file",
        parameters = JsonObject().apply { addProperty("type", "object") },
    )

    private fun body(withTools: Boolean, strip: Boolean, stream: Boolean = false): JsonObject =
        JsonParser.parseString(
            ChatRequestBody.build(
                model = "m",
                messages = conversation,
                tools = listOf(tool),
                replyTokens = 512,
                withTools = withTools,
                stream = stream,
                stripToolConversation = strip,
            ),
        ).asJsonObject

    private fun roles(obj: JsonObject): List<String> =
        obj.getAsJsonArray("messages").map { it.asJsonObject.get("role").asString }

    /**
     * Claim 1: the plain body keeps the tool conversation.
     *
     * The old body builder (and the first version of this one) dropped the
     * tool calls and the tool results whenever the schemas were left out. A
     * provider asked to continue the work then saw a conversation with the
     * work missing, and the task restarted from nothing.
     */
    @Test
    fun `the plain body keeps the tool conversation`() {
        val obj = body(withTools = false, strip = false)

        assertTrue("the tool call must survive", obj.toString().contains("call-1"))
        assertTrue("the tool result must survive", obj.toString().contains("the readme says hello"))
        assertEquals(
            "every turn must survive",
            listOf("system", "user", "assistant", "tool"),
            roles(obj),
        )
        assertFalse("no tool schemas are sent", obj.has("tools"))
    }

    /**
     * Claim 2: the stripped body drops both sides of the tool conversation.
     *
     * A provider that refused the tool schemas cannot be shown a tool call
     * either. The assistant turn must not become empty either, or the
     * provider answers with an error instead of the plain reply.
     */
    @Test
    fun `the stripped body drops the tool conversation`() {
        val obj = body(withTools = false, strip = true)

        assertFalse("the tool call must be gone", obj.toString().contains("call-1"))
        assertFalse("the tool result must be gone", obj.toString().contains("the readme says hello"))
        assertEquals(
            "only the ordinary turns survive",
            listOf("system", "user", "assistant"),
            roles(obj),
        )
        val assistant = obj.getAsJsonArray("messages")[2].asJsonObject
        assertFalse(
            "the assistant turn must not be empty: $assistant",
            assistant.get("content").asString.isBlank(),
        )
    }

    /** Claim 2: with the tool schemas, the tool conversation stays whole. */
    @Test
    fun `the tool body keeps everything`() {
        val obj = body(withTools = true, strip = false)

        assertTrue("the schemas are sent", obj.has("tools"))
        assertTrue("the tool call must survive", obj.toString().contains("call-1"))
        assertTrue("the tool result must survive", obj.toString().contains("the readme says hello"))
    }

    /**
     * Claim 3: the streaming body and the plain body agree about everything
     * but the `stream` flag.
     */
    @Test
    fun `the streaming body differs from the plain body only in the stream flag`() {
        val plain = body(withTools = true, strip = false, stream = false)
        val streamed = body(withTools = true, strip = false, stream = true)

        assertTrue("the plain body is not a stream", !plain.has("stream"))
        assertTrue("the streamed body is a stream", streamed.get("stream").asBoolean)
        assertEquals(
            "the messages must be identical",
            plain.get("messages").toString(),
            streamed.get("messages").toString(),
        )
        assertEquals(
            "the schemas must be identical",
            plain.get("tools").toString(),
            streamed.get("tools").toString(),
        )
    }
}
