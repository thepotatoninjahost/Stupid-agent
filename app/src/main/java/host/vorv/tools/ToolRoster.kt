package host.vorv.tools

import com.google.gson.JsonObject
import host.vorv.AgentViewModel
import host.vorv.data.DEFAULT_SEARCH_PAGE
import host.vorv.watchdog.PatchRegistry
import kotlinx.coroutines.flow.first

/**
 * Which tools Vorv has.
 *
 * ONE JOB: decide the roster. Each tool does its own job; this file only builds
 * them, in the order the model is offered them.
 *
 * It lives outside `AgentViewModel` (0.9.37) so that adding or removing a tool
 * is a change to a file about tools, not to a 2,000-line file about chat,
 * settings and tasks. The ViewModel still owns the things a tool needs (the
 * database, the key store, the Linux system) and hands them over through the
 * extension receiver.
 *
 * Every patchable tool is built through [AgentViewModel.patched], i.e. through
 * [PatchRegistry], so an approved patch of that class can actually run.
 * Constructing one directly makes "patch applied" true on disk and false at
 * runtime. Non-patchable tools are constructed directly on purpose — the healer
 * refuses to generate a patch for a class with no dispatch point.
 */
internal fun AgentViewModel.buildToolRoster(): List<Tool> {
    // A-75: ONE patched PythonExecTool instance. computer_run delegates to this
    // one, so a patch of that class runs on both paths and both share the same
    // consent/mutex state.
    val python = patched("host.vorv.tools.PythonExecTool", appContext) { PythonExecTool(appContext) }
    // ONE browser for both tools: web_search reads its results page in it,
    // and browser_automate is the same instance the ViewModel destroys.
    val browserTool = patched("host.vorv.tools.BrowserAutomateTool", appContext) {
        BrowserAutomateTool(appContext)
    }
    val searchBrowser = SearchBrowser { url, ctx ->
        val load = browserTool.run(
            JsonObject().apply {
                addProperty("action", "load")
                addProperty("url", url)
            },
            ctx,
        )
        if (!load.ok) throw IllegalStateException(load.error ?: "the search page did not load")
        val read = browserTool.run(
            JsonObject().apply {
                addProperty("action", "run")
                addProperty("js", SEARCH_RESULTS_JS)
            },
            ctx,
        )
        if (!read.ok) throw IllegalStateException(read.error ?: "the results could not be read")
        read.output
    }
    val searchPage = object : SearchPageSource {
        override suspend fun url(): String = prefs.searchPageUrl.first().ifBlank { DEFAULT_SEARCH_PAGE }
    }
    // docs/RULES.md: notes are found by meaning, not only by words. The number
    // lists come from the owner's EXISTING cloud key (same provider as chat)
    // and are stored on the phone, so a lookup sends only the question.
    val embeddings = host.vorv.knowledge.CloudEmbedder(
        resolve = {
        val id = prefs.cloudProviderId.first()
            .ifBlank { host.vorv.llm.provider.ProviderRegistry.DEFAULT_ID }
        val provider = host.vorv.llm.provider.ProviderRegistry.byIdOrCustom(
            id,
            prefs.cloudBaseUrl.first(),
        )
        val key = secrets.keyFor(provider.id)
        if (key.isBlank()) {
            null
        } else {
            host.vorv.knowledge.CloudEmbedder.Route(
                apiKey = key,
                baseUrl = host.vorv.llm.provider.BrainTarget.baseFor(
                    prefs.cloudBaseUrl.first(),
                    provider.id,
                ),
                provider = provider,
                model = host.vorv.knowledge.embeddingModelFor(provider.id),
            )
        }
        },
    )
    val meaning = host.vorv.knowledge.MemoryMeaningIndex(db, embeddings)
    val meaningOn: suspend () -> Boolean = { prefs.meaningRecall.first() }
    return listOf(
    patched("host.vorv.tools.MemoryWriteTool", db, meaning, meaningOn) {
        MemoryWriteTool(db, meaning, meaningOn)
    },
    patched("host.vorv.tools.MemoryRecallTool", db, meaning, meaningOn) {
        MemoryRecallTool(db, meaning, meaningOn)
    },
    BeliefAssertTool(reasoningCore),
    BeliefQueryTool(reasoningCore),
    BeliefRetractTool(reasoningCore),
    MemoryWebTool(db.knowledgeGraphDao()),
    patched("host.vorv.tools.JsExecTool") { JsExecTool() },
    ComputerTool(appContext, python),
    WebTestTool(appContext),
    BuildAppTool(appContext),
    LinuxRunTool(linuxSystem),
    BrainTool(appContext),
    NativeTestTool(appContext),
    patched("host.vorv.tools.FileReadTool", appContext) { FileReadTool(appContext) },
    patched("host.vorv.tools.FileWriteTool", appContext) { FileWriteTool(appContext) },
    patched("host.vorv.tools.FileListTool", appContext) { FileListTool(appContext) },
    patched("host.vorv.tools.CrashLogsTool", appContext) { CrashLogsTool(appContext) },
    python,
    patched("host.vorv.tools.WebSearchTool", searchBrowser, searchPage) {
        WebSearchTool(searchBrowser, searchPage)
    },
    patched("host.vorv.tools.WebFetchTool") { WebFetchTool() },
    patched("host.vorv.tools.AppIntentTool", appContext) { AppIntentTool(appContext) },
    patched("host.vorv.tools.ShellTool", linuxSystem, appContext) { ShellTool(linuxSystem, appContext) },
    patched("host.vorv.tools.NotifyTool", appContext) { NotifyTool(appContext) },
    patched("host.vorv.tools.ScheduleTool", appContext, reminderRegistry) {
        ScheduleTool(appContext, reminderRegistry)
    },
    patched("host.vorv.tools.ScheduleCancelTool", appContext, reminderRegistry) {
        ScheduleCancelTool(appContext, reminderRegistry)
    },
    browserTool,
    patched("host.vorv.tools.SelfFixTool", appContext, prefs, secrets) {
        SelfFixTool(appContext, prefs, secrets)
    },
    patched("host.vorv.tools.SelfUpdateTool", appContext, secrets) { SelfUpdateTool(appContext, secrets) },
    )
}
