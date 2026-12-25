package host.vorv.knowledge

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonParser
import host.vorv.data.VorvDatabase
import host.vorv.data.entity.KnowledgeEntry
import host.vorv.llm.provider.ProviderRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The stored index: the owner's rule is that a lookup must not re-send every
 * note. These tests pin what actually goes over the wire — the notes once,
 * the question each time — and what a refusal looks like.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class MemoryMeaningIndexTest {

    /** Counts the texts sent, and gives car/vehicle and build/gradle one meaning each. */
    private class CountingEmbedder : Embedder {
        val calls = mutableListOf<List<String>>()
        val queryFlags = mutableListOf<Boolean>()

        private fun vector(text: String): FloatArray {
            val words = text.lowercase().split(Regex("[^a-z0-9]+")).toSet()
            val car = if (words.any { it in setOf("car", "vehicle", "drive", "driving") }) 1f else 0f
            val build = if (words.any { it in setOf("build", "gradle", "release", "compile", "variant") }) 1f else 0f
            return floatArrayOf(car, build, 0.01f)
        }

        override suspend fun model() = "fake-1"

        override suspend fun embed(texts: List<String>, query: Boolean): List<FloatArray> {
            calls += texts
            queryFlags += query
            return texts.map { vector(it) }
        }
    }

    private lateinit var db: VorvDatabase
    private lateinit var embedder: CountingEmbedder
    private lateinit var index: MemoryMeaningIndex

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, VorvDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        embedder = CountingEmbedder()
        index = MemoryMeaningIndex(db, embedder)
    }

    @After
    fun tearDown() = db.close()

    private suspend fun note(topic: String, content: String): KnowledgeEntry {
        val entry = KnowledgeEntry(
            topic = topic,
            content = content,
            source = "memory_write",
            citationType = "memory",
        )
        db.knowledgeDao().upsert(entry)
        return entry
    }

    @Test
    fun `the first lookup indexes the notes once, then sends only the question`() = runBlocking {
        note("car", "The car is a blue estate in the garage.")
        note("packaging", "Gradle fails on release variant when minify runs.")
        note("cat", "The cat sleeps on the warm laptop.")

        val first = index.search("my vehicle", 5)
        assertEquals("the car note answers a vehicle question", "car", first.first().first.topic)
        assertEquals("the three notes were embedded in one batch", 3, embedder.calls[0].size)
        assertEquals("the question is sent on its own", listOf("my vehicle"), embedder.calls[1])
        assertEquals("notes are passages, not questions", listOf(false, true), embedder.queryFlags)

        val second = index.search("my vehicle", 5)
        assertEquals("the car note is still found", "car", second.first().first.topic)
        assertEquals("no note is re-sent", 3, embedder.calls.size)
        assertEquals("only the question", listOf("my vehicle"), embedder.calls[2])
    }

    @Test
    fun `a changed note is embedded again, and the old text no longer matches`() = runBlocking {
        val entry = note("car", "The car is a blue estate in the garage.")
        assertTrue(index.search("my vehicle", 5).isNotEmpty())

        // Same id, new text: a correction edits the note in place. The topic
        // changes too, because the topic is part of what is embedded.
        db.knowledgeDao().upsert(
            entry.copy(topic = "van", content = "The van was sold last week."),
        )
        val hits = index.search("my vehicle", 5)
        assertTrue("the changed text must not answer the old meaning", hits.isEmpty())
        assertTrue(
            "the changed note was re-embedded",
            embedder.calls.drop(2).flatten().any { it.contains("van was sold") },
        )
    }

    @Test
    fun `a forgotten note cannot be returned`() = runBlocking {
        val entry = note("car", "The car is a blue estate in the garage.")
        assertTrue(index.search("my vehicle", 5).isNotEmpty())

        db.knowledgeDao().forget(entry.id)
        assertTrue("forgotten means gone from recall", index.search("my vehicle", 5).isEmpty())
    }
}

