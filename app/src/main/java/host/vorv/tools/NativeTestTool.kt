package host.vorv.tools

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import host.vorv.computer.ComputerProbe
import host.vorv.nativeapp.AppInstaller
import host.vorv.nativeapp.UiAutomationService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * native_test — install an APK the agent built, open it, and tap through it.
 *
 * Same principle as web_test: an app is not "done" because code compiles. It is
 * done when it installs, launches, and the screens the user will touch behave.
 * Every step reports a check; any failed check, missing screen or crash is a
 * FAIL, and no steps means the run proves nothing.
 */
class NativeTestTool(private val appContext: Context) : Tool {

    override val name = "native_test"
    override val description =
        "Install an APK you built and actually use it: opens the app on the phone, taps and types " +
            "through the steps you give, and reports each step as pass or fail. Fails if the app " +
            "does not open, disappears (crashed), or a step cannot be performed. Requires the user " +
            "to have enabled 'Vorv app testing' in Settings > Accessibility. Always run this before " +
            "telling the user a native app is finished."

    /**
     * A-62: the installer's approval dialog is a person's to answer, so that
     * wait is added to the normal budget instead of being taken out of it.
     */
    override val timeoutMs: Long get() = 180_000L + AppInstaller.INSTALL_USER_ACTION_TIMEOUT_MS
    override val maxCallsPerTask: Int get() = 6

