> **Superseded — 27 December 2026.** The result table below reads "Confirmed fixed 506 / Still true 0". That wording is not accurate for HEAD `d8f07b1`: **96 of the 512 are OBSOLETE rather than fixed** (the code they describe was deleted on 25 December 2026 by `3887f1a`) and **19 are still live**. The re-triage is `docs/FINDINGS-TRIAGE.md`; the review is `docs/REVIEW.md`. Nothing below has been erased.

# Review verification — what was actually checked, and what is still open

**Checked:** 2026-12-09, against HEAD `57f39e0` plus the working tree (third
pass). **Final sweep: 2026-12-19, against the 0.9.65-beta tree on
`freebuff/93c451558b9d00f37dc655bf`** — the two items still open below were
rechecked and fixed; see "Still true" and "Fixed in the final sweep".
**Scope:** every finding in `docs/CODE-REVIEW.md` — Part I 1–240 and Part II
A-1..A-272, 512 in total.
**Method:** read each finding's own text, then read the current source or test
it names and decide whether the described mechanism can still happen. A passing
nearby test, a renamed symbol or a "Fixed" note in the document is not evidence.
The audit was static; the test runs named below are the fix evidence. No phone
run is possible here.

## Result

| Verdict | At the recheck | After the first pass | Now |
|---|---:|---:|---:|
| Confirmed fixed (the defect's mechanism is gone) | 476 | 479 | 506 |
| Still true | 30 | 27 | 0 |
| Withdrawn / obsolete (code or test deleted, no equivalent defect) | 5 | 5 | 5 |
| Reclassified as not a defect after reading the code | 1 | 1 | 1 |

The second pass fixed 25 of the 27 open findings: the 18 test-strength gaps and
7 payload/manifest items. It also found that the recheck table was stale for
seven test gaps whose test was already in the tree — A-106, A-123, A-148,
A-155, A-159, A-172 and A-214 — so those are counted as fixed now.

The document's previous sentence — "Part I findings 1–240 are closed" and
"A-265..A-272 were already fixed" — was a claim, and it was too broad. The
final sweep closed the last two items (16 and A-258); nothing in the review
remains confirmed open now.

## Fixed in the first pass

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

## Fixed in the second pass — tests that now pin their claim

| Finding | Change | Evidence |
|---|---|---|
| A-110 | `MigrationTest` builds a complete v1 file, runs every migration, and opens it through the real `VorvDatabase`; the DAO reads the row back | new case; Room's own schema validation runs |
| A-111 | a save is checked by reading the SharedPreferences XML on disk, so `apply()`-style early return cannot pass | new case in `SecretsStoreKeyStateTest` |
| A-112 | the production seed's `readError` is asserted, and `seedThreadForTest` proves the seed ran on the IO pool, not the caller | new case in `SecretsStoreMainThreadTest` |
| A-119 | `newCandidateDexFile` is the one production step (sweep, then name); two calls leave one candidate | new case; removing the sweep makes it fail (9 tests, 1 failed) |
| A-125 | an exec citation with no exec round-trip becomes `[uncited]` and is logged as forged | new case in `CognitiveKernelTest` |
| A-196 | a global set by one run and a replaced `console` are both absent in the next run | two new cases in `JsExecToolTest` |
| A-197 | a line that exactly fills the 64 KiB stream is kept whole; later output appends the truncation marker | new case; the old early `return` makes it fail (3 tests, 1 failed) |
| A-202 | an approved first run reaches execution (the failure is the missing JVM runtime, not consent), and a parallel call while the dialog is open asks once and fails closed | two new cases in `PythonExecConsentTest` |
| A-208 | the audit sink's `detailsJson` is parsed: complete command, `n=1/2`, 200-char summary split; `cwd` and the 1 s/120 s timeout clamp are covered | strengthened `ShellToolTest` case + new case |
| A-212 | each backup section's `<exclude>` elements are parsed and asserted per domain/path, instead of a substring of the whole file | strengthened `PatchKeyBackupTest` |
| A-213 | the production roster is BUILT; every patchable tool is in it, and a registered patch is the instance the roster returns | new `ToolRosterPatchTest`; the old source-grep test was removed |
| A-106, A-123, A-148, A-155, A-159, A-172, A-214 | already pinned in the tree; the recheck table had not been updated | `JsEngineTest` safe-scope case, `CitationStripperTest` `stripValidated` cases, `TokenizerDuplicateMergeTest`, `LinuxPayloadTest` consistency case, `ProvisioningTest` unreadable-stamp and tree-deletion cases, `LocalLlmBudgetTest` exact 155-token roster, `PatchRegistryTest` nested-class fallback |

## Fixed in the second pass — payload and manifest truth

| Finding | Change | Evidence |
|---|---|---|
| A-254 | `fix-proot-deps.py` patches the runpath of every `.so` that still names Termux; `patchPayloadRunpaths` runs it on every build (wired to `checkPayload` and the native-lib merge), so a cached or local payload cannot skip it; it is idempotent and fails the build if any runpath still names Termux | run on the shipped payload: 14 files patched (`libjvm`, `libjava`, `libjli`, the four launchers, the JVM natives); `readelf` shows `$ORIGIN:$ORIGIN/../lib`; `tools/forge/test_fix_proot_deps.py` builds six ELFs, runs the script twice, and finds no Termux runpath; `./gradlew :app:checkPayload` ran the task and printed the post-check |
| A-255 | `runtime-manifest.json`, `toolchain-packages.json` and the asset `toolchain.json` are asserted to be one set; the CI cache key hashes both source files | `ToolchainInventoryTest.the three package inventories are the same set` |
| A-256 | `OWN-LINUX-SYSTEM.md` now says `rootfs.sha256` is the gzip artifact's hash and names `imageManifest`/`layer` as the upstream pins | documentation check |
| A-257 | one `ForgeJars` list feeds `ForgeCompiler`, `ForgeProbe` and `ForgeRuntime`; the build gate reads the jar names from `mavenFiles` + `sdkFiles`, not a glob | `ToolchainInventoryTest.the compiler and tool jar names match the manifest` |
| A-259 | `take` is a source → destination map in every package block; `fetch-runtime.sh` emits and consumes pairs | `ToolchainInventoryTest.every take is a source-to-destination map` + `bash -n fetch-runtime.sh` |
| A-260 | the recorded closure is an object with `what`, `suite`, `recorded`, `generator`, `architecture`, `total` and `packages` | `ToolchainInventoryTest.the recorded closure carries its suite, date, generator and architecture` |
| A-262 | a bundle must carry `sourceSha256` (the phone export's digest); `make_bundle.py` refuses without it, `prepare_corpus.py` hashes the file's raw bytes (a text read normalizes CRLF), `CorpusExport` streams the digest, and `GpuImport` compares it with the exports on the phone before promotion | `GpuImportTest` mismatch/missing cases, `GpuIntakeTest.a_bundle_trained_on_an_export_this_phone_does_not_have_is_refused`, `CorpusExportTest` one-line and 2 MiB fingerprint cases, `test_prepare_corpus` CRLF case; Python 27 tests |

## Still true

None. Both items that were open here are now fixed:

| Finding | Change | Evidence |
|---|---|---|
| 16 | `JsEngine` runs in the killable `:js` sandbox process (`AndroidJsSandbox`, `JsSandboxService`, manifest `android:process=":js"`); a deadline sends `MSG_KILL` and ends a stuck native call, and the next call starts a fresh process. | `JsEngineInterruptTest` / `JsEngineTest` (the stuck script is killed and a later call still runs). |
| A-258 | The recorded apt closure is the trimmed 87-package set with no `default-jre`, `openjdk-17-jre`, GTK/X11 subtree or `zipalign`; `runtime-manifest.json`, `toolchain-packages.json` and the shipped asset `toolchain.json` are equal. | `ToolchainInventoryTest` (inventories equal, no unwanted packages). |

## Reclassified as not a defect

| Finding | Why |
|---|---|
| A-21 | The ledger's trim is `ORDER BY weight ASC, ts ASC` (`Daos.kt:292`). A `CORRECTION` carries weight 2.0, the highest tier, so it is the last row the trim reaches. The unused `LearningLedger.prune` is a second cap, not the only protection. |

## Withdrawn or obsolete

| Finding | Why |
|---|---|
| A-86, A-207 | `ShellQuote` and its test are gone; only historical notes mention them. |
| A-158, A-177, A-222 | Withdrawn in the review itself, or the cited defect does not exist in the current tree. |

## Limits of this verification

- Static reading for the verdicts; the test runs below are the evidence for the
  fixes. No owner S25 phone run took place; the final sweep used JVM tests and
  the workspace's Android emulator for the app launch check.
- A-254 now runs on every build (`patchPayloadRunpaths`), and
  `tools/forge/test_fix_proot_deps.py` pins the script on synthetic ELFs. The
  real payload was also patched and read with `readelf` here. Whether `$ORIGIN`
  resolves the JVM's libraries on Android is still a device check; the phone
  plan's Java step is that check.
- A-262's comparison is proven by unit tests. A GPU run must pass
  `--source-sha256`; `make_bundle.py` refuses to write a bundle without it, so
  the old bundle shape cannot reach the phone silently.
- The test-strength fixes are regression pins. A-119 and A-197 were shown to
  fail when their mechanism was removed (mutations above). The others exercise
  a path the product already had right: A-110 opens the migrated file through
  Room, A-213 builds the roster and dispatches a patch, A-208 parses the audit
  JSON, and so on. They would fail if the mechanism returned; they are not
  evidence of on-device behaviour.
- A-110's v1 file is the complete v1 schema as recorded in this document; it
  is a reconstruction, not a file recovered from a phone. Room's validation is
  the check that the migrations produce a schema Room accepts.
- `FileWriteAtomicTest` (84) still uses `DocumentFile.fromFile`; it proves the
  staging/swap protocol, not a real SAF provider's rename rules or a device
  crash.
- Full suite after the final-sweep change (2026-12-19):
  `gradle --no-daemon test` ran **2,102 tests, 0 failures, 0 errors, 2 skipped**
  in each of debug and release, BUILD SUCCESSFUL. Earlier historical runs:
  `./gradlew test` ran 1643 tests on 2026-12-09; later Order 3 ran 2,092 tests
  on each build with 0 failures, 0 errors, 2 skipped. Python:
  `test_make_bundle` + `test_prepare_corpus` ran 27 tests OK;
  `test_fix_proot_deps` ran 1, OK; `test_fetch_maven` ran 2, OK;
  `test_verify_apk_signing` ran 7, OK.
