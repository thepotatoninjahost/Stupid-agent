# Branch and pull-request triage

**Date:** 27 December 2026. **Tree:** `d8f07b1`. **Remote:** `origin` = `https://github.com/thepotatoninjahost/Stupid-agent.git`.

**What could not be checked here.** This environment has no `gh` client and no GitHub API token, so the *state of the eight open pull requests* — open or closed, green or red, approved or not — could not be read. Everything below is derived from the git objects in the clone. The PR decisions are therefore recommendations tied to branch content, and each one must be confirmed on GitHub before anything is merged or closed.

---

## 1. Branches whose content is already in `main` — safe to delete

These are **ahead 0** of `main`: every commit they contain is already in `main`. They carry no work. Deleting them removes nothing.

| branch | behind main by | note |
|---|---:|---|
| `fix/a-265-permission-bridge` | 325 | Its commit (`7c9b9b4`) is in `main`; the unreachable permission bridge was deleted there. |
| `fix/a-267-failover-label` | 323 | In `main`. |
| `fix/a-268-ledger-pairing` | 322 | In `main`. |
| `fix/ci-parallel` | 321 | In `main`. |
| `fix/forge-proot` | 303 | In `main`. |
| `fix/rev-brain` | 299 | In `main`. |
| `fix/rev-egress` | 289 | In `main`. |
| `fix/rev-install` | 262 | In `main`. |
| `fix/rev-patchkeys` | 269 | In `main`. |
| `fix/rev-paths` | 281 | In `main`. |
| `fix/rev-sandbox` | 276 | In `main`. |
| `fix/rev-toolchain` | 295 | In `main`. |
| `fix/review-findings` | 455 | In `main`. |
| `fix/review-salvage` | 304 | In `main`. |
| `fix/ui-legibility` | 454 | In `main`. |
| `freebuff/93c451558b9d00f37dc655bf` | 30 | In `main`. |
| `lemon/execute-review-plan` | 450 | In `main`. |
| `lemon/fix-local-prompt-budget` | 423 | In `main`. |
| `lemon/local-prompt-fit` | 425 | In `main`. |

**Decision: delete these 19 branches** (remote and local if any exist). They are noise; every commit is preserved in `main`.

## 2. Branches with commits that exist nowhere else — keep

| branch | state | decision |
|---|---|---|
| `fix/a-267-mutation-proof` | ahead 1 (`c88f0b6`), behind 323 | **Keep.** It holds a commit that is in no other branch. Read it before deleting anything; if it is superseded, cherry-pick what matters into `main` and then delete the branch. |
| `research/full-read-sources` | ahead 1 (`bd355d3`), behind 147 | **Keep, do not merge.** It carries the 162k-line source snapshot used by the research passes. It has never been through CI and must never be merged into `main` — it is a research artefact, not an application change. Move it to a tag or an archive branch so it stops appearing as a merge candidate. |

## 3. Dependabot branches — keep, and merge one at a time

| branch | bump | extra commits | decision |
|---|---|---|---|
| `dependabot/gradle/org.tukaani-xz-1.12` | `org.tukaani:xz` 1.10 → 1.12 | none | **Merge first.** Smallest surface; the library is on the classpath of the release build (the R8 failure recorded in `AGENTS.md` is about `commons-compress` referencing `org.tukaani.xz`). |
| `dependabot/gradle/com.android.application-9.5.3` | AGP 9.5.1 → 9.5.3 | none | Merge after the xz bump. Run `assembleRelease` (not a debug build) — the R8 failure is only visible in a release build. |
| `dependabot/gradle/org.robolectric-robolectric-4.18.1` | Robolectric 4.17 → 4.18.1 | none | Merge after AGP. Robolectric is the JVM test layer; run the full unit suite. |
| `dependabot/gradle/kotlin-b75129fbe2` | Kotlin group (2 updates) | `4675e76` pins libtalloc 2.6.0 — **already in `main`** (`tools/forge/runtime-manifest.json:119-125`) | Merge after Robolectric. The libtalloc pin is a duplicate of what `main` already has; the diff against `main` is the version bump only. |
| `dependabot/gradle/androidx-548a5d9224` | androidx group (2 updates) | `efe6b7c` (compileSdk 37.1 / android-37.1) and `7dc4f81` — the SDK work is **already in `main`** (`app/build.gradle.kts:25` `compileSdk = 37`, `tools/forge/ensure-sdk.sh:13`) | **Merge last.** Androidx is the largest surface in the app. The extra commits on the branch are older than `main`'s copies of the same work; rebase onto `main` before merging so only the bump is applied. |
| `dependabot/github_actions/actions/cache/restore-6.1.0` | `actions/cache/restore` 4.3.0 → 6.1.0 | none | Merge after the Gradle bumps. Workflow-only, but it runs in the build that ships the APK. |
| `dependabot/github_actions/actions/cache/save-6.1.0` | `actions/cache/save` 4.3.0 → 6.1.0 | none | Merge with the restore bump. |
| `dependabot/github_actions/actions/setup-java-6.3.0` | `actions/setup-java` 6.2.0 → 6.3.0 | none | Merge with the other workflow bumps. |

**Rules for all eight:** one at a time, never in a batch; each one ends with a green CI run **and** a release build (`assembleRelease`), because the unit suite has never caught the two release-only failures this project has hit (`AGENTS.md`). The owner wants the app working, not a green tick — if a bump breaks the payload, the toolchain or the release signing, close the PR and leave the pin where it is.

**PR state is unverified.** Eight PRs are said to be open. Before touching any of them, read the list on GitHub: which are red, which are green, which the owner already closed. Two of the previous Dependabot PRs were red when last looked; if those are still red, close them and let Dependabot re-open against the new base rather than debugging a stale branch.

## 4. Recommended order of operations

1. Read the PR list on GitHub (cannot be done from here) and record the real state in this file.
2. Delete the 19 branches in §1 — nothing is lost; every commit is already in `main`.
3. Rebase `fix/a-267-mutation-proof` onto `main`, read its diff, cherry-pick if it is still wanted, then delete the branch.
4. Move `research/full-read-sources` to an archive tag so it stops being a merge candidate, and keep it out of `main` permanently.
5. Merge the eight Dependabot bumps in the order in §3, one at a time, each with a green CI and a successful `assembleRelease`.

**Nothing above has been done.** No branch was deleted, no PR was merged, no push was made. The owner's order is required first.
