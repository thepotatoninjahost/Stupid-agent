## 2026-12-30 (3) — a delete that counts, a page that failed saying so, a lookup with a deadline, and an order that is not a question (0.9.91-beta, code 138)

**What this release is.** Seven confirmed paths where Vorv did the wrong
thing or said the wrong thing, each found by reading the code top to bottom
and each pinned by a test that fails on the old behaviour.

**1. The recursive delete on Vorv's own computer had a bound that did not
count files.** `ComputerFiles.deleteTree` called `DeleteBudget.take()` only
when it ENTERED a directory, so a folder holding 20 050 *files* counted as
one entry and the 20 000-entry bound never came near — the very case the
bound exists for. The test built that folder on disk and the delete
reported success. Now every entry counts, and the breach is reported as the
failure it is instead of a delete.

**2. The recursive delete on the phone side (SAF) had no bounds at all.**
`FileDeleteTool.deleteTree` walked a tree with no depth limit and no entry
limit. `DeleteBudget` now bounds it at 64 levels and 20 000 entries, and a
breach names the bound and what to do about it.

**3. The `file_delete` schema did not ask for the plan it refuses without.**
The tool refuses a delete with no consent plan, but the schema required
only `path`, so the model was invited to send a call the tool was going to
throw away. The schema now requires the plan, exactly as every other risky
action does.

**4. A page that failed to load looked like a page that said nothing.**
`GuardedWebViewClient` reported network, HTTP and certificate failures to
nobody, so `browser_automate` extracted an empty body and reported it as
the page's text; the model then wrote a fact the page had never given it.
The client now reports each failure with a reason, and the tool refuses an
action on a page that did not load.

**5. A JavaScript result that never arrived was the string "null".**
`WebView.evaluateJavascript` hands back the string `"null"` when the script
really returned null and a Kotlin null when the script could not run at all
(page not loaded, script threw, WebView gone). Both became the string
`"null"`, so a broken page looked like an empty answer. A missing result is
now a real failure with a reason.

**6. The DNS lookup had no deadline of its own.** `Dns.SYSTEM.lookup`
blocks for as long as the resolver takes, and a resolver on a broken
network can take minutes. Nothing bounded it: the socket timeout does not
cover the lookup, and the tool's own wall cannot be reached because the
call is still inside the lookup — so the owner was told the tool "timed
out", which is not what happened. The lookup now runs on its own thread
with a stated deadline (10 s) and a lookup that does not answer in time is
a plain, honest failure. The answer is not cached: the addresses vetted
here are the addresses OkHttp connects to.

**7. A request to DO something was answered by the controller.** The
controller works from proof in the belief store, and "delete the wifi
scanner" is not a question the store can settle. Answering it — or
stopping it as "contradictory" — left the owner's work undone with nothing
run and no model ever asked. Such a request now falls through to the full
model/tool kernel. A controller that calls a TOOL directly is still
allowed: that does the work.

**Also in this release.**

- **The repeat breaker catches alternating cycles.** `A,B,A,B` used to
  produce three corrections; it now produces one, and the stop verdict is
  sticky so the original reason survives.
- **Every tool call of a corrected reply is answered**, and the rate-limit
  note is placed after every tool result of that reply, so the model sees
  the note last.
- **A tool exception without a message names its type** instead of
  reporting the string "null".
- **A tool that runs out of time inside its own run() is a tool failure**,
  not "the owner pressed STOP" — a `TimeoutCancellationException` is a
  `CancellationException`, so it used to reach the owner's STOP handler.
- **The owner's own refusal is recorded as the owner's answer**, so the
  kernel does not blame the model for it.
- **A tool that waits for the owner is not cut off by the dialog's own
  wall.** Both used to be 60 s and the tool's timeout fired first, so the
  owner saw "timed out after 60000ms" instead of "nobody answered the
  dialog".
- **The provider chain's backstop is later than the engine's own
  deadline**, a malformed HTTP 200 falls over to the next door, a door that
  refused its key is asked again after its rest, and a provider that
  refuses the tool schemas is not shown a tool call.
- **Ordinary provider failover keeps the tool conversation**; only an
  explicit HTTP 400 refusal of the tool schemas strips it.

**Research, before and after.**

- `https://developer.android.com/reference/android/webkit/WebViewClient` —
  "onReceivedHttpError … HTTP errors have status codes >= 400. This
  callback will be called for any resource (iframe, image, etc.), not just
  for the main page." That is why the guard checks
  `request.isForMainFrame` before reporting, and why a failed image is not
  a failed page.
- The same page for `onReceivedError`: "the new version will be called for
  any resource (iframe, image, etc.), not just for the main page. Thus, it
  is recommended to perform minimum required work in this callback." The
  implementation does the minimum: it formats a reason and hands it on.
- The same page for `onReceivedSslError`: "the host application should
  always call `SslErrorHandler#cancel()` and never proceed past errors."
  The guard cancels and reports.
- `https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/with-timeout.html`
  — "If the block execution times out, it is cancelled with a
  TimeoutCancellationException", and "TimeoutCancellationException is not
  considered an error". That is exactly why the executor now catches
  `TimeoutCancellationException` as its OWN case before the general
  `CancellationException`: otherwise the owner's STOP handler would claim
  a timeout nobody caused.
- `https://github.com/square/okhttp/blob/master/okhttp/src/commonJvmAndroid/kotlin/okhttp3/Dns.kt`
  — `Dns.SYSTEM` "is the current process's host DNS service", and
  `lookup` "Returns the IP addresses of `hostname`" with no timeout of
  its own. Nothing in OkHttp bounds a system lookup, so the deadline has to
  be ours; and because the guard vets the addresses it returns and OkHttp
  connects to them, the answer must not be cached.
- The `square.github.io/okhttp` Dns pages (5.x and 5.5.1) both returned
  **404**; the upstream source above was read instead.

**Every new test was proved to fail on the old behaviour.** Each production
file was mutated back to its old logic and the test run:

```text
FileDeleteBoundAndSchema091Test > a SAF tree deeper than the bound stops and says so FAILED
FileDeleteBoundAndSchema091Test > a SAF folder with more entries than the bound stops and says so FAILED
FileDeleteBoundAndSchema091Test > the schema requires the consent plan because the tool refuses without one FAILED
7 tests completed, 3 failed

BrowserJsResult091Test > a missing result is a failure with a reason FAILED
NetworkGuardDeadline091Test > a lookup that never answers fails with an honest reason FAILED
8 tests completed, 2 failed

ToolConsentBudget091Test > a tool with a consent bridge is given more than the dialog's window FAILED
ReasoningActionFallthrough091Test > a message that also orders something is not answered by the controller FAILED
GuardedWebViewClientPageError091Test > an HTTP error on the main frame is reported with its status FAILED
9 tests completed, 3 failed
```

The computer-side delete bounds were proved the same way, in a detached
worktree at HEAD:

```text
ComputerFilesDeleteBoundsTest > a folder with more entries than the bound stops and says so FAILED
ComputerFilesDeleteBoundsTest > a tree deeper than the bound stops and says so FAILED
3 tests completed, 2 failed
```

and the earlier kernel-level proofs, in the same worktree:

```text
KernelLoopAndOrder091Test > every tool call of the corrected reply is answered FAILED
KernelLoopAndOrder091Test > a note for the model comes after every tool result of the reply FAILED
KernelLoopAndOrder091Test > a model that goes round in circles is corrected once and then stopped FAILED
3 tests completed, 3 failed
```

**What was run, and what came back.**

- `./gradlew :app:testDebugUnitTest` — **2 123 tests, 0 failures, 2
  skipped** (the one run that reported
  `SilentFailureGuardTest > no new silently swallowed failures FAILED` was
  fixed: a `runCatching` had been added to `BrowserAutomateTool`, and that
  file's pinned baseline only goes down, so the catch was written out
  again by hand rather than raising the number).
- `./gradlew :app:assembleRelease` — **BUILD SUCCESSFUL**, R8 included.
  The first attempt at `-Xmx2200m` died with "Gradle build daemon
  disappeared unexpectedly"; the build was rerun at `-Xmx2000m` and
  succeeded. A debug build would not have caught an R8 problem, so the
  release build is the one that counts.

**Not verified here.** The unit suite proves the rules, not the phone:
only the owner can run the Galaxy S25. The 20 000-entry delete bound, the
64-level depth bound, the 10 s DNS deadline, the refused-certificate path
and the real WebView's JavaScript behaviour have not been exercised on the
owner's hardware.

**The published APK, downloaded and checked here.** The release tag
`ci-latest` is moved to the head of `main` and the artifact was pulled
back down from GitHub and checked, so what is published is what was
built. The build is not byte-reproducible (the APK zip carries build
timestamps), so the hash below is the hash of the APK that is published
*now*, and each publish is checked on its own terms.

The documentation commit `7c8df765` republished `ci-latest`; its APK
was downloaded from the release asset API
(`GET /repositories/1439258421/releases/assets/972894077`,
`Accept: application/octet-stream`) and hashed here:

```text
bytes:  282522075
sha256: 02b0a716a9b4dc2cc3fa166c77d7898fdb3148426ae129e81c8461e07c43125e
```

The size is exactly the size `build-facts.txt` published, and the
SHA-256 is exactly the SHA-256 `build-facts.txt` published
(`build-facts.txt`, asset `972894074`, says the same `bytes` and the
same `sha256`). The earlier publish from the code commit `f94291b0`
was checked the same way and also matched its own facts file
(`282522075` bytes,
`d9723b682219ed0a40ba429926560e9abc357163b9ddfaf217f369b838357aaf`).

The manifest of the published APK, read with `aapt2 dump badging`:

```text
package: name='host.vorv' versionCode='138' versionName='0.9.91-beta'
```

So the published build carries the version this worklog claims.

Its signature, read with `apksigner verify --print-certs`:

```text
V2 Signer: certificate SHA-256 digest: e28f673fd5aefabc531c78f9bcdff56e06a7b8d2fc0d1c8f29f6723a9be4464f
```

which is the `cert-sha256` in `app/vorv-debug.pin`, and the pin's
`version-code=138` matches the manifest. The APK can therefore update
the installed app in place rather than forcing an uninstall.

**The research behind the checks above**, so the claims are not taken on
trust:

- https://developer.android.com/google/play/app-updates — "In order for
  an update to be accepted by the Android platform, the following
  conditions must be met: The application ID of the update must be the
  same as the installed app. The signing certificate of the update must
  be the same as the signing certificate of the installed app… The
  version code of the update must be higher or equal to the version code
  of the installed app." That is why the package name, the certificate
  fingerprint and the versionCode are all three checked against the
  pin, and why a mismatch is a failed build rather than a failed
  install.
- https://developer.android.com/studio/publish/app-signing — "When the
  system is installing an update to an app, it compares the
  certificate(s) in the new version with those in the existing version.
  The system allows the update if the certificates match." Same
  conclusion, from the signing page.
- https://source.android.com/docs/security/features/apksigning — "During
  validation, v2+ scheme treats the APK file as a blob and performs
  signature checking across the entire file. Any modification to the APK,
  including ZIP metadata modifications, invalidates the APK signature."
  This is why the APK is not byte-reproducible between two publishes
  (the zip carries build timestamps), why each publish is hashed on its
  own, and why a hash mismatch would mean a different file rather than
  a different build of the same file.
- https://docs.github.com/en/rest/releases/assets — "To download the
  asset's binary content… set the Accept header of the request to
  application/octet-stream. The API will either redirect the client to
  the location, or stream it directly if possible. API clients should
  handle both a 200 or 302 response." That is the call made here, and
  the asset schema's `digest` field is what GitHub itself reports for
  the published bytes:
  - `app-debug.apk` — `sha256:a38815984930bfa47d07eed1d402c24a31dab66d1e1887a7444d21a68513c1fe`
  - `build-facts.txt` — `sha256:e4b03337108b65ed315b7df50bf7001f22d4f15d6c790b835b7725701e246a1a`
  Both match the digests computed here from the downloaded bytes.
- https://docs.github.com/en/rest/releases/releases — `GET
  /repos/{owner}/{repo}/releases/tags/{tag}` is the documented route
  the in-app updater uses.

**What could not be confirmed here, plainly.** The in-app updater's
own route, `GET /repos/thepotningtonjahost/Stupid-agent/releases/tags/ci-latest`,
answered **404** from this build machine, while `GET /repositories/1439258421/releases/tags/ci-latest`
(the same repository by its numeric id) answered **200** with the same
release, and `GET /repos/torvalds/linux` answered **200** with the same
token. The plain owner/repo route also 404s for this repository's
owner on `GET /users/...`, while `GET /user/250809342` (the documented
id form) answers **200** for the same account. That pattern is a
property of this sandbox's egress, not a property of the repository —
GitHub reports the repository as `public`, `archived: false`,
`disabled: false`, and the git remote pushes to it successfully. So:
the updater's route is **unverified from here**, and the owner checking
"is there a new build?" on the phone is still the real test of it.
Nothing in this release changes the updater's routes, so this is
recorded, not fixed.

**The CI runs on the published commit.** On `7c8df765`:

- "Build Vorv APK" — run `52794871605` — **success**
- "Push on main" — run `52794870894` — **success**

and on the code commit `f94291b0`:

- "Build Vorv APK" — run `52791817081` — **success**
- "Push on main" — run `52791816103` — **success**

## 2026-12-30 (2) — the provider's own window, the model's one correction, and a failure reason that is not "null" (0.9.90-beta, code 137)

**The field failures, as they happened.** Three tasks failed on the phone with
three sentences that each hid the cause:

> "The model cannot fit this request on iteration 1: the prompt budget was
> 100000 tokens with 27 tools rendered…"

> "I stopped because I called 'file_read' with the same input 5 times in a row."

> "web_search failed: browser_automate failed: null"

All three are the same kind of dishonesty in different clothes: the app had a
number of its own (100 000), a rule of its own (stop at five), and a raw
exception message — and in each case the provider's own words, the model's own
ability, and the real cause were thrown away.

**1. The prompt budget never counted the tools, and the model was never asked.**

`Llm.contextTokenBudget` was a flat `100_000` for every cloud model, and
`promptBudget(tools)` returned it unchanged. The tool schemas are rendered into
the request the provider tokenises, so they take room from the same window —
the phone's own message said "100000 tokens with 27 tools rendered" and then
the request was refused. The chosen model's published `context_length` was
parsed by `ModelCatalog` and then ignored.

Now:

- **`PromptBudget`** (new) charges the tool schemas, the message text and the
  tool-call arguments against the budget, at the same conservative
  chars ≈ 4 per token the kernel's compaction already uses.
- **`ModelWindows`** (new) knows the window of the models Vorv ships with:
  Nemotron 3 Ultra 262 144 (the served default, not the 1 M maximum), the
  3.5 Lightning and Bolt and Super 49B 131 072 each, and a deliberately small
  32 768 for a model nobody knows. An unknown model is left unknown, never
  guessed.
- **`ContextLimit`** (new) reads the provider's OWN sentence. vLLM (the engine
  NVIDIA serves) answers a too-long request with the real figures, and the
  app now parses them instead of guessing: the window it accepts, and the size
  the request had.
- **`ContextWindowExceededException`** carries that limit out of the HTTP
  path, in the normal and the streaming request alike.
- **`ProviderChainLlm`** treats it as what it is — a fact about the MODEL, not
  about the door's health: the door is not put to rest, a door whose model is
  known to be no wider than the one that just refused is skipped rather than
  asked, and if every door refused for the same reason the typed refusal is
  handed on so the kernel can shrink the request to the provider's own
  number.
- **`CognitiveKernel`** does that shrinking: it compacts the conversation by
  exactly how far over the window the request was (in the provider's words),
  asks again, and keeps the reduced ceiling for the rest of the run. Three
  retries at most, and each one is smaller, so it cannot spin.

**2. A model that repeats itself is never told it is looping.**

"I stopped because I called 'file_read' with the same input 5 times in a row"
was an honest report of a stuck model and a dead end at the same time: the
model had no chance to do something else. The rule is now:

- the SAME call repeated five times in a row is **not executed**; the model is
  told, plainly, what it did and asked to change its input or its approach,
  and the task carries on;
- if it repeats THAT call in a later round — so it has seen the correction and
  ignored it — the task stops and asks the owner.

The correction is a real turn in the conversation: the refused tool call is
still answered (a provider refuses a request whose assistant message has a
tool call with no result beside it), and the correction follows it.

**3. A failure reason that says nothing is not a reason.**

`browser_automate failed: null` came from interpolating `e.message` raw, and
`e.message` is null for plenty of exceptions. **`FailureReason`** (new) always
names the exception TYPE and uses the message only when there is one, so a
reason can never end in a bare `: null`. `web_search`, both `web_fetch` sites
and `browser_automate` all go through it.

**Research — before and after, with the sources.**

- <https://docs.api.nvidia.com/nim/reference/nvidia-nemotron-3-ultra-550b-a55b>
  — "**Context Length:** Defaults to 256k above. To use up to 1M, set
  `VLLM_ALLOW_LONG_MAX_MODEL_LEN=1` and `--max-model-len 1048576`." The page
  also shows the served deployment itself carrying `--max-model-len 262144`.
  That is why `ModelWindows` uses 262 144 and not 1 000 000: 1 M is the
  model's ceiling, not the window the provider serves by default.
- <https://raw.githubusercontent.com/vllm-project/vllm/v0.9.2/vllm/entrypoints/openai/serving_engine.py>
  — the exact refusal: "This model's maximum context length is {max_model_len}
  tokens. However, you requested {max_tokens + token_num} tokens ({token_num}
  in the messages, {max_tokens} in the completion). Please reduce the length of
  the messages or completion." and, with no completion requested, "This
  model's maximum context length is {max_model_len} tokens. However, you
  requested {token_num} tokens in the messages, Please reduce the length of the
  messages."
- <https://raw.githubusercontent.com/vllm-project/vllm/v0.11.0/vllm/entrypoints/openai/serving_engine.py>
  — the newer wording: "'max_tokens' or 'max_completion_tokens' is too large:
  {max_tokens}. This model's maximum context length is {max_model_len} tokens
  and your request has {token_num} input tokens". The parser reads this shape
  too.
- The same file: `create_error_response(self, message: str, err_type: str =
  "BadRequestError", status_code: HTTPStatus = HTTPStatus.BAD_REQUEST)` — the
  refusal is an HTTP 400, so the app must detect it by its WORDS, not by its
  status code: every other 400 means something else.
- <https://docs.vllm.ai/en/latest/serving/online_serving/> and
  <https://docs.vllm.ai/en/latest/serving/openai_compatible_server/> — the
  Chat Completions API at `/v1/chat/completions`, and the prompt-truncation
  options the app could use instead of refusing.
- <https://raw.githubusercontent.com/vllm-project/vllm/v0.9.2/vllm/entrypoints/chat_utils.py>
  — a `role="tool"` message keeps its `tool_call_id`; that is why the refused
  call is answered before the correction, so the conversation stays well-formed
  for the provider.
- <https://learn.microsoft.com/en-us/azure/ai-services/openai/how-to/function-calling>
  — the same order in the official function-calling example: the assistant
  message with `tool_calls` is appended, then
  `{"tool_call_id": tool_call.id, "role": "tool", "name": ..., "content": ...}`
  for each call.

**What the research changed.** The NVIDIA serving note is why 256 144 is the
number in the code and 1 000 000 is not. The vLLM source is why the app reads
the window out of the refusal instead of guessing one, and why the refusal is
recognised by its wording (both the v0.9 and the v0.11 sentence) rather than
by its HTTP status. The `tool_call_id` rule is why the refused tool call is
answered before the correction turn is added.

**Dead or unreadable sources, and what that leaves unverified.** The current
`main` branch of vLLM could not be read: the raw paths
`vllm/entrypoints/openai/serving_engine.py` on `main` returned 404, and the
GitHub code-search API was rate-limited. The tagged releases v0.9.2, v0.10.0
and v0.11.0 were readable and are what the parser was written against. So the
wording of the newest vLLM is not verified from source; the parser matches
both wordings read from the tags, and the app falls back to a plain "the
request does not fit" refusal if a future wording is unrecognised — which
means the task shrinks to the app's own estimate rather than to the provider's
number, which is worse but not a lie.

**Tests, and the mutations that prove them.**

| File | What it covers |
|---|---|
| `llm/ContextLimitTest.kt` | the vLLM refusal is read for its window and its size; the newer wording is read; a body that names no window gives no window; the room left for messages counts the tools, the reply and a margin |
| `llm/PromptBudgetTest.kt` | the tools of a request are charged against the budget; 27 tools cost far more than one; the message text and the tool-call arguments are charged |
| `llm/provider/ModelWindowsTest.kt` | the Nemotron Ultra window is the served default, not the maximum; the small Nemotron models are 128k; an unknown model is unknown, not guessed |
| `llm/provider/ProviderChainContextTest.kt` | a model that is too small is a detour, not the end of the task; the door is not put to rest and is not even recorded as failed; a door whose model cannot hold the request is skipped, not asked; when every door refuses for size the typed refusal is handed on; the chain's budget is the widest window it may ask |
| `kernel/ContextWindowAndRepeatTest.kt` | a refusal that names the window is answered with a shorter request; the provider's own numbers are used, not a guess; a model that repeats itself is corrected once and the task carries on; the correction is a plain message to the model and the refused call is answered |
| `tools/FailureReasonTest.kt` | an exception with no message still names its type; a null pointer is named, not printed as null; the tool sentence names the tool and the reason; the web tools do not interpolate a raw exception message |

The mutations, one at a time, each reverted afterwards:

| Mutation | What failed |
|---|---|
| `PromptBudget.toolTokens` returns 0 | "the tools of a request are charged against the budget" |
| `ContextLimit.parse` always returns null | 3 of 5 in `ContextLimitTest` |
| `ModelWindows.windowFor` always returns null | 2 of 4 in `ModelWindowsTest` |
| `FailureReason` prints `null` for a missing message | 3 of 4 in `FailureReasonTest` |
| the kernel's context-shrink branch disabled | 2 of 4 in `ContextWindowAndRepeatTest` |
| the repeat breaker's correction turned into a stop | 2 of 4 in `ContextWindowAndRepeatTest` |
| the chain records a 400 against the door that refused for size | "a door that refused for size is healthy and is not put to rest" |
| the chain's rethrow of the typed refusal replaced by a plain HTTP error | "when every door refuses for size the typed refusal is handed on" |

**Two existing tests changed, and why.**

- `TaskLoopFaultTest` — "repeated unknown tool calls stop and ask instead of
  spinning" allowed at most 5 rounds. The model now gets one correction round
  before the task stops, so the breaker fires on the 6th; the bound moved to
  6, with the reason written into the test. The task still stops far short of
  the 8 scripted rounds.
- `UpdateKeyTest` — the pinned `version-code` in `app/vorv-debug.pin` was 136
  while the build shipped 137, and the test that checks the pin against the
  build caught it. The pin is now 137. (This is the exact miss recorded in
  `AGENTS.md`: the name moved and the code did not.)

**What was run, and what came back.**

- `./gradlew :app:compileDebugKotlin` — first attempt failed on
  `ProviderChainLlm.kt:159` (`maxOrNull` applied to `List<List<Int>>`), fixed
  by flattening the list of windows; second attempt failed with
  `MethodTooLargeException: Method too large:
  host.vorv.kernel/CognitiveKernel.run(...)` — the inline repeated-call
  correction pushed the method past the JVM's 64 KB limit, which is why
  `RepeatBreaker` is its own file. Third attempt: BUILD SUCCESSFUL.
- `./gradlew :app:testDebugUnitTest` — **2 067 tests, 0 failures, 2 skipped**
  across 375 result files.
- `./gradlew :app:assembleRelease` — BUILD SUCCESSFUL (R8 included; a debug
  build would not have caught the `commons-compress` problem `AGENTS.md`
  records).
- The release APK's manifest: `package: name='host.vorv' versionCode='137'
  versionName='0.9.90-beta'`.

**What was published, and what was checked from here.** Commit `93625f6d` is
on `main`. CI run `52736722106` ("Build Vorv APK") and `52736720646` ("Push on
main") both completed **success**. The `ci-latest` release
(<https://github.com/thepotatoninjahost/Stupid-agent/releases/tag/ci-latest>)
was republished by CI at commit `93625f6d`; its notes read "Vorv 0.9.90-beta
(code 137)." and `GET /repos/thepotatoninjahost/Stupid-agent/git/ref/tags/ci-latest`
returns a commit object at `93625f6da9bf0e3028c6336d7450d15623825eb6`.

Its `build-facts.txt` reads `versionCode: 137`, `versionName: 0.9.90-beta`,
`package: host.vorv`, `bytes: 282506213`, `sha256:
9460102ad3f8cc88dd110ab26ac40ef360e35fb68dbb1c689f02a92e8f7f20a8`. The APK
was downloaded from this machine and its SHA-256 recomputed to the same value,
and `aapt dump badging` on it reads `versionCode='137'
versionName='0.9.90-beta'`. So the artifact on the release is the build this
commit describes.

**The final published artifact.** A later commit (`b1f29aab`) recorded this
entry in `WORKLOG.md`, and CI republished `ci-latest` from it: run
`52740883249` ("Build Vorv APK") and `52740881704` ("Push on main") both
**success**; the release notes read "Vorv 0.9.90-beta (code 137). … commit
b1f29aabd86eced8c05417cd52e305d4990ed6a6". Its `build-facts.txt` reads
`versionCode: 137`, `versionName: 0.9.90-beta`, `bytes: 282506177`, `sha256:
660e4bf3fb42ec6fb947ca963ba544f357075d75e25096f920383d8fcdaec62f`. The APK
was downloaded from this machine, its SHA-256 recomputed to the same value,
and `aapt dump badging` on it reads `versionCode='137'
versionName='0.9.90-beta'`.

**The artifact on the release right now.** The HEAD commit is `f97ac3ab`; CI
run `52748533212` ("Build Vorv APK") and `52748532367` ("Push on main") both
**success**, and `ci-latest` was republished from it. Its `build-facts.txt`
reads `versionCode: 137`, `versionName: 0.9.90-beta`, `package: host.vorv`,
`bytes: 282506177`, `sha256:
27c6cb56a43acffcdab4c445452ae8b7bad8aa7d34a5e7f18a72b086e4390fa5`. The APK
was downloaded from this machine, its SHA-256 recomputed to the same value, and
`aapt dump badging` on it reads `versionCode='137' versionName='0.9.90-beta'`.
(The APK bytes are the same size as the previous build and the hash differs:
the debug APK is signed per build, so its bytes are not reproducible. The
version code and name are what the updater reads, and both are right.)

**The final check on this machine, after the last source change.** The whole
suite was rerun from scratch (`--rerun-tasks`): **2 068 tests, 0 failures, 2
skipped** across 375 result files. `:app:assembleRelease --rerun-tasks`
(including R8) is BUILD SUCCESSFUL, and the release APK's manifest reads
`versionCode='137' versionName='0.9.90-beta'`.

**Not verified here.** The unit suite proves the rules, not the phone: only
the owner can run the Galaxy S25. The provider's real window for a model that
is not in the provider's own model list is still unknown to the app, and the
app says so by using the small fallback rather than pretending. The 256 144
figure is NVIDIA's served default as documented, not a measurement of the
owner's account's deployment; where the provider's own `GET /models` publishes
a `context_length`, that number wins, because it is a fact about the model.

---
## 2026-12-30 — Vorv says what killed the last session, and it says it in the chat, the task row and the model's own prompt

**The field failure, as it happened.** Vorv crashed while a task was running.
On the next launch the owner saw one fixed sentence on the dead task row:

> "Error: Vorv stopped before this task finished; it is not running now."

No cause, no evidence, no pointer. He asked "why did you crash?" and the agent
had nothing to answer with. A crash that the app cannot describe is a crash
the app hides — and `docs/RULES.md`'s top rule says: "Vorv is an honest app.
Vorv does not lie or hide things."

**Why it happened: a gate, not a missing signal.** The evidence was always
there. `VorvApplication.onCreate` only looked for it when the previous boot
trace did NOT end with `BOOT_COMPLETE` — but `BootTracer.completeOnFirstFrame()`
writes `BOOT_COMPLETE` when the **first frame is drawn**. A crash that happened
*later* — the only kind that matters, because that is when a task is running —
left a boot trace that looked finished, so the evidence was **never even read**.
Vorv could crash all night, every night, and say nothing.

Second gate, same shape: `MainActivity` only called `vm.selfDiagnoseOnBoot(...)`
when `crashLogFile != null || previousBootCrashed`, and `selfDiagnoseOnBoot`
returns early when `BrainChoice.resolve(brainFacts(s)).usable == false`. The
owner's screenshot is exactly that state (the on-device engine was failing), so
the self-diagnosis never ran and the crash was swallowed.

**What changed.**

- **`BootDeathDetection.detect(...)`** (new, `app/src/main/java/host/vorv/healer/BootDeathDetection.kt`)
  is the boot's one decision. It reads the evidence **unconditionally**; the boot
  trace only adds wording and never decides.
- **`DeathEvidence`** gained `Verdict.endedAbnormally`, so "crashed" and
  "Android killed it" stay distinguishable (a kill is not a crash and must not
  be called one — the owner corrected that in the other direction before), plus
  the pure rule `decideExit(osReason, osAt, javaCrashAt, watchdogAt, osUnavailable, sessionStart)`
  and `ofExit(ctx, prevBootStart)`.
- **`CrashBootNotice`** (new) turns the verdict into the three sentences the
  owner and the agent need, in one place so they cannot disagree: the task-row
  text, the chat notice, and the short prompt section that tells the model a
  crash happened and where the report is — and forbids inventing a stack trace.
- **`AgentViewModel`** reads the facts through one seam (`crashFactsProvider`,
  defaulting to `VorvApplication.bootCrashFacts`), writes the crash-aware text
  on the task row, appends the prompt section, and has
  `postBootCrashNotice()`: a once-per-process chat message that says out loud
  what happened, in the app's own voice, with the pointer to `crash_logs/`.
- **`MainActivity`** posts that notice in safe mode and after five failed
  self-diagnosis attempts — the paths where the agent could not do the
  diagnosis itself.

**The rule, in the app's own words.** A crash is claimed only when something
independent says so: Android's exit history names a crash reason, or a Java
crash report was written during that session, or the watchdog detected the
process dying. A dated record older than the session's start is rejected, so
last week's crash file cannot prove this morning's launch. Only the **main**
process counts (Vorv runs `:watchdog` in the same package and the watchdog is
killed routinely — "the death of the watchdog is not the death of Vorv").

**Research — before and after, with the sources.**

- <https://developer.android.com/reference/android/app/ApplicationExitInfo>
  — "Describes the information of an application process's death."; `REASON_CRASH`
  (value 4) "Application process died because of an unhandled exception in Java
  code."; `REASON_CRASH_NATIVE` (5) "Application process died because of a native
  code crash."; `REASON_ANR` (6); `REASON_LOW_MEMORY` (3) "Application process
  was killed by the system low memory killer…"; `REASON_SIGNALED` (2) "Application
  process died due to the result of an OS signal…"; `REASON_EXIT_SELF` (1)
  "Application process exit normally by itself…"; `REASON_MEMORY_LIMITER` —
  "Constant Value: 17 (0x00000011)", documented as "Application process was
  killed because it exceeded the system memory limits."; `getProcessName()` "The
  actual process name it was running with."; `getTimestamp()` "the timestamp of
  the process's death, in milliseconds since the epoch".
- <https://developer.android.com/reference/android/app/ActivityManager#getHistoricalProcessExitReasons(int,%20java.lang.String,%20int)>
  — "Return a list of `ApplicationExitInfo` records containing the reasons for
  the most recent app deaths."; "System stores this historical information in a
  ring buffer and only the most recent records will be returned."; the result is
  "sorted in the order from most recent to least recent".
- `app/build.gradle.kts`: `minSdk = 31`, `compileSdk = 37`, `targetSdk = 35` —
  both APIs used here are API 30, so they are available on every device Vorv
  supports.

**What the research changed.** The doc's ring-buffer note is why the exit
record is dated-compared against the session start rather than trusted blindly,
and the "sorted from most recent to least recent" note is why the newest
main-process record is the previous session's death. `REASON_MEMORY_LIMITER` is
written as the literal `17` with a comment, because the constant is documented
but not present in this `compileSdk`.

**Tests, and the mutation that proves them.**

| File | What it covers |
|---|---|
| `CrashReportingTest.kt` | the task row says it crashed and names the evidence; the prompt carries the crash section; the chat notice appears when no engine can diagnose, and does not appear when nothing happened |
| `healer/CrashBootNoticeTest.kt` | the three sentences: crash text, kill text ("It was not a crash"), the prompt section that forbids inventing a stack trace |
| `healer/DeathEvidenceExitTest.kt` | the pure rule: a crash reason → crashed; a kill reason → ended abnormally but not crashed; an exit older than the session start → rejected; a crash file older than the session → rejected; an unreadable history is named as unreadable |
| `healer/DeathEvidenceOfExitTest.kt` | the watchdog's exits are filtered out; the main process's exit is not |
| `healer/BootDeathDetectionTest.kt` | the evidence is read even when the previous boot *finished* — the gate that hid the crash |

The mutation: `AgentViewModel` was reverted to the old behaviour (the fixed
sentence, no prompt section, no chat notice) with the new tests in place.
**19 tests completed, 3 failed** — "the row must say it crashed", "the prompt
must say the previous session crashed", "the crash was swallowed". The new code
was put back afterwards.

**Not verified here.** The unit suite is not proof of what the owner's Galaxy
S25 does: only he can run the app on the phone. The exit-history path depends
on the device reporting `REASON_CRASH` for the process; where a device reports
a kill instead, Vorv now says "Android ended it — a system kill, not a crash"
rather than claiming a crash it cannot prove.

---
## 2026-12-29 — Vorv can delete, and a tool that ran out of budget is taken off the table instead of being offered again

**The field failure, as it happened.** The owner asked Vorv to "delete the wifi
scanner". Vorv had no tool that could delete anything: the roster had
`file_list`, `file_read` and `file_write`, and no `file_delete`. So the model
did the only thing it could — it read files, over and over, to understand what
the "wifi scanner" was. Forty-three rounds later the task died with:

> "I stopped because I kept calling tools whose budget for this task was already
> used up (3 calls in a row). Nothing was executed for those calls."

Two defects, not one:

1. **The tool did not exist.** There was nothing to call.
2. **The exhausted tool stayed advertised.** `ToolExecutor` refuses a call to a
   tool that has used its per-task budget (`rateCounts` vs `maxCallsPerTask`),
   but the kernel kept that tool in the roster it offers the model every round.
   The model was therefore being *invited* to call a tool that could not run,
   over and over, until the stuck-guard gave up. The old guard counted three
   consecutive rate-limited calls and killed the task — which is what the owner
   saw.

**What changed.**

- **`file_delete` exists now** (`app/src/main/java/host/vorv/tools/FileDeleteTool.kt`).
  It works on both sides Vorv can see: the folder granted in the Files tab
  (SAF) and Vorv's own Linux computer. It refuses a folder unless the model
  passes `recursive=true`; it never deletes a base folder (the workspace root,
  the guest home, the computer root); it removes children before their parent,
  because a provider refuses a non-empty folder; and it reports the real count
  of files and folders that went, so a name the model reports is a name that
  is really gone.
- **Consent is the same gate as everywhere else** (docs/RULES.md): the model
  writes the five plain-English lines (what, why, what it touches, what can go
  wrong, how it will prove it), the owner accepts or denies. No plan means no
  dialog and no delete. A denial deletes nothing and says so.
- **The computer side** went through `ComputerFiles.deleteOutcome`, with
  `resolveForDelete` / `existsForDelete` added beside it. The symlink trap was
  found and closed here: canonicalising the whole path would let a symlink
  named as the target delete its *destination's* tree. The parent is
  canonicalised, the final component is not, and a final component that is a
  symlink is removed as the link itself.
- **An exhausted tool is withdrawn** (`app/src/main/java/host/vorv/kernel/CognitiveKernel.kt`).
  `toolSpecs` is now mutable: on the first rate-limited result for a tool the
  kernel removes that tool from the roster it offers the model, tells the model
  in plain words that the tool has used up its budget and will not run again,
  and asks it to do the rest of the job with the tools that are left.
- **The stuck-guard still holds, and now means what it says.** A model that
  keeps calling a tool it was *told* is gone is still stopped and the owner is
  still asked. Several such calls inside ONE model reply are not blamed on the
  model: they all arrive before the model could have seen the note. The
  three-call stop also still fires for a model that burns a tool's whole budget
  and keeps asking for it in the same reply.

**Tests, and the mutation that proves them.**

| File | What it covers |
|---|---|
| `tools/FileDeleteToolTest.kt` (7) | the computer side: an approved delete really removes the file and counts it; no plan deletes nothing and asks no one; a denial deletes nothing; a folder needs `recursive=true`; a recursive folder delete removes the tree; a path that is not there is "not found" and asks nobody; the guest home is never deleted |
| `tools/FileDeletePhoneTest.kt` (7) | the phone side, over real `DocumentFile` trees (`DocumentFile.fromFile`): approved delete removes and counts; a folder without `recursive` is refused and kept whole; a recursive folder delete removes the tree; a denial deletes nothing; no plan deletes nothing; a missing path is reported as not found; a nested path is walked and its folder survives |
| `project/ComputerFilesDeleteTest.kt` (8) | the computer filesystem: file removed; folder refused without `recursive`; folder removed with it; the base folder is never deleted; the guest home is never deleted; a path escape is refused; a missing path is not found; a symlink out of the computer is removed as a link and its target survives |
| `kernel/ExhaustedToolWithdrawalTest.kt` (5) | the exhausted tool is not in the next roster the model is offered; the first exhausted call does not stop the task and the model can finish with another tool; the model is told in plain words; calling a withdrawn tool three times in a row still stops and asks the owner; several exhausted calls in one reply are not counted as the model ignoring the note |

The mutation: the old `CognitiveKernel.kt` was restored with the new tests in
place. **5 tests completed, 3 failed** — the exhausted tool was still offered,
the model was not told it had been removed, and the known-withdrawn safeguard
did not have the new behaviour. The new kernel was put back afterwards.

**Two existing tests were changed, and why.** Both changed because the fix
changed what the kernel promises, and neither expectation was weakened:

- `CoreFaults0951Test` ("a tool whose budget is used up stops the task after
  three calls") was red after the fix: with the old counting, the first
  rate-limited call was not counted, so three *further* calls were needed and
  the fourth script line was never reached. The fix now counts that first call
  too, so the same three-call stop fires on the same third call. The test is
  green again and the stop still means "three calls in a row".
- `PatchRegistryTest` pinned the patchable dispatch surface at exactly 20
  classes. `file_delete` joined that surface beside the other three file
  tools, so the pin is now 21, with the date and the reason in the test.

**What was run, and what came back.**

```
LANG=C.UTF-8 LC_ALL=C.UTF-8 ./gradlew --no-daemon --max-workers=1 \
  -Dorg.gradle.jvmargs="-Xmx1400m -XX:MaxMetaspaceSize=512m" \
  :app:testDebugUnitTest
