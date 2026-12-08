# Review verification — what was actually checked, and what is still open

**Checked:** 2026-12-08, against HEAD `08e4178` plus the working tree.
**Scope:** every finding in `docs/CODE-REVIEW.md` — Part I 1–240 and Part II
A-1..A-272, 512 in total.
**Method:** read each finding's own text, then read the current source or test it
names and decide whether the described mechanism can still happen. A passing
nearby test, a renamed symbol or a "Fixed" note in the document is not evidence.
The check was static: no Gradle run was part of the audit, and no phone run is
possible here.

## Result

| Verdict | At the recheck | Now |
|---|---:|---:|
| Confirmed fixed (the defect's mechanism is gone) | 476 | 479 |
| Still true | 30 | 27 |
| Withdrawn / obsolete (code or test deleted, no equivalent defect) | 5 | 5 |
| Reclassified as not a defect after reading the code | 1 | 1 |

The document's previous sentence — "Part I findings 1–240 are closed" and
"A-265..A-272 were already fixed" — was a claim, and it was too broad. The
findings below are where the current tree did not match the claim; 84, A-198
and A-245 were fixed after the recheck, leaving 27 open.

## Fixed in this pass

| Finding | Change | Test |
|---|---|---|
| 135 | `linux_run` runs the blocking guest command on `Dispatchers.IO`, not the CPU pool | source check (no test: the dispatcher is not observable in JVM) |
| A-97 | `WebVerdict.report()` prints each check's `detail`, not only its name | `WebVerdictTest.a report carries the detail of a failed check` |
| A-199 | `memory_web` refuses a blank `q` instead of querying `LIKE '%%'` | `MemoryWebToolTest.a blank query is refused instead of matching the whole store` |
| A-224 | `google()` precedes the Central mirror in both repository blocks | build-config change |
| A-228 | `docs/OWN-LINUX-SYSTEM.md` test counts corrected to 10 / 12 / 19 | the counts are the files' `@Test` counts |
| A-237 | `LinuxToolchain` comment names the real JDK directory and the glob that finds it | source check |
| A-198 | the consent contract has its own `FAILED` state carrying the bridge's cause; `askConsent` converts a throw instead of letting it escape, and `python_exec` keeps its "consent dialog failed … fail closed" sentence | `ConsentGateTest.a throwing bridge becomes a failed decision and a stop still propagates`, `PythonExecConsentTest` (3 cases; the new and two existing A-198 cases were run against the old bare call and failed) |
| A-245 | `batchScript` asks `dpkg-deb` for the archive's package/version and `dpkg --compare-versions`; an equal or newer guest copy is skipped and marked, an older one is unpacked as before | `LinuxToolchainTest.a package older than the guest's own copy is skipped, not unpacked` + `…newer than the guest's own copy is still unpacked` (real `/bin/sh` with stand-in dpkg tools) |
| 84 | `file_write` overwrites through a staging document and a two-rename swap; a failure leaves the old document intact, an interrupted swap is repaired on the next write, and a provider that cannot rename is refused instead of written in place | `FileWriteAtomicTest` (6 cases) |

## Reclassified as not a defect

| Finding | Why |
|---|---|
| A-21 | The ledger's trim is `ORDER BY weight ASC, ts ASC` (`Daos.kt:292`). A `CORRECTION` carries weight 2.0, the highest tier, so it is the last row the trim reaches. The unused `LearningLedger.prune` is a second cap, not the only protection. |

## Withdrawn or obsolete

| Finding | Why |
|---|---|
| A-86, A-207 | `ShellQuote` and its test are gone; only historical notes mention them. |
| A-158, A-177, A-222 | Withdrawn in the review itself, or the cited defect does not exist in the current tree. |

The rest of Part II — including A-91..A-95, A-243, A-244 and A-246..A-264
apart from the payload items listed below — was checked against the current
scripts and code: each named mechanism is gone, and the fix is in the tree.

## Still true — product behaviour

| Finding | Current evidence | Why it is open |
|---|---|---|
| 16 | `JsEngine.kt:96-107` | A script stuck in a long native call cannot be interrupted from Java. The engine keeps one stuck worker instead of spawning one per call, which bounds the damage but does not stop the call. A real fix is process isolation, the same class of change `CHANGES.md` defers for `python_exec`. |

## Still true — tests that do not pin their claim

These are test-strength gaps: the product code is not shown broken, but the
named test would stay green if the defect returned.

| Finding | Test | What is missing |
|---|---|---|
| A-106 | `JsEngineTest.kt:29` | catches every `Throwable`; no class-name-lookup case |
| A-110 | `MigrationTest.kt:159` | reads column names only; never opens a migrated file through Room |
| A-111 | `SecretsStoreKeyStateTest.kt:91` | reuses the same cached prefs; no disk/process check |
| A-112 | `SecretsStoreMainThreadTest.kt:25` | asserts only the empty value; no `readError`, no thread witness |
| A-119 | `HealingAgentBudgetsTest.kt:96` | calls `sweepCandidateDex` directly; `writeTempDex` is unwired |
| A-123 | `CitationStripper.kt:21` | `strip` survives; only tests call it |
| A-125 | `CognitiveKernelTest.kt:272` | only positive exec citations; no forged ref |
| A-148 | `TokenizerTest` | no duplicate-pair file case |
| A-155 | `LinuxPayloadTest.kt:40` | `assertNotNull` on a non-nullable `List` |
| A-159 | `ProvisioningTest` | no unreadable-stamp case, no tree-deletion assertion |
| A-172 | token-budget tests | no test asserts `toolRosterTokens`; only lower bounds |
| A-196 | `JsExecToolTest.kt:118-129` | `Packages`/`ProcessBuilder` cases assert only `!ok`; no global-write case |
| A-197 | `JsSandboxOutputCapTest` | no line exactly fills the buffer; marker only on a cut line |
| A-202 | `PythonExecConsentTest.kt:51-88` | no approved-run case, no concurrent-dialog case |
| A-208 | `ShellToolTest.kt:215-223` | audit sink discards `detailsJson`, asserts only `audit.size` |
| A-212 | `PatchKeyBackupTest.kt:36-45` | substring-matches both XML files; not per-section |
| A-213 | `PatchRegistryTest.kt:58-62` | greps source text for construction sites; never builds the roster |
| A-214 | `PatchVerifierTest.kt:244-265` | nested-class parent fallback still untested |

## Still true — payload and manifest truth

| Finding | Evidence | Why it is open |
|---|---|---|
| A-254 | `libjvm.so` (7), `libjava.so` (4), `libforge-java.so` (1) still carry `com.termux` runpaths | `fix-proot-deps.py` patches the proot binaries, not the JVM set |
| A-255 | `runtime-manifest.json` still holds a second 169-entry toolchain copy | `build.yml:155` hashes only `runtime-manifest.json`; the duplicate can drift |
| A-256 | `rootfs.sha256` is the hash of our gzip output | `OWN-LINUX-SYSTEM.md:72-74` calls it the upstream pin; it is the build artifact's hash |
| A-257 | `ForgeCompiler.kt:44-47`, `ForgeProbe.kt:38-40` | Kotlin compiler jar names are hardcoded at 2.4.21 while the manifest is the source of truth |
| A-258 | `toolchain.json` closure | still pulls `default-jre`, `openjdk-17-jre`, GTK and unused `zipalign` |
| A-259 | `runtime-manifest.json` | `take` is a list in top-level `packages` and a rename map in `linuxSystem.packages`; each reader would break on the other's shape |
| A-260 | `toolchain-packages.json` | still a bare 169-entry array: no suite, date, generator, architecture or total |
| A-262 | `GpuImport.kt:47,157-184` | `corpusSha256` is carried into the generation record and never compared with the export it claims to describe |

## Limits of this verification

- Static reading only: no Gradle test run and no device run were part of the
  audit. A "confirmed fixed" verdict means the code cannot exhibit the
  described mechanism; it does not mean a test was executed.
- Where the review's line numbers were stale, the current symbol was found by
  search; a finding whose code moved and whose mechanism survived is still
  recorded above.
- Nine fixes landed in this pass (135, A-97, A-199, A-224, A-228, A-237,
  A-198, A-245, 84). Five have new tests (A-97, A-199, A-198, A-245, 84). Four
  have no test: the `linux_run` dispatcher change (135), the `google()`
  repository order (A-224), the documentation count fix (A-228) and the
  comment fix (A-237). Their rows above record the build change or source
  check that stands in place of a test.
- A-198's test was run against the old bare bridge call and failed there
  (3 cases), proving it exercises the failure it names. The `FileWriteAtomicTest`
  cases use `DocumentFile`'s `java.io.File`-backed provider: they prove the
  staging/swap protocol and its cleanup, not the `ContentResolver` stream that
  production uses, and not on-device crash behaviour. The provider-extension
  case is simulated with that same provider, so a real SAF provider's rename
  rules are not exercised.
- The two 84 cases for a rename-less provider and an extended backup name were
  run against the code before the last change and failed there (6 tests, 2
  failed), proving they exercise the paths they name.
- After the fixes, `./gradlew :app:testDebugUnitTest` ran 1619 tests with 0
  failures and 2 skipped. That run is the fix evidence; the audit above was
  static, and no phone run took place.
