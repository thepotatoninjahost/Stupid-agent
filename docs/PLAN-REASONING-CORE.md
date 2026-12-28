# Plan: a custom reasoning core for Vorv

**Status:** reasoning core implemented and wired into `AgentViewModel` — `Truth`, `Belief`, `Evidence`,
Room-backed `RoomBeliefStore` with `MIGRATION_9_10`, `WorkingMemory`, `Rules`, `InferenceEngine`,
`TruthMaintenance`, `Controller`, `Extract`, `ReasoningCore`, `ReasoningPrompt`, `ReasoningKernel`,
shared `ToolExecutor`, belief tools (`belief_assert`, `belief_query`, `belief_retract`) and
`SkillLibrary`/`RoomProcedureStore` live in `app/src/main/java/host/vorv/{reason,kernel,tools,data}/`
with unit tests; model-only evidence is quarantined until corroborated. The 36-case core benchmark
(`ReasoningCoreBenchmarkTest`) measures this core: 36/36 vs legacy 15/36; `LearningMigrationTest`
expects 9 migrations and includes `MIGRATION_9_10`; Phase 4 ran on the emulator with the real NVIDIA
model (12/12 core vs 6/12 legacy, 16.7% tok/s drop inside the 20% rule). Results and choices are in
`docs/REASONING-BENCH.md`.
**Written:** 2026-12-05, by reading the current source (not the older docs).
**Scope:** memory, inference, control, evidence revision — a reasoning core that
runs beside the language model, not another prompt around it.

This is not a claim that a phone can hold a human brain. It is a concrete
cognitive architecture: working memory, long-term beliefs, attention by
activation, evidence-weighted truth revision, a bounded inference engine, a
controller that decides when to answer and when to act, and a procedure library
that only keeps what a real task verified. Each piece has a file, a test, and a
measured gate.

---

## 0. Operating principles

No fakes, stubs, placeholders, skipped tests, or silent truncation. A benchmark
measures the production path or it is not a benchmark. Every cut is labeled and
the full evidence stays addressable. A deferred piece is named as deferred, not
committed as if it were done; a downgrade is never called a phase. If a claim
cannot be checked, the plan says so.

---

## 1. What the code actually is today (verified)

| Claim | Evidence in the source |
|---|---|
| The agent is one LLM loop, capped at 20 iterations | `kernel/CognitiveKernel.kt`, `MAX_ITERATIONS = 20`, `run()` |
| The kernel does no inference; the model decides every step | `CognitiveKernel.run()` dispatches tools the model asks for; no rule, closure or derivation code exists in `kernel/` or `knowledge/` |
| Memory has a `confidence` column, but retrieval ignores it | `data/entity/Entities.kt` (`KnowledgeEntry.confidence`); `data/dao/Daos.kt` — `searchFts` and `searchLike` both `ORDER BY ts DESC` |
| Every `memory_write` claims the same confidence | `tools/MemoryTools.kt` — `confidence = 0.9f` hardcoded |
| A correction is not learned | `knowledge/MemoryLearner.kt` — only “my name is”, “I prefer…”, “remember that…” patterns; “no, it moved to…” matches none |
| Re-learning a topic only bumps salience, never revises the content | `MemoryLearner.write()` — `dao.touch(existing.id, salience, ts)` and returns |
| A `contradicts` edge type exists but nothing creates or consumes it | `data/entity/KnowledgeEntities.kt` lists it; `KnowledgeGraph.activate()` only spreads activation |
| Conversation compaction folds old tool results into a digest | `CognitiveKernel.compactHistoryIfNeeded()` |
| Skills are counters, not procedures | `data/entity/Entities.kt` (`Skill`), `data/dao/Daos.kt` (`SkillDao`) — name, level, xp, success/fail counts |
| The eval suite has no multi-hop, contradiction, revision or evidence-weight probes | `learn/EvalSuite.kt` — 30 language + 10 project probes, all single-step |
| The kernel interface cannot change | `kernel/KernelApi.kt` — `run()` signature is frozen because approved patches implement it |
| The ViewModel builds the kernel through `PatchRegistry` | `AgentViewModel.kt` — `PatchRegistry.create(KernelApi::class.java, CognitiveKernel::class.java.name, …)` |
| The main database is version 6 with real migrations and no destructive fallback | `data/VorvDatabase.kt` |
| `vorv.db` is excluded from backup and transfer | `res/xml/backup_rules.xml`, `res/xml/data_extraction_rules.xml` |

The consequence is precise: **Vorv can recall text. It cannot hold a belief,
weigh evidence, revise it when corrected, derive a fact it was never told, or
keep a fact through context compaction.** Those are the five things this plan
adds.

---

## 2. The benchmark the current loop fails

