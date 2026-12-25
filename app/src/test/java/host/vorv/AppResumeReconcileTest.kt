package host.vorv

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import host.vorv.data.SecretsStore
import host.vorv.data.VorvDatabase
import host.vorv.data.VorvPrefs
import host.vorv.data.entity.AgentTask
import host.vorv.data.entity.ChatMessageEntity
import host.vorv.llm.BrainState
import host.vorv.llm.EngineRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * Order 9 residual: after a resume, the older chat card and task row must show
 * what really happened. The job state and the APK are the only sources.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppResumeReconcileTest {

    private val base: Context = ApplicationProvider.getApplicationContext()
    private val sandbox = SandboxContext(base, ROOT)
    private lateinit var db: VorvDatabase
    private lateinit var vm: AgentViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        WorkManagerTestInitHelper.initializeTestWorkManager(base)
        BrainState.resetForTest()
        db = Room.inMemoryDatabaseBuilder(base, VorvDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        if (::vm.isInitialized) {
            vm.viewModelScope.cancel()
            runBlocking {
                withTimeout(3_000) {
                    vm.viewModelScope.coroutineContext[kotlinx.coroutines.Job]?.join()
                }
            }
        }
        db.close()
        Dispatchers.resetMain()
        BrainState.resetForTest()
    }

    private fun await(what: String, timeoutMs: Long = 5_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(20)
        }
        return condition()
    }

    @Test
    fun `a boot resume updates the old failed row and stale card in place`() = runBlocking {
        val sentence = "Build me a Workout Tracker app with eight screens"
        val planJson = """
            {"name":"Workout Tracker","slug":"resume_reconciled","screens":[
              {"id":"home","title":"Workouts","role":"home"},
              {"id":"add","title":"Log Session","role":"add"}],
             "data_fields":["kind","name","sets","reps"],
             "files":["Screens.kt","res/layout/activity_home.xml","res/layout/activity_add.xml"]}
        """.trimIndent()
        val plan = (host.vorv.appbuild.AppPlan.parse(planJson, requireRoles = true)
            as host.vorv.appbuild.AppPlan.Result.Ok).plan
        val projects = File(sandbox.filesDir, "computer/projects").apply { mkdirs() }
        val project = File(projects, plan.slug).apply { mkdirs() }
        val apk = File(project, "app.apk")
        apk.writeBytes("APK-RESUME-RECONCILE-0123456789".toByteArray())
        val done = host.vorv.appbuild.JobSteps.forPlan(plan).map { step ->
            when (step.id) {
                "build" -> step.copy(status = host.vorv.appbuild.StepStatus.DONE, attempts = 1, note = "built in 1 build(s); host.vorv.app.resume_reconciled")
                "test" -> step.copy(status = host.vorv.appbuild.StepStatus.DONE, attempts = 1, note = "12 of 12 steps passed on host.vorv.app.resume_reconciled · checked in one run")
                else -> step.copy(status = host.vorv.appbuild.StepStatus.DONE, attempts = 1, note = "already done")
            }
        }
        val state = host.vorv.appbuild.JobState(
            sentence = sentence,
            planJson = plan.json(),
            steps = done,
            madeFiles = plan.files.toSet().map { it.replace("res/layout/", "res/layout/") }.toSet() + "app-plan.json",
            modelFiles = plan.files.toSet(),
            consentGiven = true,
            finished = false,
        )
        assertTrue(host.vorv.appbuild.JobStore.save(project, state))

        val oldTask = AgentTask(
            prompt = sentence,
            status = "failed",
            createdAt = 1000L,
            startedAt = 1000L,
            completedAt = 2000L,
            error = "App build\nBuilt: not yet\nTested: not yet",
        )
        db.taskDao().insert(oldTask)
        db.chatMessageDao().insert(
            ChatMessageEntity(id = "old-user", ts = 1000L, role = "user", content = sentence, citationsJson = "[]"),
        )
        db.chatMessageDao().insert(
            ChatMessageEntity(
                id = "old-card",
                ts = 2000L,
                role = "assistant",
                content = "App build\nRead: new app\nPlan: Workout Tracker\nWrote: 3 of 3 files written\nBuilt: not yet\nTested: not yet",
                citationsJson = "[]",
            ),
        )

        val prefs = VorvPrefs(sandbox)
        val secrets = SecretsStore(
            base,
            base.getSharedPreferences("resume-reconcile-secrets", Context.MODE_PRIVATE),
        )
        vm = AgentViewModel(db, prefs, secrets, EngineRepository(), sandbox)

        // Wait for the WHOLE outcome, not just the task row. The resume writes
        // the row and the job state first and rewrites the old chat card a
        // moment later; on a loaded CI runner the card write can land after the
        // row/job are already "finished". Waiting only on the row used to let
        // the later card assertion run in that gap and flake (the "Built: not
        // yet" failure in run 51831461773). This waits until the card — both
        // the stored one and the live chat — is repaired too, then asserts.
        val settled = await("the resumed job finishes and repairs the old row and card", timeoutMs = 10_000) {
            val row = runBlocking { db.taskDao().get(oldTask.id) }
            val saved = host.vorv.appbuild.JobStore.load(project)
            val card = runBlocking {
                db.chatMessageDao().loadRecent().firstOrNull { it.id == "old-card" }
            }
            val live = vm.state.value.messages.firstOrNull { it.id == "old-card" }
            row?.status == "completed" &&
                saved?.finished == true &&
                card != null && !card.content.contains("Built: not yet") &&
                live != null && !live.content.contains("Built: not yet")
        }
        assertTrue("the resumed job did not finish and repair the old row and card", settled)

        val rows = db.taskDao().observeRecent(50).first().filter { it.prompt == sentence }
        assertEquals("resume must reuse the old row, not add a second one", 1, rows.size)
        val row = rows.single()
        assertEquals("completed", row.status)
        assertTrue("the row summary must show the real APK: ${row.summary}", row.summary.orEmpty().contains("Built: app.apk, ${apk.length()} bytes"))
        assertTrue("the row summary must show the passed test: ${row.summary}", row.summary.orEmpty().contains("12 of 12 steps passed"))
        assertEquals(null, row.error)

        val card = db.chatMessageDao().loadRecent().first { it.id == "old-card" }
        assertFalse("the old card must not still say 'Built: not yet'", card.content.contains("Built: not yet"))
        assertTrue("the old card must now show the saved APK: ${card.content}", card.content.contains("Built: app.apk, ${apk.length()} bytes"))
        assertTrue("the old card must now show the passed test: ${card.content}", card.content.contains("12 of 12 steps passed"))
        val live = vm.state.value.messages.firstOrNull { it.id == "old-card" }
        assertTrue("the live chat must also show the corrected card", live != null && live.content.contains("12 of 12 steps passed"))
        val after = requireNotNull(host.vorv.appbuild.JobStore.load(project))
        assertTrue(after.finished)
        assertEquals("", after.question)
    }

    @Test
    fun `stale card finder looks past a later resend to the earlier card`() {
        val oldCard = ChatMessage(id = "card", role = "assistant", content = "App build\nBuilt: not yet\nTested: not yet")
        val messages = listOf(
            ChatMessage(id = "u1", role = "user", content = "build me an app"),
            oldCard,
            ChatMessage(id = "u2", role = "user", content = "build me an app"),
        )
        val found = host.vorv.appbuild.AppResumeReconcile.staleCardsFor(messages, "build me an app")
        assertEquals(listOf("card"), found.map { it.id })
        val real = oldCard.copy(content = "App build\nBuilt: app.apk, 100 bytes\nTested: 5 of 5 steps passed")
        assertTrue(host.vorv.appbuild.AppResumeReconcile.staleCardsFor(listOf(messages[0], real), "build me an app").isEmpty())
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
        val ROOT: File = Files.createTempDirectory("vorv-resume-reconcile").toFile()
    }
}
