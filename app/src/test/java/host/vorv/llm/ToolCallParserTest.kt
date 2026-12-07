package host.vorv.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Table-driven tests for the local-LLM tool-call parser (audit H-6 + M-1,
 * code-review H1/H1b 2026-11).
 */
class ToolCallParserTest {

    /** The realistic tool roster handed to the parser (H1b known-tool gate). */
    private val knownTools = setOf(
        "file_read", "file_write", "file_list", "js_exec", "memory_write",
        "shell", "web_search", "web_fetch", "notify",
    )

    private fun parse(text: String): Llm.LlmResponse =
        ToolCallParser.parse(text, knownTools)

    private fun parseName(res: Llm.LlmResponse): String? =
        (res as? Llm.LlmResponse.ToolUse)?.toolCalls?.firstOrNull()?.name

    private fun parseArgs(res: Llm.LlmResponse): String? =
        (res as? Llm.LlmResponse.ToolUse)?.toolCalls?.firstOrNull()?.arguments

    private fun parseText(res: Llm.LlmResponse): String? =
        (res as? Llm.LlmResponse.Text)?.content

    // ------------------------------------- Qwen3-Coder XML (field 2026-11-23)
    //
    // The owner's screenshot: OmniCoder-9B answered a question with
    //   <tool_call>
    //   <function=crash_logs>
    //   <parameter=action>
    //   list
    //   </parameter>
    //   </function>
    //   </tool_call>
    // and chat showed that markup verbatim under "[uncited] — no tool
    // evidence": the call was never executed, so asking again produced the
    // same call again, on the phone and in the cloud.

    private val xmlCall = """
        <tool_call>
        <function=crash_logs>
        <parameter=action>
        list
        </parameter>
        </function>
        </tool_call>
    """.trimIndent()

    @Test fun `parses the qwen xml tool call the phone actually emits`() {
        val r = parse(xmlCall)
        assertEquals("crash_logs", parseName(r))
        assertEquals("""{"action":"list"}""", parseArgs(r))
    }

    @Test fun `an xml call inside prose is still a call, not an answer`() {
        val r = parse("Let me look at the crash reports.\n$xmlCall")
        assertEquals("crash_logs", parseName(r))
    }

    @Test fun `two xml calls in one reply are both kept`() {
        val r = parse(
            "<tool_call><function=file_list><parameter=path>/sdcard</parameter></function></tool_call>" +
                "<tool_call><function=memory_write><parameter=text>done</parameter></function></tool_call>",
        )
        val calls = (r as? Llm.LlmResponse.ToolUse)?.toolCalls ?: emptyList()
        assertEquals(listOf("file_list", "memory_write"), calls.map { it.name })
    }

    @Test fun `an xml parameter keeps its type`() {
        val r = parse("<tool_call><function=shell><parameter=max_tokens>10</parameter></function></tool_call>")
        assertEquals("""{"max_tokens":10}""", parseArgs(r))
    }

    @Test fun `a truncated xml call still parses`() {
        val r = parse("<tool_call>\n<function=crash_logs>\n<parameter=action>\nlist")
        assertEquals("crash_logs", parseName(r))
        assertEquals("""{"action":"list"}""", parseArgs(r))
    }

    // Qwen's own chat template puts the value on its own lines and says a
    // value "can span multiple lines": keep the text, drop only the padding.
    @Test fun `an xml parameter keeps a multi-line value`() {
        val r = parse(
            "<tool_call>\n<function=memory_write>\n<parameter=content>\nline one\nline two\n</parameter>\n</function>\n</tool_call>",
        )
        assertEquals("""{"content":"line one\nline two"}""", parseArgs(r))
    }

    @Test fun `an xml parameter that is json keeps its shape`() {
        val r = parse(
            "<tool_call><function=js_exec><parameter=args>{\"n\":2,\"deep\":[1,2]}</parameter></function></tool_call>",
        )
        assertEquals("""{"args":{"n":2,"deep":[1,2]}}""", parseArgs(r))
    }