    override fun schema() = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            add("project", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "Project folder on the app's computer holding the built APK, e.g. 'todo'.")
            })
            add("apk", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "APK path inside the project, e.g. 'app.apk'.")
            })
            add("steps", JsonObject().apply {
                addProperty("type", "array")
                addProperty("description", "Ordered steps. Each is {op, text, into, timeout_ms} where op is " +
                    "assert_text | assert_not_text | click | type | wait_text | assert_screen.")
                add("items", JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("op", JsonObject().apply { addProperty("type", "string") })
                        add("text", JsonObject().apply { addProperty("type", "string") })
                        add("into", JsonObject().apply {
                            addProperty("type", "string")
                            addProperty("description", "For type: label or id of the field to fill.")
                        })
                        add("timeout_ms", JsonObject().apply { addProperty("type", "integer") })
                    })
                })
            })
            add("uninstall_after", JsonObject().apply { addProperty("type", "boolean") })
            // The owner reads these five lines before the app is installed.
            add(host.vorv.agent.ConsentPlan.FIELD, host.vorv.agent.ConsentPlan.schema())
        })
        add("required", JsonArray().apply {
            add("project"); add("apk"); add("steps"); add(host.vorv.agent.ConsentPlan.FIELD)
        })
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.Default) {
            val started = System.currentTimeMillis()
            val project = input.get("project")?.asString?.trim()?.trim('/')
                ?: return@withContext fail("project is required")
            val apkRel = input.get("apk")?.asString ?: return@withContext fail("apk is required")
            val steps = input.getAsJsonArray("steps")
                ?: return@withContext fail("steps is required")
            if (steps.size() == 0) {
                return@withContext fail(
                    "steps is empty, so this run would prove nothing. Nothing was installed or tested. " +
                        "Add at least one step and run it again.",
                )
            }
            // #144: the kernel cuts the call at the tool's timeout, so a step
            // list whose own budgets cannot fit is refused BEFORE installing
            // anything, instead of dying half-way through the app.
            val totalStepBudget = (0 until steps.size())
                .sumOf { stepBudgetMs(steps.get(it).asJsonObject) }
            stepsBudgetRefusal(steps.size(), totalStepBudget)?.let {
                return@withContext fail(it)
            }

            if (!UiAutomationService.isEnabled) {
                return@withContext fail(
                    "The user has not enabled 'Vorv app testing' in Settings > Accessibility, so there is " +
                        "no way to see or touch the app. Ask them to open Settings > Accessibility and turn " +
                        "it on, then run this again. Do not report the app as tested until then.",
                )
            }

            val home = ComputerProbe.home(appContext)
            val root = File(home.projectsDir, project).canonicalFile
            if (!root.path.startsWith(home.projectsDir.canonicalFile.path + File.separator)) {
                return@withContext fail("'$project' is not a project on the app's computer")
            }
            val apk = File(root, apkRel).canonicalFile
            if (!apk.path.startsWith(root.path + File.separator)) return@withContext fail("apk must stay inside the project")
            if (!apk.isFile) return@withContext fail("no APK at $apkRel — build it first")

            val installer = AppInstaller(appContext)
            val apkPkg = installer.packageNameOf(apk)
                ?: return@withContext fail("not a valid APK — Android could not read a package name from ${apk.name}")
            // #141: installing an app on the owner's phone is a visible side
            // effect, so it asks first and refuses when no bridge is available.
            val refusal = installConsentRefusal(
                ctx,
                host.vorv.agent.ConsentPlan.parse(input.get(host.vorv.agent.ConsentPlan.FIELD)),
                apkPkg,
                apkRel,
                apk.length(),
            )
            if (refusal != null) return@withContext fail(refusal)
            val install = installer.install(apk)
            if (!install.ok) return@withContext fail("install failed: ${install.detail}")
            val pkg = install.packageName!!
            // Finding 22: without this the service would report and tap
            // whatever app the user happened to have in front.
            UiAutomationService.beginSession(pkg)
            // A-82: uninstall_after is a promise for EVERY exit path, including
            // cancellation. The old blocks inside runScoped were skipped when
            // the tool timed out and unwound through delay/waitForText.
            var uninstallNote = ""
            val outcome = try {
                runScoped(pkg, steps, input, started)
            } finally {
                UiAutomationService.endSession()
                if (input.get("uninstall_after")?.takeIf { !it.isJsonNull }?.asBoolean == true) {
                    val u = withContext(kotlinx.coroutines.NonCancellable) { installer.uninstall(pkg) }
                    uninstallNote = "\nuninstall: " + if (u.ok) "removed $pkg" else "FAILED to remove $pkg — ${u.detail}"
                }
            }
            outcome.copy(output = outcome.output + uninstallNote)
        }

    private suspend fun runScoped(
        pkg: String,
        steps: JsonArray,
        input: JsonObject,
        started: Long,
    ): ToolResult {
        val checks = mutableListOf<String>()
        val failures = mutableListOf<String>()

        fun record(name: String, pass: Boolean, detail: String = "") {
            if (pass) checks += "ok   $name${if (detail.isEmpty()) "" else "  ($detail)"}"
            else {
                failures += "FAIL $name${if (detail.isEmpty()) "" else "  ($detail)"}"
                checks += "FAIL $name${if (detail.isEmpty()) "" else "  ($detail)"}"
            }
        }

        val open = openAndWait(pkg, 20_000)
        record("app opens", open.ok, open.detail)
        if (!open.ok) {
            return result(checks, failures, steps.size(), started, pkg)
        }

        delay(1_200) // let the first frame settle

        for ((index, raw) in steps.withIndex()) {
            val step = raw.asJsonObject
            val op = step.get("op")?.asString?.lowercase() ?: "?" 
            val text = step.get("text")?.asString.orEmpty()
            val budget = stepBudgetMs(step)
            val label = "#${index + 1} $op${if (text.isEmpty()) "" else " '$text'"}"
            // Installing or updating a package makes Android unbind accessibility
            // services for a moment before it binds them again. Give the service
            // a short reconnect window instead of calling a live run switched off.
            val service = waitForService(SERVICE_RECONNECT_MS) { UiAutomationService.service() }
            if (service == null) {
                record(label, false, "testing was switched off mid-run")
                break
            }
            when (op) {
                "assert_text", "assert_screen" -> {
                    val found = waitForText(service, text, budget)
                    record(label, found, if (found) "" else "not on screen")
                }
                "assert_not_text" -> {
                    // #142: absence must hold for the WHOLE step budget. The
                    // old 800 ms window passed as soon as the text happened
                    // not to be drawn yet, so a slow screen passed falsely.
                    val absent = absentForWholeBudget(text, budget) {
                        service.snapshot().flatMap { listOf(it.text, it.description) }
                    }
                    record(label, absent, if (absent) "" else "still on screen")
                }
                "wait_text" -> {
                    val found = waitForText(service, text, budget)
                    record(label, found, if (found) "" else "never appeared")
                }
                "click" -> {
                    val clicked = UiAutomationService.service()?.let { live ->
                        clickAfterScrolling(
                            maxScrolls = 4,
                            pause = { delay(300) },
                            click = { live.click(UiAutomationService.Lookup(text, exact = false)) },
                            scroll = { live.scrollForward() },
                        )
                    } ?: false
                    record(label, clicked, if (clicked) "" else "nothing clickable matched")
                    if (clicked) delay(600)
                }
                "type" -> {
                    val into = step.get("into")?.asString?.takeIf { it.isNotBlank() } ?: text
                    val typed = UiAutomationService.service()?.type(
                        typeLookupFor(pkg, into), text,
                    ) ?: false
                    record(label, typed, if (typed) "" else "no editable field matched '$into'")
                }
                else -> record(label, false, "unknown op '$op'")
            }
            // #143: a permission sheet puts a system package in front while
            // the app is still alive. Only a foreground that is neither the
            // app nor a system dialog is evidence the app left the screen.
            val foreground = UiAutomationService.foregroundPackage()
            if (foreground != pkg && !isSystemDialogPackage(foreground)) {
                record("app still running after step ${index + 1}", false,
                    "foreground is ${foreground ?: "unknown"} — it likely crashed")
                break
            }
        }

        return result(checks, failures, steps.size(), started, pkg)
    }

    private data class Opened(val ok: Boolean, val detail: String)

    private suspend fun openAndWait(pkg: String, timeoutMs: Long): Opened {
        val launch = appContext.packageManager.getLaunchIntentForPackage(pkg)
            ?: return Opened(false, "$pkg has no launcher activity — nothing to open")
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            appContext.startActivity(launch)
        } catch (e: Exception) {
            return Opened(false, "could not start it: ${e.message}")
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (UiAutomationService.foregroundPackage() == pkg) {
                val nodes = UiAutomationService.awaitScreen(8_000)
                return Opened(true, "${nodes?.size ?: 0} on-screen elements")
            }
            delay(300)
        }
        val last = UiAutomationService.foregroundPackage()
        return Opened(false,
            if (last == null) "it never came to the screen (crashed on launch?)"
            else "it did not come to the front; foreground stayed $last")
    }

    private suspend fun waitForText(service: UiAutomationService, text: String, budget: Long): Boolean {
        val deadline = System.currentTimeMillis() + budget
        while (System.currentTimeMillis() < deadline) {
            val nodes = service.snapshot()
            if (nodes.any {
                    UiAutomationService.labelMatches(it.text, text, false) ||
                        UiAutomationService.labelMatches(it.description, text, false)
                }
            ) return true
            delay(300)
        }
        return false
    }

    private fun result(
        checks: List<String>,
        failures: List<String>,
        stepsRun: Int,
        started: Long,
        pkg: String,
    ): ToolResult {
        val verdict = nativeTestVerdict(checks, failures, stepsRun, pkg)
        return ToolResult(
            ok = verdict.ok,
            output = "${verdict.header}\n" + checks.joinToString("\n"),
            durationMs = System.currentTimeMillis() - started,
            error = verdict.error,
            stderr = failures.joinToString("\n"),
            citation = Citation("exec", "native_test:$pkg", "app opened + tapped through"),
        )
    }

    private fun fail(message: String) = ToolResult(
        ok = false, output = "", durationMs = 0, error = message, stderr = message,
    )

    companion object {
        /**
         * Order 8: the generated form stores every field as @+id/input_<name>.
         * An empty EditText shows only a hint, so the scaffold id is tried first
         * and the plain field name stays as the fallback lookup.
         */
        internal fun typeLookupFor(pkg: String, into: String): UiAutomationService.Lookup =
            UiAutomationService.Lookup(text = into, viewId = "$pkg:id/input_$into", exact = false)
    }
}

