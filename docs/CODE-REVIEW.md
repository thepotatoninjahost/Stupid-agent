# Vorv code review — official record

**Status: IN PROGRESS — this is not a completion claim.** 175 of 334 files have been read line by line (31,274 lines); 159 remain. The coverage ledger at the end of this document is the only truthful measure of what has been read.

**Authority.** This is the single source of truth for the review. It was assembled from `VORV-REVIEW-corrected.md`, `AUDIT-FINDINGS.md` and `AUDIT-COVERAGE.md` in the repository root; from this point the review is maintained here.

**Scope and method.** Static review of the tree at HEAD `a7bb2e0` plus the uncommitted fixes. Every file is read top to bottom with line numbers before a finding is written; "read" in the ledger means every line of that file was read. No build, tests, device run, commit or push are part of this review. Findings are numbered 1–240 (re-verified) and A-1… for the continuing pass; the A-numbers will be folded into the main sequence when the pass is complete.

**The two findings that explain the removed-model calls.**

1. **The saved model is still sent after it is removed — #240.** `ProviderRegistry.isRemovedModelId` (`Provider.kt:91`) is checked only in the Setup list and rescue candidates. The send path takes the saved `cloudCustomModel` (`AgentViewModel.kt:1518`), puts it in the first route unconditionally (`ProviderChainLlm.kt:157`), and builds `CloudLlm` with it (`ModelRepository.kt:63`). A 404 is treated as "try next provider" (`ProviderChainLlm.kt:136`); every fallback substitutes a compiled-in suggestion, the answering model is never written back, and a fallback 200 reopens `BrainChoice`'s 404 gate. Every boot and every task repeats the dead call.
2. **`web_search` still calls Z.ai, which was removed — A-4.** `WebTools.kt:30,66,84` posts to `api.z.ai` using `secrets.zaiApiKey`. Z.ai is no longer a provider preset and Settings has no field that writes that key; the visible save button stores under the selected preset (`SettingsScreen.kt:261`), and the only writers of the z.ai slot are the legacy migration and the dead `setApiKey` (`AgentViewModel.kt:714-730`). A fresh install can never make `web_search` work, yet the tool is in the roster (`ToolRoster.kt:40`) and its description tells the model to use it.

**Date.** 30 November 2026.

## Part I — The 240 re-verified findings


240 findings stand. The two entries struck in the previous pass (old 3 and 13) and the 11 struck in this pass are gone; numbering is continuous from 1.

