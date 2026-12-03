package host.vorv

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * #169: "Delete ALL Vorv data" cleared the database and the diagnostics but
 * left the trained brain (brain.txt, every generation, the tokenizer) and the
 * exported training ledgers on disk, while the dialog called the wipe total.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DataWipeTest {

    private val context: Application get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `delete all takes the trained brain and every generation`() {
        val brain = File(context.filesDir, "brain").apply { mkdirs() }
        File(brain, "brain.txt").writeText("weights")
        File(brain, "gen-1").apply { mkdirs() }
        File(brain, "gen-1/weights.bin").writeText("w")
        File(brain, "gen-1/manifest.json").writeText("{}")
        File(brain, "tokenizer.txt").writeText("tok")

        val deleted = DataWipe.wipeBrainAndExports(context)

        assertFalse("brain.txt must not survive a total wipe", File(brain, "brain.txt").exists())
        assertFalse("a generation must not survive a total wipe", File(brain, "gen-1/weights.bin").exists())
        assertFalse("the brain folder itself must be gone", brain.exists())
        assertEquals(listOf(brain), deleted)
    }

    @Test
    fun `delete all takes the exported training ledgers`() {
        val exports = File(context.filesDir, "exports").apply { mkdirs() }
        File(exports, "ledger-20261203-101500.jsonl").writeText("""{"kind":"CHAT_USER"}""")

        val deleted = DataWipe.wipeBrainAndExports(context)

        assertFalse("an exported conversation must not survive a total wipe", exports.exists())
        assertEquals(listOf(exports), deleted)
    }

    @Test
    fun `settings are not agent data and stay`() {
        val brain = File(context.filesDir, "brain").apply { mkdirs() }
        File(brain, "brain.txt").writeText("weights")
        val settings = File(context.filesDir, "datastore/vorv_prefs.preferences_pb")
        settings.parentFile?.mkdirs()
        settings.writeText("settings")

        DataWipe.wipeBrainAndExports(context)

        assertTrue("the settings file is kept, exactly as the dialog says", settings.exists())
    }

    @Test
    fun `a missing folder is not an error and touches nothing else`() {
        val unrelated = File(context.filesDir, "tool_outputs/out.txt")
        unrelated.parentFile?.mkdirs()
        unrelated.writeText("keep")

        val deleted = DataWipe.wipeBrainAndExports(context)

        assertEquals(emptyList<File>(), deleted)
        assertTrue("the wipe is scoped to its named folders", unrelated.exists())
    }
}
