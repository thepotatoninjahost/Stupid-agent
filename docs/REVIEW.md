# Vorv reviewed — HEAD `d8f07b1` (0.9.89-beta, versionCode 136)

**Date:** 27 December 2026. **Tree:** `d8f07b1`. **Reader:** the owner.

This is the review at HEAD, written from the code. It replaces the impression left by the repository's older review documents, several of which state their conclusions in a form the code does not support.

**What was not done:** no build, no Gradle task, no APK produced, no release published, no device touched. **The Galaxy S25 is still the only thing that can prove the phone behaviours.** Nothing below claims a phone result.

**What was run:** on 27 December 2026, after two live self-update defects were found and fixed (N-14, N-15 below), **all six** self-update test classes were compiled and run **outside Gradle** — the Kotlin compiler and JUnit directly, so no payload fetch and no build was triggered: **49 tests, 0 failures**. The two new test classes were proved to fail on the pre-fix code first, and that evidence was reproduced on 27 December 2026 against the code at `origin/main`: 3 failures of 10 in `UpdateContractTest` against the pre-fix workflow, and 1 failure of 4 in `GitHubRepoReleaseTest` against the pre-fix sources. The other three of that class pass against the pre-fix code, because the pre-fix `release()` never reads a tag at all — and, unmodified, it also ignores the `apiBase` seam, so an unguarded run of it reaches the live GitHub API rather than the mock server; `docs/FINDINGS-TRIAGE.md` records this in full. No other test in the repository was run.

---

## 1. What Vorv is

An autonomous coding agent that lives on one Android phone. It talks to cloud model providers, drives a Debian 12 Linux computer that runs inside the app, builds and signs real Android apps on the phone, installs them, drives them through the accessibility service, and repairs and updates itself. It keeps a learning ledger, a meaning-indexed memory, a knowledge web and a reasoning core, and it researches the web when it needs facts it does not have.

The on-phone model and the on-phone trainer were removed on 25 December 2026 by the owner's decision (`3887f1a`). Vorv thinks in the cloud and learns on the phone.

## 2. Architecture map

| area | code | what it does |
|---|---|---|
| Agent loop | `kernel/CognitiveKernel.kt`, `kernel/ToolExecutor.kt`, `kernel/ConversationPrompt.kt` | The round loop: prompt → model → tool → observation → prompt, with nudge, budget and honesty gates. |
| Provider selection | `llm/provider/ProviderChainLlm.kt`, `ProviderPool.kt`, `ProviderRouter.kt`, `Provider.kt` | Which door (OpenRouter, Groq, NVIDIA, HF, Kilo, Pollinations, custom) is tried, in what order, and when a door is rested. |
| Consent | `agent/ConsentGate.kt`, `agent/ConsentPlan.kt` | The five-line plan the owner reads before anything changes his phone. |
| Tools | `tools/*.kt` (26 tools) | shell, python, js, linux_run, file_read/write, SAF, web_fetch, web_search, browser automation, memory, knowledge web, reminders, native_test, build_app, self_fix, self_update, crash logs, notifications. |
| Linux computer | `linux/LinuxSystem.kt`, `LinuxToolchain.kt`, `GuestEgressProxy.kt`, `linux/` | proot guest, Debian 12 rootfs, its own JVM and Android SDK, and a vetting egress proxy. |
| On-phone builder | `forge/PhoneBuilder.kt`, `ForgeCompiler.kt`, `ForgeRuntime.kt`, `ForgeProbe.kt` | Compiles, signs, aligns and packages an APK on the phone. |
| Self-repair | `healer/HealingAgent.kt`, `FixPlan.kt`, `PatchVerifier.kt`, `CrashParser.kt` | Reads the crash, proposes a fix, compiles a patch dex, verifies it, loads it at next start, rolls back if it makes things worse. |
| Self-update | `selfupdate/SelfUpdate.kt`, `GitHubRepo.kt`, `tools/SelfUpdateTool.kt` | Finds the CI release, verifies the APK, asks, installs. |
| Learning | `learn/LearningLedger.kt`, `LearningStore.kt`, `CorpusExport.kt` | Every turn, tool outcome, correction and lesson recorded with weights, dedupe and a train/val split. Exports JSONL. |
| Memory | `knowledge/MemoryLearner.kt`, `MemoryMeaningIndex.kt`, `MeaningRecall.kt`, `MemoryRanker.kt`, `MemoryCorrections.kt`, `MemoryForgetting.kt`, `MemoryChainWalk.kt` | Memory found by meaning, not by shared words. |
| Knowledge web | `knowledge/KnowledgeGraph.kt`, `KnowledgeWebMeaning.kt` | Typed edges, activation and decay, appended to the prompt. |
| Reasoning | `reason/*` | Beliefs, evidence, inference, truth maintenance, skills, working memory. |
| UI | `ui/screen/*`, `ui/VorvApp.kt` | Chat, Files, Tools, Memory, Settings, and the consent and plan surfaces. |

## 3. Health scorecard

Judged against the owner's own definition, not against a generic checklist.

