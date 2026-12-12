package host.vorv.data

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Upgrade safety: an install from an older key store can hold one saved entry
 * that is not a provider key. It must be deleted on load, and every provider
 * key under `key.*` must survive.
 *
 * The deletion is by shape: a name that does not start with `key.` is removed.
 * No old slot name appears here or in the store, so any leftover from any
 * older scheme is handled, not only one known name.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SecretsStoreUpgradeTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `an old saved-keys file keeps its provider keys and loses the leftover`() {
        val leftover = "search_api_key"
        val prefs = MapPrefs(
            mapOf(
                "key.openrouter" to "sk-openrouter",
                "key.huggingface" to "sk-hf",
                leftover to "sk-old",
            ),
        )

        val store = SecretsStore(context, prefsOverride = prefs)

        assertEquals("sk-openrouter", store.keyFor("openrouter"))
        assertEquals("sk-hf", store.keyFor("huggingface"))
        assertEquals(
            "only the two provider keys may load",
            setOf("openrouter", "huggingface"),
            store.keys.value.keys,
        )
        assertFalse("the leftover entry must be removed, not kept", prefs.contains(leftover))
        assertEquals(
            "every remaining entry must be a provider key: ${prefs.all}",
            setOf("key.openrouter", "key.huggingface"),
            prefs.all.keys,
        )
    }
}

private class MapPrefs(initial: Map<String, String> = emptyMap()) : SharedPreferences {
    private val values = HashMap<String, String>(initial)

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

    private inner class Editor : SharedPreferences.Editor {
        private val pending = HashMap<String, String?>()
        private val removed = HashSet<String>()

        override fun putString(key: String, value: String?): SharedPreferences.Editor =
            apply { pending[key] = value }
        override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor = this
        override fun putInt(key: String, value: Int): SharedPreferences.Editor = this
        override fun putLong(key: String, value: Long): SharedPreferences.Editor = this
        override fun putFloat(key: String, value: Float): SharedPreferences.Editor = this
        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = this
        override fun remove(key: String): SharedPreferences.Editor = apply { removed += key }
        override fun clear(): SharedPreferences.Editor = apply { removed += values.keys }
        override fun commit(): Boolean {
            removed.forEach { values.remove(it) }
            pending.forEach { (k, v) -> if (v == null) values.remove(k) else values[k] = v }
            return true
        }
        override fun apply() { commit() }
    }
}
