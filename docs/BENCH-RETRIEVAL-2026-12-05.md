# Retrieval + task-state benchmark — 2026-12-05

This records the measurement ordered before any new symbolic core: improve
retrieval ranking and correction handling, add explicit forgetting, persistent
task state and bounded multi-hop retrieval, and measure the result against the
current code on the 36 reasoning cases and the task benchmark.

The 36 cases, their queries, seeds and expectations are unchanged from the
first measurement of this date. Three runs are recorded: clean HEAD (19/36),
the mechanism run that added forgetting and partial-term retrieval (34/36),
and the final run that adds the relation-chain walk (36/36). No question was
changed to fit an answer, and no expectation was weakened.

## What ran

| Run | Tree | Commit | Score |
|---|---|---|---|
| Legacy baseline | clean git worktree at HEAD | `baf6b9e` | 19/36 |
| Mechanism run | working tree | uncommitted | 34/36 |
| Final run | working tree | uncommitted | 36/36 |
| Partial tier disabled | working tree, one line changed | uncommitted | 32/36 |

Every run used the same command:

```
JAVA_HOME=$HOME/toolchain/jdk17 ANDROID_HOME=$HOME/toolchain/android-sdk \
ANDROID_SDK_ROOT=$HOME/toolchain/android-sdk \
./gradlew :app:testDebugUnitTest --tests 'host.vorv.reason.ReasoningBenchmarkTest' --console=plain
```

The HEAD run used the same 36 cases, the same seeds and the same test file.
The only source adaptation was one constructor call: HEAD's `MemoryLearner`
has no `KnowledgeDao` parameter, so the baseline copy dropped the second
argument. Its git-ignored Linux payload was symlinked from this tree so
`checkPayload` could pass; no production source was copied into it.

