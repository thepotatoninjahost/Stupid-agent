package host.vorv.llm.provider

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The provider's own model list is the only authority on which model ids exist
 * there. These tests pin the parsing and the "did you mean" that turns a
 * retired id into a usable one instead of "LLM error: HTTP 404".
 */
class ModelCatalogTest {

    private val catalog = ModelCatalog()

    // A-181: only the `data` envelope was ever parsed. These are the other
    // three shapes parseStrict accepts, plus the name-only entry.
    @Test
    fun `a bare array, a models envelope and a name-only entry are readable`() {
        assertEquals(
            listOf("a", "b"),
            catalog.parseStrict("""[{"id":"a"},{"id":"b"}]""")!!.map { it.id },
        )
        assertEquals(
            listOf("a"),
            catalog.parseStrict("""{"models":[{"id":"a"}]}""")!!.map { it.id },
        )
        assertEquals(
            listOf("name-only"),
            catalog.parseStrict("""{"data":[{"name":"name-only"}]}""")!!.map { it.id },
        )
    }

    @Test
    fun `l2 the default client goes through the network guard`() = runBlocking {
        // localhost resolves through OkHttp's Dns; with the guard as the
        // default it throws before any connection is attempted.
        val p = Provider.custom("http://localhost:1")
        val listing = ModelCatalog().fetch(p, apiKey = "")
        val error = listing.error.orEmpty()
        assertTrue("error was: $error", error.contains("Vorv network guard"))
    }

