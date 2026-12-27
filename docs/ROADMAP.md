# Vorv roadmap — from HEAD `d8f07b1`

**Date:** 27 December 2026. Written from the review in `docs/REVIEW.md`; the per-finding evidence is in `docs/FINDINGS-TRIAGE.md`.

Nothing in this roadmap has been started, with one exception: **P0-1b was found, fixed and proved on 27 December 2026** (the live self-update contract — the published APK's name and the commit the release names). Each item says what "done" means, what test proves it, and what only the Galaxy S25 can prove. Fixes begin only on the owner's order, one phase at a time.

---

## P0 — Security and data integrity (do this first)

| # | item | the fix | proof it is done | device check |
|---|---|---|---|---|
| P0-1 | **N-1: the update trust anchor is public** (`app/build.gradle.kts:93-98`, `app/vorv-debug.keystore`, `app/vorv-debug.pin`) | Move the signing key out of the repository. Keep the *update* key in GitHub Actions secrets, and keep a release key that only the owner holds. **The migration has to survive Android's rules, not just move a file:** replacing the signer without a valid proof-of-rotation lineage makes Android refuse the new APK as an update, which forces an uninstall and destroys the app's data — including the provisioned Linux guest rootfs (~230 MB to rebuild). So either (a) publish a v3 proof-of-rotation lineage from the old key to the new one, so the phone installs over itself and keeps its data, or (b) do a one-time data migration: export everything that matters (the learning corpus, memory, knowledge web, settings) with `CorpusExport`, have the new key's build import it, and make the reinstall an explicit, planned step. While doing this, review `SelfUpdate.verifyApk` against the platform's rotation behaviour: it compares only `SigningInfo.apkContentsSigners`, which under rotation must be read together with the signing lineage, not alone. Record the whole migration in `docs/SELF-UPDATE.md`. | The keystore file is gone from the tree; `git log --all -- app/vorv-debug.keystore` shows the removal; a CI check fails if any `.keystore`/`.jks`/`.pin` file reappears; the release APK is signed with a key whose secret is only in CI; **and** the new build installs over the installed one without an uninstall, with the data intact. | Install the new build over the installed one **without** an uninstall and confirm the data survived. Then try to install the old public-key-signed APK: it must be refused. |
| P0-1b | **N-14, N-15 (fixed 27 December 2026) — the live self-update contract** (`.github/workflows/build.yml`, `selfupdate/SelfUpdate.kt`, `selfupdate/GitHubRepo.kt`) | The published APK's file name and the commit the release names are a contract between the workflow and the app. Both were broken against the **live** `ci-latest` release and are now fixed: the workflow publishes `app-debug.apk` (the name `SelfUpdate.APK_ASSET` looks for) and writes the commit into the release notes; the app also falls back to the tag's commit and accepts the one versioned APK the live release still carries. | `UpdateContractTest` reads the real workflow from the repository and fails if either side drifts; `GitHubRepoReleaseTest` exercises the commit fallback over HTTP. Both were proved to fail on the pre-fix code before the fix was restored — 3 failures of 10 in `UpdateContractTest` against the pre-fix workflow, and 1 failure of 4 in `GitHubRepoReleaseTest` against the pre-fix sources (the other three of that class pass against the pre-fix code, which never reads a tag at all; `docs/FINDINGS-TRIAGE.md` records the reproduction in full). With the fix restored, all six self-update test classes passed **49 tests, 0 failures**. | Install the next CI build over the installed one from the app itself, with no console: the updater must find the APK and must name the commit it installs. |
| P0-2 | **N-2: a transient 400 benches a model for six hours** (`llm/provider/ProviderRouter.kt:92,141-147,315-324`) | A 4xx that names a model must rest that model for the rate window, not the daily one, unless the body proves a *quota* exhaustion. Split "the model was refused" from "the door is out of credit". | Unit test: a 400 whose body contains "quota" rests the model for the **rate** window; a 402 or a 429 with "daily" rests it for the daily window. A second test: the same door still answers for a different model while one model rests. | Trigger a bad model id and confirm Vorv moves on in under a minute and does not report "every free door is resting". |
| P0-3 | **N-3: WebView body requests bypass the DNS-pinned client** (`web/GuardedWebViewClient.kt:76-81`) | Either pin the resolution for body methods too (resolve the host, check the address, connect to the checked address), or refuse body methods in the proxy and say so, rather than letting the WebView resolve it itself. | Test with a MockWebServer whose hostname resolves to a private address: the request must be refused, not forwarded. | Open a page that posts a form and confirm it is blocked or pinned, not silently resolved by the system. |
| P0-4 | **N-4 / A-122: the heal plan file can claim "pending" after the work was done** (`healer/FixPlan.kt:185-198`) | `recordStep` must return false when no step matched the index, and must count the matches. | Unit test: `recordStep` with an unknown index returns false and leaves the file unchanged. | — |
| P0-5 | **A-121: the production patch loader is untested** (`app/src/test/java/host/vorv/healer/PatchVerifierTest.kt:37`) | A test that loads a real candidate dex through the production `PatchDexLoader`, not a JVM stand-in. | The test fails when the loader is broken (prove it by breaking the loader). | — |
| P0-6 | The remaining 17 live findings (test-strength, doc, low code) | Work them in `docs/FINDINGS-TRIAGE.md` order. | Each one gets a test that fails on the old code. | — |
| P0-7 | **N-8: every unit test depends on the ~230 MB payload** (`app/build.gradle.kts:356-359`) | Make the payload-dependent test depend on the fetch, not every test task; the others must run on a clean clone. | `./gradlew test --tests '*ProviderTest'` on a clean clone with no payload present: passes. | — |

**P0 is done when:** N-1 is closed and the old key can no longer update the app; N-2, N-3, N-4 have failing-then-passing tests; A-121 has a test that exercises the real loader; and the 19 live findings are all FIXED or OBSOLETE with evidence.

---

## P1 — Continuous learning that is captured, applied and measured

| # | item | the fix | proof | device check |
|---|---|---|---|---|
| P1-1 | Prove the capture | A test that sends a message with a correction and asserts a ledger row exists with the right kind, and that a later prompt contains the recalled content. | The test fails if the ledger write is removed. | — |
| P1-2 | Prove the application | A test that the recalled memory/knowledge/lesson reaches the prompt text, not just the store. | Same shape: fails when the injection is removed. | — |
| P1-3 | **Measure improvement** | A small coding benchmark: a fixed set of tasks, a fixed rubric, run before and after a learning change, with the delta printed. Not retrieval — coding. | The benchmark runs twice and prints a delta; a deliberately bad change makes the delta worse. | Run one real task and read the transcript: does the corrected style hold? |
| P1-4 | Say what learning did | When Vorv recalls something, the trace says which note it used and why, so the owner can see the influence. | The trace line exists in a test. | See it in the app. |

**P1 is done when:** a change to the learning substrate can be shown to improve (or measurably not improve) a coding benchmark, and the benchmark file is committed.

---

## P2 — The evolution loop (the "growing the model" rule: rent, train, bring back, test — plan and price first)

This is the "always evolving" half of the owner's definition and it does not exist yet. The design is in `docs/LEARNING-EVOLUTION.md` §4.

| # | item | the fix | proof | device check |
|---|---|---|---|---|
| P2-1 | Plan and price | The consent plan for a training run says: which machine, how long, what it trains, what it costs, what happens if it loses. Nothing is rented before the owner accepts. | The plan is refused when a line is blank; the price is required. | Read the dialog on the phone. |
| P2-2 | Rent | A client that rents a GPU machine, uploads the exported corpus and starts a job. | A dry-run test against a fake provider; a real run only with the owner's key and approval. | — |
| P2-3 | Evaluate | Run the candidate against the P1 coding benchmark. Promote only if it wins. | The gate refuses a candidate that loses. | — |
| P2-4 | Bring back and test on the phone | The candidate returns, Vorv runs it on a real task on the phone, and the result is compared before use. | The phone path is exercised in a test; the real run is on the S25. | One task, on the phone, compared against the current model. |
| P2-5 | Prove the loop closed | The ledger records the promotion, the benchmark delta is shown to the owner. | A promoted run appears in the ledger with its delta. | — |

**P2 is done when:** one full round trip has run for real, once, with the owner's approval and price shown first — and the delta is on the screen.

---

## P3 — Large-project autonomous coding with precision

| # | item | the fix | proof | device check |
|---|---|---|---|---|
| P3-1 | Scale | Find the real caps (12 screens / 24 files today) and raise them with the phone's memory as the limit; the project indexer must chunk, not truncate silently. | A project above today's cap builds or fails with a stated reason. | Build a real project of the size the owner actually wants. |
| P3-2 | Test on the phone, automatically | Every built app is installed and driven before Vorv calls it done (rule: "a build is not done until Vorv has run it and seen it work"). | The pipeline refuses to report success without a native test run. | The S25 build, driven, screenshotted. |
| P3-3 | Repair | When the native test fails, the crash evidence feeds the healer without the owner re-describing it. | The path is exercised end to end in a test. | Break the built app on purpose; watch Vorv find it. |
| P3-4 | Precision | Report what was verified on the phone vs what is CI-proven, per task, in the final answer. | The report is asserted. | Read the final answer. |

**P3 is done when:** a project of the owner's real size has been built, installed, driven and repaired on the S25 — with the honest split between CI-proven and phone-proven in the final report.

---

## P4 — Galaxy S25 verification and the packaging decision

**The packaging question, stated honestly.** The shipped APK is ~281 MB, most of it the Debian 12 Linux payload and its JVM/Android SDK. The Play figure quoted earlier ("200 MB limit") could not be verified from this environment — the support page returned 404 — so this is written as a decision, not a fact: measure the real AAB base-module size and choose between (a) a Play AAB with the payload as a downloadable asset, (b) a Play build without the Linux computer and the full one sideloaded, or (c) sideload only.

**S25 checklist** — everything below can only be checked on the phone:

| # | check | how it is judged |
|---|---|---|
| S25-1 | Install the new build over the old one, no uninstall | All memories, tasks, settings and the Linux guest survive |
| S25-2 | The old public key cannot update the app | The install is refused |
| S25-3 | The Linux computer provisions and runs | `java`, `javac`, `d8`, `aapt2` all present inside the guest, and the JDK tools are linked into `/usr/bin` |
| S25-4 | A real app is built on the phone | The APK installs, launches and is driven by the accessibility service |
| S25-5 | Self-repair works | A deliberate crash is repaired at next start, and a bad patch rolls back |
| S25-6 | Notifications arrive with the app closed | A finished task and a stuck task both notify |
| S25-7 | The consent plan reads as a plan | All five lines, in plain words, for a real command |
| S25-8 | Memory recall is by meaning | Teach it one thing with an unusual word; ask for it another way |
| S25-9 | The guest survives a reboot | The stamp is right and provisioning is not repeated |
| S25-10 | No silent failures | Every failure the owner can see has a sentence |

---

## P5 — Documentation kept true

| # | item | the fix | proof |
|---|---|---|---|
| P5-1 | Stale docs | `docs/LEARNING.md` (documents the deleted trainer), `docs/NATIVE-APP-TESTING.md` (A-226), `docs/OWN-LINUX-SYSTEM.md` (A-228), `docs/WHAT-VORV-IS.md` (describes the deleted model), `docs/RULES-AUDIT.md` (0.9.75 snapshot), `docs/AUDIT-CORE.md` (0.9.52 snapshot), `VORV-REVIEW-corrected.md`, `AUDIT-FINDINGS.md`. | Each carries a dated banner naming this review; the content that is wrong is corrected, not just flagged. |
| P5-2 | Coverage truth | `AUDIT-COVERAGE.md` is now the honest ledger (207 files opened and read in cited regions, the rest pattern-scanned, none re-read top to bottom). | The numbers in it are computed by the script that produced them. |
| P5-3 | Re-read the tree | The 207 opened files read end to end at HEAD, so the "read" claim can be made honestly. | The ledger's "read top to bottom" row stops being 0. |
| P5-4 | The 19 live findings | Close them or re-classify them, in `docs/FINDINGS-TRIAGE.md`. | Each row's verdict changes with evidence. |

**P5 is done when:** no document in the repository claims something the code does not do, and every claim has a date and a file:line.

---

## Order and risk

P0 first — N-1 alone can cost the owner the app. P1 next, because without a measurement the rest of the learning story is a belief. P2 is the largest and most expensive piece and needs his money and his approval by design. P3 is the work he actually wants done. P4 and P5 run alongside, because the phone is the only oracle and the documents are the owner's record.

No build, Gradle task, release or push happens without the owner's order for that specific piece of work.
