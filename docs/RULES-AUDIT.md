# Rules audit — at HEAD `d8f07b1`

**Date:** 27 December 2026. **Tree:** `d8f07b1` (0.9.89-beta, versionCode 136). **Rules page:** `docs/RULES.md` (the owner's own words; it outranks every other document in this repository).

This page replaces the 0.9.75 snapshot at the top of this file; the old snapshot is kept below, under "superseded", so nothing is erased. The old snapshot was 14 releases stale and wrongly recorded rule 2 as OBEYED by citing files that no longer exist — the on-phone model stack was deleted by `3887f1a` on 25 December.

**Method:** each rule was checked against the code at HEAD. `OBEYED` means the code does what the rule says; `PARTIAL` means it does the substance but a stated part of the rule is unmet; `BROKEN` means the code contradicts it; `NOT IMPLEMENTED` means there is no code for it; `MOOT` means the owner decided the thing is gone, so there is nothing to obey.

**No phone.** Nothing below is a device result.

## Score

| verdict | rules |
|---|---:|
| OBEYED | 13 |
| PARTIAL | 1 |
| NOT IMPLEMENTED | 1 |
| MOOT | 2 |
| BROKEN | 0 |

## Rule by rule

| # | rule (owner's words, abridged) | verdict | evidence at HEAD |
|---:|---|---|---|
| 1 | "Of course keep vorv is supposed to be able to fix itself, modify itself and update itself." | **OBEYED** | `healer/HealingAgent.kt` (crash → plan → patch dex → verify), `watchdog/HotPatcher.kt` (loads the patch at next start; rolls back a patch that makes things worse — `:399`), `selfupdate/SelfUpdate.kt` + `tools/SelfUpdateTool.kt` (finds the CI release, verifies, asks, installs). One caveat carried as finding N-1: the update *trust anchor* is a public key — the mechanism obeys the rule, its key does not deserve trust. |
| 2 | On-phone 9B model (OmniCoder-9B, 5.31 GB) — HELD, not decided | **MOOT** | Removed by the owner's own decision of 25 December (`3887f1a`): `llm/LocalLlm.kt`, `llm/ModelManager.kt`, `llm/ModelRepository.kt`, `llm/FallbackLlm.kt` and the weights are gone. Vorv is cloud-only. |
| 3 | "Training a small model on the phone from the ledger, promoted only if it wins: **KILL**" | **MOOT** | `learn/Trainer.kt`, `TrainingWorker.kt`, `PromotionGate.kt`, `EvalSuite.kt`, `Inference.kt`, `Tensor.kt`, `Tokenizer.kt`, `WeightsStore.kt`, `GenerationStore.kt`, `GpuImport.kt`, `GpuIntake.kt`, `GpuBundleZip.kt` — all deleted in `3887f1a`. Nothing on the phone trains a model. This is a decision about value, not a claim that on-phone training is impossible — `docs/research/brain.md` must not be cited as evidence of impossibility. |
| 4 | Knowledge web of nodes and links: KEEP | **OBEYED** | `knowledge/KnowledgeGraph.kt` (typed edges, activation, decay), `kernel/KnowledgePrompt.kt` — the graph's section is appended to every prompt (`AgentViewModel.kt:2413,2551`). The owner's direction (association by nearness, spreading activation, decay, recombination) is only partly built: the edges are flat with typed edges and keyword matching; `knowledge/KnowledgeWebMeaning.kt` is a first pass at meaning-based association. |
| 5 | Memory: KEEP. Keyword matching as the way to find it: KILL. "Recall must work by meaning, not by shared words." | **OBEYED** | `knowledge/MemoryMeaningIndex.kt` + `MeaningRecall.kt` are the live path (`AgentViewModel.kt:150,642,1306`). The keyword path is not used for recall. |
| 6 | "A build is not done until Vorv has run it and seen it work." | **OBEYED (device-unproven)** | `tools/NativeTestTool.kt` installs the built app, drives it through `nativeapp/UiAutomationService.kt`, and reports what it saw; `tools/BuildAppTool.kt` refuses to call a build done outside the computer tree. What it has actually seen is an emulator — the S25 has not yet been the judge. |
| 7 | "Vorv's own computer… it must not depend on other apps… the 203 MB of build tools must not sit behind a download that can fail silently." | **OBEYED** | `linux/LinuxSystem.kt` runs the Debian 12 guest under proot with its own JVM and Android SDK; the payload ships inside the APK (`app/build.gradle.kts` `checkPayload`, wired into `preBuild`), so there is no download that can fail silently at install time. First-run provisioning writes a stamp and a failure is reported (`linux/LinuxSystem.kt:747`). |
| 8 | Consent: "before anything that changes his phone or his app, Vorv brings him a PLAN in plain words: what it wants to do, why, what it touches, what could go wrong, and how it will prove it worked." | **OBEYED** | `agent/ConsentPlan.kt` — five required lines; a blank or missing line means the action does not run at all. The dialog shows the plan; the raw command is folded away but still reachable (`ConsentRequest.rawDetail`). `agent/ConsentGate.kt` has three outcomes (allowed / denied / no answer) and a timeout that reports. |
| 9 | "If i accept a plan then it should be able to take as many rounds as it needs… no 20-round cap and no 5/15-minute wall." | **OBEYED** | `kernel/CognitiveKernel.kt` has no iteration ceiling; it ends on completion, on failure, on STOP, or on the prompt budget — and each ending states which. Per-tool call budgets (`Tool.maxCallsPerTask`) and a per-request deadline exist; those are tool and network limits, not a plan-level round cap. |
| 10 | "Vorv should be able to search everywhere and everything it can… Any search service is allowed." | **OBEYED** | `tools/WebTools.kt` fetches through a guarded client (per-hop host checks, bounded reads, redirects walked by hand — `:320-371,428-430`); `web/` is Vorv's own browser; the search itself is a configurable page with no key (`ui/screen/SettingsScreen.kt:331-335`). No outside service is required and none is forbidden. |
| 11 | "If Vorv needs help getting something… it should let me know. And bring me a plan and price… If it comes to me with a plan or a reason why it needs access… Vorv should be able to do anything." | **PARTIAL** | The consent machinery to bring a plan exists and is used. The **price** half does not: there is no path in the app that needs an account, a key or a payment, so nothing brings a price. The rule is satisfied by doing nothing today and would be broken the moment a paid service is added without a price in the plan. P2-1 in `docs/ROADMAP.md` is the fix. |
| 12 | Notifications: "Keep so it can notify me when it is done. Or needs something from me… even if the app is closed." | **OBEYED** | `service/FinishNotice.kt` carries FINISHED / FAILED / NEEDS_YOU; the task runs in a foreground service (`service/AgentService.kt`); `service/FinishBootReceiver.kt` catches a task that did not survive a reboot. One wording defect carried as N-6: a task the owner stopped is reported as "the phone restarted". |
| 13 | Second watchdog process that restarts Vorv if it dies: KEEP | **OBEYED** | `watchdog/WatchdogService.kt` (a second process), with a relaunch breaker (`watchdog/RelaunchBreaker.kt`) and a tested heartbeat path. |
| 14 | "Vorv itself rents a machine in the cloud, trains there, brings the result back and tests it on the phone. It shows him the plan and the price first, and he approves before any money is spent." | **NOT IMPLEMENTED** | There is no code anywhere that rents a machine, submits a training job, evaluates a candidate, promotes it or brings a model back. `learn/` can export a corpus (`learn/CorpusExport.kt`) and nothing can import one. The training scripts that exist (`tools/train/*.py`) need a GPU and a PC. This is the one rule with no code at all. |
| 15 | Project reader: "It reads only the folder he picked… his projects live in Vorv's own computer folder. It must read both." | **OBEYED** | `project/ProjectContext.kt:104-120` adds a "Vorv's own computer" section with the guest's real paths, alongside the picked folder; `project/Retriever.kt` indexes both. |
| 16 | Source markers on claims: KEEP — "A claim with no source must never read like a proven fact." | **OBEYED** | `kernel/CitationStripper.kt` — inline tags are numbered only when a tool-backed predicate accepts them, and a rejected tag becomes `[uncited]` rather than a proof chip (`CognitiveKernel.kt:646,759`); an answer with no evidence at all is prefixed `[uncited]`. |
| 17 | Driving a web page in a built-in browser window: KEEP | **OBEYED** | `web/WebAppHarness.kt` (the harness), `tools/BrowserAutomateTool.kt` (the driver), `web/GuardedWebViewClient.kt` (the network guard). |

## The rules page's own "already-known breaks"

All six are fixed in the code at HEAD:

| the break as stated on the rules page | state at HEAD | evidence |
|---|---|---|
| 1. Web search came from an outside service that needed a key. | FIXED | `tools/WebTools.kt:43-44` — search uses Vorv's own browser and a configured search page; no key slot exists. |
| 2. The round cap (20) and the time walls (5 and 15 minutes) still cut tasks off. | FIXED | `kernel/CognitiveKernel.kt` — no iteration ceiling; the kernel stops on completion, failure, STOP or prompt budget and says which. |
| 3. Consent still shows a raw command with yes/no, not a plan. | FIXED | `agent/ConsentPlan.kt` — five required lines; a blank line means the action does not run. |
| 4. A notification for a finished or stuck task needs the app to be open. | FIXED | `service/FinishNotice.kt` (NEEDS_YOU), foreground service, `FinishBootReceiver`. |
| 5. Memory is found by keyword, not by meaning. | FIXED | `knowledge/MemoryMeaningIndex.kt`, `MeaningRecall.kt` are the live recall path. |
| 6. The project reader cannot see Vorv's own computer folder. | FIXED | `project/ProjectContext.kt:104-120`. |

## What this page does not claim

- It does not claim that anything works on the phone. Every device behaviour above is a code reading.
- It does not claim rule 14 can be done cheaply. Renting a machine is money, and the rule requires the owner's approval and price before any of it is spent.
- It does not claim the knowledge web is what the owner described. The edges are flat and typed; `knowledge/KnowledgeWebMeaning.kt` is where that work stands.

---

# Superseded: the 0.9.75 snapshot (kept for the record)

# Rules audit

This page checks the app against `docs/RULES.md`, one rule at a time, in the order the rules page states them.

**Last checked: 2026-12-20, after order 9 (role-based app builder, resume card repair and model failover in app jobs), version 0.9.75-beta.** Rule 6 was re-read on 2026-12-25 against 0.9.78-beta (code 125) after order 11, the model-owned app builder; every other line on this page is still the 0.9.75 check. Earlier revisions of this page were written against 0.9.40 and were stale; each line below was rechecked against the source now. Paths are under `app/src/main/java/host/vorv/` unless full test paths are shown.

Status counts: **16 OBEYED, 1 NEEDS MR.ZEDMIN (the "growing the model" rule), 0 BROKEN, 0 UNKNOWN.**

The "Waiting for his decision" list on the rules page is a list of questions, not rules. The goal paragraph and the "pass is done" summary state no separate rule, so they have no section here.

---

## 1. Self-repair / self-modify / self-update: KEEP

**Status: OBEYED.**

- `SelfFixTool` asks for consent with the plan before changing anything (`ctx.askConsent(planMessage(plan))`) and asks again before applying the patch.
- `HotPatcher.quarantineIfCrashed` rolls back a patched class that crashes during probation.
- `SelfUpdateTool` asks before a push (`ctx.askConsent(selfChangeConsent(...))`); `SelfUpdate` enforces path rules and drift reporting.
- `PatchRegistry.DISPATCH_BASES` is the fixed list of classes a patch may replace.

## 2. Training a small model on the phone from the ledger, promoted only if it wins: KEEP

**Status: OBEYED.**

- `TrainingWorker` reads the learning ledger (`ledger.rows()`), runs `Trainer(...).run` on the phone, and records `PromotionGate.explain`.
- `PromotionGate.decide` refuses a candidate that is worse on any measured axis, or better on none.

## 3. Knowledge web: KEEP

**Status: OBEYED.**

- The web is built into every prompt (`AgentViewModel.knowledgeSection`, `KnowledgePrompt.section`).
- `KnowledgeGraph.activate` spreads activation over edges and `KnowledgeGraph.decay` decays salience.
- Association by nearness: `KnowledgeWebMeaning` stores web node vectors in `memory_vectors` under `web:<node id>` and `MemoryLearner`/`MemoryWriteTool` wire `related` edges by meaning closeness (word overlap is only the fallback when meaning is off/unavailable).
- Meaning-based seeding: `AgentViewModel.knowledgeSection` passes meaning nearness into `KnowledgeGraph.activate`, so a node with no shared word wakes when it means the same thing. The prompt path is pinned by `KnowledgeWebRule3Test`.
- `memory_web` query seeds by meaning (word matches fill spare slots), shows `--near` associations from stored vectors on the phone (no cloud call, so nearness still works when the provider is down), and shows `--through` paths for notes related through another note; `node` lists meaning-near and through-notes too.
- Explicit word/phrase request: `memory_web` query with `match='words'` returns only notes that literally contain the requested whole word or phrase in order (no substring or reordered-word matches).
- Recombination across unrelated notes: meaning-remote notes get a weak `recombines` edge and awake notes are paired with remote real notes in a `Recombination` block in the prompt; no new note text is invented. Pinned by `KnowledgeWebRule3Test` (5 tests failed on old HEAD, pass after the change) and `MemoryRule6Test` (6 tests failed on old HEAD, pass after the change); `MemoryRule6OfflineNearTest` pins nearness from stored vectors when the cloud times out (2 tests failed before that change, pass after).
- Order 7 research fixes: `KnowledgeGraph.activate` fuses word and meaning evidence instead of max(), damps spread into many-link hubs (synaptic scaling toward two links), and fades old edge weights on read (`agedWeight`, floor 0.2, no deletion); `relationPaths` applies the same fade. Edge timestamps are passed at every call site. Pinned by `KnowledgeGraphOrder7Test` (4 tests failed to compile before the change, pass after).

## 4. On-phone 9B model (OmniCoder-9B, 5.31 GB): HELD

**Status: OBEYED (held, no action).** The code uses the model for the two jobs the rules page names, and nothing else.

- It is the only on-device model, at 5.31 GB (`LocalLlm`).
- It answers a chat in local mode (`ModelRepository`) and writes self-repair patches (`SelfFixTool`).
- Training does not use it; `Trainer` builds a new small generation from ledger rows.

## 5. Memory: KEEP. Keyword matching as the way to find it: KILL

**Status: OBEYED.**

- `MemoryRecallTool` asks `MeaningRecall` first and only fills remaining slots with word matches (`MemoryTools.kt`, `meaningPrimary` before `wordExtra`). A meaning-only note can no longer be crowded out by a word hit when `limit` is reached.
- Explicit word/phrase request (owner's correction, 2026-12-18): `memory_recall` with `match='words'` returns only notes that literally contain the requested whole word or phrase in order, and says so.
- Relation: `memory_recall` shows related memories seeded from the direct hits — near in meaning through stored vectors (`MeaningRecall.near`, including notes with no shared words; no cloud call, so it still works when the provider is down) and linked directly or through another note via the knowledge web (`KnowledgeGraph.relationPaths`, two hops, path named).
- Exact identifiers such as error codes and file names still match directly through the word path when meaning finds nothing (or when the setting is off/no key is available).
- `MemoryMeaningIndex` stores vectors on the phone and catches up new or changed notes in batches; `MemoryWriteTool` indexes a note as it is written.
- When meaning is unavailable or off, the answer says plainly that word matching was used (`WORD_ONLY_NO_KEY` / `WORD_ONLY_UNAVAILABLE`), never silently.
- New tests: `MemoryMeaningPrimaryTest` (meaning keeps the first slot; exact identifier still found), `MemoryMeaningRecallTest` contracts, `MemoryRule6Test` (literal word/phrase, near-in-meaning relation, and through-other-notes relation for recall and the web; all 6 failed on old HEAD), `MemoryRule6OfflineNearTest` (nearness from stored vectors during a cloud timeout; 2 failed before the change), and `KnowledgeGraphOrder7Test` (hybrid word+meaning seeding, hub fan-in dampening, and edge fading on read; 4 tests failed before the change).

`memory_web` query and `KnowledgeGraph.activate` seed by meaning through `KnowledgeWebMeaning`; `memory_web` query also shows near and through-other-notes relations and supports the explicit `match='words'` path (token matching remains only as the fallback when meaning is off/unavailable or for exact identifiers).

## 6. Testing what it built (native_test): KEEP. A build is not done until Vorv has run it and seen it work

**Status: OBEYED.**

- `BuildAppTool` requires non-empty `steps` and always runs `NativeTestTool` on the exact built APK.
- It returns `BUILD OK` only when the phone test passed; a failed test returns `BUILD NOT PROVEN` with the test output and the reason.
- `NativeTestTool` refuses a run with no steps (`no steps ran, so the app is not proven to work`) and needs the owner to enable the accessibility service.
- Order 11 (0.9.78): an app job's phone test is built from the model's own plan, not from an app-specific script — it opens the launcher, then clicks and asserts each planned screen's title (`AppJob.testOnPhone`, `appbuild/AppJob.kt:1476-1523`). A failed test **parks the job and asks** rather than finishing it: "The app was built and signed, but it is not proven on the phone: … Shall I install it and run the phone test again?" (`AppJob.kt:1014-1018`).
- The "N of M steps passed" on the card is counted from the test's own `ok ` / `FAIL` lines, and each failure message carries the same counts (`AppJob.kt:1543-1548`, `appbuild/AppBuildCard.kt:52-53`), so the card cannot print a fixed number. Read on 2026-12-25; the end-to-end build test asserts the built APK independently with `apksigner verify` and `aapt2` (`app/src/test/java/host/vorv/appbuild/AppJobEndToEndTest.kt:152-172`).

## 7. Vorv's own Linux computer (Debian 12 inside the app): KEEP

**Status: OBEYED.**

- It runs its own userland with no root and no Termux (`LinuxSystem`, Debian 12 root filesystem).
- The Linux payload is part of the APK; build tools are fetched/verified with apt's sha256 and checked against the package inventory (`LinuxToolchain`, `ToolchainInventoryTest`).
- `LinuxRunTool` now checks `guest.isAvailable()` before asking for consent or using the session grant (new `LinuxRunToolAvailabilityTest`).

## 8. Consent: a PLAN in plain words, not a raw command with yes/no

**Status: OBEYED.**

- `ConsentPlan` carries the five plain lines (what, why, what it touches, what can go wrong, how it will prove it worked); `ToolContext.askConsent` refuses an unexplained action without opening a dialog.
- `ShellTool`, `LinuxRunTool`, `ComputerFileTools` writes, installs, pushes and self-changes all go through the plan-aware consent path.
- `ShellTool` and `LinuxRunTool` offer the session grant only through the same gate, and every auto-run is audited.

## 9. Round and time limits: KILL once a plan is accepted

**Status: OBEYED.**

- The kernel loop has no round cap (`CognitiveKernel.kt` `while (true)`), and the 5/15-minute task wall is gone.
- STOP still cancels at once.
- Repeated identical calls, repeated failed calls, exhausted tool budgets and repeated model timeouts stop and ask instead of spinning.
- A long task reports its measured cost (rounds, requests, tool calls, wall time) in the chat.

## 10. Web search: no service that needs a key or an account. Web itself: KEEP

**Status: OBEYED.**

- `web_search` opens the configured results page in Vorv's own browser and reads its links (`WebTools.kt`); no outside search service, key or account is used.
- Setup has an ordinary "Web search page" field; `SecretsStore` keeps only provider keys.

## 11. Notifications and reminders: KEEP. Reach him when a task finishes AND when it is stuck, even if the app is closed

**Status: OBEYED.**

- `FinishNotifier` posts a notification on its own channel with the task name and result; `FinishNotice` has FINISHED, FAILED and NEEDS_YOU outcomes.
- `AgentViewModel` posts a notice at task end (`tellHim`), on failure (`tellHimFailed`), and before a consent/question waits for an answer (`tellHimNeedsYou`).
- `FinishBootReceiver` reposts an unposted notice after boot; when Android blocks notifications or battery saver may hold them, the chat says so plainly.

## 12. Second watchdog process that restarts Vorv if it dies: KEEP

**Status: OBEYED.**

- `WatchdogService` runs in its own process (`android:process=":watchdog"` in `AndroidManifest.xml`).
- On main-process death it captures diagnostics, posts a notification and tries to relaunch.

## 13. Growing the model: Vorv rents a cloud machine, trains, brings it back and tests it on the phone

**Status: NEEDS MR.ZEDMIN.**

- What exists is a zip the owner imports (`GpuIntake.import`) and on-phone training (`TrainingWorker`, `Trainer`).
- No cloud rental client, pricing and approval flow exists. Choosing a paid GPU provider and approving spending is Mr.Zedmin's decision; per the order no fake client was built and no money was spent.

## 14. Project reader: KEEP AND FIX. It must read both his picked folder and Vorv's own computer folder

**Status: OBEYED.**

- `ProjectContext.build` includes the picked SAF folder's outline plus the `## Vorv's own computer` section (`ProjectContext.computerSection`, `ProjectIndexCache`).
- `ComputerFiles.forApp` reads `filesDir/linux/rootfs`, the proot home `filesDir/linux/home` as `/root`, and now exposes built app projects in `filesDir/computer/projects` as `/projects`.
- Path traversal and symlink escape out of either root are refused (`inside` check); `ComputerProjectReaderTest` pins listing and reading `/projects/notesapp/...` and the traversal refusals.
- `ComputerFiles.readOutcome` distinguishes NotFound from a real read failure (for example a folder), so `file_read` no longer reports a failed read as "File not found".

## 15. Top rule: "Vorv is an honest app. Vorv does not lie or hide things."

**Status: OBEYED.**

- `BuildAppTool` says `BUILD OK` only after `native_test` passed; an untested/failed build says `BUILD NOT PROVEN` with the real failure.
- `ComputerFileTools.computerReadResult` reports a failed read with its reason instead of claiming the file is missing.
- `MemoryRecallTool` says when words were used instead of meaning; `Supervisor`/brain/error paths avoid silent success claims and `SilentFailureGuardTest` guards swallowed failures.

## 16. Source markers on claims: KEEP

**Status: OBEYED.**

- An answer with no tool citation and no inline citation is prefixed `[uncited]` (`CognitiveKernel.kt`); `CitationStripper` strips only validated markers.
- The chat shows the "uncited — no tool evidence" chip and a chip for every captured source (`ChatScreen.kt`).

## 17. Driving a web page in a built-in browser window: KEEP

**Status: OBEYED.**

- `BrowserAutomateTool` drives a built-in WebView.
- `WebTestTool` serves a built web app on loopback and exercises it with pass/fail checks (`LocalAppServer`, `WebAppHarness`).

---

## Summary

- OBEYED: 16 (rules 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 14, 15, 16, 17).
- NEEDS MR.ZEDMIN: 1 (rule 13 — choose and approve a paid cloud GPU provider; nothing was spent).
- BROKEN: 0. UNKNOWN: 0.

All six breaks listed on the rules page are fixed in code and covered by tests: web search uses the browser page; round and time walls are gone; consent carries a five-line plan; finish/stuck/needs-you notices use `FinishNotifier`; memory recall is meaning-first with exact-identifier fallback; the project reader reaches `computer/projects` as `/projects`. The "growing the model" rule is not a code defect that can be finished without Mr.Zedmin's provider/payment choice.
