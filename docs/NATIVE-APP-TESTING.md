> **Stale evidence — 27 December 2026.** The "Verified here" line below cites **0.9.65-beta**; the build ships **0.9.89-beta** (`app/build.gradle.kts:41`). The evidence here is 24 releases old (finding **A-226** in `docs/FINDINGS-TRIAGE.md`). The current review is `docs/REVIEW.md`.

# Testing a native Android app on the phone

## The path that now exists

```
write the app  →  build an APK  →  native_test  →  the user gets a working app
                                     │
                                     ├── installs through PackageInstaller (no root)
                                     ├── opens it with its real launcher intent
                                     ├── waits for it to be on screen
                                     ├── taps, types and asserts each step
                                     └── FAILs if any step fails or the app vanishes
```

## Why each part is the way it is

**PackageInstaller, not `pm install`.**
A normal install session is the only way a non-rooted app can install an APK,
and Android still shows its own install consent. An app that installed packages
silently would be malware-shaped; that consent stays.

**A real launch, not a reflection call.**
`getLaunchIntentForPackage` + `startActivity` is what the user's tap does. If
the activity is missing, misconfigured or crashes on start, this fails here
instead of on the user's home screen.

**AccessibilityService to see and touch.**
Reading another app's screen and clicking its buttons without root is exactly
what an accessibility service is for; Android offers nothing else. It is off
until the user turns on "Vorv app testing" in Settings → Accessibility, and
`native_test` refuses to run (and says why) while it is off. It is used only
while an app built here is under test.

**The app vanishing is a failure.**
After every step the foreground package is re-checked. If it is no longer the
app under test, the app crashed or was thrown out — recorded as a failure, not
skipped.

**No steps means no pass.**
Same rule as `web_test`: a run that verified nothing is reported as
`FAIL — nothing was verified`.

## Verified here

- `:app:compileDebugKotlin`, `:app:assembleDebug` and the JVM/emulator tests
  pass on the 0.9.65-beta tree; `app-debug.apk` contains the accessibility
  service `.nativeapp.UiAutomationService` with `BIND_ACCESSIBILITY_SERVICE`,
  its intent filter and config meta-data, and `REQUEST_INSTALL_PACKAGES`.
- The accessibility config XML is resource-linked into the APK (a malformed one
  fails the build).
- `NativeTestTool` refuses to run while the service is off and refuses a run
  with no steps; `BuildAppTool` requires steps and runs `NativeTestTool` on the
  exact APK, so `BUILD OK` means the phone test passed.
- The workspace now has an Android emulator (`emulator-5554`); the debug APK is
  installed and launched there as the final-sweep app check.

## Not verified here, and why

A complete `native_test` install → launch → read accessibility tree → tap run
against a separate built app has not been observed in this workspace. The
emulator is available, but the owner's S25 is the target device and the
accessibility grant plus a real app drive still need a device run on his phone
(or an emulator setup with the service enabled by hand). The code compiles,
the APK is correct, and the unit tests pin the rules; that full device run is
the last step.

## The remaining gap: building the APK on the phone

The APK ships an arm64 JVM payload (`libforge-java.so` + `libjvm.so`), `d8`,
and the resource compiler (`ResCompiler`, `ResTableWriter`, `BinaryXml`).
`AppScaffold`/`AppJob` generate Kotlin, layouts, values and adaptive/PNG
icons; `PhoneBuilder` compiles Kotlin/Java, dexes, packs resources and icons,
and refuses a source without `host.vorv.app.Main`. `build_app` requires
`steps` and always runs `native_test`; `AppJob.testOnPhone` is the app-build
tab path. Two honest routes remain:

1. **Build off-device, test on-device (works today).** A GitHub Actions
   workflow builds the APK on a real runner; the app downloads the artifact to
   its own computer and then `native_test` installs, opens and taps through it.
   The phone still does the part the user cares about — using the app.
2. **Build on-device (implemented, needs the phone to verify).** Unit tests
   cover the scaffold, resource table, icons, compile argv, packaging and
   launcher rules; a full on-device build → install → drive run has not been
   observed yet, so it is not promised beyond that.
