# Findings triage — every recorded finding, re-judged at HEAD d8f07b1

**Date:** 27 December 2026. **Tree:** `d8f07b1` (0.9.89-beta, versionCode 136). **Method:** each finding was re-judged by opening the cited code at HEAD and reading the region the finding names. No status was taken from any document, including the documents the finding came from.

## Why this file exists

`docs/REVIEW-VERIFICATION.md` claims "506 fixed / 0 still true" for the 512 findings in `docs/CODE-REVIEW.md`. That wording is not accurate and this file replaces it with a per-row verdict. The differences that matter:

- **96 findings are OBSOLETE, not fixed.** Their code was deleted by commit `3887f1a` (25 December 2026: the on-phone model, trainer, GPU-import and brain subsystems). A finding cannot be "fixed" if the file it describes no longer exists. For each one the file that is gone is named.
- **19 findings are still live.** They are listed in full below, with the code that proves it.
- **6 are NOT_A_DEFECT** — the analysis behind them does not hold against the code at HEAD.

## Verdict vocabulary

| verdict | meaning |
|---|---|
| FIXED | The defect is not present at HEAD; the repair is in the code, at the cited line. |
| LIVE | The defect is present at HEAD, exactly as described. |
| OBSOLETE | The cited file or code no longer exists. The file that is gone is named. |
| NOT_A_DEFECT | The analysis does not hold against the code at HEAD. |

## Counts

| verdict | count |
|---|---:|
| FIXED | 391 |
| OBSOLETE | 96 |
| LIVE | 19 |
| NOT_A_DEFECT | 6 |
| **total** | **512** |

Outside the 512, this pass has added **15** new findings, N-1 … N-15: 13 of
them are open at HEAD (N-1 … N-13) and **2 were found and fixed in the same
change** (N-14, N-15 — the self-update contract). They are listed in full
below, each with the code or the live release that proves it.

## Method, honestly stated

- Every row below was decided by reading code, not by reading a document. Where the code said the finding was already handled, the verdict is FIXED and the handling line is cited.
- The verification was done in eight independent passes over the finding list (65 findings each), each pass opening the cited files. Where two passes disagreed, the row was re-read by the reviewer before the verdict was recorded.
- Two verdicts were changed by the reviewer after reading the code a second time: **A-123** and **A-184** (both moved LIVE → NOT_A_DEFECT). The passes over-claimed on those two; the reviewer's reading is recorded here.
- The finding text is abbreviated to one line per row. The full original text is in `docs/CODE-REVIEW.md` Part I (1–240) and Part II (A-1…A-272).
- What this method cannot see: anything a test does not reach, and anything only the phone can show.

## The 19 live findings

| ID | severity | what is wrong | evidence |
|---|---|---|---|
| A-110 | LOW | The migration idempotence case still runs the migration once, and the 2→3 / 3→4 cases assert names only. | `app/src/test/java/host/vorv/data/MigrationTest.kt:94` |
| A-111 | LOW | The "restart" case reuses the cached SharedPreferences instance instead of re-reading the file, so it does not prove the key survives a process restart. | `app/src/test/java/host/vorv/data/SecretsStoreKeyStateTest.kt:86` |
| A-114 | LOW | The Kotlin `-cp` is asserted, but the D8 command's `-cp` value is never read back by any test. | `app/src/test/java/host/vorv/forge/ForgeRuntimeLauncherTest.kt:150` |
| A-118 | LOW | The watchdog `crash_detected` path through `of()` is untested. | `app/src/test/java/host/vorv/healer/DeathEvidenceTest.kt:27` |
| A-120 | LOW | `NativeCrashHistory` still labels every report "REAL"; `latestCrash` is untested. | `app/src/main/java/host/vorv/healer/NativeCrashHistory.kt:165` |
| A-121 | MEDIUM | The production `PatchDexLoader` path is never tested; every test uses a JVM stand-in. A patch that fails to load in the real loader would pass CI. | `app/src/test/java/host/vorv/healer/PatchVerifierTest.kt:37` |
| A-122 | MEDIUM | `FixPlan.recordStep` returns true for an unknown step index: the loop matches nothing, the file is rewritten unchanged, and the caller is told the step was recorded. The plan file then shows every step pending after a patch was applied. | `app/src/main/java/host/vorv/healer/FixPlan.kt:185-198` |
| A-126 | LOW | The 201-char cap is asserted at 400 absent / 200 present; the boundary itself is not pinned. | `app/src/test/java/host/vorv/kernel/ConversationPromptTest.kt:88` |
| A-132 | LOW | The associative-spread test still passes even if the edge-writing loop is deleted: both facts contain "porch light". | `app/src/test/java/host/vorv/knowledge/MemoryLearnerStoreTest.kt:155` |
| A-155 | LOW | `assertNotNull(listing)` is tautological; the in-APK-not-extracted and unresolved-path sentences are untested. | `app/src/test/java/host/vorv/linux/LinuxPayloadTest.kt:40` |
| A-156 | LOW | The identical host/guest bind branch is undriven by any test. | `app/src/main/java/host/vorv/linux/LinuxSystem.kt:503` |
| A-160 | LOW | The tar directory-entry mode is ignored; only default permissions are applied. | `app/src/main/java/host/vorv/linux/LinuxSystem.kt:955` |
| A-171 | LOW | `explainLlmFailure` matches HTTP 402 but ignores the `notEntitled` flag the exception already carries, so a body-only entitlement refusal gets the generic sentence. | `app/src/main/java/host/vorv/llm/LlmFailure.kt:19`, `llm/Llm.kt:201` |
| A-184 | NOT live | `modelsUrl` appends the path unconditionally, but the only caller passes registry base URLs, none of which ends in `/models`. **Reviewer correction:** the pass over-claimed this one. | `app/src/main/java/host/vorv/llm/provider/Provider.kt:408` |
| A-196 | LOW | The generic `Packages` attack cases assert only "failed"; no case exercises the function-`this` global-write route. | `app/src/test/java/host/vorv/tools/JsExecToolTest.kt:69` |
| A-209 | LOW | The silent-failure baseline counts raw source text (comments included) and still pins five deleted files (`learn/GpuImport.kt`, `learn/GpuIntake.kt`, `learn/Trainer.kt`, `llm/FallbackLlm.kt`, `llm/LocalLlm.kt`). The guard is looser than its comment claims. | `app/src/test/java/host/vorv/tools/SilentFailureGuardTest.kt:24-77` |
| A-211 | LOW | Version-window bounds, the missing-classes gate, dispatch success and the log cap are all untested in the hot-patcher. | `app/src/test/java/host/vorv/watchdog/HotPatcherTest.kt:235` |
| A-226 | LOW (doc) | `docs/NATIVE-APP-TESTING.md` says "Verified here" and cites 0.9.65-beta; the build ships 0.9.89-beta. The evidence is 24 releases old. | `docs/NATIVE-APP-TESTING.md:46` |
| A-228 | LOW (doc) | `docs/OWN-LINUX-SYSTEM.md` says "12/19 tests"; the files hold 13 and 20. | `docs/OWN-LINUX-SYSTEM.md:121` |
| A-256 | LOW | The rootfs `sha256` in the runtime manifest is the digest of *our own gzip output*; the compressor is not recorded, so the digest is not reproducible across gzip versions. | `tools/forge/runtime-manifest.json:132` |
| A-123 | NOT live | The unvalidated `strip()` still exists, but production calls `stripValidated` at both sites; `strip()` has no production caller. **Reviewer correction:** the pass over-claimed this one. | `app/src/main/java/host/vorv/kernel/CognitiveKernel.kt:646,759`, `kernel/CitationStripper.kt:21` |

The severity column above is the reviewer's, not the finding's. Full table with all 512 rows follows.

## Full table (512 rows)

