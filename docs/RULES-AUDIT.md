# Rules audit

This page checks the app against `docs/RULES.md`, one rule at a time, in the order the rules page states them.

How each line was decided: I read the source file named in the evidence myself. A status of OBEYED or BROKEN always carries a file and a line from that read. I did not run a build, a test, or the app on a phone, so this page says what the source does, not what the owner's Galaxy S25 does with it.

Path shortcut: `AgentViewModel.kt:1504` means `app/src/main/java/host/vorv/AgentViewModel.kt:1504`. The same shortcut applies to every Kotlin file below. Test paths are written in full.

The "Waiting for his decision" list on the rules page is a list of questions, not rules. Each of those questions is audited at the decision that settles it. The goal paragraph and the "pass is done" summary state no separate rule, so they have no section here.

Status counts: **8 OBEYED, 9 BROKEN, 0 UNKNOWN**.

---

## 1. Self-repair / self-modify / self-update: KEEP

**Status: OBEYED.**

- A self-fix shows the plan first and asks: `SelfFixTool.kt:268` (`ctx.askConsent(planMessage(plan))`), then asks again before the patch is applied: `SelfFixTool.kt:321`.
- A crash in a patched class is rolled back: `HotPatcher.kt:381` (`quarantineIfCrashed`), with the rollback reason at `HotPatcher.kt:405-406`.
- A push of Vorv's own code asks first: `SelfUpdateTool.kt:303` (`ctx.askConsent(selfChangeConsent(...))`).
- The set of classes a patch may replace is fixed on purpose: `PatchRegistry.kt:42` (`DISPATCH_BASES`, 20 classes).

## 2. Training a small model on the phone from the ledger, promoted only if it wins: KEEP

**Status: OBEYED.**

- The worker reads the learning ledger: `TrainingWorker.kt:57` (`ledger.rows()`), runs the trainer on this phone: `TrainingWorker.kt:78` (`Trainer(...).run`), and records the gate's decision: `TrainingWorker.kt:103` (`PromotionGate.explain`).
- The gate refuses a candidate that is worse on any measured axis, or better on none: `PromotionGate.kt:53` (`decide`).

## 3. Knowledge web: KEEP

**Status: OBEYED.**

- The web is built into every prompt: `AgentViewModel.kt:1900` (`knowledgeSection`), formatted by `KnowledgePrompt.kt:24` (`section`).
- Activation spreads over edges and decays: `KnowledgeGraph.kt:74` (`activate`), `KnowledgeGraph.kt:144` (`decay`).

The rules page adds a note for build work: the web is still flat links with keyword matching, and the direction he wants is association by nearness, spreading activation, decay, and recombination. Spreading activation and decay exist in `KnowledgeGraph.kt:74` and `KnowledgeGraph.kt:144`. Recombination across unrelated notes is not in that class; that gap is a build note, not a separate rule.

## 4. On-phone 9B model (OmniCoder-9B, 5.31 GB): HELD

**Status: OBEYED (held, no action).** The code uses the model for the two jobs the rules page names, and nothing else.

- It is the only on-device model, at 5.31 GB: `LocalLlm.kt:27-28`, `LocalLlm.kt:36`.
- It answers a chat in local mode: `ModelRepository.kt:230` (`LocalLlm(...)`).
- It writes self-repair patches: `SelfFixTool.kt:226` (`LocalLlm(...)`).
- Training does not use it. The trainer builds a new small generation from ledger rows: `TrainingWorker.kt:78`, `Trainer.kt:21`, `Trainer.kt:66`.

## 5. Memory: KEEP. Keyword matching as the way to find it: KILL

**Status: BROKEN.**

- The recall tool says it searches by keyword: `MemoryTools.kt:132` ("Search long-term memory by keyword").
- The candidates come from FTS4 word matching and a `LIKE` fallback: `MemoryTools.kt:195`, `Daos.kt:62` (`searchFtsActive`), `Daos.kt:82` (`searchLikeActive`).
- The ranker then orders those candidates by shared tokens: `MemoryRanker.kt:47` (`score`), `MemoryRanker.kt:50` (`overlap`).