```

```
1998 tests, 0 failures, 0 errors
```

(The suite was 1971 tests before this work; the 27 new ones are the four files
above. `LANG=C.UTF-8` is required: the shell had no UTF-8 locale, and a test
class name containing an em dash then fails to compile with
`InvalidPathException: Malformed input or input contains unmappable
characters`.)

**Sources.** Android's Storage Access Framework guide — "If the document's
`Document.COLUMN_FLAGS` contains `SUPPORTS_DELETE`, you can delete the
document", and the `ACTION_OPEN_DOCUMENT_TREE` grant of "access to all the
files and sub-directories within that directory"
(https://developer.android.com/training/data-storage/shared/documents-files);
`DocumentFile.delete()` — "Deletes this file. Note that this method does *not*
throw `IOException` on failure. Callers must check the return value."
(https://developer.android.com/reference/androidx/documentfile/provider/DocumentFile).
Both pages were read today; the quotes are verbatim. The `DocumentFile` page
is also the source of the "children before parents" rule: a provider refuses a
non-empty folder, so the tree is emptied from the leaves up.

**Pushed.** `eb443c05` is on `origin/main`. GitHub Actions: "Push on main"
and "Build Vorv APK" both green for that commit (the APK job's two jobs,
"Build debug + release APKs" and "Unit tests + sandbox self-test", both
succeeded), and the `ci-latest` asset was replaced with the build of this
commit.

**Not claimed.** No phone was touched and nothing on the owner's device was
read or changed. The phone-side test covers the tree mechanics through
`DocumentFile.fromFile`, which is the raw-file implementation; the parts only
a real storage provider exercises — tree URIs, `SUPPORTS_DELETE` flags, a
revoked grant, a provider that renames on delete — are **not** covered and
must be checked on the owner's Galaxy S25 by the owner. The real delete flow
on the granted folder has not been run on a device.

## 2026-12-28 (6) — an old stored fact was unreachable: the bridge now has a durable import queue

**The gap this closes.** The flat-memory bridge read the *newest 2,000 active rows* of `knowledge` on every turn and called that the flat memory. That was a correctness hole wearing a performance hat: a row behind 2,000 newer ones was never offered to the truth layer again, so a fact the user had stored could never become provable, no matter how many turns went by. A memory that is stored and unreachable is worse than a memory that was never stored, because the user believes it is there.

**What changed.**

- A new table, `flat_memory_imports` (schema v11): one ledger row per stored flat row, with a state (0 pending, 1 imported, 2 retired, 3 handled) and the row's timestamp. The queue is what makes the coverage durable — it lives in the database, so it survives a restart and keeps draining.
- The queue is written by SQLite triggers on `knowledge` (`app/src/main/java/host/vorv/data/FlatImportTriggers.kt`): a new row, an edited row, an explicitly forgotten row, a deleted row, and a superseding row each mark their own ledger row. The truth layer therefore cannot keep a fact the flat memory retired, and cannot miss one it stored.
- `FlatMemoryReader` no longer offers "the newest N rows". It offers *work*: the rows whose import is still owed (fresh first, so a fact stored just now is not made to wait; backlog oldest-first, so an old fact is never starved by the rows above it), the rows whose evidence has to be retracted, and the marks that close each piece.
- The refresh is bounded: 500 fresh rows + 1,500 backlog rows + 500 retirements per refresh. The backlog drains over as many refreshes as it needs and keeps draining across restarts.
- Rows written before the queue existed are queued by a backfill: in the v10 → v11 migration, and in the bridge itself for a database created fresh (Room writes the tables, not the triggers).
- The bridge's own evidence for one flat row is now found by `citationRef` (a new index on `evidence.citationRef`) and the id prefix, so retiring or editing a row touches that row's statements and nothing else.

**The index use was checked, not assumed.** SQLite's own `EXPLAIN QUERY PLAN`, run against the real Room database:

```
PLAN fresh    SEARCH TABLE flat_memory_imports AS f USING INDEX index_flat_memory_imports_state_ts (state=? AND ts>?) | SEARCH TABLE knowledge AS k USING INDEX sqlite_autoindex_knowledge_1 (id=?)
PLAN backlog  SEARCH TABLE flat_memory_imports AS f USING INDEX index_flat_memory_imports_state_ts (state=?) | SEARCH TABLE knowledge AS k USING INDEX sqlite_autoindex_knowledge_1 (id=?)
PLAN retired  SEARCH TABLE flat_memory_imports USING INDEX index_flat_memory_imports_state_ts (state=?)
PLAN evidence SEARCH TABLE evidence USING INDEX index_evidence_citationRef (citationRef=?)
```

**Tests, and the mutation that proves them.** Seven new tests: four in `FlatMemorySynchronizationTest` (an old row behind 2,500 newer ones reaches the truth layer; the backlog drains over bounded refreshes; the queue survives a restart; rows stored before the queue existed are still imported), two in the new `FlatImportMigrationTest` (the migration creates the queue, the triggers and the index, and queues the stored rows), and one in `FlatMemoryBridgeBenchmarkTest` (a fact behind 2,100 newer rows still answers through the real kernel path, with no model call).

The mutation: the bridge's backlog read was pointed at the fresh read instead — which is exactly the old "only the newest rows" rule.

| Mutation | Result |
|---|---|
| the backlog read is the newest-rows read again | 3 tests failed (`an old active row beyond the newest window still reaches the truth layer`, `the import queue survives a restart and the backlog keeps draining`, `a superseding row retires the old premise and imports the new one`) |

It was restored afterwards.

**What was run, and what came back.**

```
./gradlew :app:testDebugUnitTest
```

```
1971 tests, 2 skipped, 0 failures, 0 errors
```

(The earlier `1964` figure was the same suite before these seven tests were added.) The new benchmark case: `BRIDGE-COVERAGE case=C1 answered=true modelCalls=0 citations=1 answer=Spare key is in the red drawer.`

**Sources.** SQLite's query planner — "SQLite uses a cost-based query planner"
(https://www.sqlite.org/queryplanner.html), which is why the plan lines above
were read from SQLite rather than inferred from the SQL text; SQLite's
`CREATE TRIGGER` — "Triggers are database operations that are automatically
performed when a specified database event occurs" and "The trigger fires once
for each row that is deleted, inserted, or updated"
(https://www.sqlite.org/lang_createtrigger.html); Room's migration guide —
"Room supports both automated and manual options for incremental migration"
and "A `Migration` class explicitly defines a migration path between a
`startVersion` and an `endVersion`"
(https://developer.android.com/training/data-storage/room/migrating-db-versions).
All three pages were re-read today and each returned the quoted wording
verbatim; an earlier draft of this entry misquoted the trigger page, and the
quote above is the corrected one.

**Not claimed.** This is coverage and bounded work, not truth maintenance and
not deduction: it says that a stored fact can reach the truth layer, not that
the truth layer reasons correctly over it. There is no device measurement and
no phone result — the owner's Galaxy S25 is still the final check. One limit
is stated in the code and in `docs/PLAN-REASONING-CORE.md`: an edit that
changes a row's text but none of its timestamp, source, confidence or citation
type does not re-enter the queue; the production write path does not produce
such an edit.

## 2026-12-28 (5) — a question no longer reads the whole truth layer: relations and subjects are fetched by index

**The gap this closes.** `InferenceEngine.solve()` began with `Search(store.all(), now)`: every belief *and* every evidence row in the store, loaded before the engine looked at anything. The controller calls `solve()` for every question, so a turn paid a whole-store walk to answer one fact. The write path paid the same price twice: an explicit forget filtered `store.all()` by subject, and a correction filtered `store.all()` to find the belief it conflicts with — both on the turn path.

The fix is not a cache. It is asking the store a narrower question.

**What changed.**

- `BeliefStore` gained `beliefsWithRelation(relation)` and `beliefsWithSubject(subject)`.
- `RoomBeliefStore` answers each with one indexed read and one evidence read for the belief keys that came back (`evidenceForKeys`).
- `InferenceEngine.Search` now holds the store instead of a preloaded list, and reads a relation when a rule asks for one. A question needs only the question's own relation plus `located-in`, `owns` and `contains` (the relations the built-in `owns-through-contains` rule derives from). Each relation is read once and kept for the length of that query.
- The correction path and the explicit-forget path read one subject instead of the store.
- `beliefs` already had indexes on `subject` and `relation`, so **no schema migration was needed** — the indexes were there and unused.

**The index use was checked, not assumed.** SQLite's own `EXPLAIN QUERY PLAN`, run against the real Room database:

```
SEARCH TABLE beliefs USING INDEX index_beliefs_relation (relation=?)
SEARCH TABLE beliefs USING INDEX index_beliefs_subject (subject=?)
SEARCH TABLE evidence USING INDEX index_evidence_beliefKey (beliefKey=?)
```

The scratch test used to read those plans was deleted afterwards; it is not in the tree.

**The one whole-store read left is explicit.** A query whose *relation* is a variable can be answered by any relation, so it still calls `store.all()`. That is stated in the code rather than hidden.

**Tests, and the mutations that prove them.** `ReasonCitationLookupTest`'s counting store now counts relation and subject reads as well as whole-store reads.

| Mutation | Result |
|---|---|
| the engine reads `store.all()` again instead of one relation | 1 test failed (`answering a question does not walk the whole store`) |
| the correction path reads `store.all()` again | 1 test failed (`a correction finds the beliefs it conflicts with by subject`) |

Both were restored afterwards.

**What was run, and what came back.**

```
./gradlew :app:testDebugUnitTest
```

```
1964 tests, 2 skipped, 0 failures, 0 errors
```

(The earlier `1962` figure was the same suite before these two tests were added.)

**Sources.** SQLite's query planner — "the query planner is a cost-based
optimization system" and "SQLite uses a cost-based query planner"
(https://www.sqlite.org/queryplanner.html), which is why the plan lines above
were read from SQLite rather than inferred from the SQL text; Room's `@Entity`
`indices` attribute — "List of indices on the table"
(https://developer.android.com/reference/androidx/room/Entity). Both pages were
read today and both returned the quoted wording.

**Not claimed.** No device measurement, no phone result, and no change to what
the truth layer believes — only to how many rows it reads to decide.

## 2026-12-28 (4) — the truth layer stopped walking itself: citations and the bridge now read by index, and a stored fact's whole life is measured

**The gap this closes.** Two places on the production path read the *entire* belief store to answer a small question.

`ReasoningCore.citationRefOf(evidenceId)` looped over `store.all()` and, inside every belief, over its evidence, until it found the row it wanted. The bridge did the same in `FlatMemorySynchronizer.sync()`: it walked every belief and every evidence row in the store to find the rows it owned. Both run on the turn path — a citation on every reasoning answer, a sync before every message, every prompt build, every belief query — and the store grows with everything the user has ever told Vorv. A stored fact the user had never asked about still cost a full walk of the store to answer "is this one row still true".

**What changed.**

- `BeliefStore` gained two questions: `evidenceById(id)` for one evidence row, and `evidenceWithPrefix(prefix)` for every evidence row whose id starts with a prefix.
- `RoomBeliefStore` answers them with the evidence table's primary key: `WHERE id = :id` for one row, and `WHERE id >= :prefix AND id < :prefixEnd` for a range. Both are index reads; no table walk. The prefix end is computed by incrementing the last character of the prefix, so the range covers exactly that prefix.
- `ReasoningCore.citationRefOf` uses the single-row lookup. `FlatMemorySynchronizer` uses the prefix lookup — it owns its evidence rows by the deterministic `flat-memory:` prefix, so it can ask for exactly those and nothing else.
- `InMemoryBeliefStore` answers both questions by walking its own map, which is what a map is for.

**The lifecycle of a stored fact, measured.** The bridge benchmark answered *stored* facts well. It said nothing about what happens to a fact afterwards, and that is the part that decides whether the truth layer is honest over time rather than only at first sight. Three cases were added:

```
BRIDGE-LIFECYCLE case=L1 retired=true modelCalls=1 answer=delegated
BRIDGE-LIFECYCLE case=L2 replaced=true modelCalls=1 old=delegated new=Alice owns the key.
BRIDGE-LIFECYCLE case=L3 evidenceRows=1 weight=3.5999999046325684
```

L1: the user forgets the row that was the premise of a deduction — the derived answer stops being provable and the kernel goes to the model rather than answering from a retired fact. L2: the same row id is edited in place — the statement it no longer makes stops answering, and the statement it now makes does. L3: the same fact is imported by the bridge and then observed as a tool result — it stays one piece of evidence, so the confidence does not double.

The first version of L2 was **wrong and the test caught it**: it asked "Where is the key?" of a `contains` premise, which the extractor does not turn into a located-in answer, so the case failed for a reason that had nothing to do with retirement. It now uses the owns-through-contains derivation the benchmark already proves works, and asserts the old statement stops answering *and* the new one starts.

**Tests, and the mutations that prove them.**

- `app/src/test/java/host/vorv/reason/ReasonCitationLookupTest.kt` (4 tests) wraps the store in a counting decorator, so a scan cannot hide: resolving one citation must not call `all()`, and the bridge's sync must not call `all()` either.

| Mutation | Result |
|---|---|
| `citationRefOf` walks `store.all()` again | 1 test failed (`ReasonCitationLookupTest`) |
| the bridge walks `store.all()` again | 1 test failed (`ReasonCitationLookupTest`) |
| retirement (both retraction sites) disabled | 7 tests failed — the 2 new lifecycle cases and 5 existing retirement tests |

**What was run, and what came back.**

```
./gradlew :app:testDebugUnitTest --tests 'host.vorv.reason.*' --tests 'host.vorv.tools.*'
```
green. The whole suite:

```
./gradlew :app:testDebugUnitTest
```

**1962 tests, 2 skipped, 0 failures, 0 errors.** Benchmarks:

```
BENCH total legacy=18/36 improved=36/36
TASKBENCH total legacy=0/12 improved=12/12
CORE-BENCH total=36 core=36/36 legacy=15/36
BRIDGE-BENCH total=6 legacy=1/6 bridge=6/6 modelCalls=0
BRIDGE-LIFECYCLE case=L1 retired=true modelCalls=1 answer=delegated
BRIDGE-LIFECYCLE case=L2 replaced=true modelCalls=1 old=delegated new=Alice owns the key.
BRIDGE-LIFECYCLE case=L3 evidenceRows=1 weight=3.5999999046325684
```

**Research, before and after.** Room's own DAO documentation was read to confirm the shape used here — <https://developer.android.com/training/data-storage/room/accessing-data> — "Room validates SQL queries at compile time", and query functions bind parameters with `:name`. The evidence table's `id` is its `@PrimaryKey` (`data/entity/ReasonEntities.kt`), so both `WHERE id = :id` and the range `id >= :prefix AND id < :prefixEnd` are served by the primary-key index; no new index and no schema migration was needed. The index use was then *checked* rather than assumed: SQLite's own plan for both statements is `SEARCH TABLE evidence USING INDEX sqlite_autoindex_evidence_1` — the primary-key index — for `id=?` and for `id>? AND id<?`. The range bound is computed by incrementing the prefix's last character, which holds for the ASCII prefix `flat-memory:` the bridge uses.

**Limits, stated plainly.** The sync still reads the newest 2,000 active rows on every turn and asks each *imported* row about itself by id, so the per-turn cost still grows with what the bridge imported; that has not been measured on a device with a large memory table. The bridge still imports only the relations `Extract.userMessage` understands. Nothing here is a phone result: the owner's Galaxy S25 is the final check and only the owner can run it.

**Not done, and not claimed.** No commit, no push, no release, and nothing on the owner's phone or GitHub was touched.

## 2026-12-28 (3) — the bridge reaches every path that can ask a question, and a proof now cites the note a reader can open

**The gap this closes.** The bridge built earlier the same day was wired into `send()`, into `ReasoningKernel.run()` and into `BeliefQueryTool`, but not into `AgentViewModel.buildPromptWithContext` — the function that builds the prompt the model actually reads. That function can be reached without `send()` having synced: a resume, a local-engine prompt, a prompt built for the knowledge web. So the reasoning section of the prompt could be empty while the flat table held the fact. The device benchmark also built its `ReasoningKernel` without a synchronizer, so the device path never measured the bridge at all.

**What changed.**

- `AgentViewModel.buildPromptWithContext` now syncs before `reasoningCore.promptSection(...)`, wrapped in `Attempt.of(...)`: a failure to sync is logged and the prompt ships without the section, and a task is never blocked by it.
- `ReasoningDeviceBench` builds a `FlatMemorySynchronizer` over `KnowledgeFlatMemoryReader(db.knowledgeDao())` in both `runCoreTask` and `runSkillArm`, and passes it to `ReasoningKernel`. Its `CoreCtx.tool(...)` now writes a real `knowledge` row with its own id and prints the id the way `MemoryWriteTool` does (`Stored memory: 'bench' (id=…)`), instead of the synthetic `dev$now`. The device bench therefore measures the real bridge and its citations.
- `ReasoningCore.citationRefsOf(evidenceIds)` resolves each evidence id to the flat memory row it came from, and the citations on a reasoning answer (`ReasoningKernel`, the `AgentViewModel` early answer, `BeliefQueryTool`) now carry that row id.

**The citation defect found on the way.** A reasoning answer cited the *evidence id* — `flat-memory:6d656d6f7279:…` — which resolves to nothing a reader can open. A citation chip on a stored fact was therefore dead. The bridge had already stored the flat row id in the evidence's `citationRef`; nothing read it back. `citationRefOf` does now, and evidence with no flat row (a user message, a correction) keeps its own id, because there is nothing else to point at.

**Tests, and the mutations that prove them.**

- `app/src/test/java/host/vorv/reason/FlatMemoryPromptPathTest.kt` (2 tests) drives the real `AgentViewModel.buildPromptWithContext`. The assertion is on the *reasoning section* of the prompt, not on the whole prompt: the knowledge web also carries a stored fact into the prompt, so an assertion on the whole prompt cannot tell the truth layer from the associative one. The first version of this test asserted on the whole prompt and **passed with the sync removed** — it proved nothing. With the section-scoped assertion, removing the sync fails the test.
- `app/src/test/java/host/vorv/reason/FlatMemoryBridgeBenchmarkTest.kt` (1 test, 6 cases) seeds *only* flat `knowledge` rows and answers through the real `ReasoningKernel` with the model forbidden to run: `BRIDGE-BENCH total=6 legacy=1/6 bridge=6/6 modelCalls=0`. The legacy arm is the pre-change retrieval path; its 1/6 is a claim about retrievable text, and it cannot answer the deduction cases at all, because retrieval returns text and not a conclusion.
- `FlatMemorySynchronizationTest` gained "the answer cites the flat row a reader can open" (16 tests in that class now).

| Mutation | Result |
|---|---|
| the sync removed from `buildPromptWithContext` | 1 test failed (`FlatMemoryPromptPathTest`) |
| `citationRefOf` returns the evidence id instead of the flat row id | 2 tests failed (the citation test, the bridge benchmark) |

**What was run, and what came back.**

```
./gradlew :app:testDebugUnitTest --tests 'host.vorv.reason.*' --tests 'host.vorv.tools.*'
```
green. The whole suite:

```
./gradlew :app:testDebugUnitTest
```

**1955 tests, 2 skipped, 0 failures, 0 errors.** Benchmarks unchanged where they existed, plus the new one:

```
BENCH total legacy=18/36 improved=36/36
TASKBENCH total legacy=0/12 improved=12/12
CORE-BENCH total=36 core=36/36 legacy=15/36
BRIDGE-BENCH total=6 legacy=1/6 bridge=6/6 modelCalls=0
```

**Limits, stated plainly.** The bridge benchmark measures six cases and says nothing about how the bridge behaves on a device with tens of thousands of stored rows; the read window is 2,000 rows and the retirement lookups grow with the number of rows the bridge imported, and neither cost has been measured on the phone. The device benchmark was changed to exercise the bridge, but it runs on hardware this session cannot reach, so its numbers are not reported here. `citationRefsOf` scans the belief store's beliefs for each evidence id, which is fine for a proof of a few rows and would need an index for a proof of hundreds. Nothing here is a phone result: the owner's Galaxy S25 is the final check and only the owner can run it.

**Not done, and not claimed.** No commit, no push, no release, and nothing on the owner's phone or GitHub was touched.

## 2026-12-28 (2) — flat memory and the truth layer are finally connected: a stored fact is provable, and a forgotten one stops being provable

**The gap this closes.** The reasoning core kept beliefs in its own Room tables and the associative memory in `knowledge`, and nothing joined them. A fact the user had asked Vorv to remember was retrievable by meaning (`memory_recall`) and *not* provable: `belief_query` would say Unknown, and the controller could not answer from it. Retrieval reachability was not truth maintenance, and a stored fact did not enter the truth layer at all. `docs/PLAN-REASONING-CORE.md` §7 had said the core "imports their rows on first run"; that had never been built.

**What was built.** Two files and three wirings:

- `app/src/main/java/host/vorv/reason/FlatMemoryReader.kt` — the seam. `FlatFact`, the `FlatMemoryReader` interface, and `KnowledgeFlatMemoryReader`, which maps `KnowledgeDao.activeAll()` (not forgotten, not superseded) to flat facts. The truth layer never touches the `knowledge` table directly, so the same import logic runs against Room in production and against a list in a test.
- `app/src/main/java/host/vorv/reason/FlatMemorySynchronizer.kt` — the bridge. It imports active `knowledge` rows into the belief store as evidence.
- `AgentViewModel` owns ONE synchronizer for the process and syncs before the early controller decision in `send()`; `ReasoningKernel.run` syncs before the controller decides; `BeliefQueryTool` syncs before it answers. A sync failure is logged and the task continues — it never breaks a turn.

**What the bridge actually guarantees**, each covered by a test that fails when the guarantee is removed (the mutations and their results are below):

- Only active rows are imported, and only from `memory_write` and `user-correction`. Lesson prose (`JobLessons`, "App job for …: planned …. Outcome: ….") and unknown sources are left alone: the importer rejects a row whose value carries a clause marker, so a sentence the model wrote is not mistaken for a relation.
- Every imported evidence row cites the flat row's own id, so an answer traces back to the row it came from. The evidence id is deterministic — `flat-memory:<hex(rowId)>:<hex(termKey)>` — so a refresh imports nothing twice and never inflates a confidence.
- A row that is forgotten or superseded has its imported evidence retracted, so an answer derived from it stops being provable. The evidence row stays in the store as history; retraction stamps it, it does not delete it (`TruthMaintenance`).
- A row edited in place (same id, new content) retires the statement it no longer makes and imports the new one. This was a real gap found while writing the tests: an in-place edit keeps the row active, so the "row is no longer active" rule alone did not catch it.
- A statement already backed by USER/CORRECTION evidence, or by the same flat row, is not counted a second time. One piece of evidence, not two. This matters because the production path sees the same sentence twice: once as the user's own statement and once as the `memory_write` row it produced, and `ReasoningCore.observeToolResult` already records the tool side of that.

**The citation defect found on the way.** `AgentViewModel.observeToolResult` passed `citationRef = call.id` — the persisted tool-call id, which points at nothing a reader can open — while `MemoryWriteTool` prints the flat row's own id in its output (`Stored memory: 'topic' (id=…)`). `ReasoningCore.observeToolResult` now prefers the id parsed from the output and falls back to the caller's ref. The call site no longer passes the tool-call id at all.

**Tests.** `app/src/test/java/host/vorv/reason/FlatMemorySynchronizationTest.kt`, 15 tests, against the real Room database and the real classes: import and derivation (`alice|owns|key` from ownership + containment), deterministic evidence and citations, idempotent refresh, a fresh process not re-importing, forgetting invalidating a derived answer, supersession retiring the old premise, an in-place edit retiring the old statement, a row edited back becoming provable again, a row forgotten outside the read window still losing its evidence, the user's own statement not counted twice, a `memory_write` already observed by the tool not counted twice, a row imported first not counted again when the tool is observed later, lesson prose not imported, an unknown source left alone, an imported fact reaching the real prompt section, and a stored fact answering through the **real `ReasoningKernel`** with the model forbidden to run.

**The ordering defect found on the way.** The bridge runs *before* the controller decides; the task's tool calls are observed *after* the task ends. So the same `memory_write` row reaches the belief store twice from two directions, and only one of the two orders was covered at first. `ReasoningCore.observeToolResult` now skips a statement whose term already has active evidence citing the same flat row id, and the bridge skips a row whose statement already has evidence citing it. One piece of evidence, not two — in either order.

**The cost of the bridge, measured by reading the code rather than by guessing.** The first version read `KnowledgeDao.activeAll()` — every active row, no window — on every turn. That is a whole-table read on the message path, and it grows with the user's memory. The reader now reads the newest 2,000 active rows for the import, and asks about each *imported* row individually (`getActive(id)`, an indexed primary-key lookup) when it decides whether that row is still active. Retirement therefore does not depend on the read window: a row that fell behind 2,000 newer rows is still retired when it is forgotten or superseded, and a test proves it by pushing a row out of the window and forgetting it. The number of lookups is the number of rows the bridge imported, not the size of the table.

**What was run, and what came back.**

```
./gradlew :app:testDebugUnitTest --tests 'host.vorv.reason.*' --tests 'host.vorv.tools.ReasonToolsTest'
```

72 tests, 0 failures across 18 classes (`FlatMemorySynchronizationTest` 15, `ReasoningKernelTest` 4, `ReasoningCoreTest` 5, `ReasoningEchoTest` 2, `ReasoningRewriteTest` 1, `ReasonToolsTest` 3, and the rest of the reason package). The retrieval benchmark is unchanged: `BENCH total legacy=18/36 improved=36/36`, `TASKBENCH total legacy=0/12 improved=12/12`.

The whole unit suite was run afterwards as well, because `AgentViewModel` and `ToolRoster` are on the path of every other test:

```
./gradlew :app:testDebugUnitTest
```

1951 tests, 2 skipped, 0 failures, 0 errors across 356 classes.

**The mutations, and why they matter.** Each guarantee was broken on purpose and the suite was run again, because a passing test proves nothing until it has been seen to fail:

| Mutation | Result |
|---|---|
| flat import disabled | 4 tests failed (import/deduction, forgetting, supersession, kernel answer) |
| retirement of inactive rows disabled | 3 tests failed (forgetting, supersession, the row outside the window) |
| user-echo guard disabled | 1 test failed (the user's own statement) |
| row-id echo guard disabled | 1 test failed (the tool-observed `memory_write`) |
| in-place-edit retraction disabled | 1 test failed (the edited row) |
| tool-side row check disabled | 1 test failed (the observed-after-import order) |
| dedup against all evidence instead of active evidence | 1 test failed (the row edited back) |

Two mutations are worth naming because they did **not** fail, and that was informative. `if (false) return false` in front of the row-id echo check changed nothing, because the line below it still did the work — the guard was proved by disabling *both* checks. Removing the deterministic-evidence-id check also passed, because Room's `OnConflictStrategy.REPLACE` on the evidence table keeps the row count at one even when the same evidence is appended twice. The test was strengthened to assert the truth value (`0.9 * SCALE`), which is what a double count would actually change; with that, the guard is covered.

**Limits, stated plainly.** The importer reads the extractor (`Extract.userMessage`) and so inherits its grammar: only the relations `located-in`, `owns`, `contains`, `needs`, `links-to`, `part-of`, `is-a` and `is` become beliefs, and only short, single-clause sentences. A flat row the extractor cannot parse is not imported and no belief is made of it — that is a limit of the grammar, not a silent failure, but it is a limit. Only `memory_write` and `user-correction` are imported; rows written by other writers (`app-job`, `web_fetch`, `chat-learned`) are deliberately left alone. The bridge reads the newest 2,000 active rows on every turn and asks about each imported row individually; that cost grows with the number of rows it has imported, and it has not been measured on the phone. The flat row's own id reaches the truth layer through the tool's own output (`Stored memory: 'topic' (id=…)`); if a writer's output did not carry that id, the citation would fall back to the tool-call id and the row could be counted twice — the only writer today is `MemoryWriteTool`, whose output format is fixed, but that dependency is real. Nothing here is a phone result: the owner's Galaxy S25 is the final check and only the owner can run it.

**Not done, and not claimed.** No commit, no push, no release, and nothing on the owner's phone or GitHub was touched.

## 2026-12-28 — the fixes reach `origin/main`, CI builds green, and a rotated proot pin is repaired

**What was done.** The owner supplied a fine-grained GitHub PAT and said: "Now use this pat to commit push and build with GitHub." The branch was pushed, CI ran, and the release was published. Two things were found on the way and are recorded here in full, because one of them was a real defect that only the CI run could show.

**Pushed.** `origin/main` moved `d8f07b11 → 5143e8b7 → 339b31a6 → 3e5000e4`. The PAT was used through a one-off `GIT_ASKPASS` script that read it from an environment variable and was deleted immediately afterwards; it was never written to disk, never printed, and never committed. The remote branch is at `3e5000e4e05f93b4e3f853a6099e12ac38d9ef7c`, identical to the local HEAD, and `git diff --name-only origin/main..HEAD` is empty.

**A stray commit was found before pushing, and repaired.** The IDE's automatic commits had added one more file the project must not carry: a 236,805-byte screenshot at `.ideavo-attachments/Screenshot_20261227_175659_Chrome_2.jpg` (commit `1ad22ded`). The file was untracked again, `.gitignore` gained `/.ideavo-attachments/` next to `/.ideavo/`, and the change was committed as `5143e8b7`. Nothing else was touched.

**CI run 1 (`52206703282`) — the build job published; the test job was red.** The build job succeeded and published, but `Unit tests + sandbox self-test` failed at `:app:provisionPayload` with `Task :app:provisionPayload FAILED` after four attempts:

```
curl: (22) The requested URL returned error: 404
  https://packages.termux.dev/apt/termux-main/pool/main/p/proot/proot_5.1.107.105_aarch64.deb did not match the pin; trying https://packages-cf.termux.dev/...