| ID | verdict | evidence | why |
|---|---|---|---|
| #1 | FIXED | `llm/provider/ProviderPool.kt:120` | Removed id never becomes a route; saved model normalized |
| #2 | FIXED | `tools/WebTools.kt:43` | web_search now uses own browser page; no third-party search API or key |
| #3 | FIXED | `data/dao/Daos.kt:311` | IGNORE+UPDATE keeps original rowId; insert no longer REPLACE |
| #4 | FIXED | `project/Retriever.kt:277` | ProjectRecord.save writes temp file, syncs, atomic rename |
| #5 | FIXED | `project/SymbolExtractor.kt:148` | blockEnd tracks raw """ blocks; braces inside ignored |
| #6 | FIXED | `project/SymbolExtractor.kt:119` | Properties inside function bodies excluded from defs |
| #7 | FIXED | `project/Retriever.kt:96` | Single @Volatile Entry holds key+map; no torn combination |
| #8 | FIXED | `project/ProjectIndexer.kt:84` | Fingerprint hashes whole file bytes, not first 4KB |
| #9 | OBSOLETE | `brain/Value.kt (deleted 3887f1a)` | File deleted with the on-phone model stack |
| #10 | FIXED | `computer/ComputerHome.kt:54` | usedBytes cached for TTL; tree not walked per tool call |
| #11 | FIXED | `computer/Computer.kt:111` | Audit append synchronized and log rotated at MAX_AUDIT_BYTES |
| #12 | FIXED | `computer/ComputerHome.kt:77` | walkFileTree counts only regular files; symlinks not followed |
| #13 | FIXED | `computer/ComputerHome.kt:97` | reserve() makes quota check and promise one locked decision |
| #14 | FIXED | `computer/ComputerHome.kt:141` | scratchFor deletes, creates dir; hash suffix avoids collisions |
| #15 | FIXED | `computer/ComputerProbe.kt:36` | One pythonStarted and one readinessError per capability list |
| #16 | FIXED | `computer/AndroidJsSandbox.kt:138` | Stuck script handled in killable :js process, killed on timeout |
| #17 | FIXED | `computer/JsEngine.kt:44` | coerceAtLeast(1L); no 1000 ms floor |
| #18 | FIXED | `computer/JsRuntime.kt:46` | Console line truncated to remaining maxOutput before append |
| #19 | OBSOLETE | `brain/CharBrain.kt (deleted 3887f1a)` | File deleted |
| #20 | OBSOLETE | `brain/CharBrain.kt (deleted 3887f1a)` | File deleted |
| #21 | OBSOLETE | `brain/CharBrain.kt (deleted 3887f1a)` | File deleted |
| #22 | OBSOLETE | `brain/CharBrain.kt (deleted 3887f1a)` | File deleted |
| #23 | OBSOLETE | `brain/CharBrain.kt (deleted 3887f1a)` | File deleted |
| #24 | FIXED | `knowledge/KnowledgeGraph.kt:174` | Edges deduplicated by endpoints+relation |
| #25 | FIXED | `knowledge/MemoryLearner.kt:62` | "I am"/"I'm" only match a capitalized name now |
| #26 | FIXED | `knowledge/MemoryLearner.kt:410` | Pool widened by token search, not only newest 200 nodes |
| #27 | FIXED | `agent/ConsentGate.kt:126` | deferred completed outside state.update, after CAS block |
| #28 | FIXED | `kernel/ConversationPrompt.kt:53` | Blank turns filtered before takeLast(maxTurns) |
| #29 | FIXED | `kernel/ToolCallValidator.kt:94` | Schema type array handled; unreadable type skipped |
| #30 | FIXED | `kernel/CognitiveKernel.kt:165` | Only the new message is judged, not the composed prompt |
| #31 | FIXED | `kernel/CognitiveKernel.kt:330` | One precompiled ACTION_REQUEST_PATTERN for all verbs |
| #32 | NOT_A_DEFECT | `kernel/CognitiveKernel.kt:878` | callIndex computed before increment; numbering starts at 1 |
| #33 | FIXED | `kernel/CognitiveKernel.kt:330` | logEpisode wrapped in runCatching; run always returns TaskResult |
| #34 | FIXED | `healer/DeathEvidence.kt:77` | afterStart requires non-null prevBootStart |
| #35 | FIXED | `watchdog/CrashEvents.kt:55` | Claim decision under cross-process file lock plus JVM monitor |
| #36 | FIXED | `watchdog/CrashEvents.kt:95` | Failed marker write returns false; claim not recorded falsely |
| #37 | FIXED | `healer/HealingAgent.kt:291` | changedSiblingCode refuses rewrites touching unapproved siblings |
| #38 | FIXED | `healer/KotlinFence.kt:13` | Fence regex accepts "kt" tag and same-line closing fence |
| #39 | FIXED | `healer/HealingAgent.kt:325` | lastCallFailure reported instead of generic failure text |
| #40 | FIXED | `healer/HealingAgent.kt:860` | ToolUse answer becomes Answer.Failed with a stated reason |
| #41 | FIXED | `healer/HealingAgent.kt:679` | Null external dir falls back to context.filesDir |
| #42 | FIXED | `forge/ForgeCompiler.kt:194` | Budget 40 min; compiler destroyed forcibly on cancellation |
| #43 | FIXED | `healer/FixPlan.kt:125` | Plan files written via writeAtomically, never in-place writeText |
| #44 | FIXED | `healer/FixPlan.kt:102` | newId adds UUID suffix; same-millisecond plans cannot collide |
| #45 | FIXED | `healer/PatchVerifier.kt:293` | Signatures use binary type names, not simple names |
| #46 | FIXED | `healer/PatchVerifier.kt:234` | LinkageError caught, returns incomplete verification |
| #47 | FIXED | `healer/NativeCrashHistory.kt:84` | Query failure reported separately from empty history |
| #48 | FIXED | `healer/NativeCrashHistory.kt:111` | traceTail keeps the END of the tombstone |
| #49 | OBSOLETE | `learn/Trainer.kt (deleted 3887f1a)` | File deleted |
| #50 | OBSOLETE | `learn/Trainer.kt (deleted 3887f1a)` | File deleted; ledger survives but no trainer |
| #51 | OBSOLETE | `learn/Trainer.kt (deleted 3887f1a)` | Trainer.kt and Inference.kt deleted |
| #52 | OBSOLETE | `learn/Trainer.kt (deleted 3887f1a)` | File deleted |
| #53 | OBSOLETE | `learn/Trainer.kt (deleted 3887f1a)` | File deleted |
| #54 | OBSOLETE | `learn/Trainer.kt (deleted 3887f1a)` | File deleted |
| #55 | OBSOLETE | `learn/Tensor.kt (deleted 3887f1a)` | File deleted |
| #56 | OBSOLETE | `learn/Tensor.kt (deleted 3887f1a)` | File deleted |
| #57 | OBSOLETE | `learn/Tensor.kt (deleted 3887f1a)` | File deleted |
| #58 | FIXED | `learn/LearningLedger.kt:357` | forget matches whole words only, not bare substrings |
| #59 | FIXED | `learn/LearningLedger.kt:294` | assignSplits marks by position, not by blank dedupeKey |
| #60 | FIXED | `learn/LearningStore.kt:39` | One count() plus one delete; duplicate count removed |
| #61 | OBSOLETE | `learn/Tokenizer.kt (deleted 3887f1a)` | File deleted |
| #62 | OBSOLETE | `learn/SpeedRecord.kt (deleted 3887f1a)` | File deleted |
| #63 | OBSOLETE | `learn/VorvCore.kt (deleted 3887f1a)` | File deleted |
| #64 | OBSOLETE | `learn/EvalSuite.kt (deleted 3887f1a)` | File deleted |
| #65 | OBSOLETE | `learn/PromotionGate.kt (deleted 3887f1a)` | File deleted |
| #66 | OBSOLETE | `learn/GpuImport.kt (deleted 3887f1a)` | File deleted |
| #67 | OBSOLETE | `learn/GpuImport.kt (deleted 3887f1a)` | File deleted |
| #68 | OBSOLETE | `learn/GpuBundleZip.kt (deleted 3887f1a)` | File deleted |
| #69 | OBSOLETE | `learn/GpuBundleZip.kt (deleted 3887f1a)` | File deleted |
| #70 | OBSOLETE | `learn/GpuIntake.kt (deleted 3887f1a)` | File deleted |
| #71 | FIXED | `learn/CorpusExport.kt:107` | Export staged and renamed (writeAtomically) |
| #72 | FIXED | `tools/NetworkGuard.kt:50` | IPv4-mapped IPv6 unwrapped and judged by embedded address |
| #73 | FIXED | `tools/SafPaths.kt:55` | ".." segments and leading "/" in decoded docId tail refused |
| #74 | FIXED | `tools/ShellTool.kt:92` | guest.isAvailable() checked before the consent dialog |
| #75 | FIXED | `forge/ForgeProbe.kt:119` | Inventory hashing runs inside withContext(Dispatchers.IO) |
| #76 | FIXED | `forge/ForgeProbe.kt:86` | Cache key is payloadStamp(), distinguishing missing/present |
| #77 | FIXED | `forge/ForgeRuntime.kt:74` | Runtime staged in jvm.new and swapped after verification |
| #78 | FIXED | `forge/ForgeRuntime.kt:353` | copyAssetTree treats empty listing as directory on FileNotFound |
| #79 | FIXED | `forge/ForgeRuntime.kt:339` | Revision derived from shipped manifest digest |
| #80 | FIXED | `forge/PhoneBuilder.kt:655` | Password written and synced before keytool; staging file renamed |
| #81 | FIXED | `forge/PhoneBuilder.kt:675` | APK copied to .part then atomically renamed over deliverable |
| #82 | FIXED | `forge/ForgeCompiler.kt:250` | CompilerOutput appends/text() share one monitor; drainers joined |
| #83 | FIXED | `tools/ShellTool.kt:224` | CappedRead/readCapped deleted as dead policy code |
| #84 | FIXED | `tools/FileTools.kt:280` | stageDocumentWrite writes staging copy and swaps |
| #85 | FIXED | `tools/MemoryTools.kt:371` | Model limit clamped by recallLimit() to MAX_RECALL_RESULTS=50 |
| #86 | FIXED | `tools/MemoryWebTool.kt:112` | Top salience from dao.topBySalience(5), whole store ranked |
| #87 | FIXED | `tools/MemoryWebTool.kt:121` | Citation now carries the real top node id |
| #88 | FIXED | `tools/FileTools.kt:532` | listTruncationNote has a combined both-caps branch |
| #89 | FIXED | `tools/SystemTools.kt:110` | Share preview capped at 800 chars with hidden-count note |
| #90 | FIXED | `llm/LlmFailure.kt:25` | 429 sentence names no provider-specific quota |
| #91 | FIXED | `llm/Llm.kt:500` | Malformed 200 throws NonRetryableLlmException, rethrown without retry |
| #92 | FIXED | `llm/Llm.kt:1275` | Truncation marker names the byte cap that actually fired |
| #93 | OBSOLETE | `llm/FallbackLlm.kt (deleted 3887f1a)` | File deleted |
| #94 | FIXED | `llm/provider/ProviderChainLlm.kt:124` | routesForThisStep skips resting and key-refused doors |
| #95 | FIXED | `llm/provider/ModelCatalog.kt:65` | Listing request uses BrainHttp.applyAuth with provider style |
| #96 | FIXED | `llm/provider/ModelRescue.kt:69` | Candidates keep entries with unknown pricing |
| #97 | FIXED | `llm/provider/ModelRescue.kt:29` | Fault detected by typed ModelReplyException |
| #98 | OBSOLETE | `llm/LocalLlm.kt (deleted 3887f1a)` | File deleted |
| #99 | OBSOLETE | `llm/LocalLlm.kt (deleted 3887f1a)` | File deleted |
| #100 | OBSOLETE | `llm/LocalLlm.kt (deleted 3887f1a)` | File deleted |
| #101 | FIXED | `llm/Llm.kt:36` | Contract documents cloud-only engines; LocalLlm.kt deleted |
| #102 | OBSOLETE | `llm/ModelManager.kt (deleted 3887f1a)` | File deleted |
| #103 | OBSOLETE | `llm/ModelManager.kt (deleted 3887f1a)` | File deleted |
| #104 | FIXED | `llm/provider/Provider.kt:135` | Family match requires whole id segment |
| #105 | FIXED | `llm/ToolCallParser.kt:86` | parse takes complete flag; cloud sets done by finish_reason |
| #106 | OBSOLETE | `llm/ModelRepository.kt (deleted 3887f1a)` | File deleted |
| #107 | OBSOLETE | `llm/FallbackLlm.kt (deleted 3887f1a)` | File deleted |
| #108 | FIXED | `llm/BrainDoctor.kt:81` | Blank address reported OK as the default OpenRouter route |
| #109 | NOT_A_DEFECT | `llm/BrainFacts.kt:13` | No local mode exists; app is cloud-only |
| #110 | FIXED | `llm/BrainChoice.kt:110` | HTTP 402 is a hard failure, brain not reported usable |
| #111 | FIXED | `llm/BrainState.kt:34` | Facts persisted on a background executor |
| #112 | FIXED | `llm/BrainFactsStore.kt:40` | Failed rename keeps previous file; no non-atomic fallback |
| #113 | FIXED | `linux/GuestEgressProxy.kt:66` | Bounded ThreadPoolExecutor of 32 replaces thread-per-connection |
| #114 | FIXED | `linux/GuestEgressProxy.kt:245` | Every vetted address tried in order |
| #115 | FIXED | `linux/LinuxToolchain.kt:241` | .part deleted on every failed transfer |
| #116 | FIXED | `linux/LinuxToolchain.kt:62` | MB formatted with Locale.ROOT |
| #117 | FIXED | `linux/LinuxSystem.kt:747` | Stamp written atomically via writeStampAtomically |
| #118 | FIXED | `linux/LinuxSystem.kt:449` | Timeout path calls endGuest: SIGTERM first |
| #119 | FIXED | `linux/LinuxSystem.kt:997` | Executable restored when any exec bit is set |
| #120 | FIXED | `linux/LinuxSystem.kt:924` | Self-symlink compares guest-relative path with link's own path |
| #121 | FIXED | `watchdog/WatchdogService.kt:325` | Death handling moved to a dedicated thread |
| #122 | FIXED | `watchdog/RelaunchBreaker.kt:32` | Breaker timestamps persisted in a file |
| #123 | FIXED | `watchdog/HotPatcher.kt:469` | Manifest and consent registry written via writeAtomically |
| #124 | FIXED | `watchdog/HotPatcher.kt:399` | firstAppliedAt==0 counts as still in probation |
| #125 | FIXED | `watchdog/HotPatcher.kt:537` | renameTo result checked; copy+delete fallback |
| #126 | FIXED | `watchdog/HotPatcher.kt:576` | Load log read tolerates invalid JSON |
| #127 | FIXED | `watchdog/HotPatcher.kt:138` | Dex bytes read once; hash and signature gates share snapshot |
| #128 | FIXED | `watchdog/PatchKeys.kt:279` | Unparsable software keypair deleted so a fresh one is generated |
| #129 | FIXED | `watchdog/PatchRegistry.kt:88` | Newest loader inserted first; re-registration deduped |
| #130 | FIXED | `watchdog/PatchRegistry.kt:186` | Constructor chosen by type-compatibility score |
| #131 | FIXED | `tools/JsExecTool.kt:137` | Heap budget checked in instruction observer; OOM caught |
| #132 | FIXED | `tools/PythonExecTool.kt:113` | Mutex, consent map and interpreter state process-global |
| #133 | FIXED | `tools/PythonExecTool.kt:255` | Python.isStarted() checked each call |
| #134 | FIXED | `tools/PythonExecTool.kt:310` | runawayInterpreter poisons interpreter after hard timeout |
| #135 | FIXED | `tools/LinuxRunTool.kt:72` | Command runs on Dispatchers.IO |
| #136 | FIXED | `tools/LinuxRunTool.kt:45` | MAX_TIMEOUT_MS is 600s, matching the schema |
| #137 | OBSOLETE | `tools/BrainTool.kt (deleted 3887f1a)` | File deleted |
| #138 | OBSOLETE | `tools/BrainTool.kt (deleted 3887f1a)` | File deleted |
| #139 | FIXED | `tools/ComputerTool.kt:79` | timeout_ms read with isJsonNull guard |
| #140 | FIXED | `tools/ComputerTool.kt:77` | code read with isJsonNull guard |
| #141 | FIXED | `tools/NativeTestTool.kt:124` | Install consent asked before install; fail-closed |
| #142 | FIXED | `tools/NativeTestTool.kt:202` | assert_not_text absence must hold for whole step budget |
| #143 | FIXED | `tools/NativeTestTool.kt:236` | System dialog packages allowed, no false crash verdict |
| #144 | FIXED | `tools/NativeTestTool.kt:98` | Step budgets refused up front if they exceed phase budget |
| #145 | FIXED | `tools/BuildAppTool.kt:121` | APK outside computer tree now fails the build |
| #146 | OBSOLETE | `learn/GenerationStore.kt (deleted 3887f1a)` | File deleted |
| #147 | OBSOLETE | `learn/GenerationStore.kt (deleted 3887f1a)` | File deleted |
| #148 | OBSOLETE | `learn/GenerationStore.kt (deleted 3887f1a)` | File deleted |
| #149 | OBSOLETE | `learn/WeightsStore.kt (deleted 3887f1a)` | File deleted |
| #150 | OBSOLETE | `learn/WeightsStore.kt (deleted 3887f1a)` | File deleted |
| #151 | OBSOLETE | `learn/TrainingWorker.kt (deleted 3887f1a)` | File deleted |
| #152 | OBSOLETE | `learn/TrainingWorker.kt (deleted 3887f1a)` | File deleted |
| #153 | OBSOLETE | `learn/TrainingWorker.kt (deleted 3887f1a)` | File deleted |
| #154 | FIXED | `tools/ScheduleTool.kt:71` | Unreadable registry is Loaded.Unreadable, file untouched |
| #155 | FIXED | `tools/ScheduleTool.kt:167` | Process-wide Mutex serialises read-modify-write and cap check |
| #156 | FIXED | `tools/ScheduleTool.kt:366` | Cancel happens first; only cancelled entries forgotten |
| #157 | FIXED | `tools/BrowserAutomateTool.kt:174` | Per-task session clears cookies, storage, history, cache |
| #158 | FIXED | `tools/WebTools.kt:428` | Host checked before each request; IP literals judged in NetworkGuard |
| #159 | FIXED | `web/GuardedWebViewClient.kt:141` | Response body read and closed before WebView gets bytes |
| #160 | FIXED | `web/GuardedWebViewClient.kt:89` | Method and headers forwarded; body methods returned to WebView |
| #161 | FIXED | `web/WebAppHarness.kt:284` | Origin compares scheme, host and port |
| #162 | FIXED | `nativeapp/AppInstaller.kt:210` | Per-request uninstall action with receiver carrying verdict |
| #163 | FIXED | `nativeapp/AppInstaller.kt:62` | Install refused when APK declares Vorv's own package |
| #164 | FIXED | `nativeapp/UiAutomationService.kt:38` | Non-launchable packages ignored for foreground |
| #165 | FIXED | `web/WebVerdict.kt:102` | Absent non-boolean ok field is a failure with stated reason |
| #166 | FIXED | `AgentViewModel.kt:1017` | Key normalised before storage; bad paste never saved |
| #167 | OBSOLETE | `AgentViewModel.kt setLocalModel/swapModel (removed 3887f1a)` | Code removed |
| #168 | OBSOLETE | `llm/BrainFacts.kt (3887f1a)` | No localBytes/approxBytes fields any more |
| #169 | FIXED | `AgentViewModel.kt:3073` | Wipe now calls DataWipe.wipeBrainAndExports |
| #170 | FIXED | `AgentViewModel.kt:2751` | markCrashHandled only when result.ok |
| #171 | FIXED | `AgentViewModel.kt:2589` | Gate now BrainChoice.resolve(brainFacts(s)).usable |
| #172 | FIXED | `AgentViewModel.kt:1514` | Status read off the main thread |
| #173 | FIXED | `AgentViewModel.kt:2986` | Lesson episode written only when memory_write succeeded |
| #174 | FIXED | `AgentViewModel.kt:1292` | detailsJson built with JsonObject, not hand-rolled escaping |
| #175 | FIXED | `service/AgentService.kt:106` | Null-intent restart stops the service, returns START_NOT_STICKY |
| #176 | FIXED | `AgentViewModel.kt:296` | Pairing read from ordered transcript, no process-memory state |
| #177 | FIXED | `MainActivity.kt:100` | Death token held in a field for the connection's lifetime |
| #178 | OBSOLETE | `llm/ModelManager.kt (deleted 3887f1a)` | Cleanup now on IO at MainActivity.kt:177 |
| #179 | FIXED | `MainActivity.kt:329` | crashFallbackText builds a body for native deaths |
| #180 | FIXED | `MainActivity.kt:487` | Cancellation dismisses the dialog and completes the deferred |
| #181 | FIXED | `MainActivity.kt:375` | Boot completes on first pre-draw |
| #182 | FIXED | `BootTracer.kt:355` | BootTracer.wipe removes traces, counter and install id |
| #183 | FIXED | `BootTracer.kt:81` | traceDir falls back to filesDir when external storage is missing |
| #184 | FIXED | `VorvApplication.kt:626` | Crash report bytes are fsynced before the process dies |
| #185 | FIXED | `VorvApplication.kt:115` | Crash handler installed only outside the watchdog process |
| #186 | FIXED | `BootTracer.kt:202` | Crash counter written via atomic rename |
| #187 | FIXED | `tools/SelfUpdateTool.kt:592` | Consent text and commit message use real newlines |
| #188 | FIXED | `tools/SelfUpdateTool.kt:466` | NOT YET returns ok=false with a reason |
| #189 | FIXED | `tools/SelfUpdateTool.kt:606` | Stale APKs purged on later start |
| #190 | FIXED | `selfupdate/SelfUpdate.kt:170` | Both sides compared on apkContentsSigners |
| #191 | FIXED | `selfupdate/GitHubRepo.kt:311` | Run query scoped to the build workflow file |
| #192 | FIXED | `selfupdate/GitHubRepo.kt:372` | Rate-limit and SSO 403s explained separately |
| #193 | FIXED | `selfupdate/GitHubRepo.kt:288` | Streaming copy enforces the size bound without Content-Length |
| #194 | FIXED | `tools/SelfFixTool.kt:99` | Tool timeout 10 min; cloud kernel budget 3000s |
| #195 | FIXED | `ui/screen/ChatScreen.kt:31` | listState kept, animateScrollToItem on new messages |
| #196 | FIXED | `ui/VorvApp.kt:307` | 6 tabs with weight(1f), maxLines=1, softWrap=false |
| #197 | FIXED | `MainActivity.kt:186` | Prompt lives in activity, guarded by notifPermissionAsked flag |
| #198 | FIXED | `ui/screen/SettingsScreen.kt:59` | Provider fields resync from state; key cleared on change |
| #199 | FIXED | `ui/screen/SettingsScreen.kt:260` | "Saved" only when keyTestResult starts with tick |
| #200 | FIXED | `ui/screen/SettingsScreen.kt:822` | About text branches on linuxTestResult success |
| #201 | FIXED | `ui/screen/SettingsScreen.kt:819` | About says web/browser tools run without a prompt |
| #202 | FIXED | `ui/screen/MemoryScreen.kt:20` | xpProgress returns 1f at level boundary |
| #203 | FIXED | `ui/screen/MemoryScreen.kt:44` | Fields cleared only when teachOk; teach() reports failure |
| #204 | FIXED | `ui/screen/ToolsScreen.kt:62` | self_update listed; count is ready.size |
| #205 | FIXED | `CrashReportWorker.kt:87` | Retry bounded by MAX_ATTEMPTS=5 then Result.failure() |
| #206 | FIXED | `CrashReportWorker.kt:75` | crashNumber read from input; UNIQUE_WORK_NAME gone |
| #207 | FIXED | `ui/theme/Type.kt:14` | Styles carry no color; contentColor wins |
| #208 | OBSOLETE | `app/src/test/.../brain/CharBrainTest.kt (3887f1a)` | Test deleted |
| #209 | OBSOLETE | `app/src/test/.../learn/TrainerTest.kt (3887f1a)` | Test deleted |
| #210 | OBSOLETE | `app/src/test/.../learn/InferenceTest.kt (3887f1a)` | Test deleted |
| #211 | FIXED | `app/src/test/.../healer/HealingAgentBudgetsTest.kt:66` | Measures real AgentViewModel.kt length |
| #212 | FIXED | `app/src/test/.../data/LearningMigrationTest.kt:156` | New test exercises the app path |
| #213 | FIXED | `app/src/test/.../data/ChatPersistenceTest.kt:96` | Editing keeps position |
| #214 | FIXED | `app/src/test/.../forge/ToolchainArgsTest.kt:26` | One element per source asserted |
| #215 | OBSOLETE | `app/src/test/.../learn/SpeedRecordFileTest.kt (3887f1a)` | Test deleted |
| #216 | FIXED | `app/src/test/.../tools/NetworkGuardTest.kt:100` | IPv4-mapped IPv6 case added |
| #217 | FIXED | `app/src/test/.../tools/WebFetchToolTest.kt:129` | Redirect-to-private refused test exists |
| #218 | FIXED | `app/src/test/.../web/GuardedWebViewClientTest.kt:226` | Allowed branch exercised via MockWebServer |
| #219 | FIXED | `app/src/test/.../watchdog/WatchdogHeartbeatPathTest.kt:77` | Pins internal heartbeat path |
| #220 | FIXED | `app/src/test/.../tools/SilentFailureGuardTest.kt:25` | Per-file pinned baselines, never rise |
| #221 | FIXED | `app/src/test/.../tools/ShellToolTest.kt:307` | Asserts apt-get install -y present, apk absent |
| #222 | FIXED | `app/proguard-rules.pro:65` | Keeps host.vorv.healer.HealingAgent and HealerApi |
| #223 | FIXED | `gradle/libs.versions.toml:36` | Comment now says Rhino 1.9.2, matching the pin |
| #224 | FIXED | `gradle/wrapper/gradle-wrapper.properties:11` | distributionUrl has services.gradle.org sha256 pin |
| #225 | FIXED | `app/src/main/python/vorv_runner.py:335` | Audit hook scoped by thread-local active depth |
| #226 | FIXED | `tools/forge/docker-rootfs.py:151` | Prefix loop plus ".."/"/" escape rejection |
| #227 | FIXED | `tools/forge/fetch-maven.py:49` | urlopen timeout=120; curl --max-time 900 added |
| #228 | FIXED | `app/src/main/python/vorv_runner.py:451` | Per-thread routed streams; stdout never swapped |
| #229 | FIXED | `tools/train/prepare_corpus.py:100` | Returns one row per key |
| #230 | FIXED | `tools/train/train_vorv_l.py:207` | precision_flags disables fp16 without CUDA |
| #231 | FIXED | `tools/train/make_bundle.py:103` | Requires valLoss, refuses tunedLoss fallback |
| #232 | FIXED | `forge/PhoneBuilder.kt:394` | resources.arsc STORED + aligned; packagingProblems gate |
| #233 | FIXED | `forge/PhoneBuilder.kt:350` | entryPointProblem requires host/vorv/app/Main.class |
| #234 | FIXED | `docs/OWN-COMPUTER.md:87` | Doc states APK ships libforge-java.so/libjvm.so |
| #235 | FIXED | `docs/OWN-LINUX-SYSTEM.md:22` | Doc names libtalloc.so, matching runtime-manifest.json |
| #236 | FIXED | `docs/NATIVE-APP-TESTING.md:69` | Doc now describes the shipped JVM payload |
| #237 | FIXED | `app/build.gradle.kts:41` | versionName 0.9.89-beta, versionCode 136 |
| #238 | FIXED | `docs/SELF-UPDATE.md:56` | Doc admits no phone build-install-drive run observed |
| #239 | FIXED | `docs/research/linux-choice.md:36` | Doc quotes 17.0.19+10-1~deb12u2 and disclaims sameness |
| #240 | FIXED | `llm/provider/ProviderPool.kt:120` | Removed ids never routed; saved id normalized |
| A-1 | FIXED | `MainActivity.kt:177` | ModelManager deleted in 3887f1a; removal now on Dispatchers.IO |
| A-2 | FIXED | `BootTracer.kt:81` | traceDir falls back to filesDir |
| A-3 | FIXED | `CrashReportWorker.kt:87` | Attempt cap 5 then Result.failure() |
| A-4 | FIXED | `tools/WebTools.kt:44` | web_search uses own browser search page, no key slot |
| A-5 | OBSOLETE | `web_search own HTTP client (removed)` | Reads now capped in readCappedUtf8 (WebTools.kt:488) |
| A-6 | OBSOLETE | `web_search HTTP client (removed)` | web_fetch disables redirects (WebTools.kt:322) |
| A-7 | FIXED | `tools/WebTools.kt:80` | Explicit JSON null filtered before asString |
| A-8 | FIXED | `selfupdate/GitHubRepo.kt:342` | Response read through readBodyCapped |
| A-9 | FIXED | `tools/BrowserAutomateTool.kt:123` | Proxy follows no redirects; hops checked |
| A-10 | FIXED | `web/GuardedWebViewClient.kt:120` | Proxy failure returns 502 refusal, never null |
| A-11 | FIXED | `tools/BrowserAutomateTool.kt:142` | Only http/https pass; null scheme refused |
| A-12 | FIXED | `tools/BrowserAutomateTool.kt:58` | browserArg skips JSON null |
| A-13 | FIXED | `tools/BrowserAutomateTool.kt:364` | Guard client restored in finally |
| A-14 | FIXED | `tools/BrowserAutomateTool.kt:108` | browserMutex serialises browser calls |
| A-15 | FIXED | `tools/FileTools.kt:28` | All SAF calls inside workspaceCall, plus reachability probe |
| A-16 | FIXED | `tools/FileTools.kt:190` | readCappedUtf8 counts real bytes |
| A-17 | FIXED | `tools/FileTools.kt:562` | Depth flag set only when the folder is non-empty |
| A-18 | FIXED | `tools/FileTools.kt:107` | Path/content reads filter JSON null |
| A-19 | OBSOLETE | `brain/CharBrain.kt (deleted 3887f1a)` | File deleted |
| A-20 | OBSOLETE | `brain/CharBrain.kt (deleted 3887f1a)` | File deleted |
| A-21 | FIXED | `learn/LearningLedger.kt:250` | Prune drops corrections last but enforces the cap |
| A-22 | FIXED | `learn/LearningLedger.kt:102` | Compares previous user text; AgentViewModel.kt:403 passes it |
| A-23 | OBSOLETE | `learn/PromotionGate.kt (deleted 3887f1a)` | File deleted |
| A-24 | OBSOLETE | `learn/SpeedRecord.kt (deleted 3887f1a)` | File deleted |
| A-25 | FIXED | `tools/SystemTools.kt:93` | Seed now SecureRandom, not truncated timestamp |
| A-26 | FIXED | `tools/SystemTools.kt:100` | textOrNull helper used; ShellTool.kt:102 parses safely |
| A-27 | FIXED | `tools/SystemTools.kt:73` | 0900 premium refused before the Japanese mobile check |
| A-28 | FIXED | `data/SecretsStore.kt:195` | Store failure caught, sets readError, returns false |
| A-29 | FIXED | `data/SecretsStore.kt:212` | Map updated via atomic _keys.update |
| A-30 | OBSOLETE | `learn/Trainer.kt, TrainingWorker.kt (3887f1a)` | Files deleted |
| A-31 | OBSOLETE | `learn/Trainer.kt (deleted 3887f1a)` | File deleted |
| A-32 | OBSOLETE | `learn/Trainer.kt (deleted 3887f1a)` | File deleted |
| A-33 | OBSOLETE | `learn/Trainer.kt (deleted 3887f1a)` | File deleted |
| A-34 | OBSOLETE | `learn/Trainer.kt, WeightsStore.kt (3887f1a)` | Files deleted |
| A-35 | FIXED | `learn/AtomicFiles.kt:50` | Each write uses a unique temp part file |
| A-36 | FIXED | `tools/ShellTool.kt:42` | Description states SD/cloud trees are not bound |
| A-37 | OBSOLETE | `learn/WeightsStore.kt (deleted 3887f1a)` | File deleted |
| A-38 | OBSOLETE | `learn/VorvCore.kt (deleted 3887f1a)` | File deleted |
| A-39 | OBSOLETE | `learn/Trainer.kt (deleted 3887f1a)` | File deleted |
| A-40 | FIXED | `data/dao/Daos.kt:407` | failStale now has startedAt < :now predicate |
| A-41 | FIXED | `agent/ConsentGate.kt:104` | Three-state decision; AgentViewModel.kt:3053 reports timeout |
| A-42 | FIXED | `computer/Computer.kt:113` | Audit creates the log directory before appending |
| A-43 | FIXED | `data/dao/Daos.kt:196` | recordSuccess writes level from xp |
| A-44 | FIXED | `tools/ComputerTool.kt:98` | Caller passes estimatedBytes to computer.run |
| A-45 | FIXED | `forge/ForgeProbe.kt:46` | Detail now derives from canExecute like ok |
| A-46 | FIXED | `forge/ForgeCompiler.kt:67` | ToolchainVerifier hashes executed jars before compiling |
| A-47 | FIXED | `healer/HealingAgent.kt:183` | CancellationException rethrown in modify/consent/bundle |
| A-48 | FIXED | `healer/HealingAgent.kt:716` | Stack/boot traces written with capWithMarker |
| A-49 | FIXED | `healer/HealingAgent.kt:583` | failed() deletes the heal work tree |
| A-50 | FIXED | `healer/PatchVerifier.kt:213` | Field comparison now includes static-ness |
| A-51 | FIXED | `healer/FixPlan.kt:170` | requireDecision gates execution |
| A-52 | FIXED | `kernel/ToolCallValidator.kt:115` | jsonTypeOf returns array/object |
| A-53 | FIXED | `kernel/CognitiveKernel.kt:1211` | task_stopped episode written under NonCancellable |
| A-54 | FIXED | `kernel/ToolExecutor.kt:182` | Tool JSON carries output_truncated, path, stderr marker |
| A-55 | FIXED | `llm/CompletionText.kt:93` | Error and choices read with safe casts |
| A-56 | FIXED | `llm/BrainChoice.kt:75` | Custom address without model is not usable |
| A-57 | FIXED | `linux/GuestEgressProxy.kt:142` | Finite head/idle timeouts; stop() closes sockets |
| A-58 | FIXED | `linux/LinuxSystem.kt:599` | missingPiece sets timedOut=false |
| A-59 | FIXED | `linux/LinuxSystem.kt:218` | Stamp rewritten via provisioner.acceptRebuilt |
| A-60 | FIXED | `linux/LinuxToolchain.kt:483` | Archive written first, dpkg-deb and tar checked separately |
| A-61 | FIXED | `linux/LinuxToolchain.kt:325` | Failure reasons combine stdout and stderr |
| A-62 | FIXED | `nativeapp/AppInstaller.kt:125` | STATUS_PENDING_USER_ACTION launches the approval intent |
| A-63 | FIXED | `nativeapp/AppInstaller.kt:177` | Commit failure abandons the session explicitly |
| A-64 | FIXED | `nativeapp/UiAutomationService.kt:283` | Nodes restricted to tested package and visible |
| A-65 | FIXED | `project/ProjectContext.kt:135` | Fence length adapts to longest backtick run |
| A-66 | FIXED | `project/ProjectIndexCache.kt:57` | Failure cached only for a bounded retry window |
| A-67 | FIXED | `project/ProjectIndexer.kt:51` | Reused chunks counted against the chunk cap |
| A-68 | FIXED | `project/ProjectSources.kt:63` | Walk truncation reported and shown in the prompt |
| A-69 | FIXED | `selfupdate/GitHubRepo.kt:122` | Blank base64 content decoded as empty file |
| A-70 | FIXED | `selfupdate/SelfUpdate.kt:110` | Only assets in state uploaded are selected |
| A-71 | FIXED | `selfupdate/GitHubRepo.kt:320` | contentsUrl percent-encodes each path segment |
| A-72 | FIXED | `tools/Attempt.kt:35` | CancellationException rethrown; only Exception caught |
| A-73 | OBSOLETE | `tools/BrainTool.kt (deleted 3887f1a)` | File deleted |
| A-74 | FIXED | `forge/ForgeRuntime.kt:184` | exec polls and ensureActive kills child on cancellation |
| A-75 | FIXED | `tools/ComputerTool.kt:36` | Roster's python tool injected instead of a new instance |
| A-76 | FIXED | `tools/CrashLogsTool.kt:196` | Traversal rejected; canonical path under allowed roots |
| A-77 | FIXED | `tools/CrashLogsTool.kt:242` | Read supports offset/limit and names the next part |
| A-78 | FIXED | `tools/JsExecTool.kt:275` | GuardedJavaObject answers NOT_FOUND for getClass |
| A-79 | FIXED | `tools/MemoryTools.kt:248` | memory_recall accepts an id and returns full text |
| A-80 | FIXED | `tools/ScheduleTool.kt:104` | register counts only live reminders |
| A-81 | FIXED | `tools/ReminderWorker.kt:85` | Notification failure logged and recorded as episode |
| A-82 | FIXED | `tools/NativeTestTool.kt:144` | uninstall_after runs in finally under NonCancellable |
| A-83 | FIXED | `tools/JsExecTool.kt:223` | Console snapshot taken under the write lock |
| A-84 | FIXED | `tools/WebTestTool.kt:78` | CancellationException rethrown before the general catch |
| A-85 | FIXED | `tools/SessionGrants.kt:137` | Audit details built with Gson; CancellationException rethrown |
| A-86 | OBSOLETE | `shell/ShellQuote.kt (deleted 094a1b7)` | File and its test deleted |
| A-87 | FIXED | `ui/screen/FilesScreen.kt:133` | Persistable grant requests exactly the picker's modes |
| A-88 | OBSOLETE | `ui/screen/BrainScreen.kt (deleted 3887f1a)` | File deleted |
| A-89 | FIXED | `ui/screen/ChatScreen.kt:82` | Composer sets maxLines = 6 |
| A-90 | FIXED | `ui/screen/ToolsScreen.kt:22` | toolBadge() derives state from linuxAvailable |
| A-91 | FIXED | `AgentState.kt:239` | Tool calls are task-tagged and query failures handled |
| A-92 | FIXED | `watchdog/WatchdogService.kt:426` | Crash report write wrapped in runCatching |
| A-93 | FIXED | `watchdog/PatchKeys.kt:176` | Signing algorithm taken from the existing Keystore alias |
| A-94 | FIXED | `watchdog/WatchdogService.kt:443` | Crash notification posted before breaker return |
| A-95 | FIXED | `watchdog/HotPatcher.kt:289` | Consent registry write failure aborts registration |
| A-96 | FIXED | `watchdog/PatchKeys.kt:176` | Ed25519 only from API 35; EC P-256 below |
| A-97 | FIXED | `web/WebVerdict.kt:36` | report() appends the parsed detail for each check |
| A-98 | FIXED | `app/src/main/python/vorv_runner.py:451` | Routed streams installed once at import |
| A-99 | FIXED | `app/src/main/python/vorv_runner.py:364` | _CappedBuffer bounds captured stdout/stderr |
| A-100 | FIXED | `app/src/main/python/test_vorv_sandbox.py:78` | Both cases rewritten to reach scrubbed globals |
| A-101 | FIXED | `res/xml/backup_rules.xml:58` | Exports folder excluded from backup and transfer |
| A-102 | FIXED | `res/xml/backup_rules.xml:46` | Whole forge directory excluded in both rule sets |
| A-103 | FIXED | `res/xml/backup_rules.xml:60` | DataStore not excluded wholesale; legacy facts migrated |
| A-104 | FIXED | `res/values/strings.xml:6` | Description promises only the target app's screen |
| A-105 | FIXED | `computer/Computer.kt:64` | Engine crash becomes Outcome.Failed, reaches shared audit() |
| A-106 | FIXED | `app/src/test/.../computer/JsEngineTest.kt:41` | Globals-absent is its own named test |
| A-107 | FIXED | `computer/JsRuntime.kt:46` | Each output line cut to the remaining budget |
| A-108 | OBSOLETE | `brain/CharBrain.kt (deleted 3887f1a)` | File and test deleted |
| A-109 | FIXED | `app/src/test/.../data/MigrationTest.kt:485` | Complete v1 file opens through Room |
| A-110 | LIVE | `app/src/test/.../data/MigrationTest.kt:94` | Idempotent case runs migration once; 2_3/3_4 assert names only |
| A-111 | LIVE | `app/src/test/.../data/SecretsStoreKeyStateTest.kt:86` | Restart case reuses cached SharedPreferences instance |
| A-112 | FIXED | `app/src/test/.../data/SecretsStoreMainThreadTest.kt:49` | Test awaits the seed and checks thread |
| A-113 | FIXED | `app/src/test/.../forge/DeliverableApkTest.kt:52` | Build failure asserted to remove the stale APK |
| A-114 | LIVE | `app/src/test/.../forge/ForgeRuntimeLauncherTest.kt:150` | Kotlin -cp asserted; D8 command -cp never read |
| A-115 | FIXED | `app/src/test/.../forge/ToolchainManifestTest.kt:60` | Same-size wrong digest reaches sha256 mismatch |
| A-116 | FIXED | `healer/CrashParser.kt:32` | Capture regex includes $ so inner-class strip runs |
| A-117 | FIXED | `app/src/test/.../healer/CrashTextTest.kt:31` | Case asserts the CrashTextTest.kt: frame |
| A-118 | LIVE | `app/src/test/.../healer/DeathEvidenceTest.kt:27` | Watchdog crash_detected path through of() untested |
| A-119 | FIXED | `app/src/test/.../healer/HealingAgentBudgetsTest.kt:108` | Production candidate writer called twice |
| A-120 | LIVE | `healer/NativeCrashHistory.kt:165` | Format labels every report REAL; latestCrash untested |
| A-121 | LIVE | `app/src/test/.../healer/PatchVerifierTest.kt:37` | No case calls the production verify() loader |
| A-122 | LIVE | `healer/FixPlan.kt:177` | recordStep returns true for an unknown step index |
| A-123 | NOT_A_DEFECT | `kernel/CognitiveKernel.kt:646,759` | Production calls stripValidated; strip() has no production caller |
| A-124 | FIXED | `app/src/test/.../kernel/CognitiveKernelTest.kt:858` | Composed prompt judged by its new message |
| A-125 | FIXED | `app/src/test/.../kernel/CognitiveKernelTest.kt:336` | Exec citation with no round-trip becomes [uncited] |
| A-126 | LIVE | `app/src/test/.../kernel/ConversationPromptTest.kt:88` | Truncation asserts 400 absent, 200 present |
| A-127 | FIXED | `app/src/test/.../kernel/EvidenceContainsRefTest.kt:70` | example.com.evil asserted false |
| A-128 | FIXED | `app/src/test/.../kernel/KnowledgePromptTest.kt:117` | Exact node counts and char boundaries asserted |
| A-129 | FIXED | `app/src/test/.../kernel/ToolCallValidatorTest.kt:121` | List-valued schema type checked |
| A-130 | FIXED | `app/src/test/.../knowledge/KnowledgeGraphTest.kt:112` | Exactly three edges asserted |
| A-131 | FIXED | `app/src/test/.../knowledge/MemoryExtractorTest.kt:29` | Full sentence "The operator's name is Ash." asserted |
| A-132 | LIVE | `app/src/test/.../knowledge/MemoryLearnerStoreTest.kt:155` | Both facts still contain "porch light" |
| A-133 | OBSOLETE | `learn/BrainReport.kt (deleted 3887f1a)` | File and test deleted |
| A-134 | FIXED | `app/src/test/.../learn/CorpusExportTest.kt:41` | Names reserved atomically; same-second case |
| A-135 | FIXED | `app/src/test/.../learn/CorpusExportTest.kt:109` | Case reads EXTRA_STREAM and asserts authority |
| A-136 | OBSOLETE | `learn/EvalSuite.kt (deleted 3887f1a)` | File and test deleted |
| A-137 | OBSOLETE | `learn/GenerationStore.kt (deleted 3887f1a)` | File and test deleted |
| A-138 | OBSOLETE | `learn/GpuImport.kt (deleted 3887f1a)` | File and test deleted |
| A-139 | OBSOLETE | `learn/Inference.kt (deleted 3887f1a)` | File and test deleted |
| A-140 | FIXED | `app/src/test/.../learn/LearningLedgerTest.kt:66` | Whole-word forget keeps trust and crust |
| A-141 | FIXED | `learn/LearningLedger.kt:192` | toolRow caps each append separately |
| A-142 | OBSOLETE | `learn/GpuIntake.kt (deleted 3887f1a)` | File and test deleted |
| A-143 | OBSOLETE | `learn/GpuBundleZip.kt (deleted 3887f1a)` | File and test deleted |
| A-144 | OBSOLETE | `app/src/test/.../learn/SpeedRecordFileTest.kt (3887f1a)` | Test deleted |
| A-145 | OBSOLETE | `learn/SpeedRecord.kt (deleted 3887f1a)` | File deleted |
| A-146 | OBSOLETE | `learn/PromotionGate.kt (deleted 3887f1a)` | File and test deleted |
| A-147 | OBSOLETE | `learn/Tensor.kt (deleted 3887f1a)` | File and test deleted |
| A-148 | OBSOLETE | `learn/Tokenizer.kt (deleted 3887f1a)` | File and test deleted |
| A-149 | OBSOLETE | `learn/Trainer.kt (deleted 3887f1a)` | File and test deleted |
| A-150 | OBSOLETE | `learn/VorvCore.kt (deleted 3887f1a)` | File and test deleted |
| A-151 | OBSOLETE | `learn/WeightsStore.kt (deleted 3887f1a)` | File and test deleted |
| A-152 | FIXED | `app/src/test/.../linux/GuestEgressProxyTest.kt:159` | Unreachable endpoint answers 502 |
| A-153 | FIXED | `app/src/test/.../linux/GuestStreamsTest.kt:30` | Exact-cap stream asserts no truncation marker |
| A-154 | FIXED | `app/src/test/.../linux/GuestTreeTest.kt:122` | Two-link symlink cycle asserted reported |
| A-155 | LIVE | `app/src/test/.../linux/LinuxPayloadTest.kt:40` | assertNotNull(listing) is tautological |
| A-156 | LIVE | `linux/LinuxSystem.kt:503` | Identical host/guest bind branch undriven by any test |
| A-157 | FIXED | `app/src/test/.../linux/LinuxToolchainTest.kt:539` | Silent session and fork refusal tested |
| A-158 | NOT_A_DEFECT | `app/src/main/AndroidManifest.xml:57` | extractNativeLibs=true; merger keeps it |
| A-159 | FIXED | `app/src/test/.../linux/ProvisioningTest.kt:86` | Failed provisioning leaves no stamp/tree |
| A-160 | LIVE | `linux/LinuxSystem.kt:955` | Tar directory entry mode ignored |
| A-161 | FIXED | `app/src/test/.../linux/ToolchainPlanTest.kt:39` | Plan digests asserted lowercase hex |
| A-162 | OBSOLETE | `llm/BrainChoice.kt:7` | Local brain removed by owner decision |
| A-163 | OBSOLETE | `llm/BrainChoiceTest.kt (deleted 3887f1a)` | Test deleted |
| A-164 | OBSOLETE | `llm/BrainDoctor.kt:37` | Diagnose runs cloud checks only |
| A-165 | FIXED | `app/src/test/.../llm/BrainFactsStoreTest.kt:94` | Prefs copy survives no-backup write failure |
| A-166 | FIXED | `app/src/test/.../llm/CloudLlmLeakedCallTest.kt:63` | Unparseable markup is a named failure |
| A-167 | FIXED | `app/src/test/.../llm/CompletionTextTest.kt:31` | reasoning_details branch asserted |
| A-168 | OBSOLETE | `llm/FallbackLlm.kt (deleted 3887f1a)` | File and test deleted |
| A-169 | FIXED | `app/src/test/.../llm/CloudLlmKernelSeamTest.kt:23` | Real CloudLlm through real kernel tested |
| A-170 | FIXED | `app/src/test/.../llm/LlmBodyLimitTest.kt:52` | Exact MAX_RESPONSE_BYTES asserted unchanged |
| A-171 | LIVE | `llm/LlmFailure.kt:19` | Sentence matches only HTTP 402; body-only notEntitled disagrees |
| A-172 | OBSOLETE | `llm/LocalLlm.kt (deleted 3887f1a)` | File and test deleted |
| A-173 | OBSOLETE | `llm/ModelManager.kt (deleted 3887f1a)` | File and test deleted |
| A-174 | OBSOLETE | `llm/ModelManager.kt (deleted 3887f1a)` | File and test deleted |
| A-175 | OBSOLETE | `llm/ModelManager.kt (deleted 3887f1a)` | File and test deleted |
| A-176 | FIXED | `app/src/test/.../llm/ToolCallParserTest.kt:248` | Bare ANSWER marker yields empty answer |
| A-177 | FIXED | `llm/provider/ProviderUrl.kt:19` | Cleartext loopback provider refused |
| A-178 | FIXED | `app/src/test/.../llm/provider/ApiKeyTest.kt:24` | Blank-line paste reported as two values |
| A-179 | FIXED | `app/src/test/.../llm/provider/BrainHttpTest.kt:35` | API_KEY and NONE header styles tested |
| A-180 | FIXED | `app/src/test/.../llm/provider/BrainTargetTest.kt:28` | Blank address drops the model |
| A-181 | FIXED | `app/src/test/.../llm/provider/ModelCatalogTest.kt:20` | Listing shapes parsed and asserted |
| A-182 | FIXED | `llm/Llm.kt:1450` | HTTP 200 with no choices throws ModelReplyException |
| A-183 | FIXED | `llm/provider/ProviderChainLlm.kt:164` | Keyless routes filtered out of the keyed chain |
| A-184 | NOT_A_DEFECT | `llm/provider/Provider.kt:408` | Only caller passes registry base URLs; none ends in /models |
| A-185 | FIXED | `app/src/test/.../project/ProjectContextTest.kt:88` | Whole assembled section asserted in budget |
| A-186 | FIXED | `app/src/test/.../project/ProjectIndexCacheTest.kt:54` | Same-folder hit and force rebuild tested |
| A-187 | FIXED | `app/src/test/.../project/ProjectIndexTest.kt:165` | Negated basename and ** match tested |
| A-188 | FIXED | `app/src/test/.../project/ProjectRecordTest.kt:115` | CR, CRLF and LF round-trip |
| A-189 | FIXED | `app/src/test/.../project/RepoMapTest.kt:46` | Ordering assertion matches implemented sort |
| A-190 | FIXED | `app/src/test/.../selfupdate/SelfUpdateVerifyApkTest.kt:26` | verifyApk tested for missing/empty/invalid |
| A-191 | FIXED | `app/src/test/.../service/NotificationChannelsTest.kt:113` | Missing POST_NOTIFICATIONS fails notify |
| A-192 | FIXED | `app/src/test/.../testutil/JavacFixture.kt:33` | Compile trees registered for deletion |
| A-193 | FIXED | `app/src/test/.../tools/AttemptTest.kt:27` | Throwing logger does not mask the failure |
| A-194 | FIXED | `app/src/test/.../tools/DialGuardTest.kt:18` | Each dial refusal reason asserted |
| A-195 | FIXED | `app/src/test/.../tools/FileToolsBoundsTest.kt:101` | Truncation note wording asserted |
| A-196 | LIVE | `app/src/test/.../tools/JsExecToolTest.kt:69` | Generic Packages attacks assert only failure |
| A-197 | FIXED | `app/src/test/.../tools/JsSandboxOutputCapTest.kt:24` | Exact-fill line kept whole |
| A-198 | FIXED | `app/src/test/.../agent/ConsentGateTest.kt:135` | Throwing bridge becomes FAILED with cause |
| A-199 | FIXED | `app/src/test/.../tools/MemoryWebToolTest.kt:190` | Blank keyword refused |
| A-200 | FIXED | `app/src/test/.../tools/NetworkGuardTest.kt:61` | CGNAT and multicast asserted blocked |
| A-201 | FIXED | `app/src/test/.../tools/NotifyConsentTest.kt:55` | Refusal sentences asserted exactly |
| A-202 | FIXED | `app/src/test/.../tools/PythonExecConsentTest.kt:105` | Approval and concurrent refusal tested |
| A-203 | FIXED | `app/src/test/.../tools/ReminderWorkerPermissionTest.kt:100` | Channel importance HIGH asserted |
| A-204 | FIXED | `app/src/test/.../tools/SafPathsTest.kt:132` | Decoded docId and disagreement asserted |
| A-205 | FIXED | `app/src/test/.../tools/ScheduleValidatorTest.kt:30` | NaN and infinity refusal asserted |
| A-206 | FIXED | `app/src/test/.../tools/SelfFixToolTest.kt:155` | Non-object step and duplicates refused |
| A-207 | OBSOLETE | `shell/ShellQuote.kt (deleted 094a1b7)` | File and test deleted |
| A-208 | FIXED | `app/src/test/.../tools/ShellToolTest.kt:233` | Audit details JSON parsed and asserted |
| A-209 | LIVE | `app/src/test/.../tools/SilentFailureGuardTest.kt:77` | Baselines count raw source text; list has deleted files |
| A-210 | FIXED | `app/src/test/.../tools/WebFetchToolTest.kt:213` | Partial UTF-8 tails cut and asserted |
| A-211 | LIVE | `app/src/test/.../watchdog/HotPatcherTest.kt:235` | Version-window, dispatch and log cap untested |
| A-212 | FIXED | `app/src/test/.../watchdog/PatchKeyBackupTest.kt:32` | Both backup sections parsed separately |
| A-213 | FIXED | `app/src/test/.../tools/ToolRosterPatchTest.kt:76` | Production roster built and checked |
| A-214 | FIXED | `app/src/test/.../watchdog/PatchRegistryTest.kt:332` | Failure branch tested |
| A-215 | FIXED | `app/src/test/.../watchdog/UserCloseCrashTest.kt:68` | stopSelf and nextStartedActivity asserted |
| A-216 | FIXED | `app/src/test/.../watchdog/WatchdogHeartbeatPathTest.kt:77` | Path pinned to filesDir |
| A-217 | FIXED | `web/WebAppHarness.kt:284` | Scheme compared to base scheme |
| A-218 | FIXED | `app/src/test/.../web/LocalAppServerTest.kt:145` | Query, HEAD and 405 cases exist |
| A-219 | FIXED | `app/src/test/.../web/WebVerdictTest.kt:92` | ok:false and console-error cases added |
| A-220 | FIXED | `app/build.gradle.kts:483` | javac output added, dependsOn JavaWithJavac |
| A-221 | FIXED | `app/proguard-rules.pro:49` | Comment corrected; concrete tool classes kept |
| A-222 | NOT_A_DEFECT | `app/src/main/AndroidManifest.xml:87` | Finding itself concludes no defect |
| A-223 | FIXED | `build.gradle.kts:6` | kotlin.android alias removed from root and catalog |
| A-224 | FIXED | `settings.gradle.kts:10` | google() precedes the Central mirror in both blocks |
| A-225 | OBSOLETE | `learn/VorvCore.kt (deleted 3887f1a)` | File deleted |
| A-226 | LIVE | `docs/NATIVE-APP-TESTING.md:46` | "Verified here" cites 0.9.65-beta; build ships 0.9.89-beta |
| A-227 | FIXED | `docs/OWN-COMPUTER.md:156` | Step 4 says execute in the Debian guest |
| A-228 | LIVE | `docs/OWN-LINUX-SYSTEM.md:121` | Doc says 12/19 tests; files hold 13 and 20 |
| A-229 | FIXED | `docs/PLAN-INDEPENDENT-APPS.md:42` | Body says musl-linked and untested |
| A-230 | FIXED | `docs/SELF-UPDATE.md:74` | Doc says a revoked key makes reads fail 401 |
| A-231 | FIXED | `docs/TESTING-BUILT-APPS.md:27` | Page's own ok:false added as a sixth rule |
| A-232 | FIXED | `docs/research/brain.md:119` | Row cites 0.9.4 and disclaims phone verification |
| A-233 | FIXED | `docs/research/linux-choice.md:17` | Note records Google Maven musl aapt2 |
| A-234 | FIXED | `.github/workflows/build.yml:420` | Rolling unsigned-APK step removed |
| A-235 | FIXED | `.github/workflows/build.yml:39` | HAS_KEYSTORE requires push on main with four secrets |
| A-236 | OBSOLETE | `.github/workflows/build.yml` | softprops/action-gh-release pin no longer present |
| A-237 | FIXED | `AGENTS.md:74` | Lesson names java-17-openjdk-arm64 |
| A-238 | FIXED | `CHANGES.md:673` | Dated 2026-11-17 Debian 12 entry added |
| A-239 | FIXED | `CONTRIBUTING.md:33` | Checklist names ToolchainArgs, SafPaths, NetworkGuard |
| A-240 | FIXED | `app/build.gradle.kts:113` | Signing requires all four variables |
| A-241 | FIXED | `NOTICES.md:26` | Notice discloses both patch scripts and upstream source |
| A-242 | FIXED | `tools/forge/fetch-runtime.sh:102` | SDK files carry sha256 and are verified after copy |
| A-243 | FIXED | `SECURITY.md:9` | Policy states the button may be absent |
| A-244 | FIXED | `SECURITY.md:52` | ci-latest described as untrusted prerelease |
| A-245 | FIXED | `linux/LinuxToolchain.kt:450` | Install skips packages equal or newer than dpkg version |
| A-246 | FIXED | `tools/bench/check_speed.py:58` | was<=0 handled; percentage printed with one decimal |
| A-247 | FIXED | `.github/workflows/build.yml:99` | CI now runs test_check_speed.py |
| A-248 | FIXED | `tools/forge/docker-rootfs.py:124` | Index mediaType refused with named message |
| A-249 | FIXED | `tools/forge/ensure-sdk.sh:69` | Licence acceptance logged |
| A-250 | FIXED | `tools/forge/fetch-linux.sh:37` | Hash mismatch retries alternate mirror |
| A-251 | FIXED | `tools/forge/fetch-linux.sh:83` | Rootfs reused when its hash matches the pin |
| A-252 | FIXED | `tools/forge/fetch-maven.py:34` | Missing/empty mavenFiles exits with REFUSED |
| A-253 | FIXED | `tools/forge/fetch-runtime.sh:79` | conf target cleared before copy |
| A-254 | FIXED | `tools/forge/fix-proot-deps.py:182` | Every .so with Termux path patched and verified |
| A-255 | FIXED | `app/src/test/.../forge/ToolchainInventoryTest.kt:31` | Test pins manifest, asset and closure |
| A-256 | LIVE | `tools/forge/runtime-manifest.json:132` | rootfs sha256 is our own gzip output; compressor unrecorded |
| A-257 | FIXED | `forge/ForgeJars.kt:14` | Four jar names in one object, pinned by test |
| A-258 | FIXED | `app/src/main/assets/forge/linux/toolchain.json` | Plan is 87 packages; no GUI JRE/zipalign |
| A-259 | FIXED | `tools/forge/runtime-manifest.json:29` | Both packages blocks use one src->dest map shape |
| A-260 | FIXED | `tools/forge/toolchain-packages.json:1` | Now an object with what/suite/generator/total |
| A-261 | FIXED | `tools/forge/verify-apk-payload.py:25` | JVM libs, launchers, jars, toolchain.json required |
| A-262 | OBSOLETE | `learn/GpuImport.kt (deleted 3887f1a)` | File deleted |
| A-263 | FIXED | `tools/train/train_vorv_l.py:156` | bitsandbytes imported in guard |
| A-264 | FIXED | `tools/train/make_bundle.py:130` | 12 GiB ceiling enforced by the packer |
| A-265 | FIXED | `tools/PermissionBridge.kt (deleted 7c9b9b4)` | Unreachable bridge deleted; no references remain |
| A-266 | FIXED | `llm/Llm.kt:1370` | normalize wrapped in try returning Result.failure |
| A-267 | FIXED | `AgentState.kt:232` | withResolvedLlmLabel keeps failoverLabel over resolved label |
| A-268 | FIXED | `AgentViewModel.kt:398` | pairFor uses learnable flag and replyTo prompt |
| A-269 | FIXED | `AgentViewModel.kt:3086` | Wipe calls refreshLedgerCounts after clearAllTables |
| A-270 | OBSOLETE | `learn/GpuIntake.kt (deleted 3887f1a)` | Import subsystem and BrainScreen deleted |
| A-271 | FIXED | `linux/LinuxToolchain.kt:514` | looksInstalled resolves absolute symlink targets |
| A-272 | FIXED | `learn/LearningLedger.kt:344` | Export count is dataset size, used for the saved-rows sentence |

