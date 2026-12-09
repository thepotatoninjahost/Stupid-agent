package host.vorv.ui.screen

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.documentfile.provider.DocumentFile
import host.vorv.AgentState
import host.vorv.tools.requireWorkspaceReachable
import host.vorv.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * A-87: the folder picker returns the grants it offered in the result Intent's
 * flags. Android's documented sample takes exactly
 * `intent.flags and (FLAG_GRANT_READ_URI_PERMISSION or FLAG_GRANT_WRITE_URI_PERMISSION)`;
 * asking `takePersistableUriPermission` for a mode the provider did not offer
 * makes the whole call throw and persists NOTHING. The old code always asked
 * for READ|WRITE, so a read-only provider lost the grant at the next reboot
 * while the screen still painted "Workspace granted".
 *
 * The banner is derived from `persistedUriPermissions`, not from a local
 * success flag: an unpersisted grant "lasts until the user's device restarts"
 * (Android's own documentation), so it must not be shown as durable.
 */
internal object WorkspaceGrant {
    /** The two modes a document picker may offer for a tree. */
    val modes: Int = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    fun offeredModes(resultFlags: Int): Int = resultFlags and modes

    fun offersRead(offered: Int): Boolean =
        offered and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0

    fun isPersisted(uri: Uri, persisted: List<Uri>): Boolean = persisted.any { it == uri }

    fun state(uri: String, persisted: List<Uri>): GrantState =
        if (isPersisted(Uri.parse(uri), persisted)) {
            GrantState(
                title = "Workspace granted",
                detail = "Android keeps this folder's permission across restarts.",
                temporary = false,
            )
        } else {
            GrantState(
                title = "Workspace access is temporary",
                detail = "Android did not keep this folder's permission: file tools will lose " +
                    "access when the device restarts. Pick the folder again after a restart.",
                temporary = true,
            )
        }
}

internal data class GrantState(val title: String, val detail: String, val temporary: Boolean)

/** One entry in the workspace, as the Files tab shows it. */
internal data class WorkspaceEntry(
    val name: String,
    val isDir: Boolean,
    val sizeBytes: Long,
)

/**
 * What the Files tab reads from the granted folder. The tab had no listing at
 * all: it showed the grant and nothing else, so a phone test read as "the
 * Files tab does not show any files" while `file_list` saw five. This reads the
 * same tree URI the tools read, at the top level, and reports a refused grant
 * as a refusal instead of an empty folder.
 */
internal sealed interface WorkspaceListing {
    data class Entries(val entries: List<WorkspaceEntry>, val more: Boolean) : WorkspaceListing
    data class Unreadable(val reason: String) : WorkspaceListing
}

internal object WorkspaceFiles {
    /** A phone folder can hold thousands of files; the tab shows the first 200. */
    const val MAX_ENTRIES = 200

    fun load(context: Context, treeUri: String): WorkspaceListing {
        val root = DocumentFile.fromTreeUri(context, Uri.parse(treeUri))
            ?: return WorkspaceListing.Unreadable("The saved folder cannot be opened. Pick it again.")
        return try {
            val children = root.listFiles()
            // A-15: listFiles() swallows a provider failure and returns an empty
            // array, so an empty folder is only believed after the folder
            // itself answers a direct query.
            if (children.isEmpty()) requireWorkspaceReachable(context, root)
            val sorted = children
                .map {
                    WorkspaceEntry(
                        name = it.name ?: "(no name)",
                        isDir = it.isDirectory,
                        sizeBytes = if (it.isDirectory) 0L else it.length(),
                    )
                }
                .sortedWith(compareByDescending<WorkspaceEntry> { it.isDir }.thenBy { it.name.lowercase() })
            WorkspaceListing.Entries(sorted.take(MAX_ENTRIES), sorted.size > MAX_ENTRIES)
        } catch (_: SecurityException) {
            WorkspaceListing.Unreadable("Android does not allow this app to read the folder now. Pick the folder again.")
        } catch (_: IllegalStateException) {
            WorkspaceListing.Unreadable("The folder did not answer. Pick it again.")
        }
    }
}

/** Bytes, not a truncated "0KB", for anything under a kilobyte. */
internal fun fileSizeLabel(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> "${bytes / (1024 * 1024)} MB"
}

@Composable
fun FilesScreen(state: AgentState, onSetWorkspace: (String) -> Unit) {
    val ctx = LocalContext.current
    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val data = result.data
        if (result.resultCode != Activity.RESULT_OK || data == null) return@rememberLauncherForActivityResult
        val uri = data.data ?: return@rememberLauncherForActivityResult
        // A-87: request exactly the modes the picker offered. Asking for a
        // mode it did not offer throws SecurityException and persists nothing.
        val offered = WorkspaceGrant.offeredModes(data.flags)
        if (!WorkspaceGrant.offersRead(offered)) return@rememberLauncherForActivityResult
        try {
            ctx.contentResolver.takePersistableUriPermission(uri, offered)
        } catch (_: SecurityException) {
            // Keep the temporary grant rather than dropping the pick. The
            // banner below reads the persisted set, so it will say the access
            // does not survive a restart instead of claiming success.
        }
        onSetWorkspace(uri.toString())
    }

    var refreshKey by remember { mutableStateOf(0) }
    var listing by remember(state.workspaceUri) { mutableStateOf<WorkspaceListing?>(null) }
    LaunchedEffect(state.workspaceUri, refreshKey) {
        val uri = state.workspaceUri
        if (uri.isBlank()) return@LaunchedEffect
        listing = null
        listing = withContext(Dispatchers.IO) { WorkspaceFiles.load(ctx.applicationContext, uri) }
    }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Files", color = OnBackground, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Text(
            "Pick a workspace folder. The agent can read/write/list files in this folder — and nowhere else.",
            color = OnSurfaceVariant,
            fontSize = 12.sp,
        )
        if (state.workspaceUri.isNotBlank()) {
            val persisted = ctx.contentResolver.persistedUriPermissions
                .filter { it.isReadPermission }
                .map { it.uri }
            val grant = WorkspaceGrant.state(state.workspaceUri, persisted)
            val accent = if (grant.temporary) Warning else Success
            Surface(shape = RoundedCornerShape(12.dp), color = accent.copy(alpha = 0.15f), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(grant.title, color = accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(4.dp))
                    Text(grant.detail, color = OnSurfaceVariant, fontSize = 11.sp)
                    if (!grant.temporary) {
                        Spacer(Modifier.height(4.dp))
                        Text(state.workspaceUri, color = OnSurfaceVariant, fontSize = 10.sp, maxLines = 2)
                    }
                }
            }
            Button(
                onClick = { launcher.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)) },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(50),
            ) { Text("Pick a different folder") }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("In this folder", color = OnBackground, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { refreshKey++ }) { Text("Refresh", fontSize = 12.sp) }
            }
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (val shown = listing) {
                    null -> Text("Reading the folder…", color = OnSurfaceVariant, fontSize = 12.sp)
                    is WorkspaceListing.Unreadable -> Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = Warning.copy(alpha = 0.15f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(shown.reason, color = Warning, fontSize = 12.sp, modifier = Modifier.padding(12.dp))
                    }
                    is WorkspaceListing.Entries -> if (shown.entries.isEmpty()) {
                        Text(
                            "This folder is empty. The agent sees the same empty folder.",
                            color = OnSurfaceVariant,
                            fontSize = 12.sp,
                        )
                    } else {
                        Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                            shown.entries.forEach { entry ->
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        entry.name,
                                        color = OnBackground,
                                        fontSize = 13.sp,
                                        maxLines = 1,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        if (entry.isDir) "folder" else fileSizeLabel(entry.sizeBytes),
                                        color = OnSurfaceVariant,
                                        fontSize = 11.sp,
                                    )
                                }
                            }
                            if (shown.more) {
                                Text(
                                    "Showing the first ${WorkspaceFiles.MAX_ENTRIES} entries. Top level only.",
                                    color = OnSurfaceVariant,
                                    fontSize = 11.sp,
                                )
                            }
                        }
                    }
                }
            }
        } else {
            Surface(shape = RoundedCornerShape(12.dp), color = Warning.copy(alpha = 0.15f), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text("No workspace yet", color = Warning, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(4.dp))
                    Text("File tools (file_read, file_write, file_list) will fail until you grant one.", color = OnSurfaceVariant, fontSize = 11.sp)
                }
            }
            Button(
                onClick = { launcher.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)) },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(50),
            ) { Text("Grant workspace access") }
        }
    }
}
