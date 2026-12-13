package host.vorv.appbuild

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import host.vorv.agent.ConsentDecision
import host.vorv.tools.ToolContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * A model layout that is well-formed but binds no list would compile and then
 * crash when the screen opens. The job must name the file and the missing id,
 * before the build, and it must not install anything.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LayoutBindingTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    private val planJson = """
        {"name":"Notes","slug":"binding_notes","screens":[
          {"id":"home","title":"My notes"},
          {"id":"add","title":"New note"},
          {"id":"detail","title":"One note"},
          {"id":"extra_1","title":"About"}],
         "data_fields":["title","body"],
         "files":["Screens.kt","res/layout/activity_home.xml"]}
    """.trimIndent()

    @Test
    fun `a layout with a renamed list id stops the job and names it`() = runBlocking {
        val work = Files.createTempDirectory("layout-binding").toFile()
        var built = false
        val reply = """
            === FILE: Screens.kt ===
            package host.vorv.app
            object Screens
            === FILE: res/layout/activity_home.xml ===
            <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                android:orientation="vertical"
                android:layout_width="match_parent"
                android:layout_height="match_parent">
                <TextView android:id="@+id/title" android:layout_width="wrap_content" android:layout_height="wrap_content"/>
                <LinearLayout android:id="@+id/itemList" android:layout_width="match_parent" android:layout_height="wrap_content"/>
                <LinearLayout android:id="@+id/nav" android:layout_width="match_parent" android:layout_height="wrap_content"/>
                <Button android:id="@+id/add" android:layout_width="wrap_content" android:layout_height="wrap_content"/>
            </LinearLayout>
        """.trimIndent()

        val job = AppJob(
            context = context,
            projectsRoot = File(work, "projects"),
            sentence = "make me a notes app",
            keyFor = { "" },
            ctx = ToolContext(taskId = "binding", iteration = 0, workspaceUri = null) { ConsentDecision.ALLOWED },
            onCard = { },
            model = { prompt ->
                when {
                    prompt.contains("Return ONLY this JSON shape") -> planJson
                    prompt.contains(AppJob.WRITE_MARKER) -> reply
                    else -> null
                }
            },
            builder = { _, _ ->
                built = true
                error("a layout that would crash must not reach the builder")
            },
            tester = { _, _ -> error("nothing may be installed") },
        )

        val card = job.run()

        assertTrue("the missing id must be named: '${card.note}'", card.note.contains("list"))
        assertTrue("the file must be named: '${card.note}'", card.note.contains("res/layout/activity_home.xml"))
        assertTrue("the card must say it stopped: '${card.note}'", card.note.contains("I stopped"))
        assertEquals("nothing may be called built", "", card.built)
        assertTrue("no build may run", !built)
    }
}
