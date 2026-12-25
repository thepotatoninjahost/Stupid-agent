package host.vorv.llm.provider

import host.vorv.llm.Llm
import host.vorv.llm.LlmHttpException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * When one model at a working door is refused, the door must still answer on
 * another of its models, the bad model must be remembered (not retried), and
 * the door must NOT be taken out of service. This is the "skip a model that is
 * refused, do not skip the door" rule proven end to end.
 */
class ProviderChainModelRestTest {

    private val door = "nvidia"
    private val deadModel = "nvidia/model-that-is-gone"
    private val liveModel = "nvidia/model-that-answers"

    private fun chain(router: ProviderRouter) = ProviderChainLlm(
        routes = listOf(
            ProviderChainLlm.Route(
                providerId = door,
                label = "NVIDIA · $deadModel",
                baseUrl = "https://example.invalid/v1",
                apiKey = "key-nvidia",
                modelId = deadModel,
                alternateModels = listOf(liveModel),
            ),
        ),
        router = router,
        engineFor = { route ->
            object : Llm {
                override val label = route.label
                override suspend fun step(
                    messages: List<Llm.Message>,
                    tools: List<Llm.ToolSpec>,
                ): Llm.LlmResponse =
                    if (route.modelId == deadModel) {
                        throw LlmHttpException(404, """{"error":"no such model"}""")
                    } else {
                        Llm.LlmResponse.Text("the live model answered", done = true)
                    }
            }
        },
    )

    @Test
    fun `a 404 on one model rests only that model and the door's next model answers`() = runBlocking {
        val router = ProviderRouter()
        val chain = chain(router)

        val response = chain.step(listOf(Llm.Message("user", "hi")), emptyList())

        assertEquals("the live model answered", (response as Llm.LlmResponse.Text).content)
        assertEquals("NVIDIA · $liveModel", chain.answeredBy)
        assertTrue("the dead model is put to rest", router.isModelResting(door, deadModel))
        assertFalse("the door itself must not be rested", router.isResting(door))
    }

    @Test
    fun `a model already at rest is skipped and the door's live model is tried first`() {
        val router = ProviderRouter()
        router.recordModel(door, deadModel, 404)

        val live = chain(router).routesForThisStep()

        assertEquals("the door is still offered", 1, live.size)
        assertEquals("the resting model is not the first one tried", liveModel, live.first().modelId)
    }

    @Test
    fun `when every model at the door is resting the door is left out, not rested`() {
        val router = ProviderRouter()
        router.recordModel(door, deadModel, 404)
        router.recordModel(door, liveModel, 404)

        val live = chain(router).routesForThisStep()

        assertTrue("no live model at this door: ${live.map { it.modelId }}", live.isEmpty())
        assertFalse("the door itself is not in a rest", router.isResting(door))
    }
}
