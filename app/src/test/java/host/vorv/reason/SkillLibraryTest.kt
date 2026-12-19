package host.vorv.reason

import com.google.gson.JsonObject
import host.vorv.tools.Tool
import host.vorv.tools.ToolContext
import host.vorv.tools.ToolResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** SkillLibrary: verified promotion, reuse, schema invalidation and demotion. */
class SkillLibraryTest {

    private class FakeTool(
        override val name: String,
        private val version: Int = 1,
        override val description: String = "fake",
    ) : Tool {
        override fun schema() = JsonObject().apply {
            addProperty("type", "object")
            addProperty("version", version)
            add("properties", JsonObject())
        }
        override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult =
            ToolResult(true, "ran $name", 1)
    }

    @Test
    fun `only a successful task with successful tool steps is promoted`() {
        val library = SkillLibrary(now = { 100L })
        library.recordToolStep("t-fail", "file_read", "{}", ok = false, fingerprint = "fp")
        assertNull("a failed tool step cannot be promoted",
            library.completeTask("t-fail", "read notes", taskOk = true))
        library.recordToolStep("t-bad", "file_read", "{}", ok = true, fingerprint = "fp")
        assertNull("a failed task cannot be promoted",
            library.completeTask("t-bad", "read notes", taskOk = false))
        library.recordToolStep("t-ok", "file_read", "{}", ok = true, fingerprint = "fp")
        val p = library.completeTask("t-ok", "Read notes", taskOk = true)
        assertNotNull(p)
        assertEquals("read notes", p!!.name)
        assertEquals("t-ok", p.verifiedTaskId)
        assertEquals(Procedure.STATUS_PROMOTED, p.status)
        assertEquals("model claim alone does not verify", 1, library.all().size)
    }

    @Test
    fun `reuse matches schema and records provenance, success and failure`() {
        val library = SkillLibrary(now = { 50L })
        val tools = listOf(FakeTool("probe"))
        library.recordToolStep(
            "t1", "probe", "{\"x\":\"a\"}", true, SkillLibrary.toolFingerprint(tools.single()),
        )
        val p = library.completeTask("t1", "Run probe a", true)!!

        val reusable = library.findReusable("Run probe a", tools, "t2")
        assertNotNull(reusable)
        assertEquals("t1", reusable!!.verifiedTaskId)
        library.recordUse(reusable, "t2", ok = true, reason = "reused")
        val afterSuccess = library.findReusable("Run probe a", tools, "t3")!!
        assertEquals(1, afterSuccess.successCount)
        assertTrue(library.usesFor(p.id).any { it.taskId == "t2" && it.ok })

        library.recordUse(afterSuccess, "t3", ok = false, reason = "step probe failed")
        val afterFailure = library.all().single()
        assertEquals(Procedure.STATUS_DEMOTED, afterFailure.status)
        assertEquals(1, afterFailure.failCount)
        assertNull("a demoted procedure is not reused", library.findReusable("Run probe a", tools, "t4"))
        val uses = library.usesFor(p.id)
        assertEquals(2, uses.size)
        assertTrue(uses.any { it.taskId == "t3" && !it.ok && it.reason.contains("failed") })
    }

    @Test
    fun `a changed tool schema invalidates the procedure with a reason`() {
        val library = SkillLibrary(now = { 50L })
        library.recordToolStep("t1", "probe", "{}", true, SkillLibrary.toolFingerprint(FakeTool("probe")))
        val p = library.completeTask("t1", "Run probe", true)!!
        val changed = listOf(FakeTool("probe", version = 2))
        val result = library.findReusable("Run probe", changed, "t2")
        assertNull("changed schema must not be reused", result)
        val stored = library.all().single()
        assertEquals(Procedure.STATUS_INVALIDATED, stored.status)
        val use = library.usesFor(p.id).single()
        assertTrue(use.reason.contains("schema changed"))
        assertEquals("t2", use.taskId)
    }

    @Test
    fun `label extraction reads only the new message in a prompt envelope`() {
        val prompt = "[Recent conversation]\nUser: hi\n\n[New message]\nRun probe a\n\n[Knowledge web — associative memory]\nUser: hi"
        assertEquals("run probe a", SkillLibrary.taskLabel(prompt))
        val fn = FakeTool("probe")
        val fp1 = SkillLibrary.toolFingerprint(fn)
        val fp2 = SkillLibrary.toolFingerprint(fn)
        assertEquals("fingerprint must be stable", fp1, fp2)
        assertTrue(fp1.isNotBlank())
    }
}