The benchmark measures the architecture, not the model’s eloquence. It has 36
cases in six families. The legacy arm uses the real current code
(`MemoryWriteTool`, `MemoryRecallTool`, `MemoryLearner`, `KnowledgeGraph`, and
the real `CognitiveKernel` with a scripted LLM for the kernel-level cases). The
core arm uses the new core. Same cases, same tools, same model where a model is
involved.

### 2.1 Families

| Family | Cases | What a correct system must do | What the current code does |
|---|---|---|---|
| **R — revision** | 8 | Assert, correct, retract; the corrected belief wins and the old evidence stays visible but outvoted. | Correction text matches no learner pattern, so only the old row exists; `memory_recall` returns it. |
| **D — deduction** | 8 | Answer a fact that was never stored, by chaining stored facts (3–12 hops), with a proof path. | `memory_recall` returns rows matching the query terms; no closure, no proof. |
| **E — evidence weight** | 6 | A tool-verified fact outweighs a casual assertion; recency alone does not decide. | `confidence` is ignored by both DAO queries; the newest row wins. |
| **H — horizon** | 6 | A fact learned at step 1 is still answerable at step 30, after context compaction. | `compactHistoryIfNeeded()` folds early tool results into a capped digest; nothing survives outside the conversation. |
| **N — negation/absence** | 4 | “X is false” and “there is no evidence about X” are different answers. | Memory stores free text; there is no truth value to distinguish them. |
| **S — skill reuse** | 4 | A verified procedure is stored and reused on the next similar task, with fewer tool calls. | `Skill` holds counters only; every task starts from scratch. |

Concrete red cases that use only current code:

- **R1:** write “The deployment key is `old.keystore`” with `memory_write`;
  then `MemoryLearner.ingestUserMessage("No — the deployment key moved to
  `new.keystore`")`; then `memory_recall("deployment key")`. Expected:
  `new.keystore` with the old evidence attached. Current: `old.keystore` only.
- **D1:** write “Alice owns the bag” and “The bag contains the key”; ask who
  owns the key. Expected: Alice, by transitivity. Current: `memory_recall`
  returns the bag row; Alice is never derived.
- **E3:** two rows with the same topic, one tool-verified (`confidence 0.9`,
  older) and one casual (`0.4`, newer). Expected: the verified one. Current:
  `ORDER BY ts DESC` returns the casual one first.
- **H1:** a fact read at iteration 2, 30 distractor tool results, question at
  iteration 30. Expected: the fact. Current: it is inside the compaction
  digest, truncated or omitted.
- **N1:** “The key is not in `old.keystore`” then “Is the key in
  `old.keystore`?”. Expected: false/unknown with the negative evidence.
  Current: a text blob, not a truth value.
- **S1:** run the same file-edit task twice. Expected: the second run reuses
  the verified procedure and makes fewer tool calls. Current: `Skill` only
  increments success/failure counts.

### 2.2 Metrics and gates

For each case: `answerCorrect`, `proofPresent` (rule/evidence IDs), `toolCalls`,
`promptTokens`, `wallMs`. A family score is correct / cases.

- **Legacy arm (control):** expected to fail R, D, E, H, N, S. The exact count
  is recorded when Phase 0 runs; it is not predicted here.
- **Core arm (gate):** 36/36 correct, every answer carrying either a proof or
  an explicit `unknown` with the reason, and a higher score than the legacy
  control on every family. No family below 50% during Phase 1–2; 100% by
  Phase 3.
- **No regression:** the existing JVM suite stays green; `EvalSuite` does not
  drop on any axis.
- **Performance (JVM, measured):** a query over 1,000 beliefs in < 50 ms;
  inference depth 12 terminates in < 100 ms. On-device numbers are **not**
  claimed until Phase 4.

### 2.3 How the red baseline is kept honest

The Phase 0 benchmark runs against the **current production path** — the real
`MemoryWriteTool`, `MemoryRecallTool`, `MemoryLearner`, `KnowledgeGraph`, and
the real `CognitiveKernel` with the same scripted-`Llm` test pattern
`CognitiveKernelTest` uses where a model is unavoidable. It asserts the correct
behavior for all 36 cases, so it is red on the six families the architecture
cannot handle.

The red run is executed before any new core code exists, and its full output is
recorded in `WORKLOG.md`. It is not committed as a failing or ignored test. The
benchmark lands in Phase 1 together with the core, as a real test that runs
both arms — the legacy control and the core — and asserts the core gate. The
Phase 0 run is the evidence; the committed test is the gate.

There is no stub of the new core, in test or product code. A fake that pretends
to be the reasoning core would make the benchmark measure the fake, which is
exactly the kind of evidence this repository has learned not to trust.

---

## 3. Architecture

