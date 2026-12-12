package host.vorv.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * M5 (code review, 2026-11): SecretsStore must not do Android-Keystore work
 * in its constructor. VorvApplication.onCreate constructs the store on the
 * MAIN thread; the old eager EncryptedSharedPreferences build (Keystore
 * handshake + encrypted-file open) ran there on every app start. Now the
 * production path builds lazily and seeds the StateFlow on Dispatchers.IO.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SecretsStoreMainThreadTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `production constructor is cheap - no Keystore work on the calling thread`() {
        // No prefsOverride: the PRODUCTION path. Under Robolectric the
        // Keystore-backed build cannot succeed — and that is exactly the
        // point: it must not even be ATTEMPTED in the constructor (M5).
        // Construction returns immediately; the async seed degrades honestly
        // to "" instead of crashing startup.
        val store = SecretsStore(context)
        assertEquals("initial state is empty until the async seed lands", "", store.keyFor("openrouter"))
        // Let the real seed finish inside this test: a live IO coroutine must
        // not outlive the Robolectric sandbox and surface in a later test.
        store.awaitSeedForTest()
    }

    /**
     * A-112: the old case asserted only that the value was empty, which is
     * also what "the store could not be opened" looked like. A Keystore
     * failure must be REPORTED, and the seed must not run on the caller.
     */
    @Test
    fun `the production seed runs off the calling thread and reports a Keystore failure`() {
        val store = SecretsStore(context)

        val deadline = System.currentTimeMillis() + 10_000
        while (store.readError.value == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(25)
        }

        assertNotNull(
            "a Keystore failure must be reported, not shown as 'no key'",
            store.readError.value,
        )
        assertTrue(
            "the error must say the store could not be opened: ${store.readError.value}",
            store.readError.value!!.contains("could not be opened"),
        )
        assertEquals("no key is the honest value when the store is unreadable", "", store.keyFor("openrouter"))

        val seedThread = store.seedThreadForTest
        assertNotNull("the production seed must have run", seedThread)
        assertNotEquals(
            "the seed must not run on the thread that built the store",
            Thread.currentThread().name,
            seedThread,
        )
        assertTrue(
            "the seed belongs to the IO pool, was $seedThread",
            seedThread!!.startsWith("DefaultDispatcher"),
        )
        assertTrue("the seed must finish before the test returns", store.awaitSeedForTest())
    }
}
