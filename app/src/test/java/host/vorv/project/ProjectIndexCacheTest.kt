package host.vorv.project

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectIndexCacheTest {

    private val alpha = mapOf("app/Main.kt" to "class Main {\n    fun go(): Int = 1\n}\n")
    private val beta = mapOf("app/Other.kt" to "class Other {\n    fun stop(): Int = 2\n}\n")

    private class Unreadable(private val reason: String) : FileSource {
        override val problem: String get() = reason
        override fun list(): List<FileMeta> = emptyList()
        override fun read(meta: FileMeta): String? = null
    }

    @Test
    fun `a folder that cannot be opened is never answered with the previous folder's index`() = runBlocking {
        val first = ProjectIndexCache.cached("content://vorv-test/alpha") { MapFileSource(alpha) }
        assertNull(first.problem)
        assertTrue(first.snapshot!!.files.any { it.path == "app/Main.kt" })

        val second = ProjectIndexCache.cached("content://vorv-test/beta") {
            Unreadable("the folder could not be opened")
        }
        assertNull("the new folder inherited the old folder's code", second.snapshot)
        assertEquals("the folder could not be opened", second.problem)
    }

    // A-66: a failure used to be cached forever. With a zero retry window the
    // next call must try the folder again and recover.
    @Test
    fun `a failed index is retried instead of disabling the folder for the process`() = runBlocking {
        var attempts = 0
        val first = ProjectIndexCache.cached("content://vorv-test/retry", retryAfterMs = 0L) {
            attempts++
            if (attempts == 1) Unreadable("provider died once") else MapFileSource(alpha)
        }
        assertEquals("provider died once", first.problem)

        val second = ProjectIndexCache.cached("content://vorv-test/retry", retryAfterMs = 0L) {
            attempts++
            MapFileSource(alpha)
        }
        assertNull("the second call must not return the cached failure: ${second.problem}", second.problem)
        assertNotNull("the retry must build the index", second.snapshot)
        assertEquals(2, attempts)
    }

    // A-186: no two calls used the same folder, so the cache hit and the force
    // path were never entered.
    @Test
    fun `the same folder is served from the cache, and force rebuilds it`() = runBlocking {
        var opens = 0
        val uri = "content://vorv-test/same-folder"
        val first = ProjectIndexCache.cached(uri) {
            opens++
            MapFileSource(alpha)
        }
        val second = ProjectIndexCache.cached(uri) {
            opens++
            MapFileSource(alpha)
        }

        assertEquals("a fresh index must not be rebuilt", 1, opens)
        assertNotNull(second.snapshot)
        assertEquals(first.snapshot!!.revision, second.snapshot!!.revision)

        val forced = ProjectIndexCache.cached(uri, force = true) {
            opens++
            MapFileSource(beta)
        }
        assertEquals("force must reopen the folder", 2, opens)
        assertTrue(
            "the forced build must replace the cached code",
            forced.snapshot!!.files.any { it.path == "app/Other.kt" },
        )
    }

    @Test
    fun `a failed rebuild is reported against the folder that failed, not the cached one`() = runBlocking {
        val first = ProjectIndexCache.cached("content://vorv-test/gamma") { MapFileSource(beta) }
        assertNull(first.problem)
        assertNotNull(first.snapshot)

        val broken = ProjectIndexCache.cached("content://vorv-test/delta") {
            object : FileSource {
                override fun list(): List<FileMeta> = throw IllegalStateException("provider died")
                override fun read(meta: FileMeta): String? = null
            }
        }
        assertNull(broken.snapshot)
        assertTrue(broken.problem!!, broken.problem!!.contains("provider died"))

        val again = ProjectIndexCache.cached("content://vorv-test/gamma") { MapFileSource(beta) }
        assertNull("another folder's failure was attached to the cached folder", again.problem)
        assertNotNull(again.snapshot)
    }
}
