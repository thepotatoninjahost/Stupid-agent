package host.vorv.tools

import androidx.documentfile.provider.DocumentFile
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import host.vorv.agent.ConsentPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])

/**
 * 0.9.91: the delete tool says what it needs.
 *
 * Two claims:
 *
 *  1. The SCHEMA must require the consent plan, because the tool really
 *     refuses a delete without one. The old schema required only `path`, so
 *     the model was invited to send a delete the tool was going to refuse —
 *     the call was wasted and the owner saw nothing happen.
 *  2. The recursive delete on the PHONE side (SAF) must be BOUNDED, exactly
 *     as the computer side is. The old walk had no depth limit and no entry
 *     limit: a very deep tree kept the tool running until the kernel's wall
 *     ended it, and the owner was told the delete "timed out" — which is not
 *     what happened.
 */
class FileDeleteBoundAndSchema091Test {

    // ------------------------------------------------------------- the schema

    @Test
    fun `the schema requires the consent plan because the tool refuses without one`() {
        val schema = FileDeleteTool(ApplicationProvider.getApplicationContext()).schema()
        val required = schema.getAsJsonArray("required").map { it.asString }
        assertTrue(
            "the plan must be required: $required",
            required.contains(ConsentPlan.FIELD),
        )
        assertTrue("the path must be required: $required", required.contains("path"))
        assertTrue(
            "the plan must still be described in the properties",
            schema.getAsJsonObject("properties").has(ConsentPlan.FIELD),
        )
    }

    // ------------------------------------------------- the SAF delete bounds

    private fun tree(root: File, depth: Int): File {
        var here = root
        repeat(depth) { here = File(here, "d").apply { mkdirs() } }
        File(here, "leaf.txt").writeText("x")
        return root
    }

    @Test
    fun `a SAF tree deeper than the bound stops and says so`() {
        val root = File.createTempFile("vorv-deep", "")
        root.delete()
        tree(root, 80)
        try {
            val target = DocumentFile.fromFile(root)!!
            val counts = deleteTree(target, recursive = true)
            assertTrue("the delete must not report success: $counts", !counts.ok)
            val why = counts.error ?: ""
            assertTrue("the reason must name the depth: $why", why.contains("deeper than"))
            assertTrue("the reason must say what to do: $why", why.contains("delete the inner folders first"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `a SAF folder with more entries than the bound stops and says so`() {
        val root = File.createTempFile("vorv-many", "")
        root.delete()
        root.mkdirs()
        repeat(20_050) { i -> File(root, "f$i.txt").writeText("x") }
        try {
            val target = DocumentFile.fromFile(root)!!
            val counts = deleteTree(target, recursive = true)
            assertTrue("the delete must not report success: $counts", !counts.ok)
            val why = counts.error ?: ""
            assertTrue("the reason must name the bound: $why", why.contains("more than"))
            assertTrue("the reason must say what to do: $why", why.contains("delete it in smaller pieces"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `a SAF tree inside the bounds still deletes`() {
        val root = File.createTempFile("vorv-ok", "")
        root.delete()
        File(root, "src").mkdirs()
        File(root, "src/A.java").writeText("class A {}")
        File(root, "readme.md").writeText("hi")
        try {
            val target = DocumentFile.fromFile(root)!!
            val counts = deleteTree(target, recursive = true)
            assertTrue("the delete must work: ${counts.error}", counts.ok)
            assertEquals(2, counts.files)
            assertEquals(2, counts.dirs)
            assertTrue("the folder must be gone", !root.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    // ------------------------------------------------------- the budget itself

    @Test
    fun `the budget counts every entry, not only the folders`() {
        val budget = DeleteBudget(maxDepth = 64, maxEntries = 3)
        assertTrue(budget.take())
        assertTrue(budget.take())
        assertTrue(budget.take())
        assertTrue("the fourth entry is past the bound", !budget.take())
        assertEquals(4, budget.entries)
    }

    @Test
    fun `the budget says which bound was broken`() {
        val budget = DeleteBudget(maxDepth = 2, maxEntries = 10)
        assertEquals(null, budget.breachReason(1))
        assertTrue(budget.breachReason(3)!!.contains("deeper than"))
        repeat(11) { budget.take() }
        assertTrue(budget.breachReason(0)!!.contains("more than"))
    }

    // --------------------------------------------------------------- the plan

    @Test
    fun `a plan that is not complete is not a plan`() {
        val incomplete = JsonObject().apply {
            addProperty("what", "Delete the wifi scanner")
        }
        assertEquals(null, ConsentPlan.parse(incomplete))
    }
}