| the owner's requirement | state | evidence |
|---|---|---|
| Learns from everything, everywhere, including from him | **REAL** | `learn/LearningLedger.kt`, `knowledge/MemoryLearner.kt`, `reason/*`, `appbuild/JobLessons.kt` — every send, correction, outcome and job lesson is recorded and recalled. |
| Learns by meaning, not by keyword | **REAL** | `knowledge/MemoryMeaningIndex.kt`, `MeaningRecall.kt`; the keyword path was killed and the semantic path is the one in use. |
| Does internet research when it needs facts | **REAL** | `tools/WebTools.kt` (fetch, bounded reads, per-hop host checks), the in-app browser, and a configurable search page (`ui/screen/SettingsScreen.kt:331-335`) — no key needed, any search service allowed. |
| Brings a plan in plain words before it touches the phone | **REAL** | `agent/ConsentPlan.kt` — five required lines (what, why, touches, what can go wrong, proof); a blank line means the action does not run. |
| No round cap and no time wall once a plan is accepted | **REAL** | No iteration ceiling in `kernel/CognitiveKernel.kt`; stops on completion, failure, STOP, or the prompt budget — and says which. |
| Reaches the owner when a task ends or is stuck, app closed | **REAL** | `service/FinishNotice.kt` (FINISHED / FAILED / NEEDS_YOU), the foreground service, and `service/FinishBootReceiver.kt`. |
| Drives its own Linux computer, builds and tests apps on the phone | **REAL, device-unproven** | `linux/`, `forge/`, `nativeapp/`. The biggest build ever produced 8 screens and was run on an emulator, not on the S25. |
| Repairs and updates itself | **REAL, with a security hole** | `healer/`, `selfupdate/`, `watchdog/HotPatcher.kt` — but the update trust anchor is a public key: **N-1**. |
| Evolves — gets measurably better | **NOT IMPLEMENTED** | There is no code anywhere that rents a machine, trains, evaluates, promotes or brings back a model. `docs/RULES.md` the "growing the model" rule requires exactly that, with a plan and a price first. The ledger can be exported; nothing can be imported back. |
| Is honest | **MOSTLY** | Citations are gated (`kernel/CognitiveKernel.kt:646,759`; `kernel/CitationStripper.kt:56`), uncited answers are marked, failures are named. Two live honesty defects: the heal plan file can claim "pending" after the work was done (**N-4**), and 19 findings in the repo's own ledger are still open. |

## 4. What is actually wrong, ranked by real-world hurt

| # | finding | hurt |
|---|---|---|
| 1 | **N-1 — the update trust anchor is public.** `app/build.gradle.kts:93-98` signs every shipped APK with `app/vorv-debug.keystore`, committed, password `android` in the build file; `app/vorv-debug.pin` publishes the fingerprint. `selfupdate/SelfUpdate.kt:133-160` correctly compares signers — against a key anybody holds. The fix is not a file move: Android refuses a new signer without a valid proof-of-rotation lineage, so the migration must either carry the lineage or back the data up and reinstall. | Anyone can mint an APK that Android installs over Vorv, inheriting the accessibility service and the Keystore-encrypted secrets. This is the one finding that can cost the owner the app — and the one whose naive fix would cost him the app's data. |
| 2 | **N-2 — one transient 400 benches a model for six hours.** `llm/provider/ProviderRouter.kt:92,141-147,315-324` with `llm/provider/Provider.kt:48` (`dailyRestMinutes = 360`). | A free door goes dark for the rest of the day on a message that merely contained the word "quota". Vorv answers "every free door is resting" when only one model at one door was refused. |
| 3 | **N-3 — WebView requests with a body bypass the DNS-pinned client.** `web/GuardedWebViewClient.kt:76-81`. | Reopens DNS rebinding against the app's own browser for POST/XHR. |
| 4 | **N-4 / A-122 — the heal plan file can lie.** `healer/FixPlan.kt:185-198`. | Under the top rule ("Vorv does not lie"), the self-repair path can report a step as pending after it was applied. |
| 5 | **A-121 — the production patch loader is untested.** `app/src/test/java/host/vorv/healer/PatchVerifierTest.kt:37`. | A patch that cannot load in the real loader still passes CI; the phone finds out. |
| 6 | **19 live findings from the recorded ledger** (test-strength, doc staleness, low code defects). | Individually small; together they mean the "506 fixed / 0 still true" claim was false. |
| 7 | **N-8 — every unit test depends on the ~230 MB payload fetch** (`app/build.gradle.kts:356-359`). | Slow, fragile CI; a fresh clone cannot run one test without the payload. |

**Claims that were checked and cleared** (so they are not re-raised): SSRF on `web_fetch`, IPv6-mapped bypass, SAF traversal, install-over-self, the Python audit hook scope, `packApk` zipalign and `resources.arsc`, the launcher-class check, the removed-model repeat, the main-thread model cleanup, `SecretsStore` durability, the atomic rootfs stamp. All closed at HEAD, with the file:line in `docs/FINDINGS-TRIAGE.md`.

### 4a. Found after this review, against the live release — and fixed

