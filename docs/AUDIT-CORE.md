> **Superseded — 27 December 2026.** This audit describes the 0.9.52-beta tree (15 December 2026). The current review is **`docs/REVIEW.md`** at HEAD `d8f07b1`. Files it names (`ModelRepository.kt`, `FallbackLlm.kt`, `LocalLlm.kt`) were deleted on 25 December 2026. Nothing below has been erased.

# Vorv core audit — 0.9.52-beta

Date: 2026-12-15. Branch: `freebuff/93c451558b9d00f37dc655bf` (base `029ff56`).
0.9.52 closes findings 11–16 plus the two extra same-path faults below; every
fix has a test that failed on the 0.9.51 tree before the fix.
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

11. **Tool consent for `notify` and `schedule` did not require the five-line plan. (FIXED 0.9.52)**
    `NotifyTool` had no `plan` field in its schema and called
    `ctx.askConsent(message)`, showing free text instead of the required
    what/why/touches/can-go-wrong/proof block; `schedule` enqueued reminders
    with no plan consent at all, and its `taskId_iteration` work name made two
    reminders from one reply overwrite each other. Fix: both schemas require
    `ConsentPlan.FIELD`, both call the plan-aware `ctx.askConsent(plan, …)`
    before changing the phone, both fail closed on denial/unexplained/no-answer
    and report bridge failures honestly. `schedule` timeout now allows the
    owner to read the dialog, and each reminder gets a unique work-name suffix
    so same-reply reminders both stay registered. Tests:
    `NotifyPlanConsentTest`, `ScheduleCollisionTest`, updated
    `NotifyConsentTest`/`NotificationChannelsTest`.

12. **`web_search` treated malformed scraper JSON as “No results”. (FIXED 0.9.52)**
    `parseSearchResults` caught parse errors and returned an empty list, so a
    bot check or broken scraper page looked like a real empty result set. Fix:
    `parseSearchResultsDetailed` returns an error with the cause for blank,
    `null`, invalid JSON, or non-list JSON; `WebSearchTool` returns `ok=false`
    with “web_search failed … unreadable result … reason”. A valid `[]` still
    reports “No results”. Test: `WebSearchMalformedTest`.

13. **`memory_recall` by id could return a forgotten/superseded row. (FIXED 0.9.52)**
    `MemoryRecallTool` fetched `knowledgeDao().get(id)` without the active
    filter, and the search path's database failure was swallowed into an empty
    result. Fix: new `KnowledgeDao.getActive(id)` filters `forgottenAt IS NULL`
    and rows not replaced by a correction; recall by id uses it and says the
    id does not exist or was forgotten/replaced. A store failure now returns
    `ok=false` naming the database error instead of “No memories matched” or an
    unhandled crash, while real STOP still propagates. Tests:
    `MemoryRecallActiveTest`, `MemoryRecallDbFailureTest`.

14. **`python_exec` join could delay STOP. (FIXED 0.9.52)**
    The Kotlin worker join was one blocking `Thread.join(timeout)`, and the
    generic catch swallowed `CancellationException`. Fix: the wait checks
    cancellation every 50 ms, asks the Python tracer to stop through
    `request_stop()` (a threading event checked on every traced line), rethrows
    `CancellationException` before generic errors, and a timed-out join still
    poisons the interpreter. Python direct check: a busy loop stopped in 0.16 s
    with `ok=False`, `stopped=True`, `error=Stopped by user`. Test:
    `PythonStopPromptTest`.

15. **`WebSearchTool` silently clamped `num` 20 → 10. (FIXED 0.9.52)**
    The schema accepted up to 20 but the tool took 10 with no marker. Fix: the
    in-page scraper collects up to 20 links, the tool honours 1–20 exactly, and
    a request outside that range returns the capped count with a plain line
    saying what was asked and what was returned. Test: `WebSearchNumTest`.

16. **`startAppJob` created no `AgentTask` row. (FIXED 0.9.52)**
    App builds were visible only in the build card, not the Tasks list. Fix:
    `startAppJob` inserts an `AgentTask` before the job starts, uses its id for
    the tool context, and in a `NonCancellable` finally marks it completed only
    when a real APK exists and the phone test passed, otherwise failed with the
    outcome text (including STOP and `Error`). Test: `AppBuildTaskRowTest`.

17. **Tool errors are fed back but the final answer can still be marked ok.**
    This is intentional ReAct behavior when the model answers honestly after a
    tool failure; the failure is in the `ToolCall` row and the tool message.
    It is listed here because a reader should not confuse “task completed” with
    “every tool succeeded”.

18. **Two reminders from the same reply overwrote each other. (FIXED 0.9.52)**
    Found on re-read of finding 11: `schedule` used
    `vorv_reminder_${taskId}_${iteration}` with `ExistingWorkPolicy.REPLACE`, so
    a second reminder in one reply replaced the first WorkManager request.
    Fix: unique suffix per schedule call. Proof: `ScheduleCollisionTest` failed
    on 0.9.51 (same name, one work item) and passes now.

19. **A memory database failure became “No memories matched”. (FIXED 0.9.52)**
    Found on re-read of finding 13: `activeRows()` swallowed a failed
    `activeRecent` read into an empty list, and an exception from recall escaped
    uncaught. Fix: failures propagate to one honest
    `memory_recall failed: could not read the memory database …` result; real
    STOP is still rethrown. Proof: `MemoryRecallDbFailureTest` failed on 0.9.51
    (uncaught failure) and passes now.

20. **A C call ignoring Python STOP left the interpreter reusable. (FIXED 0.9.52)**
    Found on re-read of finding 14: when the trace stop signal could not
    interrupt a native call, STOP returned promptly but the worker stayed alive
    inside CPython, so a later script could run beside it (the M-9 hazard).
    Fix: after the 250 ms stop grace, a live worker marks the interpreter
    runaway so further `python_exec` runs refuse until restart, with the same
    honest message. Proof: the second case in `PythonStopPromptTest` failed
    before the `onStillRunning` call was wired and passes now.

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
