package host.vorv.tools

import android.content.Context
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import host.vorv.VorvApplication
import host.vorv.data.SecretsStore
import host.vorv.data.VorvPrefs
import host.vorv.healer.FixPlan
import host.vorv.healer.FixStep
import host.vorv.healer.HealRequest
import host.vorv.healer.HealerApi
import host.vorv.healer.HealingAgent
import host.vorv.healer.PatchProposal
import host.vorv.healer.PlanStore
import host.vorv.healer.RepairModelResolver
import host.vorv.healer.consentText
import host.vorv.llm.Llm
import host.vorv.llm.provider.ProviderChainLlm
import host.vorv.watchdog.PatchRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first

/**
 * SelfFixTool — the agent-facing surface of the general-purpose self-healing
 * system (user requirement: "self-healing is for every problem, every issue,
 * every error and everything I feel like having changed").
 *
 * WHAT IT DOES: the model (or the user, through the chat) describes ANY
 * problem — a crash, an error, a misbehavior, or a desired modification of
 * Vorv's own behavior — and this tool runs the full hardened pipeline
 * against the class that must change:
 *
 *   problem (+ optional target class & diagnostics)
 *     → the cloud coder model (the best one a key can reach) generates the
 *       COMPLETE fixed class
 *     → compiled by Vorv's own compiler inside the app (H-4, replaced)
 *     → PatchVerifier: every public constructor/method kept, dispatch
 *       interface intact — partial fixes are REJECTED and regenerated
 *     → signed with the device patch key (C-2)
 *     → USER APPROVES in the consent dialog (C-2 — same bridge as shell
 *       and app_intent; deny rolls everything back)
 *     → applies at next boot; a crash in the patched class during
 *       probation rolls the patch back automatically (HotPatcher).
 *
 * NOTHING IS DISABLED: the tool is the same pipeline the crash dialog's
 * "Attempt self-repair" uses, opened up to every problem instead of only
 * crashes. The consent gate stays: a patch changes what the app IS, and
 * the user said "any modification I deem fit" — the dialog is where they
 * deem it fit.
 *
 * Runs in the MAIN process (audit M-8), on its own timeout budget (the
 * kernel-enforced budget is 15 minutes: model load + up to 3 compile
 * attempts + verification — aligned with the healer's own 15-minute total
 * budget and the 15-minute local-mode task timeout, audit N-L7,
 * VRA-2026-1103: the previous 21-minute figure was unreachable).
 *
 * MODEL: patch generation uses the configured cloud provider through the
 * provider chain (for example NVIDIA). With no configured provider key there is
 * no model to write a patch, and the owner is told so plainly.
 */