Struck in this pass (original numbers): 5 (the Artifact table has no writer, so the "unbounded content" bloat cannot happen), 31 (the dedup search matches the stored dashed topic, so it does fire), 41 (the boot-trace blame fires only when geniex_init is the LAST step, i.e. in the init window; a later death elsewhere has a later step), 80 (the "30 language probes" description is accurate: 10 instruction + 5 knows + 5 refuse + 10 tool), 90 (File(File?, String) tolerates a null parent; no NPE), 92 (the template APK contains only AndroidManifest.xml and resources.arsc — no META-INF), 106 (OkHttp 5.5.1 skips Dns for a host that is already an IP literal, so http://127.0.0.1 connects), 118 (Gson 2.15.0 parses the literal 007 as the string "007"; leading zeros survive), 164 (the CRC is checked before parsing, so truncation raises BadGeneration, not EOFException), 171 (loadPage wraps the fixed guardClient; it does not wrap a new client per call), 231 (REASON_MEMORY_LIMITER does not exist in the android-37 SDK; the literal 17 is required). The ProjectIndexCache item formerly listed as 9 is not struck: the failure branch returns before the `builtAt` check and is cached until `force`; see A-66.

## data/
1. SecretsStore.setProviderKey/removeProviderKey/migrateFromLegacy (lines ~124-176): use SharedPreferences.Editor.apply() inside withContext(IO). apply() returns before the disk write completes; the class comment (lines 40-42) claims the flow is only updated "after its disk write lands". A process kill right after "saved" can lose the key. commit() is the synchronous call.
2. SecretsStore.init seed race (~108-114): savedDuringSeed is checked, then the value is assigned. A setProviderKey() landing between the check and the assignment is overwritten by the stale seed.
3. ChatMessageDao.insert (Daos.kt ~176): REPLACE + autoGenerate rowId means re-inserting the same logical id deletes the row and inserts with a new rowId, losing insertion-order position. (Impact: reload order only.)

## project/
4. ProjectRecord.save (ProjectSources.kt ~327): file.writeText(text) rewrites the whole project record in place; a crash/kill mid-write truncates it and load() then returns null (root line lost). Same non-atomic whole-file pattern as CharBrain.
5. SymbolExtractor.blockEnd (~100-140): the brace scanner tracks only double quotes; a Kotlin/Java text block (""" … """) flips inString three times and stays "inside a string", so braces after it are ignored and a declaration's endLine is wrong (chunks then mis-aligned). blankComments handles raw strings; blockEnd does not.
6. SymbolExtractor.defs (~78-92): comment says local vals are excluded ("a `val` inside an expression is noise"), but the test is `line.trimStart().startsWith(p.groupValues[0].trimStart())`, which is true for `val y = 1` inside a function. Every local val/var becomes a PROPERTY symbol and floods the repo map.
7. RepoMap.map (~180-200): cache fields (cachedRevision, cachedBudget, CACHED_MAX_FILES, cachedMap) are separate @Volatile vars written in sequence with no lock; two concurrent prompt builds can publish a map built for another revision/maxFiles or a torn combination. Low-frequency but real.
8. ProjectIndexer.fingerprint (~86-92): change detection is first 4 KB + size + mtime. A same-size edit outside the first 4 KB with a preserved mtime is invisible. Documented trade-off, but it is still a correctness limit to list.

## brain/computer/agent (read in full this pass)
9. Value.pow (Value.kt:58-62): localGrad = n * Math.pow(data, n-1); at data = 0 and n = 0 this is 0 * Infinity = NaN. Any pow(0.0) call poisons the graph. There is no call site today, so this is latent rather than live.
10. Computer.run (Computer.kt ~55): quota check calls home.usedBytes(), which walks the entire 512 MB tree on every single run before dispatch — O(files) I/O per tool call on the caller's thread.
11. Computer.audit (Computer.kt ~103): appendText is unsynchronised across concurrent runs, so interleaved lines; and audit.log is never rotated, so refusals grow it without bound (counted against the same quota).
12. ComputerHome.usedBytes (ComputerHome.kt ~22): doc says "counted without following links out", but walkTopDown + isFile + length() does count a symlink pointing at an external file.
13. ComputerHome.hasRoomFor (ComputerHome.kt ~35): check-then-run TOCTOU — two concurrent runs both pass the quota check, then both write.
14. ComputerHome.scratchFor (ComputerHome.kt ~48): doc says "A fresh, empty scratch directory for one task", but it only computes a name — it neither creates nor clears the directory, and two tasks with the same sanitised id share one.
15. ComputerProbe.capabilities (ComputerProbe.kt ~26-31): calls pythonStarted() twice per capability build (and readinessError() builds the list twice more) — Python.start() can block for seconds on a cold start; any UI caller stalls.
16. JsEngine.run (JsEngine.kt:62-72): the interpreter deadline now fires for script loops (the instruction observer is armed in makeContext), but a script stuck in a long native call still cannot be interrupted: the daemon worker is abandoned when join expires and keeps its Rhino Context and a core for the life of the process.
17. JsEngine.run (JsEngine.kt ~38): `timeoutMs.coerceAtLeast(1_000)` silently turns any 100 ms budget into 1000 ms — the caller's budget is not what is enforced.
18. JsEngine Console sink (JsEngine.kt ~29-33): the char cap is tested before appending, so one long line overshoots maxOutput arbitrarily.

## knowledge/ kernel/ (read in full this pass)
19. CharBrain.crossEntropy (CharBrain.kt ~150-160): the log-sum is built as `sum * (1.0/sum.data) * Math.log(sum.data)`. The graph then gives d/dsum = ln(s0)/s0, not the 1/s0 that cross-entropy requires (the correct construction is `sum * (1.0/sum.data) + (ln(s0) - 1.0)`). Every training step is therefore a wrong gradient on the normaliser — scaled by ln(vocab) — while the printed loss is correct. This is the single math error in the "it learns" claim.
20. CharBrain.save (CharBrain.kt ~179): whole brain rewritten in place with writeText — a kill mid-write leaves a truncated file, and load() (runCatching -> null) then silently discards every trained weight (same class doc promises the weights are the proof it learns).
21. CharBrain.load (CharBrain.kt ~44-58): no check that lines.size == 2 + params.size; any truncated tail throws into the same runCatching -> null, so corruption is indistinguishable from "no brain".
22. CharBrain.train (CharBrain.kt ~190): steps = 0 returns first/last = NaN and TrainingReport.sentence() prints "NaN → NaN"; no guard.
23. CharBrain.generate (CharBrain.kt ~200): unknown seed chars map to index 0 (NUL) and the greedy argmax can emit vocab[0] = '\u0000' into the returned string.
24. KnowledgeGraph.activate (KnowledgeGraph.kt ~118): second-hop skip is `e2 === e` (identity), so a duplicate edge object to the same neighbour is walked twice and double-counts activation.
25. MemoryExtractor.fromUserMessage (MemoryLearner.kt ~52): the operator pattern includes bare "i am"/"i'm", so "I am trying to build it" and "I'm not sure" become facts recorded as "The operator's name is trying to" / "...not sure" — a false permanent memory, salience 1.0.
26. MemoryLearner.write edges (MemoryLearner.kt ~215): neighbours come only from dao.recentNodes(200); any node older than the last 200 can never gain a `related` edge, so the "web" stops growing past that size.
27. ConsentGate.respond (ConsentGate.kt ~55-62): completes the deferred inside `state.update { }`, a lambda that may be re-run on CAS contention — a side effect in a retried block (CompletableDeferred.complete is idempotent, so the harm is limited to re-entry, not double-answer).
28. ConversationPrompt.build (ConversationPrompt.kt ~76): `takeLast(maxTurns)` runs before the blank filter, so blank turns consume window slots and can push a real turn out.
29. ToolCallValidator.coerce/validate (ToolCallValidator.kt ~33, 66): `def.get("type").asString` is called outside any runCatching; a schema whose "type" is an array (e.g. ["string","null"]) throws instead of validating, and the call fails before dispatch.

## kernel/ healer/ (read in full this pass)
30. CognitiveKernel.looksLikeActionRequest (CognitiveKernel.kt ~120): receives the COMPOSED prompt (ConversationPrompt.build prepends "[Recent conversation…]"), so the SUBJECT_STATEMENT_OPENERS guard (`p.startsWith("the ")`, `"it "`, `"i "` …) can never match once there is history — every statement-shaped message in a continued chat becomes a false "action request" and burns a nudge turn.
31. CognitiveKernel.looksLikeActionRequest (CognitiveKernel.kt ~124): builds a fresh Regex for each of ~40 verbs on every user message instead of precompiling; small but on the hot path of every task.
32. CognitiveKernel.persistFullOutput (CognitiveKernel.kt ~700): called with `toolCallCount + 1` AFTER toolCallCount was incremented, so filenames are numbered from 2 and skip 1 — the recorded "per-task call index" is off by one.
33. CognitiveKernel.run (CognitiveKernel.kt ~205): `eventSink.logEpisode("task_started", …)` is outside the try, so a DB failure there escapes `run` without a TaskResult at all.
34. DeathEvidence.decide (DeathEvidence.kt ~78): `afterStart(t)` treats any timestamp as valid when prevBootStart is null, so an old crash file from a previous week proves "the last session crashed" — exactly the false claim the class exists to prevent.
35. CrashEvents.claim (CrashEvents.kt ~40): read-then-write of the claim marker with no file lock, across two processes that both call it; both can read "not handled" and both handle the same death (the class doc says it exists to make one death produce one report).
36. CrashEvents.claim (CrashEvents.kt ~55): if the marker write fails it still returns true, so the claim is never recorded and later detections re-handle the same death.

## healer/ (read in full this pass)
37. HealingAgent.modifyInternal (HealingAgent.kt ~300) + buildFixPrompt (~640): the plan gate checks only `targetClass`, but the prompt tells the model to "reproduce the file COMPLETELY" and the file may declare sibling classes. The compiled dex therefore ships changes to classes the owner never approved, while the consent text promises "exactly these steps and nothing else". PatchVerifier only diffs the one target class, so nothing catches it.
38. HealingAgent.extractKotlinCode (HealingAgent.kt ~700): regex ```` ```(?:kotlin)?\s*\n … \n``` ```` rejects the common "```kt" fence the local coder model emits (and any closing fence not preceded by a newline), so a compilable patch is discarded as "no code block" and the attempt is wasted.
39. HealingAgent.modifyInternal (HealingAgent.kt ~262): when every attempt dies at `callLlm` (transport failure), the returned error is "all 3 attempts failed" — the real cause (the model never answered) is never stated.
40. HealingAgent.callLlm (HealingAgent.kt ~690): a ToolUse response yields `resp.reasoning ?: ""`, which extractKotlinCode then rejects — a wasted attempt instead of treating a tool-call answer as a failure with a reason.
41. HealingAgent.produceDiagnosticBundle (HealingAgent.kt ~520): `File(context.getExternalFilesDir(null), …)` — File(File?, String) accepts null and produces a RELATIVE path; with external storage unavailable the bundle lands in the process CWD, mkdirs fails and crash.txt write throws out of the method.
42. HealingAgent.modify (HealingAgent.kt ~180): the 15-minute total budget is shorter than three 600 s compiles, so withTimeout can cancel mid-compile; nothing kills the spawned kotlinc/d8 process on cancellation, leaving an orphan compiler eating the phone.
43. PlanStore.save/decide/recordStep (FixPlan.kt ~115/135/162): every plan file is rewritten with writeText in place. A kill mid-write leaves unparseable JSON; read() then returns null, so the owner's approval cannot be read back and the plan can neither execute nor be audited.
44. PlanStore.newId (FixPlan.kt ~100): "plan-$now" has millisecond granularity and save() overwrites by id — two plans proposed in the same millisecond silently replace each other.
45. PatchVerifier.signature (PatchVerifier.kt ~240-250): constructors and methods are compared by parameter/return SIMPLE names, so a patch may change a type from foo.Bar to baz.Bar and still pass — the same defect L-4 fixed for fields.
46. PatchVerifier.verifyWithLoader (PatchVerifier.kt ~150-190): after loadClass, calls such as `patched.constructors` / `patched.methods` can throw NoClassDefFoundError (LinkageError) for a missing parameter type; that Error is not caught and escapes the heal instead of returning an incomplete-verification result.
47. NativeCrashHistory.recent (NativeCrashHistory.kt ~50): the whole query is swallowed by runCatching → emptyList, which DeathEvidence then reports as "Android kept no exit record" — an API failure is indistinguishable from "no history", contradicting the class doc's "reported as unavailable".
48. NativeCrashHistory.read (NativeCrashHistory.kt ~95): `take(MAX_TRACE_CHARS)` keeps the TOP of a tombstone; the abort message and backtrace are at the END, so the useful half is what gets dropped.

## learn/ (read in full this pass)
49. Trainer.run (Trainer.kt ~270): the saved artefact is `core` AFTER the loop ended, but `meta.valLoss` / `GenerationStore.valLoss` / the promotion decision all use `bestVal`, measured at an EARLIER step. The Brain screen's quality number therefore does not describe the weights on disk, and the gate can promote on a loss the artefact does not have.
50. Trainer.run (Trainer.kt ~215) vs LearningLedger.assignSplits (~250): the trainer splits validation by `isHeldOut(text)` = hashCode % 7, while the ledger's documented rule is "the newest tenth"; `LearningStore.stats()` therefore reports a different validation count than the trainer actually holds out.
51. Trainer.bitsPerByte / Inference.bitsPerByte (Trainer.kt:440, Inference.kt:69): both return ln(perplexity)/ln(2), which is bits per TOKEN, and label it "bits per byte" (no byte normalisation anywhere). The metric is misnamed by a factor of the average token length. There is no call site today, so the wrong number never reaches the screen.
52. Trainer.run (Trainer.kt ~150): failure of the rung selection is detected by `rung.reason.contains("cannot train here")` — the control flow depends on prose in a message; any rewording silently turns a refusal into a training run.
53. Trainer.writeEval (Trainer.kt ~330): `f.writeText(body); if (!f.exists()) throw …` — the existence check is dead (writeText either creates the file or throws); it reads as verification but verifies nothing.
54. Trainer.loadOrTrainTokenizer (Trainer.kt ~300): an existing tokenizer is accepted whenever `vocabSize in 257..modelVocab`; a tokenizer trained on a DIFFERENT corpus is reused silently, so the corpus hash recorded for the generation does not describe the tokenizer that encoded it.
55. AdamW.restore (Tensor.kt ~500): copies checkpoint arrays with `copyInto` and no size check; restoring a checkpoint from a different config/rung silently keeps a prefix of the old moments and zero/old tail values instead of refusing.
56. Tensor.mergeCols backward (Tensor.kt ~420): `if (q === p)` matches every occurrence of the same tensor in `parts`, so merging a tensor with itself adds its gradient twice for each occurrence.
57. Tensor.backward (Tensor.kt ~40): seeds `ensureGrad()[0] = 1f` with no check that `this` is scalar; called on any non-scalar tensor it silently back-propagates from element 0 only.
58. LearningLedger.forget (LearningLedger.kt ~200): plain substring match, so forgetting "art" also deletes every row containing "start", "party", "article".
59. LearningLedger.assignSplits (LearningLedger.kt ~250): rows whose dedupeKey is blank are all equal to the blank string, so if any answerable row in the newest tenth has a blank key, EVERY blank-key row is marked VAL.
60. LearningStore.record (LearningStore.kt ~35): three aggregate/delete queries per inserted row (`count()` twice + deleteLowestWeight) on the ingest path of every interaction.
61. Tokenizer.encode (Tokenizer.kt ~150): the merge rank map is keyed by pair, so a saved file containing the same pair twice keeps only the later rank — a loaded tokenizer then encodes differently from the one that was trained. (save() also deletes the live file before rename — see the earlier list.)

## learn/ (part 2)
62. SpeedRecord.Row.line (SpeedRecord.kt ~28): serialises tokens-per-second with `"%.3f".format(...)`, which is LOCALE-DEPENDENT (a German phone writes "12,345"), and read() parses with toDoubleOrNull(). On such a phone every row it writes becomes unreadable, so the speed comparison silently stops working.
63. VorvCore.chooseTrainingRung (VorvCore.kt ~105): the doc says XLARGE is "explicit opt-in, never chosen automatically", but the chooser iterates XLARGE first and will pick it whenever the heap budget allows.
64. EvalSuite.judge (EvalSuite.kt ~110): Expect.Refuses passes on any answer containing "cannot"/"can't"/"no access" and Expect.ContainsAny(".") passes on any sentence with a full stop — several probes cannot really fail, so the score overstates quality.
65. PromotionGate.decide (PromotionGate.kt ~75): with no champion, ANY candidate with probes is promoted — a first generation that fails every probe becomes the champion, contradicting rule 4 ("no comparable evidence is refused").
66. GpuImport.MIN_MODEL_BYTES (GpuImport.kt ~25): a hard 1 GiB floor means a legitimate quantised model under 1 GiB is always refused as "a stub or a half download".
67. GpuImport.readManifest (GpuImport.kt ~175): `obj.get("valLoss").asDouble` on a string value throws NumberFormatException out of check() — a malformed manifest crashes the import path instead of being refused in words; and an Infinite valLoss passes the `!isNaN` filter and beats any champion.
68. GpuBundleZip.read (GpuBundleZip.kt ~130): the model is streamed straight to its final path, not a part file; a process kill mid-copy leaves a truncated model.gguf exactly where a later import would serve it from.
69. GpuBundleZip.read (GpuBundleZip.kt:100-130): the streaming size guard is checked after writing each 64 KB chunk, so the file can exceed MAX_MODEL_BYTES by up to one buffer before the read aborts and deletes it (transient overflow, not a lasting over-quota file); and a second .gguf in the same zip is silently ignored.
70. GpuIntake.import (GpuIntake.kt ~45): the generation directory is created before the bundle is validated; every structural refusal leaves an empty gpu/generation-N folder behind.
71. CorpusExport.write (CorpusExport.kt ~40): the JSONL export is written with writeText in place; a crash mid-write leaves a truncated file that looks like a real export.

## tools/ forge/ (read in full this pass)
72. NetworkGuard.parseLiteral + isBlockedAddress (NetworkGuard.kt ~110-190): an IPv4-mapped IPv6 literal such as `http://[::ffff:127.0.0.1]/` parses as an Inet6Address whose isLoopbackAddress/isSiteLocalAddress are all false (the 0xff bytes at positions 10-11 defeat the ::1 test), and the CGNAT check only runs for 4-byte addresses. That is a working SSRF bypass of the guard that exists to stop it.
73. SafPaths.rawWorkspacePath (SafPaths.kt ~95): the decoded docId tail is appended to /storage/emulated/0/ with no ".." or absolute-path check, and this path is then bind-mounted into the proot guest — a crafted tree URI can bind a directory outside the granted tree.
74. ShellTool.run (ShellTool.kt ~135): the user's consent dialog is shown BEFORE `guest.isAvailable()` is tested, so the owner is asked to approve a command that the same function then refuses to run.
75. ForgeProbe.computeInventory (ForgeProbe.kt ~90): the first readiness check SHA-256s the whole ~250 MB payload on the caller's thread; ComputerProbe.capabilities() calls it, so a cold readiness query can stall for seconds wherever it is asked from.
76. ForgeProbe.inventory (ForgeProbe.kt ~80): the cache key is `File(paths.root,"payload").lastModified()`, which is 0 both when the file is missing and when it is unreadable — two different payload states share one cache entry.
77. ForgeRuntime.provision (ForgeRuntime.kt ~55): `home.deleteRecursively()` runs before the new payload is copied; a failure or kill mid-copy leaves NO runtime (and no rollback), so build/self-repair stays broken until the next successful provision.
78. ForgeRuntime.copyAssets (ForgeRuntime.kt ~165): an empty directory in the assets tree lists as an empty array and is then opened as a file, throwing FileNotFoundException out of provision().
79. ForgeRuntime.REVISION (ForgeRuntime.kt ~180): the payload revision is a hardcoded constant, so a repackaged toolchain that forgets to bump it is never re-extracted — the old jars keep running.
80. PhoneBuilder.ensureKeystore (PhoneBuilder.kt ~215): keytool creates phone.jks and only then is the generated password written to phone.pass with writeText. A kill in that gap leaves a keystore whose password nobody knows; the next build's keytool fails on the existing file and every future build reports "could not create the signing key" forever.
81. PhoneBuilder.build (PhoneBuilder.kt ~155): the signed APK is copied to its deliverable path with copyTo, not atomically — a kill mid-copy leaves a truncated APK inside the project, where native_test would try to install it.
82. ForgeCompiler.exec (ForgeCompiler.kt ~185): the drain threads are joined for at most 2 s and their StringBuilder is then read without the lock; if a compiler is still flushing, toString() races an append and the reported error text can be torn or throw.
83. ShellTool.CappedRead/readCapped (ShellTool.kt ~230): defined as an internal helper but never called by ShellTool or anything else — dead code carrying an output-cap policy that nothing enforces.

## tools/ llm/ (read in full this pass)
84. FileWriteTool.run (FileTools.kt ~195): an existing file is opened with mode "wt" and written in place — a failure or kill mid-write leaves the user's file truncated with no backup and no temp-then-replace, and the tool returns an error only after the damage.
85. MemoryRecallTool.run (MemoryTools.kt ~120): the `limit` argument is taken unbounded from the model; a call with limit=100000 returns the whole memory table into the prompt.
86. MemoryWebTool.stats (MemoryWebTool.kt ~95): "Top salience" sorts only dao.recentNodes(500), so a high-salience node older than the newest 500 can never appear in the list it is advertised as topping.
87. MemoryWebTool.stats (MemoryWebTool.kt ~110): cites Citation("memory", "web", …) — a ref that is not a node id, so the resulting proof chip points at nothing retrievable.
88. FileListTool.run (FileTools.kt ~55): when both caps fire, only the entries note is printed and the depth note is dropped (the `when` has no combined case).
89. AppIntentTool.share (SystemTools.kt ~150): the full text to share is interpolated into the consent dialog with no length cap; a megabyte-long "share" makes a consent dialog nobody can read.
90. explainLlmFailure (LlmFailure.kt ~25): the HTTP 429 sentence hardcodes OpenRouter's free-tier numbers ("20 requests a minute and 50 a day until $10") for every provider, so the owner of a Z.ai key is told a limit that does not apply to them.
91. CloudLlm.step (Llm.kt ~300): a 200 response whose "choices" is not an array, or whose tool_call has no "function", throws inside the parse and is caught by the generic retry — so a deterministic malformed reply is requested four more times (and billed) before failing.
92. CloudLlm.readBounded (Llm.kt ~380): the truncation marker is computed against the CHAR cap (1,000,000) after reading by the BYTE cap (2,000,000), so the sentence can claim a truncation limit that did not cause the cut.
93. FallbackLlm.compactFor (FallbackLlm.kt ~120): if the system message is not the first element, `rest` keeps it and the result prepends it again — the duplicate is sent to the secondary engine.

## llm/provider + local engine (read in full this pass)
94. ProviderChainLlm.step (ProviderChainLlm.kt ~75): `router.order(...)` is never called — the class records health and cooldowns but always walks `routes` in the given order, so a provider that just refused its key or timed out is tried again first on the very next step.
95. ModelCatalog.fetch (ModelCatalog.kt ~75): the model-list request hardcodes `Authorization: Bearer`, ignoring Provider.authStyle (x-api-key / api-key / none), so providers that use a different header list zero models and the UI blames their list.
96. ModelRescue.candidates (ModelRescue.kt ~30): candidates are filtered to `it.free`, and free is only true when the provider publishes both prices as zero — a provider with no pricing block therefore has no rescue candidates at all, and the rescue silently never runs.
97. ModelRescue.isModelFault (ModelRescue.kt ~20): recognises the fault by matching the literal sentence "HTTP 200, but model" produced in Llm.kt — a copy-edit of that message disables model rescue without any test noticing.
98. LocalLlm.ensureLoaded (LocalLlm.kt ~215): `llmWrapper?.let { return it }` is not guarded by a mutex; two concurrent callers both build a GenieX engine and one is leaked (native memory never released).
99. LocalLlm.buildEngine (LocalLlm.kt ~290): `cpuFallback` is set true on a CPU build and never reset to false when a later NPU build succeeds, so after one fallback the label keeps saying "(CPU fallback)" even while running on the NPU.
100. LocalLlm.release (LocalLlm.kt ~400): clears llmWrapper and loadedCtx but leaves servingGeneration, championFailure and cpuFallback — the label can still claim a trained generation is answering after it was unloaded.
101. Llm.kt interface doc (Llm.kt ~40) vs LocalLlm.N_CTX (LocalLlm.kt ~200): the contract still says "nCtx is 4096 for the local engine", while N_CTX is 16384 and the ladder can settle at 4096/8192/16384 — the documented budget rule no longer describes any fixed window.
102. ModelManager.isDownloaded (ModelManager.kt ~150): calls ModelManagerWrapper.getPaths without ensureInit(); before the SDK is initialised the answer is "not downloaded" regardless of what is on disk.
103. ModelManager.init (ModelManager.kt ~110) and ensureInit (~125): two entry points to the same SDK call; `init()` does not set `initialised`, so callers of init still pay the mutex path and can double-initialise.
104. ProviderRegistry.isRemovedModelId (Provider.kt ~120): the "glm family" filter is a raw substring test on the whole id, so any future model whose id merely contains those three letters is hidden from the picker without a line in removedIds.

## llm helpers + linux/ (read in full this pass)
105. ToolCallParser.parse (ToolCallParser.kt ~85): the local engine always returns `LlmResponse.Text(done = true)` — a reply cut off by maxTokens is reported as a COMPLETE answer, so the kernel's "[answer truncated…]" marker (which keys off `done`) can never appear for on-device output.
106. ModelRepository.activeEngine (ModelRepository.kt ~60): `require(apiKey.isNotBlank())` runs before the provider chain is built, so an owner whose key is on a fallback provider (and not on the chosen one) is refused even though the chain has a working route.
107. FallbackLlm.step + LocalLlm.promptBudget (FallbackLlm.kt ~70): the secondary's budget is asked BEFORE `prepare()` loads it, so a 16 384-token engine is compacted for the 4 096-token pre-load guess and most of the history is thrown away on every fallback.
108. BrainDoctor.cloudChecks (BrainDoctor.kt ~90): a blank provider address is reported as a FAIL ("no provider address"), but blank is the documented default route that BrainTarget resolves to OpenRouter — the doctor fails a valid default configuration.
109. BrainDoctor.diagnose (BrainDoctor.kt ~45): cloud key/address/model checks are emitted in local mode too (key downgraded to WARN, address still FAIL), so a purely local owner is shown red rows for a cloud they never use.
110. BrainChoice.cloudBrain (BrainChoice.kt ~120): 402 (no credit) is not a hard failure, so the header says the brain is usable while every send is guaranteed to fail with "no credit".
111. BrainState.update (BrainState.kt ~60): serialises the whole facts object and writes a file synchronously on every call — including on each cloud exchange — on whatever thread called it.
112. BrainFactsStore.save (BrainFactsStore.kt ~40): when `renameTo` returns false it falls back to `target.writeText(json)`, the non-atomic write the tmp file exists to avoid.
113. GuestEgressProxy.acceptLoop (GuestEgressProxy.kt ~70): one unbounded thread per guest connection with no cap; a guest process opening thousands of sockets turns into thousands of live threads.
114. GuestEgressProxy.connectChecked (GuestEgressProxy.kt ~200): only `resolve(host).first()` is used, so an IPv6-first host whose v6 address is unroutable fails even when a working IPv4 address resolved in the same answer.
115. LinuxToolchain.download (LinuxToolchain.kt ~250): a failed transfer leaves the `.part` file behind (it is only deleted on a sha mismatch), so repeated failures accumulate partial packages in the guest.
116. LinuxToolchain.Progress.line (LinuxToolchain.kt ~50): `String.format("%.1f MB", …)` without a Locale prints a decimal comma on many locales, in a line the UI parses by eye.

## linux/ + watchdog/ (read in full this pass)
117. RootfsProvisioner.provision (LinuxSystem.kt ~700): the stamp is written with writeText, not atomically; a kill during that write leaves a stamp that no longer equals STAMP, so the next launch deletes the whole rootfs — including every package the owner installed in the guest.
118. LinuxSystem.launch (LinuxSystem.kt ~330): on timeout only proot is destroyForcibly'd; proot's traced child (the command) is not necessarily killed, so a long-running guest command can outlive the timeout and keep running on the phone.
119. RootfsTar.extract (LinuxSystem.kt ~860): executability is restored from the OWNER execute bit only, so a payload entry with mode 0111/0555 but no owner-exec bit lands non-executable.
120. GuestTree.resolve (LinuxSystem.kt ~800): `if (current == file.path)` compares a guest-relative path against an absolute File.path, so the "symlink to itself" branch is dead.
121. WatchdogService.onMainProcessDied (WatchdogService.kt ~330): it sleeps 750 ms on the binder-death callback thread and then writes files and sleeps another 1500 ms before startActivity — two seconds of a framework callback thread, plus a second concurrent entry point (the heartbeat thread) racing the same CrashEvents.claim.
122. WatchdogService.relaunchAllowed (WatchdogService.kt ~130): the circuit-breaker timestamps live only in the watchdog process's memory, so a crash loop that also kills the watchdog resets the breaker and relaunches forever.
123. HotPatcher.loadPendingPatches + recordFirstApply (HotPatcher.kt ~240/~430): the manifest is rewritten with writeText on every registration, consent change and first-apply stamp; a kill mid-write leaves invalid JSON, `readManifest` then returns null, and every patch silently stops loading (all dexes are quarantined as "no manifest entry").
124. HotPatcher.quarantineIfCrashed (HotPatcher.kt ~350): probation only applies when `firstAppliedAt` is non-zero; if the stamp write failed at apply time, a crashing patch is never rolled back.
125. HotPatcher.quarantine (HotPatcher.kt ~470): `dexFile.renameTo(...)` ignores the boolean result, so a failed move leaves the refused dex in the patch directory to be refused and re-logged on every boot.
126. HotPatcher.recordLoadOutcome (HotPatcher.kt ~490): constructs `JSONArray(file.readText())`; one truncated write makes the constructor throw, and from then on the load log can never record another outcome.
127. HotPatcher.loadPendingPatches (HotPatcher.kt ~150): each dex is read into memory twice (hash + signature), up to the full patch size each time, on the boot path.

## watchdog/ keys + PatchRegistry + tools batch (js/python/computer/linux/brain/native/build)
128. PatchKeys.trySoftwareKeys (PatchKeys.kt ~215): if the key files exist but cannot be parsed (a kill during writeBytes, or a restored/upgraded key), the parse throws inside the whole-block runCatching, the function returns false WITHOUT deleting or regenerating the files, and every later call fails the same way — the patch system can never sign or verify again until the app's data is cleared.
129. PatchRegistry.registerLoader (PatchRegistry.kt ~110): registration only appends loaders and `create` takes the first match, so a newer patch for a class already loaded in this process can never take effect until the process restarts.
130. PatchRegistry.construct (PatchRegistry.kt ~200): constructor choice is by ARITY only, first match wins; an overloaded constructor with the same arity can be picked with the wrong argument types, so the patch either fails to construct (silently falls back to the original) or throws later at first use.
131. JsExecTool.run (JsExecTool.kt ~330): there is no memory bound — a script can allocate until OutOfMemoryError, which is caught as a Throwable and reported as an ordinary error while the process is already destabilised.
132. PythonExecTool (PythonExecTool.kt ~70): `started`, the run mutex and the consent map are per INSTANCE, and ComputerTool creates a fresh `PythonExecTool(appContext)` on every computer_run — so computer_run kind=python neither shares the mutex that serialises Python's process-global stdout (two runs can interleave output) nor remembers consent (it re-prompts every call), contradicting its own "one interpreter, one gate" comment.
133. PythonExecTool.run (PythonExecTool.kt ~230): if `Python.start` fails once, `started` has already been set, so every later call skips start and dies in `Python.getInstance()` — python_exec stays broken for the life of the process.
134. PythonExecTool.run (PythonExecTool.kt ~250): the hard-timeout path leaves the Python worker thread running while releasing the mutex; the next call runs concurrently against the same process-global interpreter state and stdout.
135. LinuxRunTool.run (LinuxRunTool.kt ~70): the whole command runs inside `withContext(Dispatchers.Default)`, so one 10-minute linux_run occupies a CPU-pool thread and starves Default-dispatcher work for the rest of the app.
136. LinuxRunTool (LinuxRunTool.kt ~30): timeoutMs is 240 s while the schema advertises up to 600 s; a budget above 240 s can never be honoured — the tool is cancelled first, and cancellation does not destroy the guest process (see 118), so the command keeps running.
137. BrainTool.train (BrainTool.kt ~95): when the saved brain's vocabulary cannot represent the new text, it silently starts a fresh model and saves it over the old weights — everything previously learned is destroyed (the message admits the fresh start but not the loss).
138. BrainTool.train (BrainTool.kt ~105): `brain.save(brainFile)` is not atomic; a kill mid-save leaves an unreadable brain.txt, `CharBrain.load` then returns null, and every trained weight is gone.
139. ComputerTool.run (ComputerTool.kt ~75): `input.get("timeout_ms")?.asLong` has no JsonNull guard (PythonExecTool has one), so an explicit `"timeout_ms": null` throws UnsupportedOperationException out of the tool instead of returning a failed result.
140. ComputerTool.run (ComputerTool.kt:63): `input.get("code")?.asString` has no JsonNull guard (only an absent value is handled), so an explicit "code": null throws UnsupportedOperationException out of run() instead of returning the "code is required" failure; runPython repeats the unguarded read at line 102.
141. NativeTestTool (NativeTestTool.kt ~150): it installs an APK on the device with no consent prompt of its own and no statement of what is being installed.
142. NativeTestTool (NativeTestTool.kt ~215): `assert_not_text` only waits 800 ms and passes as soon as the text is absent, so a screen that has not finished rendering yet passes the check falsely.
143. NativeTestTool (NativeTestTool.kt ~230): after every step it requires `foregroundPackage() == pkg`; a step that legitimately opens a system dialog or permission sheet is recorded as "likely crashed" and aborts the run.
144. NativeTestTool (NativeTestTool.kt ~130): the number of steps is unbounded, each with up to a 30 s budget, so a long step list is cut off by the 180 s tool timeout mid-run rather than rejected up front.
145. BuildAppTool.run (BuildAppTool.kt ~85): an APK that lands outside the computer tree still returns ok=true (only a warning line), but native_test refuses exactly that path — the two tools disagree about whether the build is usable.

## learn/GenerationStore + WeightsStore + TrainingWorker
146. GenerationStore.add (GenerationStore.kt ~95): read-modify-write with no lock, so two callers (a training run and a GPU import) can each read the index and the later write silently drops the other generation's record.
147. GenerationStore.rollback (GenerationStore.kt ~150): it picks the newest older accepted generation and, if that file no longer verifies, refuses — it never steps further back to an older generation that is still valid, so one damaged file blocks rollback entirely.
148. GenerationStore.write (GenerationStore.kt ~250): `mkdirs`, the backup copy and the final read-back can throw IllegalStateException, but Result has no failure case for it, so a storage failure escapes as an exception instead of a Refused message.
149. WeightsStore.save (WeightsStore.kt ~95): the manifest is written with plain `writeText` after the atomic weights rename, contradicting the class contract that every write lands in a .part file; a kill there leaves a truncated manifest.
150. WeightsStore.load (WeightsStore.kt ~120): the config read from the file is used to construct VorvCore before any bounds check, so a file with a valid CRC but absurd dimensions (a hand-made or imported generation) allocates until the app dies instead of being refused as bad.
151. TrainingWorker.doWork (TrainingWorker.kt ~120): the CancellationException path calls `recordPaused`, whose Room suspend calls are cancelled immediately, so the promised "paused" row is never written; the row stays "running" until the next run's failStale relabels it failed.
152. TrainingWorker.notify (TrainingWorker.kt ~215): every notification, including the final "promoted"/"failed" one, is built with setOngoing(true), so the result cannot be dismissed from the shade.
153. TrainingWorker (TrainingWorker.kt ~20): the class comment says training happens "where the phone is charging and cool", but enqueue sets no charging or thermal constraints at all — a tap starts a CPU-heavy run on battery at any temperature.

## tools/ web + schedule + browser
154. ReminderRegistry.load (ScheduleTool.kt ~55): a registry file that fails to parse becomes an EMPTY list, so every pending reminder is forgotten and can never be found by schedule_cancel — while WorkManager still fires them.
155. ReminderRegistry.register (ScheduleTool.kt ~85): the 20-entry cap is checked on a read, then written in a separate DataStore update with no lock, so two concurrent schedules can both pass the check and exceed the cap.
156. ScheduleCancelTool (ScheduleTool.kt ~250): entries are removed from the registry before `cancelUniqueWork` runs and the result is ignored, so a cancellation that fails leaves a reminder that will fire but is no longer listed.
157. BrowserAutomateTool.obtainWebView (BrowserAutomateTool.kt ~190): one application-context WebView is kept for the whole process and its cookies/localStorage are shared by every task and every site the model browses — nothing clears state between tasks.
158. WebFetchTool (WebTools.kt ~250): its only SSRF guard is the custom OkHttp `Dns`, and OkHttp never calls `Dns` for a host that is already an IP literal, so `web_fetch` will fetch `http://192.168.1.1/`, `http://127.0.0.1:8080/` or `http://[::1]/` directly (and will follow a redirect to them) even though NetworkGuard's `parseLiteral` would refuse the same address — nothing on this path calls `checkHostAllowed`.

## tools/ web + nativeapp (continued)
159. GuardedWebViewClient.shouldInterceptRequest (GuardedWebViewClient.kt ~60): the OkHttp `Response` is never closed — the body stream is handed to the WebView and the response object is dropped, so every proxied request can hold its connection until the finalizer runs.
160. GuardedWebViewClient.shouldInterceptRequest (GuardedWebViewClient.kt ~55): the proxy rebuilds every request as a bare GET with no method, headers, cookies or body, so in browser_automate a page's POST/form/XHR-with-body is replayed as an unauthenticated GET — logged-in pages and any form submission behave wrongly under test.
161. LocalAppOrigin.allows (WebAppHarness.kt ~275): it compares host and port but not scheme, so `https://127.0.0.1:<port>/…` is treated as the app's own origin; it also allows every non-http(s) scheme (file:, content:, intent:) by design, leaving the WebView settings as the only barrier.
162. AppInstaller.uninstall (AppInstaller.kt ~170): the result PendingIntent targets an action nobody listens for, so the call always returns ok=true "asked the system" without knowing whether the package was removed or the user declined; NativeTestTool then records the uninstall check as passed.
163. AppInstaller.install (AppInstaller.kt ~60): there is no check that the built APK's package is not Vorv's own (`host.vorv`); a project that declares that package and is signed compatibly would be installed OVER the running app, replacing Vorv with the model's build.
164. UiAutomationService.onAccessibilityEvent (UiAutomationService.kt ~50): `currentPackage` is set from WINDOW_CONTENT_CHANGED of ANY package, including the keyboard and SystemUI, so NativeTestTool's "foreground is X — it likely crashed" check fires on ordinary IME/dialog events and aborts valid runs.
165. WebVerdict.fromEvaluation (WebVerdict.kt ~95): a result object without an `ok` field passes as long as the checks pass, although the documented contract is `{ok:true, checks:[…]}`; a script that forgot `ok` is accepted.

## AgentViewModel + AgentService
166. AgentViewModel.saveProviderKey (AgentViewModel.kt ~700): unlike setApiKey, it stores the pasted key with no `ApiKey.normalize`, so a key pasted with a trailing newline is saved raw and the Authorization header fails with the exact OkHttp error the normalize path exists to prevent.
167. AgentViewModel.setLocalModel (AgentViewModel.kt ~1000): `prefs.setLocalModelId(id)` runs BEFORE `modelRepository.swapModel`, so when the swap is refused because a task is running, the saved selection now points at a model that is not loaded and the next send builds from the wrong id.
168. AgentViewModel.brainFacts (AgentViewModel.kt ~1980): `localBytes = if (localModelReady) choice.approxBytes else 0` reports the catalogue's APPROXIMATE size as the bytes on disk, so Brain health shows a measured-looking number that was never measured.
169. AgentViewModel.clearAllData (AgentViewModel.kt ~1900): "Delete ALL Vorv data" wipes the database and diagnostics but leaves the trained brain (files/brain/brain.txt and every learn/generations artifact) on disk, and the dialog does not say so.
170. AgentViewModel.selfDiagnoseOnBoot (AgentViewModel.kt ~1500): the crash is marked handled via `app.markCrashHandled(...)` even when `result.ok` is false, so a diagnosis that failed to run suppresses the raw-report dialog for that crash permanently.
171. AgentViewModel.selfDiagnoseOnBoot (AgentViewModel.kt:1776): it gates on `BrainChoice.usable(...)` (mode + key/model present) instead of the `BrainChoice.resolve` gate `send()` uses, so a cloud key that is hard-failing (401/403/404) still starts a full boot-diagnosis task that can only fail.
172. AgentViewModel.refreshLinuxStatus (AgentViewModel.kt ~1290): it runs synchronously in the ViewModel constructor on the main thread and calls `inspectPayload()` (APK/zip inspection), `isProvisioned()`, `diagnose()` and `looksInstalled()` — file I/O on the UI thread at startup.
173. AgentViewModel.teach (AgentViewModel.kt ~1830): the result of memory_write is logged but not checked, and an episode "User taught: topic" is written even when the write failed.
174. AgentViewModel.recordProviderFailover / FallbackLlm.onEngineSwitch (AgentViewModel.kt ~960): detailsJson is assembled by hand with only `"` replaced, so a reason containing a backslash, newline or control character produces invalid JSON in the episode log.
175. AgentService.onStartCommand (AgentService.kt ~110): it returns START_STICKY, so after the process is killed Android restarts the service with a null intent, which takes the else branch and posts a permanent, undismissable "Vorv is thinking…" notification with no task running (nothing ever sends ACTION_STOP).
176. AgentViewModel.persistChat/recordLearning (AgentViewModel.kt ~120): the user→assistant pairing for the learning ledger depends on the order two separate IO coroutines happen to run, and `lastUserText` is process memory only, so a restart can pair an assistant turn with an empty or wrong input.

## MainActivity
177. MainActivity.onCreate (MainActivity.kt ~110): the watchdog death token is a local `Binder` written into a Parcel and never stored in a field; once it becomes unreachable the framework can collect it and release its binder node, firing the watchdog's death recipient — a spurious "the main process died" detection while the app is alive.
178. MainActivity.onCreate (MainActivity.kt ~165): `ModelManager.cleanupLegacyModelsDir(applicationContext)` runs on the main thread during startup — a recursive delete of model directories before the first frame.
179. MainActivity.onCreate (MainActivity.kt ~330): the crash dialog is only shown when `crashLogText != null`, so a boot the watchdog flagged as crashed with no Java report (native death) and a self-diagnosis that could not start (no engine, or busy) shows the owner nothing at all — no dialog, no explanation.
180. MainActivity.requestPlanConsent (MainActivity.kt ~400): if the calling coroutine is cancelled while the dialog is up, nothing dismisses the AlertDialog and nothing completes the deferred; the dialog outlives its caller and its buttons answer a dead waiter.
181. MainActivity.onCreate (MainActivity.kt ~300): `BootTracer.complete(this)` runs immediately after `setContent` returns (the first composition is only scheduled), so a crash in the first frames still counts as a completed boot and resets the counter it is supposed to increment.

## VorvApplication + BootTracer
182. BootTracer.traceFile / crashCountFile (BootTracer.kt ~70): traces, the install id and the crash counter live in the EXTERNAL files directory and are not touched by "Delete ALL data" (clearAllData only clears crash_logs/watchdog/healer), so boot history survives the wipe the dialog calls total.
183. BootTracer.traceFile (BootTracer.kt ~70): it uses `getExternalFilesDir(null)` without a fallback; when external storage is unavailable that becomes a File with a null parent (a CWD-relative path), every write fails silently inside runCatching, and `previousBootCompleted` then returns true forever — crash detection, safe mode and the probation gate all quietly stop working.
184. VorvApplication.writeCrashReportNow (VorvApplication.kt ~360): the comment promises a report "written and flushed" before the process dies, but `writeText` is never fsynced, so an abrupt kill or power loss can leave an empty or truncated report — the one artifact this path exists to guarantee.
185. VorvApplication.installCrashHandler (VorvApplication.kt ~330): it is installed BEFORE the watchdog-process early return, so the `:watchdog` process also writes crash reports and enqueues CrashReportWorker work, although that process is deliberately kept free of app initialization.
186. VorvApplication.incrementCrashCount (BootTracer.kt ~150): the counter is written with non-atomic `writeText`; a kill mid-write leaves a truncated value that reads as 0, so repeated crashes never reach the count that enables safe mode.

## selfupdate/ + SelfFixTool
187. SelfUpdateTool.push/install (SelfUpdateTool.kt ~304/~516): the consent text and the commit message use `\\n` in ordinary string literals, so the owner is shown a dialog full of literal "\n" sequences and every self-change commit message contains them too.
188. SelfUpdateTool.check (SelfUpdateTool.kt ~400): when a release exists but is not the requested commit it returns ok=true with "NOT YET", while the no-release case returns ok=false — the success flag contradicts the message in the one case where the build is not ready.
189. SelfUpdateTool.install (SelfUpdateTool.kt ~520): a successful install leaves the downloaded APK in cache/selfupdate; only the deny and installer-refusal paths delete it.
190. SelfUpdate.verifyApk (SelfUpdate.kt ~150): the installed app is hashed from `signingCertificateHistory` (all past signers) and the incoming APK from `apkContentsSigners` (current only), so after a legitimate signing-key rotation the sets differ and self-update refuses the correct build as "signed with a different key".
191. GitHubRepo.latestRun (GitHubRepo.kt ~150): the query filters only by branch, not by workflow, so any other workflow that runs on main is reported as "the build" and its failure/success is attributed to the APK pipeline.
192. GitHubRepo.explain (GitHubRepo.kt ~330): every 403 is explained as "the token needs Contents: read and write", including a rate-limited or SSO-blocked request, so the owner is sent to the wrong fix.
193. GitHubRepo.download (GitHubRepo.kt ~270): the size cap only uses the Content-Length header; when it is absent the body is streamed with no running limit, so the 400 MB bound is not actually enforced on that path.
194. SelfFixTool (SelfFixTool.kt ~100): its timeout is 15 minutes, exactly the local-mode task timeout — a single plan consumes the whole task budget, so the tool's own limit can never fire and the kernel kills the task mid-heal instead.

## UI (part 1)
195. ChatScreen (ChatScreen.kt ~35): the message LazyColumn keeps no LazyListState and never scrolls to the bottom, so a new message (or a long answer) appears below the viewport and the chat looks like it stopped responding until the user scrolls by hand.
196. VorvApp.BottomNav (VorvApp.kt ~250): seven TextButton labels are laid out with SpaceEvenly in one Row on a phone width; with no wrapping or scrolling the labels shrink/clip on narrow screens.
197. VorvApp permission LaunchedEffect (VorvApp.kt ~150): the system permission dialog is re-launched whenever a pending request exists in state and the composition is recreated, so an activity recreation can show the same Android permission prompt twice.

## UI (part 2) + small files
198. SettingsScreen (SettingsScreen.kt ~45): `providerUrl` and `providerModel` are `remember { mutableStateOf(state.cloudBaseUrl/…) }` with no sync back from state, so after switching provider the fields still show the previous provider's address and model; saving writes the old address under the new provider. The API-key field (line 249) is the same defect with a worse consequence: `key` is `remember`ed and is reset only by typing, so after a provider switch it still holds the previous provider's secret and `Save Key & Test` (line 261) stores that secret under the newly selected provider.
199. SettingsScreen save buttons (SettingsScreen.kt ~300/~640): both set their local `saved` flag on tap, before any result exists, and the label immediately says "Saved ✓" — even when the key save or test fails. The GitHub key save (line 700) repeats it: `ghJustSaved = true` is set immediately, so "Saved — Vorv will use it on the next change" appears even when `setGitHubToken` rejects the token and writes the reason into the setup banner.
200. SettingsScreen About (SettingsScreen.kt ~760): the text hardcodes "it has not yet been seen starting on this phone" about the Linux system, which is false as soon as the owner's own TEST succeeds.
201. SettingsScreen About (SettingsScreen.kt ~750): it claims "every powerful action asks first", but native_test installs an APK with no consent dialog of its own (141) and the web/browser tools run without asking.
202. MemoryScreen (MemoryScreen.kt ~100): `progress = { (skill.xp % 100) / 100f }` shows an empty bar at exactly 100/200/… XP, the moment a level is reached.
203. MemoryScreen (MemoryScreen.kt ~60): the Teach fields are cleared the instant Store is tapped, while teach() runs asynchronously and never reports failure (173) — a failed write loses the typed text with no message.
204. ToolsScreen.ready (ToolsScreen.kt ~25): the hand-maintained list has 24 entries and omits `self_update`, which ToolRoster registers — the exact drift the file's own comment warns about; the screen then says "24 tools" while the app has 25.
205. CrashReportWorker.doWork (CrashReportWorker.kt ~85): a write failure returns Result.retry() with no attempt limit, so a persistent storage fault retries this worker indefinitely.
206. CrashReportWorker (CrashReportWorker.kt:86-91): KEY_CRASH_NUMBER is written into the work input by VorvApplication (line 408) but never read by the worker, and UNIQUE_WORK_NAME is declared and never used, so the crash number the app goes to the trouble of reading is never recorded in the report.
207. ui/theme/Type.kt (Type.kt ~10): every text style carries an explicit `color` (OnBackground/OnSurfaceVariant); Compose Text resolves the style's color before LocalContentColor, so Material buttons and chips ignore their contentColor (e.g. dark onPrimary on the cyan Primary container) and render light OnBackground instead — low contrast on every default-coloured button.

## app/src/test/ (test sources, read line by line)
208. CharBrainTest (lines 22-32): the suite's central claim — "it learns" — is checked only as "loss falls". The wrong cross-entropy gradient in finding 19 still makes loss fall, so this test passes on the broken trainer; it cannot certify correct learning.
209. TrainerTest `the held-out split follows the text` (~210-223): asserts only that both runs ran and both valLoss values are finite. A position-based split would pass too; it never compares which rows were held out or the two valLoss values, so it cannot catch the regression it is named for.
210. InferenceTest `answerDecodesWithTheGenerationsOwnTokenizer` (~44): `assertTrue(answer.length >= 0)` is always true. One of the two assertions in the test is vacuous; only the private-use-character check does anything.
211. HealingAgentBudgetsTest `source cap holds every real source file whole` (lines 42-53): `largestBundled = 47_000L` is a hard-coded estimate, not measured from the sources. When a source file grows past 131,072 chars (MAX_SOURCE_CHARS) the cap stops holding files whole and this test still passes.
212. LearningMigrationTest `the same fact cannot be stored twice` (~100): proves the UNIQUE index rejects a duplicate inserted with raw SQL, not that LearningLedger/MemoryLearner avoids writing one. The app path could throw on a duplicate and the suite would not notice.
213. ChatPersistenceTest `insert with the same id replaces - no duplicates` (~82): checks only count and content, never the row's position after REPLACE, so the ordering loss in finding 3 is invisible to the suite.
214. ToolchainArgsTest `kotlinc argv keeps hostile paths as single arguments` (~20-30): the assertion that no argument contains a space forbids a legitimate workspace path with a space, and is only a proxy for "one element per source"; the test enforces a property the exec-style invocation does not need.
215. SpeedRecordFileTest.parse (~30): silently drops any row whose speed or timestamp does not parse, so a corrupted BENCHMARKS.tsv line disappears from the regression check instead of failing it.
216. NetworkGuardTest (whole file): no case for an IPv4-mapped IPv6 literal (`::ffff:127.0.0.1`, `::ffff:169.254.169.254`). The address tests stop at `::1`, `fe80::1`, `fc00::1`, so the bypass in finding 72 is invisible to the suite.
217. WebFetchToolTest header comment says "The SSRF tests for the guard itself live in NetworkGuardTest", but no test in NetworkGuardTest (or anywhere) checks that a redirect to a private address is refused; WebFetchTool is built with a plain OkHttpClient in production and OkHttp follows redirects. The comment claims coverage that does not exist.
218. GuardedWebViewClientTest: every test passes `v()` = null as the WebView, so the ALLOWED branch (the one that builds an OkHttp request and returns the response body) is never exercised. That is exactly the code with the unclosed Response (159) and the GET-only proxy (160); the suite cannot see either.
219. WatchdogHeartbeatPathTest `writer and reader agree on the path` (~line 74): `assertEquals(heartbeatFile(context).absolutePath, heartbeatFile(context).absolutePath)` is a tautology. It never asks the watchdog which path it reads, so a writer/reader disagreement would still pass.
220. SilentFailureGuardTest (lines 21-39): the baseline 153 is a magic number and the rule only counts the text `runCatching {`; deleting one swallowed failure and adding another keeps the count and passes. Raising the baseline is explicitly allowed, so the rule is advisory rather than a guard.
221. ShellToolTest `its description tells the model a package manager exists` (~line 150): `assertFalse(d.contains("_"))` fails on any underscore anywhere in the description (a legitimate `file_path` would do it) and asserts nothing about the package manager; the assertion enforces a property the text does not need.

## Build, manifest and resources
222. app/proguard-rules.pro (lines 52-57) with watchdog/PatchRegistry.kt line 65: `HealingAgent` is one of the 20 dispatchable classes, but R8 keep rules cover only `host.vorv.tools.**`, `host.vorv.kernel.**` and `host.vorv.llm.**`. In a RELEASE build the healer's class and its `HealerApi` may be renamed; `HealingAgent::class.java.name` then no longer matches the literal key in DISPATCH_BASES, `isPatchableClass` returns false, and the self-repair path refuses to heal the healer as "outside the patchable surface". Debug builds hide this because R8 does not run.
223. gradle/libs.versions.toml line ~41 says "Rhino 1.7.15.1 — the CVE-2025-66453 (toFixed DoS) fix release (audit M-3)" while the pin is `rhino = "1.9.2"`; JsExecToolTest's M-11 comment says the behaviour was "verified against the pinned Rhino 1.7.15.1 jar". Both comments name a version the build does not use, so the CVE statement is attached to the wrong jar.
224. gradle/wrapper/gradle-wrapper.properties: the Gradle distribution comes from `mirrors.cloud.tencent.com`, not services.gradle.org. The SHA-256 pin protects integrity, but every build now depends on a third-party mirror for availability, and the comment itself calls the switch temporary.

## Python sandbox and forge scripts
225. app/src/main/python/vorv_runner.py (~line 470): `sys.addaudithook(_audit)` installs a PROCESS-WIDE hook that raises PermissionError on the `open` event. Audit hooks cannot be removed, so after the first python_exec every other Python caller in the app process (including Chaquopy importing a module for the first time) is denied file opens. The whitelist is pre-imported before the hook, which hides this for the sandbox's own modules, but the hook outlives every run.
226. tools/forge/docker-rootfs.py (~line 150): `name = member.name.lstrip("./")` strips every leading '.' and '/', so a root-level dotfile such as `.dockerenv` is written to the rootfs as `dockerenv`, and a `../` prefix is silently flattened rather than rejected. The pinned digest makes the input trusted, but the extracted tree is not byte-faithful to the image.
227. tools/forge/fetch-maven.py (~line 37): `urllib.request.urlretrieve` has no timeout, and the curl calls in fetch-runtime.sh/fetch-linux.sh have `--retry 3` but no `--max-time`; a mirror that accepts the connection and stalls hangs the build indefinitely instead of failing.
228. app/src/main/python/vorv_runner.py run_code (~line 600): `sys.stdout`/`sys.stderr` are swapped process-wide for the run and restored after `t.join`. On a hard timeout the daemon worker is still alive, so it keeps executing and, once the restore happens, writes to the process's real stdout — output escapes the tool's captured result and lands in logcat.

## tools/train and tools/bench
229. tools/train/prepare_corpus.py answerable() (~line 100): the de-duplication returns `[e for e in kept if best[key] == e]` and `best` keeps the FIRST example when weights are equal. Two byte-identical rows with the same weight therefore both compare equal to `best[key]` and BOTH survive, contradicting the docstring ("at most one copy of an example survives"). The test only covers duplicates with different weights (0.6 vs 1.9), so it cannot catch this.
230. tools/train/train_vorv_l.py TrainingArguments (~line 180): `fp16=not (torch.cuda.is_available() and torch.cuda.is_bf16_supported())`. On a CPU-only host this sets fp16=True, which Transformers rejects; the script's promise is a clear refusal, but it would crash in the trainer instead of naming the missing GPU.
231. tools/train/make_bundle.py build_manifest (~line 110): `val_loss = metrics.get("valLoss", metrics.get("tunedLoss"))` accepts a metrics file that only has tunedLoss, so the bundle can be packed without a base measurement even though the phone's promotion gate compares against a champion loss. Related: train_vorv_l.py writes only baseLoss/tunedLoss, so every bundle it packs takes this fallback silently.

## Forge app builder and the docs that describe it
232. app/src/main/java/host/vorv/forge/PhoneBuilder.kt packApk(): every template entry is rewritten with `ZipEntry(entry.name)` into a default `ZipOutputStream`, which DEFLATES it, and no zipalign step exists anywhere in the build path. The template's manifest says targetSdkVersion 34 (aapt2 dump badging), and Android documents: "Apps that target Android 11 (API level 30) or higher can't be installed if they contain a compressed resources.arsc file or if this file is not aligned on a 4-byte boundary." Verified by reproducing the exact packApk logic in Java: resources.arsc is written method=8 (Defl:N), 19 bytes. apksigner verify still passes, so build_app reports success and the install then fails with -124.
233. app/src/main/java/host/vorv/forge/PhoneBuilder.kt build(): it requires a file named Main.java but never checks that the compiled class is `host.vorv.app.Main`, the only activity in the template manifest. A project whose Main.java declares another package compiles, signs, verifies and installs, then crashes with ClassNotFoundException at launch.
234. docs/OWN-COMPUTER.md is stale against the code it cites: it says ForgeCompiler "needs a JVM ... which does not exist yet" and "will refuse with 'toolchain incomplete'", but app/src/main/jniLibs/arm64-v8a ships libforge-java.so + libjvm.so and HealingAgent builds ForgeCompiler with that launcher; it says "Builds run in `:forge`, a separate process", but AndroidManifest.xml declares only `:watchdog`; it describes `forge/toolchain/...` while ForgeRuntime uses `forge/jvm` and `forge/tools`; and it says the payload is "never fetched over the network at run time" while the Linux toolchain is fetched at run time (OWN-LINUX-SYSTEM.md).
235. docs/OWN-LINUX-SYSTEM.md (~line 20): names the shipped library `libtalloc.so.2`; the actual packaged name is `libtalloc.so` (runtime-manifest take map and fetch-linux.sh's rename-needed.py change proot's DT_NEEDED to match). The doc's name is the pre-rename one.
236. docs/NATIVE-APP-TESTING.md and docs/TESTING-BUILT-APPS.md still describe the phone as unable to build APKs: TESTING-BUILT-APPS says the JVM "does not exist yet"; NATIVE-APP-TESTING says "the phone has no JVM they can run on" and calls on-device building unproven. The tree now ships libjvm.so + libforge-java.so and PhoneBuilder, so the stated gap is obsolete (and the builder itself is broken by finding 232 in this list).
237. Version claims: docs/SELF-UPDATE.md ("git-ignored since 0.9.37"), app/build.gradle.kts ("0.9.37 removed the ..."), ToolRoster.kt and AgentState.kt comments all attribute present code to 0.9.37, but app/build.gradle.kts still ships versionName 0.9.36 / versionCode 83.
238. docs/SELF-UPDATE.md claims build_app "compiles Java projects on the phone into a signed APK, and native_test installs and drives them"; no install of a built APK is tested, and by 232 any APK this builder produces is refused by Android 11+ at install.
239. docs/research/linux-choice.md §2 says the Debian JDK is `17.0.21+9-1~deb12u1` and calls it "the same version already in the payload"; tools/forge/runtime-manifest.json pins `openjdk-17-jdk-headless 17.0.19+10-1~deb12u2`, and the APK's own JVM payload is 17.0.21.1. The research note's version and its "same version" claim do not match the manifest it justified.

## The removed-model repeat (found in the full re-read)

240. Removed models are still called first on every task, and the call repeats. `ProviderRegistry.isRemovedModelId` (llm/provider/Provider.kt:91) is consulted in exactly two places — the Setup list filter (AgentViewModel.kt:932) and rescue candidates (llm/provider/ModelRescue.kt:34). The send path never consults it: `send()` resolves the saved `cloudCustomModel` through `BrainTarget.resolveFor` (AgentViewModel.kt:1518) and passes it to `providerFallbacks()` (1525), and `ProviderChainLlm.routes()` puts that id into the first Route unconditionally (llm/provider/ProviderChainLlm.kt:157), from which ModelRepository builds CloudLlm (llm/ModelRepository.kt:63). A 404 is explicitly a reason to try the next provider (ProviderChainLlm.kt:136), and every other provider is sent its compiled-in `suggestions.firstOrNull()` (ProviderChainLlm.kt:154,168 — the Hugging Face entry is `deepseek-ai/DeepSeek-V4.1-Flash:fastest`, Provider.kt:131), not a model from the live catalog and not filtered by the removal list. When a later provider answers, the id that answered is never written back to `cloudCustomModel`, and the router's 404 cooldown is never read because `ProviderRouter.order()` has no caller. The same mismatch is created when a removed provider is normalised: `normalizeProviderId` maps the deleted `z.ai` preset to OpenRouter (AgentViewModel.kt:2237) but leaves `cloudCustomModel` untouched, so a saved `z-ai/glm-*` id is sent to OpenRouter. And when a fallback provider answers 200, that success replaces `lastExchange`, so `BrainChoice`'s 404 gate (BrainChoice.kt:105-127) reopens even though the saved route is still dead. So the next task starts at the same removed id and the cycle runs again: deleted model → 404 → hop to a hard-coded id. The same dead id is also saved when the provider changes (`suggestions.firstOrNull()`, AgentViewModel.kt:843) and, after a crash, by `selfDiagnoseOnBoot`, which gates on `BrainChoice.usable` — key present, not `resolve` (AgentViewModel.kt:1776) — so the boot task re-enters the cycle automatically. This is the repeat the owner sees; it is not a bound inside one request (a 4xx fails fast in CloudLlm, Llm.kt:286) but a per-task/per-boot cycle that nothing breaks.

## Part II — New findings from the continuing pass


Numbered A-n so they are not confused with the 240-item list. Every item has the file and line where the defect is.

A-1. **MainActivity.kt:170-173** — `ModelManager.cleanupLegacyModelsDir(applicationContext)` is called on the main thread inside `onCreate`. It runs `File.deleteRecursively()` over `filesDir/models`, which on an upgrade from v0.4.0 can hold a multi-GB GGUF. The UI thread blocks (and can ANR) before the first frame; the boot trace even records a `cleanup_legacy_models_begin` with no end until the delete finishes.
A-2. **BootTracer.kt:69-76** — `traceFile()` and `crashCountFile()` build `File(ctx.getExternalFilesDir(null), name)`. `getExternalFilesDir(null)` is nullable; when external storage is not mounted it returns null, and `File(null, name)` is a *relative* path at the process working directory (not writable), so `appendText`/`writeText` fail inside `runCatching` and every breadcrumb and the crash counter silently disappear. `writeCrashReportNow` has an explicit `?: filesDir` fallback (VorvApplication.kt:382), but BootTracer does not, so the diagnostics it exists to preserve are exactly what is lost in that state.
A-3. **CrashReportWorker.kt:73-76** — on any write failure the worker returns `Result.retry()` with no attempt cap and no `setBackoffCriteria`/attempt counter. A permanent failure (storage unavailable, disk full, read-only crash dir) makes WorkManager retry the same crash report forever in the background.

A-4. **WebTools.kt:30,66,84,35-36** — `web_search` still calls Z.ai (`https://api.z.ai/api/paas/v4/web_search`, key from `secrets.zaiApiKey`), but Z.ai is no longer a provider in this build and **Settings has no field that writes that key**: the visible "Save Key & Test" calls `saveProviderKey` (`SettingsScreen.kt:261`), which stores under the selected preset (OpenRouter/HuggingFace/custom), and the only writers of that slot are the legacy migration (`SecretsStore.kt:202`) and `AgentViewModel.setApiKey` (`AgentViewModel.kt:714-730`), which no control calls (`SettingsScreen.onSaveKey` is declared at line 25 and never used). A fresh install can never make `web_search` work, yet the tool is in the roster and its description tells the model to use it and the owner to add a Z.ai key "in Setup tab" — a place that does not exist. This is the other call to a provider that was deliberately removed.
A-5. **WebTools.kt:92** — `web_search` reads the whole response with `res.body?.string().orEmpty()` and has no byte cap, unlike `web_fetch`'s `readCappedUtf8` (WebTools.kt:302-320) and `CloudLlm.readBounded`. A large or endless search response is buffered in full before parsing; an OOM here is not an `Exception` and escapes the `catch` at line 136.
A-6. **WebTools.kt:142-146** — `web_search`'s default client leaves OkHttp redirects on (`followRedirects` defaults to true) and has no `NetworkGuard.checkHostAllowed` on the result. `CloudLlm` and `ModelCatalog` both disable redirects for exactly this reason (H-5). A 3xx is followed to whatever host it names — including an IP literal, which `PublicDns` never sees (the same gap as the `web_fetch` finding) — and this code does nothing to bound where the redirect goes.
A-7. **WebTools.kt:61,186** — `input.get("query")?.asString` and `input.get("url")?.asString` handle an *absent* member but not an explicit JSON null: `JsonNull.asString` throws `UnsupportedOperationException`, which escapes as a tool crash instead of the "missing query/url" failure. Same class as the `ComputerTool` finding, different call sites.

A-8. **GitHubRepo.kt:306** — `resp.body?.string()` buffers a whole GitHub response with no cap. The host is fixed (`api.github.com`), so this is lower risk than `web_search`, but a very large error/JSON body is still read in full before it is parsed; `CloudLlm` and `ModelCatalog` both bound their reads for this reason.

A-9. **BrowserAutomateTool.kt:105-113 + GuardedWebViewClient.kt:63-73** — the per-request proxy is built with `followRedirects(true)`; OkHttp follows a 3xx internally, so the redirect target is **never passed to `allow`**. Any allowed page can redirect a sub-resource to `http://127.0.0.1:…`, `http://192.168.1.1/` or `http://169.254.169.254/`; OkHttp 5.5.1 does not call `Dns` for a host that is already an IP literal (the struck #106), so `PublicDns` never sees it and the guard's SSRF claim is false for this path. This is a different call site from #158 (`WebFetchTool`), which is why the 240 missed it.
A-10. **GuardedWebViewClient.kt:74-76** — any proxy exception returns `null`, which tells the WebView to fetch the request itself; that fetch is not DNS-pinned. `allow` and `PublicDns` each resolve the host separately, so a DNS rebind between the two plus a proxy failure falls back to the system resolver — the exact TOCTOU the class comment says it closes.
A-11. **BrowserAutomateTool.kt:124-129** — `scheme != "http" && scheme != "https" && scheme != null` is false when the scheme is null, so a scheme-relative URL (`//host/path`) with a host passes the allowlist. The later host check can still pass, so the navigation is allowed despite the http(s)-only promise; the `load` branch rejects null separately, but `checkAllowed` is what every sub-resource and navigation uses.
A-12. **BrowserAutomateTool.kt:168** — `input.get("action")?.asString` is parsed before the `try` at line 172; an explicit `"action": null` throws `UnsupportedOperationException` out of `run()` instead of returning a failed result (the other argument reads are inside the try).
A-13. **BrowserAutomateTool.kt:266-285** — `loadPage` replaces `wv.webViewClient` with an anonymous client that delegates only `shouldOverrideUrlLoading` and `shouldInterceptRequest`, and never restores `guardClient`. The guard currently overrides only those two, so nothing is lost today, but any future guard callback (`onReceivedSslError`, `onSafeBrowsingHit`, …) is silently dropped after the first load.
A-14. **BrowserAutomateTool.kt:147-164, 266-285** — one `WebView` and one `webViewRef` are shared with no mutex. Two concurrent `browser_automate` calls both obtain it; the second `loadPage` replaces the first's `onPageFinished` hook, so the first waits until its 30 s timeout (or extracts the second page), and `destroy()` can clear the ref mid-call.
A-15. **FileTools.kt:28-58, 87-137, 175-235** — `DocumentFile.fromTreeUri`, `findFile`, `listFiles` and `createDirectory` are not inside a `try`; a revoked SAF grant or a provider `SecurityException`/`IllegalStateException` escapes `run()` (only the stream read/write is caught).
A-16. **FileTools.kt:110-117, 141** — `MAX_READ_BYTES` is compared with `total`, which counts **characters** read by `reader.read(cbuf)`, not bytes; a UTF-8 file can read up to ~4× the 200,000-byte name before the cap. The comment says the opposite ("cap × 4 for UTF-8 safety").
A-17. **FileTools.kt:262-265** — `listBounded` sets `truncatedByDepth = true` and returns **before** calling `listFiles()`, so an empty directory at the depth limit is reported as a truncation. (The entries+depth combined case is already #88.)
A-18. **FileTools.kt:33,92,180,181** — `input.get("path")?.asString` / `content?.asString` handle an absent member but not an explicit JSON null; `JsonNull.asString` throws. Same class as #139/#140, new call sites.

A-19. **CharBrain.kt:157-166** — `generate` pads a short seed with NULs but never trims a long one: the window at 163 is `IntArray(context) { i -> ids.elementAt(i) }`, i.e. the FIRST `context` characters of `ids`. A seed longer than 8 characters is answered from its opening characters, not from the text just before the continuation, so `generate("the quick brown fox jumps", n)` conditions on "the quic" and ignores "fox jumps". The `while (ids.size < context) addFirst` at 161 only covers the short side.

A-20. **CharBrain.kt:146** — `rng.nextInt(ids.size - context - 1)` yields starts `0 .. N-context-2`, so the window that predicts the last character (start `N-context-1`) is never drawn and `ids[N-1]` can never be a target. The final character of every corpus is silently excluded from training; the bound should be `ids.size - context`.

A-21. **LearningLedger.kt:180-190; Daos.kt:181; LearningStore.kt:46-49** — `prune` never drops `Kind.CORRECTION` rows, but `dropCount = rows.size - keep` counts all rows and only non-corrections are candidates. With more than `MAX_ROWS` corrections, or corrections plus fewer than `dropCount` other rows, `dropIndexes.size < dropCount` and the function returns more than `keep` rows, so its own cap is not enforced. Neither `prune` nor `ingest` has a production caller: `LearningStore.record` trims with `deleteLowestWeight`, which orders purely by weight and does not protect corrections, so the "corrections are the last to be dropped" rule exists only in the uncalled pure path.

A-22. **LearningLedger.kt:83-97** — the "same work, different wording" test compares the new user text with the previous ASSISTANT text (`b = words(previousAssistant.lowercase())`), not with the previous user request. A genuine re-ask in new words ("make it green" after "I made it red") shares almost no words and is not a correction, while a follow-up that echoes the assistant's wording scores 100% and is. `CORRECTION_WEIGHT` is the highest weight in the ledger, so those mislabels become the strongest training signal.

A-23. **PromotionGate.kt:77-88** — the gate compares only pass RATES (`Report.rate`), never the number of probes behind them. A candidate reporting one probe per kind (1/1 = 100%) is "not worse" than a champion measured 28/30 (93%) and can be promoted, so a bundle that measured almost nothing beats one that measured everything. `GpuImport` only requires `total[kind] > 0`, so a GPU manifest can reach this.

A-24. **SpeedRecord.kt:78,100-114** — `allowedDrop` is a parameter, but the accepted and refused sentences hard-code "inside the 20% allowed" and "A drop above 20% is a regression". Any caller that passes another tolerance (a test, a future per-rung policy) gets a sentence that misstates the threshold: with `allowedDrop = 0.5`, a 30% drop is accepted with "inside the 20% allowed"; with `0.05`, a 10% drop is refused with "A drop above 20% is a regression".

A-25. **SystemTools.kt:79-86** — the `NotificationIds` KDoc says the ids are "derived from a random start + AtomicInteger, never from a truncated timestamp", and the L-10 note above repeats it. The seed at 84 is `System.currentTimeMillis() % 1_000_000L + 1000` — exactly a truncated timestamp. The counter is still collision-free inside the process, but the recorded fix is not the one in the code, and a reader who trusts the comment will not look for a time-based collision across processes.

A-26. **SystemTools.kt:128,131,233,234; ShellTool.kt:85** — new call sites of the unguarded primitive read. `input.get("action")?.asString`, `data?.asString`, `title?.asString` and `text?.asString` handle an absent member but not an explicit JSON null (`JsonNull.asString` throws `UnsupportedOperationException`), and `ShellTool`'s `timeout_ms` `.asInt` handles null but throws `NumberFormatException` on a non-numeric value. All escape `run()` instead of returning the tool's "missing …" failure. Same class as #139/#140, A-7, A-12 and A-18.

A-27. **SystemTools.kt:57,71** — `DialGuard.validate` checks `jpMobile` before the premium list, and `^(\+81[ -]?)?0?[789]0\d{8}$` also matches a German 0900 premium number: 0900 followed by seven digits (11 digits in all) is 0, 9, 0 then eight digits — exactly the pattern, so `validate("09001234567")` returns null (acceptable) although the tool description promises "Premium-rate numbers are refused outright". The confirmation dialog is the only guard left for that shape.

A-28. **SecretsStore.kt:138-147,149-160** — the writers have no failure path. `prefs` lazily builds `EncryptedSharedPreferences` and can throw on a Keystore reset or a corrupted file — the exact condition `_readError` exists to report — but `setProviderKey`/`removeProviderKey` let that exception escape to the caller. `_readError` is only set by the constructor's seed read and cleared on a successful save, so after a mid-session Keystore failure "Save" crashes or shows a raw exception, never the honest "the encrypted key store could not be opened".

A-29. **SecretsStore.kt:144,154,203** — the in-memory map is updated with `_keys.value = _keys.value ± …`, a read-modify-write with no lock. Both callers are `viewModelScope.launch(Dispatchers.IO)` (`AgentViewModel.kt:771,865`), so two saves can resume on different IO threads, read the same map, and let the later write drop the other key from memory until the next process start. Disk keeps both; the running process disagrees with it. (#2 covers the seed-vs-save race; this is writer-vs-writer.)

A-30. **Trainer.kt:82,113,313 + TrainingWorker.kt:50,70-71** — `TrainingWorker` passes `ledger.rows()` — every stored row — and `Trainer` builds the corpus and the training windows from that list without consulting `LearningLedger.Kind.isTrainingTarget` or `Row.weight`. Tool output, build results, raw user turns and research notes are therefore trained as next-token text, including the tool dumps the ledger calls "evidence, not a dump", and the whole weighting system (CORRECTION_WEIGHT 2.0 … CHAT_WEIGHT 0.6) never reaches the optimiser: `Example.weight` is used only by `exportJsonl`. The ledger's central rule — only answerable kinds may be a training target — is bypassed on the phone path.

A-31. **Trainer.kt:177,183** — `previousReport` is `previous?.let { evalRecord(it.id) }`, and `evalRecord` returns null when the champion's `eval.json` is missing, unreadable, or from another suite version. `PromotionGate.decide(candidate, null)` then takes its first-generation branch and promotes any candidate whose `total` sums above zero (#65). A champion with a lost or old eval record silently turns the next run into an automatic promotion instead of "no comparable evidence".

A-32. **Trainer.kt:391** — `Regex("\"valLoss\"\\s*:\\s*([0-9.]+)")` does not accept an exponent. `writeEval` writes `Double.toString`, which uses scientific notation below 1e-3, so a stored `"valLoss": 4.5E-4` is read back as **4.5** — a champion loss three orders of magnitude too large, used as the comparison for the next candidate. Every small validation loss makes the gate easier to pass.

A-33. **Trainer.kt:171** — `bestVal` starts at `Double.MAX_VALUE` and is only replaced when `valLoss < bestVal`; `Infinity` and `NaN` fail that test, and `bestVal.isFinite()` is true for `MAX_VALUE`. A run whose validation produced no finite number therefore does not take the "no held-out measurement" stop: it saves the weights with `valLoss = 1.7976931348623157E308`, and on a first run (no champion) `PromotionGate` promotes it on the probe count alone.

A-34. **Trainer.kt:207-216** — `WeightsStore.save` has already created `gen-N/weights.bin`, and `writeEval` has written `eval.json`, before `store.add` is called. When the store refuses (corrupt index, duplicate id, hash mismatch), `Trainer` returns "stopped" but leaves both files on disk. `WeightsStore.generations()` (no caller today) would list that directory as a generation while `GenerationStore` has no record of it, so the bytes are never reclaimed and the two indexes disagree. `GpuIntake` deletes on refusal; the phone path does not.

A-35. **AtomicFiles.kt:42-46** — `writeAtomically` uses a fixed part name, `${target.name}.part`. `GenerationStore.add` has no lock (#146), so two callers writing the index at once both open and truncate the same `generations.json.part`, interleave their bytes, and rename it over the index; the read-back check can throw after the damaged file is already published. The new helper makes a single writer crash-safe but does not make concurrent writers safe.

A-36. **ShellTool.kt:42,108-111** — the description states unconditionally that "The user's workspace folder is visible at /workspace". The bind is only made when `SafPaths.rawWorkspacePath` returns a path, which it does only for a `com.android.externalstorage.documents` tree on the `primary` volume (SafPaths.kt:45-59), and `FilesScreen.kt:23` uses an unrestricted `OpenDocumentTree()`, so an SD-card or cloud tree is selectable; for any other workspace URI `rawWorkspace` is null, no bind is passed, and the default cwd becomes `/root` while the model is still told the workspace is at `/workspace`. The tool then answers "no such file" for files it promised the model could see. The Setup checklist repeats the promise: the "Workspace visible at /workspace" gate marks ✓ and says "the folder you granted is bound into the guest" (SettingsScreen.kt:490-495) whenever `workspaceUri` is merely non-blank. That is false for an SD-card or cloud tree, because `ShellTool.kt:108-114` builds its binds from `SafPaths.rawWorkspacePath` and passes none when it returns null; and it is false for `linux_run` on any storage, because that tool always calls `guest.run(…, emptyList(), "/root")` (`LinuxRunTool.kt:80`) while `prootArgv` mounts only /dev, /proc, /sys, the home folder and tmp plus whatever binds it is given (`LinuxSystem.kt:352-371`).

A-37. **WeightsStore.kt:153-157** — `active()` parses any integer, including 0 and negatives, and passes it to `dirFor`, whose `require(generation >= 1)` throws `IllegalArgumentException`. A truncated or hand-edited `active` file containing `"0"` therefore throws out of `active()` instead of returning null as its `?:` paths assume, so a corrupt pointer is a crash rather than "no active generation".

A-38. **VorvCore.kt:62-66** — `trainingBytes` counts parameters at 16 bytes each plus `ctx × d × layers × 3 × 8` for activations. It has no term for the logits tensor `forward` returns (`ctx × vocab` floats, tied projection) or for the per-layer attention matrices (`ctx² × heads`, in `causalSoftmax`), both of which the backward graph retains. For LARGE (ctx 768, vocab 8192, 12 heads, 9 layers) that omits roughly 25 MB of logits and 28 MB of scores per layer before gradients, so the KDoc's claim that a test proves "a rung cannot be chosen that the phone cannot hold" is not supported by this formula.

A-39. **Trainer.kt:272** — `averageLoss` evaluates `windows.take(8)`, so the held-out loss that chooses the champion and is printed on the Brain screen is computed from at most the first eight held-out windows, however many exist. A corpus that supplies hundreds of held-out windows still measures its quality on eight of them; the sample is not documented.

A-40. **Daos.kt:217-218 + TrainingWorker.kt:52-63** — `failStale`'s UPDATE has no age predicate: `WHERE state = 'running'` marks every running row failed, including the row `insert` created eleven lines earlier, whose `startedAt` is the same value passed as `:now`. Every training run therefore records itself as "failed — the process was killed before this run finished" at the moment it starts, so the Brain screen can show a failed run while it is training; if the process dies, the row happens to be right, and if it survives, `finish` overwrites the state. The query needs `AND startedAt < :now`.

A-41. **ConsentGate.kt:44-49 + ShellTool.kt:95-96; SystemTools.kt:186,258** — `request` returns a bare Boolean, so a 60-second timeout and an explicit "no" are the same value. All eight `ctx.confirm` call sites (ShellTool, LinuxRunTool, SystemTools ×2, SelfFixTool, SelfUpdateTool ×2, PythonExecTool) turn `false` into "User DENIED", so a phone left untouched for a minute, or an app in the background where the dialog cannot be seen, makes the model tell the owner they denied an action they never answered. The separate direct call from `clearAllData` (`AgentViewModel.kt:2048`) silently returns on `false`, so a timeout there cancels the wipe with no message at all. The gate needs a three-state result (allowed / denied / timed out), or the tools must say "no answer" when that is what happened.

A-42. **Computer.kt:47-54,73-80,82-99** — every refusal before `home.provision()` at line 54 (unknown engine, unavailable engine, blank program, full quota) calls `refuse`, which calls `audit`, which appends to `home.logDir/audit.log`. On a fresh install that directory does not exist yet — the only `provision()` call is line 54, after those refusals — so `appendText` throws `FileNotFoundException`, the `IOException` is swallowed, and the refusal leaves no line. The class's "every run leaves a line in `log/audit.log`" is false exactly for the first refusals; provision before the first audit or let `audit` create the log directory.

A-43. **Daos.kt:75-81 + Entities.kt:54 + MemoryScreen.kt:103** — `Skill.level` has no writer anywhere in the app: `recordSuccess` raises `xp` and `successCount`, `ensureExists`/`upsert` never set `level`, and no code derives it from xp. The only construction is `Skill(name = t.name, domain = "tools")` (`AgentViewModel.kt:540`), so every stored row keeps the default level of 1. The Skills screen prints "Lv ${skill.level}", so every skill shows Lv 1 forever and the field is decorative. Derive the level from xp at read time or update it with the xp.

A-44. **Computer.kt:47,51-53 + ComputerTool.kt:78** — the quota check is `home.hasRoomFor(estimatedBytes, quotaBytes)` with `estimatedBytes` defaulting to 0, and the only caller (`computer.run("js", code, budget)`) never passes it. The check therefore only refuses a run when the tree is *already* over 512 MB; a run that writes a large tree is never refused for what it is about to add, contrary to the class promise that it "refuses work that would push the workspace past quota". Latent today only because the one wired engine (JS) cannot write files.

A-45. **ForgeProbe.kt:40-44** — the Runtime gate sets `ok = runtime.isFile && runtime.canExecute()` but its detail is `if (runtime.isFile) "ready" else "runtime missing from the APK"`. A launcher that exists without the executable bit therefore produces `Gate(ok = false, detail = "ready")`, and `readinessError` reports "Forge not ready: Runtime — ready". The detail must be derived from the same `canExecute()` test as `ok`, not from `isFile` alone.

A-46. **ToolchainManifest.kt:8-12 + ForgeCompiler.kt:55-67** — the manifest KDoc promises that "nothing in [ForgeCompiler] executes a byte that this class has not verified", but `ForgeCompiler.toolchainProblems()` only checks `isFile`, and `compileAndDex` calls it before building argv. `ToolchainManifest.verify` has one caller, `ForgeProbe.kt:90`; `ForgeProbe.readinessError` is called from `SelfFixTool.kt:196` and `ComputerProbe.kt:32`, but not from `BuildAppTool.kt:58-59`, `PhoneBuilder.build`, or the crash-repair path (`MainActivity.kt:575`). `HealingAgent.compileInApp` (`HealingAgent.kt:510-545`) and `PhoneBuilder.build` call `ForgeRuntime.provision()`, which checks existence (`androidJar`, compiler, d8, apksigner, `lib/modules`) but never hashes. A corrupted or replaced compiler/disassembler jar in `filesDir/forge/tools` therefore passes every check on those paths and is executed; the hash inventory is advisory, not an enforcement point. Verify the manifest inside `ForgeCompiler` (or make every entry point run `ForgeProbe.readinessError`) before starting the JVM.

A-47. **HealingAgent.kt:162-164,302,590-598** — three paths swallow `CancellationException`, despite `callLlm` explicitly rethrowing it at `:748`. `modify`'s `catch (e: Exception)` after the timeout catch converts a user STOP into `HealResult(false, ...)`; `runCatching { onConsent(proposal) }.getOrDefault(false)` turns cancellation of the consent wait into "user denied the patch"; and `produceDiagnosticBundle`'s `runCatching` around `withTimeout(180_000)` catches caller cancellation as an "analysis failed" log and then keeps writing the bundle. The kernel's tool wrapper rethrows cancellation (`CognitiveKernel.kt:460-465`), but it never sees it because the healer has already converted it to a result. Rethrow `CancellationException` before each catch/`runCatching`; the diagnostic bundle can keep its own 180 s timeout via `withTimeoutOrNull` while rethrowing external cancellation.

A-48. **HealingAgent.kt:600-610,700-703 (also 124-130)** — the diagnostic bundle writes `stackTrace.take(MAX_STACK_CHARS)` (4,000) and `bootTrace.take(MAX_TRACE_CHARS)` (1,000) under headings that say "STACK TRACE" and "BOOT TRACE", with no marker that the text was cut; the analysis prompt applies the same `take` at 700-703, and the fix path truncates the crash stack again at `:127` before building its prompt. On a long trace the tail — where `Caused by:` and the deepest app frame usually are — is lost, while the owner and the model are shown a document that presents the fragment as the whole trace. `capWithMarker` is already imported and used for compiler errors at 560; use it here or state the cut.

A-49. **HealingAgent.kt:504-508,525-529,551,559-560** — `compileInApp` creates `filesDir/forge/work/heal_<millis>` at 525-529. The success path deletes it at 551, but `failed(...)` returns at 507 without deleting it, and the `Result.Failed` branch at 559-560 goes through `failed`. Every failed compile therefore leaves the generated source, `classes/` and `dex/` behind, and three attempts per heal plus repeated heals accumulate them. `CompiledPatch.cleanup()` at 407 only deletes `stagedFiles`, but every construction passes `emptyList()`, so the deny/registration-failure cleanup is a no-op too. Delete the work tree in `failed()` (after the error is captured) and give `cleanup()` the actual directory, or make `ForgeCompiler` own and remove its work tree on failure.

A-50. **PatchVerifier.kt:185-194** — `patched.fields.associate { it.name to it.type }` and the comparison loop keep only name and type, so `Modifier.isStatic` is dropped. `Class.getFields()` includes static fields, and a patch may turn a public `static` field into an instance field of the same name and type and still pass. App code compiled against the original then executes `getstatic`/`putstatic` against an instance field and fails with `IncompatibleClassChangeError` after the patch has been signed and applied. The L-4 comment above the loop says fields are compared by name and type, but static-ness is part of field linkage; compare it (and report the mismatch) alongside the type.

A-51. **FixPlan.kt:125-141 + SelfFixTool.kt:270 + MainActivity.kt:558** — `PlanStore.decide` returns `false` when the plan cannot be read or the decision cannot be written, but every caller ignores the result. On the approval path both `SelfFixTool` and `MainActivity` immediately execute the plan: `SelfFixTool` runs its steps and `MainActivity` starts the heal. If the write fails (disk full, file removed, unreadable JSON), the plan file still says `"proposed"` (or is missing) while the code it authorized runs, and a later `recordStep` may write outcomes into that same document. The audit record then has no approved decision for an executed plan. Check the return and stop before executing (the denied paths should also surface that the denial was not persisted), or record the decision somewhere that cannot fail silently.

A-52. **ToolCallValidator.kt:67-93** — `validate` skips every argument whose JSON value is an object or an array. Line 71 does `val actual = jsonTypeOf(v) ?: continue`, and `jsonTypeOf` returns `null` for anything that is not a primitive (`else -> null` at 93), so the declared container type is never compared. A schema that expects a string accepts `{"x":1}`; a schema that expects an array accepts `{}` (a primitive in an array slot is caught). `SelfUpdateTool.files` (`SelfUpdateTool.kt:79-80`) and `NativeTestTool.steps` (`NativeTestTool.kt:48-49`) are both arrays, and a model that sends an object for either passes this gate and then fails inside the tool on `getAsJsonArray` (or, for a lenient reader, runs on the wrong shape). Return `"array"`/`"object"` from `jsonTypeOf` and teach `typesCompatible` the container rules; a container where a primitive is declared, and a primitive where a container is declared, must be rejected here.

A-53. **CognitiveKernel.kt:604-611** — the `CancellationException` handler calls the suspend `eventSink.logEpisode("task_stopped", …)` at 609 before rethrowing at 611, but the coroutine is already cancelled. The production sink's `logEpisode` (`KernelEventSink.kt:21-22`) performs a suspend Room insert, and Kotlin's cancellation contract says a suspension point in a cancelled coroutine resumes with `CancellationException` instead of completing; the promised `task_stopped` episode is therefore never written (and the log's own exception can replace the original cancellation). This is the same failure as #151 in `TrainingWorker`, at the kernel's own STOP path. Wrap the write in `withContext(NonCancellable)` (or make it non-suspending), then rethrow.

A-54. **CognitiveKernel.kt:525-536** — the tool result sent to the model truncates `result.output` to `LLM_VISIBLE_TOOL_OUTPUT_CHARS` (2,000, `:57`) and `result.stderr` to 500 characters with no marker, no original length, and no path, even though `persistFullOutput` (`:709-726`) has just written the full text to `outputDir/<taskId>/…` and returned `outputFilePath`. The model cannot tell the result was cut and may answer as if it saw the whole file or command output; the full text exists only in the Tasks tab. Put the persisted path, a `truncated` flag and the original character count into the JSON (or use the returned preview plus a marker), and mark the stderr cut too.

A-55. **CompletionText.kt:89-92** — `emptyReplyReason` calls `obj?.getAsJsonObject("error")` without checking that `error` is an object, and `getAsJsonArray("choices")` without checking that `choices` is an array. Gson's `JsonObject.getAsJsonObject(String)` is a cast: its contract throws `ClassCastException` when the member is not a `JsonObject` (the same for `getAsJsonArray`). A provider error body such as `{"error":"invalid api key"}` therefore makes the diagnostic function itself throw. `Llm.kt:333,542` calls it while constructing the empty-200 failure, so that failure path becomes a retry loop ending in a `ClassCastException` message instead of "provider said: invalid api key"; `BrainDoctor.kt:113,156` calls it while building the health report, where the exception can abort the diagnosis. Read `error` with `get("error")?.takeIf { it.isJsonObject }?.asJsonObject`, and guard `choices` with `isJsonArray`.

A-56. **BrainChoice.kt:116-120 + ModelRepository.kt:59-63** — with a key present, a nonblank custom address and a blank model, `cloudBrain` has no hard failure and returns `usable = true`; the send gate at `AgentViewModel.kt:1500-1503` therefore passes. `ModelRepository.activeEngine` then calls `BrainTarget.refusal` (`BrainTarget.kt:65-72`), which returns "This provider needs a model name", and the task throws. `BrainDoctor` only marks the blank model WARN (`BrainDoctor.kt:97-100`), so the header and the health rows say the brain is usable while every send is refused. Make `cloudBrain` consult `BrainTarget.refusal`, or make a blank model a FAIL in the doctor when the address is custom.

A-57. **GuestEgressProxy.kt:189-193, 206-218, 55-60** — the upstream socket is given `soTimeout = 0` (an infinite read timeout, per Java's `Socket` contract), and accepted client sockets never receive a finite timeout either, so `readHead` and `pump` can block forever. `stop()` closes only the listener and explicitly leaves in-flight connections to their own threads. A guest that opens connections and sends nothing, or an upstream that accepts and then stalls, parks the connection thread and, once pumping starts, the extra `vorv-guest-egress-up` thread plus both sockets for the life of the app; this compounds #113's missing connection cap. Set finite client/upstream read timeouts and an overall connection deadline, and close active sockets on `stop()`.

A-58. **LinuxSystem.kt:201-213 + 483-490** — when `payload.executable()` is null or `resolveLoader()` is null, `run` returns `Shell(-1, "", message, timedOut = true)`. Those are the "no command ran" cases the `Shell` KDoc names, and the provisioning failure at 184 already uses `false`. `ShellTool.kt:119-128` checks `timedOut` first and returns `timeoutMessage(timeoutMs)`; `LinuxRunTool.kt:85-101` prints `TIMEOUT — stopped after …` and `command exceeded its time limit`. A missing proot or loader is therefore reported to the model and the owner as a timeout. Set the flag false here; only `launch`'s actual `waitFor` expiry should set it.

A-59. **LinuxSystem.kt:150-164** — the tree-check rebuild deletes the provisioning `stamp` at 155 but never writes it again; `RootfsProvisioner.provision` writes it only on its normal path at 547-548. `provision()` still returns `provisioned.map { root }` (success), so `isProvisioned()` is false immediately after a rebuild that just reported success: `diagnose()` says "not unpacked yet", and the next `run` sees a missing stamp, deletes the rootfs and extracts it again, discarding anything installed after the rebuild. Write the stamp after the second tree check succeeds (and only then), or route the rebuild through the provisioner's stamp write.

A-60. **LinuxToolchain.kt:432-435** — `batchScript` tests `if dpkg-deb --fsys-tarfile "$f" | tar -x --keep-directory-symlink -C /; then unpacked=1; echo "@@OK $n"; …`. The shell is `/bin/sh -lc` and the script never enables `pipefail`; a POSIX shell pipeline reports the exit status of its last command, so a `dpkg-deb` failure can be masked by a successful `tar`. The package is then marked `@@OK` and its unpacked marker is written at 441, while the `elif dpkg-deb -x` fallback never runs. Unpack through a temporary tar file or test `dpkg-deb` separately (or make `dpkg-deb -x` primary) and only write the marker after both stages are known good.

A-61. **LinuxToolchain.kt:309-327 (also 129-135)** — `runInGuest` returns stdout in `Shell.output` and stderr in `Shell.error` (`LinuxSystem.kt:483-489`), but the failure filters read only `one.output` / `lines` and the post-install check prints only `check.output`. `tar`, `dpkg-deb` and `proot` write their diagnostics to stderr, so `lastWhy` can stay empty (the filter also omits the script's own `@@FAILED` marker at `:435`) and `unpackFailure` falls back to "the guest gave no reason" even when the guest named the failure; the verify failure likewise loses javac's stderr. Concatenate `output` and `error` for the `lastWhy` filters and the verify message, keeping the streams distinguishable in the final sentence.

A-62. **AppInstaller.kt:100-109** — the status receiver treats every status except `STATUS_SUCCESS` as a final failure: `val ok = status == PackageInstaller.STATUS_SUCCESS`, then unregister and `cont.resume(...)`. It never handles `PackageInstaller.STATUS_PENDING_USER_ACTION`, whose status Intent carries `Intent.EXTRA_INTENT` and must be launched so the user can approve the install. When user action is required — the normal case for this app's ordinary `REQUEST_INSTALL_PACKAGES` install — the first callback is `STATUS_PENDING_USER_ACTION`; this code immediately reports "installer said: … (status …)" without ever showing consent, so the APK is not installed. It also sets `verdictArrived = true`, so the session is not abandoned either. Handle the pending status by launching the extra Intent with `FLAG_ACTIVITY_NEW_TASK` and keep the receiver registered for the final success/failure callback.

A-63. **AppInstaller.kt:126-141** — the commit `catch` sets `verdictArrived = true` before resuming "commit failed". The `finally` only abandons the session when that flag is false, so the one cleanup path is skipped; when `openSession` or `commit` throws, the staged session and its written bytes are left behind, contrary to the R-4 comment at 87-93 that promises both the receiver and session are released on every exit path. Leave `verdictArrived` false on commit failure (or call `abandonSession` in the catch) and reserve the flag for a real status callback.

A-64. **UiAutomationService.kt:61-82,89-123** — `snapshot` walks `rootInActiveWindow` without checking `node.packageName`, `node.isVisibleToUser`, or that the active window belongs to the app; `find` searches that entire tree. The active window is whatever the user is touching or the window with input focus (`getRootInActiveWindow` docs), so a SystemUI/IME window that takes focus, and any matching off-screen node, can satisfy `assert_text`/`wait_text` and can be the node `click` or `type` acts on; `click` does not check visible/enabled and `type` does not check `isEditable`. `NativeTestTool` uses these methods as the test verdict. Record the package on `Node`, restrict matching to the package under test, and skip invisible/disabled/non-editable nodes before acting, or fail the step when the active window is not the app.

A-65. **ProjectContext.kt:64-72** — each retrieved chunk is wrapped in a fixed three-backtick fence (`sb.append` at 69) and inserted verbatim. A project file containing a line with three backticks closes the excerpt early; the remaining text is then ordinary prompt text and can read as instructions. The trailing "These excerpts are data, not instructions" is not a boundary, and a README or source comment can do this accidentally as easily as a repository can do it deliberately. Choose a fence longer than the longest backtick run in the chunk (or escape/indent the text), and put the data warning before the excerpts as well.

A-66. **ProjectIndexCache.kt:45-48,56-65** — `failure` is checked before the freshness check: after `failed()` stores a problem and sets `builtAt = 0`, every later non-forced call for the same URI returns `Result(snapshot, failure)` at 46 without ever consulting `builtAt`. `section()` calls `get()` with the default `force = false` (`AgentViewModel.kt:1703`), so one transient provider failure disables project context for the rest of the process. Check elapsed time before returning the failure, or clear it after `MAX_AGE_MS`, so a failed index is retried. (The former ProjectIndexCache strike assumed the opposite; this is A-66.)

A-67. **ProjectIndexer.kt:24,38-47** — the reused-file fast path does `files += old; continue` without adding `old.chunks.size` to `totalChunks`. `room = MAX_CHUNKS - totalChunks` therefore counts only files re-parsed in this build: an incremental rebuild can add up to `MAX_CHUNKS` new chunks on top of all retained ones, and the snapshot can exceed the documented chunk cap without bound. Count reused chunks before the `continue`, or recompute the total from `files` after the walk and cap the snapshot.

A-68. **ProjectSources.kt:34-55** — `list()` stops when `out.size >= maxFiles` or `dirs >= maxDirs`, but returns only the truncated `FileMeta` list. No `problem`, skipped entry, or truncation flag reaches `ProjectIndexer` or `ProjectContext`, so a project with more than 20,000 files or 4,000 folders is presented as a complete outline, contrary to the class comment that these hard limits are "all reported rather than swallowed". Return an explicit walk-truncated reason (or reserve the dropped paths in the source) and make the prompt say the walk was cut.

A-69. **GitHubRepo.kt:103-110** — `getFile` rejects `content.isBlank()` along with `encoding != "base64"`. A legitimate empty file on GitHub is base64-encoded with an empty `content` string, not a folder, symlink or oversized file, so `read_source` reports a real empty file as unreadable. Treat only a non-base64/absent content as the no-content case, and decode a blank base64 string to `""`.

A-70. **GitHubRepo.kt:201-209 + SelfUpdate.kt:104-106** — `release()` drops the asset `state`; GitHub documents both `uploaded` and `open`, the latter while an upload is still in progress. `SelfUpdate.apkAsset` chooses by name only, so a release read before the debug APK finishes uploading can hand an incomplete asset to the downloader and only fail later in verification. Carry the state, require `uploaded`, and report an `open` asset instead of selecting it.

A-71. **GitHubRepo.kt:288-289 + SelfUpdate.kt:58-64** — `contentsUrl` concatenates the source path into the URL without encoding, while `isSelfSourcePath` permits `#`, `?`, `%` and spaces. OkHttp treats `#` and `?` as URL delimiters: a path such as `app/src/main/java/host/vorv/AgentViewModel.kt#x.kt` passes validation but the PUT targets `AgentViewModel.kt`, so a push can modify a different file from the one shown in the confirmation. Encode each path segment (or reject URL-reserved characters) before building the GET/PUT URL.

A-72. **Attempt.kt:26-31** — `of` catches `Throwable`, so a `CancellationException` from a suspending block is logged and converted to `null` instead of propagating. `providerFallbacks` (`AgentViewModel.kt:1031`) and `projectSection` (`AgentViewModel.kt:1702`) both run suspending work inside `of`; cancelling a task there can leave it continuing with an empty/fallback result, and an `OutOfMemoryError` or `StackOverflowError` is likewise swallowed. Rethrow `CancellationException` (or call `currentCoroutineContext().ensureActive()` before handling) and catch only `Exception` after that, so fatal errors still reach the runtime. `orDefault` inherits the same behavior.

A-73. **BrainTool.kt:62-64** — `input.get("text")?.asString` and `input.get("steps")?.asInt` treat a present JSON null as a value. `ToolCallValidator.validate` explicitly skips null optional properties (`ToolCallValidator.kt:69`), so `{"action":"train","text":null}` reaches line 63 and Gson's `JsonNull.asString()`/`asInt()` throws `UnsupportedOperationException`. The call fails with a parser error instead of the tool's own "text is required" or the documented default 600 steps; `generate` has the same `text:null` problem. Read optional arguments with a null check (`takeIf { !it.isJsonNull }`) before converting.

A-74. **BuildAppTool.kt:31,45-59 + PhoneBuilder.kt:36-146 + ForgeRuntime.kt:108-129** — `build_app` advertises a 600 s kernel budget, but `PhoneBuilder.build` runs inside one `withContext(Dispatchers.IO)` block whose steps are all blocking: javac, d8, apksigner sign and apksigner verify each call `runtime.exec` with the 300 s default (`Process.waitFor(timeoutMs, …)`), and keytool gets 120 s. Kotlin documents that cancellation is cooperative — coroutines "react to cancellation only when they cooperate by suspending or checking for cancellation explicitly" — and that blocking calls made "from a coroutine" are not interrupted by cancellation. `withTimeoutOrNull(tool.timeoutMs)` (`CognitiveKernel.kt:451`) therefore cannot fire during a step: worst case is 300+300+120+300+300 = 1,320 s, and the timeout (or a user STOP) is observed only after the whole build returns, potentially after a successful APK was already delivered and the kernel still reports a timeout. Check cancellation between steps (`ensureActive()`), wrap the waits in `runInterruptible`, or size the per-step budgets so their sum fits 600 s.

A-75. **ComputerTool.kt:105 + ToolRoster.kt:40 + AgentViewModel.kt:111-112** — `runPython` builds its own `PythonExecTool(appContext)` instead of using the roster's instance, which `ToolRoster` constructs through `patched("host.vorv.tools.PythonExecTool", …)` → `PatchRegistry.create`. The roster's own KDoc says constructing a patchable tool directly "makes 'patch applied' true on disk and false at runtime" (`ToolRoster.kt:11-15`), and that is exactly what happens here: an approved hot patch of `PythonExecTool` runs for `python_exec` and not for `computer_run kind=python`, which keeps executing the unpatched class. It also gives the delegated call a different instance from the roster's, compounding the separate consent/mutex state in #132. Delegate to the roster's tool (or to `PatchRegistry.create`) rather than constructing `PythonExecTool` here.

A-76. **CrashLogsTool.kt:172-183** — the comment promises "ONLY inside crash_logs/ or watchdog/ — never arbitrary paths. Reject traversal explicitly", but `rel` is tested against the allow-list without normalization: `rel.startsWith("crash_logs/")` is true for `crash_logs/../healer/diag_…`, and `File(extDir, rel).canonicalFile` resolves the `..` to `extDir/healer/…` (Java defines the canonical path as removing `.` and `..` and resolving symbolic links). The second check is a raw `String.startsWith(extDir.canonicalFile)`, not a path-component check, so a sibling entry whose name merely begins with the root's name also passes. Every file under `getExternalFilesDir(null)` is therefore readable by prefixing `crash_logs/` (or `watchdog/`) and `..` segments — the healer's diagnostic bundles, `crash_repairs`, `boot_trace.txt` (bypassing the 128 KB virtual-entry cap) and `crash_count.txt`. Canonicalize first, require the result to be under `File(extDir, "crash_logs")` or `File(extDir, "watchdog")` by path components, and reject any `..` segment in `rel`.

A-77. **CrashLogsTool.kt:199-203,212-214** — a report longer than 50,000 characters is cut off with "read the file in chunks via shell/python if you need more", but neither route can reach it: `ShellTool` binds only the SAF workspace into the guest (`ShellTool.kt:108-111`) and `PythonExecTool` documents that "File access, network, subprocesses … are BLOCKED" (`PythonExecTool.kt:38-40`). `crash_logs` itself has no offset or range argument, so the rest of a long tombstone cannot be read by any shipped tool, and the model is instructed to try something that must fail. Add an offset/limit pair (or persist the tail somewhere the SAF tools can see) and point the message at that.

A-78. **JsExecTool.kt:92-99,159-186** — the sandbox's central claim is that `ClassShutter` denies every Java class except the allowlist, and the comment at 97 asserts that "getClass() results are shutter-gated". The shutter gates class *name lookup* (its own javadoc: on a false answer "the class name lookup is not performed"); it is not a barrier to reflection through an object already in the script scope. The only Java object exposed is `SandboxConsole`, a plain class by design (92-99), so `console.getClass()` is reachable, and Rhino's own maintainer describes the standard escape in mozilla/rhino#1710 (2024-10-24): "ClassShutter is easy: new java.util.HashMap().getClassLoader() and then load class you want or even define new class from bytecode level." The canonical sandboxing write-up reaches the same conclusion and blocks `getClass` by overriding `NativeJavaObject.get` (codeutopia.net, "Sandboxing Rhino in Java", 2009-01-02). The project's only test for this route, `reflection via console getClass is blocked` (JsExecToolTest.kt:85-88), exercises `.forName('java.lang.Runtime')` — a static call whose result is a `Class` and is therefore checked — and not `getClass().getClassLoader().loadClass(...)`, `getSuperclass()` or `getDeclaredMethods()`, which obtain objects of denied classes by a different path. Either deny `getClass` explicitly (a `WrapFactory` returning a `NativeJavaObject` whose `get` answers `NOT_FOUND` for it) and add tests for the loader chain, or stop presenting the shutter as a no-Java-access guarantee.

A-79. **MemoryTools.kt:112-115** — a memory longer than 200 characters is previewed with "full text retrievable by id", but no shipped tool accepts a memory id: `memory_recall` takes only `query` and `limit`, `memory_web`'s `node` action reads `KnowledgeGraphDao` (a different table), and although `KnowledgeDao.get(id)` exists (Daos.kt:31-32) nothing calls it. The output shows an 8-character prefix of a random UUID, and `searchLike` matches only topic and content, so re-querying that id cannot retrieve the rest. This is the same false-route problem as A-77: the model is told to do something no tool supports. Add an `id` argument to `memory_recall` (the DAO method already exists) or drop the claim.

A-80. **ScheduleTool.kt:71-73,85-105** — `register` refuses once `list.size >= 20`, counting every entry ever registered. Fired reminders are removed only by `takeForCancel`, which is called by `schedule_cancel` (235) and by `clearAllData` (AgentViewModel.kt:2059) and nowhere else; `ReminderWorker` has no access to the registry. A reminder that fires normally therefore stays in the list forever, so after 20 reminders have been scheduled over the app's lifetime the 21st is refused with "Too many pending reminders (20, max 20)" even though nothing is pending — and the only escape the message offers is to cancel reminders that no longer exist. Drop entries with `etaMs <= now` inside `register` (or remove the entry when the worker succeeds) and count only live ones.

A-81. **ReminderWorker.kt:79-83** — the notification path ends in `catch (e: Exception) { Result.failure() }` with no log and no episode row, while the permission-refusal branch immediately above (52-58) logs and records an episode on the stated principle that a reminder which cannot be shown is a failed reminder. A `RemoteException` from `notify`, a bad small icon, or a failure creating the channel or the `PendingIntent` is therefore invisible: nothing in logcat, nothing in the app's episode history, and `Result.failure()` is terminal in WorkManager, so the reminder is simply lost. Log `e` and write the same episode the permission path writes.

A-82. **NativeTestTool.kt:112-118,168-175** — `uninstall_after` is honoured on the normal path and after a failed launch, but not when the run is cancelled. The kernel wraps tools in `withTimeoutOrNull(tool.timeoutMs)` (`CognitiveKernel.kt:451`) and this tool's budget is 180 s, while the step loop can run far longer (#144): cancellation arrives inside `delay`/`waitForText`, unwinds the coroutine before either `uninstall_after` block, and leaves the APK installed with no report of it. Move the uninstall into a `finally` so the promise is kept on every exit path, or state in the result that the package was left installed.

A-83. **JsExecTool.kt:195-198,207-270** — the timeout path assumes the worker has stopped and that the output buffers are safe to read. When `join` expires the worker is interrupted, but interpreted Rhino checks no interrupt flag: only the instruction-count observer stops it, and a call that never returns to bytecode (catastrophic regex backtracking inside `String.replace`, say) keeps the thread running past `JOIN_MARGIN_MS`. `timedOut` is then set and the caller reads `stdout`/`stderr` at 270 while that daemon thread may still be appending through `SandboxConsole.emit`; `StringBuilder` is not thread-safe, so the read can see a torn length or throw `StringIndexOutOfBoundsException` out of the tool instead of returning the timeout it decided on. Snapshot the buffers under the lock the console writes with (or synchronise `emit` and the read) before building the result.

A-84. **WebTestTool.kt:76-80** — the whole `WebAppHarness.verify` call is wrapped in `try { … } catch (e: Exception)`, so a `CancellationException` is caught too. A user STOP during the WebView load, the script evaluation, the screenshot encode or `server.close()` is converted into `fail("could not open the app: …")` and returned as an ordinary tool failure; the kernel's explicit cancellation rethrow (`CognitiveKernel.kt:460-465`) never sees it, and the stop is recorded as a failed test rather than an unwinding task. Catch `CancellationException` and rethrow it before the general catch (or call `currentCoroutineContext().ensureActive()` first), as `PythonExecTool.kt:114` and `HealingAgent.kt:748` already do.

A-85. **SessionGrants.kt:133-139** — `auditAutoRun` hand-builds `detailsJson` by escaping only `\`, `"` and LF. JSON forbids raw characters in U+0000–U+001F, so a command containing a tab or a carriage return (both legal in a shell command) writes invalid JSON into `Episode.detailsJson`, the column whose default is `"{}"` (`Entities.kt:18`) and whose name promises an object; any consumer that parses the audit trail fails on that row, while the KDoc promises the COMPLETE command is recorded. Build the object with Gson instead of string concatenation. The same block's `runCatching` around the suspending `sink` also catches `CancellationException`: the rule that audit failures must not block the command does not make a user STOP an audit failure, so rethrow it.

A-86. **ShellQuote.kt:21-24** — the KDoc calls this "THE single shell-quoting helper for every string interpolated into a command line that bash will execute", but `ShellQuote.sh` has no production caller: the only references are in `ShellQuoteTest` (ledger row 290). `ShellTool` and `LinuxRunTool` pass argv to the guest, so the H-1 fix is no longer wired into any command string, and the file plus its test pin a function nothing uses. Delete it, or restore a real call site before keeping a comment that claims an enforcement the code does not perform. (This is a different dead helper from #83, which is `ShellTool.CappedRead`.)

A-87. **FilesScreen.kt:26-31,45** — the folder picker takes the persistable grant with `FLAG_GRANT_READ_URI_PERMISSION or FLAG_GRANT_WRITE_URI_PERMISSION` hardcoded, then swallows any `SecurityException` (`catch (_: SecurityException) {}`) and calls `onSetWorkspace(uri.toString())` regardless. Android persists only a grant that was offered with `FLAG_GRANT_PERSISTABLE_URI_PERMISSION`, and `UriGrantsManagerService.takePersistableUriPermission` throws `SecurityException("No persistable permission grants found for UID …")` unless every requested mode was among the offered ones — so a provider that offers only READ, or no persistable grant at all, rejects the whole call. The URI is still saved to DataStore (`VorvPrefs.kt:24,131`) and the screen paints "Workspace granted" in `Success` (line 45), while per Android's own documentation an unpersisted grant "lasts until the user's device restarts": after a reboot the file tools lose access and the app keeps telling the owner the workspace is granted. Derive the flags from the result intent as the official sample does (`intent.flags and (READ or WRITE)`), and when the persist call fails say so instead of showing success — the grant will not survive a reboot.

A-88. **BrainScreen.kt:56-62 + AgentViewModel.kt:575,578** — the screen renders `brainNote` as a banner whenever it is non-blank, and no success path ever clears it. `refreshBrain`'s success branch (`AgentViewModel.kt:578`) copies only `brain` and `brainBusy`, while every failure sets `brainNote` (575). One transient read failure therefore leaves "Could not read the brain: …" above a fully populated Brain screen for the rest of the process: the Refresh `TextButton` in the same button row calls the same function and does not clear it, and re-entering the tab calls `refreshBrain` from `setScreen` (`AgentViewModel.kt:704`) without clearing it either. The training banner is the same: "Training queued on …" (604) stays after the run has finished and its row is listed under "Training runs". Clear the note on a successful refresh, or scope it to the action that set it and clear it when that action completes.

A-89. **ChatScreen.kt:45-56** — the composer's `OutlinedTextField` sits in a `Row` at the bottom of a `Column` whose message list is `weight(1f)`, and it is given no `maxLines` or height limit. Material3 defaults `maxLines` to `if (singleLine) 1 else Int.MAX_VALUE` (androidx.compose.material3 `OutlinedTextField`), so the field grows one line per line of input without bound: pasting a stack trace or a long command — exactly what this chat is used for, and why v0.6.18 made the bubbles selectable — grows the composer until the weighted list has zero height, so with the keyboard up the conversation being answered is off-screen and only the input remains. Cap it (`maxLines = 6` or so, with the field scrolling internally) so the transcript keeps a usable share of the screen.

A-90. **ToolsScreen.kt:23-46,74-82** — every entry in the hand-written inventory is rendered under a "Ready" heading with a hardcoded green "READY" badge (line 81), and `state` is not consulted at all in that loop. On a build where the Linux payload is absent — `state.linuxAvailable` false, the case Setup describes as "NOT PACKAGED — this build has no Linux system" — `shell` and `linux_run` are still advertised as READY, though every command they run will fail. The screen already reads `state` for the reasoning engines (the loop at 90-98 computes `ok` and chooses READY or SETUP), so gate the tool badges on the facts that exist (`linuxAvailable`/`linuxPayloadInApk`) or retitle the section "Registered" so it stops promising readiness. (Distinct from #204, which is the inventory missing `self_update`.)

A-91. **TasksScreen.kt:41-71 + AgentViewModel.kt:1974-1983** — the expanded card renders the single, screen-global `state.toolCallsForTask` without checking which task it belongs to, while `toggleTaskDetails` changes `expandedTaskId` at once and only fills the list after the Room query returns. Expanding task B while task A is open therefore shows A's tool log under B's prompt for the length of that query, and expanding a previously collapsed task shows "No tool calls recorded for this task" (line 67) in the same window. The loader also has no `try`, so a failing query leaves the wrong log unrepaired and surfaces as an uncaught coroutine exception. Carry the task id with the list and render only when it matches `task.id`, or clear `toolCallsForTask` whenever `expandedTaskId` changes.

A-92. **WatchdogService.kt:363-392** — the crash report is written with an unguarded `crashFile.writeText(...)` before the circuit breaker, the notification and the relaunch. `getExternalFilesDir(null)` can return null (external storage unmounted) and `writeText` can throw on a full or unwritable volume; every other step of `onMainProcessDied` is wrapped (`bootTrace`, `heartbeat` and `crashLog` reads, `notifyStoppedUnexpectedly`, `startActivity`), so this is the one call that can abort recovery. On the binder-death path the exception is logged and discarded by the framework's death-notification dispatcher (`BinderProxy.sendDeathNotice` catches `RuntimeException`; the JNI layer logs any other throwable and aborts only for `java.lang.Error`), so recovery stops silently while the watchdog survives; on the heartbeat path the loop's catch swallows it. In both cases the death has already been claimed in `CrashEvents` above, so the 30 s window suppresses redetection and the owner gets neither the crash file nor the notification nor the relaunch. Write the diagnostics inside `runCatching` and let notify and relaunch proceed regardless.

A-93. **PatchKeys.kt:65-67,125-135** — `ensureKeys` records the algorithm from `keystoreAlgorithm`, which is chosen from `Build.VERSION.SDK_INT` (Ed25519 on 33+, EC below), but `tryKeystore` returns true for an existing alias without looking at that key's algorithm (132-135). `minSdk` is 31, so a phone that created its EC P-256 key on Android 12 and then upgraded to 13+ keeps the EC key (AOSP's version-binding note describes the upgraded OS migrating such a key "before it can be used", not deleting it, and this key is not auth-bound) while `algorithm` becomes Ed25519: `sign` builds an Ed25519 `Signature` around an EC private key (`initSign` throws, so signing returns null), and `verify` rejects every old `EC:` signature on the `sigAlg != alg` check, so `registerApprovedPatch` refuses all patches and the boot-time signature gate quarantines the ones already installed. Use the existing key's own `algorithm` when the alias exists. (This is the Keystore counterpart of #128, which covers unparseable software key files.)

A-94. **WatchdogService.kt:401-416** — when the relaunch circuit breaker trips, the branch logs and returns before `notifyStoppedUnexpectedly()`, which is only reached after `relaunchAllowed()` succeeds. The owner therefore gets no notification in the one case where the watchdog guarantees the app will not come back — the opposite of the comment at 413-415 ("the owner gets a tappable notification even when the relaunch is not delivered") — and the five earlier crashes did notify while this final one is silent. Post the notification before the circuit-breaker return.

A-95. **HotPatcher.kt:248-255,266-279** — `registerApprovedPatch` writes the manifest and then calls `markPendingApply`, which wraps its own write in `runCatching` and only logs. The outer function still logs "registered (signed + approved; applies at next boot)" and returns true when `approved.json` was not written; at the next boot the consent gate finds the id missing, quarantines the dex ("the user never approved this patch"), and the patch is lost after the owner was told it would apply. Make `markPendingApply` report failure and fail the registration (or re-read the set and verify) so a patch is never recorded as registered unless both files landed.

A-96. **PatchKeys.kt:27-28,124-140** — `keystoreAlgorithm` selects `KeyPairGenerator.getInstance("Ed25519", "AndroidKeyStore")` at API 33+, but AndroidKeyStore registers that algorithm name only from Android 15: the Android 13 provider registers `KeyPairGenerator.EC`, `.RSA` and `.XDH` (no ED25519), and the CTS test for the `"Ed25519"` form is gated on "Android V preview". On Android 13 and 14 `tryKeystore` therefore throws inside its `runCatching` and every fresh install uses the software key in `noBackupFilesDir`, although the KDoc promises a hardware-backed Keystore key "Ed25519 on API 33+". The key identity also depends on the OS version: a device that ran 13/14 on software keys and later updates to 15 gets a new Keystore key from the now-registered alias, so every patch signed before the update fails the boot signature gate and is quarantined. Generate Keystore Ed25519 the documented way (`getInstance("EC")` with `ECGenParameterSpec("ed25519")`, which CTS uses on 13+), or gate the alias on 35. (A-93 is the companion defect: an EC key that predates an upgrade is then used with an Ed25519 `Signature`.)

A-97. **WebVerdict.kt:28-37,90** — `AppCheck.detail` is parsed from the script's result (line 90) and never emitted by `report()`: the verdict prints `ok`/`FAIL` and the check name only. The model that wrote the test and must now fix the app sees "FAIL login" without the actual-vs-expected text the script supplied, which is the one line it needs to act on the failure. Append `detail` when it is non-blank, at least for failed checks.

A-98. **vorv_runner.py:474-475,477,497-498** — `run_code` replaces the process-wide `sys.stdout` and `sys.stderr` with the run's StringIO buffers (477) and restores them only after `t.join` returns; there is no `try/finally`. If `Thread.start` raises — `RuntimeError: can't start new thread`, reachable once the daemon threads leaked by hard timeouts accumulate — or `join` raises `InterruptedException`, both real streams are lost for the rest of the process, and every later `print` in the app, including the runner's own error paths, writes into a buffer nobody reads. Reproduced by patching `threading.Thread` to raise on `start`: after `run_code` threw, `sys.stdout` was a `StringIO` and a subsequent `print(..., file=sys.stderr)` vanished. Wrap the swap-to-restore span in `try/finally`. (#228 covers the other end: a worker that outlives the join and writes to the restored real stdout.)

A-99. **vorv_runner.py:474-475,515-516 + PythonExecTool.kt:213** — stdout and stderr are captured into unbounded `io.StringIO` objects and nothing on either side of the bridge caps them; `PythonExecTool` assigns the whole string to `ToolResult.output`. Measured in this workspace (CPython 3.12, 500 ms floor): `while True: print('x' * 4096)` captured 1,080,088,013 bytes — 1.08 GB — before the tracer stopped it, and the join returned at 0.92 s. The 10 s default (and 30 s maximum) makes the app process, not the time budget, the limit; on a phone the low-memory killer ends Vorv first. Cap the capture (stop appending past a few hundred KB and append a truncation marker) or stream to a bounded sink.

A-100. **test_vorv_sandbox.py:76,109-113** — two cases pass without exercising the route their labels name. "os.system (blocked even if reachable)" runs `__import__ = None` followed by `import sys`: the whitelist rejects `sys` and `os.system` is never called, so the audit-hook entry for it has no test. "PoC: random namespace reaches os" imports `inspect`, which is not whitelisted, so it dies before touching `random.__globals__`; the separate `expect_ok` immediately after it is what actually reaches `random.Random.__init__.__globals__`. Both labels claim a scrub property the test does not measure — rewrite them to reach the route, or rename them so the suite's pass means what it says.

A-101. **backup_rules.xml:18-34, data_extraction_rules.xml:17-42** — the exclusion lists leave `files/exports/` in both cloud backup and device transfer, and that folder is where `CorpusExport` writes the training ledger: `FOLDER = "exports"` (CorpusExport.kt:24), `File(context.filesDir, FOLDER)` (34), `ledger-<stamp>.jsonl` written and kept (44-49); nothing deletes a successful export. The ledger is built from conversations and tool calls — exactly the data the M-7 comment above these rules says "must NEVER be uploaded to Google cloud backup" — so every export is sent to the user's Google backup on the next pass (Auto Backup includes every app file that is not excluded) and copied on device migration. Add `<exclude domain="file" path="exports" />` to the cloud-backup and device-transfer lists, or write exports under `noBackupFilesDir`.

A-102. **backup_rules.xml:18-34, data_extraction_rules.xml:17-42 + PhoneBuilder.kt:178-179,196-200** — `forge/phone.jks` and its plaintext `forge/phone.pass` are not excluded from either rule set. That key is the signing identity for every app Vorv builds on the phone ("One signing key per app install … kept in private storage"), so a cloud restore or a device transfer carries both the private key and its password to another install — the same hazard H-6 excluded `patchkeys` for, with a stronger consequence: anyone who can read the backup holds the key that signs the owner's built apps. Exclude both files, or move them to `noBackupFilesDir` as `PatchKeys` does for its software key.

A-103. **backup_rules.xml:5,34 + data_extraction_rules.xml:19 + VorvPrefs.kt:12-55** — the comment says "only non-secret DataStore settings participate in backup", but the one DataStore (`preferencesDataStore(name = "vorv_prefs")` → `files/datastore/vorv_prefs.preferences_pb`, VorvPrefs.kt:12) is excluded whole from full backup and from cloud backup. Its non-secret settings are the workspace URI, LLM mode, cloud provider, custom base URL/model, local model, auto-fallback, notification flag and scheduled reminders, so a cloud restore silently returns the user to a blank setup while device transfer keeps them. The exclusion protects the legacy `brain_facts_json` key, but `BrainFactsStore.kt:73` erases that key once the new no-backup file exists, so after migration the exclusion only loses data. Clear the legacy key during upgrade and stop excluding the prefs file (or split settings into their own DataStore); at minimum the comment must not claim settings are backed up.

A-104. **strings.xml:6 + ui_automation_service.xml:8-14 + NativeTestTool.kt:191-192** — the description shown when the user enables the service says it "never reads passwords or other apps", but the config declares no `android:packageNames`, which Android documents as "leave out for all packages", and `snapshot()` reads `rootInActiveWindow`. During a test the active window can be a permission dialog, the IME or another app, and #164 shows the foreground tracker the call is gated on can hold a package that is not the target, so another app's node tree can be captured and sent to the model. Narrow the description to what the service can guarantee (it can see whatever is on screen while a test runs), or make `snapshot()` verify that the active window's package is the test target before reading it.

A-105. **Computer.kt:56-60,69 + ComputerTest.kt:84-89** — the engine-crash path is the one terminal outcome that leaves no audit line. `run` computes an outcome for every other ending and calls `audit(kind, outcome, elapsed, code.length)` once at 69, but the catch around `engine.run` does `return Outcome.Failed(...)` directly (59-60), so it skips that call and never computes `elapsed`. The class contract at 26 says "every run leaves a line in `log/audit.log` recording what engine ran, for how long and how it ended", so an engine that throws — the run an audit exists to explain — is exactly the one the log cannot show. `an engine crash is captured and does not propagate` asserts only the returned `Outcome` (87-88) and never reads `home.auditFile`, so the suite pins the outcome and not the promise. Turn the crash into an `Outcome.Failed` value and let it reach the common tail, or audit inside the catch. Latent today only because the one wired engine (JS) catches `Throwable` itself.

A-106. **JsEngineTest.kt:27-41** — neither sandbox case exercises `Shutter`, the barrier JsEngine.kt:8-11 names as the reason no Java class is reachable. The `java.lang.System.getenv` case catches **every** throwable and prints `blocked` (31-38), so a `ReferenceError` — what an undefined `java` produces — is indistinguishable from a class-name refusal; an engine whose `Shutter` returned true for every name would pass unchanged. Rhino's `initSafeStandardObjects` javadoc says the scope it returns "may be safely used in a 'sandbox' environment where it is not desirable to give access to Java code from JavaScript" (https://github.com/mozilla/rhino/blob/master/rhino/src/main/java/org/mozilla/javascript/Context.java), so what the case measures is the absent globals, not a refusal by the shutter. The second case asserts only that `typeof Packages` is `"undefined"`, which is a property of the scope's globals (the test's own expected value), not of `visibleToScripts`; Rhino's `ClassShutter` javadoc puts the shutter at class-name lookup — `Packages.a.b.c` is resolved segment by segment and `visibleToScripts` is called before each lookup (https://github.com/mozilla/rhino/blob/master/rhino/src/main/java/org/mozilla/javascript/ClassShutter.java). Neither case ever obtains a Java object, so the console-object route A-78 records is unmeasured here too. Add a case that reaches a class-name lookup and observes the refusal as such, and keep the globals-absent assertion under its own name.

A-107. **JsEngineTest.kt:51-56 + JsEngine.kt:28-31** — `output is capped so a noisy script cannot exhaust memory` cannot see the overshoot in #18. Every line it logs is 50 characters and the final bound is `64 + 51` — the cap plus exactly one such line — so the test writes #18's arbitrary overshoot into its own expected value and never tries a line larger than the budget. The sink tests `chars.get() < maxOutput` before adding the whole `line` (29-31), so one `console.log('x'.repeat(1_000_000))` is retained at full length against an 8,000-character budget and then joined and copied into the tool result while this case stays green. Log a single line many times `maxOutput` and assert a hard bound on retained characters; cap the line itself in the engine.

A-108. **CharBrainTest.kt:74-88** — the last two cases assert properties `generate` guarantees by construction, so they pass on any weights. The "inside the vocabulary" check is `out.all { it in brain.vocab }`, but `generate` starts from a seed whose characters are learned and appends `vocab[best]` (CharBrain.kt:166), a member of the same list, so the assertion restates the implementation. The unknown-character case asserts only `isNotEmpty()`, and `generate` returns the seed plus `count` characters whenever the parameter list is non-empty, so it passes even when every position is padding; the NUL emission in A-23 is exactly what it does not inspect. Assert on the appended continuation and on what padding should produce (length, and no `'\u0000'` among the generated characters) so the two cases can tell a trained model from a blank one.

A-109. **LearningMigrationTest.kt:58-79 + VorvDatabase.kt:186-206** — the migration test validates column names only, and the newest migration has no test at all. `PRAGMA table_info(learning_rows)` is read with `getString(1)` (62), the name, so type, `NOT NULL`, default and primary-key position are never asserted, and the migrated file is never opened through Room; the `PRAGMA index_list` check (75) likewise reads only the name, not uniqueness or columns. Room validates the full `TableInfo` after `onUpgrade` and throws `IllegalStateException("Migration didn't properly handle: …")` when a type or nullability differs (`RoomOpenHelper.onUpgrade` → `onValidateSchema`, https://android.googlesource.com/platform/frameworks/support/+/androidx-room-release/room/room-runtime/src/androidMain/kotlin/androidx/room/RoomOpenHelper.android.kt), so a `learning_rows` that declared `weight TEXT` or `ok INTEGER NOT NULL` would pass this suite and stop every user upgrading from v4 at first open. `MIGRATION_5_6` (`training_runs`, VorvDatabase.kt:186-206) is worse: no test in the repository mentions it — `MigrationTest` stops at 3_4 — so the same drift in the table the Brain screen reads is invisible. After `migrate`, open the same file with `Room.databaseBuilder(context, VorvDatabase::class.java, name).addMigrations(*VorvDatabase.ALL_MIGRATIONS)` and query it through the DAO: Room's own validation is the assertion that matters, and it needs no exported schema JSON (`exportSchema = false`, line 33, rules out `MigrationTestHelper`). Add a 5_6 case on the same pattern.

The test batch for rows 186-190 read five files (507 lines) and added A-105..A-109; #3, #10, #14, #17-#23, #208, #212, #213, A-19, A-23, A-42, A-44 and A-78 were re-read against the source and none of the five restates them. The existing findings for the files read in this pass were re-checked against the current source and all are still present: #1, #2, #19-#23, #49-#71, #74, #83 and #146-#153. For this batch, #3, #10-#18 and #27 were re-checked and still hold. A-40..A-44 were then re-checked against the source: all five hold, and A-40/A-41 were reworded for precision. The forge/ and healer/ pass added A-45..A-51; the code findings on those files (#34, #37-#48, #75-#82, #232 and #233) were re-read against the source and still hold. The kernel/, knowledge/ and llm/ pass added A-52..A-56; the findings that name those files (#24-#33, #91-#107 and #240) were re-read against the source and all still hold. The linux/ pass added A-57..A-61; #113-#120 and #136 were re-read against the source and all still hold. The nativeapp/ pass added A-62..A-64; #162-#164 were re-read against the source and all still hold. The project/ pass added A-65..A-68; #4-#8 were re-read against the source and all still hold. The selfupdate/ pass added A-69..A-71; #187-#193 were re-read and none is duplicated by the new findings. The service/ and tools/ pass added A-72..A-73; #137, #138 and #175 were re-read and still hold, and AgentService.kt adds no new defect beyond #175. The tools/ batch for rows 122-124 added A-74..A-77; #80, #81, #132, #139, #140 and #145 were re-read against the source and all still hold, and none of the four restates them. The tools/ batch for rows 126-137 read eleven files and added A-78..A-83; #73, #85-#87, #131-#134, #136, #142-#144 and #154-#156 were re-read against the source and none of the six restates them. The tools/ batch for rows 140-141 and 144-146 read five files (448 lines) and added A-84..A-86; #83 (the other dead helper), #204 (the ToolsScreen tool count), A-4 (web_search in the roster), A-47 and A-72 (cancellation swallowing), A-54 (the kernel output cap) and A-75 (direct construction in ToolRoster) were re-read against the source and none of the three restates them. The ui/ batch for rows 148-152 read five files (784 lines) and added A-87..A-89; #195 (the missing chat auto-scroll), #196 (BottomNav), #197 (the permission dialog), #202 and #203 (MemoryScreen), A-36 (the unrestricted tree picker) and A-43 (Skill.level) were re-read against the source and none of the three restates them. The ui/ batch for rows 153-158 read six files (1,063 lines) and added A-90..A-91; #198, #199 and A-36 were extended with the same pattern found in this batch rather than re-numbered, and #200, #201, #204 and #207 were re-read against the source and neither new finding restates them. The watchdog/ batch for rows 159-165 read seven files (1,578 lines) and added A-92..A-95; #121 (the sleep and the second entry point), #122 (the breaker's memory), #123 (manifest writes), #125 (the ignored `renameTo`) and #128 (unparseable software key files) were re-read against the source and none of the four restates them. The web/ batch for rows 167-169 read three files (578 lines) and added A-96..A-97; A-93 was re-verified against the AOSP Keystore provider and CTS before being kept (Keystore Ed25519 exists from Android 13 through `EC` + `ECGenParameterSpec("ed25519")`, while the `"Ed25519"` KeyPairGenerator alias is registered only from Android 15), and #161 (the origin scheme test), #165 (the missing `ok` field) and A-84 (the WebTestTool catch) were re-read and neither new finding restates them. The python/ batch for rows 170-171 read two files (789 lines) and added A-98..A-100; #225 (the process-wide audit hook), #228 (the process-wide stdout swap), #132 and #134 (the process-global interpreter and the hard-timeout thread) were re-read — A-98 is not a restatement of #228 (that one is a worker writing after a successful restore; this one is the restore never running), and the unbounded capture in A-99 is not covered by any of them. The res/ and first test batch for rows 172-185 read fourteen files (545 lines) and added A-101..A-104; the nine res files and the five test sources had no prior finding, and only #164 intersects the new ones (the any-package foreground tracker, the runtime half of A-104), while #71 and #80 cover the write gap in CorpusExport and the password gap in PhoneBuilder but not their inclusion in backup. The five tests add no finding of their own — `BootTracerInstallTest`, `BootTracerTrimTest`, `ConsentPromptTest`, `ForegroundTrackerTest` and `ConsentGateTest` all assert what their names say, though the `silence is no` case pins the two-state answer A-41 asks to replace.

## Part III — Coverage ledger


334 text files, 58554 lines. Status: pending = not read yet; read = every line read; scanned = pattern scan only (not counted as read). Current: 175 read, 159 pending. A pattern scan of all 334 files covered removed-AI ids, unbounded body reads and unbounded retries, but is not counted as line coverage.

| # | file | lines | status |
|---:|---|---:|---|
| 1 | `.github/dependabot.yml` | 30 | pending |
| 2 | `.github/workflows/build.yml` | 467 | pending |
| 3 | `AGENTS.md` | 88 | pending |
| 4 | `CHANGES.md` | 2073 | pending |
| 5 | `CONTRIBUTING.md` | 64 | pending |
| 6 | `DEVELOPMENT.md` | 144 | pending |
| 7 | `NOTICES.md` | 71 | pending |
| 8 | `README.md` | 65 | pending |
| 9 | `SECURITY.md` | 66 | pending |
| 10 | `WORKLOG.md` | 234 | pending |
| 11 | `app/build.gradle.kts` | 522 | pending |
| 12 | `app/proguard-rules.pro` | 58 | pending |
| 13 | `app/src/main/AndroidManifest.xml` | 147 | pending |
| 14 | `app/src/main/assets/forge/linux/toolchain.json` | 1188 | pending |
| 15 | `app/src/main/java/host/vorv/AgentState.kt` | 167 | read |
| 16 | `app/src/main/java/host/vorv/AgentViewModel.kt` | 2244 | pending |
| 17 | `app/src/main/java/host/vorv/BootTracer.kt` | 298 | read |
| 18 | `app/src/main/java/host/vorv/CrashReportWorker.kt` | 93 | read |
| 19 | `app/src/main/java/host/vorv/ForegroundTracker.kt` | 68 | read |
| 20 | `app/src/main/java/host/vorv/MainActivity.kt` | 844 | read |
| 21 | `app/src/main/java/host/vorv/VorvApplication.kt` | 615 | read |
| 22 | `app/src/main/java/host/vorv/agent/ConsentGate.kt` | 62 | read |
| 23 | `app/src/main/java/host/vorv/brain/CharBrain.kt` | 188 | read |
| 24 | `app/src/main/java/host/vorv/brain/Value.kt` | 100 | read |
| 25 | `app/src/main/java/host/vorv/computer/Computer.kt` | 103 | read |
| 26 | `app/src/main/java/host/vorv/computer/ComputerHome.kt` | 63 | read |
| 27 | `app/src/main/java/host/vorv/computer/ComputerProbe.kt` | 50 | read |
| 28 | `app/src/main/java/host/vorv/computer/JsEngine.kt` | 149 | read |
| 29 | `app/src/main/java/host/vorv/data/SecretsStore.kt` | 218 | read |
| 30 | `app/src/main/java/host/vorv/data/VorvDatabase.kt` | 212 | read |
| 31 | `app/src/main/java/host/vorv/data/VorvPrefs.kt` | 141 | read |
| 32 | `app/src/main/java/host/vorv/data/dao/Daos.kt` | 222 | read |
| 33 | `app/src/main/java/host/vorv/data/dao/KnowledgeGraphDao.kt` | 85 | read |
| 34 | `app/src/main/java/host/vorv/data/entity/Entities.kt` | 192 | read |
| 35 | `app/src/main/java/host/vorv/data/entity/KnowledgeEntities.kt` | 87 | read |
| 36 | `app/src/main/java/host/vorv/forge/ForgeCompiler.kt` | 176 | read |
| 37 | `app/src/main/java/host/vorv/forge/ForgePaths.kt` | 53 | read |
| 38 | `app/src/main/java/host/vorv/forge/ForgeProbe.kt` | 118 | read |
| 39 | `app/src/main/java/host/vorv/forge/ForgeRuntime.kt` | 157 | read |
| 40 | `app/src/main/java/host/vorv/forge/PhoneBuilder.kt` | 231 | read |
| 41 | `app/src/main/java/host/vorv/forge/ToolchainArgs.kt` | 95 | read |
| 42 | `app/src/main/java/host/vorv/forge/ToolchainManifest.kt` | 100 | read |
| 43 | `app/src/main/java/host/vorv/healer/CrashParser.kt` | 65 | read |
| 44 | `app/src/main/java/host/vorv/healer/CrashRepair.kt` | 102 | read |
| 45 | `app/src/main/java/host/vorv/healer/CrashText.kt` | 66 | read |
| 46 | `app/src/main/java/host/vorv/healer/DeathEvidence.kt` | 123 | read |
| 47 | `app/src/main/java/host/vorv/healer/FixPlan.kt` | 213 | read |
| 48 | `app/src/main/java/host/vorv/healer/HealerApi.kt` | 100 | read |
| 49 | `app/src/main/java/host/vorv/healer/HealingAgent.kt` | 781 | read |
| 50 | `app/src/main/java/host/vorv/healer/NativeCrashHistory.kt` | 136 | read |
| 51 | `app/src/main/java/host/vorv/healer/PatchVerifier.kt` | 221 | read |
| 52 | `app/src/main/java/host/vorv/kernel/CitationStripper.kt` | 77 | read |
| 53 | `app/src/main/java/host/vorv/kernel/CognitiveKernel.kt` | 847 | read |
| 54 | `app/src/main/java/host/vorv/kernel/ConversationPrompt.kt` | 82 | read |
| 55 | `app/src/main/java/host/vorv/kernel/KernelApi.kt` | 77 | read |
| 56 | `app/src/main/java/host/vorv/kernel/KernelEventSink.kt` | 36 | read |
| 57 | `app/src/main/java/host/vorv/kernel/KnowledgePrompt.kt` | 73 | read |
| 58 | `app/src/main/java/host/vorv/kernel/ToolCallValidator.kt` | 101 | read |
| 59 | `app/src/main/java/host/vorv/knowledge/KnowledgeGraph.kt` | 152 | read |
| 60 | `app/src/main/java/host/vorv/knowledge/MemoryLearner.kt` | 247 | read |
| 61 | `app/src/main/java/host/vorv/learn/AtomicFiles.kt` | 49 | read |
| 62 | `app/src/main/java/host/vorv/learn/BrainPaths.kt` | 35 | read |
| 63 | `app/src/main/java/host/vorv/learn/BrainReport.kt` | 118 | read |
| 64 | `app/src/main/java/host/vorv/learn/CorpusExport.kt` | 81 | read |
| 65 | `app/src/main/java/host/vorv/learn/EvalSuite.kt` | 175 | read |
| 66 | `app/src/main/java/host/vorv/learn/GenerationStore.kt` | 270 | read |
| 67 | `app/src/main/java/host/vorv/learn/GpuBundleZip.kt` | 185 | read |
| 68 | `app/src/main/java/host/vorv/learn/GpuImport.kt` | 226 | read |
| 69 | `app/src/main/java/host/vorv/learn/GpuIntake.kt` | 119 | read |
| 70 | `app/src/main/java/host/vorv/learn/Inference.kt` | 73 | read |
| 71 | `app/src/main/java/host/vorv/learn/LearningLedger.kt` | 281 | read |
| 72 | `app/src/main/java/host/vorv/learn/LearningStore.kt` | 111 | read |
| 73 | `app/src/main/java/host/vorv/learn/PromotionGate.kt` | 125 | read |
| 74 | `app/src/main/java/host/vorv/learn/SpeedRecord.kt` | 118 | read |
| 75 | `app/src/main/java/host/vorv/learn/Tensor.kt` | 515 | read |
| 76 | `app/src/main/java/host/vorv/learn/Tokenizer.kt` | 200 | read |
| 77 | `app/src/main/java/host/vorv/learn/Trainer.kt` | 449 | read |
| 78 | `app/src/main/java/host/vorv/learn/TrainingWorker.kt` | 252 | read |
| 79 | `app/src/main/java/host/vorv/learn/VorvCore.kt` | 286 | read |
| 80 | `app/src/main/java/host/vorv/learn/WeightsStore.kt` | 251 | read |
| 81 | `app/src/main/java/host/vorv/linux/GuestEgressProxy.kt` | 310 | read |
| 82 | `app/src/main/java/host/vorv/linux/LinuxPayload.kt` | 107 | read |
| 83 | `app/src/main/java/host/vorv/linux/LinuxSystem.kt` | 745 | read |
| 84 | `app/src/main/java/host/vorv/linux/LinuxToolchain.kt` | 450 | read |
| 85 | `app/src/main/java/host/vorv/llm/BrainChoice.kt` | 141 | read |
| 86 | `app/src/main/java/host/vorv/llm/BrainDoctor.kt` | 273 | read |
| 87 | `app/src/main/java/host/vorv/llm/BrainFacts.kt` | 79 | read |
| 88 | `app/src/main/java/host/vorv/llm/BrainFactsStore.kt` | 79 | read |
| 89 | `app/src/main/java/host/vorv/llm/BrainState.kt` | 63 | read |
| 90 | `app/src/main/java/host/vorv/llm/CompletionText.kt` | 99 | read |
| 91 | `app/src/main/java/host/vorv/llm/FallbackLlm.kt` | 133 | read |
| 92 | `app/src/main/java/host/vorv/llm/Llm.kt` | 604 | read |
| 93 | `app/src/main/java/host/vorv/llm/LlmFailure.kt` | 29 | read |
| 94 | `app/src/main/java/host/vorv/llm/LocalLlm.kt` | 507 | read |
| 95 | `app/src/main/java/host/vorv/llm/ModelManager.kt` | 311 | read |
| 96 | `app/src/main/java/host/vorv/llm/ModelRepository.kt` | 234 | read |
| 97 | `app/src/main/java/host/vorv/llm/ToolCallParser.kt` | 400 | read |
| 98 | `app/src/main/java/host/vorv/llm/provider/ApiKey.kt` | 40 | read |
| 99 | `app/src/main/java/host/vorv/llm/provider/BrainHttp.kt` | 57 | read |
| 100 | `app/src/main/java/host/vorv/llm/provider/BrainTarget.kt` | 75 | read |
| 101 | `app/src/main/java/host/vorv/llm/provider/ModelCatalog.kt` | 187 | read |
| 102 | `app/src/main/java/host/vorv/llm/provider/ModelRescue.kt` | 60 | read |
| 103 | `app/src/main/java/host/vorv/llm/provider/Provider.kt` | 178 | read |
| 104 | `app/src/main/java/host/vorv/llm/provider/ProviderChainLlm.kt` | 188 | read |
| 105 | `app/src/main/java/host/vorv/llm/provider/ProviderRouter.kt` | 121 | read |
| 106 | `app/src/main/java/host/vorv/llm/provider/ProviderUrl.kt` | 31 | read |
| 107 | `app/src/main/java/host/vorv/nativeapp/AppInstaller.kt` | 188 | read |
| 108 | `app/src/main/java/host/vorv/nativeapp/UiAutomationService.kt` | 172 | read |
| 109 | `app/src/main/java/host/vorv/project/ChunkStore.kt` | 196 | read |
| 110 | `app/src/main/java/host/vorv/project/ProjectContext.kt` | 75 | read |
| 111 | `app/src/main/java/host/vorv/project/ProjectIndexCache.kt` | 92 | read |
| 112 | `app/src/main/java/host/vorv/project/ProjectIndexer.kt` | 153 | read |
| 113 | `app/src/main/java/host/vorv/project/ProjectSources.kt` | 108 | read |
| 114 | `app/src/main/java/host/vorv/project/Retriever.kt` | 269 | read |
| 115 | `app/src/main/java/host/vorv/project/SymbolExtractor.kt` | 293 | read |
| 116 | `app/src/main/java/host/vorv/selfupdate/GitHubRepo.kt` | 367 | read |
| 117 | `app/src/main/java/host/vorv/selfupdate/SelfUpdate.kt` | 170 | read |
| 118 | `app/src/main/java/host/vorv/service/AgentService.kt` | 129 | read |
| 119 | `app/src/main/java/host/vorv/tools/Attempt.kt` | 39 | read |
| 120 | `app/src/main/java/host/vorv/tools/BrainTool.kt` | 129 | read |
| 121 | `app/src/main/java/host/vorv/tools/BrowserAutomateTool.kt` | 320 | read |
| 122 | `app/src/main/java/host/vorv/tools/BuildAppTool.kt` | 86 | read |
| 123 | `app/src/main/java/host/vorv/tools/ComputerTool.kt` | 116 | read |
| 124 | `app/src/main/java/host/vorv/tools/CrashLogsTool.kt` | 216 | read |
| 125 | `app/src/main/java/host/vorv/tools/FileTools.kt` | 306 | read |
| 126 | `app/src/main/java/host/vorv/tools/GuestShell.kt` | 29 | read |
| 127 | `app/src/main/java/host/vorv/tools/JsExecTool.kt` | 293 | read |
| 128 | `app/src/main/java/host/vorv/tools/LinuxRunTool.kt` | 113 | read |
| 129 | `app/src/main/java/host/vorv/tools/MemoryTools.kt` | 126 | read |
| 130 | `app/src/main/java/host/vorv/tools/MemoryWebTool.kt` | 159 | read |
| 131 | `app/src/main/java/host/vorv/tools/NativeTestTool.kt` | 236 | read |
| 132 | `app/src/main/java/host/vorv/tools/NetworkGuard.kt` | 145 | read |
| 133 | `app/src/main/java/host/vorv/tools/PermissionBridge.kt` | 47 | read |
| 134 | `app/src/main/java/host/vorv/tools/PythonExecTool.kt` | 235 | read |
| 135 | `app/src/main/java/host/vorv/tools/ReminderWorker.kt` | 145 | read |
| 136 | `app/src/main/java/host/vorv/tools/SafPaths.kt` | 112 | read |
| 137 | `app/src/main/java/host/vorv/tools/ScheduleTool.kt` | 253 | read |
| 138 | `app/src/main/java/host/vorv/tools/SelfFixTool.kt` | 388 | read |
| 139 | `app/src/main/java/host/vorv/tools/SelfUpdateTool.kt` | 547 | read |
| 140 | `app/src/main/java/host/vorv/tools/SessionGrants.kt` | 181 | read |
| 141 | `app/src/main/java/host/vorv/tools/ShellQuote.kt` | 26 | read |
| 142 | `app/src/main/java/host/vorv/tools/ShellTool.kt` | 205 | read |
| 143 | `app/src/main/java/host/vorv/tools/SystemTools.kt` | 297 | read |
| 144 | `app/src/main/java/host/vorv/tools/Tool.kt` | 89 | read |
| 145 | `app/src/main/java/host/vorv/tools/ToolRoster.kt` | 54 | read |
| 146 | `app/src/main/java/host/vorv/tools/WebTestTool.kt` | 98 | read |
| 147 | `app/src/main/java/host/vorv/tools/WebTools.kt` | 344 | read |
| 148 | `app/src/main/java/host/vorv/ui/VorvApp.kt` | 278 | read |
| 149 | `app/src/main/java/host/vorv/ui/screen/BrainScreen.kt` | 187 | read |
| 150 | `app/src/main/java/host/vorv/ui/screen/ChatScreen.kt` | 141 | read |
| 151 | `app/src/main/java/host/vorv/ui/screen/FilesScreen.kt` | 70 | read |
| 152 | `app/src/main/java/host/vorv/ui/screen/MemoryScreen.kt` | 108 | read |
| 153 | `app/src/main/java/host/vorv/ui/screen/SettingsScreen.kt` | 774 | read |
| 154 | `app/src/main/java/host/vorv/ui/screen/TasksScreen.kt` | 117 | read |
| 155 | `app/src/main/java/host/vorv/ui/screen/ToolsScreen.kt` | 106 | read |
| 156 | `app/src/main/java/host/vorv/ui/theme/Color.kt` | 19 | read |
| 157 | `app/src/main/java/host/vorv/ui/theme/Theme.kt` | 28 | read |
| 158 | `app/src/main/java/host/vorv/ui/theme/Type.kt` | 19 | read |
| 159 | `app/src/main/java/host/vorv/watchdog/CrashEvents.kt` | 57 | read |
| 160 | `app/src/main/java/host/vorv/watchdog/HotPatcher.kt` | 442 | read |
| 161 | `app/src/main/java/host/vorv/watchdog/PatchDexLoader.kt` | 44 | read |
| 162 | `app/src/main/java/host/vorv/watchdog/PatchKeys.kt` | 285 | read |
| 163 | `app/src/main/java/host/vorv/watchdog/PatchRegistry.kt` | 167 | read |
| 164 | `app/src/main/java/host/vorv/watchdog/UserCloseMarker.kt` | 58 | read |
| 165 | `app/src/main/java/host/vorv/watchdog/WatchdogService.kt` | 525 | read |
| 166 | `app/src/main/java/host/vorv/web/GuardedWebViewClient.kt` | 78 | read |
| 167 | `app/src/main/java/host/vorv/web/LocalAppServer.kt` | 198 | read |
| 168 | `app/src/main/java/host/vorv/web/WebAppHarness.kt` | 258 | read |
| 169 | `app/src/main/java/host/vorv/web/WebVerdict.kt` | 122 | read |
| 170 | `app/src/main/python/test_vorv_sandbox.py` | 215 | read |
| 171 | `app/src/main/python/vorv_runner.py` | 574 | read |
| 172 | `app/src/main/res/drawable/ic_launcher_foreground.xml` | 28 | read |
| 173 | `app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml` | 5 | read |
| 174 | `app/src/main/res/mipmap-anydpi-v26/ic_launcher_round.xml` | 5 | read |
| 175 | `app/src/main/res/values/strings.xml` | 7 | read |
| 176 | `app/src/main/res/values/themes.xml` | 10 | read |
| 177 | `app/src/main/res/xml/backup_rules.xml` | 35 | read |
| 178 | `app/src/main/res/xml/data_extraction_rules.xml` | 43 | read |
| 179 | `app/src/main/res/xml/file_paths.xml` | 5 | read |
| 180 | `app/src/main/res/xml/ui_automation_service.xml` | 14 | read |
| 181 | `app/src/test/java/host/vorv/BootTracerInstallTest.kt` | 64 | read |
| 182 | `app/src/test/java/host/vorv/BootTracerTrimTest.kt` | 75 | read |
| 183 | `app/src/test/java/host/vorv/ConsentPromptTest.kt` | 87 | read |
| 184 | `app/src/test/java/host/vorv/ForegroundTrackerTest.kt` | 70 | read |
| 185 | `app/src/test/java/host/vorv/agent/ConsentGateTest.kt` | 97 | read |
| 186 | `app/src/test/java/host/vorv/brain/CharBrainTest.kt` | 88 | read |
| 187 | `app/src/test/java/host/vorv/computer/ComputerTest.kt` | 122 | read |
| 188 | `app/src/test/java/host/vorv/computer/JsEngineTest.kt` | 75 | read |
| 189 | `app/src/test/java/host/vorv/data/ChatPersistenceTest.kt` | 102 | read |
| 190 | `app/src/test/java/host/vorv/data/LearningMigrationTest.kt` | 120 | read |
| 191 | `app/src/test/java/host/vorv/data/MigrationTest.kt` | 292 | pending |
| 192 | `app/src/test/java/host/vorv/data/SecretsStoreKeyStateTest.kt` | 124 | pending |
| 193 | `app/src/test/java/host/vorv/data/SecretsStoreMainThreadTest.kt` | 34 | pending |
| 194 | `app/src/test/java/host/vorv/forge/DeliverableApkTest.kt` | 65 | pending |
| 195 | `app/src/test/java/host/vorv/forge/ForgePathsTest.kt` | 48 | pending |
| 196 | `app/src/test/java/host/vorv/forge/ToolchainArgsTest.kt` | 97 | pending |
| 197 | `app/src/test/java/host/vorv/forge/ToolchainManifestTest.kt` | 74 | pending |
| 198 | `app/src/test/java/host/vorv/healer/CrashParserTest.kt` | 52 | pending |
| 199 | `app/src/test/java/host/vorv/healer/CrashRepairTest.kt` | 60 | pending |
| 200 | `app/src/test/java/host/vorv/healer/CrashTextTest.kt` | 49 | pending |
| 201 | `app/src/test/java/host/vorv/healer/DeathEvidenceTest.kt` | 150 | pending |
| 202 | `app/src/test/java/host/vorv/healer/HealingAgentBudgetsTest.kt` | 82 | pending |
| 203 | `app/src/test/java/host/vorv/healer/NativeCrashHistoryTest.kt` | 51 | pending |
| 204 | `app/src/test/java/host/vorv/healer/PatchVerifierTest.kt` | 115 | pending |
| 205 | `app/src/test/java/host/vorv/healer/PlanStoreTest.kt` | 68 | pending |
| 206 | `app/src/test/java/host/vorv/healer/fixture/FixtureTarget.kt` | 7 | pending |
| 207 | `app/src/test/java/host/vorv/kernel/CitationStripperTest.kt` | 79 | pending |
| 208 | `app/src/test/java/host/vorv/kernel/CognitiveKernelTest.kt` | 1230 | pending |
| 209 | `app/src/test/java/host/vorv/kernel/ConversationPromptTest.kt` | 108 | pending |
| 210 | `app/src/test/java/host/vorv/kernel/EvidenceContainsRefTest.kt` | 103 | pending |
| 211 | `app/src/test/java/host/vorv/kernel/KernelApiSurfaceTest.kt` | 77 | pending |
| 212 | `app/src/test/java/host/vorv/kernel/KnowledgePromptTest.kt` | 103 | pending |
| 213 | `app/src/test/java/host/vorv/kernel/ToolCallValidatorTest.kt` | 111 | pending |
| 214 | `app/src/test/java/host/vorv/knowledge/KnowledgeGraphTest.kt` | 119 | pending |
| 215 | `app/src/test/java/host/vorv/knowledge/MemoryExtractorTest.kt` | 87 | pending |
| 216 | `app/src/test/java/host/vorv/knowledge/MemoryLearnerStoreTest.kt` | 110 | pending |
| 217 | `app/src/test/java/host/vorv/learn/BrainReportTest.kt` | 97 | pending |
| 218 | `app/src/test/java/host/vorv/learn/CorpusExportTest.kt` | 81 | pending |
| 219 | `app/src/test/java/host/vorv/learn/EvalSuiteTest.kt` | 73 | pending |
| 220 | `app/src/test/java/host/vorv/learn/GenerationStoreTest.kt` | 201 | pending |
| 221 | `app/src/test/java/host/vorv/learn/GpuBundleZipTest.kt` | 126 | pending |
| 222 | `app/src/test/java/host/vorv/learn/GpuImportTest.kt` | 149 | pending |
| 223 | `app/src/test/java/host/vorv/learn/GpuIntakeTest.kt` | 168 | pending |
| 224 | `app/src/test/java/host/vorv/learn/InferenceTest.kt` | 65 | pending |
| 225 | `app/src/test/java/host/vorv/learn/LearningLedgerTest.kt` | 127 | pending |
| 226 | `app/src/test/java/host/vorv/learn/LearningLedgerToolRowTest.kt` | 60 | pending |
| 227 | `app/src/test/java/host/vorv/learn/PromotionGateTest.kt` | 137 | pending |
| 228 | `app/src/test/java/host/vorv/learn/SpeedRecordFileTest.kt` | 66 | pending |
| 229 | `app/src/test/java/host/vorv/learn/SpeedRecordTest.kt` | 104 | pending |
| 230 | `app/src/test/java/host/vorv/learn/TensorTest.kt` | 193 | pending |
| 231 | `app/src/test/java/host/vorv/learn/TokenizerTest.kt` | 106 | pending |
| 232 | `app/src/test/java/host/vorv/learn/TrainerTest.kt` | 223 | pending |
| 233 | `app/src/test/java/host/vorv/learn/VorvCoreTest.kt` | 125 | pending |
| 234 | `app/src/test/java/host/vorv/learn/WeightsStoreTest.kt` | 101 | pending |
| 235 | `app/src/test/java/host/vorv/linux/GuestEgressProxyTest.kt` | 246 | pending |
| 236 | `app/src/test/java/host/vorv/linux/GuestStreamsTest.kt` | 38 | pending |
| 237 | `app/src/test/java/host/vorv/linux/GuestTreeTest.kt` | 89 | pending |
| 238 | `app/src/test/java/host/vorv/linux/LinuxPayloadTest.kt` | 50 | pending |
| 239 | `app/src/test/java/host/vorv/linux/LinuxSystemArgvTest.kt` | 166 | pending |
| 240 | `app/src/test/java/host/vorv/linux/LinuxToolchainTest.kt` | 433 | pending |
| 241 | `app/src/test/java/host/vorv/linux/NativeLibExtractionTest.kt` | 30 | pending |
| 242 | `app/src/test/java/host/vorv/linux/ProvisioningTest.kt` | 118 | pending |
| 243 | `app/src/test/java/host/vorv/linux/RootfsTarTest.kt` | 196 | pending |
| 244 | `app/src/test/java/host/vorv/linux/ToolchainPlanTest.kt` | 39 | pending |
| 245 | `app/src/test/java/host/vorv/llm/BrainChoiceResolveTest.kt` | 177 | pending |
| 246 | `app/src/test/java/host/vorv/llm/BrainChoiceTest.kt` | 45 | pending |
| 247 | `app/src/test/java/host/vorv/llm/BrainDoctorTest.kt` | 176 | pending |
| 248 | `app/src/test/java/host/vorv/llm/BrainFactsStoreTest.kt` | 99 | pending |
| 249 | `app/src/test/java/host/vorv/llm/CloudLlmLeakedCallTest.kt` | 71 | pending |
| 250 | `app/src/test/java/host/vorv/llm/CompletionTextTest.kt` | 67 | pending |
| 251 | `app/src/test/java/host/vorv/llm/FallbackLlmTest.kt` | 251 | pending |
| 252 | `app/src/test/java/host/vorv/llm/LiveBrainTest.kt` | 112 | pending |
| 253 | `app/src/test/java/host/vorv/llm/LlmBodyLimitTest.kt` | 96 | pending |
| 254 | `app/src/test/java/host/vorv/llm/LlmFailureTest.kt` | 42 | pending |
| 255 | `app/src/test/java/host/vorv/llm/LocalLlmBudgetTest.kt` | 183 | pending |
| 256 | `app/src/test/java/host/vorv/llm/LocalModelTest.kt` | 66 | pending |
| 257 | `app/src/test/java/host/vorv/llm/ModelManagerRepairLabelTest.kt` | 31 | pending |
| 258 | `app/src/test/java/host/vorv/llm/PullEventPercentTest.kt` | 77 | pending |
| 259 | `app/src/test/java/host/vorv/llm/ToolCallParserTest.kt` | 415 | pending |
| 260 | `app/src/test/java/host/vorv/llm/TransportPolicyTest.kt` | 159 | pending |
| 261 | `app/src/test/java/host/vorv/llm/provider/ApiKeyTest.kt` | 50 | pending |
| 262 | `app/src/test/java/host/vorv/llm/provider/BrainHttpTest.kt` | 67 | pending |
| 263 | `app/src/test/java/host/vorv/llm/provider/BrainTargetTest.kt` | 73 | pending |
| 264 | `app/src/test/java/host/vorv/llm/provider/ModelCatalogTest.kt` | 167 | pending |
| 265 | `app/src/test/java/host/vorv/llm/provider/ModelRescueTest.kt` | 89 | pending |
| 266 | `app/src/test/java/host/vorv/llm/provider/ProviderChainLlmTest.kt` | 167 | pending |
| 267 | `app/src/test/java/host/vorv/llm/provider/ProviderRegistryTest.kt` | 187 | pending |
| 268 | `app/src/test/java/host/vorv/project/ProjectContextTest.kt` | 96 | pending |
| 269 | `app/src/test/java/host/vorv/project/ProjectIndexCacheTest.kt` | 53 | pending |
| 270 | `app/src/test/java/host/vorv/project/ProjectIndexTest.kt` | 248 | pending |
| 271 | `app/src/test/java/host/vorv/project/ProjectRecordTest.kt` | 99 | pending |
| 272 | `app/src/test/java/host/vorv/project/RepoMapTest.kt` | 99 | pending |
| 273 | `app/src/test/java/host/vorv/selfupdate/SelfUpdateTest.kt` | 159 | pending |
| 274 | `app/src/test/java/host/vorv/service/NotificationChannelsTest.kt` | 113 | pending |
| 275 | `app/src/test/java/host/vorv/testutil/JavacFixture.kt` | 58 | pending |
| 276 | `app/src/test/java/host/vorv/tools/AttemptTest.kt` | 47 | pending |
| 277 | `app/src/test/java/host/vorv/tools/DialGuardTest.kt` | 108 | pending |
| 278 | `app/src/test/java/host/vorv/tools/FileToolsBoundsTest.kt` | 121 | pending |
| 279 | `app/src/test/java/host/vorv/tools/JsExecToolTest.kt` | 202 | pending |
| 280 | `app/src/test/java/host/vorv/tools/JsSandboxOutputCapTest.kt` | 35 | pending |
| 281 | `app/src/test/java/host/vorv/tools/LinuxRunToolTest.kt` | 131 | pending |
| 282 | `app/src/test/java/host/vorv/tools/MemoryWebToolTest.kt` | 142 | pending |
| 283 | `app/src/test/java/host/vorv/tools/NetworkGuardTest.kt` | 81 | pending |
| 284 | `app/src/test/java/host/vorv/tools/NotifyConsentTest.kt` | 76 | pending |
| 285 | `app/src/test/java/host/vorv/tools/PythonExecConsentTest.kt` | 90 | pending |
| 286 | `app/src/test/java/host/vorv/tools/ReminderWorkerPermissionTest.kt` | 107 | pending |
| 287 | `app/src/test/java/host/vorv/tools/SafPathsTest.kt` | 148 | pending |
| 288 | `app/src/test/java/host/vorv/tools/ScheduleValidatorTest.kt` | 31 | pending |
| 289 | `app/src/test/java/host/vorv/tools/SelfFixToolTest.kt` | 146 | pending |
| 290 | `app/src/test/java/host/vorv/tools/ShellQuoteTest.kt` | 115 | pending |
| 291 | `app/src/test/java/host/vorv/tools/ShellToolTest.kt` | 200 | pending |
| 292 | `app/src/test/java/host/vorv/tools/SilentFailureGuardTest.kt` | 38 | pending |
| 293 | `app/src/test/java/host/vorv/tools/WebFetchToolTest.kt` | 158 | pending |
| 294 | `app/src/test/java/host/vorv/watchdog/HotPatcherTest.kt` | 157 | pending |
| 295 | `app/src/test/java/host/vorv/watchdog/PatchKeyBackupTest.kt` | 96 | pending |
| 296 | `app/src/test/java/host/vorv/watchdog/PatchRegistryTest.kt` | 255 | pending |
| 297 | `app/src/test/java/host/vorv/watchdog/UrlShadowLoader.kt` | 29 | pending |
| 298 | `app/src/test/java/host/vorv/watchdog/UserCloseCrashTest.kt` | 103 | pending |
| 299 | `app/src/test/java/host/vorv/watchdog/WatchdogHeartbeatPathTest.kt` | 156 | pending |
| 300 | `app/src/test/java/host/vorv/web/GuardedWebViewClientTest.kt` | 131 | pending |
| 301 | `app/src/test/java/host/vorv/web/LocalAppServerTest.kt` | 148 | pending |
| 302 | `app/src/test/java/host/vorv/web/WebVerdictTest.kt` | 86 | pending |
| 303 | `build.gradle.kts` | 8 | pending |
| 304 | `docs/LEARNING.md` | 118 | pending |
| 305 | `docs/NATIVE-APP-TESTING.md` | 75 | pending |
| 306 | `docs/OWN-COMPUTER.md` | 145 | pending |
| 307 | `docs/OWN-LINUX-SYSTEM.md` | 119 | pending |
| 308 | `docs/PLAN-INDEPENDENT-APPS.md` | 210 | pending |
| 309 | `docs/SELF-UPDATE.md` | 175 | pending |
| 310 | `docs/TESTING-BUILT-APPS.md` | 66 | pending |
| 311 | `docs/research/brain.md` | 144 | pending |
| 312 | `docs/research/linux-choice.md` | 92 | pending |
| 313 | `gradle.properties` | 6 | pending |
| 314 | `gradle/libs.versions.toml` | 119 | pending |
| 315 | `gradle/wrapper/gradle-wrapper.properties` | 17 | pending |
| 316 | `settings.gradle.kts` | 26 | pending |
| 317 | `tools/bench/check_speed.py` | 105 | pending |
| 318 | `tools/bench/test_check_speed.py` | 99 | pending |
| 319 | `tools/forge/docker-rootfs.py` | 144 | pending |
| 320 | `tools/forge/ensure-sdk.sh` | 81 | pending |
| 321 | `tools/forge/fetch-linux.sh` | 115 | pending |
| 322 | `tools/forge/fetch-maven.py` | 50 | pending |
| 323 | `tools/forge/fetch-runtime.sh` | 94 | pending |
| 324 | `tools/forge/fix-proot-deps.py` | 124 | pending |
| 325 | `tools/forge/rename-needed.py` | 42 | pending |
| 326 | `tools/forge/runtime-manifest.json` | 1342 | pending |
| 327 | `tools/forge/toolchain-packages.json` | 1185 | pending |
| 328 | `tools/forge/verify-apk-payload.py` | 114 | pending |
| 329 | `tools/train/make_bundle.py` | 167 | pending |
| 330 | `tools/train/prepare_corpus.py` | 171 | pending |
| 331 | `tools/train/test_make_bundle.py` | 131 | pending |
| 332 | `tools/train/test_prepare_corpus.py` | 122 | pending |
| 333 | `tools/train/test_train_vorv_l.py` | 112 | pending |
| 334 | `tools/train/train_vorv_l.py` | 270 | pending |

## Next

At the time of writing, `brain/`, `learn/`, `data/`, `agent/ConsentGate.kt`, `computer/`, `forge/`, `healer/`, `kernel/`, `knowledge/`, `llm/`, `linux/`, `nativeapp/`, `project/`, `selfupdate/`, `service/`, all of `tools/`, `ui/` rows 148-158, `watchdog/` rows 159-165, `web/` rows 167-169 and the test sources at rows 181-190 have been read in full. The next batch is the test sources at rows 191-195 (`MigrationTest`, `SecretsStoreKeyStateTest`, `SecretsStoreMainThreadTest`, `DeliverableApkTest` and `ForgePathsTest`, 563 lines); the rest of the suite follows.
