package host.vorv.ui.screen

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import host.vorv.AgentState
import host.vorv.ChatMessage
import host.vorv.kernel.TraceStep
import host.vorv.ui.theme.*

@Composable
fun ChatScreen(state: AgentState, onSend: (String) -> Unit) {
    var input by remember { mutableStateOf("") }
    // #195: a new message (or a long answer) used to appear below the
    // viewport, so the chat looked stuck until the owner scrolled by hand.
    val listState = rememberLazyListState()
    LaunchedEffect(state.messages.size, state.busy, state.liveStream.length) {
        val extra = (if (state.busy && state.liveStream.isNotEmpty()) 1 else 0) +
            (if (state.busy && state.liveTrace.isNotEmpty()) 1 else 0)
        val last = state.messages.lastIndex + extra
        if (last >= 0) {
            listState.animateScrollToItem(last)
            // ScrollToItem aligns a tall last bubble's TOP with the viewport;
            // when that bubble is taller than the screen, the newest text is
            // below the fold. Move the overflow so its bottom stays visible.
            val info = listState.layoutInfo.visibleItemsInfo.lastOrNull()
            if (info != null) {
                val overflow = info.offset + info.size - listState.layoutInfo.viewportEndOffset
                if (overflow > 0) listState.animateScrollBy(overflow.toFloat())
            }
        }
    }
    Column(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (state.messages.isEmpty()) {
                item {
                    Text(
                        "Vorv — local-first agent.\nPick a task or ask anything. I'll plan, call real tools, observe, and repeat until done.",
                        color = OnSurfaceVariant,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(top = 24.dp),
                    )
                }
            }
            items(state.messages, key = { it.id }) { msg -> MessageBubble(msg) }
            if (state.busy && state.liveStream.isNotEmpty()) {
                item(key = "live-stream") { LiveStreamBubble(state.liveStream) }
            }
            if (state.busy && state.liveTrace.isNotEmpty()) {
                item { TraceCard(state.liveTrace.takeLast(4)) }
            }
        }
        state.appBuild?.let { card -> AppBuildCard(card) }
        Row(modifier = Modifier.padding(12.dp).fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                placeholder = { Text("Message Vorv…", color = OnSurfaceVariant) },
                modifier = Modifier.weight(1f),
                // A-89: an uncapped composer grows one line per pasted line
                // (Material3 defaults to Int.MAX_VALUE when not single-line),
                // until the weighted transcript has no height left.
                maxLines = 6,
                shape = RoundedCornerShape(24.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Primary,
                    unfocusedBorderColor = Border,
                ),
            )
            Spacer(Modifier.width(8.dp))
            FilledIconButton(
                onClick = { if (input.isNotBlank()) { onSend(input); input = "" } },
                // v0.6.16: enabled while busy too — the ViewModel answers
                // honestly ("stop"/"cancel" aborts the task, anything else
                // gets a hint) instead of the old silent drop that locked
                // the user out of a running loop (field finding #5).
                enabled = input.isNotBlank(),
                modifier = Modifier.size(48.dp),
                shape = RoundedCornerShape(50),
            ) { Icon(Icons.Default.ArrowUpward, contentDescription = "Send") }
        }
    }
}

/**
 * The one card: read, plan, wrote, built (real bytes and sha256), tested.
 * A blank line is shown as "not yet"; nothing here is filled from a guess.
 */
@Composable
private fun AppBuildCard(card: host.vorv.appbuild.AppBuildCard) {
    // The card sits above the composer, not in the scrolling transcript. A
    // tall card (many steps) plus an open keyboard used to take the whole
    // column and squeeze the input row to a strip, so the owner could not
    // send the next message. The card now scrolls inside a capped height.
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = SurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
            .heightIn(max = 220.dp),
    ) {
        Column(modifier = Modifier.padding(12.dp).verticalScroll(rememberScrollState())) {
            Text("App build", color = Primary, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            card.lines().forEach { (label, value) ->
                Row {
                    Text("$label: ", color = OnSurfaceVariant, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    Text(value, color = OnBackground, fontSize = 11.sp)
                }
            }
            if (card.steps.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text("Steps", color = Primary, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                card.steps.forEach { step ->
                    Text(step.line(), color = OnBackground, fontSize = 10.sp)
                }
            }
            if (card.note.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(card.note, color = OnSurfaceVariant, fontSize = 10.sp)
            }
        }
    }
}

@Composable
private fun MessageBubble(msg: ChatMessage) {
    val isUser = msg.role == "user"
    // Detect [uncited] prefix on assistant answers — kernel tags facts with no tool/citation backing.
    val uncited = !isUser && msg.content.startsWith("[uncited]")
    val body = if (uncited) msg.content.removePrefix("[uncited]").trim() else msg.content
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = if (isUser) Primary else if (uncited) Warning.copy(alpha = 0.10f) else SurfaceVariant,
        ) {
            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                // v0.6.18 (field finding #7 — "vorv doesn't allow me to copy
                // and paste"): chat text is SELECTABLE. The user had to
                // hand-type setup commands from Vorv's answers into a shell
                // on a phone keyboard; now long-press → select → copy works.
                // Per-message container (not one around the whole list) so
                // selection can't bleed across bubbles.
                SelectionContainer {
                    Text(body, color = if (isUser) OnPrimary else OnBackground, fontSize = 14.sp)
                }
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (uncited) {
                        Surface(shape = RoundedCornerShape(50), color = Warning.copy(alpha = 0.25f)) {
                            Text(
                                "uncited — no tool evidence",
                                color = Warning,
                                fontSize = 9.sp,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                    msg.citations.forEach { c ->
                        Surface(shape = RoundedCornerShape(50), color = Citation.copy(alpha = 0.2f)) {
                            Text(
                                "[${c.type}] ${c.label}",
                                color = Citation,
                                fontSize = 9.sp,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveStreamBubble(text: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
        Surface(shape = RoundedCornerShape(16.dp), color = SurfaceVariant) {
            SelectionContainer {
                Text(text, color = OnBackground, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp))
            }
        }
    }
}

@Composable
private fun TraceCard(steps: List<TraceStep>) {
    Surface(shape = RoundedCornerShape(16.dp), color = SurfaceVariant, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text("Reasoning", color = Primary, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))
            steps.forEach { s ->
                val label = when (s) {
                    is TraceStep.Thinking -> "💭 ${s.label}"
                    is TraceStep.ToolStart -> "🔧 iter ${s.iteration}: ${s.tool}"
                    is TraceStep.ToolEnd -> if (s.result.ok) "✓ ${s.tool} (${s.result.durationMs}ms)" else "✗ ${s.tool}: ${s.result.error}"
                    is TraceStep.Answer -> "✓ Answer ready"
                    is TraceStep.Error -> "✗ ${s.message}"
                    is TraceStep.Done -> "🏁 ${s.summary}"
                    is TraceStep.Telemetry -> "⚡ ${"%.2f".format(s.tokensPerSecond)} tok/s · ${s.generateMs}ms · ${s.engine}"
                    is TraceStep.Progress -> "⏳ ${s.rounds} rounds · ${s.requests} requests · ${s.elapsedMs / 60_000} min"
                    is TraceStep.Streaming -> "✎ streaming…"
                }
                Text(label, color = OnBackground, fontSize = 11.sp, modifier = Modifier.padding(vertical = 2.dp))
            }
        }
    }
}