class SelfFixTool(
    private val appContext: Context,
    private val prefs: VorvPrefs? = null,
    private val secrets: SecretsStore? = null,
    /** Test seams; production defaults use the real model resolver and healer. */
    private val readinessError: suspend (Context) -> String? = {
        host.vorv.forge.ForgeProbe.readinessError(it)
    },
    private val cloudEngineFor: (List<ProviderChainLlm.Route>) -> Llm = { routes ->
        ProviderChainLlm(routes = routes)
    },
    private val healerFor: ((Llm) -> HealerApi)? = null,
) : Tool {

    override val name = "self_fix"
    override val description =
        "Fix or modify Vorv's OWN code. Use it for ANY problem with Vorv itself: a crash, " +
            "an error, a tool misbehaving, or any change the user asks for (" +
            "e.g. 'make notify use a different sound', 'fix the bug where schedule " +
            "loses entries'). Name the steps: which classes change and what changes in " +
            "each. The user approves the PLAN once (one dialog listing every step), then " +
            "each step is written by the configured cloud provider (for example NVIDIA) " +
            "through the provider chain, compiled on device, " +
            "verified to keep the complete public API and change the method body, and " +
            "signed. Nothing outside the plan is touched — a repair for another class is " +
            "refused, not added. Approved patches become active at the next app start and " +
            "are rolled back automatically if the app crashes in the patched class. " +
            "Requires: a cloud provider key configured, and the app's own compiler " +
            "(tools/forge/fetch-runtime.sh)."

    /**
     * The tool's own budget: long enough for the whole plan to finish.
     *
     * The healer runs up to [host.vorv.healer.HealingAgent]'s 40-minute total
     * budget (three model+compile+verify attempts, each compile alone allowed
     * ten minutes) and, when it runs out, answers honestly that the heal was
     * aborted. This tool's old 10-minute wall was SHORTER than that budget, so
     * the kernel killed the call long before the healer could report anything
     * — the owner saw "Tool 'self_fix' timed out after 600000ms" instead of
     * the healer's own words, and every attempt that needed two compiles was
     * killed mid-way.
     *
     * A plan may hold up to [MAX_PLAN_STEPS] steps and each step is one full
     * heal, so the budget covers all of them plus a margin for the plan
     * dialog: 3 × 40 min + 5 min.
     *
     * docs/RULES.md: "If i accept a plan then it should be able to take as
     * many rounds as it needs." A repair has no 5- or 15-minute wall; only
     * the owner's STOP ends it.
     */
    override val timeoutMs: Long get() = MAX_PLAN_STEPS * 40 * 60_000L + 5 * 60_000L

    /**
     * 0.9.93: the budget was 2.
     *
     * A repair is a compile-and-verify cycle: a patch that does not compile
     * is refused and has to be written again, and a plan of three classes can
     * fail on the second one. Two attempts per task meant that one bad compile
     * ended the repair with the tool withdrawn from the roster — the model was
     * told the budget was spent and could not try the obvious next thing. The
     * kernel already stops a model that keeps calling a spent tool
     * (MAX_EXHAUSTED_CALLS), so this cap only has to leave room for a repair
     * to be retried.
     */
    override val maxCallsPerTask: Int get() = 4

    override fun schema(): JsonObject = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            add("problem", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "What is wrong or what to change — any bug, " +
                    "error, crash, misbehavior, or desired modification, described " +
                    "precisely (what happens, what should happen instead).")
            })
            add("steps", JsonObject().apply {
                addProperty("type", "array")
                addProperty("description", "The plan, one entry per class that will change " +
                    "(at most 3). Each step runs exactly as written; the user approves this " +
                    "list once and nothing outside it is touched.")
                add("items", JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("target_class", JsonObject().apply {
                            addProperty("type", "string")
                            addProperty("description", "Fully-qualified class, e.g. " +
                                "host.vorv.tools.NotifyTool. Only the dispatchable classes can " +
                                "be hot-patched (the agent tools, host.vorv.kernel.CognitiveKernel, " +
                                "host.vorv.healer.HealingAgent); any other class is changed " +
                                "PERMANENTLY with self_update instead — use that tool for it.")
                        })
                        add("change", JsonObject().apply {
                            addProperty("type", "string")
                            addProperty("description", "What changes in that class, in one " +
                                "precise sentence. This is what the user approves.")
                        })
                    })
                    add("required", JsonArray().apply { add("target_class"); add("change") })
                })
            })
            add("target_class", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "Shortcut for a one-step plan: the single class to " +
                    "patch. Ignored when 'steps' is given.")
            })
            add("diagnostics", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "Optional supporting evidence: exact error " +
                    "text, stack trace, tool output, or the behavior observed.")
            })
            // The owner reads these five lines before he allows the change.
            add(host.vorv.agent.ConsentPlan.FIELD, host.vorv.agent.ConsentPlan.schema())
        })
        add("required", JsonArray().apply {
            add("problem"); add(host.vorv.agent.ConsentPlan.FIELD)
        })
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult {
        val t0 = System.currentTimeMillis()
        if (ctx.confirm == null && ctx.decide == null && ctx.decidePlan == null) {
            return ToolResult(
                ok = false, output = "", durationMs = elapsed(t0),
                error = "user-consent bridge unavailable — self_fix refuses to run " +
                    "without it (fail closed)",
            )
        }

        val problem = input.get("problem")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
        if (problem.length < 10) {
            return ToolResult(
                ok = false, output = "", durationMs = elapsed(t0),
                error = "'problem' is too vague — describe what is wrong or what to " +
                    "change (at least a full sentence).",
            )
        }
        // The plan: the classes that will change and what changes in each.
        // The owner approves this list ONCE; the run below executes it and
        // refuses any repair outside it.
        val parsed = parseSteps(input, problem)
        val planError = parsed.second
        if (planError != null) {
            return ToolResult(ok = false, output = "", durationMs = elapsed(t0), error = planError)
        }
        val steps = parsed.first.orEmpty()
        val diagnostics = input.get("diagnostics")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
            .take(4000)

        // docs/RULES.md: he is shown a plan in plain words before anything that
        // changes his app. No plan means no generation, no compile, no patch.
        val ownerPlan = host.vorv.agent.ConsentPlan.parse(
            input.get(host.vorv.agent.ConsentPlan.FIELD),
        )
        if (ownerPlan == null) {
            return ToolResult(
                ok = false, output = "", durationMs = elapsed(t0),
                error = noPlanText("the self-fix"),
            )
        }

        // 0.9.95: NO workspace is needed any more. The compile runs entirely in
        // app-private storage — [host.vorv.forge.ForgeRuntime] and
        // [host.vorv.forge.ForgePaths] put the source, the classes and the dex
        // under the app's own files directory, so the healer needs no shell,
        // no Termux and no user-granted folder. The old refusal ("no workspace
        // granted") blocked a capability the healer already had: the owner
        // could only self-repair after granting a folder that the repair never
        // touched. The parameter is still passed down (the interface has it),
        // but it is empty now and nothing reads it.
        val workspaceUri = ctx.workspaceUri?.takeIf { it.isNotBlank() }
            ?: prefs?.workspaceUri?.first().orEmpty().takeIf { it.isNotBlank() }
            ?: ""

        // Same honest prerequisites as the crash-dialog flow.
        val app = appContext as? VorvApplication
        if (app?.safeMode == true) {
            return ToolResult(
                ok = false, output = "", durationMs = elapsed(t0),
                error = "Safe mode is active — the AI engine is not initialized. " +
                    "Use 'Retry normal boot' from the safe-mode screen first.",
            )
        }
        // Patches are written by the configured cloud provider through the
        // provider chain.
        val resolvedPrefs = prefs ?: app?.prefs
        val resolvedSecrets = secrets ?: app?.secrets
        val cloudRoutes = if (resolvedPrefs != null && resolvedSecrets != null) {
            RepairModelResolver.cloudRoutes(resolvedPrefs, resolvedSecrets)
        } else {
            emptyList()
        }
        if (cloudRoutes.isEmpty()) {
            return ToolResult(
                ok = false, output = "", durationMs = elapsed(t0),
                error = RepairModelResolver.NO_MODEL_MESSAGE,
            )
        }

        // Compiler readiness BEFORE the expensive pipeline: discovering a
        // missing toolchain ten minutes into a fifteen-minute heal (after the
        // model already wrote the patch) wasted the whole budget. The check is
        // file-only — the compiler travels inside the APK.
        val readiness = readinessError(appContext)
        if (readiness != null) {
            return ToolResult(
                ok = false, output = "", durationMs = elapsed(t0),
                error = "$readiness\n\nPackage the toolchain with " +
                    "tools/forge/fetch-runtime.sh, then rebuild Vorv. Nothing was changed.",
            )
        }

        // Cloud through the provider chain. Refuse only when no route can be
        // reached.
        val resolved = RepairModelResolver.resolve(
            context = appContext,
            prefs = resolvedPrefs,
            secrets = resolvedSecrets,
            cloudEngineFor = cloudEngineFor,
        ) ?: return ToolResult(
            ok = false, output = "", durationMs = elapsed(t0),
            error = RepairModelResolver.NO_MODEL_MESSAGE,
        )
        val llm = resolved.llm
        return run {
            // Patch-aware construction: a verified, approved patch may
            // override the healer itself (the heal-the-healer case).
            val healer: HealerApi = healerFor?.invoke(llm)
                ?: PatchRegistry.create(
                    HealerApi::class.java,
                    HealingAgent::class.java.name,
                    appContext, llm,
                ) ?: HealingAgent(appContext, llm)

            val plan = FixPlan(
                id = PlanStore.newId(),
                title = input.get("title")?.takeIf { !it.isJsonNull }?.asString?.trim()
                    ?.takeIf { it.isNotBlank() } ?: problem.lineSequence().first().take(90),
                problem = problem,
                steps = steps,
            )
            // Fail closed: a plan that cannot be written down cannot be
            // approved or audited, so nothing runs.
            if (PlanStore.save(appContext, plan) == null) {
                return ToolResult(
                    ok = false, output = "", durationMs = elapsed(t0),
                    error = "could not write the plan to storage — nothing was run " +
                        "(no approval was recorded, so no patch may exist).",
                )
            }

            // ONE question, about the whole plan.
            val planDecision = ctx.askConsent(
                plan = ownerPlan,
                rawLabel = "the full plan detail",
                rawDetail = planMessage(plan),
            )
            if (planDecision != host.vorv.agent.ConsentDecision.ALLOWED) {
                if (planDecision is host.vorv.agent.ConsentDecision.FAILED) {
                    return ToolResult(
                        ok = false, output = "", durationMs = elapsed(t0),
                        error = consentFailureText(planDecision.reason, "the self-fix plan"),
                    )
                }
                if (planDecision == host.vorv.agent.ConsentDecision.UNEXPLAINED) {
                    return ToolResult(
                        ok = false, output = "", durationMs = elapsed(t0),
                        error = noPlanText("the self-fix"),
                    )
                }
                if (planDecision == host.vorv.agent.ConsentDecision.NO_ANSWER) {
                    // Nothing was approved, so no decision is recorded: the
                    // plan may be asked about again.
                    return ToolResult(
                        ok = false, output = "", durationMs = elapsed(t0),
                        error = noAnswerText("the self-fix plan"),
                    )
                }
                val notRecorded = PlanStore.requireDecision(
                    appContext, plan.id, approved = false, note = "owner denied the plan",
                )
                if (notRecorded != null) {
                    return ToolResult(ok = false, output = "", durationMs = elapsed(t0), error = notRecorded)
                }
                return ToolResult(
                    ok = false, output = "", durationMs = elapsed(t0),
                    error = "The user DENIED the plan ${plan.id} — nothing was generated, " +
                        "nothing was changed. Do not retry these same steps: either drop the " +
                        "idea or propose a different plan.",
                )
            }
            val notApproved = PlanStore.requireDecision(appContext, plan.id, approved = true)
            if (notApproved != null) {
                return ToolResult(ok = false, output = "", durationMs = elapsed(t0), error = notApproved)
            }

            val lines = StringBuilder()
            lines.appendLine("Plan ${plan.id} APPROVED by the user — executing its ${plan.steps.size} step(s).")
            var ran = 0
            var stopped = false
            for (step in plan.steps) {
                val result = healer.modify(
                    HealRequest(
                        problem = problem + "\n\nApproved plan step ${step.index} of " +
                            "${plan.steps.size}: ${step.change}",
                        diagnostics = diagnostics,
                        targetClass = step.targetClass,
                        patchIdPrefix = "plan",
                        allowedTargets = plan.targetClasses,
                    ),
                    workspaceUri,
                ) { proposal ->
                    // 0.9.95: ONE approval, not two. The owner already approved
                    // the whole plan above — the plan names every class that
                    // changes and what changes in it, and the healer refuses any
                    // repair outside those classes (allowedTargets), so a
                    // second "approve this exact patch" dialog asked about
                    // something the owner had already been shown and accepted.
                    // The device's OWN signature prompt is untouched: that is
                    // the security gate, it is the system's biometric/PIN
                    // prompt, and it is still required for every patch.
                    host.vorv.watchdog.PatchApprovalBroker.request(
                        host.vorv.watchdog.PatchConsent.statement(
                            proposal.patchId, proposal.targetClass, proposal.sha256,
                        )
                    )
                }
                ran++
                if (result.success) {
                    PlanStore.recordStep(appContext, plan.id, step.index, "patched", result.patchId, null)
                    val how = if (result.surfaceVerified) {
                        "public API kept, code body changed, signed"
                    } else {
                        "signed; the completeness check did not run"
                    }
                    lines.appendLine("• step ${step.index} ${step.targetClass} — patched as ${result.patchId} ($how)")
                } else {
                    PlanStore.recordStep(appContext, plan.id, step.index, "failed", null, result.error)
                    lines.appendLine(
                        "• step ${step.index} ${step.targetClass} — FAILED: ${result.error ?: "unknown"}",
                    )
                    stopped = true
                    break
                }
            }
            val notRun = plan.steps.drop(ran)
            if (notRun.isNotEmpty()) {
                lines.appendLine("Not run: " + notRun.joinToString { "step ${it.index} ${it.targetClass}" } +
                    " — the plan stops at its first failure (nothing is improvised).")
            }
            val ok = !stopped
            ToolResult(
                ok = ok, output = lines.toString().trimEnd(), durationMs = elapsed(t0),
                error = if (stopped) {
                    "step ${plan.steps[ran - 1].index} of plan ${plan.id} failed — later steps did " +
                        "not run. Report exactly what the plan lines say; do not claim the rest."
                } else null,
            )
        }
    }

    // ---------------- internals ----------------

    private fun elapsed(t0: Long): Long = System.currentTimeMillis() - t0

    /** The plan, as the owner sees it in the ONE consent dialog. */
    internal fun planMessage(plan: FixPlan): String = plan.consentText()

    /**
     * The per-patch dialog text (audit C-2; N-I4: the full 64-char SHA-256 is
     * shown, never a truncated prefix). The device signature that follows is
     * the approval the healer accepts; this dialog only explains the patch.
     */
    internal fun approvalMessage(p: PatchProposal): String = buildString {
        appendLine("Vorv wants to apply a SELF-FIX patch:")
        appendLine("• Class: ${p.targetClass}")
        appendLine("• Patch: ${p.patchId}")
        appendLine("• SHA-256: ${p.sha256}")
        appendLine("• Verified: ${if (p.surfaceVerified) "public API kept and code body changed" else "NOT verified"}")
        appendLine("• Attempts: ${p.attempts}")
        appendLine()
        appendLine(p.description)
        appendLine()
        appendLine("APPROVE = the patched class replaces the original at the next app " +
            "start. DENY = everything is rolled back now. If the app crashes in this " +
            "class after the patch, it is rolled back automatically.")
    }

    /**
     * The refusal for a class with no dispatch point — and the way OUT.
     *
     * 0.9.96: the old text said only "X cannot be patched: only the 30
     * dispatchable classes can", which reads as "Vorv cannot fix this" — and
     * it is not true. A class with no dispatch point cannot be hot-patched
     * AT RUNTIME, but it can be changed permanently the way every Vorv
     * change is made: `self_update` reads the file, pushes the complete
     * changed file, and the build machine produces the new Vorv. So the
     * refusal now names the file to change and the calls to make, and the
     * model is told to use `self_update` instead of giving up.
     */
    internal fun selfUpdateRoute(classes: List<String>): String {
        val named = classes.joinToString(", ")
        val paths = classes.mapNotNull { sourcePathFor(it) }
        val fileLines = if (paths.isEmpty()) {
            ""
        } else {
            "\nThe file(s) to change:\n" + paths.joinToString("\n") { "  • $it" }
        }
        return "$named cannot be patched at runtime: only the ${PatchRegistry.DISPATCH_BASES.size} " +
            "dispatchable classes can (the agent tools, host.vorv.kernel.CognitiveKernel, " +
            "host.vorv.healer.HealingAgent), because a patch only runs where the app builds " +
            "the class through a dispatch point.$fileLines\n\n" +
            "That does NOT mean Vorv cannot fix this — it means the fix has to be PERMANENT. " +
            "Use self_update instead of self_fix:\n" +
            "  1. self_update action 'read_source' for each file above\n" +
            "  2. write the COMPLETE changed file and self_update action 'push' (the owner " +
            "approves it in the consent dialog)\n" +
            "  3. self_update action 'check' with the commit push returned\n" +
            "  4. self_update action 'install' with that same commit\n" +
            "The build machine compiles the change and the new Vorv is installed. Nothing was " +
            "patched and nothing was changed by this refusal."
    }

    /**
     * The repository path of the file that declares [fqcn], when this build can
     * find it. The shipped source mirror is the copy of the code the installed
     * APK was compiled from, so it is the honest place to look — and the path
     * it yields is the path `self_update` reads.
     */
    internal fun sourcePathFor(fqcn: String): String? {
        val simple = fqcn.substringAfterLast('.')
        val pkg = fqcn.substringBeforeLast('.')
        if (pkg.isBlank()) return null
        val pkgDir = "source/" + pkg.replace('.', '/')
        val files = try {
            appContext.assets.list(pkgDir)?.toList().orEmpty()
        } catch (e: Exception) {
            emptyList()
        }
        val candidate = files.filter { it.endsWith(".kt") }
        val direct = candidate.firstOrNull { it == "$simple.kt" }
        val match = direct ?: candidate.firstOrNull { name ->
            val text = try {
                appContext.assets.open("$pkgDir/$name").bufferedReader().use { it.readText() }
            } catch (e: Exception) {
                null
            } ?: return@firstOrNull false
            Regex("(class|object|interface)\\s+$simple\\b").containsMatchIn(text)
        } ?: return null
        return host.vorv.selfupdate.SelfUpdate.SOURCE_ROOT + pkg.replace('.', '/') + "/" + match
    }

    /**
     * Turns the tool input into the plan's steps, or into the sentence that
     * says why it is not a usable plan. A plan with no class is refused —
     * "fix it" is not a plan the owner can approve.
     */
    internal fun parseSteps(input: JsonObject, problem: String): Pair<List<FixStep>?, String?> {
        val classes = mutableListOf<FixStep>()
        val steps = input.get("steps")?.takeIf { it.isJsonArray }?.asJsonArray
        if (steps != null && steps.size() > 0) {
            for ((i, el) in steps.withIndex()) {
                if (!el.isJsonObject) {
                    return null to "step ${i + 1} is not an object with target_class and change"
                }
                val o = el.asJsonObject
                val cls = o.get("target_class")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
                val change = o.get("change")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
                if (cls.isBlank()) return null to "step ${i + 1} names no target_class"
                if (change.length < 8) {
                    return null to "step ${i + 1} does not say what changes — the owner " +
                        "approves the change, so it has to be written down"
                }
                classes += FixStep(index = classes.size + 1, targetClass = cls, change = change)
            }
        } else {
            val single = input.get("target_class")?.takeIf { !it.isJsonNull }?.asString?.trim()
                .orEmpty()
            if (single.isBlank()) {
                return null to "No plan: name the class(es) that change in 'steps' " +
                    "(target_class + change per step). A fix with no named class cannot be " +
                    "approved, and the healer is not allowed to choose one for you."
            }
            classes += FixStep(index = 1, targetClass = single, change = problem.take(400))
        }
        if (classes.size > MAX_PLAN_STEPS) {
            return null to "A plan may have at most $MAX_PLAN_STEPS steps (each one can take " +
                "minutes on the phone). Split the work into separate plans."
        }
        val unknown = classes.map { it.targetClass }.filterNot { PatchRegistry.isPatchableClass(it) }
        if (unknown.isNotEmpty()) {
            return null to selfUpdateRoute(unknown)
        }
        val duplicated = classes.groupBy { it.targetClass }.filterValues { it.size > 1 }.keys
        if (duplicated.isNotEmpty()) {
            return null to "${duplicated.joinToString()} appears in more than one step — " +
                "one step per class, with all the changes for that class in it."
        }
        return classes to null
    }

    private companion object {
        /** Each step is a full model+compile+verify cycle; the phone is the cost. */
        const val MAX_PLAN_STEPS = 3
    }
}
