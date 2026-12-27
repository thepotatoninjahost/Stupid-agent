> **Stale — 27 December 2026.** This page documents the on-device brain, the tensor engine, `VorvCore` and the on-phone trainer. **All of that was deleted on 25 December 2026** by the owner's decision (commit `3887f1a`). What Vorv learns now, what it recalls and by what means, and exactly where the learning→training→promotion loop is broken, is **`docs/LEARNING-EVOLUTION.md`**. Nothing below has been erased.

# Learning — what the on-device brain is, and what has actually been measured

This file is the record the plan asks for: every claim here is a measurement made
by this repository's own tests or on the phone, or it is marked **not measured**.

## What the agent knows about the project it is editing

Step 7's rule: the model is told what is actually there, never a confident blank.
`project/ProjectContext` is pure, so its wording and its budget are pinned by
`ProjectContextTest`; the outline comes from `ProjectIndex` and is cut at a token
budget that says it was cut. What is **not measured** yet: this has never run
against a real 10,000-file folder on the phone — the tests use synthetic trees.

## Where the pieces live

| Piece | File | What it does |
|---|---|---|
| Tensor engine | `app/src/main/java/host/vorv/learn/Tensor.kt` | Forward and backward for every operation the model uses; AdamW. Pure Kotlin, no native code. |
| Model | `learn/VorvCore.kt` | Small decoder transformer with grouped-query attention. Four rungs — labelled 4M, 33M, 80M and 150M — with measured parameter counts 4,984,064 / 26,219,008 / 62,929,152 / 118,520,832, each with its measured training-memory requirement. |
| Tokenizer | `learn/Tokenizer.kt` | Byte-level BPE trained from this owner's own ledger text. |
| Weights store | `learn/WeightsStore.kt` | One folder per generation, big-endian CRC32 in the file, SHA-256 in the manifest, atomic writes. |
| Inference | `learn/Inference.kt` | Perplexity, generation, tokens/second, bits per token (`bitsPerToken`; not normalised per byte). |
| Trainer | `learn/Trainer.kt` | Trains a candidate from the ledger, measures held-out loss, asks the promotion gate. |
| Gate | `learn/PromotionGate.kt` | Refuses a candidate that is not non-decreasing on every axis. |
| Generations | `learn/GenerationStore.kt` | Numbered generations, a champion pointer, one-tap rollback by pointer swap. |
| When it runs | `learn/TrainingWorker.kt` | WorkManager job enqueued on the owner's tap with **no** charging, idle or battery-not-low constraints, and its own foreground service while it trains. |
| What the owner sees | `ui/screen/BrainScreen.kt`, `learn/BrainReport.kt` | Champion, generations, refusal sentences, run history, loss chart, rollback. |

## Rungs, and what each costs

`VorvCore.trainingBytes(config)` counts parameters **and** gradients, AdamW's two
moments, and `activationFactor` sequence slots of activations at 4 bytes. The
trainer never picks a rung it cannot hold: `chooseTrainingRung(budgetBytes)`
returns the largest rung that fits and lists the ones it skipped with the bytes
each would have needed. A demotion therefore always names its measurement.

On a Galaxy S25 (12 GB RAM, `largeHeap`, roughly 512 MB process heap), the
budget is 55% of the heap — about 281 MB — which selects the SMALL rung. The
larger rungs stay reachable on the GPU path or a future native engine; they are
not silently substituted.

## What has been measured

- 244 local JVM tests in `learn/` (counted 2026-12-19, including `EvalSuiteVersionProbeTest`): gradients match finite differences (tolerance 0.02),
  AdamW converges on a toy problem, weights reload byte-for-byte, a truncated
  file is refused by CRC and by SHA-256, a tokenizer wider than the model is
  refused instead of crashing, the gate refuses flat and regressing candidates,
  rollback moves the champion pointer back and leaves both generations on disk.
- Held-out loss is measured in bits per token — the unit the metric actually
  computes (`ln(perplexity)/ln 2`); it is not normalised per byte.

## The way back from the GPU (Step 10a)

The quality model is trained away from the phone and returned as one zip. The
phone is the judge, not the recipient:

1. On a free GPU (Kaggle T4×2 is the primary, Colab T4 the backup) run
   `tools/train/train_vorv_l.py` on the corpus export. It writes an adapter and
   `metrics.json`, and refuses to save anything if the tuned loss did not beat the
   base loss.
2. Merge the adapter and convert it to `.gguf`, run the app's probes on it, and
   pack the result with `tools/train/make_bundle.py`. That packer refuses a stub
   model, a run with no held-out loss, no corpus fingerprint, a different suite
   version, or probe results missing a kind — a weak bundle fails on the GPU
   where it is cheap to see.
3. On the phone: Brain screen → **Bring a GPU generation** → pick the zip.

What the phone does with it, in order: unwraps it, hashes the model as it writes
it, compares that fingerprint and the byte count with the manifest, refuses a
model under 64 MiB as a stub, checks the suite version matches this build, checks
every probe kind is counted, and then asks the promotion gate whether this model
beats the generation currently serving. Accepted → it becomes the champion. It
lost on the gate → the file is kept as a generation with the sentence that says
why, and nothing serves it. It could never serve (stub, stopped download, corrupt
file, wrong suite, a kind missing) → the file is deleted and no generation is
written.

Serving: before the downloaded base model, the engine asks the generation index
for a champion of GPU origin whose file still verifies, and loads that instead —
NPU first, CPU second. If it will not start, the reason is logged and shown in the
header and the base model answers, so a bad generation costs speed, not the app.

Not yet done: no bundle has been produced from this owner's corpus yet, and no
trained generation has been loaded on the S25, so nothing here is a release claim
about the 9B model's quality. The checks and the load order are tested on the JVM;
the 4 GB load itself is not measured on the phone.

## The speed record: no build may be more than 20% slower

Every completed training run writes one row to `speed.tsv` in the brain folder —
generation, architecture, tokens per second, timestamp — and prints the number in
that run's message on the Brain screen. The comparison is the plan's rule: the new
row is measured against the last row of the same architecture, a drop of up to 20%
is allowed and named, and a drop above 20% is printed as `REFUSED: …` instead of
being accepted quietly (`learn/SpeedRecord.kt`, nine JVM tests).

The same rule runs in CI on `docs/BENCHMARKS.tsv`, through the same
`SpeedRecord.verdict` code the phone uses (`SpeedRecordFileTest`), and as a
standalone tool with its own 11 tests (`tools/bench/check_speed.py`): every
recorded build is compared with the build before it of the same architecture, and
a drop above 20% fails the build. That file holds only
the rows measured on a phone; with no rows it prints "no speed has been measured
on a phone" and claims nothing.

The rule is implemented and tested on the JVM; the real numbers on the S25 arrive
with the first run on the phone. Until then the record is empty, and an empty
record is shown as "first record", never as "no regression".

## Not measured yet

- Tokens per second on the actual phone. The first training run on the S25 writes
  that row; until then the record is empty and no speed claim is made.
- NEON and fast softmax: **not adopted, measured nothing yet.** The rule stands —
  each is adopted only at ≥ 1.5× measured speed-up on the device, otherwise this
  line is updated with the measurement and the step still counts as passed.
- The 9B reasoner (Vorv-L): the GPU path exists (`tools/train/`), but no
  generation has been trained from this owner's corpus yet, so no release claim
  is made about it.