    @Test
    fun `l2 the default client refuses a redirect and names it`() = runBlocking {
        val server = okhttp3.mockwebserver.MockWebServer()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                return if (request.path == "/models") {
                    okhttp3.mockwebserver.MockResponse()
                        .setResponseCode(307)
                        .addHeader("Location", "/target")
                } else {
                    okhttp3.mockwebserver.MockResponse().setBody("""{"data":[{"id":"target"}]}""")
                }
            }
        }
        server.start()
        try {
            val base = server.url("/").toString().trimEnd('/')
            val p = Provider.custom(base)
            // The default client's guard refuses loopback (proved above), so
            // this test injects a loopback-capable client to reach the wire
            // and prove the catalog refuses the redirect on ANY client.
            val localClient = OkHttpClient.Builder()
                .dns { listOf(java.net.InetAddress.getLoopbackAddress()) }
                .build()
            val listing = ModelCatalog(localClient).fetch(p, apiKey = "")
            val error = listing.error.orEmpty()
            assertTrue("error was: $error", error.contains("/target") && error.contains("redirects are refused"))
            // The redirect must not have been followed.
            var paths = mutableListOf<String>()
            while (true) {
                val r = server.takeRequest(200, java.util.concurrent.TimeUnit.MILLISECONDS) ?: break
                paths.add(r.path!!)
            }
            assertEquals(listOf("/models"), paths)
        } finally {
            server.shutdown()
        }
    }

    /**
     * #95: the model-list request hardcoded `Authorization: Bearer`, ignoring
     * the provider's authStyle, so x-api-key / api-key providers answered as
     * if they had no models.
     */
    @Test
    fun `the model list uses the provider's own auth style`() = runBlocking {
        val server = okhttp3.mockwebserver.MockWebServer()
        server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("""{"data":[]}"""))
        server.start()
        try {
            val base = server.url("/").toString().trimEnd('/')
            val p = Provider.custom(base).copy(authStyle = Provider.AuthStyle.X_API_KEY)
            val localClient = OkHttpClient.Builder()
                .dns { listOf(java.net.InetAddress.getLoopbackAddress()) }
                .build()
            ModelCatalog(localClient).fetch(p, apiKey = "secret-key")

            val request = server.takeRequest()
            assertEquals("secret-key", request.getHeader("x-api-key"))
            assertNull("the wrong header must not be sent too", request.getHeader("Authorization"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `reads the openai models shape`() {
        val body = """
            {"object":"list","data":[
              {"id":"bloom-7b","context_length":200000,"pricing":{"prompt":"0.0001"}},
              {"id":"acorn-1b"},
              {"id":"cedar-3b"}
            ]}
        """.trimIndent()
        val ids = catalog.parseStrict(body)!!.map { it.id }
        // Sorted by id: the chips are easier to scan, and order is not the API's.
        assertEquals(listOf("acorn-1b", "bloom-7b", "cedar-3b"), ids)
    }

    @Test
    fun `a free model is marked free, a priced or unpriced one is not`() {
        val body = """
            {"data":[
              {"id":"zero","context_length":1000,"pricing":{"prompt":"0","completion":"0.0"}},
              {"id":"paid","pricing":{"prompt":"0.00000012","completion":"0.0000008"}},
              {"id":"unknown"},
              {"id":"half","pricing":{"prompt":"0","completion":"0.5"}}
            ]}
        """.trimIndent()
        val byId = catalog.parseStrict(body)!!.associateBy { it.id }
        assertTrue(byId.getValue("zero").free)
        assertFalse(byId.getValue("paid").free)
        assertFalse(byId.getValue("unknown").free)
        assertFalse(byId.getValue("half").free)
        assertEquals(1000L, byId.getValue("zero").contextLength)
    }

    @Test
    fun `an unreadable list is null, an empty one is empty, and neither crashes`() {
        assertEquals(emptyList<ModelCatalog.Entry>(), catalog.parseStrict("""{"data":null}"""))
        assertEquals(emptyList<ModelCatalog.Entry>(), catalog.parseStrict("{}"))
        // Not a list at all: null, so the caller can say so instead of "no models".
        assertNull(catalog.parseStrict("<html>gateway</html>"))
        assertNull(catalog.parseStrict(""))
        assertNull(catalog.parseStrict("""{"data":[{"id":"a"}"""))
        // An error body with HTTP 200 is a failure, not a fresh empty listing.
        assertNull(catalog.parseStrict("""{"error":{"message":"upstream unavailable"}}"""))
        assertNull(catalog.parseStrict("""{"data":"unavailable"}"""))
        // An entry with no id is useless and must not become an empty chip.
        assertEquals(listOf("a"), catalog.parseStrict("""{"data":[{"id":"a"},{"context_length":1}]}""")!!.map { it.id })
    }

    @Test
    fun `a listing body over the cap is cut, not read whole`() = runBlocking {
        // A server (or a proxy having a bad day) that streams a huge body must
        // not be able to fill the heap: the read stops at MAX_LISTING_BYTES,
        // and the truncation shows up as an honest parse error.
        val server = okhttp3.mockwebserver.MockWebServer()
        val pad = "x".repeat((ModelCatalog.MAX_LISTING_BYTES * 2))
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
                okhttp3.mockwebserver.MockResponse().setBody("""{"data":[{"id":"m"}],"pad":"$pad"}""")
        }
        server.start()
        try {
            val base = server.url("/").toString().trimEnd('/')
            val localClient = OkHttpClient.Builder()
                .dns { listOf(java.net.InetAddress.getLoopbackAddress()) }
                .build()
            val listing = ModelCatalog(localClient).fetch(Provider.custom(base), apiKey = "")
            assertTrue("a cut body must not parse as a success", listing.error != null)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a mistyped model finds the real one`() {
        val entries = listOf("coder-large", "coder-small", "qwen3-coder-480b", "deepseek-chat")
            .map { ModelCatalog.Entry(it) }
        assertEquals("coder-large", catalog.closest("coder-larg", entries).first())
        assertEquals("qwen3-coder-480b", catalog.closest("qwen3-coder", entries).first())
        assertEquals("deepseek-chat", catalog.closest("deepseak-chat", entries).first())
    }

    @Test
    fun `nothing similar returns nothing rather than a wrong guess`() {
        val entries = listOf(ModelCatalog.Entry("coder-large"))
        assertTrue(catalog.closest("totally-unrelated-xyz", entries).isEmpty())
    }

    @Test
    fun `cache is per provider and reports its age`() {
        var now = 1_000_000L
        val c = ModelCatalog(clock = { now })
        val p = ProviderRegistry.byId(ProviderRegistry.DEFAULT_ID)!!
        c.rememberForTest(ModelCatalog.Listing(p.id, listOf(ModelCatalog.Entry("m")), now))
        assertEquals(1, c.cached(p.id)?.entries?.size)
        assertTrue(c.isFresh(p.id))
        now += 25 * 60 * 60_000L
        assertTrue("a day-old list must not be treated as current", !c.isFresh(p.id))
        assertEquals(null, c.cached("other"))
    }
}
