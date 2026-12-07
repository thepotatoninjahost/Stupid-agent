package host.vorv

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A-101: `files/exports` holds the training ledger — rows built from
 * conversations and tool calls — and nothing deletes a finished export.
 * Auto Backup includes every app file that is not excluded, so the folder must
 * be named in all three rule sets: Android 11 and lower (`backup_rules.xml`),
 * and both sections of the Android 12+ rules (`cloud-backup` and
 * `device-transfer`).
 */
class BackupRulesTest {

    private val exclude = """<exclude domain="file" path="exports" />"""

    @Test
    fun `the export folder is excluded from every backup mode`() {
        assertTrue(
            "backup_rules.xml (Android 11 and lower) must exclude files/exports",
            xml("backup_rules.xml").contains(exclude),
        )

        val modern = xml("data_extraction_rules.xml")
        assertTrue(
            "cloud-backup must exclude files/exports",
            section(modern, "<cloud-backup>", "</cloud-backup>").contains(exclude),
        )
        assertTrue(
            "device-transfer must exclude files/exports",
            section(modern, "<device-transfer>", "</device-transfer>").contains(exclude),
        )
    }

    // A-103: the settings DataStore is what a cloud restore needs. The legacy
    // brain-facts key is erased from it by migrateLegacy, so excluding the
    // whole file only loses settings.
    @Test
    fun `the settings datastore is backed up and transferred`() {
        assertFalse(
            "Android 11 and lower must keep the settings DataStore",
            xml("backup_rules.xml").contains("datastore/vorv_prefs"),
        )
        val modern = xml("data_extraction_rules.xml")
        assertFalse(
            "cloud-backup must keep the settings DataStore",
            section(modern, "<cloud-backup>", "</cloud-backup>").contains("datastore/vorv_prefs"),
        )
        assertFalse(
            "device-transfer must keep the settings DataStore",
            section(modern, "<device-transfer>", "</device-transfer>").contains("datastore/vorv_prefs"),
        )
    }

    private fun section(text: String, open: String, close: String): String {
        val start = text.indexOf(open)
        assertTrue("missing $open", start >= 0)
        val end = text.indexOf(close, start)
        assertTrue("unclosed $open", end > start)
        return text.substring(start, end)
    }

    /** Gradle's test cwd is the module directory; accept either layout. */
    private fun xml(name: String): String {
        val candidates = listOf(
            File("src/main/res/xml/$name"),
            File("app/src/main/res/xml/$name"),
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("no $name under ${candidates.joinToString { it.absolutePath }}")
        return file.readText()
    }
}