/** Android rebinds a service after a package change; wait briefly before giving up. */
internal const val SERVICE_RECONNECT_MS = 5_000L

internal suspend fun <T> waitForService(
    timeoutMs: Long,
    pauseMs: Long = 200L,
    lookup: () -> T?,
): T? {
    val deadline = System.currentTimeMillis() + timeoutMs
    var found = lookup()
    while (found == null && System.currentTimeMillis() < deadline) {
        delay(pauseMs)
        found = lookup()
    }
    return found
}

/**
 * A button below the fold is not missing; scroll the form and look again.
 * `click` returns true when the press happened, `scroll` returns true when the
 * screen moved. `pause` lets the UI settle between the scroll and the retry.
 */
internal suspend fun clickAfterScrolling(
    maxScrolls: Int,
    pause: suspend () -> Unit,
    click: () -> Boolean,
    scroll: () -> Boolean,
): Boolean {
    if (click()) return true
    repeat(maxScrolls) {
        if (!scroll()) return false
        pause()
        if (click()) return true
    }
    return false
}

internal data class NativeTestVerdict(val ok: Boolean, val header: String, val error: String?)

/**
 * The verdict of one native_test run. Made pure so zero-step runs are testable:
 * a pass needs at least one step to have run AND no failed check. With no steps
 * run and no failures, the honest verdict is "nothing was verified", never PASS.
 */
