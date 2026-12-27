# How Vorv learns, and where the loop is broken — at HEAD `d8f07b1`

**Date:** 27 December 2026. **Tree:** `d8f07b1` (0.9.89-beta). **Owner-facing:** this page answers one question honestly — *does Vorv actually learn, and does it get better?*

Short answer: **it learns, and what it learns reaches the next prompt. It does not yet evolve, and nothing in the codebase measures whether it got better.**

---

## 1. What is captured, and when

| what | captured by | when | evidence |
|---|---|---|---|
| Every turn of the conversation | `learn/LearningStore.kt` | every send | `AgentViewModel.kt:325-331` ("every turn becomes a ledger row in the same minute") |
| Every tool call and its outcome | `learn/LearningLedger.toolRow` | every tool call, success or failure | `AgentViewModel.kt:454-455`, `:734` |
| The outcome of a job (plan, failures, repairs, test result) | `appbuild/JobLessons.kt` | after every app build | `AgentViewModel.kt:1808-1829` |
| What the owner said, and what he corrected | `knowledge/MemoryLearner.kt` | every send and every correction | `AgentViewModel.kt:2028,2294,2768` |
| Facts, links and edges | `knowledge/KnowledgeGraph.kt` | on ingestion | `AgentViewModel.kt:2418-2551` |
| Beliefs, evidence, inferences, truths | `reason/Belief.kt`, `Evidence.kt`, `InferenceEngine.kt`, `TruthMaintenance.kt` | on ingestion | `AgentViewModel.kt:2063-2079,2275` |
| Skills the owner taught | `reason/SkillLibrary.kt` | on request | `AgentViewModel.kt:176` |

The ledger is a Room table with weights, dedupe and a train/val split (`learn/LearningLedger.kt`).

## 2. What is consumed, and when

Learning only matters if it changes the next prompt. It does:

- **Memory by meaning** — `knowledge/MemoryMeaningIndex.kt` + `MeaningRecall.kt`, toggled by `prefs.meaningRecall` (`AgentViewModel.kt:150,642,1306-1307`). The keyword path was killed by the owner's decision; the semantic path is the live one.
- **The knowledge web** — `knowledge/KnowledgePrompt.section` is appended to the prompt after the graph is activated (`AgentViewModel.kt:2413,2551`).
- **Job lessons** — `appbuild/JobLessons.recall` is consulted before a new build and the recalled lessons are put in the prompt (`AgentViewModel.kt:1808-1811`, `JobLessons.promptSection:80`).
- **Reasoning** — beliefs, evidence and skills are injected into the prompt section (`AgentViewModel.kt:2441-2444`).

**This part is real.** The capture is broad and the consumption is genuine.

## 3. The broken half — the round trip

```
   every turn ──► ledger ──► export JSONL ──► (a human moves it to a PC) ──► train ──► ??? ──► back on the phone
                  ▲                                                            │
                  └──────────────── nothing comes back ────────────────────────┘
```

- **Export exists.** `AgentViewModel.kt:352-372` → `learn/LearningLedger.exportJsonl(rows)` → `learn/CorpusExport.write(...)` → a JSONL file. The count in the message the owner reads is the dataset size, not the ledger size (`LearningLedger.kt:344`, fixed as A-272).
- **Import does not exist.** There is no code in `learn/` (or anywhere else) that reads a trained model, a model bundle, a weight file or an evaluation result back into Vorv. The old GPU-import path was removed with the on-phone model (`3887f1a`).
- **Training is not on the phone.** `tools/train/prepare_corpus.py`, `train_vorv_l.py`, `make_bundle.py` are host-side Python scripts that need a GPU. There is no client that rents a machine, submits a job, waits, evaluates the result and brings it back — which is what `docs/RULES.md` the "growing the model" rule requires, with a plan and a price shown first.
- **Nothing measures improvement.** There is no benchmark that runs Vorv's coding work before and after a change and compares the result. The only benchmark in the repo measures retrieval (`docs/BENCH-RETRIEVAL-2026-12-05.md`), not coding. The owner's own `WORKLOG.md` already says this.

So the honest position: **Vorv learns what it is told and recalls it by meaning. It does not yet improve its own capability, and it cannot prove that it does.**

## 4. What "always becoming better" would take — the design

This is the design of the missing half, not work that has been done. It is written here so the roadmap is concrete.

1. **Plan and price first.** The "growing the model" rule says Vorv shows the owner a plan and the price before any money is spent, through the same consent gate as everything else (`agent/ConsentPlan.kt`). The plan says: which machine, how long, what it will train, what it will cost, what happens if it loses.
2. **Export.** The ledger exports a training corpus on the phone (already works).
3. **Rent.** Vorv calls a GPU rental provider's API, uploads the corpus, starts a job, and watches it. Nothing in this exists.
4. **Train and evaluate.** Train a candidate; evaluate it against a fixed benchmark that measures *coding work*, not retrieval. The current benchmark is the wrong benchmark.
5. **Promote only if it wins.** The candidate is kept only if it beats the current model on that benchmark — the same discipline the deleted `learn/PromotionGate.kt` had, and the discipline the owner asked for when he killed the on-phone trainer.
6. **Bring it back and test on the phone.** The candidate returns, Vorv runs it on the phone, and the result is compared on real work before it is used.
7. **Prove the loop closed.** The ledger records the promotion, the benchmark delta is shown to the owner, and the run is logged. That is what makes "it got better" a fact rather than a hope.

Every step is consent-gated and priced. Nothing runs without the owner saying yes.

## 5. What is *not* wrong (so it is not re-litigated)

- The learning substrate survived the 25 December removal. The ledger, memory, knowledge web, reasoning and job lessons are all alive and in use. Only the on-phone *model* and the on-phone *trainer* died, which was the owner's decision (`3887f1a`; `docs/RULES.md`: "Training a small model on the phone from the ledger, promoted only if it wins: **KILL**").
- Memory by meaning works, and the keyword path is gone.
- The ledger's export count is honest (A-272 fixed).
- Job lessons from failed builds are recalled for later builds.

## 6. What is unproven

- **That learning measurably improves coding output.** Nothing measures it. This is the single biggest honesty gap in the app and it sits directly under the top rule.
- **That everything the owner teaches reaches the ledger.** The capture points are broad, but no test asserts that a specific correction produces a specific row and a specific recall.
- **That the promoted path would work on a phone.** It has never run, because it does not exist.
