package host.vorv.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.vorvPrefs by preferencesDataStore(name = "vorv_prefs")

/**
 * Non-secret persisted settings for Vorv (workspace URI, LLM mode, selected
 * local model, reminder registry). API keys live in [SecretsStore], NOT here.
 *
 * Renamed from the old misnamed `KeyStore` class (audit finding L-1): this
 * is a preferences wrapper, not a keystore, and never holds secrets.
 *
 * [store] exists because DataStore allows exactly one active instance per
 * file: "Never create more than one instance of DataStore for a given file in
 * the same process" (developer.android.com/topic/libraries/architecture/datastore).
 * Production uses the [context] delegate, which is that one instance; a test
 * can seed the same file and hand in that instance instead of creating a
 * second one.
 */
class VorvPrefs(
    context: Context,
    private val store: DataStore<Preferences> = context.vorvPrefs,
) {

    /** URI of the SAF-granted workspace folder. Empty until user picks one in Files screen. */
    val workspaceUri: Flow<String> = store.data.map { it[WORKSPACE_URI] ?: "" }

    /** "local" | "cloud" — which reasoning engine to use. */
    val llmMode: Flow<String> = store.data.map { it[LLM_MODE] ?: "cloud" }

    /**
     * v0.7.0 — when true and a local model is downloaded, cloud tasks wrap
     * their engine in FallbackLlm: if the cloud call fails mid-task (signal
     * drop, 5xx, exhausted retries), the same step reruns on the offline
     * engine instead of killing the task. Auth errors never fall back.
     */
    val autoFallback: Flow<Boolean> = store.data.map { it[AUTO_FALLBACK] ?: true }

    /**
     * 0.9.13 — any address that speaks the OpenAI chat format
     * (`POST <base>/chat/completions`, `Authorization: Bearer <key>`).
     * Blank means the owner's default route (BrainTarget.DEFAULT_BASE).
     */
    val cloudBaseUrl: Flow<String> = store.data.map { it[CLOUD_BASE_URL] ?: "" }

    /**
     * 0.9.13 — the exact model name that address serves. Required whenever an
     * address is set: the app never sends one provider's model id to another.
     */
    val cloudCustomModel: Flow<String> = store.data.map { it[CLOUD_CUSTOM_MODEL] ?: "" }

    /**
     * Which local model to use when llmMode = "local". Only "omnicoder9b"
     * exists in this build; an id from an older build is mapped to it by
     * ModelChoice.fromId and rewritten once by the boot scan.
     */
    val localModelId: Flow<String> = store.data.map { it[LOCAL_MODEL_ID] ?: "omnicoder9b" }

    /** Which cloud provider is selected ("" = [ProviderRegistry.DEFAULT_ID], OpenRouter). */
    val cloudProviderId: Flow<String> = store.data.map { it[CLOUD_PROVIDER_ID] ?: "" }
    /** Whether the POST_NOTIFICATIONS runtime prompt has been shown (Android 13+). */
    val notifPermissionAsked: Flow<Boolean> = store.data.map { it[NOTIF_ASKED] ?: false }
    /** JSON array of pending scheduled reminders: [{"name":..,"title":..,"etaMs":..}] */
    val scheduledReminders: Flow<String> = store.data.map { it[SCHEDULED] ?: "[]" }

    /**
     * The results page web_search opens in Vorv's own browser. A normal
     * setting: the query is added as `?q=`, and no key or account is used.
     */
    val searchPageUrl: Flow<String> = store.data.map { it[SEARCH_PAGE] ?: DEFAULT_SEARCH_PAGE }

    /**
     * docs/RULES.md: find notes by MEANING. On by default. Off gives the old
     * word matching, and no request is made.
     */
    val meaningRecall: Flow<Boolean> = store.data.map { it[MEANING_RECALL] ?: true }

    /**
     * docs/RULES.md: tell him when a task finishes or waits for him, even with
     * the app closed. On by default; off means no finish notice is posted.
     */
    val finishNotify: Flow<Boolean> = store.data.map { it[FINISH_NOTIFY] ?: true }

    suspend fun setWorkspaceUri(uri: String) {
        store.edit { it[WORKSPACE_URI] = uri }
    }

    suspend fun setCloudBaseUrl(url: String) {
        store.edit { it[CLOUD_BASE_URL] = url.trim() }
    }

    suspend fun setCloudCustomModel(id: String) {
        store.edit { it[CLOUD_CUSTOM_MODEL] = id.trim() }
    }

    /** The owner's custom endpoint, remembered across preset switches. */
    suspend fun customBaseUrl(): String = store.data.first()[CUSTOM_BASE_URL] ?: ""

    suspend fun customModel(): String = store.data.first()[CUSTOM_MODEL] ?: ""

    suspend fun setCustomRoute(baseUrl: String, model: String) {
        store.edit {
            it[CUSTOM_BASE_URL] = baseUrl.trim()
            it[CUSTOM_MODEL] = model.trim()
        }
    }

    suspend fun setLlmMode(mode: String) {
        store.edit { it[LLM_MODE] = if (mode == "local") "local" else "cloud" }
    }

    /** v0.7.0 — arms/disarms the offline fallback for cloud tasks. */
    suspend fun setAutoFallback(enabled: Boolean) {
        store.edit { it[AUTO_FALLBACK] = enabled }
    }

    suspend fun setLocalModelId(id: String) {
        store.edit { it[LOCAL_MODEL_ID] = id }
    }

    suspend fun markNotifPermissionAsked() {
        store.edit { it[NOTIF_ASKED] = true }
    }

    suspend fun setScheduledReminders(json: String) {
        store.edit { it[SCHEDULED] = json }
    }

    /** Saves the search page address. Blank restores the default. */
    suspend fun setSearchPageUrl(url: String) {
        store.edit { it[SEARCH_PAGE] = url.trim().ifBlank { DEFAULT_SEARCH_PAGE } }
    }

    /** docs/RULES.md: notes found by meaning (on) or by words only (off). */
    suspend fun setMeaningRecall(enabled: Boolean) {
        store.edit { it[MEANING_RECALL] = enabled }
    }

    /** docs/RULES.md: tell him when a task ends, even with the app closed. */
    suspend fun setFinishNotify(enabled: Boolean) {
        store.edit { it[FINISH_NOTIFY] = enabled }
    }

    /** Last observed brain facts, so Setup → Brain health survives a restart. */
    suspend fun readBrainFactsJson(): String =
        store.data.first()[BRAIN_FACTS] ?: ""

    /**
     * H-4: brain facts moved to noBackupFilesDir ([host.vorv.llm.BrainFactsStore]).
     * This key must not survive in the backed-up prefs file.
     */
    suspend fun eraseLegacyBrainFacts() {
        store.edit { it.remove(BRAIN_FACTS) }
    }

    /** Specific cloud provider chosen in Setup ("" = the default, OpenRouter). */
    suspend fun readCloudProviderId(): String =
        store.data.first()[CLOUD_PROVIDER_ID] ?: ""

    suspend fun setCloudProviderId(id: String) {
        store.edit { it[CLOUD_PROVIDER_ID] = id }
    }

    companion object {
        private val BRAIN_FACTS = stringPreferencesKey("brain_facts_json")
        private val CLOUD_PROVIDER_ID = stringPreferencesKey("cloud_provider_id")
        private val WORKSPACE_URI = stringPreferencesKey("workspace_uri")
        private val LLM_MODE = stringPreferencesKey("llm_mode")
        private val CLOUD_BASE_URL = stringPreferencesKey("cloud_base_url")
        private val CLOUD_CUSTOM_MODEL = stringPreferencesKey("cloud_custom_model")
        private val CUSTOM_BASE_URL = stringPreferencesKey("custom_base_url")
        private val CUSTOM_MODEL = stringPreferencesKey("custom_model")
        private val AUTO_FALLBACK = booleanPreferencesKey("auto_fallback")
        private val LOCAL_MODEL_ID = stringPreferencesKey("local_model_id")
        private val NOTIF_ASKED = booleanPreferencesKey("notif_permission_asked")
        private val SCHEDULED = stringPreferencesKey("scheduled_reminders")
        private val SEARCH_PAGE = stringPreferencesKey("search_page_url")
        private val MEANING_RECALL = booleanPreferencesKey("meaning_recall")
        private val FINISH_NOTIFY = booleanPreferencesKey("finish_notify")
    }
}

/** The default results page: static HTML, readable without a script or a key. */
const val DEFAULT_SEARCH_PAGE = "https://html.duckduckgo.com/html/"