The in-tree legacy arm reports 18/36, not 19, because it shares the working
tree's learner seeds: the corrections are written before the legacy recall
runs, so R7 sees both values and fails its forbid. The HEAD run above is the
control; both of its arms are the old code, so its final `improved > legacy`
assertion fails by design at `ReasoningBenchmarkTest.kt:368` ("the correction
path must win at least R1 and R2"). That failure is the control's receipt, not
a defect.

## 36 cases, per family

| Family | HEAD (`baf6b9e`) | Final | Change |
|---|---|---|---|
| R — revision | 2/8 | 8/8 | +6 |
| D — deduction | 2/8 | 8/8 | +6 |
| E — evidence weight | 3/6 | 6/6 | +3 |
| H — horizon | 6/6 | 6/6 | 0 |
| N — negation/absence | 2/4 | 4/4 | +2 |
| S — skill reuse | 4/4 | 4/4 | 0 |
| **Total** | **19/36** | **36/36** | **+17** |

Seventeen cases move, and every one is a behaviour this work adds:

- R1–R5 and R8: a correction writes a superseding row, active recall stops
  returning the replaced one, and an explicit "forget that …" retires the
  named row from recall.
- D1, D2, D5, D6: the question's own content words reach the premise the
  answer rests on — "owns" → `Alice owns the bag.`, "installed" → `E is
  installed.`, "Tom" → `Tom is a cat.`, and "dependency" → `depends` through
  the stem. These are the partial-term tier's four cases.
- D4, D7: the relation-chain walk follows stored links to the terminal row —
  key → bag → car, and X ⇒ Y ⇒ Z with `Z is false.`
- E1–E3: older verified evidence now outranks newer casual text.
- N1: asking for the replaced value returns the explicit no-match.
- N4: the corrected value is weekly and the replaced nightly row is absent.

D3 and D8 pass in both arms: D3 measures whether the Z link is retrievable
among 50 rows, and D8 whether an answer carries a memory id. They do not
measure a ten-hop closure or a proof tree. R6 and R7 also pass at HEAD: the
seed itself already answers them.

## D4 and D7: a relation walk, not looser matching

Both questions need an answer assembled from more than one row:

- D4 asks "where is the key"; the store says `The key is in the bag.` and
  `The bag is in the car.` No row mentions the question's words together, and
  no row says where the key is. The answer is the chain.
- D7 asks "is X true"; the store says `X implies Y.`, `Y implies Z.` and
  `Z is false.` The only terminal verdict is two implications away, and the
  question's subject is the one-letter `X`, which the tokenizer drops because
  it keeps tokens of three or more characters.

Looser word matching cannot reach either sentence, and making it looser would
not help: the expected sentence shares no content token with the question.
`MemoryChainWalk` therefore reads relations, not words. It understands a
closed set of single-clause shapes:

- `<a> is in|inside <b>`, plus the inverse of `<a> contains <b>`;
- `<a> implies <b>`;
- `<a> is true|false`.

A location question follows `in` edges from its subject: key → bag → car. A
truth question follows `implies` edges to a terminal verdict; because an
implication is truth-preserving, a terminal `false` reached through one or
more links is the value of the asked entity (modus tollens), and a terminal
`true` is modus ponens. The conclusion line is emitted only when the walk
actually reached one terminal row.

The walk is deliberately conservative. A sentence it cannot read exactly
yields no edge; a multi-clause sentence is not split; two different objects
for the same subject and relation stop the walk; a cycle stops it; a subject
with both `is true` and `is false` stored yields no conclusion; the walk is
capped at eight hops. It reads the flat active store only, so a correction's
predecessor and an explicitly forgotten row cannot appear in a chain. It is
not a general theorem prover and does not read `on`, `at`, `under`, tense,
quantifiers or negation other than `is false`.

The walk does not read a snapshot of the store. Each hop asks the index for
the active rows that mention the entity it just reached
(`searchFtsActiveAll(ftsQuery(entity))`), and asks only for entities it
reaches. The first version was handed `activeRecent(500)`: a premise older
than the newest 500 rows silently vanished from a chain whose terminal row
was new. A test now seeds the two premises before 520 unrelated newer rows
and requires the terminal `The bag is in the car.`; against the old window
the same test fails, which is the probe that the test measures this and not
something else. The relation set is only what the walk traverses: `needs`,
`owns`, `links to` and `depends on` parsed but were never followed, so they
are gone; `contains` now yields only its inverse `in` edge.

Each hop is one indexed query and the walk has no second row source. A LIKE
fallback would be a substring scan per hop — SQLite measures 0.03 s for
`MATCH 'linux'` against 22.5 s for `LIKE '%linux%'` over the same 517,430
documents — and no test exercised it, so it was removed rather than kept as a
claim nothing checks. A truth hop queries its entity once, for both the
verdict and the implication; a test asserts that query sequence.

That removal has a measured cost, not only a performance argument. A new test
empties `knowledge_fts_segdir` — the segment directory among the shadow tables
sqlite.org/fts3.html §9.1 lists — so the index holds no documents while all
three `knowledge` rows remain. With the index blind, "porch light" is still
answered through the strict tier's LIKE fallback, while "where is the key"
returns `No memories matched 'where is the key'.` with no `Chained evidence`
and no conclusion. Restoring a per-hop LIKE fallback for the probe makes the
same test fail with `Chained evidence for 'where is the key':` and both
premises, so the assertion measures the removed path. The loss is accepted
deliberately: a damaged index costs the chain, not the recall.

The two cases still assert the literal terminal sentence
(`The bag is in the car.`, `Z is false.`); they were not changed to assert a
conclusion or a status phrase. D7's emitted `X is false.` line is produced by
the walk, but the case does not depend on it.

## Does the partial tier belong in production?

It was measured rather than assumed. Disabling only the partial tier — one
line, everything else unchanged — gives **32/36**, and the four reds are
exactly D1, D2, D5 and D6. Those are not contrived shapes: "who owns the key",
"is A installed", "is Tom a mammal" and "dependency chain" are ordinary
questions whose evidence shares some, but not all, of the question's content
words. The strict path is an AND, so it returns nothing for them; the tier is
the only path that returns the premise.

What is kept, and why it is not a free-for-all:

- It runs only when strict search returned nothing; it can never displace an
  exact match.
- It requires identifier-shaped words (`old.keystore`, a digit, a slash, a
  colon, an `@`) to match literally, so a question about the old value is not
  answered by the row that names the new one (N1).
- It requires at least one shared informative token, compared through a small
  suffix stem (`dependency` / `depends`, `installed` / `install`).
- A query that spells out `and` / `or` / `not` / `near` is left to the strict
  path, because the tool's contract is that every word is a literal.
- Its output labels the block `(partial match: no memory contains every query
  word)`, so the model can tell a partial candidate from an exact match.

What was not kept: the first implementation scanned the newest 500 active
rows in Kotlin. A partial match older than that window was unreachable, which
is a real retrieval hole once the store grows. Candidate generation now runs
an indexed FTS `OR` over the same stemmed terms (`ftsOrQuery`) and the Kotlin
guards above decide what actually matches; the cap now applies to matching
rows, not to the whole store. On an FTS error it falls back to the active-row
scan rather than losing the tier.

The honest limit: precision on real operator traffic is unmeasured, because
there is no query log to measure it against. The four benchmark cases show
that it returns the correct premise, not that every partial candidate is
relevant. That is why the tier is labelled and why it never runs when an exact
match exists.

## A prefix bug found while measuring

The partial tier's indexed query exposed a second defect. FTS4's prefix marker
belongs to the term itself, inside a quoted phrase; a `*` after the closing
quote is not part of the string. The old `ftsQuery` built `"term"*`, so
`memory_recall` had been doing exact-token matching while its comment claimed
prefix matching. That is why "own" never reached "owns" in the strict path.

`ftsQuery` and `ftsOrQuery` now build `"term*"`. A new test drives the real
Room FTS4 table and proves that a query for `own bag` reaches `Alice owns the
bag.`; the same test fails on the old quoting. The HEAD arm still has the old
syntax, as it should: it is the old code.

## The rest of the increment

### Explicit forgetting

`MemoryForgetting` is deliberately narrow, like `MemoryCorrections`: it fires
only on an imperative "forget …" at the start of a message, and not on "I
forgot …", "don't forget …" (a request to remember), or a question. The
learner then resolves at most one row in the flat memory and one node in the
web, requires at least two shared informative tokens and a unique best match
("forget the office password" with two such rows retires neither rather than
guessing), and sets a `forgottenAt` timestamp in both stores. The rows are
kept for audit and excluded from every active path: `searchFtsActive`,
`searchLikeActive`, `activeRecent` in the flat store, and `recentNodes` /
`search` in the web, which is what `KnowledgeGraph.activate` reads for the
prompt. Migration 7→8 adds the nullable column to both tables. Nothing is
deleted, and a forget sentence is never mined by the extractor as a preference
or fact.

### Corrections and evidence weight

- `MemoryRanker`: query overlap, confidence, source weight, and a 30-day
  recency half-life, replacing `ORDER BY ts DESC`.
- `KnowledgeEntry.supersedesId` + active DAO queries: a correction writes a
  new row that names its predecessor; history stays, active recall excludes
  the predecessor.
- `MemoryCorrections`: explicit correction shapes only; agreement ("that is
  wrong") and negation without a new value are rejected.
- `MemoryLearner` correction branch: resolves the live target by token
  overlap, writes a `user-correction` row at 0.95 confidence, and records a
  `contradicts` edge in the graph.

### Persistent task state

`TaskState`, `TaskStateStore`, `TaskStatePrompt`: atomic JSON checkpoint per
tool call, boot-time move of a dead `running` checkpoint to the interrupted
slot, visible chat notice, and a resume section when the user asks to
continue or restates the task.

## Task resume benchmark

12 task shapes: one read, two reads, a failing build, a five-step edit, an
eight-step mixed task, ten steps, a 7,000-line output, Unicode output,
all-failed steps, interruption before the first step, fifteen steps, and a
previously failed attempt.

| Arm | Score |
|---|---|
| Legacy | 0/12 **by construction** |
| Improved | 12/12 |

The legacy number is not a simulated agent score: HEAD has no task-state store
and builds no resume prompt from its task/tool rows, so there is nothing to
measure. The improved number is the production `TaskStateStore` and
`TaskStatePrompt` driven through a new store instance (process death), a boot
move to the interrupted slot, and a rendered prompt that contains the original
request, every shown step and result, and the continuation instruction. Long
outputs are cut with stated counts; the fifteen-step case shows twelve and
states that three are omitted. This benchmark was not changed by the retrieval
work.

## Limits

- This benchmark measures retrieval and checkpoint mechanisms, not a model's
  answers in a live agent session. No on-device or LLM run is claimed.
- D, N and S assert the evidence a correct answer would need. D4 and D7 now
  reach that evidence through a real, bounded walk. Deduction, truth
  maintenance and procedure reuse now exist as separate mechanisms
  (`reason/InferenceEngine.kt`, `reason/TruthMaintenance.kt`,
  `reason/SkillLibrary.kt`), but **this benchmark does not measure them**: the
  cases still claim no more than the terminal sentence and, for D7, do not
  assert the walk's conclusion. The bridge from flat memory into the truth
  layer (`reason/FlatMemorySynchronizer.kt`, 2026-12-28) is measured by its own
  focused suite (`FlatMemorySynchronizationTest`), not by these 36 cases.
- The chain walk reads three sentence shapes, one clause per sentence, and
  only the flat active store. Age is not a limit: each hop queries the index
  for the entity it reached, so an old premise is still a premise. It has no
  spatial KB, no tense, no quantifiers,
  no negation beyond `is true|false`, and no graph-store traversal.
- The partial tier's precision on real traffic is unmeasured; see above.
- The damaged-index test empties the FTS4 segment directory, so `MATCH`
  returns nothing; it does not exercise a corrupt index that throws
  `SQLITE_CORRUPT_VTAB`. The tool's `catch` for a throwing chain query is
  therefore unexercised.
- Forgetting is a retrieval-eligibility marker, not erasure: every forgotten
  row is retained for audit, there is no hard-delete path and no recovery UI,
  and there are no summaries or embeddings derived from the row to rewrite.
  This matches the distinction the sources make between expiry/forget and
  supersession; it is not a right-to-be-forgotten guarantee.
- The 7→8 migration is tested at the SQL level (both tables, data preserved,
  marker excludes a row) and all store tests run against a fresh v8 Room
  database. A test that opens Room over a migrated v7 file was not added,
  consistent with the other migrations here; the app's normal Room validation
  runs on device and is not claimed to have been exercised.
- The task benchmark's legacy 0/12 is absence of a mechanism, not an execution
  of old code.
- Focused run after the last change (the flat-memory bridge, 2026-12-28):
  `72 tests, 0 failures` across `host.vorv.reason.*` and
  `host.vorv.tools.ReasonToolsTest` (18 classes, `FlatMemorySynchronizationTest`
  is 15 of them). The earlier `99 tests` figure covered a wider set that this
  change did not touch. This document reports only the benchmark numbers above.
- After the same day's later work (the bridge wired into the prompt-build path
  and into the device bench, and the citation fix): the whole unit suite is
  `1955 tests, 2 skipped, 0 failures, 0 errors`, and the bridge's own
  benchmark is `BRIDGE-BENCH total=6 legacy=1/6 bridge=6/6 modelCalls=0`
  (`FlatMemoryBridgeBenchmarkTest`). The legacy arm there is retrieval only,
  so its 1/6 is a claim about retrievable text, not about truth.
- After the indexed-lookup work (citation resolution and the bridge's own-row
  lookup now read by primary key instead of walking the store) and the added
  lifecycle cases: the whole unit suite is
  `1962 tests, 2 skipped, 0 failures, 0 errors`, and the lifecycle benchmark is

  ```
  BRIDGE-LIFECYCLE case=L1 retired=true modelCalls=1 answer=delegated
  BRIDGE-LIFECYCLE case=L2 replaced=true modelCalls=1 old=delegated new=Alice owns the key.
  BRIDGE-LIFECYCLE case=L3 evidenceRows=1 weight=3.5999999046325684
  ```

  L1 is a forgotten premise (the derived answer stops being provable), L2 is an
  in-place edit (the old statement stops answering, the new one starts), L3 is
  the same fact imported and then observed as a tool result (counted once).
  These are the truth layer's numbers, not retrieval numbers: the legacy arm
  has no answer to compare them against, because a forgotten row must *not*
  come back.
- After the indexed read-path work (the inference engine now reads the
  relations a question needs, and a correction or forget reads one subject,
  instead of walking the whole store): the whole unit suite is
  `1964 tests, 2 skipped, 0 failures, 0 errors`. The two new tests are in
  `ReasonCitationLookupTest` and count store reads, so they measure the read
  path, not the answer: one asserts that answering a question does not
  increase the number of whole-store reads, the other that a correction finds
  its conflict by subject. Both were mutation-tested — restoring the old
  `store.all()` walk in either place makes exactly one of them fail.
- After the import-queue work (the bridge no longer reads the newest 2,000
  active rows; every stored flat row has a ledger row, and the bridge drains
  the backlog in bounded batches): the whole unit suite is
  `1971 tests, 2 skipped, 0 failures, 0 errors`. The seven new tests are in
  `FlatMemorySynchronizationTest` (4), `FlatImportMigrationTest` (2) and
  `FlatMemoryBridgeBenchmarkTest` (1). The coverage case is the honest one
  to read:

  ```
  BRIDGE-COVERAGE case=C1 answered=true modelCalls=0 citations=1 answer=Spare key is in the red drawer.
  ```

  C1 stores one fact and then 2,100 newer rows, and asks where the spare key
  is through the real kernel path with the model forbidden to run. Under the
  old newest-2,000-rows read the fact was never offered to the truth layer,
  so the case could not have passed; the mutation (pointing the bridge's
  backlog read at the newest-rows read again) makes that case, the restart
  case and the supersession case fail, and only those three.

## Sources checked

Read today; every URL below returned the quoted sentence. None were dead.

- Trivedi et al., *Interleaving Retrieval with Chain-of-Thought Reasoning for
  Knowledge-Intensive Multi-Step Questions* — https://aclanthology.org/2023.acl-long.557
  — "we observe that this one-step retrieve-and-read approach is insufficient
  for multi-step QA. Here, what to retrieve depends on what has already been
  derived, which in turn may depend on what was previously retrieved." This is
  why D4 and D7 needed a walk over stored relations rather than a wider
  keyword query.
- Xiong et al., *Answering Complex Open-Domain Questions with Multi-Hop Dense
  Retrieval* — https://arxiv.org/html/2009.12756 — "Since the process for
  answering such questions might be sequential in nature, single-shot
  approaches to retrieval are insufficient. Instead, iterative methods are
  needed to recursively retrieve new information at each step, conditioned on
  the information already at hand." Same design point, stated for general
  multi-hop QA.
- SQLite, *FTS3 and FTS4 Extensions* — https://www.sqlite.org/fts3.html —
  "The query expression used to search for a term prefix is the prefix itself
  with a '*' character appended to it." And: "Phrase queries are specified by
  enclosing a space separated sequence of terms or term prefixes in double
  quotes", with the example `'"lin* app*"'`. This is why `"term"*` never
  prefix-matched and `"term*"` does. The same page is the reason the chain
  walk has no LIKE fallback: `SELECT count(*) FROM enrondata1 WHERE content
  MATCH 'linux'; /* 0.03 seconds */` against `SELECT count(*) FROM enrondata2
  WHERE content LIKE '%linux%'; /* 22.5 seconds */`, and "the LIKE query
  matches rows that contain terms such as 'linuxophobe' … whereas the MATCH
  query … selects only those rows that contain 'linux' as a discrete token."
  The same page documents the shadow tables the damage test edits: §9.1 lists
  `%_content`, `%_segdir`, `%_segments`, `%_stat` and `%_docsize`, and §7.3
  names "The application has made changes to the FTS shadow tables directly,
  without using the FTS3/4 virtual table, causing the shadow tables to become
  out of sync with each other."
- BELIEFMEM, *Belief-Revising Memory for Conversational LLM Agents* —
  https://aclanthology.org/2026.findings-emnlp.576.pdf — "BELIEFMEM treats
  conversational memory as belief revision over a history-preserving belief
  base rather than as additive database storage." This is the design used for
  `supersedesId`: the old row is preserved, the active head answers.
- *Supersede: Diagnosing and Training the Memory-Update Gap in LLM Agents* —
  https://arxiv.org/html/2606.27472 — "Acting correctly requires using the
  current value of a fact and discarding values that have been superseded."
  This is what R1–R4 measure.
- *Consistent Conversational State for Virtual Agents: Slot-Based Memory for
  Accurate Fact Retrieval* — https://dl.acm.org/doi/10.1145/3806774.3832787 —
  "We investigate whether memory interference originates mainly from memory
  retrieval or from the accumulation of competing fact versions added during
  memory updates." It is why the write path, not only the query, was changed.
- *A Survey on the Memory Mechanism of Large Language Model-based Agents* —
  https://dl.acm.org/doi/full/10.1145/3748302 — "It also reveals the issue of
  the memory contradiction due to multiple information sources, and the
  problem of updated knowledge, which can potentially affect the performance
  of the memory module."
- SurrealDB Agent Memory, *Forgetting memories* —
  https://surrealdb.com/docs/agent-memory/operations/forget — "Expired
  memory: Does not appear in /query, /profile, /state, or chat context going
  forward. … Does remain in storage so you can audit what was retired and
  when." Also: "Forgetting is separate from expiry." This is the shape of
  `forgottenAt`: withheld from retrieval, retained for audit.
- Microsoft, *Remember, Retrieve, Revalidate — or Forget?* —
  https://techcommunity.microsoft.com/blog/azure-ai-foundry-blog/remember-retrieve-revalidate-or-forget-architecting-memory-for-production-ai-age/4564392
  — "Forgetting is a correctness, privacy, and security feature, and it is not
  DELETE WHERE id=x." The four outcomes it lists are not interchangeable; this
  change implements the first, "loss of retrieval eligibility (record kept,
  excluded from retrieval, often for audit)".