Checking the app's own rules against the **live** `ci-latest` release (not against a fixture) found two HIGH defects that no test bound to the workflow:

| # | finding | why it hurt | state |
|---|---|---|---|
| 1 | **N-14 — the published APK could not be selected.** The workflow published `Vorv-<version>.apk`; the app looked for `app-debug.apk` and otherwise only for a name containing "debug". The phone said "the release carries no debug APK" while a finished, signed APK sat on the same release. | The in-app updater could not install anything CI had built. | **Fixed**: the workflow publishes `app-debug.apk` again; the selector also accepts the single versioned APK the live release still carries, and refuses to guess between two. |
| 2 | **N-15 — the release did not name its commit.** The notes and title carried no commit in either format `Release.commitSha()` reads, so `buildMatches` was false for every commit and the updater refused to install a build it could not name — although GitHub held the answer in the release's tag. | The updater refused every build, even the correct one. | **Fixed**: the workflow writes the commit into the notes; `commitSha()` falls back to the tag's commit, peeled once for annotated tags, and a failed tag read is not fatal. |

Both are bound to the app by tests that read the real workflow file and the real
HTTP paths; the details are in `docs/FINDINGS-TRIAGE.md` and
`docs/SELF-UPDATE.md`.

## 5. The 512-finding ledger, re-judged

| verdict | count |
|---|---:|
| FIXED | 391 |
| OBSOLETE (code deleted by `3887f1a`) | 96 |
| LIVE | 19 |
| NOT_A_DEFECT | 6 |

Per-row verdicts with file:line proof: `docs/FINDINGS-TRIAGE.md`.

The old claim in `docs/REVIEW-VERIFICATION.md` — "506 fixed / 0 still true" — is wrong in its wording (96 were never fixed; their code was deleted) and wrong in its count (19 are still true).

## 6. The rules audit, refreshed

`docs/RULES-AUDIT.md` has been rewritten at HEAD. Summary: **OBEYED 13 · PARTIAL 1 (rule 11, the price half) · NOT IMPLEMENTED 1 (rule 14, the growing model) · MOOT 2 (rules 2 and 3, removed with the on-phone model) · BROKEN 0**. All six of the rules page's own "already-known breaks" are fixed in code.

## 7. Repo hygiene

- 20 branches are content-identical to `main` and can be deleted; 8 Dependabot branches carry unique commits; 2 branches (`fix/a-267-mutation-proof`, `research/full-read-sources`) hold commits that exist nowhere else. Decisions: `docs/BRANCH-PR-TRIAGE.md`.
- PR state could **not** be queried from this environment (no `gh` client, no GitHub API token). The eight Dependabot PRs are listed by branch and by the dependency they touch; whether each CI run is green is **unverified** and must be read on GitHub before merging anything.
- `app/vorv-debug.keystore` and `app/vorv-debug.pin` are committed on purpose (see N-1 — the reason given for it is wrong).

## 8. Limits of this review — stated, not implied

- **No device.** Nothing here is a phone result. Every "it works" in this document is a code-level reading. The S25 checklist in `docs/ROADMAP.md` §P4 is the only thing that can close them.
- **No build, no Gradle task, no APK.** The 19 live findings are read from source. Focused tests were run for the self-update contract only (49 tests, outside Gradle, no payload fetched); nothing else in the repository was executed, and the new tests still have to be run through Gradle by CI before the next release.
- **The signing migration is not planned into detail.** N-1 is recorded with its consequences — replacing the signer without a valid proof-of-rotation lineage forces an uninstall and destroys the app's data, including the Linux guest rootfs — but the chosen migration path (rotation lineage vs. backed-up reinstall) is the owner's decision and has not been made or rehearsed here.
- **Not a line-by-line re-read.** 207 files were opened and the cited regions read; the rest of the tree was pattern-scanned. `AUDIT-COVERAGE.md` has the honest per-file ledger. The previous "334 of 334 read" claim was about tree `a7bb2e0`, 25 releases ago.
- **Not a security audit in the professional sense.** No dynamic testing, no dependency CVE scan, no obfuscation review of the release build.
- **Sources, read on 27 December 2026.**
  - The signing finding rests on Android's own guidance: "The app signing key … must be kept secret", and "a third party … could sign and distribute apps that maliciously replace your authentic apps" — https://developer.android.com/studio/publish/app-signing
  - And on Android's update conditions: an update needs the same application id, the same signing certificate (or a valid proof-of-rotation) and a version code that is higher or equal — and "there is no built-in prevention against different installers updating an app when the updates have the same signing certificate and the same or higher version code" — https://developer.android.com/google/play/app-updates
  - The atomicity claims rest on `rename(2)`: "If newpath already exists, it will be atomically replaced, so that there is no point at which another process attempting to access newpath will find it missing" — https://man7.org/linux/man-pages/man2/rename.2.html The atomicity claims rest on `rename(2)`: "If newpath already exists, it will be atomically replaced", as quoted in `app/src/main/java/host/vorv/appbuild/JobStore.kt:8-11`. The Play upload-size question could not be settled from here — the support page returned 404 in this environment — so the packaging item in the roadmap is written as a decision, not a limit.
