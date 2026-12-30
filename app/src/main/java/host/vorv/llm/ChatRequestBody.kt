package host.vorv.llm

import com.google.gson.JsonArray
import com.google.gson.JsonObject

/**
 * One place where the [OI]-compatible chat request body is built.
 *
 * Before this file the plain path and the streaming path each carried their
 * own copy of the builder, and they had drifted. The plain-chat fallback —
 * the body Vorv sends when a provider refuses the tool SCHEMAS with HTTP 400
 * — only left out the `tools` field. It kept:
 *
 *  - the assistant message's `tool_calls`, and
 *  - the `role: "tool"` messages that answer them.
 *
 * That body is not legal for a plain chat request: a provider that receives
 * an assistant message carrying tool calls but no tool schema — or tool
 * results for calls it was never shown — answers with an error or with a
 * confused reply. The [OI] chat reference is explicit that a tool message
 * belongs to a tool call:
 * https://platform.openai.com/docs/api-reference/chat/create
 * (the `tool` message schema requires `tool_call_id`, and the assistant
 * message carries `tool_calls`).
 *
 * So the no-tools body drops BOTH sides of the tool conversation: the
 * tool results and the tool calls that asked for them. What is left is an
 * ordinary conversation.
 *
 * That dropping is only for the FALLBACK — the retry a provider asked for
 * when it refused the tool SCHEMAS with HTTP 400. It is NOT what happens when
 * the caller simply offered no tools this round: the conversation may still
 * carry the tool calls and tool results of EARLIER rounds, and dropping them
 * would throw the work away. A provider asked to continue such a
 * conversation must see it whole — the tool call, and the result that
 * answered it — or the task restarts from nothing.
 */
internal object ChatRequestBody {

    /** What an assistant turn says when its tool calls were removed. */
    private const val STRIPPED_CALL_TEXT = "(tool call removed)"

    /**
     * Builds one request body.
     *
     * [withTools] false asks the provider a plain chat question: no tool
     * schemas.
     *
     * [stripToolConversation] true also removes the tool calls and the tool
     * results from the conversation. It is set ONLY for the fallback retry
     * after a provider refused the tool schemas — a provider that cannot
     * take a tool call cannot be shown one either.
     */
    fun build(
        model: String,
        messages: List<Llm.Message>,
        tools: List<Llm.ToolSpec>,
        replyTokens: Int,
        withTools: Boolean,
        stream: Boolean = false,
        toolKwargs: JsonObject? = null,
        stripToolConversation: Boolean = false,
    ): String = JsonObject().apply {
        addProperty("model", model)
        addProperty("temperature", 0.4)
        addProperty("max_tokens", replyTokens)
        if (stream) addProperty("stream", true)
        add("messages", JsonArray().apply {
            messages.forEach { m ->
                if (stripToolConversation && m.role == "tool") return@forEach
                add(messageJson(m, keepToolCalls = !stripToolConversation))
            }
        })
        if (withTools && tools.isNotEmpty()) {
            add("tools", JsonArray().apply {
                tools.forEach { spec ->
                    add(JsonObject().apply {
                        addProperty("type", "function")
                        add("function", JsonObject().apply {
                            addProperty("name", spec.name)
                            addProperty("description", spec.description)
                            add("parameters", spec.parameters)
                        })
                    })
                }
            })
            toolKwargs?.let { add("chat_template_kwargs", it) }
        }
    }.toString()

    /** One message as the provider expects it. */
    private fun messageJson(m: Llm.Message, keepToolCalls: Boolean): JsonObject = JsonObject().apply {
        addProperty("role", m.role)
        addProperty("content", m.content)
        if (keepToolCalls && m.toolCalls.isNotEmpty()) {
            add("tool_calls", JsonArray().apply {
                m.toolCalls.forEach { tc ->
                    add(JsonObject().apply {
                        addProperty("id", tc.id)
                        addProperty("type", "function")
                        add("function", JsonObject().apply {
                            addProperty("name", tc.name)
                            addProperty("arguments", tc.arguments)
                        })
                    })
                }
            })
        } else if (!keepToolCalls && m.toolCalls.isNotEmpty()) {
            // The calls are gone, so the turn must not be empty: a provider
            // that is asked for an assistant message with no content at all
            // may answer with an error instead of the plain reply we want.
            if (m.content.isBlank()) addProperty("content", STRIPPED_CALL_TEXT)
        }
        if (keepToolCalls) m.toolCallId?.let { addProperty("tool_call_id", it) }
    }
}
