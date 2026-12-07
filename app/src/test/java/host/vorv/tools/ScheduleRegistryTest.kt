package host.vorv.tools

import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import host.vorv.data.VorvPrefs
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Code review findings 154, 155 and 156.
 *
 * 154: a registry file that failed to parse became an EMPTY list, so every
 * pending reminder was forgotten while WorkManager still fired it. A file that
 * cannot be read is now reported, never overwritten, and the tools refuse.
 *
 * 155: the 20-entry cap was checked on one read and written by a separate
 * DataStore edit with no lock, so two schedules could both see room and one
 * registration vanished under the other's write.
 *
 * 156: entries left the registry before `cancelUniqueWork` ran and its result
 * was ignored, so a cancellation that did not happen left a reminder that would
 * fire but could no longer be cancelled.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ScheduleRegistryTest {

    private val context = ApplicationProvider.getApplicationContext<android.app.Application>()

    private val corrupt = """{"name":"a","title":"""

    private fun registry() = ReminderRegistry(VorvPrefs(context))

    private fun prefs() = VorvPrefs(context)

    private fun entry(name: String, title: String) = ReminderRegistry.Entry(
        name = name,
        title = title,
        etaMs = System.currentTimeMillis() + 60_000,
    )

    private fun json(vararg entries: ReminderRegistry.Entry): String {
        val arr = com.google.gson.JsonArray()
        entries.forEach { e ->
            arr.add(JsonObject().apply {
                addProperty("name", e.name)
                addProperty("title", e.title)
                addProperty("etaMs", e.etaMs)
            })
        }
        return arr.toString()
    }

    private suspend fun listedNames(): List<String> =
        JsonParser.parseString(prefs().scheduledReminders.first()).asJsonArray
            .map { it.asJsonObject.get("name").asString }

    private val ctx = ToolContext(taskId = "schedule-test", iteration = 1, workspaceUri = null)

    /** WorkManager must exist: the old cancel tool talked to it in its constructor. */
    private fun withWorkManager() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
    }

    @After
    fun resetWorkManager() {
        // The failure test below shuts WorkManager down.
        withWorkManager()
    }

    // A-80: a fired reminder is removed by nobody, so 20 reminders over the
    // install's life refused the 21st even though none were pending.
    @Test
    fun `fired reminders do not count against the pending cap`() = runBlocking {
        val past = (1..20).map {
            ReminderRegistry.Entry("old$it", "old", System.currentTimeMillis() - 60_000)
        }
        prefs().setScheduledReminders(json(*past.toTypedArray()))

        registry().register(entry("live", "live"))

        assertEquals(listOf("live"), listedNames())
    }

    @Test
    fun `a corrupt registry is refused, not overwritten, when a reminder is scheduled`() = runBlocking {
        prefs().setScheduledReminders(corrupt)
        try {
            registry().register(entry("n", "Call back"))
            fail("scheduling over an unreadable registry must be refused")
        } catch (e: IllegalStateException) {
            assertTrue("the refusal must name the unreadable registry", e.message!!.contains("registry"))
        }
        assertEquals(
            "the unreadable registry must be left exactly as it was",
            corrupt,
            prefs().scheduledReminders.first(),
        )
    }

    @Test
    fun `a rollback never rewrites a registry it could not read`() = runBlocking {
        prefs().setScheduledReminders(corrupt)
        registry().rollback("n")
        assertEquals(corrupt, prefs().scheduledReminders.first())
    }

    @Test
    fun `cancel refuses a corrupt registry instead of claiming nothing is pending`() = runBlocking {
        withWorkManager()
        prefs().setScheduledReminders(corrupt)

        val result = ScheduleCancelTool(context, registry()).run(JsonObject(), ctx)

        assertFalse(
            "a registry that cannot be read is not an empty one: " +
                "the reminders are still queued and the owner must be told",
            result.ok,
        )
        assertTrue(result.error.orEmpty().contains("registry"))
    }

    @Test
    fun `two concurrent schedules cannot silently lose one of the two`() = runTest {
        val existing = (1..19).map { entry("old-$it", "Old $it") }
        prefs().setScheduledReminders(json(*existing.toTypedArray()))
        val reg = registry()
        val first = entry("new-a", "Alpha")
        val second = entry("new-b", "Bravo")

        val outcomes = listOf(first, second)
            .map { e -> async { runCatching { reg.register(e) } } }
            .awaitAll()

        val names = listedNames()
        outcomes.forEachIndexed { i, outcome ->
            val e = listOf(first, second)[i]
            if (outcome.isSuccess) {
                assertTrue(
                    "a registration that reported success must be in the registry: ${e.name}",
                    names.contains(e.name),
                )
            }
        }
        assertEquals("the cap must hold and must not be exceeded", 20, names.size)
        assertTrue("at least one registration must have been accepted", outcomes.any { it.isSuccess })
    }

    @Test
    fun `a cancellation that did not run keeps the reminder listed and says so`() = runBlocking {
        withWorkManager()
        prefs().setScheduledReminders(json(entry("n-1", "Call back")))
        val reg = registry()
        val tool = ScheduleCancelTool(context, reg)
        // Withdraw WorkManager itself: the next getInstance() throws, so the
        // cancellation cannot be attempted. That is the state the old code
        // turned into "cancelled" while dropping the registry entry.
        val impl = Class.forName("androidx.work.impl.WorkManagerImpl")
        impl.getMethod("setDelegate", impl).invoke(null, null)

        val result = tool.run(JsonObject(), ctx)

        assertFalse("a cancellation that did not happen is not a success", result.ok)
        assertTrue(
            "a reminder that may still fire must stay listed so it can be cancelled again",
            listedNames().contains("n-1"),
        )
        assertTrue("the refusal must name the reminder", result.error.orEmpty().contains("Call back"))
    }
}
