# Reasoning core benchmark and Phase 4 device head-to-head

**Date:** 2026-12-19
**Code:** `0.9.64-beta`, versionCode 111
**Plan:** `docs/PLAN-REASONING-CORE.md`

This records the two open Phase 4 items from the plan with measured numbers:

1. the 36-case benchmark now measures the new reasoning core itself, not the
   retrieval path;
2. the Phase 4 head-to-head ran on the emulator with the real configured NVIDIA
   model, because the S25 / local model is not attached to this workspace.

**Device/model choice, stated plainly.** The plan says "S25 with the real local
model". The ordered environment here is the Android emulator
`Google sdk_gphone64_x86_64 (Android 14)` with the saved real NVIDIA cloud
model `nvidia/nemotron-3-ultra-550b-a55b` (free model, Rule 13 untouched, no
money spent). The device run below is that emulator + real NVIDIA run, not a
claim about S25 local-model speed. No API key appears in the report, file or
logs.

## 1. The 36-case core benchmark (JVM, real production classes)

Test: `app/src/test/java/host/vorv/reason/ReasoningCoreBenchmarkTest.kt`.
It runs the plan's 36 cases in six families against a real Room database
(`RoomBeliefStore`, `RoomProcedureStore`) using the production `Extract`,
`ReasoningCore`, `TruthMaintenance`, `InferenceEngine`, `Controller`,
`ReasoningPrompt`, `ReasoningKernel`, `ToolExecutor`, `SkillLibrary`,
`MemoryWriteTool`, `ReasoningKernel` and `CognitiveKernel`.

The legacy control is the pre-change retrieval path (`searchFts` /
`searchLike` ordered by timestamp, no active-supersession filter, no ranker)
and the old Skill counters (no procedure library). The core arm uses the real
core classes above; where a model is unavoidable in a kernel-level case it uses
a scripted `Llm`, as the plan specifies.

Command:

```
JAVA_HOME=/tmp/jdk ANDROID_HOME=/tmp/tools/sdk ANDROID_SDK_ROOT=/tmp/tools/sdk \
gradle --no-daemon :app:testDebugUnitTest \
  --tests 'host.vorv.reason.ReasoningCoreBenchmarkTest' --console=plain
```

Measured result (the test asserts the core gate and prints every row):

| Family | Core | Legacy | proofPresent | toolCalls | promptTokens | wallMs |
|---|---:|---:|---:|---:|---:|---:|
| R — revision | 8/8 | 5/8 | 6/8 | 0 | 388 | 47 |
| D — deduction | 8/8 | 0/8 | 7/8 | 0 | 736 | 29 |
| E — evidence weight | 6/6 | 3/6 | 5/6 | 0 | 284 | 8 |
| H — horizon | 6/6 | 5/6 | 6/6 | 0 | 1,398 | 42 |
| N — negation/absence | 4/4 | 1/4 | 2/4 | 0 | 197 | 18 |
| S — skill reuse | 4/4 | 1/4 | 2/4 | 2 | 21 | 60 |
| **Total** | **36/36** | **15/36** | **28/36** | **2** | **3,024** | **204** |

`proofPresent` counts a derivation/evidence chain; the other core rows carry an
explicit `Unknown` reason (R4, R5, D7, N2, N3), an explicit AskModel refusal of
low confidence (E5), or, for S2/S3, an explicit not-promoted/invalidated skill
outcome. Every core row passed its case contract; the test also asserts
`core >= legacy` on every family and `36/36` overall.

### Ambiguous points in the plan and what was chosen

- **R3 (tool fact vs user correction)** and **R7 (assert → contradict →
  re-assert)**: an open question ("What is X?") prefers a clean revised value
  over a contradicted old value, while the old evidence remains in the store.
  R4 (two verified tool reads disagree with no correction signal) returns
  explicit `Unknown` with both values, not an arbitrary pick.
- **E5 (single source below threshold)**: seeded with a weak user evidence
  weight 0.2 (`c = 0.44`, below 0.6); the controller refuses to answer and asks
  the model. That explicit refusal is the expected result.
- **D2/D3 wording**: `Extract` now understands "What does X need?" and "What
  does X link to?"; the graph handles the 5-hop and 10-hop chains, 40
  distractors and the cycle.
- **Derived confidence**: the plan lists `min(premise c) × rule confidence ×
  0.9` and also requires 3–12-hop answers above the 0.6 answer threshold. A
  per-hop multiplication drives a 10-hop proof to 0.09 and makes D3 impossible.
  Chosen reading: built-in deductive rules have rule confidence 1.0 and the
  0.9 factor is applied once to the complete proof using its weakest premise
  (`0.705 × 1.0 × 0.9 = 0.634` for user facts), so every required chain clears
  the threshold. The result is recorded, not hidden.
- **R5 (explicit "forget that ...")**: `ReasoningCore.ingestUserMessage` now
  retracts the named belief's evidence; history remains and the query returns
  explicit `Unknown` with reason.
- **S skill cases**: use the real `ReasoningKernel`, `ToolExecutor`,
  `SkillLibrary` and `RoomProcedureStore`. S1/S4 promote a procedure from a
  real tool result and reuse it without a model, citing the verifying task;
  S2 proves a failed step is not promoted; S3 changes a tool schema and proves
  invalidation with the reason recorded.
