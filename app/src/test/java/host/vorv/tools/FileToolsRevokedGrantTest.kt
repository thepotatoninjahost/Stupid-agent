package host.vorv.tools

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

/**
 * A-15: every SAF provider call used to sit outside the tools' try/catch.
 * `TreeDocumentFile.listFiles()` and `findFile()` catch the provider failure
 * themselves and log "Failed query", so a revoked grant came back as an empty
 * folder or a missing file — two false statements — while file_write let the
 * SecurityException escape `run()`.
 *
 * This provider refuses every call the way the framework does once the grant
 * is gone (`SecurityException` from the resolver). The three tools must answer
 * with a failed result that tells the model to have the folder picked again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class FileToolsRevokedGrantTest {

    private val authority = "host.vorv.test.revoked"
    private val tree = "content://$authority/tree/primary%3ADocuments"

    @Before
    fun revokeTheGrant() {
        ShadowContentResolver.registerProviderInternal(
            authority,
            object : ContentProvider() {
                private fun denial(): Nothing =
                    throw SecurityException("Permission Denial: opening provider $authority")

                override fun onCreate(): Boolean = true
                override fun query(
                    uri: Uri,
                    projection: Array<out String>?,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                    sortOrder: String?,
                ): Cursor? = denial()

                override fun getType(uri: Uri): String = "vnd.android.document/directory"

                override fun insert(uri: Uri, values: ContentValues?): Uri? = denial()
                override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = denial()
                override fun update(
                    uri: Uri,
                    values: ContentValues?,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                ): Int = denial()
            },
        )
    }

    private fun context() = ToolContext(taskId = "t", iteration = 1, workspaceUri = tree)

    private fun input(vararg pairs: Pair<String, String>) = JsonObject().apply {
        for ((k, v) in pairs) addProperty(k, v)
    }

    @Test
    fun `file_list says the grant is gone instead of reporting an empty folder`() = runBlocking {
        val result = FileListTool(ApplicationProvider.getApplicationContext()).run(
            input("path" to ""),
            context(),
        )
        assertFalse("a revoked grant is not a successful empty listing", result.ok)
        assertTrue(
            "the error must ask for the folder to be picked again: ${result.error}",
            result.error.orEmpty().contains("pick the folder again"),
        )
    }

    @Test
    fun `file_read says the grant is gone instead of reporting a missing file`() = runBlocking {
        val result = FileReadTool(ApplicationProvider.getApplicationContext()).run(
            input("path" to "note.txt"),
            context(),
        )
        assertFalse("a revoked grant is not a missing file", result.ok)
        assertTrue(
            "the error must say the workspace is gone, not that the file is: ${result.error}",
            result.error.orEmpty().contains("pick the folder again"),
        )
    }

    @Test
    fun `file_write returns a failed result instead of throwing`() = runBlocking {
        val result = FileWriteTool(ApplicationProvider.getApplicationContext()).run(
            input("path" to "note.txt", "content" to "hi"),
            context(),
        )
        assertFalse(result.ok)
        assertTrue(
            "the error must ask for the folder to be picked again: ${result.error}",
            result.error.orEmpty().contains("pick the folder again"),
        )
    }
}