- *Revoked but Still Authoritative: An Empirical Study of Revocation
  Enforcement in Agent-Memory Systems* — https://arxiv.org/html/2609.08258 —
  "We find that no system enforces revocation by default: the revoked fact is
  returned wherever the revocation label is visible to the retrieval layer,
  outranks its replacement, and leads agents to the unsafe action." This is
  why the marker is enforced inside every active DAO query and not only at the
  write site.
- *Always-On Agents: A Survey of Persistent Memory, State, and Governance in
  LLM Agents* — https://arxiv.org/html/2606.30306v1 — "Decay is attractive
  because it is cheap and graceful, but it does not satisfy a deletion
  request: a downweighted record is still present and still retrievable under
  the right query". This is why forgetting is a separate marker rather than a
  salience reduction.
- SQLite, *FTS3 and FTS4 Extensions* — https://www.sqlite.org/fts3.html — "An
  'external content' FTS4 table … Assuming the nominated table does exist,
  then its columns must be the same as or a superset of those defined for the
  FTS table." The added `forgottenAt` column is a superset column and is not
  indexed.
- Android, `@Fts4` — https://developer.android.com/reference/kotlin/androidx/room/Fts4
  — "The content sync triggers created by Room will be removed before
  migrations are executed and are re-created once migrations are complete."
  The 7→8 migration adds a nullable column and rewrites no indexed content.