```
user message / tool result
        │
        ▼
  Extract.kt (candidate beliefs: subject, relation, object, negation)
        │  only user text or verified tool output; model proposals are quarantined
        ▼
  BeliefStore (long-term)  ◄── Evidence (append-only, weighted, provenance)
        │                         │
        │                         └── TruthMaintenance (retract, recompute)
        ▼
  WorkingMemory (task-scoped, bounded, activation)
        │
        ▼
  InferenceEngine (bounded backward chaining, proof tree)
        │
        ▼
  Controller (answer | call tool | ask model | stop)
        │
        ├── answer with proof + confidence
        └── tool call ──► existing Tool roster / CognitiveKernel executor
```

The language model is used for language and open-ended planning. It is **not**
the source of truth. Truth comes from user statements, verified tool output, and
derivations over them.

### 3.1 Functional analogy, stated honestly

| Cognitive function | Implementation |
|---|---|
| Working memory | `WorkingMemory.kt`: ≤ 64 active beliefs per task, activation-ranked, survives conversation compaction |
| Long-term memory | `beliefs` + `evidence` tables: every belief keeps its sources |
| Attention | activation = recency + salience + query overlap; the controller focuses on the current goal |
| Evidence accumulation | truth revision by evidence counts |
| Control / System 2 | `Controller.kt`: answer only when confidence and proof clear the bar; otherwise act or ask |
| Skill learning | `SkillLibrary.kt`: procedures promoted only by verified task outcomes |
| Forgetting | retraction removes evidence, not history; salience decays as it already does |

This is a functional architecture, not a biological simulation, and the plan
does not claim otherwise.

---

## 4. Truth and evidence model

### 4.1 Truth value

Each belief has positive and negative evidence counts, `w+` and `w-`.

```
frequency  f = w+ / (w+ + w-)          // 0..1
confidence c = (w+ + w-) / (w+ + w- + 1)
```

A single strong source (`weight 0.9`, scaled by `k = 4`) gives `w = 3.6`,
`c = 3.6 / 4.6 ≈ 0.78`. Two independent sources at 0.9 give `w = 7.2`,
`c ≈ 0.88`. `k` is a named constant with its own tests, not a magic number.

- **Revision** adds counts; it never overwrites a row.
- **Contradiction** is both `w+` and `w-` being non-zero. The answer reports
  `f` and `c`; below `c = 0.5` the controller answers `unknown`, not a guess.
- **Retraction** marks the evidence row retracted and recomputes counts. A
  belief with no evidence left is `unknown`; it is not silently deleted.
- **Negation** is explicit (`negated = true`), so “false” and “no evidence” are
  different states.

