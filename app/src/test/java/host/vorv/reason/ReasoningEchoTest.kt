package host.vorv.reason

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Device finding: the kernel called memory_write in the same task as a user
 * statement, and observeToolResult added that echoed sentence as independent
 * 0.9 tool evidence. One 0.6 correction then could not outvote the old value.
 */
class ReasoningEchoTest {

    @Test
    fun `same-task memory_write echo does not double-count the user statement`() {
        val core = ReasoningCore()
        core.ingestUserMessage("The launch key is in the green drawer.", taskId = "t1", now = 1_000L)
        core.observeToolResult(
            toolName = "memory_write",
            inputJson = """{"topic":"launch-key","content":"The launch key is in the green drawer."}""",
            output = "Stored memory: 'launch-key' (id=echo123)",
            ok = true,
            taskId = "t1",
            citationRef = "echo123",
            now = 1_100L,
        )
        val old = core.store.get(Term.of("launch key", "located-in", "green drawer").key)!!
        assertEquals("the same sentence must stay one user evidence row", 1, old.evidence.size)

        core.ingestUserMessage("No, the launch key moved to the yellow box.", taskId = "t2", now = 2_000L)
        val answer = core.query("Where is the launch key?", now = 2_100L)
        assertTrue(answer.toString(), answer is InferenceResult.Proven)
        assertEquals("yellow box", (answer as InferenceResult.Proven).term.objectValue)
    }

    @Test
    fun `a memory_write from a different task stays verified tool evidence`() {
        val core = ReasoningCore()
        core.observeToolResult(
            toolName = "memory_write",
            inputJson = """{"topic":"server","content":"The server port is 8080."}""",
            output = "Stored memory: 'server' (id=abc12345)",
            ok = true,
            taskId = "t1",
            citationRef = "abc12345",
            now = 1_000L,
        )
        val belief = core.store.get(Term.of("server port", "is", "8080").key)!!
        assertEquals(EvidenceSource.TOOL, belief.evidence.single().source)
    }
}