/**
 * The real cloud call: the owner's existing key, the provider's own address,
 * and an error that is reported as unavailable instead of as "no notes".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class CloudEmbedderTest {

    private val server = MockWebServer()

    @Before
    fun setUp() = server.start()

    @After
    fun tearDown() = server.shutdown()

    /** The real client is guarded; this test serves localhost, so inject one. */
    private fun embedder() = CloudEmbedder(
        client = okhttp3.OkHttpClient(),
        resolve = {
            CloudEmbedder.Route(
                apiKey = "test-key",
                baseUrl = server.url("/v1").toString().trimEnd('/'),
                provider = ProviderRegistry.orDefault(ProviderRegistry.DEFAULT_ID),
                model = "openai/text-embedding-3-small",
            )
        },
    )

    @Test
    fun `the request names the model and every text, and the reply keeps their order`() =
        runBlocking {
            server.enqueue(
                MockResponse().setBody(
                    """{"data":[{"embedding":[0.1,0.2]},{"embedding":[0.3,0.4]}]}""",
                ),
            )

            val vectors = embedder().embed(listOf("the car", "the vehicle"))

            assertEquals(2, vectors.size)
            assertEquals(0.1f, vectors[0][0], 0.0001f)
            assertEquals(0.3f, vectors[1][0], 0.0001f)

            val request = server.takeRequest()
            assertEquals("/v1/embeddings", request.path)
            assertEquals("Bearer test-key", request.getHeader("Authorization"))
            val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
            assertEquals("openai/text-embedding-3-small", body.get("model").asString)
            val input = body.getAsJsonArray("input")
            assertEquals(2, input.size())
            assertEquals("the car", input.get(0).asString)
        }

    @Test
    fun `a refused key is unavailable, not an empty result`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"no key"}"""))

        val failure = runCatching { embedder().embed(listOf("the car")) }.exceptionOrNull()

        assertTrue(
            "a 401 must be a named failure, not 'no notes': $failure",
            failure is MeaningUnavailable && (failure as MeaningUnavailable).reason.contains("401"),
        )
    }

    @Test
    fun `a reply with the wrong number of vectors is refused`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"data":[{"embedding":[0.1,0.2]}]}"""))

        val failure = runCatching { embedder().embed(listOf("a", "b")) }.exceptionOrNull()

        assertTrue(failure is MeaningUnavailable)
        assertTrue((failure as MeaningUnavailable).reason.contains("1 vectors for 2"))
    }

    @Test
    fun `an NVIDIA question is sent with input_type query`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"data":[{"embedding":[0.1,0.2]}]}"""))
        val nvidia = CloudEmbedder(
            client = okhttp3.OkHttpClient(),
            resolve = {
                CloudEmbedder.Route(
                    apiKey = "test-key",
                    baseUrl = server.url("/v1").toString().trimEnd('/'),
                    provider = ProviderRegistry.byIdOrCustom("nvidia", ""),
                    model = embeddingModelFor("nvidia"),
                )
            },
        )

        nvidia.embed(listOf("what is my bicycle code"), query = true)

        val body = JsonParser.parseString(server.takeRequest().body.readUtf8()).asJsonObject
        assertEquals("query", body.get("input_type").asString)
    }

    @Test
    fun `switching provider in Setup takes effect on the next embed`() = runBlocking {
        val oldServer = MockWebServer()
        oldServer.start()
        try {
            oldServer.enqueue(MockResponse().setBody("""{"data":[{"embedding":[0.1,0.2]}]}"""))
            // The old code caches the first route, so its second call would
            // read this reply from the old provider instead of the new one.
            oldServer.enqueue(MockResponse().setBody("""{"data":[{"embedding":[0.9,0.9]}]}"""))
            server.enqueue(MockResponse().setBody("""{"data":[{"embedding":[0.3,0.4]}]}"""))
            var switched = false
            val changing = CloudEmbedder(
                client = okhttp3.OkHttpClient(),
                resolve = {
                    if (!switched) {
                        CloudEmbedder.Route(
                            apiKey = "old-key",
                            baseUrl = oldServer.url("/v1").toString().trimEnd('/'),
                            provider = ProviderRegistry.byIdOrCustom("custom", "https://old.example/v1"),
                            model = "text-embedding-3-small",
                        )
                    } else {
                        CloudEmbedder.Route(
                            apiKey = "new-key",
                            baseUrl = server.url("/v1").toString().trimEnd('/'),
                            provider = ProviderRegistry.byIdOrCustom("nvidia", ""),
                            model = embeddingModelFor("nvidia"),
                        )
                    }
                },
            )

            changing.embed(listOf("first note"))
            switched = true
            val vectors = changing.embed(listOf("second note"))

            assertEquals("the next embed must use the newly selected provider", 0.3f, vectors[0][0], 0.0001f)
            assertEquals("the old provider was called only once", 1, oldServer.requestCount)
            assertEquals("Bearer new-key", server.takeRequest().getHeader("Authorization"))
        } finally {
            oldServer.shutdown()
        }
    }

    @Test
    fun `the NVIDIA route sends the current embedding model with an input type`() = runBlocking {
        assertEquals("nvidia/nemotron-3.5-embed-1b", embeddingModelFor("nvidia"))
        server.enqueue(MockResponse().setBody("""{"data":[{"embedding":[0.1,0.2]}]}"""))
        val nvidia = CloudEmbedder(
            client = okhttp3.OkHttpClient(),
            resolve = {
                CloudEmbedder.Route(
                    apiKey = "test-key",
                    baseUrl = server.url("/v1").toString().trimEnd('/'),
                    provider = ProviderRegistry.byIdOrCustom("nvidia", ""),
                    model = embeddingModelFor("nvidia"),
                )
            },
        )

        nvidia.embed(listOf("the bicycle code is river five"))

        val body = JsonParser.parseString(server.takeRequest().body.readUtf8()).asJsonObject
        assertEquals("nvidia/nemotron-3.5-embed-1b", body.get("model").asString)
        assertEquals("passage", body.get("input_type").asString)
    }
}
