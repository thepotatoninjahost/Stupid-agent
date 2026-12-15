# Vorv core audit — 0.9.51-beta

Date: 2026-12-15. Branch: `freebuff/93c451558b9d00f37dc655bf` (base `029ff56`).
Scope: typing in Chat → `AgentViewModel` → `CognitiveKernel` → `ModelRepository`
→ `ProviderChainLlm` / `FallbackLlm` → `CloudLlm` / `LocalLlm` → real HTTP →
reply parse → tool execution → feed-back → final answer → Room save → UI.
0.9.49 and 0.9.50 were treated as unproven because neither was run on the S25.

## What the real path does

1. `ChatScreen` calls `AgentViewModel.send(text)`.
2. `send()` resolves the brain with `BrainChoice.resolve(brainFacts(state))`.
   `brainFacts` asks `ProviderPool.routesFor(...)` for the first keyed route in
   pool order (NVIDIA first after 0.9.51).
3. `ModelRepository.activeEngine(...)` builds either:
   - `ProviderChainLlm` (one `CloudLlm` per keyed door), optionally wrapped in
     `FallbackLlm` with the on-phone `LocalLlm`; or
   - one `CloudLlm` when no fallback routes exist.
4. `CognitiveKernel.run()` starts `[system, user(prompt with recent turns)]`.
   Each round calls `llm.stepStreaming(...)`.
5. `CloudLlm.stepStreaming` POSTs to
   `<baseUrl>/chat/completions` with:
   - `Authorization: Bearer <key>` (or the provider's own auth style),
   - `Content-Type: application/json`, `Accept: text/event-stream`,
   - `{model, temperature:0.4, max_tokens:8192, stream:true, messages, tools}`.
6. For NVIDIA the default is `https://integrate.api.nvidia.com/v1/chat/completions`,
   model `nvidia/nemotron-3-ultra-550b-a55b`, tools in OpenAI function schema.
7. SSE `data:` lines are parsed in `readStreamResponse`: content deltas go to
   `onDelta` and the live chat bubble; tool-call chunks are joined by `index`.
8. `CognitiveKernel` validates arguments, runs each tool with its timeout,
   persists a `ToolCall` row, and feeds the result back as a `role=tool` message.
   It stops only on a final answer, a named failure, STOP, or a proven stuck
   loop. There is no round cap.
9. The answer is appended to chat, persisted, and the `AgentTask` row is marked
   `completed` or `failed`.

Freebuff's published runtime (`run-agent-step.ts`, `tools/tool-executor.ts`,
`tools/stream-parser.ts`, `compact-history.ts`, `sdk/src/run.ts`) follows the
same shape: one step call per model turn, tool calls executed and appended,
SSE chunks assembled by index, history compacted before the call, cancellation
propagated. Vorv's extra rules (plan consent, no round cap, on-phone fallback,
honest cost line) are intentionally different.

## Faults, worst hurt first

1. **Streamed answer marked the brain dead. (FIXED 0.9.51)**
   `CloudLlm.stepStreaming` recorded the answer text (or just tool names) as
   `BrainFacts.Exchange.body`. `BrainFacts.Exchange.replyText` parsed JSON, so
   every streamed reply was `answered = false`. `BrainChoice.cloudBrain` then
   said “HTTP 200 with no text: model … is probably retired”, showed “No brain
   yet”, and refused the next send at `AgentViewModel.send()`. The non-stream
   path also cut the raw body at 600 chars, breaking long JSON the same way.
   Fix: record a normalized completion object (`healthBody`,
   `normalizeCompletionBody`) for every successful exchange and probe; accept a
   non-JSON 2xx body as real text for facts saved by 0.9.49/0.9.50.

2. **STOP mid-stream could hang on a long SSE line. (FIXED 0.9.51)**
   `CloudLlm.readStreamResponse` blocked in `readUtf8Line()`; cancelling the
   OkHttp call did not always unblock it. Tool wrappers in `ShellTool`,
   `LinuxRunTool`, `WebTools`, `BrowserAutomateTool`, `SystemTools`,
   `ScheduleTool`, `SelfUpdateTool`, `MemoryTools`, `FileTools` also caught
   `CancellationException` as an ordinary `Exception`, so STOP became a tool
   error instead of a stop. Fix: close the response on cancellation and
   rethrow `CancellationException` in those tool catches.

3. **Default route was OpenRouter, not the ordered NVIDIA model. (FIXED 0.9.51)**
   `ProviderRegistry.DEFAULT_ID` was `openrouter`; `BrainTarget.DEFAULT_BASE`
   and `DEFAULT_MODEL` were OpenRouter. Fresh installs and unknown saved ids
   landed on `openrouter/free`. Fix: default id `nvidia`, base
   `https://integrate.api.nvidia.com/v1`, model
   `nvidia/nemotron-3-ultra-550b-a55b`; embedding model mapping updated per
   provider.

4. **Training progress never reached the Brain screen. (FIXED 0.9.51)**
   `TrainingWorker.doWork` opened a second Room database on `vorv.db`. Room
   invalidation is per instance, so the worker's progress writes never fired
   `AgentViewModel`'s `observeRecent` collector. The screen stayed on
   “Training started.” until a manual Refresh. Fix: use
   `VorvApplication.db` when present, and close the fallback database only when
   the worker created it.

5. **A live training row could be marked failed in the start race. (FIXED 0.9.51)**
   The worker inserted a `running` row, then registered `activeRuns`. A
   `reloadBrain` in that window saw `state=running` and `isActive=false`, and
   rewrote the live row as failed. Fix: rows younger than 15 s are not treated
   as stale; `brainBusy` follows any `running` row (stale ones are repaired
   first); `trainNow` refreshes after enqueue.