What would have to change: recall must find candidates by meaning (an embedding or a model-scored pass over the stored rows), with a direct exact-match path kept only for identifiers such as error codes and file names.

## 6. Testing what it built (native_test): KEEP. A build is not done until Vorv has run it and seen it work

**Status: BROKEN.**

- `build_app` reports success as soon as the APK is signed: `BuildAppTool.kt:87` (`output = "BUILD OK\n..."`). It never calls `native_test`.
- `native_test` is a separate tool that the model may or may not call: `NativeTestTool.kt:27`, `ToolRoster.kt:39`.

What would have to change: `build_app` must not report a build as done until `native_test` has run that exact APK and passed, or its result must say plainly "compiled, not tested".

## 7. Vorv's own Linux computer (Debian 12 inside the app): KEEP

**Status: OBEYED.**

- It runs its own userland with no root and no Termux: `LinuxSystem.kt:21`, `LinuxSystem.kt:29` (Debian 12 root filesystem).
- The Linux payload is part of the APK: `LinuxSystem.kt:27` ("Everything the system needs travels in the APK").
- The 203 MB of build tools are downloaded once, not shipped: `LinuxToolchain.kt:16-17`. The download is checked against apt's sha256 and refuses a mismatch: `LinuxToolchain.kt:231-233`.

## 8. Consent: a PLAN in plain words, not a raw command with yes/no

**Status: BROKEN.**

- The shell dialog is the raw command: `ShellTool.kt:116` (`"$CONSENT_PREFIX\n\n$command\n\nAllow?"`). The prefix is a heading, not a plan: `ShellTool.kt:199`.
- The install dialog names the package, path and size, and then asks yes/no: `NativeTestTool.kt:360`. It has no section for why, what could go wrong, or how the result will be proved.
- The self-fix path does carry a plan, which shows the shape the rule wants: `FixPlan.kt:52` (`FixPlan.consentText`: why, what changes, what happens on approve, what happens on deny).

What would have to change: every shell command, install, GitHub push and self-change must first build a plan with the five fields the rule names (what, why, what it touches, what could go wrong, how it will prove it worked) and show that plan before any yes/no.

## 9. Round and time limits: KILL once a plan is accepted

**Status: OBEYED.** The fixed caps were removed on 2026-12-10.

- The loop has no round cap: `CognitiveKernel.kt:307` (`while (true)`).
- The 5/15-minute task wall is gone. The send path calls the kernel directly: `AgentViewModel.kt:1706`; the boot path does too: `AgentViewModel.kt:2077`. No `CLOUD_TASK_TIMEOUT_MS` or `LOCAL_TASK_TIMEOUT_MS` remains.
- STOP still cancels at once: `AgentViewModel.kt:1490`.
- A repeated identical call stops and asks: `CognitiveKernel.kt:611`.
- Three timed-out requests in a row stop and ask: `CognitiveKernel.kt:387`.
- A long task reports its cost in the chat: `CognitiveKernel.kt:316-330`, `AgentViewModel.kt:603`, `KernelApi.kt:82`.

## 10. Web search: no service that needs a key or an account. Web itself: KEEP

**Status: OBEYED.** Changed on 2026-12-10.

- `web_search` does not call an outside search service. It opens the results page set in Setup in Vorv's own browser and reads its links: `WebTools.kt:48`, `WebTools.kt:130`. No key and no account are used.
- Setup has an ordinary "Web search page" field, not a secret field: `SettingsScreen.kt:364`.
- The key store has no live slot for a search service. On upgrade it deletes every saved entry that is not a provider key (`key.<id>`), and every provider key is kept: `SecretsStore.kt`.
- The owner can change the search page at any time; the query is added as `?q=`.
- `web_fetch` is unchanged.

No outside search service is named anywhere in this repository now. The upgrade deletion is by shape alone: any entry that is not `key.<id>` is removed, so no old slot name is needed.

## 11. Notifications and reminders: KEEP. Reach him when a task finishes AND when it is stuck, even if the app is closed

**Status: BROKEN.**