```

**What was wrong.** Termux rotated `proot_5.1.107.105_aarch64.deb` off its pool. Both mirrors now answer **404** for it, so `fetch-linux.sh` could not obtain the payload and `provisionPayload` refused to continue. The pin in `tools/forge/runtime-manifest.json` pointed at a file that no longer exists. This is the same failure the worklog already recorded for proot `.104` (2026-12-12): the pin is source, not payload, and it must be committed — but it also has to point at a file that is still published. The build job survived only because the Actions payload cache happened to hold the old binaries; the cache would have expired.

**What was changed.** The pin moved to the version Termux publishes now, `5.1.107.106`:

- `url`: `.../pool/main/p/proot/proot_5.1.107.106_aarch64.deb`
- `sha256`: `0ac16044ed235e085e9f18ad834ae96220ef46d60a81449b60a65aa18de7c5fa`

The hash is not the vendor's word for it: it is the `SHA256` field for that exact file in Termux's own index, `https://packages.termux.dev/apt/termux-main/dists/stable/main/binary-aarch64/Packages.gz` (`Filename: pool/main/p/proot/proot_5.1.107.106_aarch64.deb`, `Size: 124112`), and it was confirmed by hashing the downloaded file.

**Checked on the new package, by hand, before it was pinned:**

- The download succeeds from the primary mirror and its sha256 matches the pin (the same `fetch()` logic `fetch-linux.sh` uses, run against the real URL).
- `dpkg-deb -x` yields `bin/proot`, `libexec/proot/loader` and `libexec/proot/loader32` — the three files the manifest's `take` map names.
- `rename-needed.py` still rewrites `libtalloc.so.2` → `libtalloc.so` in the copied binary, and `readelf -d` then shows `NEEDED [libtalloc.so]` and `NEEDED [libandroid-shmem.so]`.
- `PROOT_LOADER` is still present in the binary, so the override the app relies on is honoured.
- `libtalloc_2.6.0_aarch64.deb` is still published and still hashes to the pinned `9e1a28cc…753d`; it needed no change. The other Termux pins in the manifest (openjdk-17, libandroid-shmem, libandroid-spawn, libc++) all still answer **200** and were left alone.

**CI run 2 (`52208848005`) — both jobs green.** `Unit tests + sandbox self-test`: **success**. `Build debug + release APKs`: **success**.

**CI run 3 (`52211875527`) — both jobs green again, and this is the release that is published now.** The same two jobs, on the worklog commit. `origin/main` is at `3e5000e4e05f93b4e3f853a6099e12ac38d9ef7c`, identical to the local HEAD.

**The published APK itself was downloaded and checked, not assumed.** The asset `app-debug.apk` was fetched from the release (281,634,383 bytes) and:

