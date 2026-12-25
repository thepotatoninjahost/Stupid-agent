# Rules audit

This page checks the app against `docs/RULES.md`, one rule at a time, in the order the rules page states them.

**Last checked: 2026-12-20, after order 9 (role-based app builder, resume card repair and model failover in app jobs), version 0.9.75-beta.** Rule 6 was re-read on 2026-12-25 against 0.9.78-beta (code 125) after order 11, the model-owned app builder; every other line on this page is still the 0.9.75 check. Earlier revisions of this page were written against 0.9.40 and were stale; each line below was rechecked against the source now. Paths are under `app/src/main/java/host/vorv/` unless full test paths are shown.

Status counts: **16 OBEYED, 1 NEEDS MR.ZEDMIN (rule 13), 0 BROKEN, 0 UNKNOWN.**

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

All six breaks listed on the rules page are fixed in code and covered by tests: web search uses the browser page; round and time walls are gone; consent carries a five-line plan; finish/stuck/needs-you notices use `FinishNotifier`; memory recall is meaning-first with exact-identifier fallback; the project reader reaches `computer/projects` as `/projects`. Rule 13 is not a code defect that can be finished without Mr.Zedmin's provider/payment choice.
