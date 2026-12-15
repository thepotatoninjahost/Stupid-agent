package host.vorv.knowledge

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import host.vorv.llm.provider.BrainHttp
import host.vorv.llm.provider.Provider
import host.vorv.llm.provider.ProviderRegistry
import host.vorv.tools.NetworkGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Turns text into a list of numbers (an embedding) so two texts can be compared
 * by MEANING instead of by shared words.
 *
 * The owner's rule (docs/RULES.md): memory must be found by meaning; keyword
 * matching is how things are lost. The number lists come from the cloud key he
 * already saved, through the same provider the chat already uses — no new
 * account and no new key.
 */
interface Embedder {
    /** Names the vector space. Vectors from different models are never mixed. */
    suspend fun model(): String

    /** One list of numbers per input, in the same order. */
    suspend fun embed(texts: List<String>): List<FloatArray>
}

/** The embedding model each shipped route serves. */
fun embeddingModelFor(providerId: String): String = when (providerId) {
    // 0.9.51: the default route is NVIDIA now. Its build API serves this
    // embedding model; OpenRouter keeps the OpenAI one it already served.
    "nvidia" -> "nvidia/llama-3.2-nv-embedqa-1b-v2"
    "openrouter" -> "openai/text-embedding-3-small"
    "huggingface" -> "BAAI/bge-m3"
    // A custom address that speaks the OpenAI format usually serves this name
    // (llama.cpp, vLLM, LM Studio). If it does not, recall falls back to words
    // and says so — nothing is guessed at silently.
    else -> "text-embedding-3-small"
}

/**
 * [Embedder] over the owner's provider's `/embeddings` endpoint.
 *
 * [resolve] is called once per process and returns the route to use, or null
 * when no key is saved. Resolving lazily matters because the tool roster is
 * built before the owner's settings have been read.
 *
 * Cost: one HTTP request per [embed] call. The index batches notes, so writing
 * a note costs one request and a lookup costs one request.
 */
class CloudEmbedder(
    private val resolve: suspend () -> Route?,
    private val client: OkHttpClient = shared,
) : Embedder {

    data class Route(
        val apiKey: String,
        val baseUrl: String,
        val provider: Provider,
        val model: String,
    )

    @Volatile
    private var cached: Route? = null

    private suspend fun route(): Route? = cached ?: resolve()?.also { cached = it }

    override suspend fun model(): String =
        route()?.model ?: throw MeaningUnavailable("no cloud key is saved")

    override suspend fun embed(texts: List<String>): List<FloatArray> =
        withContext(Dispatchers.IO) {
            if (texts.isEmpty()) return@withContext emptyList()
            val route = route() ?: throw MeaningUnavailable("no cloud key is saved")
            val url = ProviderRegistry.embeddingsUrl(route.baseUrl)
            val body = JsonObject().apply {
                addProperty("model", route.model)
                addProperty("encoding_format", "float")
                add("input", JsonArray().apply { texts.forEach { add(it) } })
            }.toString()
            val request = BrainHttp.applyAuth(
                Request.Builder().url(url),
                route.provider,
                route.apiKey,
            )
                .addHeader("Content-Type", "application/json")
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()

            try {
                client.newCall(request).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        throw MeaningUnavailable("HTTP ${response.code}: ${text.take(200)}")
                    }
                    val data = host.vorv.tools.Attempt.of("reading the embeddings reply") {
                        JsonParser.parseString(text).asJsonObject.getAsJsonArray("data")
                    } ?: throw MeaningUnavailable("the provider returned no vectors")
                    if (data.size() != texts.size) {
                        throw MeaningUnavailable(
                            "the provider returned ${data.size()} vectors for ${texts.size} texts",
                        )
                    }
                    data.map { element ->
                        val array = host.vorv.tools.Attempt.of("reading one vector") {
                            element.asJsonObject.getAsJsonArray("embedding")
                        } ?: throw MeaningUnavailable("a vector had no numbers")
                        if (array.size() == 0) throw MeaningUnavailable("a vector had no numbers")
                        FloatArray(array.size()) { i -> array.get(i).asFloat }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: MeaningUnavailable) {
                throw e
            } catch (e: Exception) {
                throw MeaningUnavailable(e.message ?: e.javaClass.simpleName)
            }
        }

    companion object {
        /** 20 s covers a slow mobile network; a lookup is useless after that. */
        private val shared: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .dns(NetworkGuard.PublicDns)
            .followRedirects(false)
            .build()
    }
}
