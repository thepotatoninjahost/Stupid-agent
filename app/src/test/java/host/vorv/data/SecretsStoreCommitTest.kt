package host.vorv.data

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Code review finding 1: a provider key was written with `Editor.apply()`,
 * which returns before the disk write lands, while the class promises the flow
 * is only updated "after its disk write lands". A process kill right after
 * "saved" could lose the key. These tests pin `commit()` and the honest
 * failure path: a write that did not land is never reported as a saved key.
 *
 * The fake preferences record which editor method was used, which is the one
 * thing a normal in-memory SharedPreferences cannot show.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SecretsStoreCommitTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `a saved key is committed to disk before it is reported`() = runTest {
        val prefs = RecordingPrefs()
        val store = SecretsStore(context, prefsOverride = prefs)

        assertTrue(store.setProviderKey("openrouter", "sk-committed"))

        assertEquals(1, prefs.commits)
        assertEquals(0, prefs.applies)
        assertEquals("sk-committed", prefs.values[SecretsStore.prefNameFor("openrouter")])
        assertEquals("sk-committed", store.keyFor("openrouter"))
    }

    /**
     * A-28: `prefs` builds EncryptedSharedPreferences lazily and can throw on a
     * Keystore reset. That used to escape the writer; it must be the same
     * honest, non-crashing failure as a refused commit.
     */
    @Test
    fun `a key store that cannot be opened is reported, not thrown`() = runTest {
        val store = SecretsStore(context, prefsOverride = BrokenEditorPrefs())

        assertFalse(store.setProviderKey("openrouter", "sk-unwritable"))
        assertEquals("", store.keyFor("openrouter"))
        assertNotNull(store.readError.value)
        assertTrue(store.readError.value!!.contains("could not be opened"))
    }

    @Test
    fun `a failed disk write is not reported as a saved key`() = runTest {
        val prefs = RecordingPrefs(failCommit = true)
        val store = SecretsStore(context, prefsOverride = prefs)

        assertFalse(store.setProviderKey("openrouter", "sk-lost"))

        assertEquals("", store.keyFor("openrouter"))
        assertNotNull(store.readError.value)
    }
}

private class BrokenEditorPrefs : SharedPreferences {
    override fun getAll(): MutableMap<String, *> = HashMap<String, String>()
    override fun getString(key: String?, defValue: String?): String? = defValue
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
    override fun getInt(key: String?, defValue: Int): Int = defValue
    override fun getLong(key: String?, defValue: Long): Long = defValue
    override fun getFloat(key: String?, defValue: Float): Float = defValue
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = defValue
    override fun contains(key: String?): Boolean = false
    override fun edit(): SharedPreferences.Editor =
        throw IllegalStateException("the Keystore was reset")
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
}

private class RecordingPrefs(private val failCommit: Boolean = false) : SharedPreferences {
    val values = mutableMapOf<String, String?>()
    var commits = 0
    var applies = 0

    override fun getAll(): MutableMap<String, *> = HashMap(values)
    override fun getString(key: String?, defValue: String?): String? = values[key] ?: defValue
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
    override fun getInt(key: String?, defValue: Int): Int = defValue
    override fun getLong(key: String?, defValue: Long): Long = defValue
    override fun getFloat(key: String?, defValue: Float): Float = defValue
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = defValue
    override fun contains(key: String?): Boolean = values.containsKey(key)
    override fun edit(): SharedPreferences.Editor = Editor()
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}

    inner class Editor : SharedPreferences.Editor {
        private val pending = mutableMapOf<String, String?>()
        private val removed = mutableSetOf<String>()

        override fun putString(key: String, value: String?): SharedPreferences.Editor =
            apply { pending[key] = value }

        override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor = this
        override fun putInt(key: String, value: Int): SharedPreferences.Editor = this
        override fun putLong(key: String, value: Long): SharedPreferences.Editor = this
        override fun putFloat(key: String, value: Float): SharedPreferences.Editor = this
        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = this

        override fun remove(key: String): SharedPreferences.Editor =
            apply { removed += key; pending.remove(key) }

        override fun clear(): SharedPreferences.Editor =
            apply { removed += values.keys; pending.clear() }

        override fun commit(): Boolean {
            commits++
            if (failCommit) return false
            for (k in removed) values.remove(k)
            values.putAll(pending)
            return true
        }

        override fun apply() {
            applies++
            for (k in removed) values.remove(k)
            values.putAll(pending)
        }
    }
}