- While a task runs, the app starts a foreground service whose notification says "Working: ...": `AgentViewModel.kt:1592`. At the end of the task it stops that service: `AgentViewModel.kt:1826`. No completion notification replaces it.
- A notification is posted only when the model calls the `notify` tool and the owner approves the dialog: `SystemTools.kt:295`.
- Reminders do have their own scheduled path: `ScheduleTool.kt:178`, `ToolRoster.kt:50`. That does not cover a finished task or a task that is waiting for an answer.

What would have to change: the task's end path must post a completion notification, and the consent/stuck path must post a "needs your answer" notification. Both must use a notification that the owner can receive with no Vorv screen open.

## 12. Second watchdog process that restarts Vorv if it dies: KEEP

**Status: OBEYED.**

- The service runs in its own process: `AndroidManifest.xml:133` (`android:process=":watchdog"`).
- On main-process death it captures diagnostics, posts a notification and tries to relaunch: `WatchdogService.kt:26`, `WatchdogService.kt:544` (`notifyStoppedUnexpectedly`), `WatchdogService.kt:483-492` (the relaunch).

## 13. Growing the model: Vorv rents a cloud machine, trains, brings it back and tests it on the phone

**Status: BROKEN.**

- What exists is a zip the owner has to bring from elsewhere: `AgentViewModel.kt:759` (`GpuIntake.import(copy, root, champion)`), `GpuIntake.kt:15`.
- The other training path runs on the phone itself: `TrainingWorker.kt:78`.
- Neither path rents a machine, shows a price, or asks for money before spending it. I found no rental client and no price approval anywhere in `app/src/main/java`.

What would have to change: add a cloud job that shows the plan and the price first, waits for his approval, rents the machine, trains there, brings the result back, and runs `native_test` on the phone.

## 14. Project reader: KEEP AND FIX. It must read both his picked folder and Vorv's own computer folder

**Status: BROKEN.**

- The prompt section reads one folder only: `AgentViewModel.kt:1884-1892` uses `_state.value.workspaceUri` and nothing else.
- The index is built from that one tree: `ProjectIndexCache.kt:35` (`get(context, treeUri)`).

What would have to change: index both the SAF folder he picked and the app's own computer folder (where his projects and built apps live), and merge the two outlines for the prompt.

## 15. Top rule: "Vorv is an honest app. Vorv does not lie or hide things."

**Status: BROKEN.**

- `build_app` says "BUILD OK" from a signed APK alone: `BuildAppTool.kt:87`. It has not run the app and does not say the app was not run.

What would have to change: no success sentence may claim more than the check that produced it. An untested build must say "compiled, not tested"; a tested build must name the test that passed.

## 16. Source markers on claims: KEEP

**Status: OBEYED.**

- An answer with no tool citation and no inline citation is prefixed `[uncited]`: `CognitiveKernel.kt:428-431`.
- The chat shows an "uncited — no tool evidence" chip and a chip for every captured source: `ChatScreen.kt:109-117`, `ChatScreen.kt:119-126`.

## 17. Driving a web page in a built-in browser window: KEEP

**Status: OBEYED.**

- A built-in WebView is driven by the agent: `BrowserAutomateTool.kt:60`.
- A built web app is served on loopback and exercised in that WebView, with a pass/fail result: `WebTestTool.kt:23`, `WebAppHarness.kt:42`.

---

## Summary

- OBEYED: 10 (rules 1, 2, 3, 4, 7, 9, 10, 12, 16, 17).
- BROKEN: 7 (rules 5, 6, 8, 11, 13, 14, 15).
- UNKNOWN: 0.

Of the six breaks the rules page names, four remain. Numbers 1 and 2 are fixed.

1. Web search: FIXED on 2026-12-10. Search uses the browser and a page setting, with no key.
2. Round and time walls: FIXED on 2026-12-10 at `CognitiveKernel.kt:307`, `AgentViewModel.kt:1706`.
3. Consent is a raw command: `ShellTool.kt:116`.
4. A finish or stuck notification needs the app: `AgentViewModel.kt:1592`, `AgentViewModel.kt:1826`, `SystemTools.kt:295`.
5. Memory is found by keyword: `MemoryTools.kt:132`, `MemoryTools.kt:195`.
6. The project reader cannot see the computer folder: `AgentViewModel.kt:1884-1892`, `ProjectIndexCache.kt:35`.
