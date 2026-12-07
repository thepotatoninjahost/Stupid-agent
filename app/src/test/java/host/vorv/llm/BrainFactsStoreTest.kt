package host.vorv.llm

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import host.vorv.data.VorvPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * H-4: the brain-facts record must survive a restart without ever entering a
 * cloud backup, and the old SharedPreferences copy must be erased once moved.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class BrainFactsStoreTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `facts round-trip through the no-backup file`() {
        val store = BrainFactsStore(context)
        store.save("""{"lastError":"boom"}""")
        assertEquals("""{"lastError":"boom"}""", store.load())
    }

    @Test
    fun `the file lives under noBackupFilesDir`() {
        val store = BrainFactsStore(context)
        store.save("{}")
        val path = File(context.noBackupFilesDir, "llm/brain_facts.json")
        assertTrue("expected $path to exist", path.exists())
        assertTrue(path.canonicalPath.startsWith(context.noBackupFilesDir.canonicalPath))
    }

    /**
     * #112: when the atomic rename failed, save() fell back to writeText over
     * the live file — the non-atomic write the .tmp exists to avoid. The old
     * complete file must survive a failed rename instead.
     */
    @Test
    fun `a failed atomic move keeps the previous file instead of writing in place`() {
        val seed = BrainFactsStore(context)
        seed.save("""{"old":true}""")

        val failing = BrainFactsStore(context) { _, _ -> false }
        failing.save("""{"new":true}""")

        assertEquals("the previous complete file must survive", """{"old":true}""", seed.load())
        assertTrue(
            "the tmp file must not be left behind",
            !File(context.noBackupFilesDir, "llm/brain_facts.json.tmp").exists(),
        )
    }

    @Test
    fun `a missing file loads as null`() {
        File(context.noBackupFilesDir, "llm/brain_facts.json").delete()
        assertNull(BrainFactsStore(context).load())
    }

    @Test
    fun `migrateLegacy moves the prefs value into the file and erases the key`() {
        // This test is about a device with no brain-facts file yet.
        File(context.noBackupFilesDir, "llm/brain_facts.json").delete()
        val (prefs, scope) = seedLegacyPrefs("""{"lastError":"from-prefs"}""")
        try {
            val store = BrainFactsStore(context)

            runBlocking { store.migrateLegacy(prefs) }

            assertEquals("""{"lastError":"from-prefs"}""", store.load())
            assertEquals("the backed-up key must be gone", "", runBlocking { prefs.readBrainFactsJson() })
        } finally {
            scope.cancel()
        }
    }

    // A-165: when the no-backup write fails, the backed-up prefs copy must
    // survive. Erasing it first, or unconditionally, loses the only copy on a
    // full disk — the failure the move out of SharedPreferences exists for.
    @Test
    fun `migrateLegacy keeps the prefs value when the file cannot be written`() {
        val llmPath = File(context.noBackupFilesDir, "llm")
        llmPath.deleteRecursively()
        assertTrue("could not make the directory name a file", llmPath.createNewFile())
        try {
            val legacy = """{"lastError":"must-survive"}"""
            val (prefs, scope) = seedLegacyPrefs(legacy)
            try {
                val store = BrainFactsStore(context)
                runBlocking { store.migrateLegacy(prefs) }

                assertNull("a failed write must not report facts", store.load())
                assertEquals(
                    "the backed-up copy must survive a failed no-backup write",
                    legacy,
                    runBlocking { prefs.readBrainFactsJson() },
                )
            } finally {
                scope.cancel()
            }
        } finally {
            llmPath.delete()
        }
    }

    @Test
    fun `migrateLegacy with a blank value writes nothing and leaves no trace`() {
        val llmPath = File(context.noBackupFilesDir, "llm")
        llmPath.deleteRecursively()
        val (prefs, scope) = seedLegacyPrefs("")
        try {
            val store = BrainFactsStore(context)
            runBlocking { store.migrateLegacy(prefs) }

            assertFalse(
                "a blank legacy value must not create the file",
                File(context.noBackupFilesDir, "llm/brain_facts.json").exists(),
            )
            assertEquals("", runBlocking { prefs.readBrainFactsJson() })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `migrateLegacy keeps an existing file and still erases the key`() {
        val (prefs, scope) = seedLegacyPrefs("""{"stale":true}""")
        try {
            val store = BrainFactsStore(context)
            store.save("""{"fresh":true}""")

            runBlocking { store.migrateLegacy(prefs) }

            assertEquals("""{"fresh":true}""", store.load())
            assertEquals("", runBlocking { prefs.readBrainFactsJson() })
        } finally {
            scope.cancel()
        }
    }

    /**
     * Seeds the preference the deleted setter used to write, and hands that
     * SAME instance to VorvPrefs.
     *
     * DataStore allows exactly one active instance per file: "Never create more
     * than one instance of DataStore for a given file in the same process ...
     * DataStore will throw IllegalStateException when reading or updating data"
     * (developer.android.com/topic/libraries/architecture/datastore). The app's
     * own delegate keeps its instance for the whole class loader, so a second
     * one here would either collide or read the wrong folder.
     */
    private fun seedLegacyPrefs(json: String): Pair<VorvPrefs, CoroutineScope> {
        val file = context.preferencesDataStoreFile("vorv_prefs")
        file.parentFile?.mkdirs()
        val scope = CoroutineScope(Job() + Dispatchers.IO)
        val store = PreferenceDataStoreFactory.create(scope = scope) { file }
        runBlocking {
            store.edit { it[stringPreferencesKey("brain_facts_json")] = json }
        }
        return VorvPrefs(context, store) to scope
    }
}
