package host.vorv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import host.vorv.AgentViewModel
import host.vorv.ui.theme.*
import host.vorv.ui.screen.ChatScreen
import host.vorv.ui.screen.TasksScreen
import host.vorv.ui.screen.MemoryScreen
import host.vorv.ui.screen.BrainScreen
import host.vorv.ui.screen.ToolsScreen
import host.vorv.ui.screen.FilesScreen
import host.vorv.ui.screen.SettingsScreen

@Composable
fun VorvApp(
    vm: AgentViewModel,
) {
    val state by vm.state.collectAsState()

    Box(modifier = Modifier.fillMaxSize().background(Background)) {
        Column(modifier = Modifier.fillMaxSize().statusBarsPadding().imePadding()) {
            AppHeader(
                busy = state.busy,
                llmLabel = state.currentLlmLabel,
                onStop = vm::stopCurrentTask,
            )
            Box(modifier = Modifier.weight(1f)) {
                when (state.screen) {
                    "chat" -> ChatScreen(state, vm::send)
                    "tasks" -> TasksScreen(state, vm::toggleTaskDetails, vm::viewFullOutput)
                    "memory" -> MemoryScreen(state, vm::teach, vm::saveTrainingFile)
                    "brain" -> BrainScreen(state, vm::trainNow, vm::rollbackBrain, vm::refreshBrain, vm::importBrainZip)
                    "tools" -> ToolsScreen(state)
                    "files" -> FilesScreen(state, vm::setWorkspaceUri)
                    "settings" -> SettingsScreen(
                        state,
                        vm::setApiKey,
                        vm::setLlmMode,
                        vm::setCloudProvider,
                        vm::setAutoFallback,
                        vm::setLocalModel,
                        vm::downloadLocalModel,
                        vm::deleteLocalModel,
                        vm::clearSetupError,
                        vm::clearAllData,
                        onTestLinuxSystem = vm::testLinuxSystem,
                        onStartLinuxSystem = vm::startLinuxSystem,
                        onStopLinuxSystem = vm::stopLinuxSystem,
                        onInstallLinuxToolchain = vm::installLinuxToolchain,
                        onRefreshLinuxStatus = vm::refreshLinuxStatus,
                        onRevokeShellSessionGrant = vm::revokeShellSessionGrant,
                        // v0.6.17: gate 1 of the Setup checklist (workspace
                        // folder) is fixed in the Files tab — one tap away.
                        onOpenFilesTab = { vm.setScreen("files") },
                        onSelectProvider = vm::selectProvider,
                        onSaveProviderKey = vm::saveProviderKey,
                        onRefreshModels = vm::refreshProviderModels,
                        onTestProvider = vm::testProvider,
                        onSaveGitHubToken = vm::setGitHubToken,
                        onSaveSearchPage = vm::setSearchPageUrl,
                        onSetMeaningRecall = vm::setMeaningRecall,
                        onSetFinishNotify = vm::setFinishNotify,
                    )
                }
            }
            BottomNav(
                current = state.screen,
                onChange = vm::setScreen,
            )
        }
    }

    // ---- Consent dialog (audit H-1/L-2/L-3): tools suspend until answered ----
    state.pendingConfirmation?.let { pending ->
        AlertDialog(
            onDismissRequest = { vm.respondConfirmation(pending.id, false) },
            title = { Text("Allow this action?", fontWeight = FontWeight.Bold) },
            // The owner's rule: he is shown a PLAN in plain words, never a raw
            // command with yes/no. The raw command is here, but folded shut
            // under "the exact command" and NOT the thing he agrees to.
            text = {
                Column {
                    val plan = pending.plan
                    if (plan != null) {
                        ConsentPlanBlock(plan)
                    } else {
                        // A question the owner started himself (data wipe).
                        SelectionContainer {
                            Text(
                                pending.message,
                                fontSize = 12.sp,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 420.dp)
                                    .verticalScroll(rememberScrollState()),
                            )
                        }
                    }
                    val rawDetail = pending.rawDetail
                    val rawLabel = pending.rawLabel
                    if (rawDetail != null && rawLabel != null) {
                        var open by remember(pending.id) { mutableStateOf(false) }
                        TextButton(
                            onClick = { open = !open },
                            contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp),
                        ) {
                            Text(
                                (if (open) "▾ " else "▸ ") + rawLabel,
                                fontSize = 11.sp,
                                color = OnSurfaceVariant,
                            )
                        }
                        if (open) {
                            SelectionContainer {
                                Text(
                                    rawDetail,
                                    fontSize = 11.sp,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 260.dp)
                                        .verticalScroll(rememberScrollState()),
                                )
                            }
                        }
                    }
                    // v0.6.15: shell consents offer the session grant. The
                    // scope of what is being granted is stated IN the dialog —
                    // informed consent for the batch, not just this command.
                    if (pending.offerSessionGrant) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Choose 'Allow all this session' to also skip this dialog for " +
                                "shell commands for the rest of this session. Every command " +
                                "is still logged in full and revocable in Setup.",
                            fontSize = 10.sp,
                            color = OnSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("Deny does nothing: no command runs and no file changes.", fontSize = 10.sp, color = OnSurfaceVariant)
                }
            },
            confirmButton = {
                TextButton(onClick = { vm.respondConfirmation(pending.id, true) }) {
                    Text("Allow", color = Primary, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                Row {
                    if (pending.offerSessionGrant) {
                        TextButton(onClick = { vm.respondConfirmationWithSessionGrant(pending.id) }) {
                            Text("Allow all this session", color = Primary, fontSize = 12.sp)
                        }
                    }
                    TextButton(onClick = { vm.respondConfirmation(pending.id, false) }) {
                        Text("Deny", color = Error)
                    }
                }
            },
        )
    }

    // ---- Full-output viewer (audit M-7) ----
    state.fullOutputView?.let { view ->
        AlertDialog(
            onDismissRequest = { vm.dismissFullOutput() },
            title = { Text(view.title, fontWeight = FontWeight.Bold, fontSize = 14.sp) },
            text = {
                // v0.6.18 (field finding #7): full outputs are SELECTABLE —
                // long tool results are exactly what the user needs to copy
                // out (commands, paths, log lines).
                SelectionContainer {
                    Text(
                        view.content,
                        fontSize = 11.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 420.dp)
                            .verticalScroll(rememberScrollState()),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { vm.dismissFullOutput() }) { Text("Close") }
            },
        )
    }
}