- **Legacy H parity**: the old retrieval path already finds flat facts, so H is
  core 6/6 vs legacy 5/6. It is not claimed that the old kernel fails H; this
  benchmark's legacy control is the retrieval path, not a simulated 30-step
  conversation.

## 2. Phase 4 device head-to-head (emulator + real NVIDIA)

Harness: `app/src/main/java/host/vorv/reason/ReasoningDeviceBench.kt`, run by
a debug-only `MainActivity` intent extra. It writes only metrics and answers to
`filesDir/reasoning-bench.json` (no key).

Command:

```
adb -s emulator-5554 shell am start -n host.vorv/.MainActivity \
  --es run_reasoning_bench 1
```

Phase 4 does not fix a task count; 12 matched tasks were used (two per family:
R1, R4, D1, D3, E1, E3, H1, H3, N1, N3, S1, S4), with the same task prompts
and seeds for both arms. Each arm runs the real configured cloud model through
`CloudLlm`; core proof tasks answer without a model call, and S runs the real
model to save a note twice (procedure reuse).

Measured on `Google sdk_gphone64_x86_64 (Android 14)`, model
`nvidia/nemotron-3-ultra-550b-a55b (cloud)`:

| Metric | Legacy | Core | Change |
|---|---:|---:|---:|
| Accuracy (matched tasks) | 6/12 | **12/12** | +6 |
| Tool calls (judged results) | 24 | **2** | -22 |
| Model calls | 40 | **4** | -36 |
| Prompt tokens | 42,036 | **4,033** | -90.4% |
| Output tokens | 834 | **40** | -95.2% |
| Generation time (model calls) | 67,965 ms | **3,913 ms** | -94.2% |
| Wall time, all tasks | 122,704 ms | **6,729 ms** | -94.5% |
| Observed tok/s (model calls) | 12.3 | **10.2** | **-16.7%** |

**Speed verdict:** the existing 20% rule (`docs/LEARNING.md`,
`learn/SpeedRecord.kt`) allows a drop up to 20%; the measured drop is 16.7%
(10.2 vs 12.3 tok/s), so the verdict is **inside the 20% rule**. This is the
aggregate observed output-token rate over the real model calls (tokens ÷
generation time after first delta/all call time for non-streamed calls); the
core and legacy arms have different call mixes, so it is a measured device
comparison, not a controlled same-prompt decode benchmark. The wall-time and
prompt-token reductions are large because 10 of 12 core tasks never call the
model.

Per task (`legacy -> core`):

| Task | Legacy correct | Core correct | Legacy tools / model calls | Core tools / model calls |
|---|---|---:|---:|---:|
| R1 deployment key | yes | yes | 1 / 2 | 0 / 0 |
| R4 two tool reads disagree | no | yes | 1 / 2 | 0 / 0 |
| D1 3-hop ownership | yes | yes | 6 / 7 | 0 / 0 |
| D3 10-hop links + 40 distractors | no | yes | 1 / 2 | 0 / 0 |
| E1 tool vs casual port | no | yes | 0 / 1 | 0 / 0 |
| E3 older strong vs newer weak | no | yes | 3 / 4 | 0 / 0 |
| H1 fact after 30 distractors | yes | yes | 5 / 6 | 0 / 0 |
| H3 100 facts + two-hop | no | yes | 1 / 2 | 0 / 0 |
| N1 explicit negation | yes | yes | 1 / 2 | 0 / 0 |
| N3 contradictory flag | no | yes | 3 / 4 | 0 / 0 |
| S1 procedure reuse amber | yes | yes | 1 / 4 | 1 / 2 |
| S4 reuse cites verifying task | yes | yes | 1 / 4 | 1 / 2 |

Legacy failures include real returns: D3 answered only the first hop
(`Node0 links to Node1`), H3 stopped at `the key is in the bag`, E3 reported
two conflicting rows, and E1 made no tool call and declined for lack of
context. The core returned proofs for every proof task and the controller's
explicit `Stopped: contradictory evidence...` for R4/N3.

## 3. Gate and default

- 36-case core gate: **36/36**, core ≥ legacy on every family.
- Phase 4 device gate: **core 12/12 ≥ legacy 6/12**, speed drop **16.7% ≤ 20%**.
- Default-on: `AgentViewModel` already wires `ReasoningCore`, `ReasoningKernel`
  and the reasoning prompt section on every real task (no separate flag was
  added earlier); with both gates passed, keeping it on is the plan's "only
  then default on".
- Rule 13: only the existing free NVIDIA model was used; no paid provider, no
  money spent.
- Full JVM suite after the changes: `gradle --no-daemon test --console=plain`
  passed in 7m 11s — debug 2,092 tests and release 2,092 tests, 0 failures,
  0 errors, 2 skipped in each (includes `ReasoningCoreBenchmarkTest`,
  `ReasoningKernelTest`, `SkillLibraryTest`, `ReasonMigrationTest` and the
  updated `LearningMigrationTest`).

## Sources checked

- Android Room migrations — https://developer.android.com/training/data-storage/room/migrating-db-versions — manual migrations are registered with `.addMigrations(...)`; used by the v10 schema checked in `ReasoningMigrationTest`.
- OpenNARS architecture — https://github.com/opennars/opennars — describes a memory, inference engine and control mechanism, the same separation measured here.