    // Qwen recommends Hermes-style calls for its chat models: the JSON object
    // sits inside the <tool_call> tags instead of <function=...> tags.
    @Test fun `a hermes call inside tool_call tags is a call`() {
        val r = parse(
            "<tool_call>\n{\"name\": \"crash_logs\", \"arguments\": {\"action\": \"list\"}}\n</tool_call>",
        )
        assertEquals("crash_logs", parseName(r))
        assertEquals("""{"action":"list"}""", parseArgs(r))
    }

    @Test fun `two hermes calls in two tag pairs are both kept`() {
        val r = parse(
            "<tool_call>{\"name\":\"file_list\",\"arguments\":{}}</tool_call>\n" +
                "<tool_call>{\"name\":\"memory_write\",\"arguments\":{\"text\":\"ok\"}}</tool_call>",
        )
        val calls = (r as? Llm.LlmResponse.ToolUse)?.toolCalls ?: emptyList()
        assertEquals(listOf("file_list", "memory_write"), calls.map { it.name })
    }

    // A reply cut off after the second value has neither closer: each value
    // must still stop at the next <parameter=, not swallow the rest.
    @Test fun `a truncated two-parameter call keeps both values apart`() {
        val r = parse("<tool_call>\n<function=crash_logs>\n<parameter=action>\nlist\n<parameter=limit>\n20")
        assertEquals("""{"action":"list","limit":20}""", parseArgs(r))
    }

    @Test fun `a value stops at the function's closing tag`() {
        val r = parse(
            "<tool_call><function=memory_write><parameter=text>ok</parameter></function></tool_call>",
        )
        assertEquals("""{"text":"ok"}""", parseArgs(r))
    }

    @Test fun `prose without markup is still an answer`() {
        val r = parse("The crash log is empty, so nothing crashed.")
        assertEquals("The crash log is empty, so nothing crashed.", parseText(r))
    }

    // ---------------------------------------------------- well-formed <tool>

    @Test fun `parses well-formed openai tool call`() {
        val r = parse("""<tool>{"name":"file_read","arguments":{"path":"a.txt"}}</tool>""")
        assertEquals("file_read", parseName(r))
        assertTrue(parseArgs(r)!!.contains("a.txt"))
    }

    @Test fun `parses tool call with whitespace`() {
        val r = parse("  <tool>  {\"name\":\"js_exec\",\"arguments\":{\"code\":\"1+1\"}}  </tool>  ")
        assertEquals("js_exec", parseName(r))
    }

    @Test fun `tool call with multiline json arguments`() {
        val r = parse(
            "<tool>{\n  \"name\": \"memory_write\",\n  \"arguments\": {\n    \"topic\": \"t\",\n    \"content\": \"c\"\n  }\n}</tool>"
        )
        assertEquals("memory_write", parseName(r))
    }

    @Test fun `tool call with missing arguments key defaults to empty object`() {
        val r = parse("""<tool>{"name":"file_list"}</tool>""")
        assertEquals("file_list", parseName(r))
        assertEquals("{}", parseArgs(r))
    }

    // ---------------------------------------------------- truncated <tool>

    @Test fun `repairs truncated tool call missing closing tag and braces`() {
        val r = parse("""<tool>{"name":"file_write","arguments":{"path":"out.txt","content":"hello""")
        assertEquals("file_write", parseName(r))
        assertTrue(parseArgs(r)!!.contains("out.txt"))
        assertTrue(parseArgs(r)!!.contains("hello"))
    }

    @Test fun `repairs truncation inside a string value`() {
        val r = parse("""<tool>{"name":"file_write","arguments":{"path":"o.txt","content":"line1\nline2""")
        assertEquals("file_write", parseName(r))
    }

    @Test fun `truncated garbage after tool tag falls back to text`() {
        val r = parse("""<tool>this is not json at all""")
        assertTrue(r is Llm.LlmResponse.Text)
    }

    // ---------------------------------------------------- plain protocol

    @Test fun `parses plain TOOL_CALL newline ARGS format`() {
        val r = parse("TOOL_CALL: memory_write\nARGS: {\"topic\":\"t\",\"content\":\"c\"}")
        assertEquals("memory_write", parseName(r))
    }

    @Test fun `parses plain TOOL_CALL colon ARGS format`() {
        val r = parse("TOOL_CALL: js_exec ARGS: {\"code\":\"1\"}")
        assertEquals("js_exec", parseName(r))
    }