@Composable
private fun ConsentPlanBlock(plan: host.vorv.agent.ConsentPlan) {
    val lines = listOf(
        "What I want to do" to plan.what,
        "Why I want to do it" to plan.why,
        "What it touches" to plan.touches,
        "What can go wrong" to plan.canGoWrong,
        "How I will prove it worked" to plan.proof,
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 380.dp)
            .verticalScroll(rememberScrollState()),
    ) {
        lines.forEach { (label, value) ->
            Text(label, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = OnSurfaceVariant)
            Text(value, fontSize = 13.sp, color = OnBackground)
            Spacer(Modifier.height(6.dp))
        }
    }
}

@Composable
private fun AppHeader(busy: Boolean, llmLabel: String, onStop: () -> Unit = {}) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.size(36.dp).clip(RoundedCornerShape(50)).background(
                Brush.radialGradient(listOf(Primary, PrimaryDim))
            )
        )
        Spacer(Modifier.width(12.dp))
        // Constrain the title+subtitle column so a long label like
        // "Local — OmniCoder-9B not pulled" can't push the
        // Idle/Live pill off the right edge of the screen.
        Column(modifier = Modifier.weight(1f)) {
            Text("Vorv", color = OnBackground, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Text(
                if (busy) "Working…" else llmLabel,
                color = OnSurfaceVariant,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        // v0.6.16 (field finding #5 — the missing stop button): while a
        // task runs, the status pill becomes the STOP button — the user's
        // always-visible exit from any loop. Before this, a running task
        // could not be cancelled at all: the send button was disabled while
        // busy and typed "stop" was silently dropped.
        if (busy) {
            Surface(
                onClick = onStop,
                shape = RoundedCornerShape(50),
                color = Error.copy(alpha = 0.15f),
            ) {
                Text(
                    "■ STOP",
                    color = Error,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                )
            }
        } else {
            Surface(shape = RoundedCornerShape(50), color = Success.copy(alpha = 0.15f)) {
                Text(
                    "Idle",
                    color = Success,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun BottomNav(current: String, onChange: (String) -> Unit, modifier: Modifier = Modifier) {
    val items = listOf(
        "chat" to "Chat",
        "tasks" to "Tasks",
        "memory" to "Memory",
        "brain" to "Brain",
        "tools" to "Tools",
        "files" to "Files",
        "settings" to "Setup",
    )
    Surface(
        modifier = modifier.fillMaxWidth().navigationBarsPadding(),
        color = Background,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp).fillMaxWidth(),
        ) {
            items.forEach { (key, label) ->
                val selected = current == key
                // Seven tabs have to share the width: give each an equal slice and keep
                // its label on one line. Fixed-width buttons overflowed and wrapped the
                // last label one letter per line against the screen edge.
                TextButton(
                    onClick = { onChange(key) },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 2.dp, vertical = 4.dp),
                ) {
                    Text(
                        label,
                        color = if (selected) Primary else OnSurfaceVariant,
                        fontSize = 11.sp,
                        maxLines = 1,
                        softWrap = false,
                        textAlign = TextAlign.Center,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                    )
                }
            }
        }
    }
}