---

# New findings from this pass (N-1 … N-13)

These did not come from `docs/CODE-REVIEW.md`. They came from reading the code at HEAD for the security, integrity, honesty and hygiene areas, and from checking the earlier "still open" list that the repo's own documents carried. Each is new in this pass; none is a restatement of a numbered finding.

| ID | severity | finding | evidence |
|---|---|---|---|
| N-1 | **HIGH** | **The update trust anchor is public.** Every sideload APK is signed with `app/vorv-debug.keystore`, committed to the repository, with the password `android` written in the build file; `app/vorv-debug.pin` publishes the certificate fingerprint. `SelfUpdate.verifyApk` compares the installed signer with the incoming signer — which is the right check — but the "incoming signer" here is a key anybody can use. Android's own rule: the app signing key "must be kept secret", and a third party who obtains it "could sign and distribute apps that maliciously replace your authentic apps" (https://developer.android.com/studio/publish/app-signing, read 27 December 2026). Android's update conditions are the application id, the signing certificate and the version code — and "there is no built-in prevention against different installers updating an app when the updates have the same signing certificate and the same or higher version code" (https://developer.android.com/google/play/app-updates, read 27 December 2026). A published key satisfies all three. A key published in a public repository is not a secret. Impact: anyone can mint an APK with the same application id and a higher versionCode; Android installs it over Vorv, and it inherits the accessibility service and the Keystore-encrypted secrets. The build file's own comment says a committed debug key "never authenticates anything" — true of a normal debug build, false for Vorv, where that key *is* the production update trust anchor. **What the fix must also survive:** replacing the signer without a valid proof-of-rotation lineage makes Android refuse the new APK as an update, which forces an uninstall and destroys the app's data — including the provisioned Linux guest rootfs, which takes a ~230 MB download to rebuild. Any remedy therefore has to be a v3 proof-of-rotation chain, or a migration that backs the data up and restores it first, and the app's own signer check compares only `SigningInfo.apkContentsSigners`, so it must be reviewed against the platform's rotation behaviour before the new key is used. | `app/build.gradle.kts:93-98`, `app/vorv-debug.keystore`, `app/vorv-debug.pin`, `app/src/main/java/host/vorv/selfupdate/SelfUpdate.kt:133-160` |
| N-2 | MEDIUM | A transient refusal benches one model for six hours. `recordModel` computes `daily = looksDaily(errorText) || …`; `looksDaily` matches "quota", "daily", "today", "balance", "billing", "allowance"; any 4xx then rests the model for `restMs(id, daily = true)`, and the daily rest is 360 minutes. So one HTTP 400 whose body says "daily quota exhausted" puts that model to bed for the rest of the day at that door — even when the door is healthy and the refusal was about one model id. | `app/src/main/java/host/vorv/llm/provider/ProviderRouter.kt:92,141-147,315-324`, `llm/provider/Provider.kt:48` |
| N-3 | MEDIUM | WebView requests that carry a body bypass the DNS-pinned client. For a method outside `PROXIED_METHODS` the client returns `null` and the WebView performs the request itself with the system resolver. The URL passed `allow()`, but the resolution that actually happens is not the pinned one — the exact TOCTOU the proxy exists to close. The code says so itself. | `app/src/main/java/host/vorv/web/GuardedWebViewClient.kt:76-81` |
| N-4 | MEDIUM | The heal plan file can say "pending" after the work was done. `recordStep` walks the steps, matches on index, and returns `true` even when no step matched — so a caller recording a step that does not exist is told it was recorded, while the file still shows every step pending. This is a truthfulness defect under the top rule, in the self-repair path. | `app/src/main/java/host/vorv/healer/FixPlan.kt:185-198` (same code as A-122; counted once) |
| N-5 | LOW | Working memory evicts the newest item on an activation tie. The victim is `minWithOrNull(compareBy { activation }.thenByDescending { lastUsedAt })`: on equal activation, "min" under a descending tie-break is the item with the **largest** `lastUsedAt` — the most recently used one. | `app/src/main/java/host/vorv/reason/WorkingMemory.kt:44-49` |
| N-6 | LOW | The boot notification blames the wrong cause. A task the owner stopped is reported as "The phone restarted before this task finished." | `app/src/main/java/host/vorv/service/FinishBootReceiver.kt:41-46` |
| N-7 | LOW | The manifest contradicts itself. The comment says "no BOOT_COMPLETED receiver exists in the app"; the manifest registers one. | `app/src/main/AndroidManifest.xml:25-26` vs `:94-101` |
| N-8 | LOW | Every unit test depends on the payload download. `tasks.matching { it.name.startsWith("test") }` depends on `checkPayload`, so a clean checkout must fetch the ~230 MB Linux payload before any test runs — on CI and on any new machine. | `app/build.gradle.kts:356-359` |
| N-9 | LOW | The silent-failure guard's baseline is stale and counts comments; five of its pinned files no longer exist. (Same code as A-209; counted once.) | `app/src/test/java/host/vorv/tools/SilentFailureGuardTest.kt:24-77` |
| N-10 | LOW | `JobStore.save` falls back to a plain in-place write when the atomic rename is refused — the one path the file's own header says it never takes. Nothing is fsynced; the header admits that. | `app/src/main/java/host/vorv/appbuild/JobStore.kt:36-45` |
| N-11 | LOW | `CloudEmbedder` buffers an unbounded response body with `body?.string()`. The response is an embedding vector in practice, so the practical exposure is small, but every other network read in the app is capped. | `app/src/main/java/host/vorv/knowledge/CloudEmbedder.kt:104` |
| N-12 | INFO | Two plain `writeText` calls in the healer: the `app_classes.version` stamp (a cache marker; a torn stamp only re-extracts) and the patched source in a throwaway work tree. Neither can corrupt durable state. | `app/src/main/java/host/vorv/healer/HealingAgent.kt:547,607` |
| N-13 | INFO | `ProviderRouter.order()` has no production caller. The provider ordering is done by `ProviderPool.routes` + `ProviderChainLlm.routesForThisStep`; `order()` is called only from tests. Dead code that reads like a live policy. | `app/src/main/java/host/vorv/llm/provider/ProviderRouter.kt:345-353`; only `app/src/test/java/host/vorv/llm/provider/ProviderRegistryTest.kt:232,246,250` |

## New findings from the self-update contract pass (N-14, N-15) — both FIXED in this change

These two were not found by reading the tree; they were found by checking the
app's own rules against the **live** `ci-latest` release and the workflow that
publishes it. Both were real on 27 December 2026, and both are fixed by the
change this repository now carries. The evidence is the live release, not a
test fixture, and the regression tests are named.

| ID | severity | finding | evidence | status |
|---|---|---|---|---|
| N-14 | **HIGH** | **The published APK could not be selected by the in-app updater.** The publish step published `ASSET="Vorv-$VERSION_NAME.apk"` (commit `ac0d118`), and the live release carried `Vorv-0.9.89-beta.apk`. The app's selector looked for exactly `app-debug.apk` and otherwise accepted only a name containing "debug", so `SelfUpdate.apkAsset` returned null on the live release: the phone said "the release carries no debug APK" while a finished, signed, installable APK sat on the same release. No test bound the workflow's asset name to the app's. | `.github/workflows/build.yml` (publish step), `app/src/main/java/host/vorv/selfupdate/SelfUpdate.kt` (`APK_ASSET`, `apkAsset`), live release `ci-latest` (asset `Vorv-0.9.89-beta.apk`) | FIXED — the workflow publishes `app-debug.apk` again; the selector also accepts a sole versioned `Vorv-<version>.apk` so the release published today is still installable, and refuses to guess when there is more than one `.apk`. Bound by `app/src/test/java/host/vorv/selfupdate/UpdateContractTest.kt`. |
| N-15 | **HIGH** | **The release did not name the commit it was built from.** The live release's notes (`Vorv 0.9.89-beta (code 136).`) and title (`Vorv - latest build`) contain a commit in neither format `Release.commitSha()` reads (`commit <sha>` in the notes, `build <sha>` in the title). `commitSha()` returned null, so `SelfUpdate.buildMatches` was false for every explicitly requested commit and the updater refused to install a build it could not name — although GitHub held the answer in the release's tag. | `app/src/main/java/host/vorv/selfupdate/GitHubRepo.kt` (`Release.commitSha`, `release`), live release `ci-latest` (notes and title), `GET /repos/thepotatoninjahost/Stupid-agent/git/ref/tags/ci-latest` (verified live: object type `commit`, sha `d8f07b11ee89e0712c9626eb19230c1c4dd03a6e`) | FIXED — the workflow writes the commit into the release notes, and `commitSha()` falls back to the tag's commit, peeled once when the tag points at a tag object. A failed tag read leaves the release readable. Bound by `app/src/test/java/host/vorv/selfupdate/UpdateContractTest.kt` and `app/src/test/java/host/vorv/selfupdate/GitHubRepoReleaseTest.kt`. |

The two new test classes were proved to **fail** on the pre-fix code before the
fix was put back, and the evidence was **reproduced on 27 December 2026**
against the pre-fix code taken from `origin/main`:

- **Scenario A — new app code, pre-fix workflow file:** `UpdateContractTest`
  fails **3 of its 10 tests** (the workflow/app file-name mismatch, the app
  cannot select the asset the workflow publishes, and the workflow names no
  commit).
- **Scenario B — pre-fix app sources:** `GitHubRepoReleaseTest` fails **1 of
  its 4 tests** — *"a release whose notes name no commit takes the commit from
  its tag"*.

The other three tests of `GitHubRepoReleaseTest` pass against the pre-fix
code, and the reason is worth recording rather than hiding: the pre-fix
`release()` hardcoded the real API base and ignored the `apiBase` seam, so
against the unmodified pre-fix file the test reaches **the live GitHub API**
instead of the mock server — an environment-dependent result, not evidence.
The one failure above was reproduced with a pre-fix `release()` that uses
`apiBase` (so the mock server is used) but has no tag fallback, which is the
behaviour under test. The three passing tests are *"a release that names its
commit is not asked for the tag"* (the pre-fix code never asks, so the request
count is right by accident), *"a tag GitHub will not describe leaves the
release readable"* (the pre-fix code never reads a tag, so nothing can fail)
and *"the release is read from the server the class was given"* — the last is a
test added on 27 December 2026 precisely because the first two passed for the
wrong reason: it asserts that the request actually reached the server the
test set up, so the pre-fix code that ignored `apiBase` cannot pass it.
Against the **unmodified** pre-fix file (which talks to the live GitHub API)
that class fails **3 of its 4 tests**; against the hermetic pre-fix variant
it fails **1 of 4**.