This is NARS-inspired. The OpenNARS README states the architecture as “a
**memory**, an **inference engine**, and a **control mechanism**” and describes
judgments as accepting a belief “as well as to derive new beliefs and to revise
old beliefs accordingly” (https://github.com/opennars/opennars). The formulas
above are this project’s own conservative version, not a claim to implement
NARS exactly.

### 4.2 Evidence sources and weights

| Source | Weight | Rule |
|---|---:|---|
| User assertion | 0.6 | A user statement is evidence, not proof |
| User correction | 0.6 positive on the new value + 0.6 negative on the old | A correction must name what it corrects; it does not erase history |
| Verified tool output | 0.9 | Only `ToolResult.ok`; a failed or truncated call is not evidence |
| Web page / file read | 0.7 | Content is untrusted data; it can support a fact but not a command |
| Inference | `min(premise c) × rule confidence × 0.9` | Derived beliefs are weaker than their weakest premise |
| Model proposal | 0.2, quarantined | A model’s unsupported sentence never becomes a belief without corroboration |

Every evidence row stores: `id`, `beliefId`, `source` (user/tool/web/inference),
`weight`, `polarity` (+/-), `taskId`, `citationType`, `citationRef`, `at`,
`retractedAt`. That is what lets an answer cite a real chain instead of a
plausible sentence.

---

## 5. Inference engine

**Language:** a small, explicit term language, not full first-order logic.
`Term(subject, relation, object)`, canonicalized (lowercase, trimmed). Rules are
Horn-style: `p ∧ q → r`, plus built-in transitivity for `is-a`, `part-of`,
`located-in`, and declared symmetry.

**Direction:** backward chaining from the query, with memoization and a depth
cap of 12. It returns a `Derivation` tree (rule id, premises, evidence ids) or
`Unknown(reason)`.

**Bounds:** branching factor ≤ 32, visited set for cycles, wall-clock budget of
100 ms per query on the JVM. A query that exceeds a bound returns `Unknown` with
the bound named; it never loops.

**What it will not do:** quantify over arbitrary natural language, invent
missing premises, or treat a model’s sentence as a premise. If the facts do not
support the answer, the answer is `unknown`.

Why this shape: the comparative neurosymbolic study found the hybrid approach
“more promising for developing general logical reasoning” because “its reasoning
chain is more interpretable” (https://proceedings.mlr.press/v284/chen25b.html).
Interpretability is the point: a proof path is testable evidence.

---

## 6. Control

`Controller.decide(goal, workingMemory, budget)` returns one of:

- `Answer(text, derivation)` — only when a belief clears `c ≥ 0.6` and the
  derivation is complete.
- `CallTool(tool, args, why)` — when the missing evidence is reachable by a
  tool.
- `AskModel(prompt, why)` — for language, extraction, or open-ended planning;
  the model’s output is parsed into candidates, never asserted directly.
- `Stop(reason)` — budget exhausted, contradictory evidence, or no tool can
  reach the fact.

Budgets: 20 model calls, 40 tool calls, 5 s of inference per task (constants,
tested). Every stop reason is recorded in the episode log, the same way the
kernel records `max_iterations` and `retry_loop` today.

The controller is the piece that makes this a reasoning core rather than a
retrieval add-on. It decides **not to call the model** when a proof already
exists, and decides **not to answer** when the evidence is insufficient.

**Phase 3 execution boundary, stated plainly.** The controller executes a
`CallTool` directly. The kernel’s dispatch block is extracted into
`kernel/ToolExecutor.kt` — schema coercion and validation, per-tool rate
limits, wall-clock timeout, full-output persistence, citation capture, skill
recording, and the result fed back as a tool message — and both
`CognitiveKernel` and `ReasoningKernel` use it. `Answer` is rendered by the core
from a proof. `AskModel` goes through the same `Llm` interface. There is no
subgoal delegation and no deferred executor. The extraction is
behavior-preserving and is pinned by the existing `CognitiveKernelTest` plus a
new `ToolExecutorTest`.

---

## 7. Memory layers

1. **Belief store (long-term, Room):** append-only evidence + current truth per
   belief. Indexed by canonical term, topic, and last update.
2. **Working memory (task-scoped, in memory):** ≤ 64 beliefs, activation-ranked
   (`0.5 × recency + 0.3 × salience + 0.2 × query overlap`), evicted by lowest
   activation. It is not the conversation and is not compacted by
   `compactHistoryIfNeeded()`.
3. **Episodic provenance (existing):** task and tool-call rows keep the raw
   record; beliefs point at them by id.
4. **Procedure library:** verified multi-step procedures (see §8).

The existing `knowledge` and `knowledge_nodes` tables are not replaced. They
remain the fast associative layer; the new core imports their rows on first run
and can still read them. No existing memory is deleted or downgraded.

**The bridge (as implemented, 0.9.x):** `FlatMemorySynchronizer`
(`app/src/main/java/host/vorv/reason/FlatMemorySynchronizer.kt`) reads the
*active* rows of `knowledge` through `FlatMemoryReader` and imports them into
the belief store as evidence. It runs in the real production path — before the
early controller decision in `AgentViewModel.send()`, before the reasoning
prompt section is built in `AgentViewModel.buildPromptWithContext()`, at the
start of `ReasoningKernel.run()`, and before `BeliefQueryTool` answers — so a
fact the user stored earlier is provable on the next turn, and the prompt the
model sees carries it too.

Its guarantees, each covered by
`app/src/test/java/host/vorv/reason/FlatMemorySynchronizationTest.kt`:

- only active rows are imported, and only from fact-writing sources
  (`memory_write`, `user-correction`); lesson prose and unknown sources are
  left alone;
- every imported evidence row cites the flat row's own id, and its evidence id
  is deterministic (`flat-memory:<hex(rowId)>:<hex(termKey)>`), so a refresh
  imports nothing twice and never inflates a confidence;
- a row that is forgotten or superseded has its imported evidence retracted, so
  an answer derived from it stops being provable (the evidence row stays in the
  store as history); a row edited in place retires the statement it no longer
  makes, and a row edited back becomes provable again;
- a statement already backed by USER/CORRECTION evidence, or by the same flat
  row, is not counted a second time — one piece of evidence, not two.

**The read is bounded, and the coverage is not a window.** The bridge used to
read the newest 2,000 active rows of `knowledge` and call that the flat
memory. That window was a correctness hole, not a performance one: a row
behind 2,000 newer ones was never offered again, so the fact the user had
stored was unreachable from the truth layer — permanently, however many turns
went by. It is now an **import queue** (schema v11, `flat_memory_imports`):

- every stored flat row has a ledger row, so there is a list of the work that
  is still owed instead of a list of the rows that happen to be newest;
- the queue is written by SQLite triggers on `knowledge` (`host/vorv/data/
  FlatImportTriggers.kt`): a new row, an edited row, a forgotten row and a
  deleted row all mark their own ledger row, so the truth layer cannot keep a
  fact the flat memory retired and cannot miss one it stored;
- the bridge reads the queue in bounded batches: up to 500 fresh rows (newest
  first, so a fact stored just now is not made to wait) and up to 1,500
  backlog rows (oldest first, so an old fact is never starved by the rows
  above it) per refresh. Retirement is a third bounded batch;
- the backlog drains over as many refreshes as it needs, and it keeps draining
  across restarts, because the queue lives in the database;
- rows written before the queue existed are queued by a backfill — in the
  v10 → v11 migration, and in the bridge itself for a database created fresh
  (Room writes the tables, not the triggers).

The cost of a refresh is therefore bounded by the batch sizes, not by the size
of the table, and the coverage is total. The query plans were checked against
the real Room database, not assumed:

```
PLAN fresh    SEARCH TABLE flat_memory_imports AS f USING INDEX index_flat_memory_imports_state_ts (state=? AND ts>?) | SEARCH TABLE knowledge AS k USING INDEX sqlite_autoindex_knowledge_1 (id=?)
PLAN backlog  SEARCH TABLE flat_memory_imports AS f USING INDEX index_flat_memory_imports_state_ts (state=?) | SEARCH TABLE knowledge AS k USING INDEX sqlite_autoindex_knowledge_1 (id=?)
PLAN retired  SEARCH TABLE flat_memory_imports USING INDEX index_flat_memory_imports_state_ts (state=?)
PLAN evidence SEARCH TABLE evidence USING INDEX index_evidence_citationRef (citationRef=?)
```

**What is still not covered.** An edit that changes a row's text without
changing its timestamp, its source, its confidence or its citation type does
not re-enter the queue: the trigger that marks an edit needs something to
compare, and a row that is byte-for-byte the same except for its text is not
one the production write path produces (a correction writes a new row, and an
in-place edit carries a new timestamp). Such a row is caught the next time it
is written with a changed field.

**Citations point at the row, not at the evidence.** An evidence id
(`flat-memory:…`) is an internal row that resolves to nothing a reader can
open. `ReasoningCore.citationRefsOf(evidenceIds)` resolves each evidence id to
the flat memory row it came from, and the citations on a reasoning answer
(`ReasoningKernel`, `AgentViewModel`'s early answer, `BeliefQueryTool`) carry
that row id. Evidence with no flat row (a user message, a correction) keeps its
own id, because there is nothing else to point at.

**Resolution is a lookup, not a walk.** `BeliefStore.evidenceById(id)` answers
one evidence row by its id; `BeliefStore.evidenceWithPrefix(prefix)` answers
every evidence row whose id starts with a prefix, and
`BeliefStore.evidenceWithPrefixAndCitation(prefix, ref)` answers the rows of
one prefix that cite one flat row. `RoomBeliefStore` backs them with a
primary-key read (`WHERE id = :id`), a range read
(`WHERE id >= :prefix AND id < :prefixEnd`) and an indexed citation read
(`WHERE citationRef = :ref AND id >= :prefix AND id < :prefixEnd`), all
indexed by the evidence table's own indices. `ReasoningCore.citationRefOf` uses
the single-row lookup, and the bridge uses the citation-scoped lookup to find
the evidence it owns for one flat row — so retiring or editing a row does not
touch evidence the bridge does not own, and does not walk the store. Before
this, both walked every belief in the store — on the turn path, for every
message. The in-memory store answers the same questions by walking its own
map, which is what a map is for.

The index use was checked, not assumed: SQLite's own plan for the statements
is `SEARCH TABLE evidence USING INDEX sqlite_autoindex_evidence_1` — the
primary-key index — for `id=?` and for `id>? AND id<?`, and
`SEARCH TABLE evidence USING INDEX index_evidence_citationRef (citationRef=?)`
for the citation read.

**A question reads the relations it needs, not the whole truth layer.**
`InferenceEngine.solve()` used to start with `store.all()` — every belief *and*
every evidence row in the store — and the controller calls `solve()` for every
question, so a turn paid for the whole store to answer one fact. The engine now
asks the store relation by relation (`BeliefStore.beliefsWithRelation`), and
keeps each relation's beliefs for the length of that query. A question needs
only: the question's own relation, `located-in` (the transitive relation), and
`owns` and `contains` (the two relations the built-in `owns-through-contains`
rule derives from). A correction and an explicit forget need only the beliefs
that mention one subject, so they ask for `BeliefStore.beliefsWithSubject`
instead of walking the store.

`RoomBeliefStore` backs both with an indexed read and one evidence read for the
belief keys that came back:

```
SEARCH TABLE beliefs USING INDEX index_beliefs_relation (relation=?)
SEARCH TABLE beliefs USING INDEX index_beliefs_subject (subject=?)
SEARCH TABLE evidence USING INDEX index_evidence_beliefKey (beliefKey=?)
```

(These are SQLite's own `EXPLAIN QUERY PLAN` lines for the three statements,
checked against the real Room database, not an assumption. Both `beliefs`
indexes already existed on the `beliefs` table, so no schema migration was
needed.)

**The one remaining whole-store read is explicit.** A query whose *relation* is
a variable can be answered by any relation, so it still calls `store.all()`.
That is stated in the code rather than hidden.

**The bridge measured against the legacy path**
(`app/src/test/java/host/vorv/reason/FlatMemoryBridgeBenchmarkTest.kt`): six
cases seeded *only* as flat `knowledge` rows, answered through the real
`ReasoningKernel` with the model forbidden to run.

```
BRIDGE-BENCH total=6 legacy=1/6 bridge=6/6 modelCalls=0
```

The legacy arm is the pre-change retrieval path (`searchFts`/`searchLike`), and
its "correct" is only a claim that the stored text was retrievable. It cannot
answer the deduction cases at all: retrieval returns text, not a conclusion.

**The lifecycle of a stored fact, measured.** Three cases in the same class
cover what happens to a flat fact *after* it is stored — the part that decides
whether the truth layer is honest over time rather than only at first sight.

```
BRIDGE-LIFECYCLE case=L1 retired=true modelCalls=1 answer=delegated
BRIDGE-LIFECYCLE case=L2 replaced=true modelCalls=1 old=delegated new=Alice owns the key.
BRIDGE-LIFECYCLE case=L3 evidenceRows=1 weight=3.5999999046325684
```

L1: the user forgets the row that was the premise of a deduction; the derived
answer stops being provable and the kernel goes to the model instead of
answering from a retired fact. L2: the same row id is edited in place; the
statement it no longer makes stops answering and the statement it now makes
does. L3: the same fact is first imported by the bridge and then observed as a
tool result; it stays one piece of evidence, so the confidence does not
double.

---

## 8. Skill library

A `Procedure` is a named sequence of tool calls with preconditions,
postconditions, and the evidence that verified it.

- **Promotion:** only after a task ends `ok` and its postcondition is checked by
  a real tool result. The model’s claim that it succeeded is not enough.
- **Reuse:** the controller matches preconditions and executes the steps; each
  step’s postcondition is checked again. A failed step demotes the procedure.
- **Invalidation:** a tool schema change or a changed file invalidates the
  procedure; reuse is refused with the reason.
- **Storage:** `procedures` + `procedure_uses` tables, with the successful
  task id as provenance.

This is the DreamCoder/Voyager idea (success becomes a reusable abstraction)
applied narrowly: tool procedures, not generated programs. It is the smallest
version that can be tested.

---

## 9. Files and tests

### 9.1 New files

| File | Responsibility | Tests |
|---|---|---|
| `app/src/main/java/host/vorv/reason/Truth.kt` | evidence counts, frequency, confidence, revision | `TruthTest` |
| `reason/Belief.kt` | canonical term, negation, truth, provenance | `BeliefTest` |
| `reason/Evidence.kt` | source, weight, polarity, citation, retraction | `EvidenceRevisionTest` |
| `reason/BeliefStore.kt` | store interface | `ReasonStoreTest` |
| `reason/InMemoryBeliefStore.kt` | test implementation | `ReasonStoreTest` |
| `reason/WorkingMemory.kt` | bounded active set, activation, eviction | `WorkingMemoryTest` |
| `reason/Rules.kt` | term language, Horn rules, built-in transitivity | `RulesTest` |
| `reason/InferenceEngine.kt` | backward chaining, proof tree, bounds | `InferenceEngineTest` |
| `reason/TruthMaintenance.kt` | retract, recompute, invalidate derivations | `TruthMaintenanceTest` |
| `reason/Controller.kt` | answer/tool/model/stop decisions, budgets | `ControllerTest` |
| `reason/SkillLibrary.kt` | procedure promotion, reuse, demotion | `SkillLibraryTest` |
| `reason/ReasoningCore.kt` | facade used by tools and the kernel | `ReasoningCoreTest` |
| `reason/ReasoningKernel.kt` | `KernelApi` implementation; controller + executor | `ReasoningKernelTest` |
| `kernel/ToolExecutor.kt` | the kernel’s dispatch block, extracted and shared | `ToolExecutorTest` |
| `reason/Extract.kt` | text/tool output → candidate beliefs, no silent writes | `ExtractTest` |
| `reason/ReasoningPrompt.kt` | budgeted prompt section with evidence ids | `ReasoningPromptTest` |
| `reason/FlatMemoryReader.kt` | seam over the active `knowledge` rows | `FlatMemorySynchronizationTest` |
| `reason/FlatMemorySynchronizer.kt` | flat memory → evidence-backed beliefs, with retraction | `FlatMemorySynchronizationTest` |
| `app/src/test/java/host/vorv/reason/FlatMemoryPromptPathTest.kt` | the prompt-build path syncs before the reasoning section is built | `FlatMemoryPromptPathTest` |
| `app/src/test/java/host/vorv/reason/FlatMemoryBridgeBenchmarkTest.kt` | flat facts answered with zero model calls vs legacy retrieval, and the lifecycle of a stored fact (retired, edited, counted once) | `FlatMemoryBridgeBenchmarkTest` |
| `app/src/test/java/host/vorv/reason/ReasonCitationLookupTest.kt` | a citation resolves by an indexed evidence lookup, not a store walk; the bridge finds its own rows by prefix | `ReasonCitationLookupTest` |
| `tools/ReasonTools.kt` | `belief_assert`, `belief_query`, `belief_retract` | `ReasonToolsTest` |
| `data/entity/ReasonEntities.kt` | beliefs, evidence, procedures, uses | `ReasonMigrationTest` |
| `data/dao/ReasonDao.kt` | indexed queries, no destructive operations | `ReasonMigrationTest` |

Phase 0 contains only the benchmark against current production code; every file
in this table lands in `app/src/main` in Phase 1, after the red run is
recorded.

### 9.2 Existing files to modify

| File | Change |
|---|---|
| `data/VorvDatabase.kt` | version 7, `MIGRATION_6_7` creating the four tables and indices; no destructive fallback |
| `AgentViewModel.kt` | construct `ReasoningKernel` behind a preference flag (default off until Phase 4); ingest user messages and outcomes into the core; append `ReasoningPrompt` to the task prompt |
| `tools/ToolRoster.kt` | add the three belief tools (patchable via `PatchRegistry` if they become patch targets) |
| `res/xml/backup_rules.xml`, `res/xml/data_extraction_rules.xml` | no change needed: the new tables live in the already-excluded `vorv.db` |

`KernelApi.kt` does not change. `ReasoningKernel` implements the existing
interface and delegates tool execution to the wrapped `CognitiveKernel`, so
approved patches of `CognitiveKernel` still apply.

### 9.3 Test files

- `app/src/test/java/host/vorv/reason/`: the unit-test classes above plus
  `ReasoningBenchmarkTest` (both arms) and `ReasoningKernelTest`.
- `app/src/test/java/host/vorv/data/ReasonMigrationTest.kt`: build a v6 database
  with sentinel rows, run `MIGRATION_6_7`, assert every old row survives and the
  new tables exist.
- The Phase 1 core tests land only after the Phase 0 red run is recorded; there
  is no stub of the new core in either source set.
- Existing `CognitiveKernelTest` stays untouched; the wrapped kernel’s behavior
  is still its responsibility.

---

## 10. Benchmark v1: exact cases

### R — revision (8)

R1 deployment key moved; R2 name corrected; R3 tool fact vs user correction;
R4 two tool reads disagree after a file change; R5 explicit “forget that”;
R6 duplicate assertion raises confidence without a duplicate row; R7 assert →
contradict → re-assert; R8 a retracted premise invalidates a derived belief.

### D — deduction (8)

D1 3-hop ownership; D2 5-hop prerequisite; D3 10-hop chain with 40 distractors;
D4 transitive location (key in bag, bag in car); D5 two-premise rule; D6 cycle
must terminate; D7 contradiction in a chain yields `unknown`; D8 every derived
answer carries a proof path.

### E — evidence (6)

E1 user assertion vs tool-verified; E2 user vs web page; E3 older high weight vs
newer low weight; E4 two independent sources raise confidence; E5 single source
stays below the answer threshold; E6 answer cites evidence ids.

### H — horizon (6)

H1 fact at step 1, question at step 30; H2 fact gone from the conversation but
present in the store; H3 100 facts, two-hop query; H4 compaction never deletes
evidence; H5 fact restated after compaction; H6 store reload after process
restart.

### N — negation/absence (4)

N1 explicit negation vs no evidence; N2 open-world: absence is `unknown`, not
false; N3 contradictory evidence returns `unknown` with both sides; N4 retracted
belief returns `unknown`, not false.

### S — skill reuse (4)

S1 second similar task uses the stored procedure and fewer tool calls; S2 a
failed procedure is not promoted; S3 a tool schema change invalidates reuse;
S4 reuse cites the task that verified it.

**Run command (Phase 0 and later):**

```bash
JAVA_HOME=$HOME/toolchain/jdk17 \
ANDROID_HOME=$HOME/toolchain/android-sdk \
ANDROID_SDK_ROOT=$HOME/toolchain/android-sdk \
./gradlew :app:testDebugUnitTest \
  --tests 'host.vorv.reason.*' \
  --tests 'host.vorv.data.ReasonMigrationTest' \
  --console=plain
```

In Phase 1 both arms run in the committed test: the legacy control executes the
same cases through the current production path, and the core arm executes them
through the new core. Phase 0 runs the legacy arm alone and records its output.

---

## 11. Integration, compatibility, privacy

- **KernelApi is frozen.** `ReasoningKernel` implements it; no signature change,
  no break for approved patches. `CallTool` goes through the shared
  `ToolExecutor`; only an open-ended `AskModel` subgoal is delegated to the
  wrapped kernel, whose `trace` is collected for evidence.
- **Patch dispatch.** `AgentViewModel` still builds the wrapped
  `CognitiveKernel` through `PatchRegistry` for delegated open-ended subgoals.
  Direct `CallTool` dispatch lives in `ToolExecutor`, a new class that is not in
  `DISPATCH_BASES`; a patch of `CognitiveKernel` cannot silently change it, and
  vice versa. If dispatch itself must be patchable, `ToolExecutor` joins
  `DISPATCH_BASES` in its own reviewed change — the patch surface is not
  expanded silently.
- **Prompt budget.** `ReasoningPrompt.section` follows the existing local/cloud
  split used by `ConversationPrompt` and `KnowledgePrompt`: 550 chars local,
  1,600 cloud; it never pushes the prompt over `llm.promptBudget(toolSpecs)`.
  Truncation here is never silent: a belief cut for the prompt carries
  `…(truncated; full evidence under id X)`, and the full belief and evidence
  stay in the store. The truth is complete; only the prompt preview is cut, and
  it says so.
- **Citations.** Belief answers carry `citationType = "memory"` and the belief
  id, which the existing `CitationStripper` gate already understands. A derived
  answer cites the evidence chain, not the model.
- **Privacy.** The new tables live in `vorv.db`, already excluded from backup
  and device transfer. No network, no export.
- **No destructive migration.** `VorvDatabase` already has no
  `fallbackToDestructiveMigration`; the plan keeps it that way.

---

## 12. Phases and gates

| Phase | Work | Gate |
|---|---|---|
| **0 — red baseline** | The 36-case benchmark against the current production path; record the failures the architecture cannot avoid | The red run is executed before any new core code and recorded in `WORKLOG.md`; no failing or ignored test is committed; no `app/src/main` change |
| **1 — truth and memory** | `Truth`, `Belief`, `Evidence`, stores, revision, negation, Room tables + `MIGRATION_6_7`; the benchmark lands with both arms | All pure tests green; R/E/N green; the committed benchmark asserts core beats legacy; migration test green; existing suite green |
| **2 — inference** | `Rules`, `InferenceEngine`, `WorkingMemory`; proof trees; bounds | D/H green; cycle and depth tests green; JVM performance gate met |
| **3 — control and kernel** | `Controller`, `ReasoningCore`, `ReasoningKernel`, `ToolExecutor` extraction, prompt section, belief tools; flag off by default | All 36 green; `ReasoningKernel` and `ToolExecutor` tests green; existing `CognitiveKernelTest` green; no prompt-budget regression |
| **4 — device** | Head-to-head on the S25 with the real local model; record accuracy, tool calls, tok/s in a new `docs/REASONING-BENCH.md` | Core ≥ legacy on the same tasks; no speed regression above the existing 20% rule; only then default on |

No phase is called done on a compile or a mock. Phase 4 is the only phase that
can claim on-device behavior, and it is run by the owner.

---

## 13. Risks and non-claims

- **Extraction is the weak point.** A wrong belief poisons reasoning. Mitigation:
  evidence-weighted sources, corrections as first-class evidence, and no
  model-only assertions.
- **The logic is deliberately small.** It will not reason over arbitrary prose.
  The model translates; the core checks. That is the hybrid the research
  supports, not a claim of general intelligence.
- **Scale is bounded.** Hundreds to low thousands of beliefs on device; the
  existing graph already loads `recentNodes(500)` / `recentEdges(1000)` per
  prompt. Inference caps are mandatory, not optional.
- **Benchmark fairness.** The legacy arm is the current memory/control path, not
  a strawman model. Where a model is involved, both arms use the same one.
- **Not claimed:** human-level reasoning, consciousness, on-device quality, or a
  release date. The benchmark is the only evidence accepted.

---

## 14. Sources checked for this plan

- OpenNARS README — “the architecture of NARS consists of a **memory**, an
  **inference engine**, and a **control mechanism**”; judgments accept a belief
  and “revise old beliefs accordingly” (https://github.com/opennars/opennars).
- Neurosymbolic comparison — the hybrid approach is “more promising for
  developing general logical reasoning” because “its reasoning chain is more
  interpretable” (https://proceedings.mlr.press/v284/chen25b.html).
- MICRO, ICLR 2026 — modules “aligned with well-studied cognitive networks in
  the human brain” (https://proceedings.iclr.cc/paper_files/paper/2026/file/1a596f504fc914cabfbfdd78da071930-Paper-Conference.pdf).
- HRM critique — “the H module does not significantly contribute to overall
  performance” (https://arxiv.org/html/2510.00355v2), a reason not to build on
  hierarchy hype.
- Edge neurosymbolic routing — dispatch structured queries to deterministic
  solvers (https://arxiv.org/html/2609.35833).

The code claims above were checked against the source files in this session;
the URLs were read during this session. `docs/research/brain.md` is background,
not evidence for the code claims here.

---

## 15. Decision requested

Approve Phase 0 only: the benchmark against the current code, with its red run
recorded before any new core or product code exists. Nothing in `app/src/main`
changes until that run is shown.
