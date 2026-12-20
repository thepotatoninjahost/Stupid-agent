package host.vorv.knowledge

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.gson.JsonObject
import host.vorv.AgentViewModel
import host.vorv.data.SecretsStore
import host.vorv.data.VorvDatabase
import host.vorv.data.VorvPrefs
import host.vorv.data.entity.KnowledgeNodeEntity
import host.vorv.llm.ModelRepository
import host.vorv.tools.MemoryWebTool
import host.vorv.tools.Tool
import host.vorv.tools.ToolContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * Rule 3 (docs/RULES.md): association by nearness, meaning-based seeding and
 * relatedness in `memory_web`, and recombination across unrelated notes.
 *
 * The new pieces are reached by reflection so this test compiles and FAILS on
 * the old code (where the old token/keyword path runs and finds nothing).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class KnowledgeWebRule3Test {

    private val base: Context = ApplicationProvider.getApplicationContext()
    private val sandbox = SandboxContext(base, ROOT)
    private lateinit var db: VorvDatabase
    private val embedder = ConceptEmbedder()
    private val ctx = ToolContext(taskId = "t", iteration = 1, workspaceUri = null, confirm = null)

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        WorkManagerTestInitHelper.initializeTestWorkManager(base)
        db = Room.inMemoryDatabaseBuilder(base, VorvDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    /**
     * Two axes of meaning: watercraft/outdoors and finance. The notes used
     * below share no word across the first pair, and the finance note is
     * unrelated to the water notes.
     */
    private class ConceptEmbedder : Embedder {
        override suspend fun model() = "rule3-fake-1"

        override suspend fun embed(texts: List<String>, query: Boolean): List<FloatArray> =
            texts.map { text ->
                val words = text.lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }.toSet()
                val water = if (words.any {
                        it in setOf(
                            "kayak", "boathouse", "canoe", "trip", "sunrise", "watercraft",
                            "water", "boat", "paddling", "gear", "lake",
                        )
                    }) 1f else 0f
                val finance = if (words.any { it in setOf("quarterly", "tax", "filings", "april") }) 1f else 0f
                floatArrayOf(water, finance, 0.01f)
            }
    }

    private fun waterNote() = KnowledgeNodeEntity(
        kind = "fact",
        topic = "kayak",
        content = "My kayak is kept in the boathouse.",
        source = "memory_write",
        salience = 0.9f,
    )

    private fun canoeNote() = KnowledgeNodeEntity(
        kind = "fact",
        topic = "canoe",
        content = "The canoe trip starts at sunrise.",
        source = "memory_write",
        salience = 0.9f,
    )

    private fun taxNote() = KnowledgeNodeEntity(
        kind = "fact",
        topic = "tax",
        content = "Quarterly tax filings are due in April.",
        source = "memory_write",
        salience = 0.9f,
    )

    /** Null on the old tree, where the meaning service does not exist yet. */
    private fun webMeaningOrNull(): Any? {
        val cls = try {
            Class.forName("host.vorv.knowledge.KnowledgeWebMeaning")
        } catch (_: ClassNotFoundException) {
            return null
        }
        val ctor = cls.constructors.firstOrNull { c ->
            c.parameterCount == 2 &&
                c.parameterTypes[0] == VorvDatabase::class.java &&
                c.parameterTypes[1].isInstance(embedder)
        } ?: return null
        return ctor.newInstance(db, embedder)
    }

    private fun learner(meaning: Any?): MemoryLearner {
        val ctor = if (meaning != null) {
            MemoryLearner::class.java.constructors.firstOrNull { c ->
                c.parameterCount == 3 && c.parameterTypes[2].isInstance(meaning)
            }
        } else null
        return if (ctor != null) {
            ctor.newInstance(db.knowledgeGraphDao(), db.knowledgeDao(), meaning) as MemoryLearner
        } else {
            MemoryLearner(db.knowledgeGraphDao(), db.knowledgeDao())
        }
    }

    private fun webTool(meaning: Any?): Tool {
        val cls = MemoryWebTool::class.java
        val ctor = if (meaning != null) {
            cls.constructors.firstOrNull { c ->
                c.parameterCount == 2 && c.parameterTypes[1].isInstance(meaning)
            }
        } else null
        return if (ctor != null) {
            ctor.newInstance(db.knowledgeGraphDao(), meaning) as Tool
        } else {
            cls.constructors.first { it.parameterCount == 1 }.newInstance(db.knowledgeGraphDao()) as Tool
        }
    }

    private fun viewModel(): AgentViewModel {
        val prefs = VorvPrefs(sandbox)
        val secrets = SecretsStore(
            base,
            base.getSharedPreferences("rule3-test-secrets-${System.nanoTime()}", Context.MODE_PRIVATE),
        )
        val ctor = AgentViewModel::class.java.constructors.firstOrNull { c ->
            c.parameterCount == 6 && c.parameterTypes[5].isInstance(embedder)
        }
        val vm = if (ctor != null) {
            ctor.newInstance(db, prefs, secrets, ModelRepository(sandbox), sandbox, embedder) as AgentViewModel
        } else {
            AgentViewModel(db, prefs, secrets, ModelRepository(sandbox), sandbox)
        }
        // Only the prompt builder is under test here. Stop the boot collectors
        // before they touch the arm64 GenieX SDK, which has no JVM library.
        vm.viewModelScope.cancel()
        return vm
    }

    private fun close(vm: AgentViewModel) {
        vm.viewModelScope.cancel()
        runBlocking { vm.viewModelScope.coroutineContext[Job]?.join() }
    }

    @Test
    fun `meaning nearness seeds the real agent prompt when no word matches`() = runBlocking {
        db.knowledgeGraphDao().upsertNode(waterNote())
        val vm = viewModel()
        try {
            val prompt = vm.buildPromptWithContext("where is my watercraft", localEngine = false)
            assertTrue(
                "a node with no shared word must wake by meaning in the real prompt:\n$prompt",
                prompt.contains("My kayak is kept in the boathouse."),
            )
        } finally {
            close(vm)
        }
    }

    @Test
    fun `learner links related notes by meaning with zero shared words`() = runBlocking {
        val meaning = webMeaningOrNull()
        val learner = learner(meaning)
        learner.ingestUserMessage("Remember that my kayak is kept in the boathouse.")
        learner.ingestUserMessage("Remember that the canoe trip starts at sunrise.")

        val dao = db.knowledgeGraphDao()
        val a = dao.activeNodes().first { it.content.contains("boathouse") }
        val b = dao.activeNodes().first { it.content.contains("sunrise") }
        val sentenceA = a.content.removePrefix("Operator taught: ")
        val sentenceB = b.content.removePrefix("Operator taught: ")
        val tokensA = KnowledgeGraph.tokenize(sentenceA).toSet()
        val tokensB = KnowledgeGraph.tokenize(sentenceB).toSet()
        assertEquals("this pair must share no token for the test to mean anything", emptySet<String>(), tokensA.intersect(tokensB))

        val edge = dao.recentEdges(100).firstOrNull { e ->
            e.relation == "related" &&
                ((e.fromId == a.id && e.toId == b.id) || (e.fromId == b.id && e.toId == a.id))
        }
        assertTrue("the learner must wire these two notes by meaning nearness, not words", edge != null)
        assertTrue("the nearness edge needs a real weight: ${edge!!.weight}", edge.weight >= 0.35f)
    }

    @Test
    fun `memory_web query finds by meaning and shows a near note with zero shared words`() = runBlocking {
        val dao = db.knowledgeGraphDao()
        dao.upsertNode(waterNote())
        dao.upsertNode(canoeNote())
        val tool = webTool(webMeaningOrNull())
        val result = tool.run(
            JsonObject().apply {
                addProperty("action", "query")
                addProperty("q", "where is my watercraft")
            },
            ctx,
        )
        assertTrue("query must succeed: ${result.error}", result.ok)
        assertTrue("the meaning match must be found with no shared word:\n${result.output}", result.output.contains("boathouse"))
        assertTrue("meaning relatedness must show the no-shared-word near note:\n${result.output}", result.output.contains("--near("))
        assertTrue("the near note must be shown:\n${result.output}", result.output.contains("sunrise") || result.output.contains("canoe"))
        assertTrue("the method must be visible, not hidden:\n${result.output}", result.output.contains("meaning "))
    }

    @Test
    fun `learner records a recombines edge across unrelated notes`() = runBlocking {
        val meaning = webMeaningOrNull()
        val learner = learner(meaning)
        learner.ingestUserMessage("Remember that my kayak is kept in the boathouse.")
        learner.ingestUserMessage("Remember that quarterly tax filings are due in April.")

        val dao = db.knowledgeGraphDao()
        val water = dao.activeNodes().first { it.content.contains("boathouse") }
        val tax = dao.activeNodes().first { it.content.contains("April") }
        val edge = dao.recentEdges(100).firstOrNull { e ->
            e.relation == "recombines" &&
                ((e.fromId == water.id && e.toId == tax.id) || (e.fromId == tax.id && e.toId == water.id))
        }
        assertTrue("unrelated notes must get a recombines edge by meaning distance", edge != null)
        assertTrue("a recombination bridge must be weak: ${edge!!.weight}", edge.weight <= 0.25f)
    }

    @Test
    fun `real agent prompt carries a recombination pair of unrelated notes`() = runBlocking {
        val dao = db.knowledgeGraphDao()
        dao.upsertNode(waterNote())
        dao.upsertNode(taxNote())
        val vm = viewModel()
        try {
            val prompt = vm.buildPromptWithContext(
                "combine my kayak note with the quarterly tax filings",
                localEngine = false,
            )
            assertTrue("the prompt must label the recombination:\n$prompt", prompt.contains("Recombination"))
            assertTrue("both real notes must be carried into the pair:\n$prompt", prompt.contains("My kayak is kept in the boathouse."))
            assertTrue("both real notes must be carried into the pair:\n$prompt", prompt.contains("Quarterly tax filings are due in April."))
        } finally {
            close(vm)
        }
    }

    private class SandboxContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = dir("files")
        override fun getNoBackupFilesDir(): File = dir("no_backup")
        override fun getCacheDir(): File = dir("cache")
        override fun getDir(name: String, mode: Int): File = dir("app_$name")
        override fun getDatabasePath(name: String): File = dir("databases").resolve(name)
        private fun dir(name: String): File = File(root, name).apply { mkdirs() }
    }

    private companion object {
        val ROOT: File = Files.createTempDirectory("vorv-rule3-web").toFile()
    }
}