    @Test fun `plain format with invalid json args produces error payload not crash`() {
        val r = parse("TOOL_CALL: js_exec ARGS: {not json")
        assertEquals("js_exec", parseName(r))
        assertTrue(parseArgs(r)!!.contains("error"))
    }

    @Test fun `plain format with truncated args (no closing brace) is still a tool call`() {
        val r = parse("TOOL_CALL: file_write ARGS: {\"path\":\"out.txt\",\"content\":\"hel")
        assertEquals("file_write", parseName(r))
        assertTrue(parseArgs(r)!!.contains("error"))
    }

    // ------------------------------- review 2026-11-20: truncation flag
    // A repaired call is reported as truncated, because its arguments are
    // incomplete — the kernel refuses to execute it (a half-written
    // file_write used to land on disk and report ok = true).

    @Test fun `repaired tool call is flagged truncated`() {
        val r = parse("""<tool>{"name":"file_write","arguments":{"path":"out.txt","content":"hello""")
        assertTrue("a brace-balanced call must be marked truncated", (r as Llm.LlmResponse.ToolUse).truncated)
    }

    @Test fun `well-formed tool call is not flagged truncated`() {
        val r = parse("""<tool>{"name":"file_write","arguments":{"path":"a.txt","content":"ok"}}</tool>""")
        assertEquals(false, (r as Llm.LlmResponse.ToolUse).truncated)
    }

    @Test fun `complete JSON without a closing tag is not flagged truncated`() {
        // Omitting </tool> is a formatting slip, not truncation: the arguments
        // are whole, so the call must run instead of costing a retry.
        val r = parse("""<tool>{"name":"file_write","arguments":{"path":"a.txt","content":"ok"}}""")
        val tu = r as Llm.LlmResponse.ToolUse
        assertEquals("file_write", tu.toolCalls.first().name)
        assertEquals(false, tu.truncated)
    }

    @Test fun `truncated fenced json is flagged truncated`() {
        val r = parse("```json\n{\"name\":\"file_write\",\"arguments\":{\"path\":\"a.txt\",\"content\":\"cut")
        val tu = r as Llm.LlmResponse.ToolUse
        assertEquals("file_write", tu.toolCalls.first().name)
        assertTrue(tu.truncated)
    }

    @Test fun `truncated plain ARGS is flagged truncated`() {
        val r = parse("TOOL_CALL: file_write ARGS: {\"path\":\"out.txt\",\"content\":\"hel")
        assertTrue((r as Llm.LlmResponse.ToolUse).truncated)
    }

    // ---------------------------------------------------- answers

    // A-176: a marker with no body is an empty answer, not the literal marker.
    @Test fun `an ANSWER marker with no body is empty, not the marker`() {
        val r = parse("ANSWER:")
        assertEquals("", (r as Llm.LlmResponse.Text).content)
    }

    @Test fun `parses ANSWER prefix`() {
        val r = parse("ANSWER: The file has 42 lines.")
        assertEquals("The file has 42 lines.", parseText(r))
    }

    @Test fun `raw text without markers is a final answer`() {
        val r = parse("The capital of France is Paris.")
        assertEquals("The capital of France is Paris.", parseText(r))
    }

    @Test fun `empty text returns empty answer`() {
        val r = parse("   ")
        assertEquals("", parseText(r))
    }

    @Test fun `text before tool tag does not prevent tool parsing`() {
        val r = parse("Let me check that.\n<tool>{\"name\":\"file_read\",\"arguments\":{\"path\":\"x\"}}</tool>")
        assertEquals("file_read", parseName(r))
    }

    // ---------------------------------------------------- repairJson unit

