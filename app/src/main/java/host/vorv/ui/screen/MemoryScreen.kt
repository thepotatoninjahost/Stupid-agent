package host.vorv.ui.screen

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import host.vorv.AgentState
import host.vorv.ui.theme.*

/**
 * #202: a bar that empties at exactly 100/200/... XP makes a level-up look
 * like a reset. A whole level is drawn full; the remainder drives the rest.
 */
internal fun xpProgress(xp: Int): Float {
    if (xp <= 0) return 0f
    val remainder = xp % 100
    return if (remainder == 0) 1f else remainder / 100f
}

/**
 * A-43: the stored `Skill.level` has no writer, so every row keeps its default
 * 1 forever. The screen derives the level from the XP it already shows, using
 * the same 100-XP step the bar uses, instead of printing a decoration.
 */
internal fun skillLevel(xp: Int): Int = 1 + (xp.coerceAtLeast(0) / 100)

@Composable
fun MemoryScreen(
    state: AgentState,
    onTeach: (String, String) -> Unit,
    onSaveTrainingFile: () -> Unit = {},
) {
    var topic by remember { mutableStateOf("") }
    var content by remember { mutableStateOf("") }
    // #203: only this teach's own success clears the fields. An unrelated
    // memory-count change must not wipe typed text, and a failure keeps it
    // with the reason shown below the button.
    LaunchedEffect(state.teachAttempt) {
        if (state.teachAttempt > 0 && state.teachOk == true) {
            topic = ""
            content = ""
        }
    }
    LazyColumn(modifier = Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { Text("Memory", color = OnBackground, fontSize = 20.sp, fontWeight = FontWeight.Bold) }
        item {
            Text("${state.memoryCount} facts stored · ${state.skillCount} skills tracked", color = OnSurfaceVariant, fontSize = 12.sp)
        }
        item {
            Text("Teach Vorv", color = OnBackground, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        }
        item {
            OutlinedTextField(
                value = topic, onValueChange = { topic = it },
                placeholder = { Text("Topic — e.g. 'user prefers Vim'") },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                singleLine = true,
            )
        }
        item {
            OutlinedTextField(
                value = content, onValueChange = { content = it },
                placeholder = { Text("What should Vorv remember?") },
                modifier = Modifier.fillMaxWidth().heightIn(min = 100.dp),
                shape = RoundedCornerShape(12.dp),
            )
        }
        item {
            Button(
                onClick = {
                    if (topic.isNotBlank() && content.isNotBlank()) {
                        onTeach(topic, content)
                    }
                },
                enabled = topic.isNotBlank() && content.isNotBlank() && !state.teachRunning,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(50),
            ) { Text(if (state.teachRunning) "Storing…" else "Store") }
        }
        if (state.teachNote.isNotBlank()) {
            item {
                Text(
                    state.teachNote,
                    color = if (state.teachOk == false) MaterialTheme.colorScheme.error else OnSurfaceVariant,
                    fontSize = 11.sp,
                )
            }
        }
        item { Spacer(Modifier.height(8.dp)) }
        item { Text("Vorv's training file — what it can give you", color = OnBackground, fontSize = 14.sp, fontWeight = FontWeight.SemiBold) }
        item {
            Surface(shape = RoundedCornerShape(10.dp), color = SurfaceVariant, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Text(
                        if (state.ledgerRows == 0) {
                            "Nothing recorded yet. Every chat turn and every correction is saved here automatically."
                        } else {
                            "${state.ledgerExamples} answerable exchanges · " +
                                "${state.ledgerValRows} held back as a check set · " +
                                "${state.ledgerRows} rows in total"
                        },
                        color = OnSurfaceVariant,
                        fontSize = 11.sp,
                    )
                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = onSaveTrainingFile,
                        enabled = state.ledgerExamples > 0,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(50),
                    ) { Text("Export training file") }
                    if (state.exportNote.isNotBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Text(state.exportNote, color = OnSurfaceVariant, fontSize = 10.sp)
                    }
                    Text(
                        "This is a JSONL file you can use to train a model elsewhere. Vorv no longer trains on the phone.",
                        color = OnSurfaceVariant,
                        fontSize = 10.sp,
                    )
                }
            }
        }
        item { Spacer(Modifier.height(8.dp)) }
        item { Text("Skills", color = OnBackground, fontSize = 14.sp, fontWeight = FontWeight.SemiBold) }
        items(state.skills) { skill ->
            Surface(shape = RoundedCornerShape(10.dp), color = SurfaceVariant, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Row {
                        Text(skill.name, color = OnBackground, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.weight(1f))
                        Text("${skill.successCount}✓ ${skill.failCount}✗", color = OnSurfaceVariant, fontSize = 10.sp)
                    }
                    Spacer(Modifier.height(4.dp))
                    LinearProgressIndicator(
                        progress = { xpProgress(skill.xp) },
                        color = Primary,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text("${skill.xp} XP · Lv ${skillLevel(skill.xp)}", color = OnSurfaceVariant, fontSize = 9.sp)
                }
            }
        }
    }
}
