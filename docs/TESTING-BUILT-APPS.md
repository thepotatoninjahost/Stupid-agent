# Testing a built app — what is real, what is not

The question this file answers: when the agent says "the app works", was the
app actually opened and used, or did it just run unit tests?

## What runs today

`web_test(project, script)`:

1. the project folder is served over **loopback** (`LocalAppServer`, 127.0.0.1,
   OS-assigned port, closed when the test ends). Loopback rather than
   `file://` because `fetch`, ES modules, service workers and absolute paths
   only behave as they will for a user when served;
2. the page is loaded in a **real Chromium WebView** inside Vorv;
3. the model's script runs **inside the page**: it clicks, types, reads the
   DOM and asserts;
4. console JavaScript errors are collected for the whole run;
5. a PNG of the rendered page is written next to the project;
6. `WebVerdict` decides pass/fail by rule.

## The rules (a run fails when any of these hold)

- the script's answer could not be parsed,
- the script threw,
- **zero** checks ran,
- any check failed,
- the page logged a JavaScript error,
- the page itself reported `{"ok":false}` ("the page reported itself as not ok").

"No result" is never a pass. That rule exists precisely because a broken app
that reports nothing is how a broken app gets handed over.

## Verified here, and how

- `LocalAppServerTest` (8 tests): serving, nested paths, index fallback,
  content types, `no-store`, traversal refused in both raw and percent-encoded
  form, 404 names the path, close really stops the socket.
- `WebVerdictTest` (9 tests): pass case, escaped-string unwrap, failing check
  fails a page that claims `ok`, console error fails a clean run, empty checks
  fail, `null`/blank fails, thrown script reported, garbage rejected, report
  names each failing check.
- **Live**: a small todo app was written, served by `LocalAppServer`, opened in
  a real browser and exercised — typing, adding items, clicking an item to
  toggle it, and refusing an empty add. 7 of 7 in-page checks passed and the
  rendered page is what a user would see.

## The honest limit

`web_test` proves **web apps** (HTML/CSS/JS/PWA). Native Android apps have a
separate path (`BuildAppTool` → `NativeTestTool`, and the app-build tab
`AppJob.testOnPhone`):

- `PhoneBuilder` and the scaffold now build Kotlin, Java, resources, layouts,
  values and adaptive/PNG icons on the phone; `ResCompiler`/`ResTableWriter`
  pack the resource table and `d8`/the packaged JVM compile the code.
- `build_app` requires non-empty `steps` and always runs `native_test` on the
  exact built APK; it returns `BUILD OK` only when that phone test passed and
  `BUILD NOT PROVEN` when it failed.
- Driving another app's UI needs accessibility privileges. Vorv's manifest
  declares `.nativeapp.UiAutomationService` with `BIND_ACCESSIBILITY_SERVICE`;
  the user must switch on "Vorv app testing" in Android Settings →
  Accessibility. `native_test` refuses to run (and says why) while it is off.
- What is **not yet observed** is a complete build → install → launch → tap →
  assert run of a built native app on a phone (or on the emulator with the
  accessibility service enabled by hand). The JVM tests pin the builder,
  packaging and verdict rules; the full device drive remains the owner/phone
  check.

So the app must not claim a native Android build "tested" before that device
run passes; unit tests and a signed APK alone are not proof.

## Why unit tests are not enough on their own

Unit tests prove the logic in isolation. They cannot catch: a button wired to
the wrong handler, a missing `id`, a script that 404s, a page that throws on
load, or CSS that hides the content. Every one of those is invisible to a unit
test and obvious to `web_test`.