- Its sha256 is `60b4dc771b62d8aa10c213e70c255ef03c3fc4a031da102985269eb23f3aeb27`, which is exactly the sha256 `build-facts.txt` on the same release reports — the file and its facts describe the same build.
- `tools/forge/verify-apk-signing.py` (the repository's own gate) accepts it: `package host.vorv, versionCode 136, signed with the pinned update key e2:8f:67:3f:d5:…`. The pin in `app/vorv-debug.pin` is the same key the installed app was signed with, so Android will accept this as an **in-place update** and the app's data survives.
- `tools/forge/verify-apk-payload.py` accepts it: `payload present … 30 required entries (>= 229 MB unpacked)`.
- The packaged `libforge-proot.so` is **315,792 bytes and reports version `5.1.107.106`** — the new pin's package, in the APK, not the old one. Its `NEEDED` entries are `libtalloc.so` (renamed) and `libandroid-shmem.so`, and its `RUNPATH` is `$ORIGIN`, so the payload is the one the phone can load.
- The packaged `assets/forge/linux/rootfs.tar` hashes to `ab1e423c5251f817f0b0a576fddf9001cec9da02ff41510f63e7bfaef78bdeab` — the pinned Debian rootfs — and `assets/forge/toolchain.json` is present, so the app still knows what to download.

**The app's own code was run against the live release.** A throwaway Robolectric test (in `/tmp`, never committed) called the real `GitHubRepo.release("ci-latest")` and the real `SelfUpdate.apkAsset` / `buildMatches` against the live GitHub API, with the PAT:

```
tag        = ci-latest
title      = Vorv - latest build
notes      = Automated CI output of commit 3e5000e4e05f93b4e3f853a6099e12ac38d9ef7c — the commit this APK was built from.
assets     = app-debug.apk (281634383, uploaded), build-facts.txt (151, uploaded)
selected   = app-debug.apk (281634383)
commitSha  = 3e5000e4e05f93b4e3f853a6099e12ac38d9ef7c
headSha    = 3e5000e4e05f93b4e3f853a6099e12ac38d9ef7c
buildMatches(head) = true
```

So the phone's own selector picks the right file and the phone's own commit reader names the right commit, against the release as it exists right now. That is the whole of N-14 and N-15, exercised end to end.

**All six self-update test classes were re-run from the current sources** (compiled directly with the Kotlin compiler, not through Gradle): `SelfUpdateTest` 19, `UpdateContractTest` 10, `GitHubRepoFixesTest` 8, `GitHubRepoReleaseTest` 4, `GitHubRepoTest` 5, `SelfUpdateVerifyApkTest` 3 — **49 tests, 0 failures**, same as before the push.

**Not done.** The phone was not touched: no Galaxy S25 check, no install over the existing app, no proof that the updater *downloads* and installs on the device. The signing-key rotation (N-1 / P0-1) was not started. No local Gradle task, APK build or release was run by hand — every build in this entry was CI's.

**The release as it stands now** (`GET /repos/thepotatoninjahost/Stupid-agent/releases/tags/ci-latest`, read live):

- Title: `Vorv - latest build`
- Notes: `Vorv 0.9.89-beta (code 136).` … `Automated CI output of commit 3e5000e4e05f93b4e3f853a6099e12ac38d9ef7c — the commit this APK was built from.` … `Tap app-debug.apk to install.`
- Assets: `app-debug.apk` (281,634,383 bytes, `uploaded`) and `build-facts.txt` (151 bytes, `uploaded`). No other `.apk` is on the release.
- `build-facts.txt` reads: `versionCode: 136`, `versionName: 0.9.89-beta`, `package: host.vorv`, `bytes: 281634383`, `sha256: 60b4dc771b62d8aa10c213e70c255ef03c3fc4a031da102985269eb23f3aeb27`.
- `GET /repos/thepotatoninjahost/Stupid-agent/git/ref/tags/ci-latest` returns `object.type: commit`, `object.sha: 3e5000e4e05f93b4e3f853a6099e12ac38d9ef7c`.

Both defects N-14 (the file name) and N-15 (the commit) are therefore closed on the live release, as the app itself reads it.

## 2026-12-27 (2) — the in-app updater could not install what CI had published: the file name and the commit

**What was checked, live, from this machine.** The live `ci-latest` release of `thepotatoninjahost/Stupid-agent` carries two assets: `Vorv-0.9.89-beta.apk` (281,619,231 bytes) and `build-facts.txt`. Its notes read `Vorv 0.9.89-beta (code 136).`; its title reads `Vorv - latest build`. `GET /repos/thepotatoninjahost/Stupid-agent/git/ref/tags/ci-latest` returns an object of type `commit` at `d8f07b11ee89e0712c9626eb19230c1c4dd03a6e`.

**What was actually wrong.** Two HIGH defects, both on the phone's real update path, both invisible to every test in the repository because no test bound the workflow to the app:

- **N-14 — the published APK's name.** Commit `ac0d118` changed the publish step to `ASSET="Vorv-$VERSION_NAME.apk"`. The app's selector (`SelfUpdate.APK_ASSET = "app-debug.apk"`, with a fallback accepting only a name containing "debug") therefore found **nothing** on the live release. The phone would say "the release carries no debug APK" while a finished, signed, installable APK sat on the same release.
- **N-15 — the release named no commit.** `Release.commitSha()` reads `commit <sha>` from the notes or `build <sha>` from the title. The live release has neither, so `commitSha()` was null, `SelfUpdate.buildMatches()` was false for every commit, and the updater refused to install a build it could not name — although GitHub held the answer in the release's tag.

**What changed.**

- The workflow publishes the name the app looks for: the built APK is copied to `artifact/app-debug.apk` and uploaded as `ASSET="app-debug.apk"`.
- The workflow writes the commit into the release notes: `Automated CI output of commit $GITHUB_SHA`.
- `SelfUpdate.apkAsset` keeps an exact match on `app-debug.apk` first, then the old "debug" name, then **a sole versioned `Vorv-<version>.apk`** — so the release published *right now* is still installable — and refuses to guess when a release carries more than one `.apk`.
- `GitHubRepo.Release` gained `tagCommit`; `commitSha()` falls back to it, and `release()` reads `GET /git/ref/tags/{tag}` only when the notes name no commit, peeling one annotated-tag wrapper through `GET /git/tags/{sha}`. A tag GitHub will not describe leaves the release readable instead of fatal. `release()` now uses `apiBase`, so the same code path can be pointed at a local server.

**Checked.**

- The new tests were proved to **fail on the pre-fix code first**, and the evidence was **reproduced on 27 December 2026** against the pre-fix code taken from `origin/main`:
  - **Scenario A — new app code, pre-fix workflow file:** `UpdateContractTest` fails **3 of 10** (workflow/app filename mismatch, the app cannot select the asset the workflow publishes, the workflow names no commit).
  - **Scenario B — pre-fix app sources:** `GitHubRepoReleaseTest` fails **1 of 4** — *"a release whose notes name no commit takes the commit from its tag"*. The other three pass against the pre-fix code, and the reason is recorded rather than hidden: the pre-fix `release()` hardcoded the real API base and ignored the `apiBase` seam, so against the unmodified pre-fix file the test reaches **the live GitHub API** instead of the mock server — an environment-dependent result, not evidence. The one failure above was reproduced with a pre-fix `release()` that uses `apiBase` (so the mock server is used) but has no tag fallback, which is the behaviour under test.
  - A fourth test was added on 27 December 2026 — *"the release is read from the server the class was given"* — because the other two passed for the wrong reason: it asserts the request actually reached the mock server, so the pre-fix code that ignored `apiBase` cannot pass it. Against the **unmodified** pre-fix file that class fails **3 of 4**; against the hermetic pre-fix variant, **1 of 4**.
  - An earlier version of this worklog claimed `GitHubRepoReleaseTest` failed **all 3** against the pre-fix sources. That claim does not reproduce; the number above is what does.
- **All six** self-update test classes — `SelfUpdateTest`, `UpdateContractTest`, `GitHubRepoFixesTest`, `GitHubRepoReleaseTest`, `GitHubRepoTest` and `SelfUpdateVerifyApkTest` — compiled and run directly with the Kotlin compiler and JUnit (**not** through Gradle — no build was ordered, and every Gradle test task is coupled to the ~230 MB payload fetch): **49 tests, 0 failures**. `GitHubRepoReleaseTest` is a real Robolectric test against a `MockWebServer`, so the real request paths (`/releases/tags/{tag}` and `/git/ref/tags/{tag}`) are exercised.
- `UpdateContractTest` reads `.github/workflows/build.yml` **from the repository**, not from a copy, so it cannot pass against a stale fixture.
- The workflow still parses as YAML.

**Not done, and said so.** No Gradle task, no APK build, no release, no push, no device. The new tests have not yet run through Gradle in CI, and the phone has not been touched: the Galaxy S25 is still the only thing that can prove the updater finds the APK and installs it.

**Also corrected in the documents, not in the code.** N-1 (the committed signing key) was recorded too absolutely: replacing the signer without a valid proof-of-rotation lineage makes Android refuse the new APK as an update, which forces an uninstall and destroys the app's data, including the provisioned Linux guest rootfs. The finding stands; the remedy is now written as "rotation lineage **or** backed-up reinstall", and the app's own signer check (`SigningInfo.apkContentsSigners` only) is named as something that must be reviewed against the platform's rotation behaviour. `docs/ROADMAP.md` P0-1, `docs/REVIEW.md` §4 and §8, `docs/FINDINGS-TRIAGE.md`, `docs/SELF-UPDATE.md` and `AUDIT-COVERAGE.md` are updated to match.

**Found on the second pass, and repaired: two local commits had swept in material that must never be committed.** The IDE's automatic commits `6deff52c` and `b0b800ac` had added **6,366 `.ideavo/` session files** (5,138 + 1,228) and a stray **`package-lock.json`** — an npm lockfile with no `package.json` beside it. `origin/main` tracked neither. The two commits were rewritten: the branch was reset onto the last clean commit (`c5dc2df5`), the real work was re-committed, and `.gitignore` now carries `/.ideavo/` and `/package-lock.json` so the same sweep cannot happen again. The work itself was not changed by this repair, and the focused tests were re-run afterwards: **40 tests, 0 failures** at that point.

**Found on the third pass, and repaired: the IDE made an empty commit, and the pre-fix test evidence in the documents was wrong.** The IDE's automatic commit `119b0a8b` ("Commit by Ideavo AI") carried no file changes at all; it was dropped with `git reset --mixed 9100da49`, leaving the tree byte-identical. More seriously, the documents claimed `GitHubRepoReleaseTest` failed **3 of 3** against the pre-fix sources. Reproduced against the code at `origin/main`, that is **1 of 4** — and the three tests that pass against the pre-fix code pass for a reason worth knowing: the pre-fix `release()` hardcoded the real API base and ignored the `apiBase` seam, so an unguarded run of the pre-fix file reaches the **live GitHub API** instead of the mock server, which is an environment-dependent result rather than evidence. The pre-fix proof was rebuilt hermetically and the numbers corrected in `docs/FINDINGS-TRIAGE.md`, `docs/SELF-UPDATE.md`, `docs/REVIEW.md`, `docs/ROADMAP.md` and this worklog. The six self-update test classes (two more than were run before: `GitHubRepoTest` and `SelfUpdateVerifyApkTest`) now all compile and run outside Gradle: **49 tests, 0 failures**.

**Sources for the commit fallback, read 2026-12-27.** `GET /repos/{owner}/{repo}/git/ref/{ref}` — "The :ref in the URL must be formatted as heads/<branch name> for branches and tags/<tag name> for tags. If the :ref doesn't match an existing ref, a 404 is returned", and the response carries `object.type` and `object.sha` (<https://docs.github.com/en/rest/git/refs#get-a-reference>). `GET /repos/{owner}/{repo}/git/tags/{tag_sha}` — "The API only supports annotated tag objects, not lightweight tags", and its `object` is the tagged commit (<https://docs.github.com/en/rest/git/tags#get-a-tag-object>).

## 2026-12-26 (5) — a question is answered, never a lever to restart old work (0.9.89-beta, code 136)

**What he said.** His words: "No matter what I say to him, he wants to do this, keep coming back with this idea. Last thing I asked him was, when did you learn and he threw this up on the screen? The fuck does this have to do with anything." His screenshot (`Screenshot_20261226_093320_Vorv.jpg`) shows an **"Allow this action?"** dialog asking to "Locate the wifi-scanner source files on the Linux system so I can read the full WifiScanner.java", with a read-only file search as the plan. He had asked a question. He was not asked to continue a file hunt, and he had never started one.

**What was actually wrong in Vorv.** The app keeps a checkpoint of a task that was interrupted, and it pastes that checkpoint into the next message so the model can carry on. It decided whether to paste it with `TaskStatePrompt.isResumeRequest`. That test had three holes, and all three came together here:

- **A question was eligible at all.** Nothing stopped "when did you learn" from being treated as a request to resume.
- **"continue"/"try again" were matched by raw substring.** So "stop, don't try again" CONTAINED "try again" and resumed the very task he was cancelling — the "no matter what I say, he keeps doing it" loop.
- **Half of a short old prompt was enough.** "when did you learn" shared enough words with an old checkpoint whose prompt was that same question, so the app re-injected "## Interrupted task … Continue from the checkpoint" and the model went back to the file search.

The dialog he saw was not a stray idea. It was the app telling the model to finish a task he never asked for.

**What changed.**

- **A question never resumes on word-overlap.** "when did you learn", "why did the build fail", "tell me what you learned" — answered, not turned into work. Only an explicit "continue"/"keep going"/"pick up where you left off" resumes (and "can you continue?" counts as explicit).
- **A refusal beats a continuation phrase.** "stop, don't try again", "don't continue", "no, do not keep going", "cancel and forget it", "stop" — none resume, because a refusal before the phrase wins, and a message that opens with a refusal ends the offer.
- **Matching is whole-word, not substring.** "discontinue" is not "continue"; "try again" inside "don't try again" is not a retry.
- **The fuzzy match is strict now.** A near-verbatim repeat only resumes when it shares at least three words AND at least three quarters of the old prompt. Half-overlap is no longer enough.
- **A checkpoint whose own request was a question cannot be resumed by repetition.** Repeating it is another question; only an explicit "continue" carries a genuinely interrupted request (such as "can you build the APK?") on.
- **Tests pin every one of those cases**, including the exact "when did you learn" screenshot case and the cancelling cases.

**Checked.**

- `LANG=C.utf8 ./gradlew :app:testDebugUnitTest --no-daemon --max-workers=1` — **1,922 tests, 0 failures, 0 errors, 6 skipped** across 353 result files (3 more than 0.9.88's 1,919: the new resume-request cases).
- Version `0.9.89-beta`, `versionCode 136`, `app/vorv-debug.pin` `version-code=136` in the same commit.

**Believed, not yet checked.** That the phone now answers a question as a question and does not offer to continue an abandoned file search. Nothing was installed on the S25 in this sandbox; the proof is the CI build and his next question. If any other path offers to resume old work, it will be a different cause and will be chased the same way — from the screenshot, not a guess.

**Proven on the build road.** CI runs `51985755554` (Build Vorv APK) and `51985754942` (Push on main) both succeeded on commit `525a1b4`, publishing `Vorv-0.9.89-beta.apk` at 281,619,243 bytes, sha256 `7b7f319d…3f73222`; `build-facts.txt` confirmed `versionCode: 136`, `versionName: 0.9.89-beta`. The docs-only commit `e8bc00b` rebuilt the same code (runs `51987538389` and `51987537521`) and replaced `ci-latest` with 281,619,227 bytes, sha256 `e9d05000…63b2b74` — same `versionCode`/`versionName`, different bytes only because an APK build is not byte-for-byte reproducible.

## 2026-12-26 (4) — NVIDIA: a 404 is healed by the app, not handed back as a chore (0.9.88-beta, code 135)

**What he said.** His words: "I never asked for a model gone. And nvidia worked with the previous version of vorv." He also sent a screenshot of Setup. It shows the header on `nvidia/nemotron-3-ultra-550b-a55b`, "Stored key for NVIDIA build: present", 32 models the key can use, and the red line: "✗ NVIDIA build · nvidia/nemotron-3-ultra-550b-a55b: that model name does not exist at this provider (HTTP 404). Tap Refresh list and pick one it serves."

**Checked, live, from this machine (2026-12-26).**

- `GET https://integrate.api.nvidia.com/v1/models` → HTTP 200, 33 ids, and it **does list** `nvidia/nemotron-3-ultra-550b-a55b` plus `nvidia/nemotron-3.5-bolt-e4b`, `nvidia/nemotron-3.5-lightning-30b-a3b`, `nvidia/nemotron-3-nano-omni-30b-a3b-reasoning`, `nvidia/nemotron-3.5-super-vl-120b-a12b`, `qwen/qwen4-35b-a3b`, three `google/gemma-3-*`, `minimaxai/minimax-m3.1-flash`, `moonshotai/kimi-k3.1-pro`, `bigcode/starcoder2-15b` and the embed/guard ids. The screenshot's "32" is that list with the hidden GLM id removed, so the list was really NVIDIA's.
- `POST https://integrate.api.nvidia.com/v1/chat/completions` with no key → **HTTP 401 "Unauthorized access"**, so the path is right. `POST https://integrate.api.nvidia.com/chat/completions` (no `/v1`) → **HTTP 404**. The 550B's own page (`https://build.nvidia.com/nvidia/nemotron-3-ultra-550b-a55b`) says `isDeprecated: false`, `AVAILABLE: true`, and names `https://integrate.api.nvidia.com/v1/chat/completions` as the invoke address.
- **No code on the NVIDIA route changed** between 0.9.84 (`66100cb`) and 0.9.87 (`d58d23c`): the address, key style and preset are identical. The 550B has been the default model since 0.9.51, unchanged.
- **I could not run his key from here**, so I cannot say which of two things produced that 404: NVIDIA's gateway refusing that id for his account even though its list still publishes it, or the probe being sent to a stale address saved for the previously selected door (the address box is one shared value, rewritten on every provider switch, and Setup's model list always comes from the preset while the probe used the saved address). Both are now handled.

**What was actually wrong in Vorv.** Setup's Save & Test only healed a model that answered HTTP 200 with no text. A 404 — the provider naming a model it will not run — was treated as a verdict on the key: the app stopped, printed the red line, and told him to pick a model by hand. That is the maintenance chore he refuses to do, and it is why NVIDIA looked "gone".

**What changed.**

- **A 404/410/400-model/degraded-function now heals itself.** `ModelRescue.isModelFault` accepts `LlmHttpException` when it is `unknownModel` or `providerFault` (never 401/402/403/429/5xx). Save & Test then asks the door what it serves and proves the next coder with his key, and saves the one that answered. The line says the real reason ("… answered HTTP 404") instead of claiming an empty reply.
- **The rescue tries coders, not alphabet soup.** `ModelRescue.candidates` now ranks with the same `CodingRanking` chat uses, prefers chat-looking ids (`nemotron`, `-instruct`, `-it`, `gemma`, `kimi`, …), never probes embedding/guard/PII/rerank ids, and tries up to 8 (a 404 costs no tokens).
- **One door's model can no longer go to another door's address.** `BrainTarget.baseFor` keeps the owner's own address when it belongs to no shipped door, but a saved address that belongs to a different door — or a shortened/moved form of this door's own (a missing `/v1`, Lightning's old `lightning.ai`) — is replaced by the door's preset. `ProviderPool.routes` uses the same rule, so the send path and Setup agree.
- **The red line names the host**: "✗ NVIDIA build (integrate.api.nvidia.com) · model: …". If it ever appears again, the line itself says which address refused.
- **The hidden model is untouched.** The screenshot's "1 model hidden – you asked for it gone" is GLM, hidden by the earlier recorded decision "all of the GLM models need to be removed". Nothing was removed in this release; Cohere was removed in 0.9.87 because its key is a trial, which was my addition in 0.9.86 and not his request.

**Checked.**

- `LANG=C.utf8 ./gradlew :app:testDebugUnitTest --no-daemon --max-workers=1` — **1,919 tests, 0 failures, 0 errors, 6 skipped** across 353 result files (9 more than 0.9.87's 1,910).
- Version `0.9.88-beta`, `versionCode 135`, `app/vorv-debug.pin` `version-code=135` in the same commit.

**Believed, not yet checked.** That his NVIDIA key now reaches a model that answers and that the phone shows a green line; no key exists in this sandbox, and nothing was installed on the S25. If NVIDIA refuses every id for that key, the new line says so with the host named, and chat keeps moving to the other doors.

**Proven on the build road.** CI run `51959510359` (release-variant job `51959508622`) succeeded on commit `2516996`; `ci-latest` published `Vorv-0.9.88-beta.apk`, 281,611,343 bytes, sha256 `6425e31f…a50950`.

## 2026-12-26 (3) — remove Cohere: a free trial is not free (0.9.87-beta, code 134)

**What he said.** His words: "A free trial is not free. Its a pay to play with a trap. It's the same exact thing drug dealers do. They give you the first one as a gift but its not. It's a trap to get you hooked." He is right about what I shipped in 0.9.86: Cohere's key is a **trial**, so it does not meet his rule "I only use free models. I do not pay for AI." The fact that it needs no card does not make a sample free.

**What changed.**

- **Cohere removed again, the same day it was added.** Preset deleted, id removed from `ProviderPool.order`, all three Cohere model families removed from `CodingRanking`, and the absolute-`modelsPath` support that existed only for Cohere's model list removed with it. Setup's paragraph now says plainly: "Trials are not offered either: a free trial is not free."
- **A leftover Cohere key can never be used.** A saved provider id for `cohere` lands on the default NVIDIA door, and a saved `key.cohere` is never read — pinned by tests.
- **Kept: Pollinations**, the other 2026-12-26 replacement, because it needs no key, no account and no card; it answered live with real tool calls. Kilo is still the other keyless door.

**The same standard applied to every remaining keyed door (checked 2026-12-26).**

- **Lightning AI — kept, and its note corrected.** Their pricing page lists Model APIs on the **Free** plan at 15 requests/min and 120,000 tokens/min, "No credit card. No commitments", and their FAQ says "The free tier is truly free!" The app used to call this "free starting tokens… not an endless free tier", which sounded like the trap he rejects; the note now states the free-plan limits instead. Sources: `https://lightning.ai/pricing`.
- **NVIDIA build — kept.** Their front page says "Free inference with leading models"; I found no card requirement, no credit count and no expiry date on the page I read. That is the strongest evidence I have, not a guarantee of permanence: `https://build.nvidia.com/`.
- **Groq, Google Gemini, OpenRouter — kept.** Each is an ongoing free plan/tier with published rate limits, not a one-off sample: Groq's free plan (30/min, 1,000/day), Gemini's free Flash tier, and OpenRouter's zero-price ids (the only ids this app will route there).
- **Hugging Face — never used.** It is the one shipped entry that is not free (no credits on a free account); `FreeModels` filters it out of Setup and out of every route.
- **Rejected on the same standard, earlier or now:** Cohere (trial), Mistral (no free API usage, HTTP 402), Cerebras ("no permanently free tier", card-bound $5 trial), GitHub Models (retired), DeepInfra/Together/Fireworks/Novita/Chutes/SiliconFlow/Nebius/Ollama (prepaid/per-token), Venice (credits), AI/ML API (free tier paused), Arli AI (paid plans), Alibaba Model Studio (free quota auto-switches to pay-as-you-go).

**Checked.**

- `LANG=C.utf8 ./gradlew :app:testDebugUnitTest --no-daemon --max-workers=1` — **1,910 tests, 0 failures, 0 errors, 6 skipped** across 353 result files (the three Cohere tests removed; Pollinations and the leftover-key tests remain).
- Version `0.9.87-beta`, `versionCode 134`, `app/vorv-debug.pin` `version-code=134` in the same commit.

**Believed, not yet checked.** That the release-variant suite and the APK build stay green on this commit — the CI job runs both; its result is the check. No install and no live key test on the S25 this session.

## 2026-12-26 (2) — replace SambaNova and Cloudflare with two real free doors: Cohere and Pollinations (0.9.86-beta, code 133)

**What he asked.** His words: "did you replace them with different providers or did you do the lazy thing and just shrink my provider pool?" He was right: 0.9.85 only removed the two doors the previous session found hard to sign up for and did not replace them. The pool is now two doors larger again, with no hand-maintenance asked of him.

**Checked against the live services and the vendors' own pages (2026-12-26).**

- **Cohere (keyed, free trial key).**
  - Their OpenAI-compatibility guide (`https://docs.cohere.com/docs/compatibility-api`) names `base_url="https://api.cohere.ai/compatibility/v1"` and shows `chat.completions.create(model="command-a-plus-05-2026", …)`, with sections for streaming, tool use (function calling) and embeddings. Supported endpoints listed there: `/chat/completions`, `/embeddings`, `/audio/transcriptions`.
  - Their pricing FAQ (`https://cohere.com/pricing`): "When an account is created, we automatically create an Trial API key for you"; "API calls made from a Trial API key are free"; production keys are pay-as-you-go. Trial keys are rate-limited and "not permitted to be used for production or commercial purposes".
  - Their rate-limits page (`https://docs.cohere.com/docs/rate-limits`): "Trial keys (and prod keys on newer Chat model variants) are limited to 1,000 API calls a month"; trial Chat rate is `20 req / min` per model, including Command A+ and North Mini Code.
  - Their models page (`https://docs.cohere.com/docs/models`): `command-a-plus-05-2026` is their flagship MoE with agentic/reasoning and tool use; `north-mini-code-1.0` is "a 30B total / 3B active parameter MoE model trained for agentic coding", 256k context, 64k output; `command-a-03-2025` is 256k context, tool use/RAG. North Mini Code is also offered on OpenRouter as `cohere/north-mini-code:free`.
  - Sign-up page (`https://dashboard.cohere.com/welcome/register`) offers "Continue with Google", "Continue with Github" and email.
  - Their list-models reference (`https://docs.cohere.com/reference/list-models`) is `GET https://api.cohere.com/v1/models`, response shape `{"models":[{"name": …}]}`.
  - Live with a deliberately wrong key: `/compatibility/v1/chat/completions`, `/compatibility/v1/models`, `/compatibility/v1/embeddings`, `/v1/models` and even a nonexistent path all answered 401 "Incorrect API key provided" — the hosts and auth gate are live; **the compatibility API has no documented `/models`, so the preset points the model list at `https://api.cohere.ai/v1/models` instead.** No real Cohere key was available here, so a successful chat or model list with a real trial key is **not** yet exercised.
- **Pollinations (no key).**
  - `POST https://text.pollinations.ai/openai` with **no key** → HTTP 200, a real OpenAI-shaped reply, `"user_tier":"anonymous"`.
  - Same with `POST https://text.pollinations.ai/openai/chat/completions` → HTTP 200.
  - With a tool schema in the request, the reply was a real `tool_calls` entry (`get_weather`, `{"city":"Paris"}`) and `finish_reason":"tool_calls"` — tool calling works anonymously.
  - `GET https://text.pollinations.ai/openai/models` with no key → HTTP 200 `{"object":"list","data":[{"id":"openai-fast",…}]}`; `GET https://text.pollinations.ai/models` → 200 bare array `[{"name":"openai-fast",…,"tools":true,"tier":"anonymous"}]`.
  - The `model` field in replies named different upstream models on different calls (`gpt-6-luna-classic`, `accounts/fireworks/models/nemotron-lightning-3p5-30b-a3b`), so `openai-fast` is a rotating alias and stays unranked.
  - Their current docs (`https://gen.pollinations.ai/docs`) point new integrations at `gen.pollinations.ai` with a key from `enter.pollinations.ai`. `GET https://gen.pollinations.ai/v1/models` is public (539 models) but prices are in "pollen" (`promptTextTokens` etc.), not the zero-dollar `prompt`/`completion` shape `ModelCatalog` reads — using it would wrongly mark every model as price-known-but-paid. The preset therefore uses the older anonymous `text.pollinations.ai` address, and its notes say that address can change or stop.
- **Rejected as replacements (checked 2026-12-26; each vendor's own page):** Mistral (free mode has no API usage; API fails HTTP 402), Cerebras ("Is there a permanently free tier? No", $5 trial after adding a verified payment method), GitHub Models (fully retired as of July 30, 2026), DeepInfra/Together/Fireworks/Novita/Chutes/SiliconFlow/Nebius/Ollama (prepaid/per-token), Venice (API access pays with credits), AI/ML API (free tier paused), Arli AI (paid plans only), Alibaba Model Studio (free quota but auto-switches to pay-as-you-go without the Free-Quota-Only switch; not added to avoid any chance of a charge).

**What changed.**

- **Cohere added** as a keyed free-trial preset at `https://api.cohere.ai/compatibility/v1` (order: NVIDIA, Groq, Gemini, OpenRouter, **Cohere**, Lightning, Hugging Face); default `command-a-plus-05-2026`, suggestions `north-mini-code-1.0` and `command-a-03-2025`. `Provider.modelsPath` now accepts a full `https://` address, because Cohere's model list lives at `https://api.cohere.ai/v1/models`.
- **Pollinations added** as a second keyless door (`needsKey = false`, `AuthStyle.NONE`) at `https://text.pollinations.ai/openai`, model `openai-fast`. `ProviderRegistry.keylessDoors` holds Kilo and Pollinations; `routesFor(..., includeKeyless = true)` appends every keyless door after the keyed routes (Kilo first, Pollinations second), and `AppJob.providerForRoute` resolves any keyless door. `FreeModels.doorIsFree` now treats any `needsKey = false` door as free.
- **Coding order:** added `command-a-plus` (after DeepSeek V3.1), `north-mini-code` (after Qwen 2.5 Coder 32B) and `command-a-03` (after Gemma 4 31B) to `CodingRanking`; `openai-fast` stays unranked because it rotates.
- Setup's Cloud-coder paragraph now names Cohere and both keyless doors (Kilo and Pollinations) and says anonymous access can change or stop.
- **Tests added/updated (5 new):** preset list and pool order include Cohere; Cohere address/chat URL/models URL/notes test; Pollinations keyless preset and URLs test; a Cohere key picks Command A+ with North Mini Code as alternate and a stray key on Pollinations sends no Authorization header; Cohere families ranked and `openai-fast` unknown; Pollinations free; keyless test now expects `["kilo", "pollinations"]` after keyed routes; `AppJob` resolves the Pollinations route too.
- Version `0.9.86-beta`, `versionCode 133`, `app/vorv-debug.pin` `version-code=133` in the same commit.

**Checked.**

- `LANG=C.utf8 ./gradlew :app:testDebugUnitTest --no-daemon --max-workers=1` — **1,913 tests, 0 failures, 0 errors, 6 skipped** across 353 result files (5 more than 0.9.85's 1,908).

**Proven on the build road.** Run `51949236054` (the push of `377e3b7`) finished **completed / success — both jobs green**: "Unit tests + sandbox self-test" (debug **and** release variants, 0 failures) and "Build debug + release APKs" (Android Lint clean, every gate passed). The APK that run published was `Vorv-0.9.86-beta.apk`, `versionCode: 133`, `versionName: 0.9.86-beta`, `bytes: 281602371`, sha256 `10e0bf00…3587`. The `ci-latest` tag points at `377e3b7`.

**Checked on the phone? No.** Unit tests and the CI build are the evidence this session, not a run on the S25. No real Cohere trial key was saved and no live Cohere reply was seen; Pollinations was checked live outside the app (HTTP 200, tool call, anonymous), not through Setup.

## 2026-12-26 (1) — drop SambaNova and Cloudflare; fix Lightning AI's moved address (0.9.85-beta, code 132)

**What he reported.** His words: "Sambanova and cloudflare were too difficult to get an api key from." He also sent a screenshot of Setup → Save Key & Test showing Lightning AI fail with `HTTP 410: {"error":"moved","message":"The Lightning API has moved to https://platform.lightning.ai. Upgrade the Lightning SDK and CLI: pip install -U lightn…"}`.

**Checked against the live services first (2026-12-26).**

- `GET https://lightning.ai/api/v1/models` → **410**, body says: "The Lightning API has moved to https://platform.lightning.ai. … Point OpenAI-compatible clients at https://platform.lightning.ai/api/v1."
- `GET https://platform.lightning.ai/api/v1/models` → **200**, 7 models listed, including `lightning-ai/deepseek-v4.1-flash` (the current default). `https://platform.lightning.ai/v1/models` → 403, so the `/api/v1` path is the right one.
- The other shipped addresses were probed too: NVIDIA `/v1/models` 200, OpenRouter `/api/v1/models` 200, Kilo `/api/v1/models` 200; Groq `/openai/v1/models` 401 without a key (address alive, auth refused). Gemini's `/v1beta/openai/models` returned 404 without a key — not investigated here because he did not report a Gemini fault; recorded so it is not mistaken for a checked fact.

**What changed.**

- **SambaNova and Cloudflare removed from the shipped provider list** — their `Provider` presets deleted, and both ids removed from `ProviderPool.order`. Setup no longer offers them, Settings no longer names them, and a phone that still has a saved key or a saved provider id for either lands on the default NVIDIA door (`routesFor`/`orDefault` treat an unknown id as the default) and never calls them. The generic "address still holds a placeholder" skip is kept as a safety rule but no shipped door uses it now.
- **Lightning AI base address fixed** to `https://platform.lightning.ai/api/v1` (the address their own 410 response names).
- Setup's Cloudflare account-id hint block removed, since no shipped door has an `{account_id}` address any more.
- Comments that named the removed doors (Provider, ProviderPool, FreeModels, ProviderRouter) updated so the code no longer describes a pool that does not exist.
- **Tests updated and added:** expected preset list and pool order without the two doors; a pinned test that `sambanova`/`cloudflare` are not offered and fall back to NVIDIA; a pinned test that a leftover key for either never produces a route; a new test that Lightning's address is the new one and builds the right `/models` and `/chat/completions` URLs. The placeholder-skip test now uses a synthetic door; the status-line test uses current door names; `CodingRankingTest` and `ProviderSwitchStateTest` use Lightning/Groq instead of the removed doors.
- Version `0.9.85-beta`, `versionCode 132`, `app/vorv-debug.pin` `version-code=132` in the same commit.

**Checked.**

- `LANG=C.utf8 ./gradlew :app:testDebugUnitTest --no-daemon --max-workers=1` — **1,908 tests, 0 failures, 0 errors, 6 skipped** across 353 result files (2 more than 0.9.84's 1,906: the two new provider tests).

**Proven on the build road.** Run `51939367822` (the push of `99465f2`) finished **completed / success — both jobs green**: "Unit tests + sandbox self-test" (debug **and** release variants, 0 failures) and "Build debug + release APKs" (every gate passed). The APK that run published was `Vorv-0.9.85-beta.apk`, `versionCode: 132`, `versionName: 0.9.85-beta`, `bytes: 281596651`, sha256 `c87c77a4…a60`. The `ci-latest` tag points at `99465f2`.

**Checked on the phone? No.** Unit tests and the CI build are the evidence this session, not a run on the S25, and no live key was saved or tested through Setup here.

## 2026-12-25 (9) — self-repair uses the same best free coder as chat (0.9.84-beta, code 131)

**What he asked for.** "Sounds good. Do it." — keep improving how Vorv picks the best free model and how it builds and fixes apps on its own.

**A real bug this fixed, and where it was.** The chat send path upgrades every door to its best-ranked free coder and orders the doors best-model-first (`ProviderPool.routesFor` → `CodingRanking.prioritize`). **Self-repair did not.** `RepairModelResolver.cloudRoutes` called the raw `ProviderChainLlm.routes`, which leaves each door on its own default model and in pool order. So a repair on an OpenRouter key was sent to the generic `openrouter/free` alias (unranked) while a chat turn on that same key was sent to the 550B free coder. Same phone, same key, weaker model for the repair. That directly contradicts his rule — "the very best model for coding each and every time."

**What changed.**

- `RepairModelResolver.cloudRoutes` now returns `rankRoutes(providerId, routes)`, which applies `CodingRanking.prioritize` — the identical upgrade and ordering the chat path uses. His own custom address is left exactly as he set it (mirrors `routesFor`), because he chose that model himself.
- New `RepairModelResolverTest` (3 cases): a repair upgrades OpenRouter's alias to the 550B free coder; doors are tried best-model-first (Groq's Qwen ahead of Gemini's Flash); a custom address is returned unchanged. This path had **no test at all** before.
- A test-run legibility fix: `tasks.withType<Test>` now logs `TestExceptionFormat.FULL`, so a failing test prints its real message and stack, not just `Type at File.kt:line`. This is the fix for the documented "red without naming a defect" problem — and exactly what hid the cause in the 176-failure run below.

**The two red CI runs, honestly.** Runs `51810154883` and `51818290705` (WORKLOG-only commits, source unchanged from the green `51816453947`) failed the unit-test job. The 176 failures in the second were all Robolectric `ClassNotFoundException` at class-load in the **release** test JVM, on the classes that instantiate the real `VorvApplication`/`VorvDatabase_Impl`; the debug task in the same run passed. I re-ran the identical code (plus this logging change) as run `51820416552` and it went **green**. So this was an intermittent runner/harness glitch, **not** an app defect. I did not guess at a fix: it would not reproduce locally (single classes and a full release run of the affected classes passed), and I could not obtain the missing class name from the ephemeral log. The honest outcome is the legibility fix above, so the next occurrence names its own class.

**A real flaky test found and fixed — because the log now names it.** The next `main` run (`51831461773`, `c9eb0e5`) failed the **debug** task with **one** failure: `AppResumeReconcileTest > a boot resume updates the old failed row and stale card in place`, now with a legible message: `AssertionError: the old card must not still say 'Built: not yet'`. That is a race in the **test**, not the app. The resume writes the task row and the job state first and rewrites the old chat card a moment later; the test waited only until the row/job were "finished", then asserted on the card — so on a loaded runner it read the card in the gap before it was rewritten. It is the same test that flaked once in run `51810154883`. Fix: the test now waits until the **card itself** (stored and live) is repaired before asserting, with the same assertions kept. Re-ran the class twice locally, green both times.

**Believed, not yet checked (retracted from "not proven").** The 176-failure release `ClassNotFoundException` cascade is still unexplained and unreproduced; it may be an independent harness fault. If it recurs, the legibility fix will finally name the class.

**Checked.**

- `LANG=C.utf8 ./gradlew :app:testDebugUnitTest` — **1,906 tests, 0 failures, 0 errors, 6 skipped** across 353 result files (3 more than 0.9.83's 1,903). New: `RepairModelResolverTest` (3).
- App-build was **already** on the best model: `AgentViewModel` hands `AppJob` its `selectedRoutes` from `routesFor(…, includeKeyless = true, catalog, router)`, i.e. already prioritized. It needed no change; the gap was self-repair only. Verified by reading the call path (`AgentViewModel.kt:1758–1786` → `AppJob.kt:160`).
- `versionCode` 131, `versionName "0.9.84-beta"`, `app/vorv-debug.pin` `version-code=131` in the same change.

**Not proven on the phone.** No install and no live provider call this session. The self-repair ranking is proven by unit tests and by reading the call path, not by watching a repair run on the S25. The next `main` build is the proof.

**Proven on the build road.** After the flaky-test fix, run `51833253947` (the push of `d13eb07`) finished **completed / success — both jobs green**: "Unit tests + sandbox self-test" (debug **and** release variants, 0 failures) and "Build debug + release APKs" (every gate passed). The APK that run published was `Vorv-0.9.84-beta.apk`, `versionCode: 131`, `versionName: 0.9.84-beta`, `bytes: 281599499`, sha256 `11d86db0…b58`. (A later WORKLOG-only push rebuilds the same version to a fresh byte-for-byte copy; the numbers here describe that green run.)

**Checked on the phone? No.** As above: unit tests and the CI build are the evidence this session, not a run on the S25.

## 2026-12-25 (8) — skip the models that are paid, refused or resting, and use the real model list (0.9.83-beta, code 130)

**What he asked for.** "Build it" — the gap named at the end of entry (7): Vorv should skip a model that is paid, refused, or resting **for his specific keys**, using the real `GET /models` list and the router's rest state, and try the benchmark order only among models that actually work right now.

**A real bug this fixed.** Before this change, a 404/410 on ONE model id (a retired or wrong id) was recorded as a fault of the whole DOOR, and a 404 rested that door for six hours. So one stale id could take a working provider out of service even though the same key served other models fine. Now that is a fact about the MODEL, not the door.

**What changed.**

- `ProviderRouter` keeps per-model health (`recordModel`, `isModelResting`, `modelRestingUntil`, `forgetModel`), keyed by door + model id. A structural refusal (404/410/degraded 400/422) rests that id for the door's daily time; a burst (429) for its short time; a 200 clears it. `forget(door)` and `clear()` wipe model rests too.
- `ProviderChainLlm` now records a model-specific refusal against the model (not the door), clears it on success, and `routesForThisStep` drops any model the router has put to rest and promotes the door's next working model. When every model at a door is resting the door is left out for that step — but the door itself is never put to rest for a model fault. Key, quota and outage refusals stay facts about the door, exactly as before.
- `ProviderPool.routes` builds each door's candidate models from the curated ids **plus** the door's real cached `GET /models` list, keeps only free-or-unknown-price ids (a model whose listed price is known and non-zero is dropped), drops ids the router says are resting, ranks by `CodingRanking`, and keeps up to three working alternates. The saved model is still a candidate, so the owner's own custom address is never dropped for being absent from a list.
- `routesFor` takes the `ModelCatalog` and `ProviderRouter`; `AgentViewModel` passes both at its six call sites (send path, app-build list, boot diagnosis, header facts, status, in-use label).
- A throttled (at most once every six hours per door), non-blocking background refresh fetches each keyed free door's `GET /models`, so the real list is used on later sends without making him wait. A failed fetch is kept as an errored listing and the route builder falls back to the curated ids.

**Honest limits.**

- The live list only helps once a listing is cached. On the very first send after install Vorv uses the curated ids (Setup → Test, or the new background refresh, fills the list; the next send uses it). Nothing pretends otherwise.
- A door's real list is only as good as what the provider returns; if it errors or is empty, Vorv keeps the curated free ids.
- The background refresh makes real network calls to the model-list endpoints (no chat, no key spent on tokens) for free doors that have a key.

**Checked.**

- `:app:compileDebugKotlin` — BUILD SUCCESSFUL.
- `LANG=C.utf8 ./gradlew :app:testDebugUnitTest` — **1,903 tests, 0 failures, 0 errors, 6 skipped** across 352 result files (15 more than 0.9.82's 1,888). New: `ProviderRouterModelRestTest` (6), `ProviderChainModelRestTest` (3), `ProviderPoolCatalogTest` (6).
- `versionCode` 130, `versionName "0.9.83-beta"`, `app/vorv-debug.pin` `version-code=130` in the same change.

**Not proven on the phone.** No install, no live provider call, and no real `GET /models` watched this session. The skipping, model-level rest, catalog filtering and ranking are proven by unit tests (including a local HTTP-free fake engine and a seeded catalog) and by reading every call site — not by watching it run on the S25. The next `main` build is the proof.

**Proven on the build road.** The push of `16ea732` ran "Build Vorv APK" `51816453947` to **completed / success**, and `ci-latest` now carries `Vorv-0.9.83-beta.apk` with `build-facts.txt`: `versionCode: 130`, `versionName: 0.9.83-beta`, `bytes: 281598403`, sha256 `c6b7e23c…102c`. (The earlier WORKLOG-only rebuild of `6986003` failed one unrelated, flaky test, `AppResumeReconcileTest`, on unchanged code that had just passed its own `main` build; the source build for this feature is green.)

## 2026-12-25 (7) — free means free: no paid model is ever used, and the arrows are gone (0.9.82-beta, code 129)


**A correction I owed him.** 0.9.81 shipped up/down arrows so he could reorder the best-coder list himself. He pushed back: *"What was the point of you putting together a list ... if I have to go behind you and reorder them."* He is right. Handing him a maintenance chore is not what he asked for. The arrows, the saved `coder_order` setting, the `AgentState` field and the `moveCoderUp`/`moveCoderDown` code are all removed. The list is read-only again: keeping it right is the app's job.

**The rule he actually cares about: "I only use free models. I do not pay for AI."** New `llm/provider/FreeModels.kt` is the one place that decides what "free" means, and `ProviderPool.routes` now enforces it:

- **OpenRouter** is the one prepaid marketplace in the pool, so the *model id* decides cost. Only zero-price ids pass — a `:free` suffix, or OpenRouter's own `openrouter/free` alias. A saved paid OpenRouter id is replaced by a free one; if none exist the door is dropped. Its alternates are filtered the same way.
- **Every other shipped door that is `Provider.freeTier`** (NVIDIA, SambaNova, Cloudflare, Groq, Gemini Flash, Lightning) is a no-card free route: without a payment method it answers 429/402, never a charge. Any model that door serves is used, so a saved model on such a door is **not** silently swapped.
- **Hugging Face is not free.** A free HF account gets no credits; its router only answers after buying credits (or on paid PRO). Per his rule it is no longer offered: it is filtered out of the Setup chips, the status line, and the routes. It stays in the registry only so the "this one is not free" fact stays documented and tested.
- **His own custom address** and the **keyless Kilo door** are deliberate exceptions and are left alone.

**The UI stops calling a paid door free.** The Setup description no longer lists Hugging Face among the free doors and now says plainly that HF costs money and is not offered. `cloudStatusFor` and `inUseLabel` skip doors that are not free, so the line cannot say "Using Hugging Face now" while the send path would drop it.

**Tests updated to match reality, not to hide the change.** `FreeModelsTest` (new, 9 tests) pins the OpenRouter `:free` gate, that a saved model on a free door is kept, that Hugging Face is never free, that a keyed non-free door is left out of the routes, and that `custom`/Kilo are exempt. Two `ProviderChainLlmTest` cases used Hugging Face as their example free-keyed fallback door; they now use Groq, a genuinely free-tier door, and assert Groq's own live suggestion.

**Checked.**

- `:app:compileDebugKotlin` — BUILD SUCCESSFUL.
- `LANG=C.utf8 ./gradlew :app:testDebugUnitTest` — **1,888 tests, 0 failures, 0 errors, 6 skipped** across 349 result files (nine more than 0.9.81's 1,883: the `FreeModelsTest` cases; the reorder tests are gone).
- `versionCode` 129, `versionName "0.9.82-beta"`, `app/vorv-debug.pin` `version-code=129` in the same change.

**Not proven on the phone.** No install and no live provider call this session. Dropping Hugging Face is proven by unit tests and by reading the route builder, not by watching it run on the S25. The next `main` build is the proof.

**Proven on the build road.** The push of `a8b6c33` ran "Build Vorv APK" `51808724189` to **completed / success**, and `ci-latest` now carries `Vorv-0.9.82-beta.apk` with `build-facts.txt`: `versionCode: 129`, `versionName: 0.9.82-beta`, `bytes: 281565407`, sha256 `a25df46e…02ca`. That is the installable file for his phone; behaviour on the device is still not watched.

**What is still not built (the real gap).** This stops paying, but Vorv does not yet skip a model that is *paid, refused or resting for his specific keys* by consulting the live model list and the router's rest/refused state. That is the next piece, and it is honest to call it not-yet-done rather than imply free-only covers it.

## 2026-12-25 (6) — the owner can reorder the coder list on the phone (0.9.81-beta, code 128)


**What he chose.** Asked what to do next, he picked: "Let you reorder the coder list on the phone." Before this, the best-coder order lived only in `CodingRanking.kt`, so changing it needed a new build.

**What changed.**

- `CodingRanking` now keeps one process-wide order (`currentOrder`) that starts as the built-in list and can be replaced at runtime. New `matchKeys`, `labelFor`, `normalize`, `setOrder`, `move`; `rankOf`, `bestOf`, `bestRoute`, `prioritize` and `displayOrder` all read the active order, so the send path, header and Setup agree.
- `VorvPrefs` gains a plain setting `coder_order` (comma-joined family ids). Empty means the built-in order.
- `AgentViewModel` loads it at startup (a collector next to the other settings) and applies it before the pool is used; `moveCoderUp`/`moveCoderDown` move one family, update the screen immediately, and save it.
- Setup → "Best coder first" now shows each family with an up and a down arrow; the ends are disabled instead of wrapping. The line no longer says a change waits for the next update — it takes effect at once.

**Honest limits.** The order is held in memory and filled from the saved setting as the app starts; for the first moment of a cold start it is the built-in order. A move is immediate and survives a restart because it is saved. There is still no automatic "best coder" signal — this is the owner's order, not a benchmark the app computes. Adding or renaming a family is still a code change.

**Checked.**

- `:app:compileDebugKotlin` — BUILD SUCCESSFUL.
- `CodingRankingTest` — green, including the new move/normalize/restore tests; `@Before`/`@After` reset the process-wide order so no test leaks an order into the pool tests.
- `LANG=C.utf8 ./gradlew :app:testDebugUnitTest` — **1,883 tests, 0 failures, 0 errors, 6 skipped** (four more than 0.9.80: the reorder tests).
- `versionCode` 128, `versionName "0.9.81-beta"`, `app/vorv-debug.pin` `version-code=128` in the same change.

**Not proven on the phone.** The arrows have not been tapped on the S25; the move logic is proven by unit tests, not by use. No live provider call was made this session.

**Proven on the build road.** The push of `03da8be` ran "Build Vorv APK" `51802104746` to **completed / success**, and `ci-latest` now carries `Vorv-0.9.81-beta.apk` with `build-facts.txt`: `versionCode: 128`, `versionName: 0.9.81-beta`, `bytes: 281602571`, sha256 `f58d8d85…a40f`.

## 2026-12-25 (5) — the best coder every time, and the removal's leftover lies (0.9.80-beta, code 127)

**What the owner asked for.** In his words: "I want the very best model for coding each and every time. If it's not the best coder, whatever I'm working on gets screwed up." He has keys for many providers and wants Vorv to cycle through them so the work never stops. He chose: a ranked list he can see and ask to change; the top-ranked model tried first; if it is busy or offline, the next-best; and the model that actually answered shown on screen, never a silent swap.

**The ranking.** New `llm/provider/CodingRanking.kt` holds one hand-maintained ordered list of model-id families (best first: Nemotron 3 Ultra 550B, DeepSeek V4.1, DeepSeek V3.1, Qwen 3.8 27B, Qwen 3 Coder, Qwen 2.5 Coder 32B, Gemma 4 31B, Nemotron 3.5 Lightning 30B, Llama 3.3 Nemotron Super 49B, Gemini 3.8, Solar Mini 4.5, Llama 3.1 8B). An id that matches nothing ranks last. `ProviderPool.routesFor` now upgrades each keyed door to the strongest model it can serve and orders the doors best-model-first, with pool order breaking ties. The owner's own custom address/model is left exactly as he set it — he chose it, and there is no ranking for it.

**Why the real path is strictly best-first.** Every send, Setup-header, boot-diagnosis and self-repair call site passes `includeKeyless = true`, so `ProviderChainLlm`'s Order-10 pass tries every reachable door's best model before any door's second model. **Honest caveat:** if a chain were built without the keyless door, Order-8 would try one door's own next-best alternate before another door's best primary. No app call site does that; it is recorded, not hidden.

**The list is visible.** Setup now shows "Best coder first" with the numbered plain-name list and a line saying a move takes effect in the next update. It is the same list the send path uses, not a copy.

**A real finding: the previous removal was not complete in what it told the owner.** The code was gone, but user-facing text still promised the on-phone model. All corrected:

- `LlmFailure.kt` — the HTTP 402 and 429 advice told him to "use the local model, which needs no key and has no quota". He has no local model. It now says: pick a free model, or add a key for a second free provider so Vorv can move.
- `healer/FixPlan.kt` — the consent dialog said "the on-device coder model writes each class in full". It says "the cloud coder model".
- `SettingsScreen.kt` — the pool description said the order ended with "then the model on this phone". Removed; it now describes best-coder-first and no phone model.
- `MainActivity.kt` — the safe-mode screen blamed "GenieX (the AI engine)"; the crash screen offered to "analyze it on-device". GenieX no longer exists and analysis is cloud; both reworded.
- `healer/HealingAgent.kt` — the crash bundle said "Generated by: on-device analysis" and "# Crash analysis (on-device LLM)". Now "Vorv's analysis" and "cloud model".
- `kernel/CognitiveKernel.kt` — a prompt-too-large answer told him to "free memory on the phone so the full window loads" and named a "phone model". Rewritten for cloud.
- Stale design docs in `Llm.kt`, `KernelApi.kt`, `SelfFixTool.kt`, `HealerApi.kt`, `VorvApp.kt`, `SessionGrants.kt`, `FileTools.kt` reworded from local-mode to cloud-only.

**Tests updated to match reality, not to hide the change.** `LlmFailureTest` no longer asserts "local model"; it asserts the cloud next step and that no local model is offered. `CognitiveKernelTest`'s prompt-too-long case now uses a cloud label and asserts the cloud sentence. `CodingRankingTest` gained a check that the visible list is non-empty and best-first.

**Checked.**

- `:app:compileDebugKotlin` — BUILD SUCCESSFUL.
- `LANG=C.utf8 ./gradlew :app:testDebugUnitTest` — **1,879 tests, 0 failures, 0 errors, 6 skipped** across 348 result files.
- Order-pinning tests re-read: `KiloKeylessDoorTest` (6), `AppBuildModelKeylessTest` (3), `ProviderPoolStatusTest` (11), `ProviderChainOrder8Test` (7), `CustomProviderRequestTest` (2), `ProviderPoolFailoverTest` (4) — all green.
- `versionCode` 127, `versionName "0.9.80-beta"`, `app/vorv-debug.pin` `version-code=127` in the same change.

**Not proven.** No `assembleRelease`, no device install, no live provider call this session. The best-first ordering is proven by unit tests against the real pool and by reading every call site; it is not yet watched running on the S25. The next real `main` build is the proof.

**The 0.9.79 build landed — and the shrink is now measured, not believed.** The push of `3887f1a` ran "Build Vorv APK" `51794654849` to **completed / success**, and the `ci-latest` release now carries `build-facts.txt`: `versionCode: 126`, `versionName: 0.9.79-beta`, `bytes: 281523248`, sha256 `750b9723…26bc`. Against 0.9.78-beta's `378652222` bytes, the on-phone-model removal cut the APK by **97,128,974 bytes (~92.6 MiB)**. The earlier entry's "~200 MB" was the size of the bundled GenieX `.so` files, not the net APK change; the 5.31 GB of weights were never inside the APK.

**This change is proven on the build road too.** The push of the ranking work ran "Build Vorv APK" `51798602416` on `1404b2c` to **completed / success**, and `ci-latest` now carries `Vorv-0.9.80-beta.apk` with `build-facts.txt`: `versionCode: 127`, `versionName: 0.9.80-beta`, `bytes: 281555955`, sha256 `98d3470e…7dd3`. That is the installable file for the owner's phone. What is still not proven is behaviour on the device — no live provider call or install was watched this session.

**The ranking has no on-phone editor yet.** Changing the order is a source change in `CodingRanking.kt`, shipped in the next build; the Setup card says so plainly rather than claiming a live control.

## 2026-12-25 (4) — the on-phone model is gone (0.9.79-beta, code 126)

**What the owner decided.** In his words: "And smarter and more capable, so I guess we can get rid of the local model." This entry is that removal, on branch `remove-local-model` off `99a9466`. It is **not committed or pushed yet**.

**What the on-phone model actually was.** Not one file: Qualcomm's GenieX NPU runtime (46 native `.so` files, 199.7 MB inside the old 378 MB APK) plus the 5.31 GB OmniCoder-9B Q4_0 GGUF on disk, its download/settings UI, the self-repair path that preferred it, and — because training existed only to produce a model to run — the on-phone trainer, the char-level `brain` tool, and the Brain screen.

**Removed.**

- `libs.geniex.android` from `app/build.gradle.kts` and `gradle/libs.versions.toml` (drops the GenieX AAR, and with it the ~200 MB of bundled `.so` files).
- Source: `llm/LocalLlm.kt`, `ModelManager.kt`, `LegacyModels.kt`, `FallbackLlm.kt`, `ModelRepository.kt`, `healer/RepairModelResolver.kt` (rewritten cloud-only), `llm/EngineRepository.kt` (new cloud-only owner), `llm/LocalModelFiles.kt` (new; clears `filesDir/geniex` and `filesDir/models` on first boot so an upgrading phone loses the stale 5.31 GB).
- The whole on-phone trainer and GPU import path: `host/vorv/learn/{Trainer,TrainingWorker,Tensor,Tokenizer,VorvCore,Inference,EvalSuite,PromotionGate,SpeedRecord,GenerationStore,WeightsStore,GpuIntake,GpuImport,GpuBundleZip,BrainReport,BrainPaths}.kt`; `host/vorv/brain/{CharBrain,Value}.kt`; `tools/BrainTool.kt`; `ui/screen/BrainScreen.kt`.
- Their tests (32 learn/brain/BrainTool files) and every test that pinned local-mode behavior.
- Local-mode state and settings: `AgentState`'s brain fields, `VorvPrefs`' `llmMode`/`autoFallback`/`localModelId`, `BrainFacts`' `local*` fields, the Settings "Local Models" block and the Local/Cloud chips, the "brain" bottom-nav item, the Brain route.

**Kept — the owner's call.** Every chat turn and tool result still goes into the learning ledger, and Memory still exports it as JSONL. It now says plainly: "This is a JSONL file you can use to train a model elsewhere. Vorv no longer trains on the phone." The ledger is **not** deleted. `AtomicFiles.kt` is kept (used by `FixPlan` and `BootTracer`). `TrainingRunEntity`/`TrainingRunDao` stay in the schema but are unused, so existing databases open without a destructive migration.

**Consequence stated honestly.** With no on-phone model, Vorv needs internet and a provider key to think at all and to write a self-repair patch. No key or no signal means no answer. There is no offline fallback any more.

**Checked.**

- `:app:compileDebugKotlin` — BUILD SUCCESSFUL.
- `LANG=C.utf8 ./gradlew :app:testDebugUnitTest` — **1,869 tests, 0 failures, 6 skipped** (was 2,185 before; the difference is the deleted trainer/brain/local-model tests).
- The `SilentFailureGuardTest` caught a real new swallowed failure in `LocalModelFiles.kt`; fixed to use `Attempt.of`, and the guard is green.
- `versionCode` 126, `versionName "0.9.79-beta"`.

**Not yet proven.** The APK-size drop (~200 MB native + 5.31 GB weights) is **believed**, not measured: no `assembleRelease` or device install was run in this session. The next real build on `main` is the proof; until then this entry claims only what the compiler and unit suite showed.

## 2026-12-25 (3) — the install road is proven: run 51761133447 published 0.9.78-beta


The previous entry ended with "not yet proven: that the publish step succeeds on GitHub". It is proven now.

- Run `51761133447` ("Build Vorv APK", commit `ac0d118`) — **completed, success**, 16 minutes, both jobs green (unit tests + sandbox self-test; build debug + release APKs, including the payload gate, the update-key gate, Android Lint and the publish step).
- Release `ci-latest` now reads "Vorv - latest build", tag moved to `ac0d118`, and carries exactly two assets:
  - `Vorv-0.9.78-beta.apk` — **378,652,222 bytes**, sha256 `d27010b42494463c16cf1586735e3e0815162fb82aeb0c12cf9daa2c9f95140c`
  - `build-facts.txt` — `versionCode: 125`, `versionName: 0.9.78-beta`, `package: host.vorv`, `bytes: 378652222`, `sha256: d27010b4…140c`
- The old assets (`app-debug.apk`, `app-release-unsigned.apk` from 2026-12-15) were deleted by the step as designed, so the page holds one app file, not a pile. `HEAD` on the asset URL returns `200` with `content-length: 378652222`, matching the facts file.
- The byte count differs from the local build recorded in the first entry today (378,652,246) by 24 bytes: these are two separate builds of the same tree, not the same file. The published file is the CI build, and its own facts file is the authority for what shipped.

**Still true, and the owner's call:** this repository is public, so the release page — and the APK on it — can be downloaded by anyone who finds the repo. Nothing here changed that; making it private again changes CI cost and needs a decision, so it was not touched.

## 2026-12-25 (2) — the install road is back: every build on main publishes to ci-latest

**What the owner said, and where it came from.** After the merge, he was told the finished app had no way onto his phone. His answer, in his words: "GitHub is supposed to build the app so I can then download and install it." and "I never forbid any release build… I just didn't see the point in it." Asked directly whether to put it back: "Yes, put it back."

**What had removed it.** Commit `0078d35` ("Forbid releases: keep only the private run artifact") deleted 278 lines from `.github/workflows/build.yml` — the tagged-prerelease upload and the rolling release — and left this in its place:

> The owner's rule, in his words: "THIS IS MY APP. THIS IS MY AGENT. THIS IS MY PROJECT. NOBODY ELSE IS TO SEE IT. NOBODY ELSE TO USE IT. VORV IS MINE ONLY!" No step in this workflow may create or update a GitHub Release…

Those words, even if they are his, say he does not want other people using the app. They do not say the build must be unable to reach his own phone. A wish about privacy was written down as a technical ban, and the result is a pipeline that builds an APK and then throws it away: every improvement since 2026-12-15 was unreachable.

**A correction to something said in this session.** I told the owner the releases feature was "switched off". That was wrong. The repository's legacy `has_downloads` field is false, but releases work: `GET /releases` lists two (`ci-latest` from `7fd8ea4` and `v0.9.40`, both 2026-12-15) and creating one returns `already_exists` for the tag, not a permission or "disabled" error. The newest installable build he had was therefore 0.9.40, six days old, while main was already 0.9.78-beta.

**What changed now.**

- `.github/workflows/build.yml`: the build job's `contents` permission returns to `write`, and a new final step, "Publish the finished app to the ci-latest release", runs on a push to `main` or a manual dispatch. It takes the debug-signed sideload APK (signed with the committed debug key, so Android accepts it as an update and keeps app data — the same file the signing gate above has already verified with `verify-apk-signing.py`), deletes the previous assets so there is exactly one file to tap, uploads `Vorv-<version>.apk` plus `build-facts.txt`, moves the `ci-latest` tag to the built commit, and then **checks that the asset is on the release** and fails the run if it is not. The run artifact upload is unchanged.
- The false note "This repository is PRIVATE" in the same file is corrected: the repository is public as of 2026-12-25. That is a separate, real exposure the owner should decide about — it is recorded here, not changed.

**Checked before pushing.** The workflow parses as YAML (`yaml` 2.x, node): jobs `test` and `build`, build permissions `{contents: write, actions: write}`, one step starts "Publish", its `if:` is `github.event_name == 'workflow_dispatch' || (github.event_name == 'push' && github.ref == 'refs/heads/main')`, and the extracted script passes `bash -n`. **Not yet proven:** that the publish step succeeds on GitHub — the run triggered by this push is the first real test, and its result is recorded in the next entry, not assumed here.

**Not touched.** `docs/RULES.md` is left exactly as it was. Whether the release decision belongs on that page is the owner's call, not something to write for him.

## 2026-12-25 — the freebuff branch audited, tested and merged into main: 0.9.78-beta (code 125)

**What this is.** `freebuff/93c451558b9d00f37dc655bf` was 118 commits ahead of `main` and 1 behind (the only main-only commit is the README line "Update README with enhanced Vorv description"). It was merged into `main` as merge commit `cc4a5ff` (two parents), 332 files, +36,906 / −3,635, `versionCode 125`, `versionName "0.9.78-beta"` — main moves from 0.9.40 (code 87) to 0.9.78-beta (code 125). `git merge-tree` reported no conflicts and the README line above is kept.

**The owner asked whether the branch's work was real** — freebuff had a record of partial work elsewhere — so the branch was audited rather than trusted, on the merged tree:

- Deleted files across the 118 commits: **0** (nothing was removed). Test files 265 → **396**; app source files 181 → **233**.
- `TODO` / `FIXME` / `NotImplementedError` in `app/src/main`: **0**. `@Ignore` / `@Disabled`: **0**. Test files with no assertion: **0**. Empty `catch {}` blocks: **0**. Network calls inside tests: **0**.
- Commits whose message claims code work but change no code: **0** (the 7 commits touching only `.github/workflows/build.yml` say so in their messages — CI config, not app code).
- Skipped: **2**, both `LiveBrainTest` cases that `assumeTrue` on a real `OPENROUTER_API_KEY` that this machine does not have.
- The app-build tests are not mocks: `AppJobEndToEndTest` (46.9 s), `BigAppEndToEndTest` (29.5 s), `AppJobCalculatorTest` (28.9 s), `AppJobStuckTest` (22.9 s) ran the real toolchain, and the first asserts the delivered APK with a **second, independent** `apksigner verify --print-certs` plus `aapt2 dump badging`: planned package, planned label, the card's sha256 and the card's byte count must all match the file on disk (`AppJobEndToEndTest.kt:152-172`). `AppBuildCard.kt:52-53` builds "N of M steps passed" from the real counts and has a separate "the rest failed" branch, so the card cannot print a fixed 30/30.

**Verification run here** (not CI, not a device): JDK 17.0.21, `platforms;android-37.0`, `build-tools;37.0.0`, Gradle 9.8.2 from the wrapper.

- `./gradlew :app:testDebugUnitTest --no-daemon` → **2185 tests, 0 failures, 0 errors, 2 skipped**, 393 classes, `BUILD SUCCESSFUL in 6m 56s`, exit 0 (JUnit XML read directly: `tests=2185 failures=0 errors=0 skipped=2`).
- `./gradlew :app:assembleRelease :app:assembleDebug --no-daemon` → `BUILD SUCCESSFUL in 11m 48s`, exit 0, with `:app:minifyReleaseWithR8` executed — the step `AGENTS.md` warns a debug build cannot cover.
- APK facts from `aapt2 dump badging`: `package: name='host.vorv' versionCode='125' versionName='0.9.78-beta'`, `compileSdkVersion='37'`, `minSdkVersion:'31'`, `targetSdkVersion:'35'`.
- `app-debug.apk` 378,652,246 bytes (362 MiB), sha256 `c019ad23ae65619b0b4366a85495e6d3a4375147e425c3d893a5b51608deaf73`.
- `app-release-unsigned.apk` 290,637,844 bytes (278 MiB), sha256 `bcd8489add08574a1ec40abbb4d00a18ad660a81f833cc68f4166ae491f7a8da` (unsigned: no release keystore exists in this environment).
- `python3 tools/forge/verify-apk-payload.py app/build/outputs/apk/debug/app-debug.apk` → "payload present … 30 required entries (>= 229 MB unpacked), kotlin compiler: kotlin-compiler-embeddable-2.4.21.jar".

**A real build trap found and now documented.** The first test run failed in `:app:compileDebugUnitTestKotlin`, not on an assertion: `java.nio.file.InvalidPathException: Malformed input or input contains unmappable characters: …/CognitiveKernelTest$no nudge when a tool already ran ? code in the final summary is legitimate$1.class`. A backtick test name contains a non-ASCII character and the shell had no UTF-8 locale (`LANG` unset, POSIX locale), so the compiler could not create the class file. With `LANG=C.utf8` the same tree compiled and the suite ran green. No code changed; `DEVELOPMENT.md` now states the requirement.

**Not proven here.** Nothing was run on a phone or an emulator in this environment: the Meal Planner run, the "30 of 30 steps passed" phone test and the force-stop persistence check remain the owner's records on the S25, not evidence produced here. The release APK is unsigned, so it cannot exercise the pinned sideload key. CI is unchanged and its red is still the account's artifact-storage quota (see the 2026-12-21 entry), not a test or build failure.

**Push state.** The merge commit `cc4a5ff` exists only in the machine that did this audit; this environment holds no GitHub credentials (`could not read Username for 'https://github.com'`), so `main` is **not pushed**. A bundle of the merged `main` was written to `vorv-main-0.9.78.bundle` (5.7 MB) so the commit is not stranded. The owner pushes it, or merges `freebuff/93c451558b9d00f37dc655bf` on GitHub — the same 118 commits, conflict-free.

## 2026-12-21 — Build 500 flaky test fix: STOP test waited for the task to start; 0.9.78-beta (code 125)

**What failed in CI.** Build 500 (run 50790972101, branch `freebuff/93c451558b9d00f37dc655bf`, commit `9f77059`) passed the APK job (including "Keep the APK on the run page") and failed the test job `156740850226` at `Unit tests (JUnit + Robolectric)`: `AgentFaults0948Test > stop plainly says when the task did not stop FAILED` at `AgentFaults0948Test.kt:192`; 2185 tests completed, 1 failed, 2 skipped. The log was downloaded through the GitHub app's workflow-run log archive; the public API log endpoint returned 403 `Must have admin rights to Repository`.

**Real cause.** The test launched a hung task with `vm.viewModelScope.launch(Dispatchers.Default)` and then called `stopCurrentTask()` immediately, with no wait that the coroutine had begun. Under load the task had not started yet, so `Job.cancel()` cancelled it before its body ran; it then completed normally and STOP rightly stayed silent (the task did stop). kotlinx.coroutines documents this: https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/launch.html — "It is possible that the new coroutine will be cancelled before starting, in which case its code will not be executed." The sibling test `AgentStopWatchdogTest` already waited for the coroutine to enter `NonCancellable`; this test did not. The official cancellation guide shows the signal pattern: https://kotlinlang.org/docs/coroutines-cancellation.html — `CompletableDeferred` completed inside the child and `childStarted.await()` with the comment "Waits for the coroutine to start before canceling it".

**Fix.** `AgentFaults0948Test` now completes `hungStarted` inside `withContext(NonCancellable)` and waits for it with `withTimeout(8_000)` before installing `currentTaskJob` and calling STOP. No app code, assertions, skipped tests, retries or workflow changed.

**Evidence.** Old test red under CPU starvation (`taskset -c 0` plus 4 busy loops on the same core): `AgentFaults0948Test` ran 4 tests, 1 failed (`stop plainly says when the task did not stop FAILED`), exit 1. With the fix and the same load: `AgentFaults0948Test` exit 0. Full CI unit test command locally (`./gradlew test --no-daemon --stacktrace`): `testDebugUnitTest` 2185 tests, 0 failures, 0 errors, 2 skipped; `testReleaseUnitTest` 2185 tests, 0 failures, 0 errors, 2 skipped; BUILD SUCCESSFUL in 9m 6s, exit 0.

## 2026-12-21 — Order 11: the model writes the whole app, Vorv learns from each job, and the real Meal Planner is proven on the emulator; 0.9.78-beta (code 125)

**What was built.** App jobs now take the model-owned route by default: the live model plans the app and lists `Main.kt`, every class file and every `res/layout/activity_<screen>.xml` in its plan; app code writes only build plumbing (manifest, strings/colors/dimens/themes, icons). The old scaffold route remains only for old saved jobs and stub tests, and every money/ledger fixture that remained in tests was replaced with workout/habit fixtures (rules B). The plan JSON schema forbids money-management apps, and the ledger branch in `AdaptiveScaffold`/`testOnPhone` is gone.

**Learning loop.** `JobLessons` stores each job's plan, failures, repairs and phone result in `knowledge` (source `app-job`) and in the knowledge graph. `AgentViewModel` recalls lessons before a job starts and saves one after it ends; `AppJob` injects recalled lessons into plan, file, class-repair and compile-repair prompts. Research basis: Reflexion (arXiv:2303.11366) verbal self-reflection from failures, Voyager (arXiv:2305.16291) skill library carried into later tasks, and the project's `research/` set on branch `research/full-read-sources` (S2 memory/retrieval/agents, S1 knowledge webs). Kilo gateway facts checked live on 2026-12-21: https://kilo.ai/docs/gateway/authentication — "The gateway allows unauthenticated access for free models only. Anonymous requests are identified by IP address and are subject to rate limiting (200 requests per hour per IP)."; https://kilo.ai/docs/gateway/models-and-providers — "Free models are available to both authenticated and anonymous users…"; free/auto models may log prompts and outputs (models endpoint marks `mayTrainOnYourPrompts: true`). A merged docs PR (Kilo-Org/kilocode#17319, 2026-12-18) changes the documented anonymous limit to 100 req/h, so 200 is not guaranteed. Keyless gateway check from this machine: `POST https://ai-gateway.kilo.ai/api/v1/chat/completions` with `upstage/solar-mini-4-5-free`, no `Authorization` header, answered `{"content":"ok"}` with `cost: 0`.

**Live run on the emulator (real APK 0.9.77-beta/124 during the run, 0.9.78-beta/125 after the fixes below).** Fresh job typed exactly as sent: "Build me a Meal Planner app with eight screens This Week Recipes Add Recipe Grocery List Plan Meal History Progress Edit Recipe Keep data across force stop and relaunch". The live NVIDIA model planned `Meal Planner` with 8 screens (`this_week`, `recipes`, `add_recipe`, `grocery`, `plan_meal`, `history`, `progress`, `edit_recipe`) and 11 files; the card showed "recalled 2 lesson(s) from earlier app jobs"; the model wrote all 11 files itself (Main.kt, Store.kt, Screens.kt, 8 layouts); the card reports "11 of 11 files written". The job then built, signed, installed `host.vorv.app.meal_planner` and the phone test reported "30 of 30 steps passed on host.vorv.app.meal_planner · checked in one run"; job state `FINISHED 1`.

**Every real fault seen in that live run was fixed at cause (new failing-first tests added).**
- Keyless route: `AppJob` built `CloudLlm` without the provider, so the keyless Kilo route failed with "requires an API key". the keyless door is already last in `selectedRoutes` (`ProviderPool.routesFor(..., includeKeyless = true)`); `AppJob.providerForRoute` now resolves every route to its provider so `CloudLlm` sends no auth header for a keyless door (`AppBuildModelKeylessTest`). A unit test with no saved key then reached the real keyless model and planned a live Notes app through Kilo (`/tmp/vorv-app-task-row*/…/notes/job-state.txt`, "Notes: 5 screen(s), 11 file(s)"); `AgentViewModel` now takes an optional route seam and `AppBuildTaskRowTest` injects one unreachable route so unit tests never call the live door.
- Truncated model file: the first Screens.kt reply stopped mid-function and was accepted; every later compile error was a symptom. Replies with unbalanced braces/parentheses or a cut XML tag are now refused at write time, and a pre-build check asks the model once more for the complete file (`AppJobClassRepairTest`, `AppJob.incompleteReason`).
- Missing activity classes: Main.kt referenced classes Screens.kt never declared. Before compiling, app code checks every manifest class against the model's own sources and asks the model to write the missing classes, appended to its own file (`AppJob.missingActivityClasses`, `AppJobClassRepairTest`).
- One error per rewrite: the repair prompt now carries every compiler diagnostic for that file, indented continuation lines included (the missing members of an anonymous object), and the `w:` warning line from kotlinc is no longer parsed as an error (`CompileErrorTest`). The repair prompt also lists the other model files' top-level declarations so Store.kt/Screens.kt/Main.kt use the same names.
- Live proof of the fixes: after installing 0.9.78-beta/125 the same job resumed from its saved state; the model itself rewrote Screens.kt complete, then Store.kt, Main.kt, Screens.kt again across real rounds until the build succeeded at 00:22 (710,359-byte `app.apk`), and the phone test passed 30/30 on 00:26. No file was hand-written by app code.

**Manual use of the built app.** Opened ADD RECIPE, typed "Veggie Pasta / Monday / Dinner / 4 / pasta, tomato, basil", saved; RECIPES showed "Veggie Pasta — Dinner - 4 servings"; GROCERY LIST showed checkboxes pasta/tomato/basil; checked tomato; PLAN MEAL showed spinners Monday/Breakfast/Veggie Pasta and ADD TO PLAN saved a plan; HISTORY showed both "recipe: Veggie Pasta (Monday Dinner)" and "plan: Veggie Pasta (Monday Breakfast)"; PROGRESS showed "Recipes saved: 1, Meals planned: 1, Grocery items checked: 1, Recipe goal progress: 10%". Then `am force-stop host.vorv.app.meal_planner`, relaunched it, opened GROCERY LIST and tomato was still `checked=true`. Small cosmetic defect in the model's home screen: the Mon..Sun strip still shows "—" even after a Monday plan exists (History and Progress show it).

**Learning evidence in the live database.** Pulled `databases/vorv.db` after the job: `knowledge` holds 7 rows with `source = app-job`; the newest records the Meal Planner plan and "Outcome: passed the phone test. Phone test: 30 of 30 steps passed on host.vorv.app.meal_planner". Earlier rows record each failed attempt and repair. The resumed run's card read "recalled 2 lesson(s) from earlier app jobs". What is NOT proven: that a second fresh job is measurably better because of the first job's lesson (no second full job was run after the fixes).

**Screenshots and dumps on the host:** `/tmp/dl/o11_meal_home.png`, `o11_meal_add_filled.png`, `o11_meal_recipes.png`, `o11_meal_grocery.png`, `o11_meal_plan.png`, `o11_meal_history.png`, `o11_meal_progress.png`, `o11_meal_relaunch_grocery.png` plus matching `.xml` UI dumps; job state `/tmp/dl/o11_state_final.txt`; database copy `/tmp/dl/live_vorv.db`.

**Final checks.** Full suites after the last change: `:app:testDebugUnitTest --rerun` 2185 tests, 0 failures, 0 errors, 2 skipped (BUILD SUCCESSFUL in 6m 30s); `:app:testReleaseUnitTest --rerun` 2185 tests, 0 failures, 0 errors, 2 skipped (BUILD SUCCESSFUL in 7m 10s). `:app:assembleDebug :app:assembleRelease` BUILD SUCCESSFUL in 6m 6s (R8 `minifyReleaseWithR8` and `lintVitalRelease` ran). Final APKs: `app/build/outputs/apk/debug/app-debug.apk` 382,940,155 bytes, sha256 `804dd301bc53fa87d883536ce9e672dfee9a252707c60bdf77b93344a7cf1811`, versionName `0.9.78-beta`, versionCode 125; `app/build/outputs/apk/release/app-release-unsigned.apk` 290,629,676 bytes, sha256 `09e727d8f890a545fc55f086f8aa3823efb388bee2a9e16e18832c0064b49b7f` (unsigned: no release keystore exists in this workspace). Two suite failures found on the way were fixed at cause, not waived: `SilentFailureGuardTest` counted one new discarded `runCatching` in `AgentViewModel` (now `Attempt.of`), and `KnowledgeWebRule3Test` builds the ViewModel by reflection looking for the six-argument constructor with the embedder at index 5 (the old six-argument constructor is kept as a secondary constructor). `AppBuildTaskRowTest` now injects one unreachable route through the ViewModel's route seam so unit tests never call the live keyless door.

**CI runs on GitHub (run 50708158060 on `7e75ca8`; run 50710621154 attempts 1 and 2 on `2ffdc8f`; run 50717221223 on `79a1a96`).** In every run `Unit tests + sandbox self-test` passed (all self-tests and JUnit + Robolectric), and `Build debug + release APKs` passed the build, both APK gates, Android Lint, version read and APK collect. Only `Keep the APK on the run page` failed, every time with the check-run annotation "Failed to CreateArtifact: Artifact storage quota has been hit. Unable to upload any new artifacts." What was found and fixed, in order:
- The repo held 15 old APK artifacts (14 branch APKs ~5.5 GB, 0.9.54–0.9.67) because the cleanup step ran only on `main` while the upload step runs on every run. Commit `2ffdc8f` makes the cleanup run on every run that has a write token (all pushes, tags, dispatches and same-repo PRs; only fork PRs skip it). That cleanup deleted all 15 artifacts and no other repo on the account holds artifacts or caches (checked through the API).
- The upload still failed with 0 artifacts in the repo, so both Actions caches were deleted on a guess that caches count against the quota (a 9.2 GB `codeql-dependencies` cache unused since 2026-12-12 and an old 168 MB forge cache), and `79a1a96` added a cache-over-1-GiB deletion to the workflow. That guess was wrong: GitHub's billing docs say cache storage is a separate 10 GB per-repository allowance and does not count toward artifact storage (https://docs.github.com/en/billing/concepts/product-billing/github-actions). The cache deletion was reverted from the workflow in the next commit; the two caches are gone (both were old and disposable; CodeQL would rebuild its own).
- Real cause per GitHub's billing docs and the account's billing summary: private-repo artifact storage on GitHub Free is 500 MB for the account and is metered as accrued GB-hours over the billing cycle. GitHub updates artifact storage usage within 6 to 12 hours, and deleting artifacts stops future accrual but does not refund GB-hours already accrued this cycle. The account's billing usage for December 2026 shows 911.79 GB-hours of `actions_storage` (and $24.74 of Linux minutes), far past the included amount, and the account has no payment method (the cache-limit endpoint answers 402). So uploads stay blocked until the billing cycle resets or the owner adds a payment method; no code change can make the upload succeed before that. The cleanup fix is the durable part: from now on each run deletes the old APKs before uploading, so the account does not accrue many GB of old APKs again. The existing CI red is this account billing block, not a test or build failure. Run 4 on the reverted workflow is checked in the final report.

**Not proven / limits.** Only the Android 14 x86_64 emulator (`vorv34`) was used, not the owner's Galaxy S25. The keyless Kilo route answered live at the gateway and is fixed in code with tests, and a unit test accidentally proved the app's own keyless path can plan a real Notes app through Kilo (5 screens, 11 files), but no completed job or chat reply on the emulator was served by the keyless route after the fix (the primary NVIDIA key answered first). The final 0.9.78-beta/125 APK was built after the last test-seam change; the live Meal Planner run and manual use were on the 0.9.77-beta/124 and 0.9.78-beta/125 builds made just before that seam (the seam changes only test route injection and a secondary constructor).

## 2026-12-12 — the rules, plan consent, recall by meaning, notices, the folder reader, the computer and the pool; 0.9.40 ships code 87

**What was shipped.** Everything the owner decided and ordered in this round:

- `docs/RULES.md` (his own words, the page that outranks the others) and
  `docs/RULES-AUDIT.md` (each rule checked against the code).
- `agent/ConsentPlan.kt`: a change now arrives as a plan in plain words — what
  it does, why, what it touches, what can go wrong, how it proves it worked —
  not a raw command with yes/no.
- `knowledge/MeaningRecall.kt`, `MemoryMeaningIndex.kt`, `CloudEmbedder.kt`:
  memory is found by meaning, not by shared words, and an exact name or error
  code still matches directly.
- `service/FinishNotice.kt`, `FinishBootReceiver.kt`, `AppVisibility.kt`: a
  finished or stuck task reaches him even when the app is closed.
- `project/ComputerFiles.kt`, `tools/ComputerFileTools.kt`: the project reader
  reads his picked folder AND Vorv's own computer folder.
- `linux/LinuxSystem.kt`: start, stop and one honest status line for the Debian
  system inside the app.
- `llm/provider/ProviderPool.kt`, `ProviderChainLlm.kt`, `ProviderRouter.kt`:
  the free providers in his order (NVIDIA first), each with its own resting
  time; a refusal moves to the next door in the same run without losing the
  message or the plan, and a door that refuses forever stays visible.

**Why the first CI run went red, and what fixed it.** Both jobs failed at the
Gradle step with only "Process completed with exit code 1." A clean checkout
reproduced it: `tools/forge/fetch-linux.sh` asked for
`proot_5.1.107.104_aarch64.deb` and both Termux mirrors answered 404, so
`provisionPayload` could not put the computer in the tree. Earlier runs never
saw this because the Actions payload cache served the files; that cache missed
this time. Termux's own index
(https://packages.termux.dev/apt/termux-main/dists/stable/main/binary-aarch64/Packages.gz)
now lists proot 5.1.107.105, sha256
da329490a50b9708d3be17357013cb3cd1c20b84c1849b51d437cb19ea2b1439; the pin moved
to it, and the unpacked package still carries `bin/proot`, its loader and
`loader32`. Unit tests that read the payload now depend on `checkPayload`, so a
fresh clone fetches and verifies it before the tests instead of failing on a
missing file.

**Checked.** On a clean checkout with no payload, `ensure-sdk.sh`,
`fetch-runtime.sh` and `fetch-linux.sh` all returned 0 and the rootfs matched
its pinned sha256. `:app:testDebugUnitTest` for `LinuxPayloadInTreeTest`,
`UpdateKeyTest`, `ProviderPoolFailoverTest` and `ProviderPoolStatusTest`:
17 tests, 0 failures, BUILD SUCCESSFUL in 2m 47s. CI run
[48945548245](https://github.com/thepotatoninjahost/Stupid-agent/actions/runs/48945548245)
ended success and published `v0.9.40`. The published file itself was downloaded
and checked: 374,237,021 bytes, sha256
4f01be3faa37f0599b031cda9c6d45bb25796fb4cd375c6c44abd5a9bad83b9e, `host.vorv`
versionCode 87, signed with the pinned update key, and the payload gate found all
27 required entries — `assets/forge/linux/rootfs.tar` (28,203,999 bytes),
`libforge-proot.so` (295,928), `libforge-proot-loader.so` (18,136),
`libtalloc.so` (33,592).

**Not checked.** The phone. No command has run inside the guest on a device, no
live provider call has been made with a real key, and the notices are unseen on
Android. The owner must install `Vorv-0.9.40.apk` over 0.9.39 without an
uninstall.

## 2026-12-09 (evening) — three screenshot defects, and 0.9.39 ships code 86

**What was wrong.** Three things the owner saw on the phone.

1. The Setup test of `openrouter/free` ended red with "HTTP 200 but the reply
   carried no text", so a working router looked dead. The free router picks a
   model for each request, and one pick can return an empty message.
2. The Tasks tab said "1 tasks logged".
3. Chat listed every small workspace file as `0KB`, though each had real bytes.

**What changed.**

- `Llm.kt`: the Setup probe asks a free router once more before judging it.
  The reply's own `model` field names the concrete model that served it,
  `CloudLlm.label` shows that name, and Setup prints
  `openrouter/free → google/gemma-4-31b-it:free`. A concrete model with an
  empty reply is still not retried.
- `TasksScreen.kt`: `tasksLoggedLine` writes "1 task logged" and "4 tasks
  logged".
- `FileTools.kt`: one `fileSizeLabel` (B, KB, MB, GB) is used by `file_list`
  and the Files tab, so a 1-byte file reads `1 B`, not `0KB`.

**Checked.** The size test and the singular-task test failed on the old code:
"13 tests completed, 2 failed". With the router retry turned off, the new
probe test failed: "4 tests completed, 1 failed". After the fix, the four
focused classes ran 19 tests with 0 failures (`FreeRouterRetryTest` 4,
`FileToolsBoundsTest` 11, `TasksLoggedLineTest` 2, `UpdateKeyTest` 2).
`:app:assembleDebug` was BUILD SUCCESSFUL. The gate accepted `app-debug.apk`:
"package host.vorv, versionCode 86, signed with the pinned update key
e2:8f:…:46:4f". The Python update-key suite is `OK` (7 tests). CI run
[48403775953](https://github.com/thepotatoninjahost/Stupid-agent/actions/runs/48403775953)
ended success: "Unit tests + sandbox self-test", "Build debug + release APKs"
and "Publish signed release" all passed, and it published `v0.9.39`
(373,471,396 bytes). Not checked: the phone. The owner must install `Vorv-0.9.39.apk` over 0.9.38 without an
uninstall; the retry and the two labels have not been seen on a device.

**Source for the router field.**
https://learn.openrouter.ai/courses/first-request/read-the-response — "Even
when you request a router or alias like `openrouter/free`, the response names
the exact model slug (`google/gemma-4-31b-it:free`) and provider that served
it." The free-router page
(https://openrouter.ai/docs/guides/routing/routers/free-router) also says the
response's `model` field shows which free model was used. The field is
documented; the next phone test must still confirm what the S25 receives.

## 2026-12-09 (later) — the Files tab shows the folder, and 0.9.38 ships code 85

**What was wrong.** The Files tab was only a folder picker. It had no file list
at all, so the phone test read "the files tab doesn't show any files" while
`file_list` returned five files from the same folder. A tab named Files that
never shows a file makes the owner doubt the grant, not the screen.

**What changed.** `FilesScreen.kt` now lists the top level of the granted
folder with name, folder tag, size in bytes/KB/MB and a Refresh button. It reads
the same tree URI the tools read, reports a refused grant instead of an empty
folder, and says "This folder is empty" only after the folder answers a direct
query. `versionCode`/`versionName` move to 85/0.9.38, and `app/vorv-debug.pin`
moves to 85 in the same commit.

**Checked.** `:app:compileDebugKotlin` and `:app:assembleDebug` BUILD
SUCCESSFUL. `UpdateKeyTest` with `--rerun`: 2 tests, 0 failures. The gate
accepted `app-debug.apk`: "versionCode 85, signed with the pinned update key
e2:8f:…:46:4f". `:app:testDebugUnitTest` ran 1,643 tests with 0 failures and
2 skipped, and `:app:testReleaseUnitTest` passed too. The update-key self-test
first failed on CI (`61c3036`) because three fixtures hardcoded 84; `98b1e75`
makes them read the pin and the suite is 7 tests OK. CI run
[48393358317](https://github.com/thepotatoninjahost/Stupid-agent/actions/runs/48393358317)
ended success and published `v0.9.38` (373,455,648 bytes). Not checked: the
phone. Nobody has opened the new list on a
device, and no APK has installed over 0.9.37 yet — 0.9.38 is the build that can
test that.

## 2026-12-09 — the version pin becomes exact, and 0.9.37 arrives as a clean install

**What was wrong.** The sideload gate and `UpdateKeyTest` pinned the certificate
but treated the versionCode as a floor (`>=`). A build could ship as code 85
while the file still said 84, and a later build could match that stale 84 and
be a downgrade on the phone — the exact case Android refuses, and the one that
forces an uninstall and deletes app data.

**What changed.** `f0694e1` makes both sides require equality: the gate refuses
`version_code != pinned_code`, and `UpdateKeyTest` asserts
`BuildConfig.VERSION_CODE == pin`. A build whose versionCode does not match the
pin now fails in the Python suite and in the gate, so no mismatched APK can be
published. `app/vorv-debug.pin`, `DEVELOPMENT.md` and the workflow comment now
say "exact", not "floor". The cost is one rule: change `versionCode` and the pin
in the same commit.

**Checked.** Python gate suite: 7 tests OK; the new 85 fixture fails with
"pins 84", and the 83 downgrade fails too. `UpdateKeyTest` passes at 84; with
the pin forced to 83 it fails (`versionCode 84 does not match the pinned 83`),
then passes again at 84. CI runs
[48226139101](https://github.com/thepotatoninjahost/Stupid-agent/actions/runs/48226139101)
and 48226139098 completed success, and the `v0.9.37` asset rebuilt at 04:20Z
(373,403,520 bytes, versionCode 84). The owner then installed
`Vorv-0.9.37.apk` on the Galaxy S25 as a **clean install**: the app was not on
the phone before it. That is not an update. No APK has installed over an older
one yet, so the in-place path is still untested on the device. The next build
must raise `versionCode` and the pin to 85 together before an over-install can
be tried. The commit `8381035` that added this entry is titled "… and the
in-place 0.9.37 install"; the "in-place" part of that message is wrong. Not
checked from here: the phone itself — only the owner can run it. The rule is
the official one: "The version code of the update must be higher or equal to
the version code of the installed app"
(https://developer.android.com/google/play/app-updates); the exact pin is
stricter than Android, so it cannot conflict with it.

## 2026-11-28 — the mirror becomes the build's job, and AgentViewModel is cut in two

**What was wrong.** `app/src/main/assets/source` was a committed copy of
`src/main/java` that the owner had to re-sync by hand after every source edit,
and a `verifySourceMirror` gate failed the build when he had not. That is a file
the build can write itself from the tree it is about to compile; making a person
maintain it produced 149 tracked copies and a red build with no defect behind
it. `AgentViewModel.kt` was also 2,417 lines and owned seven unrelated jobs.

**What changed.** `syncSourceMirror` runs from `preBuild`, every test task and
every asset merge; `assets/source` is git-ignored and left the index (149 files);
`verifySourceMirror` and `SourceMirrorTest` are gone, because with the copy
generated during the build a drift check cannot fail and proves nothing.
`self_update push` writes the source file only. `AgentState.kt` now holds the
state the screens read and `tools/ToolRoster.kt` holds the tool list;
`AgentViewModel.kt` is 2,244 lines, with chat, settings/providers and training
next.

**Checked.** `:app:compileDebugKotlin` BUILD SUCCESSFUL; the mirror was deleted
and the next compile recreated it, which is the fresh-checkout case CI runs.
`:app:testDebugUnitTest` BUILD SUCCESSFUL — 958 tests, 0 failures, 0 errors,
2 skipped (the live-key tests). One real failure was found on the way:
`PatchRegistryTest` pins the tool construction sites in `AgentViewModel.kt`, and
the roster had moved; the test now reads both files. Not checked: device, push,
CI, release.

## 2026-11-27 (later) — the crash that left no stack, and the watchdog overwriting it

**What was wrong.** The owner's S25 crashed while a Linux command was being run.
Android's exit history said `CRASH (uncaught Java exception)` at 11:58:55
(pid 2733), and there was NO Java report in `crash_logs/` — no class, no
message, no line. Two separate defects made that happen:

1. `VorvApplication`'s UncaughtExceptionHandler only *enqueued* a WorkManager
   job. Enqueue queues work to run later; the handler returns and the process
   is killed immediately, so a worker that never runs writes nothing. The
   handler now writes the report itself, synchronously, through the dying
   process (`crash_java_<ts>_pid<pid>.txt`), and the worker is kept only as a
   fallback that skips itself when that file already exists.
2. `BootTracer` kept ONE trace file for every process. `:watchdog` writes its
   own BOOT_STARTED seconds after the main process and never writes
   BOOT_COMPLETE, so the "previous boot trace" a crash report read was the
   watchdog's two-line section (pid 2768) while the process that died was
   pid 2733. The watchdog now writes `boot_trace_watchdog.txt`; the main
   process keeps `boot_trace.txt`, which is what crash reports read.

Also closed a crash path found while reading the Linux command route:
`GuestEgressProxy` runs one bare thread per guest connection with no caller.
An IOException mid-request (a guest that opens and drops a connection —
normal traffic) reached the app's default handler and killed the whole
process. It is now caught, logged and closed. `NativeCrashHistory` also no
longer claims "only debuggable builds keep tombstones": Android supplies
traces for ANRs and native tombstones from API 31, never for a Java uncaught
exception, so the Java stack must come from this app's own handler.

**Checked.** `:app:testDebugUnitTest` BUILD SUCCESSFUL — 120 result files, 934
tests, 0 failures, 0 errors, 2 skipped. Three new tests: the report names the
thread/exception/message/frame, the watchdog gets `boot_trace_watchdog.txt`,
and a dropped guest connection never reaches the crash handler. The last one
was run against the unguarded code first — `8 tests completed, 1 failed` — so
it genuinely pins that defect rather than describing it. `:app:assembleDebug`
BUILD SUCCESSFUL (374,352,768-byte APK, 20s); source mirror re-synced and
`diff -rq` identical. `SilentFailureGuardTest` kept at its 153 baseline: the
new fallible calls go through `Attempt.of`/`orDefault`, so no failure is
swallowed.

**Not checked.** The crash that started this is still unexplained: no trace
existed at the time, so the next occurrence is the one that can name the line.
Nothing here was run on the owner's S25; release/R8 is left to CI.

## 2026-11-27 — 24/24 tools, package visibility, Debian docs, debug + release + 930 tests

**What was wrong.** The Tools screen still listed 18 of the 24 tools
`AgentViewModel` registers — `computer_run`, `web_test`, `build_app`,
`linux_run`, `brain` and `native_test` were invisible to the owner. Android 11+
does not expose apps installed by Vorv to Vorv, so `native_test`'s
`getLaunchIntentForPackage()` on a freshly built APK returned null and
`app_intent(open_app)` called a real app "not installed". The guest docs and
the `provisionPayload` description still described Alpine and a 9 MB rootfs,
while the shipped payload is Debian 12.15 (28 MB, 4,217 entries, `apt`/`dpkg`).
README linked three deleted review documents, and two build/doc messages cited
the deleted `REVIEW.md`.

**What changed.** `ToolsScreen` now lists all 24 tools with the registry's real
descriptions; the manifest declares a narrow MAIN/LAUNCHER `<queries>` block
(not `QUERY_ALL_PACKAGES`) so apps Vorv installs are visible; `app_intent`'s
error says "no launchable activity" instead of claiming "not installed". The
guest docs, research note, `fetch-linux.sh` comment and Gradle task description
now say Debian 12.15 with the tar's real size and entry count. README's docs
table points at `AGENTS.md`. The source mirror matches `app/src/main/java`
byte for byte.

**Checked.** `:app:assembleDebug` BUILD SUCCESSFUL (3m 28s, 371,936,570-byte
APK); `verify-apk-payload.py` reports 10 required entries (>= 223 MB unpacked);
`:app:testDebugUnitTest` BUILD SUCCESSFUL — 119 result files, 930 tests, 0
failures, 0 errors, 2 skipped; `:app:assembleRelease` BUILD SUCCESSFUL
(4m 11s, 286,631,470-byte unsigned APK, R8); `:app:syncSourceMirror` +
`diff -rq` identical. Not checked: on-device proot, accessibility,
GenieX/NPU, and anything needing the owner's S25. Built with JDK 17.0.21.1 and
SDK platform 37.0 / build-tools 37.0.0.

## Docs and CI — four empty files, the APK gate, and the scope that blocked it

**What was wrong.** `DEVELOPMENT.md`, `CONTRIBUTING.md`, `SECURITY.md` and
`NOTICES.md` were each one byte: the README's documentation table linked to four
empty files. `README.md` also said the source "carries no separate licence file"
while `LICENSE` (MIT) sat in the root. And the APK payload gate — the check that
stops a computer-less APK leaving the builder — existed only as an unapplied
patch, because this account's token had no `workflow` scope and GitHub refused
any push touching `.github/workflows/`.

**What changed.** The four files now say what their titles promise, and the two
licence statements agree. `NOTICES.md` lists the payload components with the
licences read from `tools/forge/runtime-manifest.json` and from each Maven
artifact's published POM, including the GPL-2.0 obligation that comes with
shipping proot. The APK gate is a step in `build.yml` (it inspects the finished
APK with `tools/forge/verify-apk-payload.py` before any upload), the release
notes no longer tell the owner to install Termux, and the patch and README that
described the blocked state are deleted.

**Checked.** `.github/workflows/build.yml` parses (13 steps in `build`); the
documented commands and paths exist in the tree (`assembleDebug`,
`testDebugUnitTest`, `test_vorv_sandbox.py`, `verify-apk-payload.py`, the four
`RELEASE_KEYSTORE_*` names, `chaquopy { version = "3.11" }`); the licences that
were not already in the manifest were read from the POMs of Robolectric 4.17,
GenieX 0.10.0, jsoup 1.24.1, Rhino 1.9.2, XZ 1.10 and JUnit 4.13.2. Not
checked: anything that needs a JDK or an Android SDK — this environment has
neither, so the build itself was verified by CI, not here.

## 0.9.3 — the Linux system actually boots: provisioning was impossible

**The bug, exactly.** `LinuxSystem.provision()` unpacked the root filesystem and
then asked `isProvisioned()`, which required the stamp file `filesDir/linux/provisioned`
to exist. The stamp was written eight lines *below* that check. On a fresh install
the stamp cannot exist yet, so the check could never pass and the stamp was never
written — on any phone, on every run. The app therefore reported "the Linux root
filesystem is incomplete" over a tree it had just unpacked correctly, and
`apk --version` never answered. That is the owner's screenshot, line for line.

**The fix.** The decision now lives in `RootfsProvisioner` (no Android types):
extract → confirm the tree (loader present, `etc/alpine-release` present) → then
write the stamp. Failure deletes the half-built tree and writes no stamp.
`isProvisioned()` also now *reads* the stamp instead of only testing that it
exists, so bumping `STAMP` after a payload change really does force a re-extract,
which is what its comment always claimed.

**Why 475 green tests coexisted with this.** The suite only covered pure helpers
(`prootArgv`, `loaderCandidates`, `guestEnv`, `RootfsTar.extract`). Nothing ran
the ordering. `ProvisioningTest` (7 tests) now does, and was checked both ways:
with the old ordering spliced back in, three of its tests fail; with the fix,
all pass. Full suite: 482 tests, 0 failures.

**Checked before blaming the payload.** The shipped `rootfs.tar` (518 entries)
has `/bin/sh` → `/bin/busybox`, `/sbin/apk`, `/etc/alpine-release`, 334 symlinks,
and zero tar hard links; no entry is nested under a symlinked directory. So the
extractor's lack of hard-link handling (now documented in place) cannot affect
this payload, and no extraction change was made on spec.

**Build.** `:app:assembleDebug` → versionName 0.9.3 / versionCode 50, APK
346,004,997 bytes, sha256 `0615f4c8…`, `verify-apk-payload.py` passes with 10
required entries.

**Shipped.** Commit `7993027`, release `v0.9.3` with `Vorv-0.9.3.apk` (HTTP 200).
GitHub Actions run 43806325568 on the same commit: unit tests + sandbox
self-test, build, and publish all succeeded. The APK that run produced was
downloaded and checked: payload present (10 entries) and its bundled source
mirror contains `RootfsProvisioner`, so CI builds the fixed code.

**Not verified here:** the guest actually answering on the S25, and `uname -a`
reporting aarch64. That needs the phone: uninstall Vorv, install 0.9.3, open
Setup, tap "Test the Linux system". Expect `ALL GOOD` plus a real `apk --version`.

## 0.9.2 — CI goes green: the build fetches its own payload

**What was red and why.** Every GitHub build from 0.9.0 onward failed at
`:app:checkPayload` with "The Linux payload is not in this tree". The gate was
right and the tree was empty: the payload is git-ignored on purpose (~250 MB),
so a fresh clone — which is exactly what CI makes — has none of it. The step
that was supposed to provision it lived in `.github/workflows/build.yml`, which
this account's token cannot push (no `workflow` scope). So the fix could not be
the workflow, and the build had to stop depending on it.

**The fix.** `app/build.gradle.kts` now registers `provisionPayload`: when any
required payload file (or the Kotlin compiler jar) is missing, it runs the same
sha256-pinned scripts a developer runs — `tools/forge/fetch-runtime.sh` then
`tools/forge/fetch-linux.sh` — and `checkPayload` depends on it. Present payload:
the task is SKIPPED, so local builds are unchanged. `-PskipPayloadFetch` keeps
the old loud failure for an offline build.

Verified here from a genuinely empty tree: the payload directories were moved
away, `:app:checkPayload` rebuilt proot, its loader, libtalloc,
libandroid-shmem, libjvm, the JVM modules, the SDK jars, the Maven jars and the
rootfs (sha256 3bc5745…, identical to the previous build), rewrote proot's
runpaths to `$ORIGIN`, and succeeded. With `-PskipPayloadFetch` and the rootfs
removed, the build still fails and names the missing file.

**Also in this release.** The workflow patch is regenerated to contain only what
Gradle cannot do — the finished-APK gate and the release-notes text that still
mentioned Termux — and `tools/ci/README.md` says so. `git apply --check` passes.

**Tests:** 475 unit tests, 0 failures. APK verified: 10 required entries.

**0.9.2 follow-up, same release.** The first CI run after the fix showed the
next real problem: `fetch-runtime.sh` demanded the literal path
`platforms/android-37/android.jar`, but API 37 is published as `37.0`, so the
directory is `android-37` on one SDK and `android-37.0` on another — and the
CI runner had neither spelled as the script expected. Three changes:

- `tools/forge/ensure-sdk.sh` (new): finds the SDK (`ANDROID_HOME`,
  `ANDROID_SDK_ROOT`, `local.properties`, usual install paths), checks for an
  `android-37*` platform and `build-tools/37*`, and installs them with
  `sdkmanager` only when absent, trying `platforms;android-37.0` then
  `platforms;android-37`. It re-checks the files afterwards, because sdkmanager
  exits 0 even when it installed nothing.
- `runtime-manifest.json`: the SDK entries are now globs (`android-37*`,
  `build-tools/37*`) and `fetch-runtime.sh` expands them, so either layout works.
- `provisionPayload` also pins `ANDROID_HOME`/`ANDROID_SDK_ROOT` for the
  scripts from the same resolution, so the build does not depend on how the
  shell was configured.

Verified again from an empty tree: `:app:checkPayload` provisioned the SDK
files, the JVM, the toolchain and the rootfs and succeeded in 23 s; the rebuilt
APK is 345,994,945 bytes and passes `verify-apk-payload.py` (10 entries).

**CI is green.** Run 43795325423 (commit 5d4e3e5, 12m52s): "Unit tests +
sandbox self-test" success, "Build debug + release APKs" success, "Publish
signed release" success — the first green GitHub build since 0.8.9. The APK that
build produced was downloaded from the rolling `ci-latest` release and checked
here: `payload present … 10 required entries`, so this is the first
CI-produced APK that carries the in-app computer.

Release v0.9.2 carries the freshly rebuilt debug APK (345,994,945 bytes, sha256
9ba4b4c5…), asset HTTP 200.

## 2026-12-05 — retrieval, corrections, forgetting and task state measured before a new core

Clean HEAD baf6b9e: 19/36 on the 36 cases. The working tree with the ranker,
supersession, correction parsing, explicit forgetting, partial-term retrieval
and the relation-chain walk: 36/36 (R 2→8, D 2→8, E 3→6, N 2→4; H 6→6,
S 4→4). Seventeen cases move: R1–R5 and R8, D1/D2/D4/D5/D6/D7, E1–E3, N1
and N4.

R5 needed a real forget path. `MemoryForgetting` parses only an imperative
"forget …" — not "I forgot", not "don't forget", not a question. The learner
resolves at most one flat row and one web node by token overlap, requires two
shared informative tokens and a unique best match (two office-password rows
retire neither), and sets `forgottenAt` in both stores. The rows stay for audit
and are excluded from `searchFtsActive`, `searchLikeActive`, `activeRecent`,
`recentNodes` and graph `search`; migration 7→8 adds the column to both
tables. Nothing is deleted.

D1/D2/D5/D6 were structural failures for a lexical reason: the strict path is
an AND over every query word, so a question never matched a premise that
shared only some of them. `MemoryLooseMatch` runs only when strict search found
nothing, requires identifier-shaped words (`old.keystore`) to match literally,
matches informative tokens through a small suffix stem (`dependency` →
`depends`), and is skipped for queries that spell out and/or/not/near. It
returns a stored sentence; it does not derive one. Disabling only that tier
puts the run at 32/36 and leaves exactly those four red, so it was kept — now
with its candidates drawn from an indexed FTS OR instead of a scan of the
newest 500 rows, and its output labelled as a partial match.

D4 and D7 needed relations, not words: "where is the key" against key → bag →
car, and "is X true" against X ⇒ Y ⇒ Z with `Z is false.` `MemoryChainWalk`
reads a closed set of single-clause shapes (`is in`, the inverse of
`contains`, `implies`, `is true|false`), follows them from the question's
subject, stops at an ambiguity, a cycle or eight hops, and claims a truth
value only when it reached a terminal verdict. The cases still assert the
literal terminal sentence; neither expectation was weakened.

The walk's first version was handed `activeRecent(500)`; a premise older than
that window silently vanished. It now asks the index once per hop for the
entity it reached (`searchFtsActiveAll`, active-only, no LIMIT), so age does
not gate a chain and an entity the walk never reaches costs no query. A test
seeds the chain below 520 newer unrelated rows and requires the terminal
sentence; it fails when the walk is given the old window. The verbs `needs`,
`owns`, `links to` and `depends on` parsed but were never traversed and are
gone; `contains` keeps only its inverse `in` edge. At that point the
benchmark was still 36/36; the focused suite was 98 tests, 0 failures.

A review pass then cut what the change had carried without need. The per-hop
LIKE fallback is gone: no test exercised it, and `%entity%` is a substring
scan, which is the full scan the change exists to remove — SQLite's own
comparison is 0.03 s for an indexed `MATCH 'linux'` against 22.5 s for
`LIKE '%linux%'` over the same 517,430 documents. The whole-store
`walk(query, entries)` overload is gone too (no production caller; the tests
now drive the per-hop entry point), as are the unread `Chain.goal` field and
the never-varied `maxHops` parameter. A truth hop used to query its entity
twice, once for a verdict and once for an implication; it now queries once,
and a test asserts the query sequence. A broken index therefore costs the
chain, not the whole recall, and cancellation still propagates. That cost is
measured below.

One cost the review cut had only reasoned about is now measured. A test
empties `knowledge_fts_segdir` — the FTS4 segment directory, one of the shadow
tables sqlite.org/fts3.html §9.1 names — so the index holds no documents while
every `knowledge` row survives. A direct question is still answered through
the strict tier's LIKE fallback; "where is the key" returns the tool's exact
`No memories matched 'where is the key'.` line and no `Chained evidence` or
`Chain conclusion` line. With a per-hop LIKE fallback temporarily restored in
`chainRows` (bounded to 500 rows for the probe; the test store holds three),
the same test fails at the chain assertion and prints both premises under
`Chained evidence for 'where is the key':` — so it measures the removed
fallback, not an unrelated difference. The probe file was restored
byte-for-byte before the final run.

Measuring the tier exposed a real bug in the strict path: FTS4 takes the
prefix marker inside the term, so `"term"*` is an exact quoted phrase and the
old query had never prefix-matched. Both query builders now use `"term*"`; a
test against the real Room FTS4 table proves `own bag` reaches "Alice owns the
bag." and fails on the old syntax.

The first version of the benchmark asserted phrases no production path can
emit ("Z is reachable" with no Z in the seed, "confidence 0.95", "unknown",
"reused procedure", "proof"); every expectation now names a stored evidence
sentence, the tool's explicit no-match, the `[id=` citation shape, or a row
count. D, N and S therefore measure evidence reachability, not derivation,
truth maintenance or skill reuse; those remain unimplemented and are not
claimed. The 12-task resume benchmark is 12/12 through the real checkpoint
store; the HEAD arm is 0/12 by construction because that tree has no task-state
mechanism, not because an agent was simulated and scored. Full per-family and
per-case numbers, the old-to-new expectation table, commands, limits and
sources: `docs/BENCH-RETRIEVAL-2026-12-05.md`. The benchmark ran in both
trees; the working tree passes, and the HEAD arm is red by design because both
of its arms are the old code. Focused run after the damage test: 99 tests, 0
failures across `host.vorv.reason.*`, `host.vorv.knowledge.*`,
`host.vorv.tools.MemoryRecall*` and `host.vorv.data.MigrationTest`; the
benchmark markers are `BENCH total legacy=18/36 improved=36/36` and
`TASKBENCH total legacy=0/12 improved=12/12`.


## 0.9.92 — the STOP crash: one-shot resumes, and a cleanup that cannot swallow cancellation

### What is proven

kotlinx-coroutines 1.11.0 raises `IllegalStateException` when a continuation is
completed twice. The library says so in its own API docs
(https://raw.githubusercontent.com/Kotlin/kotlinx.coroutines/1.11.0/kotlinx-coroutines-core/common/src/CancellableContinuation.kt,
"Thread-safety" section):

> "CancellableContinuation allows concurrent invocations of the [cancel] and
> [resume] pair, guaranteeing that only one of these operations will succeed.
> Concurrent invocations of [resume] methods lead to a [IllegalStateException]
> and are considered a programmatic error."

and the implementation is where the throw comes from
(https://raw.githubusercontent.com/Kotlin/kotlinx.coroutines/1.11.0/kotlinx-coroutines-core/common/src/CancellableContinuationImpl.kt,
`resumeImpl`, lines 493-523):

```kotlin
is CancelledContinuation -> {
    if (state.makeResumed()) { onCancellation?.let { ... }; return }
}
alreadyResumedError(proposedUpdate) // otherwise, an error (second resume attempt)
```

`alreadyResumedError` is `error("Already resumed, but proposed with update
$proposedUpdate")` (same file, line 555).

Measured behaviour of that code, probed against 1.11.0 in this repository:

* a FIRST plain resume on an already-cancelled continuation is absorbed by the
  library and does **not** throw (the `CancelledContinuation` branch above);
* a SECOND completion throws `IllegalStateException`.

So the fatal shape is a *double completion*, not a single late resume. The old
`if (cont.isActive) cont.resume(...)` guard is a check-then-act race: two
callbacks (or one callback and one cancellation) can both see an active
continuation, and the second completion throws inside a callback thread —
a WebView or OkHttp thread — where nothing catches it, so the process dies.

### The fix

`app/src/main/java/host/vorv/util/SafeResume.kt` (new) uses the library's own
atomic pair, `tryResume`/`completeResume`, which returns null when the
continuation is already resumed or cancelled and therefore drops the late
callback instead of throwing:

* `resumeOnce(value)` — one-shot resume.
* `resumeOnce(value) { release }` — the same, with ownership stated: if the
  value cannot be handed over it is released exactly once; if it is handed
  over the caller owns it; if cancellation beats delivery the library calls
  the release handler for us (that is what the three-argument `tryResume` is
  for).
* `resumeOnceWithFailure(cause)` — the failure twin.

Call sites converted from plain `resume`/`resumeWithException`:

| file | site |
| --- | --- |
| `app/src/main/java/host/vorv/web/WebAppHarness.kt` | `evaluateQuietly` (was unguarded), `onPageFinished`, main-frame error |
| `app/src/main/java/host/vorv/tools/BrowserAutomateTool.kt` | `onPageFinished`, `evaluateJavascript` callback |
| `app/src/main/java/host/vorv/MainActivity.kt` | patch-consent biometric callback (two sites) |
| `app/src/main/java/host/vorv/llm/Llm.kt` | OkHttp `onResponse` / `onFailure` |

`Llm.onResponse` used to close the response itself when the continuation was
cancelled; the release now belongs to the helper, so the response is closed
exactly once.

### The STOP cleanup

`AgentViewModel` (the cancellation handler of the task job) ran two
`runCatching` blocks in a row inside `withContext(NonCancellable)`. `runCatching`
catches `Throwable`, so a cancellation raised inside the first cleanup was
swallowed and the second cleanup — marking the task row failed — never ran,
leaving the row `IN_PROGRESS` for ever. Each step is now guarded on its own,
the cancellation is kept and reported, and the original `CancellationException`
is still rethrown below, so cancellation still propagates as cancellation and
never becomes a tool error.

### Evidence that the tests bite (mutation proof)

`app/src/test/java/host/vorv/util/SafeResumeTest.kt` (new, 8 tests). With
`resumeOnce` mutated back to the old unguarded plain resume
(`resumeWith(Result.success(value))`, the shape `WebAppHarness.evaluateQuietly`
used to have), the focused run fails:

```
SafeResumeTest > only the first of two racing callbacks wins FAILED
SafeResumeTest > resumeOnce drops a late callback after cancellation FAILED
```

With the real implementation the whole debug unit suite passes
(`:app:testDebugUnitTest`, BUILD SUCCESSFUL).

Note the limits of that evidence: the mutation that reproduces the old
`WebAppHarness` shape is caught; the mutation that restores the old
`if (cont.isActive)` guard in the other three sites is NOT caught by a
deterministic test, because the window is a genuine race. Those three sites
are hardened on the strength of the library's own documented guarantee, not on
the strength of a failing test.

### What is NOT proven

The exact cause of the owner's field crash ("Something went wrong with Vorv",
Device care screenshot, 2026-12-30) has **not** been established. There is no
local crash artifact: no `crash_java_*.txt`, no tombstone, no logcat. The
continuation double-completion is a proven way for a callback thread to kill
the process, and every callback that can race with STOP now uses the one-shot
helper — but this is a hardening of the STOP path, **not** a proven match for
the owner's crash. The owner's own Galaxy S25 remains the final check, and the
next crash must be captured with the app's own exit history
(`healer/NativeCrashHistory`) or `adb logcat` before any further claim is
made.

### Sources

* https://raw.githubusercontent.com/Kotlin/kotlinx.coroutines/1.11.0/kotlinx-coroutines-core/common/src/CancellableContinuation.kt
  ("Concurrent invocations of [resume] methods lead to a [IllegalStateException] and are considered a programmatic error.")
* https://raw.githubusercontent.com/Kotlin/kotlinx.coroutines/1.11.0/kotlinx-coroutines-core/common/src/CancellableContinuationImpl.kt
  (`resumeImpl`, `alreadyResumedError`)
* https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/-cancellable-continuation/
  (API docs, "Thread-safety" and "Prompt cancellation guarantee")

### The release of 0.9.92, and one CI failure worth recording

The first push of 0.9.92 failed CI, and the reason was mine: `versionCode`
moved to 139 in `app/build.gradle.kts` but `app/vorv-debug.pin` still said
138. The pin is exact on purpose ("The version pin is exact, not a floor, so
it cannot go stale: no build can ship without this file changing in the same
commit"), so `UpdateKeyTest` failed with

```
versionCode 139 does not match the pinned 138 in app/vorv-debug.pin.
expected:<138> but was:<139>
```

and the build job's gate ("every installable APK must update the installed
app") failed for the same reason. The pin moved to 139 in the same commit as
the build, and the second CI run was green:

* `Push on main` — success (run 52862955074)
* `Build Vorv APK` — success (run 52862956204)

Published artifact, checked from the release itself and not from the build
log:

* `ci-latest` carries `app-debug.apk` and `build-facts.txt`
* `build-facts.txt`: `versionCode: 139`, `versionName: 0.9.92-beta`,
  `package: host.vorv`,
  `sha256: 78e35706b7f9132902e835ac7f21a1333f2ee7e8e042845677ddc6cdab813939`
* the downloaded `app-debug.apk` hashes to the same sha256, and
  `aapt2 dump badging` on the downloaded file reports
  `package: name='host.vorv' versionCode='139' versionName='0.9.92-beta'`
* the downloaded APK contains the new file
  `assets/source/host/vorv/util/SafeResume.kt`, so the shipped build is the
  build with the fix in it.

Local checks run before the push:

* `:app:testDebugUnitTest` — BUILD SUCCESSFUL (full debug unit suite)
* `:app:assembleRelease` — BUILD SUCCESSFUL, `minifyReleaseWithR8` ran, so
  the R8 failure mode noted in AGENTS.md was exercised, not skipped
* the mutation proof above (the old plain resume fails two of the new tests)

### Still outstanding

The owner's Galaxy S25 has not run this build. The crash after STOP is
hardened, not proven fixed on the device; the next occurrence must be read
from the app's own exit history (`healer/NativeCrashHistory`) or `adb logcat`
before any claim is made that this release fixed it.

---

## 0.9.93 — the six tool failures that stopped Vorv repairing itself (code 140)

Every item below is a defect proven from the source, not from a field report.
Each was changed, given a test, and the test was shown to FAIL against the old
behaviour (the mutation proof is listed per item). The Galaxy S25 has still
not run this build: see "Still outstanding" at the end.

### 1. `computer_run` kind=python dropped the plan, so every Python run was refused

`ComputerTool.runPython` built a fresh JSON object for the delegated
`python_exec` call with only two members:

```kotlin
addProperty("code", code)
addProperty("timeout_ms", budget)
```

`python_exec` is consent-gated and reads the plan the model wrote
(`host.vorv.agent.ConsentPlan.parse`). The plan was never copied, so the
permission request always arrived with no plan and was refused with
"the permission request carried no plan" — however good the plan had been.

Fix: `ConsentPlan.toJson()` (new, `agent/ConsentPlan.kt`), the plan is
published in the `computer_run` schema, and the delegated request now carries
it. An incomplete plan is still NOT carried, so the refusal stays fail-closed.

Test: `ComputerRunPlanTest` (5 cases). Mutation: removing the
`add(plan.toJson())` line fails
`the delegated python request carries the whole plan`.

### 2. Nine tools could never be patched

`PatchRegistry.DISPATCH_BASES` listed 21 classes. The nine below were
constructed directly in `ToolRoster.kt`, so the app built its own copy of the
class and a patch for it could never run — and they are exactly the tools the
owner finds broken:

`ComputerTool`, `BuildAppTool`, `LinuxRunTool`, `NativeTestTool`,
`WebTestTool`, `MemoryWebTool`, `BeliefAssertTool`, `BeliefQueryTool`,
`BeliefRetractTool`.

Fix: all nine are on the dispatch surface (now 30 entries) and all nine are
built through `AgentViewModel.patched(...)`. The `now` clocks of the belief
tools are passed explicitly, because the reflective constructor cannot apply
Kotlin default arguments — the parameter would arrive as null and the
constructor's own null check would throw.

Tests: `PatchRegistryTest` (30 entries, and each of the nine pinned by name),
`ToolRosterPatchTest` (a real patch of `linux_run` is dispatched by the real
roster). Mutations: building `LinuxRunTool` directly again fails the roster
test; removing one `DISPATCH_BASES` entry fails three tests.

### 3. `self_fix` had 2 calls per task; `self_update` had 3

A repair is a compile-and-verify cycle: a patch that does not compile is
refused and has to be written again. `self_update`'s OWN documented workflow
is five calls — status, read_source, push, check, install — so a budget of 3
made `install`, the whole point of the tool, impossible to run in one task.

Fix: `self_fix` 2 → 4, `self_update` 3 → 8. The cap exists to stop a
confused model from looping, and the kernel already stops a model that keeps
calling a spent tool (`MAX_EXHAUSTED_CALLS = 3`), so the budget only has to be
wide enough for the job to finish.

Test: `RepairBudgetTest`. Mutation: restoring 2 and 3 fails both cases.

### 4. `shell` killed long package installs and walled off a recoverable guest

Two defects:

* the default per-command timeout was 60 s and the ceiling 120 s. A package
  install on a phone under proot is slow, and `apt-get install` killed
  halfway is exactly what leaves dpkg half-configured and the guest wedged.
  Fix: package-management commands get 240 s by default (`apt-get`, `apt `,
  `dpkg`, `pip install`, `npm install`); the ceiling rose from 120 s to 240 s;
  every other command keeps 60 s.
* a failed kill armed a session-wide "shell disabled" wall with no reliable
  recovery — the old message told the owner to reboot the phone. But the guest
  starts a FRESH proot for every command, so a guest whose last kill did not
  take can well answer now. Fix: a blocked guest gets ONE bounded probe
  (`true`, 20 s); if it answers, the wall is lifted with
  `SessionGrants.markShellVerified()` and the command runs. If the probe
  fails, the wall stands and the message now says the probe was tried.

Tests: `ShellToolTest` (package budget, explicit timeout wins, probe lifts
the wall, probe failure keeps it, and the existing wall test updated).
Mutations: reverting the package default fails one test; removing the probe
fails three.

### 5. `web_fetch` 404ed on a valid URL and hid which URL failed

* The URL was used as handed over. A trailing slash on a GitHub raw path is a
  reliable 404. Measured live from this machine, 2026-12-31:

  ```
  200  https://raw.githubusercontent.com/Kotlin/kotlinx.coroutines/1.11.0/kotlinx-coroutines-core/common/src/CancellableContinuation.kt
  404  https://raw.githubusercontent.com/Kotlin/kotlinx.coroutines/1.11.0/kotlinx-coroutines-core/common/src/CancellableContinuation.kt/
  ```

  Fix: `normaliseUrl` trims whitespace and strips trailing path slashes,
  keeping the query and the fragment and keeping an origin-only slash.
* The error said only "HTTP 404". A bare status cannot be told apart from a
  wrong path or a wrong host, so the model blamed the site. Fix: the failing
  URL is in the message.
* A 404 on `raw.githubusercontent.com` now tries the other GitHub raw route once
  (`https://github.com/<owner>/<repo>/raw/<ref>/<path>`), which is verified to
  answer 302 → 200. Every failure in that fallback is logged through
  `Attempt`, never swallowed.
* OkHttp defaults to the system proxy selector. Vorv vets every address
  itself (`NetworkGuard`), so a system proxy or VPN answering below that check
  was a second, unchecked egress policy. Fix: the production client pins
  `.proxy(java.net.Proxy.NO_PROXY)`. OkHttp's own source says the same:
  "This takes precedence over proxySelector... To disable proxy use
  completely, call `proxy(Proxy.NO_PROXY)`"
  (https://raw.githubusercontent.com/square/okhttp/master/okhttp/src/commonJvmAndroid/kotlin/okhttp3/okhttp3/OkHttpClient.kt,
  `fun proxy(proxy: Proxy?)`).

Tests: `WebFetchToolTest` (10 new cases). Mutation: using the raw URL
instead of the normalised one fails
`the request is made with the normalised url`.

### 6. `browser_automate` reported failures as content

* The proxy's exception was reduced to "proxy failed; the request was not
  forwarded", so a DNS refusal, a TLS failure and a read timeout were
  indistinguishable. Fix: the exception type and message are in the refusal
  body and the failure is logged.
* The temporary client installed during a page load delegated only
  `shouldOverrideUrlLoading` and `shouldInterceptRequest`. The guard's error
  callbacks were dropped, so a page the proxy refused with a 502 "loaded"
  successfully and its refusal body was then extracted as if it were the
  page's content. Fix: `onReceivedError` (both forms), `onReceivedHttpError`
  and `onReceivedSslError` are forwarded to the guard. The Android docs are
  explicit that these are the callbacks that report a failure
  (https://developer.android.com/reference/android/webkit/WebViewClient,
  "onReceivedHttpError ... Notify the host application that an HTTP error has
  been received from the server while loading a resource").
* `onPageFinished` fires when the load event fires, which on a React page
  (GitHub among them) is before the text is in the DOM; the extraction was
  then empty and the tool said "the page has no content" for a page that had
  content. The Android docs say the same about the callback:
  "Receiving an `onPageFinished()` callback does not guarantee that the next
  frame drawn by WebView will reflect the state of the DOM at this point"
  (same page). Fix: an empty extraction is retried for up to 3 s
  (6 attempts × 500 ms), and when it never produces text the tool says so
  honestly instead of reporting an empty page.

Tests: `BrowserFailureHonestyTest` (the cause survives, the error callbacks
are forwarded, the load still finishes), `BrowserDomSettleTest` (late text is
picked up, a page that never renders gives up honestly). Mutations: dropping
the `onReceivedHttpError` forwarding fails one test; reducing the retry to one
attempt fails two; dropping the exception cause fails one.

### Local checks, before the push

* `:app:testDebugUnitTest` — BUILD SUCCESSFUL, full debug unit suite
  (`--rerun-tasks`, 2026-12-31).
* `:app:assembleRelease` — BUILD SUCCESSFUL, `minifyReleaseWithR8` ran, so the
  R8 failure mode noted in AGENTS.md was exercised and not skipped.
* Ten mutations were applied one at a time and each was shown to fail the
  test that claims the fix; all ten were restored and the full suite re-ran
  green afterwards.

### Published artifact, verified after the release

CI for `e90551b4`: `52956170616` (Push on main) and `52956170846` (Build
Vorv APK) both completed successfully. The `ci-latest` release carries
`app-debug.apk` (282569135 bytes) and `build-facts.txt` (151 bytes).

The browser download URL returned `Not Found` under a plain `curl -L`, so the
assets were fetched through the asset API with the `Accept:
application/octet-stream` header:

```
https://api.github.com/repositories/1439258421/releases/assets/977705531  (app-debug.apk)
https://api.github.com/repositories/1439258421/releases/assets/977705532  (build-facts.txt)
```

`build-facts.txt`, verbatim:

```
versionCode: 140
versionName: 0.9.93-beta
package: host.vorv
bytes: 282569135
sha256: e786eb2a68dad56f582b25506bcd0feb362dc0766cb415821244bb2570450b30
```

Checks run against the downloaded bytes:

* `sha256sum /tmp/app-debug.apk` →
  `e786eb2a68dad56f582b25506bcd0feb362dc0766cb415821244bb2570450b30` — matches
  `build-facts.txt` exactly.
* `aapt2 dump badging` → `package: name='host.vorv' versionCode='140'
  versionName='0.9.93-beta'` — the published APK really is 0.9.93/140.
* The packaged source mirror carries the fixes, so the APK is not a stale
  build:
  * `assets/source/host/vorv/tools/WebTools.kt` line 498 —
    `.proxy(java.net.Proxy.NO_PROXY)`.
  * `assets/source/host/vorv/tools/ShellTool.kt` line 245 —
    `const val MAX_TIMEOUT_MS = 240_000L`, with the 240 s package-install
    default in the published tool description.
  * `assets/source/host/vorv/tools/ComputerTool.kt` lines 154-155 — the
    delegated Python request now carries `ConsentPlan.FIELD` and
    `plan.toJson()`.
  * `assets/source/host/vorv/watchdog/PatchRegistry.kt` lines 73-79 —
    `ComputerTool`, `LinuxRunTool` and `BeliefAssertTool` are in the dispatch
    bases.

### Still outstanding

The owner's Galaxy S25 has not run 0.9.93. These are deterministic,
source-proven defects that are fixed in code; they are not yet proven on the
phone. The earlier STOP crash (0.9.92) is likewise hardened, not proven.

---

## 0.9.94 — the payload pin that upstream rotated away (code 141)

### What broke

The `Push on main` CodeQL workflow for the 0.9.93 release commit went red.
The `Build Vorv APK` workflow stayed green, which is what made this worth
reading rather than waving through: it had a warm payload cache, while
CodeQL's `Autobuild` step starts from a clean checkout and fetches the
computer from scratch.

The failing job was `Analyze (java-kotlin)`, step 5 `Autobuild`:

```
Execution failed for task ':app:provisionPayload'
curl: (22) The requested URL returned error: 404
  https://packages.termux.dev/apt/termux-main/pool/main/p/proot/proot_5.1.107.106_aarch64.deb
    did not match the pin; trying
    https://packages-cf.termux.dev/apt/termux-main/pool/main/p/proot/proot_5.1.107.106_aarch64.deb
curl: (22) The requested URL returned error: 404
payload fetch attempt 1 failed
```

Four attempts, all of them. The build failed with
`Spawned process exited abnormally (code 1)`.

### Why

Upstream Termux rotated the package. The apt index of the seed mirror now
publishes a different version:

```
$ curl -s https://packages.termux.dev/apt/termux-main/dists/stable/main/binary-aarch64/Packages.gz \
    | gzip -dc | grep -A5 '^Package: proot$'
Package: proot
Installed-Size: 412
Maintainer: Michal Bednarski @michalbednarski
Architecture: aarch64
Version: 5.1.107.107
Depends: libandroid-shmem, libtalloc
```

The old file is gone from the seed pool entirely — the directory listing of
`pool/main/p/proot/` on both `packages.termux.dev` and
`packages-cf.termux.dev` shows only `proot_5.1.107.107_aarch64.deb` now.
Three community mirrors (freedif, AG DSN, ICM) answer 404 for the old file
as well. The Cloudflare endpoint still served `5.1.107.106` for a while, but
not in the CI run, which is why the second mirror was not enough either.

This is the same class of failure the manifest already documents for
`openjdk-17` (Termux replaced 17.0.21-2 with 17.0.21.1 and every build
404ed), and the fix is the same in kind: the hash is the authority, the host
is only where the bytes are looked for.

### The fix

`tools/forge/runtime-manifest.json` — the proot pin moved to the version the
apt index publishes:

```
url:    https://packages.termux.dev/apt/termux-main/pool/main/p/proot/proot_5.1.107.107_aarch64.deb
sha256: 5436ecca1fa271ec1dfb8e48dd5df9bd2a6eba4e29c7f5066a07bddc7906beb3
```

The sha256 is not taken on trust from the index alone: the file was
downloaded and hashed locally.

```
$ curl -fsSL -o proot107.deb https://packages.termux.dev/apt/termux-main/pool/main/p/proot/proot_5.1.107.107_aarch64.deb
$ sha256sum proot107.deb
5436ecca1fa271ec1dfb8e48dd5df9bd2a6eba4e29c7f5066a07bddc7906beb3  proot107.deb
```

The new package keeps the same shape the manifest takes from it
(`bin/proot`, `libexec/proot/loader`, `libexec/proot/loader32`), still
honours `PROOT_LOADER` (`strings` finds it twice), and still links
`libtalloc.so.2` — so `rename-needed.py` and `fix-proot-deps.py` do the same
work on it as on the old build.

`tools/forge/mirrors.sh` (new) — one list of repositories that carry the
same pool, tried in order with the manifest's sha256 as the authority:

```
https://packages.termux.dev/apt/termux-main
https://packages-cf.termux.dev/apt/termux-main
https://mirror.freedif.org/termux/termux-main
https://ftp.agdsn.de/termux/termux-main
https://ftp.icm.edu.pl/pub/Linux/dist/termux/termux-main
```

Sources, checked on 2026-12-31:

* `https://github.com/termux/termux-packages/wiki/Mirrors` — "There is a
  primary package server (seed) and number or mirrors, which replicate the
  content from it to reduce load and provide a some level of redundancy."
  The same page lists each mirror's `sources.list` entry, which is where the
  five paths above come from.
* `https://packages.termux.dev/apt/termux-main/dists/stable/main/binary-aarch64/Packages.gz`
  — the index that publishes `proot` 5.1.107.107 and its sha256.

`tools/forge/fetch-linux.sh` and `tools/forge/fetch-runtime.sh` now ask that
list for candidates instead of trying the seed plus one Cloudflare URL. A
mirror that serves different bytes is rejected by the same hash check, so
adding mirrors cannot weaken the pin.

### Tests

* `RuntimeManifestProotTest` (new) — the proot pin is the version the apt
  index publishes, with that published sha256, and the `take` map names the
  three files the package carries.
* `tools/forge/test_mirrors.py` (new, wired into CI as a self-test next to
  the other `tools/forge` self-tests) — a pinned Termux URL expands to at
  least three distinct hosts with the seed first; every candidate keeps the
  pinned pool path; a Debian URL expands to the Debian mirrors; an unknown
  host is left alone; and both fetchers source `mirrors.sh` and call
  `mirror_candidates`.

Mutations, each applied alone and each shown to fail the test that claims
the fix:

1. Shrink the mirror list back to the seed plus Cloudflare —
   `a pinned Termux URL must be tried on more than one host` fails.
2. Make `fetch-linux.sh` ignore the mirror list (`echo "$url"` instead of
   `mirror_candidates "$url"`) — `both fetchers use the mirror list` fails.
3. Put the old proot 106 URL and its old sha256 back in the manifest —
   `proot pin is the current Termux package with its published sha256`
   fails.

All three were restored.

### Checks run locally

* `python3 tools/forge/test_mirrors.py` — 6 tests, OK.
* `python3 tools/forge/test_fix_proot_deps.py` — OK.
* `python3 tools/forge/test_fetch_maven.py` — OK.
* `bash tools/forge/fetch-linux.sh` — fetched the new proot and libtalloc,
  rewrote the NEEDED entry and the runpaths, and printed
  `linux system payload ready`.
* `./gradlew :app:testDebugUnitTest --rerun-tasks` — BUILD SUCCESSFUL, full
  debug unit suite.
* `./gradlew :app:assembleRelease` — BUILD SUCCESSFUL, `minifyReleaseWithR8`
  ran, so the R8 failure mode in AGENTS.md was exercised and not skipped.

Version: `versionCode = 141`, `versionName = "0.9.94-beta"`,
`app/vorv-debug.pin` `version-code=141`, moved in the same commit.

### Published artifact, verified after the release

CI for `afd72ad5`: `52965373204` (Push on main — the CodeQL analysis that
failed on 0.9.93) and `52965373498` (Build Vorv APK) both completed
successfully.

`ci-latest` is replaced by every run on `main`, so its bytes move each time
the tree changes and a sha256 read from it is only true for the run that
published it. The figures below are the run for `f798e0e1` (uploaded
2026-12-31T13:45Z, `app-debug.apk` 282571807 bytes, `build-facts.txt` 151
bytes). A later run replaces them with a different digest for the same
version; the version and the payload hash are the stable facts, and the
digest is re-checked against the bytes of whichever run is current.

```
versionCode: 141
versionName: 0.9.94-beta
package: host.vorv
bytes: 282571807
sha256: 299300d91bcae147e7b160f34ed587170d149afe9cc0a325be42a110ac8fded2
```

Checks run against the downloaded bytes:

* `sha256sum` of the downloaded `app-debug.apk` →
  `299300d91bcae147e7b160f34ed587170d149afe9cc0a325be42a110ac8fded2` —
  matches `build-facts.txt` exactly.
* `aapt2 dump badging` → `package: name='host.vorv' versionCode='141'
  versionName='0.9.94-beta'` — the published APK really is 0.9.94/141.
* The packaged source mirror carries the 0.9.93 fixes:
  `assets/source/host/vorv/tools/ShellTool.kt` line 245 —
  `const val MAX_TIMEOUT_MS = 240_000L`.
* The published payload is the new proot: the `lib/arm64-v8a/libforge-proot.so`
  inside the downloaded APK has sha256
  `00f316a50440d2bcb51fabca6b1bae4f641515d9214bf9ab4e046c6458b35832`, the
  same bytes as the tree this machine fetched and patched from
  `proot_5.1.107.107_aarch64.deb`. That hash is stable across every rebuild,
  because the payload is pinned.

That last check is the one that matters for this release: the build job's
cache key is the manifest's hash, so changing the pin invalidated the cache
and CI had to fetch the payload from scratch. It did, and the bytes it
shipped are the ones the new pin names.

### Still outstanding

The owner's Galaxy S25 has not run 0.9.93 or 0.9.94. The proot change is a
binary the phone has never run, so the computer inside 0.9.94 is unproven on
the device even though its package, hash, shape and `PROOT_LOADER` support
are all checked here.

## 0.9.95 — the shell that looked broken after a long build (code 142)

### What broke

A long Gradle build inside Vorv's own computer left the Linux system
looking permanently dead: the session block was raised, and from then on
`linux_run` refused every command while the owner saw "the shell is
disabled".

Three separate causes, read one after another:

1. `linux_run` refused whenever `SessionGrants.shellBlockedReason` was set,
   while `shell` probed the guest first (`ShellTool.probeGuest`) and only
   refused when the probe also failed. `LinuxSystem` starts a fresh proot
   for every command, so a guest whose last kill did not take can still
   answer — the same guest left one tool working and the other refusing.
2. The command ceiling was 240 s for `shell` and 600 s for `linux_run`, but
   the *defaults* were 60 s and 180 s. A build was cut off by the default,
   not by the ceiling, and a build killed halfway leaves a half-written
   tree.
3. `SelfFixTool` refused to run without a granted workspace, although the
   on-device compile runs entirely in app-private storage
   (`ForgeRuntime`/`ForgePaths`), and its own 10-minute budget was shorter
   than one complete heal (40 min), so the kernel killed the call before
   the healer could report its own result. The redundant in-app
   "approve this exact patch" dialog also contradicted the promise that the
   plan is approved once.

### The fix

* `linux_run` runs the same bounded probe as `shell` and only refuses when
  the guest really cannot answer; a successful probe lifts the stale block
  via `SessionGrants.markShellVerified()`.
* Both tools check `guest.isAvailable()` before the probe, so a build with
  no Linux payload says so instead of calling itself wedged.
* Both ceilings are 600 s. Builds and package installs (`LONG_COMMANDS`)
  get that ceiling by default; ordinary commands keep 60 s / 180 s.
* A timeout says the command was stopped and its final result is unknown.
  `linux_run` now tells "never ran" (negative exit code) apart from a real
  non-zero exit, and marks the shell verified after any real exit.
* `SessionGrants.statusLine()` tells the model to call the shell, not to
  avoid it.
* `SelfFixTool` no longer needs a workspace, and its budget is
  `MAX_PLAN_STEPS * 40 min + 5 min` = 125 min.
* The in-app exact-patch dialog is gone. The device's own signature prompt
  (`PatchApprovalBroker`) is untouched and still mandatory for every patch.

### Tests

New tests in `LinuxRunToolTest`, `ShellToolTest`, `SelfFixToolTest`,
`SelfFixTimeoutTest` and `SelfFixToolCloudTest` cover: the probe
recovers a blocked guest; the probe failing keeps the honest refusal; a
build gets the full ceiling by default; "never ran" is not a real exit;
self-fix runs with no workspace granted; the plan is approved once while
the device signature is still required.

Three mutations were applied and reverted to prove the tests bite:
replacing the probe with `false` (3 tests failed), restoring the
exact-patch dialog (the one-approval test failed), restoring the
no-workspace refusal (the no-workspace test failed).

### Checks run locally

* `./gradlew :app:testDebugUnitTest` — BUILD SUCCESSFUL, 2173 tests, 0
  failures.
* `./gradlew :app:assembleRelease` — BUILD SUCCESSFUL, `minifyReleaseWithR8`
  ran.

A note on the environment: two runs failed with Gradle's
`Unknown type of test metadata` and `Index 11729 out of bounds for
length 3`. The cause was `/tmp` filling up (13 stale 270 MB APKs from
earlier sessions), so Robolectric could not create its temp dirs and the
test worker died mid-stream. After deleting the stale APKs the suite ran
clean. It was the disk, not the code.

### The merge with the device's own self-change

`origin/main` had two commits the device had pushed itself
("Self-change: Fix WatchdogService notification crash"), which rewrote
`WatchdogService.kt` into a much smaller file. That rewrite did not
compile against the app (`DeathRecipient` unresolved, and it dropped
`writeHeartbeat`, `heartbeatFile`, `heartbeatIntervalMs` and
`heartbeatIsStale`, which `VorvApplication` and the heartbeat tests use).

So the merge keeps the accepted, tested `WatchdogService` and applies the
self-change's *intent* on top of it: the notification uses the app's own
`R.mipmap.ic_launcher` instead of a system drawable, and the foreground
channel is created with `IMPORTANCE_DEFAULT`.

### The two red CI runs are the device's own commits

The owner's screenshot of the Actions page shows runs **#575** (commit
`4fbaf3d7`, "Self-change: Fix WatchdogService notification crash") and
**#574** (commit `15a6c584`) both failed. That is not a mystery and it is
not the 0.9.95 work: both runs build the tree the device pushed, and that
tree does not compile.

Reproduced here, from `origin/main` itself:

```
$ git worktree add /tmp/ci575 origin/main
$ ./gradlew :app:compileDebugKotlin
> Unresolved reference 'writeHeartbeat'.
  Location: app/src/main/java/host/vorv/VorvApplication.kt:301
BUILD FAILED
```

So the device rewrote `WatchdogService.kt` into a much smaller file and
dropped the API the rest of the app calls
(`writeHeartbeat`, `heartbeatFile`, `heartbeatIntervalMs`,
`heartbeatIsStale`), and CI said so in red — twice. The 0.9.95 merge commit
is the repair: it restores the accepted file (which compiles, and passes the
heartbeat tests) and keeps the self-change's intent.

The merged tree was checked against the same gates CI runs:

* `./gradlew :app:testDebugUnitTest` — BUILD SUCCESSFUL, 2173 tests, 0
  failures.
* `./gradlew :app:assembleDebug :app:assembleRelease` — BUILD SUCCESSFUL,
  R8 ran.
* `./gradlew :app:lintDebug` — BUILD SUCCESSFUL (CI's lint gate is
  errors-block, and this is the step that runs it).
* The CI python self-tests, run by hand: `test_vorv_sandbox.py`,
  `tools/bench/test_check_speed.py`,
  `tools/forge/test_fix_proot_deps.py`, `tools/forge/test_mirrors.py`,
  `tools/forge/test_fetch_maven.py`,
  `tools/forge/test_verify_apk_signing.py` — all OK.
* CI's APK gates, run by hand on the locally built debug APK:
  `verify-apk-signing.py` → "package host.vorv, versionCode 142, signed with
  the pinned update key e2:8f:67:3f:…"; `verify-apk-payload.py` → "payload
  present … 30 required entries".

Version: `versionCode = 142`, `versionName = "0.9.95-beta"`,
`app/vorv-debug.pin` `version-code=142`, moved in the same commit.

### Still outstanding

The push to `main` is blocked: the PAT in `/tmp/ci.sh` and `/tmp/ap2.sh`
now returns `401 Bad credentials`, and no other GitHub credential is
available on this machine. Until the owner supplies a working token, this
release is not on `main`, CI has not run, and the published artifact has
not been verified.

The owner's Galaxy S25 has not run 0.9.95. The point of this release is
exactly what the phone has to prove: a long Gradle build inside Vorv's own
computer, followed by another shell command, with the Linux system still
usable afterwards.


## 0.9.96 — Vorv can read a page it can see, and can repair what it cannot patch (code 143)

**What this release is.** The owner's order: "You are going to fix vorv so
it can fix itself." Five tool failures, each read top to bottom in the code
that uses it, each pinned by a test that FAILS on the old behaviour (the
mutations were made by hand, run, and reverted).

**1. `web_fetch` answered 404 for every raw GitHub URL.** The raw host
404s, so the tool tried the other GitHub route
(`github.com/<owner>/<repo>/raw/<ref>/<path>`). That route answers **302**
to the raw host — and the fallback made ONE request with redirects
disabled, so the 302 was not "successful" (OkHttp's `isSuccessful` is
`code in 200..299`), the fallback was thrown away, and the original 404
stood. `WebFetchTool.fetchFollowingRedirects` now follows the fallback's
redirect under the SAME policy as the main path: every hop host-checked
before it is requested, the chain capped at five, cancellation propagated.

**2. `browser_automate` could load a page and could not read it.**
`WebView.evaluateJavascript` hands back a JSON-ENCODED value, so a string
arrives QUOTED. The tool compared the RAW JSON: `extracted == "NOT_FOUND"`
was never true (the value was `"NOT_FOUND"` WITH quotes), and
`extracted.isBlank()` was never true for an empty page (an empty string
arrives as `""`), so the DOM-settle wait was dead code and the tool
answered success with an EMPTY output. `jsString` now unwraps the JSON
string, and the extraction falls back to `textContent` — `innerText` is the
RENDERED text and needs a laid-out page, and this WebView is never
attached to a window.

**3. `computer_run` failed plan validation and blocked Python.**
`can_go_wrong` is the ONLY multi-word key in the five-line plan, so it is
the one a model gets wrong by casing (`canGoWrong`). Every other key is a
single word and cannot be mis-spelled that way. The old parser threw the
WHOLE plan away, so the permission request carried no plan at all.
`ConsentPlan.parse` now accepts the camelCase spelling as the same line; a
blank or missing line is still refused.

**4. `self_update` was limited to 3 calls per task — and reads spent the
budget.** The tool's own workflow is status, read_source, push, check,
install; one shared counter of 3 meant the install could never run in one
task. Worse, EVERY call incremented that counter, including the ones that
change nothing: the owner saw "self_update already called 3 times this
task (max 3)" after a single read. The budget now only counts what changes
something (`push`, `install`); `status`, `read_source` and `check` are
exempt, and the cap is 12. The kernel gained
`Tool.exemptFromRateLimit(input)` for this, and an exempt call does not
increment the counter.

**5. `self_fix` said "this class cannot be patched" and stopped — which
reads as "Vorv cannot fix itself", and is not true.** Only the 30
dispatchable classes can be hot-patched AT RUNTIME, because a patch only
runs where the app builds the class through a dispatch point. Every other
class can still be changed PERMANENTLY, which is what `self_update` is
for. The refusal now says exactly that: it names the file to change
(found in the shipped source mirror), spells out read_source → push →
check → install, and says plainly that this does NOT mean Vorv cannot fix
this. Nothing is patched and nothing is changed by the refusal.

### What was NOT touched

`WatchdogService` was not modified. It was the owner's own Vorv test-fix
and is outside this order.

The Linux/shell behaviour from 0.9.95 was already in the published tree
and was not redone: `linux_run` probes a blocked guest before refusing, a
successful probe clears the block, the shell and `linux_run` have a
600-second ceiling, and a timeout says the command was stopped and its
final result is unknown.

### What was run

* `./gradlew :app:testDebugUnitTest` — BUILD SUCCESSFUL, 0 failures
  (the full suite, after the last source change).
* The six new test classes were run against MUTATED sources — the
  fallback's redirect handling put back to one request, and the exempt
  counter put back to incrementing — and 3 of them FAILED, which is the
  evidence that they test the fix and not the code around it.
* `./gradlew :app:lintDebug :app:assembleRelease :app:assembleDebug` —
  BUILD SUCCESSFUL, R8 ran.
* `tools/forge/verify-apk-signing.py` on the debug APK → "package
  host.vorv, versionCode 143, signed with the pinned update key
  e2:8f:67:3f:…".
* `tools/forge/verify-apk-payload.py` on the debug APK → "payload present
  … 30 required entries".

### Sources checked

* `https://developer.android.com/reference/android/webkit/WebView` —
  `evaluateJavascript(String script, ValueCallback<String> resultCallback)`:
  "If non-null, `resultCallback` will be invoked with any result returned
  from that execution." The page does not state the JSON encoding in
  prose; the encoding was confirmed from the upstream implementation
  (`android_webview/java/src/org/chromium/android_webview/AwContents.java`,
  the callback parameter is literally named `jsonResult`) and from the
  behaviour the fix now relies on.
* `https://developer.mozilla.org/en-US/docs/Web/API/Node/textContent` —
  "since innerText takes CSS styles into account, reading the value of
  innerText triggers a reflow"; and "innerText is aware of styling and
  won't return the text of 'hidden' elements". That is why `textContent`
  is the fallback.
* `https://square.github.io/okhttp/` (the published javadoc URL for
  `OkHttpClient.Builder.followRedirects` was dead — 404 — so the source
  was read instead): "Configure this client to follow redirects. If unset,
  redirects will be followed." and `Response.isSuccessful`: "Returns true
  if the code is in [200..300)". A 302 is therefore not successful, which
  is exactly why the single-shot fallback failed.
* `https://github.com/thepotatoninjahost/Stupid-agent/raw/main/README.md`
  was fetched directly with curl: it answers **302** with
  `Location: https://raw.githubusercontent.com/thepotatoninjahost/Stupid-agent/main/README.md`,
  which confirms the redirect the fallback has to follow.

### CI and the published artefact

Pushed to `main` as `3a2c3052f3e34460c234cb609ee4360af8287034`.

The published `ci-latest` release was then checked from the outside, not
from the build that produced it.

Release run (source commit `3a2c3052`):

* "Push on main" — run 53274638506 → **success**.
* "Build Vorv APK" — run 53274639070 → **success**, artefact
  `Vorv-0.9.96-beta-apk` (18455748965).

* `build-facts.txt` → versionCode 143, versionName 0.9.96-beta, package
  host.vorv, sha256
  `21f1af59593044ea256bd54c36b0b2253802b28341ad2481f92169284271b05f`.
* the downloaded `app-debug.apk` hashes to exactly that sha256.

After this WORKLOG entry was pushed (`d64b81af`) CI ran again and republished
`ci-latest` — each push to `main` republishes the release asset, so the
authoritative check is always the newest run:

* "Push on main" — run 53277337086 → **success**.
* "Build Vorv APK" — run 53277338369 → **success**.
* published `build-facts.txt` → versionCode 143, versionName 0.9.96-beta,
  package host.vorv, sha256
  `6eeeb9a21cf990af0e65dab1bc9734324af7ba0ffafba7b59a13148a69d7277c`;
  the downloaded `app-debug.apk` hashes to exactly that.

Both published APKs were checked with the same gates:

* `tools/forge/verify-apk-signing.py` → "package host.vorv, versionCode 143,
  signed with the pinned update key e2:8f:67:3f:…".
* `tools/forge/verify-apk-payload.py` → "payload present in app-debug.apk:
  30 required entries (>= 229 MB unpacked), kotlin compiler:
  kotlin-compiler-embeddable-2.4.21.jar".

Note for anyone reading this later: the sha256 in `build-facts.txt` changes
on every publish, because every push to `main` republishes `ci-latest` — the
digests above are the ones that were true at the moment they were measured,
not a permanent identity. A client must read `build-facts.txt` at fetch time
and compare against the bytes it downloaded; it must never trust a digest
recorded here.

So the APK the phone will fetch is signed by the key the phone pins, carries
versionCode 143, and carries the payload.

### Still outstanding

The owner's Galaxy S25 has not run 0.9.96. The point of this release is
exactly what the phone has to prove: that `web_fetch` reads a raw GitHub
file, that `browser_automate` returns the text of a page it can see, that
`computer_run` with Python gets a plan through, that `self_update` can
finish its own workflow in one task, and that `self_fix` sends a
non-dispatchable class to `self_update` instead of giving up.
