package host.vorv.tools

import android.content.Context
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import host.vorv.agent.ConsentPlan
import host.vorv.computer.ComputerProbe
import host.vorv.forge.ForgeRuntime
import host.vorv.forge.PhoneBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * build_app — turn a project on the app's computer into an installable APK,
 * then run native_test on that exact APK.
 *
 * This is the step that makes an app real: source in, signed APK out, both on
 * the phone. The real builder takes Kotlin sources, `AndroidManifest.xml` and
 * `res/` resources; there is no Java or `Main.java` entry point. A build is not
 * done when the APK is signed: per docs/RULES.md, Vorv must run it and see it
 * work. So this tool always runs native_test and returns ok=true only when the
 * phone test passed, with what both the build and the test reported.
 */
class BuildAppTool internal constructor(
    private val appContext: Context,
    private val buildProject: (suspend (File) -> PhoneBuilder.Build)?,
    private val runNativeTest: (suspend (JsonObject, ToolContext) -> ToolResult)?,
) : Tool {

    constructor(appContext: Context) : this(appContext, null, null)

    override val name = "build_app"
    override val description =
        "Compile a project on the app's computer into an installable signed APK, without Termux " +
            "and without root. The project has AndroidManifest.xml at its root, Kotlin sources " +
            "(the entry point is host.vorv.app.Main, written in Kotlin), and res/ resources such " +
            "as layouts and strings. Then it runs native_test on that exact APK, installs it and " +
            "taps through your steps; it returns ok=true only when the phone test passes and " +
            "reports what it saw. It needs the steps to run and the consent plan; requires the " +
            "user to have enabled 'Vorv app testing' in Settings > Accessibility."

    override val timeoutMs: Long get() = 600_000L
    override val maxCallsPerTask: Int get() = 8

    override fun schema() = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            add("project", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "Project folder on the app's computer, e.g. 'todo'.")
            })
            add("steps", JsonObject().apply {
                addProperty("type", "array")
                addProperty("description", "The ordered native_test steps to run on the built app. " +
                    "Each is {op, text, into, timeout_ms} where op is " +
                    "assert_text | assert_not_text | click | type | wait_text | assert_screen. " +
                    "A build is not done until these steps run and pass on the phone.")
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
            add(ConsentPlan.FIELD, ConsentPlan.schema())
        })
        add("required", JsonArray().apply {
            add("project"); add("steps"); add(ConsentPlan.FIELD)
        })
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.Default) {
            val started = System.currentTimeMillis()
            val project = input.get("project")?.asString?.trim()?.trim('/')
                ?: return@withContext fail("project is required")
            val steps = input.getAsJsonArray("steps")
                ?: return@withContext fail(
                    "steps is required: a build is not done until native_test runs it on the phone",
                )
            if (steps.size() == 0) {
                return@withContext fail(
                    "steps is empty, so the build could not be proven on the phone. " +
                        "Nothing was built or installed. Add at least one step and run it again.",
                )
            }

            val home = ComputerProbe.home(appContext)
            val root = File(home.projectsDir, project).canonicalFile
            if (!root.path.startsWith(home.projectsDir.canonicalFile.path + File.separator)) {
                return@withContext fail("'$project' is not a project on the app's computer")
            }
            if (!root.isDirectory) return@withContext fail("no project folder '$project'")

            val build = buildProject?.invoke(root)
                ?: PhoneBuilder(appContext, ForgeRuntime(appContext)).build(root, outputName = "app")
            val log = build.steps.joinToString("\n")

            if (!build.ok || build.apk == null) {
                return@withContext ToolResult(
                    ok = false,
                    output = "BUILD FAILED\n$log",
                    durationMs = System.currentTimeMillis() - started,
                    error = build.error ?: "build failed",
                    stderr = log,
                )
            }

            val apk = build.apk
            // #145: native_test refuses an APK outside the computer's tree,
            // so a build that lands there is not usable. Reporting ok=true
            // with a warning made the two tools disagree about the result.
            outsideComputerRefusal(apk, home.root.canonicalFile)?.let { refusal ->
                return@withContext ToolResult(
                    ok = false,
                    output = "BUILD UNUSABLE\n$log\napk: ${apk.absolutePath} (${apk.length()} bytes)",
                    durationMs = System.currentTimeMillis() - started,
                    error = refusal,
                    stderr = log,
                )
            }

            val apkRel = apk.relativeTo(root).invariantSeparatorsPath
            val testInput = JsonObject().apply {
                addProperty("project", project)
                addProperty("apk", apkRel)
                add("steps", steps)
                input.get("uninstall_after")?.let { add("uninstall_after", it) }
                input.get(ConsentPlan.FIELD)?.let { add(ConsentPlan.FIELD, it) }
            }
            val tested = runNativeTest?.invoke(testInput, ctx)
                ?: NativeTestTool(appContext).run(testInput, ctx)
            val testLog = tested.output.trim()
            val head = "apk: ${apk.absolutePath} (${apk.length()} bytes)"
            if (!tested.ok) {
                val reason = tested.error ?: "native_test did not pass"
                return@withContext ToolResult(
                    ok = false,
                    output = "BUILD NOT PROVEN\n$log\n$head\nNATIVE TEST\n$testLog",
                    durationMs = System.currentTimeMillis() - started,
                    error = "the app built to a signed APK, but the phone test failed: $reason",
                    stderr = listOfNotNull(log, testLog, tested.stderr).joinToString("\n"),
                )
            }
            ToolResult(
                ok = true,
                output = "BUILD OK\n$log\n$head\nNATIVE TEST\n$testLog",
                durationMs = System.currentTimeMillis() - started,
                citation = Citation("exec", "build_app:$project", "source → signed apk → tested on the phone"),
            )
        }

    private fun fail(message: String) = ToolResult(
        ok = false, output = "", durationMs = 0, error = message, stderr = message,
    )
}

/**
 * #145: null when [apk] is inside [computerRoot] (where native_test can reach
 * it), otherwise the honest reason the build is not usable.
 */
internal fun outsideComputerRefusal(apk: File, computerRoot: File): String? {
    if (apk.path.startsWith(computerRoot.path + File.separator)) return null
    return "the build produced ${apk.path}, which is outside the app's computer tree " +
        "(${computerRoot.path}); native_test cannot install it, so this build is not usable."
}