An earlier version of this document claimed `GitHubRepoReleaseTest` failed
**all 3** of the then-3 tests against the pre-fix sources. That claim does not
reproduce: it counted a run in which the pre-fix code talked to the live
GitHub API instead of the mock server. The numbers above are what actually
reproduce.

With the fix restored, **all six** self-update test classes pass —
`SelfUpdateTest`, `UpdateContractTest`, `GitHubRepoFixesTest`,
`GitHubRepoReleaseTest`, `GitHubRepoTest` and `SelfUpdateVerifyApkTest`:
**49 tests, 0 failures**.

## Checked in this pass and cleared (recorded so they are not re-raised)

| claim | why it is not a defect |
|---|---|
| "js_exec runs with no consent while python/shell/linux_run all gate" | `js_exec` is a pure-compute Rhino sandbox: sealed globals, class shutter, no file, no network, no Java access, a 6-second budget and a memory ceiling (`app/src/main/java/host/vorv/tools/JsExecTool.kt:16-70,131-137`). It cannot change the phone, which is the test the owner's consent rule applies. |
| "Keyless failover sends your prompts to Kilo/Pollinations without asking" | It does send them, and it is disclosed: `app/src/main/java/host/vorv/ui/screen/SettingsScreen.kt:169-170` names both doors and says they need no key and are the last fallbacks. The choice is recorded in `llm/provider/Provider.kt:304-343`. Worth an on-send reminder; not a hidden disclosure failure. |
| "The WebView body-method gap" | Recorded as N-3, but it is a deliberate trade-off: Android does not expose a request body to `shouldInterceptRequest`, so the code hands body methods back to the WebView rather than dropping the body. |
| "The committed debug keystore" | Recorded as N-1 and it is the real finding. The commit message that introduced it argues the key "never authenticates anything"; that argument is wrong for Vorv's sideload update path. |
| "web_fetch SSRF / IPv6-mapped bypass / SAF traversal / install-over-self" | All four were re-read at HEAD and are closed: `tools/WebTools.kt:428`, `tools/NetworkGuard.kt:45-53`, `tools/SafPaths.kt:49-56`, `nativeapp/AppInstaller.kt:48-66`. |

## The eight findings in the root `AUDIT-FINDINGS.md`

The root file's eight items are the same findings as A-1 … A-8 in Part II (same files, same lines). Their verdicts are in the table above: A-1 FIXED, A-2 FIXED, A-3 FIXED, A-4 FIXED, A-5 OBSOLETE, A-6 OBSOLETE, A-7 FIXED, A-8 FIXED. The root file itself is now marked as superseded.