    @Test fun `repairJson closes braces and string`() {
        assertEquals("""{"a":"b"}""", ToolCallParser.repairJson("""{"a":"b""""))
    }

    @Test fun `repairJson closes nested structures`() {
        assertEquals("""{"a":{"b":1}}""", ToolCallParser.repairJson("""{"a":{"b":1"""))
    }

    @Test fun `repairJson strips trailing comma`() {
        assertEquals("""{"a":1}""", ToolCallParser.repairJson("""{"a":1,"""))
    }

    @Test fun `repairJson returns null for non-object`() {
        assertEquals(null, ToolCallParser.repairJson("just text"))
    }

    @Test fun `repairJson handles escaped quote in string`() {
        assertEquals("""{"a":"b\"c"}""", ToolCallParser.repairJson("""{"a":"b\"c""""))
    }

    @Test fun `repairJson handles brackets`() {
        assertEquals("""{"a":[1,2]}""", ToolCallParser.repairJson("""{"a":[1,2"""))
    }

    // ---------------------------------------------------- markdown-fenced / bare JSON
    // These formats are what Qwen2.5-Coder via GenieX actually emits on-device
    // when the <tool> tag template isn't applied. Caught by on-device testing
    // (screen recording 20261101_164250); the unit tests below codify the fix.

    @Test fun `parses markdown-fenced json object tool call`() {
        val r = parse("```json\n{\"name\":\"js_exec\",\"arguments\":{\"code\":\"console.log(2+2)\"}}\n```")
        assertEquals("js_exec", parseName(r))
        assertTrue(parseArgs(r)!!.contains("console.log(2+2)"))
    }

    @Test fun `parses markdown-fenced json array tool call`() {
        val r = parse("```json\n[{\"name\":\"js_exec\",\"arguments\":{\"code\":\"1+1\"}}]\n```")
        assertEquals("js_exec", parseName(r))
    }

    @Test fun `parses double-fenced json tool call from screen recording`() {
        // Exact pattern observed on-device: double ```json fence, single object.
        val r = parse(
            "```json\n```json\n{\"name\":\"js_exec\",\"arguments\":{\"code\":\"console.log(2+2)\"}}\n```\n```"
        )
        assertEquals("js_exec", parseName(r))
        assertTrue(parseArgs(r)!!.contains("console.log(2+2)"))
    }

    @Test fun `parses bare json object tool call`() {
        val r = parse("""{"name":"file_read","arguments":{"path":"a.txt"}}""")
        assertEquals("file_read", parseName(r))
        assertTrue(parseArgs(r)!!.contains("a.txt"))
    }

    @Test fun `parses bare json array tool call`() {
        val r = parse("""[{"name":"file_read","arguments":{"path":"a.txt"}}]""")
        assertEquals("file_read", parseName(r))
    }

    @Test fun `parses multiple tool calls in json array`() {
        val r = parse(
            """[{"name":"file_read","arguments":{"path":"a"}},{"name":"file_read","arguments":{"path":"b"}}]"""
        )
        assertTrue(r is Llm.LlmResponse.ToolUse)
        val calls = (r as Llm.LlmResponse.ToolUse).toolCalls
        assertEquals(2, calls.size)
        assertEquals("file_read", calls[0].name)
        assertEquals("file_read", calls[1].name)
    }

    @Test fun `parses fenced tool call with prose before it`() {
        val r = parse(
            "Let me run that for you.\n```json\n{\"name\":\"js_exec\",\"arguments\":{\"code\":\"1+1\"}}\n```"
        )
        assertEquals("js_exec", parseName(r))
    }

    @Test fun `parses bare json with prose before it`() {
        val r = parse("""Sure! {"name":"js_exec","arguments":{"code":"1+1"}}""")
        assertEquals("js_exec", parseName(r))
    }

    @Test fun `fenced json without name key falls through to text`() {
        // Must NOT misparse ordinary JSON data as a tool call.
        val r = parse("```json\n{\"foo\": 1, \"bar\": [1,2,3]}\n```")
        assertTrue(r is Llm.LlmResponse.Text)
    }

    @Test fun `bare json without name key falls through to text`() {
        val r = parse("""{"foo": 1, "bar": "hello"}""")
        assertTrue(r is Llm.LlmResponse.Text)
    }

    @Test fun `prose without fences or braces is text`() {
        val r = parse("The capital of France is Paris.")
        assertTrue(r is Llm.LlmResponse.Text)
    }

    @Test fun `truncated fenced json tool call is repaired`() {
        val r = parse(
            "```json\n{\"name\":\"file_write\",\"arguments\":{\"path\":\"out.txt\",\"content\":\"hello"
        )
        assertEquals("file_write", parseName(r))
        assertTrue(parseArgs(r)!!.contains("out.txt"))
        assertTrue(parseArgs(r)!!.contains("hello"))
    }

    @Test fun `fenced tool call with extra whitespace and newlines`() {
        val r = parse(
            "```json\n\n  {\n    \"name\": \"memory_write\",\n    \"arguments\": {\n      \"topic\": \"t\",\n      \"content\": \"c\"\n    }\n  }\n\n```"
        )
        assertEquals("memory_write", parseName(r))
    }

    @Test fun `plain code fence without json label parses`() {
        val r = parse("```\n{\"name\":\"js_exec\",\"arguments\":{\"code\":\"1+1\"}}\n```")
        assertEquals("js_exec", parseName(r))
    }

    // ------------------------------------------- H1: shape-safety (no throw)

    @Test fun `array arguments in tool tag do not throw and fall to text`() {
        // H1: pre-fix, .asString on a JsonArray threw UnsupportedOperationException
        // out of parse() and aborted the whole task.
        val r = parse("""<tool>{"name":"shell","arguments":["ls","-la"]}</tool>""")
        assertTrue(r is Llm.LlmResponse.Text)
    }

    @Test fun `numeric name in tool tag falls to text without throwing`() {
        val r = parse("""<tool>{"name":123,"arguments":{"x":"1"}}</tool>""")
        assertTrue(r is Llm.LlmResponse.Text)
    }

    @Test fun `array name in bare json falls to text without throwing`() {
        val r = parse("""{"name":["shell"],"arguments":{"cmd":"ls"}}""")
        assertTrue(r is Llm.LlmResponse.Text)
    }

    @Test fun `null arguments in tool tag default to empty object`() {
        val r = parse("""<tool>{"name":"shell","arguments":null}</tool>""")
        assertEquals("shell", parseName(r))
        assertEquals("{}", parseArgs(r))
    }

    @Test fun `numeric arguments in tool tag fall to text`() {
        val r = parse("""<tool>{"name":"shell","arguments":42}</tool>""")
        assertTrue(r is Llm.LlmResponse.Text)
    }

    // ------------------------------- H1b: known-tool gate on the bare/prose path

    @Test fun `bare json with a name key but an UNKNOWN tool is an answer`() {
        // The pre-H1b gate was the mere PRESENCE of a "name" key — JSON data
        // like a package.json got hijacked into a phantom tool call.
        val r = parse("""{"name":"vorv","version":"0.7.1","license":"MIT"}""")
        assertTrue(r is Llm.LlmResponse.Text)
    }

    @Test fun `prose before unknown-name json stays an answer`() {
        val r = parse("""Sure, here is the manifest: {"name":"some-package","dependencies":{"foo":"1.0"}}""")
        assertTrue(r is Llm.LlmResponse.Text)
    }

    @Test fun `bare json array with one unknown call is an answer`() {
        val r = parse("""[{"name":"file_read","arguments":{"path":"a"}},{"name":"not_a_tool","arguments":{}}]""")
        assertTrue(r is Llm.LlmResponse.Text)
    }

    @Test fun `bare json with a KNOWN tool still parses as a call`() {
        val r = parse("""{"name":"file_read","arguments":{"path":"a.txt"}}""")
        assertEquals("file_read", parseName(r))
    }

    /**
     * #105: the parser always returned done=true, so a local reply cut off by
     * the output ceiling was reported as a COMPLETE answer and the kernel's
     * truncation marker could never appear. The engine's ceiling now reaches
     * the parser.
     */
    @Test fun `a reply cut off at the output ceiling is not marked complete`() {
        val cut = ToolCallParser.parse("half an answer", knownTools, complete = false)
        assertFalse("a cut-off reply must not claim to be done", (cut as Llm.LlmResponse.Text).done)

        val whole = ToolCallParser.parse("a whole answer", knownTools)
        assertTrue((whole as Llm.LlmResponse.Text).done)
    }

    @Test fun `fenced json keeps the name-key gate — an unknown fenced name is still a call`() {
        // Deliberate asymmetry: a fenced ```json block is a strong intent
        // signal, so it stays on the name-key gate; the KERNEL then reports
        // the unknown tool honestly to the model. Only the BARE path (above)
        // requires a known tool name.
        val r = parse("```json\n{\"name\":\"brand_new_tool\",\"arguments\":{\"x\":\"1\"}}\n```")
        assertEquals("brand_new_tool", parseName(r))
    }
}
