package host.vorv.kernel

import com.google.gson.Gson
import host.vorv.llm.Llm
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 0.9.49: compaction keeps what tools did, and resume keeps tool inputs. */
class ContextResume0949Test {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun kernel(): CognitiveKernel =
        CognitiveKernel(object : KernelEventSink {
            override suspend fun logEpisode(kind: String, summary: String, detailsJson: String) {}
            override suspend fun insertToolCall(call: host.vorv.data.entity.ToolCall) {}
            override suspend fun recordSkillResult(toolName: String, ok: Boolean) {}
            override suspend fun setTaskIterations(taskId: String, iterations: Int) {}
        }, emptyList(), tmp.newFolder("out"))

    @Test
    fun `compaction digest keeps the tool call and its path`() {
        val messages = mutableListOf(
            Llm.Message("system", "SYS"),
            Llm.Message("user", "THE-TASK"),
            Llm.Message(
                "assistant",
                "",
                toolCalls = listOf(Llm.ToolCall("c1", "file_write", """{"path":"notes/plan.md","content":"x"}""")),
            ),
            Llm.Message("tool", """{"ok":true,"output":"stored"}""", toolCallId = "c1"),
        )
        repeat(20) { messages.add(Llm.Message("user", "older progress ".repeat(40))) }
        messages.add(Llm.Message("assistant", "THE-FINAL"))

        kernel().compactHistoryIfNeeded(messages, 2_000)

        val digest = messages.first { it.role == "user" && it.content.contains("digest") }.content
        assertTrue("digest must retain the tool name: $digest", digest.contains("file_write"))
        assertTrue("digest must retain the path that was written: $digest", digest.contains("notes/plan.md"))
    }

    @Test
    fun `compaction digest labels any cut it makes`() {
        val calls = (0 until 12).map { i ->
            Llm.ToolCall("c$i", "file_write", """{"path":"notes/very-long-file-name-$i.txt","content":"${"x".repeat(90)}"}""")
        }
        val messages = mutableListOf(
            Llm.Message("system", "SYS"),
            Llm.Message("user", "THE-TASK"),
            Llm.Message("assistant", "working", toolCalls = calls),
            Llm.Message("tool", "stored", toolCallId = "c0"),
        )
        repeat(20) { messages.add(Llm.Message("user", "older progress ".repeat(40))) }
        messages.add(Llm.Message("assistant", "THE-FINAL"))

        kernel().compactHistoryIfNeeded(messages, 2_000)

        val digest = messages.first { it.role == "user" && it.content.contains("digest") }.content
        assertTrue(
            "a shortened tool-call digest must say it was cut: $digest",
            digest.contains("cut at 800 chars"),
        )
    }

    @Test
    fun `resume prompt names the saved tool input`() {
        val json = """
            {
              "taskId":"t1",
              "prompt":"write notes/plan.md",
              "startedAt":1,
              "updatedAt":2,
              "status":"interrupted",
              "steps":[{
                "iteration":1,
                "tool":"shell",
                "ok":true,
                "output":"done",
                "input":"{\"command\":\"ls -la /root\"}",
                "durationMs":5,
                "ts":2
              }]
            }
        """.trimIndent()
        val state = Gson().fromJson(json, TaskState::class.java)
        val store = TaskStateStore(tmp.newFolder("state"))
        store.checkpoint(state)
        val saved = TaskStateStore(tmp.newFolder("state2")).apply {
            checkpoint(state)
        }.readCurrent()!!
        val section = TaskStatePrompt.section(saved, now = 10_000)

        assertTrue(
            "resume must show what was run, not only that something ran: $section",
            section.contains("ls -la /root"),
        )
    }
}