6. **“Why did you crash?” left tasks IN_PROGRESS. (FIXED 0.9.51)**
   `CognitiveKernel` only broke after consecutive identical calls, and its
   retry breaker only counted consecutive failures of the same tool. A model
   that changed one argument or alternated tools reset both counters forever.
   Per-tool budgets were 20+, so `crash_logs` could be hammered all day.
   `AgentViewModel` also caught only `Exception`, not `Error`, during task
   setup, and `stopCurrentTask` with no job cleared `busy` without failing the
   DB row. Fix: count exhausted-tool calls (3) and the same failing call
   signature anywhere in the task (3), catch `Throwable` after cancellation to
   fail the row, and fail orphaned in-progress rows on STOP with no job.

7. **Header and Setup could name different models. (FIXED 0.9.51)**
   Header used the resolved route (first keyed door in pool order); Setup’s
   placeholders came from the selected provider/model fields. `brainFacts`
   already resolves one route, and `refresh` uses it for header, health and
   `engineSummary`. The remaining gap was the stale OpenRouter default and
   `SettingsScreen` placeholder values; changing the default and keeping
   `refresh` as the single source removes the mismatch. The real
   `SetupModelConsistencyTest` covers cloud/local/legacy NVIDIA cases.

8. **Conversation history was cut silently. (FIXED 0.9.51)**
   `ConversationPrompt.build` took 200/400 chars per turn with no marker, so
   the model read half a sentence as the whole message. Fix: append
   `…[cut at N chars: X of Y omitted]` when a turn is truncated. Whole-turn
   budget omissions were already labelled.

9. **An `Error` in the kernel escaped as a crash. (FIXED 0.9.51)**
   `CognitiveKernel.run` caught `Exception` only. `AssertionError` and other
   `Error`s escaped, leaving the task row in progress. Fix: catch `Throwable`
   after cancellation and return a failed `TaskResult` naming the class.

10. **Browser click/type/extract reported `NOT_FOUND` as success. (FIXED 0.9.51)**
    `BrowserAutomateTool` returned `ok=true` with output `NOT_FOUND` when the
    selector matched nothing. Fix: return `ok=false` with the selector in the
    error for click, type and selector-based extract.

11. **Tool consent for `notify` did not require the five-line plan. (OPEN)**
    `NotifyTool` adds no `plan` field to its schema and calls
    `ctx.askConsent(message)` instead of the plan-aware bridge, so the owner
    sees free text rather than the required what/why/touches/can-go-wrong/proof
    block. `schedule` reminder creation also enqueues without a plan/consent
    check. `schedule` name collision uses `taskId_iteration`, so two reminders
    from the same reply overwrite each other. These need a schema+test change
    and were not patched piecemeal in this pass.

12. **`web_search` treated malformed scraper JSON as “No results”. (OPEN)**
    `parseSearchResults` catches parse errors and returns an empty list;
    `WebSearchTool` then returns `ok=true`. A bot check or broken scraper page
    looks like a real empty result set.

13. **`memory_recall` by id can return a forgotten/superseded row. (OPEN)**
    `MemoryRecallTool` fetches `knowledgeDao().get(id)` without the active
    filter used by search, so an id from an old result can still be returned.
    The search path's DB failure is also swallowed into an empty result.

14. **`python_exec` join can delay STOP. (OPEN)**
    The process wait/join path is not fully cancellation-aware; STOP may wait
    for the join timeout.

15. **`WebSearchTool` silently clamps `num` 20 → 10. (OPEN)**
    The schema accepts up to 20 but the tool quietly takes 10 with no marker.

16. **`startAppJob` creates no `AgentTask` row. (OPEN)**
    App builds remain visible only in the app-build card, not the Tasks list,
    so an interrupted app build is not recorded as a failed task.

17. **Tool errors are fed back but the final answer can still be marked ok.**
    This is intentional ReAct behavior when the model answers honestly after a
    tool failure; the failure is in the `ToolCall` row and the tool message.
    It is listed here because a reader should not confuse “task completed” with
    “every tool succeeded”.

## What 0.9.48–0.9.50 got wrong or left incomplete

- 0.9.48/0.9.49 added SSE streaming but recorded the streamed text as the
  exchange body. That broke Brain health after the first successful streamed
  reply. Redone in fault 1.
- 0.9.48 added training progress writes, but on a second Room instance. The
  observer on the app's instance never saw them. Redone in fault 4.
- 0.9.48 added stale-run repair, but it raced the worker's insert-then-register
  window and could fail a live run. Redone in fault 5.
- 0.9.48 added the stuck breaker, but only for consecutive identical calls.
  The reported “why did you crash?” loop still left the task IN_PROGRESS.
  Redone in fault 6.
- 0.9.50 removed the per-reply tool-call cap as ordered. That part stands; the
  missing piece was a progress-aware stuck breaker, added in fault 6.

## End-to-end harness

`app/src/test/java/host/vorv/CoreEndToEnd0951Test.kt` runs the real
`ModelRepository`, real `CloudLlm` over real HTTP, real `CognitiveKernel`, and a
real tool against a local OpenAI-compatible server. It covers plain chat, one
tool then answer, a two-round tool loop, streamed answer, STOP mid-stream,
HTTP 401, HTTP 429 then success, tool name split across chunks, and tool
arguments split across chunks. It also asserts the request carries the NVIDIA
model, `stream:true`, and the real tool schema, and that a streamed answer is
recorded as answered.

`app/src/test/java/host/vorv/CoreFaults0951Test.kt` pins the brain-health fix,
the labelled history cut, the three stuck cases, and the `Error` fail-safe.