internal fun nativeTestVerdict(
    checks: List<String>,
    failures: List<String>,
    stepsRun: Int,
    pkg: String,
): NativeTestVerdict {
    val ranSteps = stepsRun > 0
    val ok = failures.isEmpty() && ranSteps
    val header = when {
        ok -> "PASS — app installed, opened and every step behaved ($pkg)"
        !ranSteps && failures.isEmpty() -> "FAIL — nothing was verified"
        else -> "FAIL — ${failures.size} of ${checks.size} checks failed ($pkg)"
    }
    val error = when {
        ok -> null
        !ranSteps && failures.isEmpty() -> "no steps ran, so the app is not proven to work"
        else -> failures.firstOrNull()?.removePrefix("FAIL ")?.trim()
            ?: "no steps ran, so the app is not proven to work"
    }
    return NativeTestVerdict(ok, header, error)
}

/**
 * #144: how much of the tool's 180 s the steps may claim. The rest pays for
 * installing, opening the app and the per-step UI settle delays.
 */
internal const val STEP_PHASE_BUDGET_MS = 120_000L

/** One step's budget, read the same way the runner reads it (null-safe). */
internal fun stepBudgetMs(step: JsonObject): Long =
    (step.get("timeout_ms")?.takeIf { !it.isJsonNull }?.asLong ?: 6_000L)
        .coerceIn(300L, 30_000L)

/**
 * #144: null when the declared step budgets can fit the step phase; otherwise
 * the honest refusal. The old code took an unbounded list and was killed by
 * the tool timeout mid-run, so the answer described an unrun test as a crash.
 */
internal fun stepsBudgetRefusal(stepCount: Int, totalStepBudgetMs: Long): String? {
    val worstCase = totalStepBudgetMs + stepCount * 1_000L
    if (worstCase <= STEP_PHASE_BUDGET_MS) return null
    return "these $stepCount steps can take up to ${worstCase / 1000} s, but native_test has " +
        "about ${STEP_PHASE_BUDGET_MS / 1000} s for them after installing and opening the app. " +
        "Split the run into fewer or shorter steps; nothing was installed."
}

/**
 * #143: packages that draw a system dialog over the app under test. Seeing one
 * in front is not evidence that the app crashed.
 */
internal fun isSystemDialogPackage(pkg: String?): Boolean {
    if (pkg == null) return false
    return pkg == "android" ||
        pkg == "com.android.systemui" ||
        pkg == "com.android.permissioncontroller" ||
        pkg == "com.google.android.permissioncontroller" ||
        pkg == "com.android.packageinstaller" ||
        pkg == "com.google.android.packageinstaller"
}

/**
 * #142: true only when [text] is absent on every snapshot for the whole
 * [budgetMs]. One appearance is enough to fail, which is what makes this an
 * assertion about the screen rather than about one frame of it.
 *
 * The deadline is enforced by cancellation rather than by comparing wall-clock
 * reads, so a slow snapshot cannot push the check past its budget, and the
 * rule is testable on virtual time instead of racing a real 700 ms window.
 */
internal suspend fun absentForWholeBudget(
    text: String,
    budgetMs: Long,
    snapshot: suspend () -> List<String>,
): Boolean {
    val appeared = withTimeoutOrNull(budgetMs) {
        var seen = false
        while (!seen) {
            seen = snapshot().any { it.contains(text) }
            if (!seen) delay(300)
        }
        true
    }
    return appeared == null
}

/**
 * #141: the question native_test asks before installing. Returns null when the
 * owner approved, otherwise the honest reason nothing was installed. Separate
 * from [NativeTestTool.run] so the fail-closed path is pinned by a plain test.
 */
internal suspend fun installConsentRefusal(
    ctx: ToolContext,
    plan: host.vorv.agent.ConsentPlan?,
    pkg: String,
    apkRel: String,
    bytes: Long,
): String? {
    if (ctx.confirm == null && ctx.decide == null && ctx.decidePlan == null) {
        return "No consent bridge is available, so installing $pkg would happen without asking — refusing (fail closed)."
    }
    val size = if (bytes >= 1024) "${bytes / 1024} KB" else "$bytes bytes"
    val decision = ctx.askConsent(
        plan = plan,
        rawLabel = "the exact app",
        rawDetail = "Install $pkg from $apkRel ($size) on this phone? It will appear in your app list " +
            "and run with the permissions its manifest declares. Vorv will open it and tap through " +
            "the native_test steps, then optionally uninstall it.",
    )
    return when (decision) {
        host.vorv.agent.ConsentDecision.ALLOWED -> null
        host.vorv.agent.ConsentDecision.UNEXPLAINED -> noPlanText("the install")
        host.vorv.agent.ConsentDecision.NO_ANSWER ->
            noAnswerText("the install") + " Nothing was installed or opened."
        is host.vorv.agent.ConsentDecision.FAILED ->
            consentFailureText(decision.reason, "the install", "Nothing was installed or opened.")
        host.vorv.agent.ConsentDecision.DENIED ->
            "You did not approve installing $pkg, so nothing was installed or opened."
    }
}
