package host.vorv.tools

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import host.vorv.data.SecretsStore
import host.vorv.data.VorvPrefs
import host.vorv.healer.CrashInfo
import host.vorv.healer.DiagnosticBundle
import host.vorv.healer.HealRequest
import host.vorv.healer.HealResult
import host.vorv.healer.HealerApi
import host.vorv.healer.PatchProposal
import host.vorv.llm.Llm
import host.vorv.llm.provider.ProviderChainLlm
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Self-repair must not depend on a downloaded on-device coder model when the
 * owner uses a cloud provider (for example NVIDIA). Refusal is honest only when
 * no model of any kind can be reached.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SelfFixToolCloudTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun input(problem: String): JsonObject = JsonObject().apply {
        addProperty("problem", problem)
        add("steps", JsonArray().apply {
            add(JsonObject().apply {
                addProperty("target_class", "host.vorv.tools.NotifyTool")
                addProperty("change", "Guard the title against empty strings.")
            })
        })
        add("plan", JsonObject().apply {
            addProperty("what", "Stop the notification tool crashing on an empty title.")
            addProperty("why", "A crash loses the reminder the owner asked for.")
            addProperty("touches", "Only host.vorv.tools.NotifyTool.")
            addProperty("can_go_wrong", "The patch may not keep the public API and is then rejected.")
            addProperty("proof", "The app starts and a notification with no title is posted.")
        })
    }

    private fun ctx() = ToolContext(
        taskId = "t-cloud", iteration = 1,
        workspaceUri = "content://tree/primary::Vorv",
        confirm = { true },
    )

    @Test
    fun `cloud-only setup is not refused for a missing on-device model`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val file = File(context.filesDir, "self-fix-cloud-${System.nanoTime()}.preferences_pb")
            val store = PreferenceDataStoreFactory.create(scope = scope) { file }
            val prefs = VorvPrefs(context, store)
            prefs.setCloudProviderId("nvidia")
            prefs.setCloudBaseUrl("https://integrate.api.nvidia.com/v1")
            prefs.setCloudCustomModel("nvidia/nemotron-3-ultra-550b-a55b")
            val secrets = SecretsStore(
                context,
                prefsOverride = context.getSharedPreferences("self-fix-cloud-test", Context.MODE_PRIVATE),
            )
            secrets.setProviderKey("nvidia", "nvapi-test-key")

            val tool = SelfFixTool(appContext = context, prefs = prefs, secrets = secrets)
            val r = tool.run(input("NotifyTool crashes when the title is empty"), ctx())
            val error = r.error.orEmpty()
            assertFalse(
                "cloud-only setup must not be refused for a missing on-device model: $error",
                error.contains("No coder model", ignoreCase = true) ||
                    error.contains("OmniCoder", ignoreCase = true),
            )
            // In the JVM test sandbox the APK's native launcher is absent, so a
            // cloud model that resolved correctly reaches the compiler gate.
            assertTrue(
                "after resolving the cloud model the next gate is the compiler: $error",
                error.contains("Forge not ready", ignoreCase = true),
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `self-repair uses the cloud model through the provider chain when no local model exists`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val file = File(context.filesDir, "self-fix-cloud-run-${System.nanoTime()}.preferences_pb")
            val store = PreferenceDataStoreFactory.create(scope = scope) { file }
            val prefs = VorvPrefs(context, store)
            prefs.setCloudProviderId("nvidia")
            prefs.setCloudBaseUrl("https://integrate.api.nvidia.com/v1")
            prefs.setCloudCustomModel("nvidia/nemotron-3-ultra-550b-a55b")
            val secrets = SecretsStore(
                context,
                prefsOverride = context.getSharedPreferences(
                    "self-fix-cloud-run-${System.nanoTime()}", Context.MODE_PRIVATE,
                ),
            )
            secrets.setProviderKey("nvidia", "nvapi-test-key")

            val fakeCloud = object : Llm {
                override val label = "NVIDIA build · nvidia/nemotron-3-ultra-550b-a55b"
                override suspend fun step(
                    messages: List<Llm.Message>,
                    tools: List<Llm.ToolSpec>,
                ): Llm.LlmResponse = error("the fake healer does not call the model")
            }
            val capturedRoutes = mutableListOf<ProviderChainLlm.Route>()
            var healerGot: Llm? = null
            val fakeHealer = object : HealerApi {
                override suspend fun heal(
                    crash: CrashInfo,
                    workspaceUri: String,
                    onConsent: suspend (PatchProposal) -> String?,
                ): HealResult = error("unused")

                override suspend fun modify(
                    request: HealRequest,
                    workspaceUri: String,
                    onConsent: suspend (PatchProposal) -> String?,
                ): HealResult = HealResult(
                    success = true,
                    patchId = "cloud_patch_1",
                    targetClass = request.targetClass,
                    attempts = 1,
                    surfaceVerified = true,
                )

                override suspend fun produceDiagnosticBundle(
                    stackTrace: String,
                    bootTrace: String,
                ): DiagnosticBundle = error("unused")
            }
            val tool = SelfFixTool(
                appContext = context,
                prefs = prefs,
                secrets = secrets,
                readinessError = { null },
                cloudEngineFor = { routes ->
                    capturedRoutes += routes
                    fakeCloud
                },
                healerFor = { llm ->
                    healerGot = llm
                    fakeHealer
                },
            )
            val r = tool.run(input("NotifyTool crashes when the title is empty"), ctx())
            assertTrue("cloud self-repair must succeed: ${r.error} output=${r.output}", r.ok)
            assertTrue("the step must report the cloud patch: ${r.output}", r.output.contains("cloud_patch_1"))
            assertTrue(
                "the step must report the body verification: ${r.output}",
                r.output.contains("code body changed"),
            )
            assertSame("the healer must receive the cloud model", fakeCloud, healerGot)
            assertTrue("the provider chain must be resolved", capturedRoutes.isNotEmpty())
            val route = capturedRoutes.first()
            assertEquals("nvidia", route.providerId)
            assertEquals("https://integrate.api.nvidia.com/v1", route.baseUrl)
            assertEquals("nvidia/nemotron-3-ultra-550b-a55b", route.modelId)
            assertEquals("nvapi-test-key", route.apiKey)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `the owner approves the plan once and the device still signs the patch`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val file = File(context.filesDir, "self-fix-once-${System.nanoTime()}.preferences_pb")
            val store = PreferenceDataStoreFactory.create(scope = scope) { file }
            val prefs = VorvPrefs(context, store)
            prefs.setCloudProviderId("nvidia")
            prefs.setCloudBaseUrl("https://integrate.api.nvidia.com/v1")
            prefs.setCloudCustomModel("nvidia/nemotron-3-ultra-550b-a55b")
            val secrets = SecretsStore(
                context,
                prefsOverride = context.getSharedPreferences(
                    "self-fix-once-${System.nanoTime()}", Context.MODE_PRIVATE,
                ),
            )
            secrets.setProviderKey("nvidia", "nvapi-test-key")

            // The device's own signature prompt: the security gate, and the
            // ONLY thing that may approve a patch.
            val signed = mutableListOf<String>()
            val broker = host.vorv.watchdog.PatchApprovalBroker.attach { statement ->
                signed += statement
                "device-signature"
            }
            try {
                var proposals = 0
                val fakeHealer = object : HealerApi {
                    override suspend fun heal(
                        crash: CrashInfo,
                        workspaceUri: String,
                        onConsent: suspend (PatchProposal) -> String?,
                    ): HealResult = error("unused")

                    override suspend fun modify(
                        request: HealRequest,
                        workspaceUri: String,
                        onConsent: suspend (PatchProposal) -> String?,
                    ): HealResult {
                        proposals++
                        val token = onConsent(
                            PatchProposal(
                                patchId = "plan_patch_1",
                                targetClass = request.targetClass.orEmpty(),
                                description = "the approved change",
                                sha256 = "a".repeat(64),
                                signature = "",
                                surfaceVerified = true,
                                attempts = 1,
                            ),
                        )
                        return HealResult(
                            success = token != null,
                            patchId = if (token != null) "plan_patch_1" else null,
                            targetClass = request.targetClass,
                            attempts = 1,
                            surfaceVerified = true,
                        )
                    }

                    override suspend fun produceDiagnosticBundle(
                        stackTrace: String,
                        bootTrace: String,
                    ): DiagnosticBundle = error("unused")
                }
                val fakeCloud = object : Llm {
                    override val label = "NVIDIA build · nvidia/nemotron-3-ultra-550b-a55b"
                    override suspend fun step(
                        messages: List<Llm.Message>,
                        tools: List<Llm.ToolSpec>,
                    ): Llm.LlmResponse = error("the fake healer does not call the model")
                }
                val tool = SelfFixTool(
                    appContext = context,
                    prefs = prefs,
                    secrets = secrets,
                    readinessError = { null },
                    cloudEngineFor = { fakeCloud },
                    healerFor = { fakeHealer },
                )

                // Count the in-app consent dialogs: the plan is one dialog,
                // and there must be NO second one for the patch itself.
                var dialogs = 0
                val counted = ToolContext(
                    taskId = "t-once", iteration = 1,
                    workspaceUri = null,
                    decidePlan = { request ->
                        dialogs++
                        host.vorv.agent.ConsentDecision.ALLOWED
                    },
                )
                val r = tool.run(input("NotifyTool crashes when the title is empty"), counted)

                assertTrue("the repair must succeed: ${r.error}", r.ok)
                assertEquals("the healer must have run once", 1, proposals)
                assertEquals(
                    "the owner approves the PLAN once — no second dialog for the patch: $dialogs",
                    1,
                    dialogs,
                )
                assertEquals(
                    "the device must still sign the patch exactly once",
                    1,
                    signed.size,
                )
                assertTrue(
                    "the signature statement must name the patch and its hash: ${signed.firstOrNull()}",
                    signed.firstOrNull()?.contains("plan_patch_1") == true,
                )
            } finally {
                host.vorv.watchdog.PatchApprovalBroker.detach(broker)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `self-repair refuses honestly only when no model of any kind is reachable`() = runBlocking {        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val file = File(context.filesDir, "self-fix-nomodel-${System.nanoTime()}.preferences_pb")
            val store = PreferenceDataStoreFactory.create(scope = scope) { file }
            val prefs = VorvPrefs(context, store)
            val secrets = SecretsStore(
                context,
                prefsOverride = context.getSharedPreferences(
                    "self-fix-nomodel-${System.nanoTime()}", Context.MODE_PRIVATE,
                ),
            )
            val tool = SelfFixTool(
                appContext = context,
                prefs = prefs,
                secrets = secrets,
                readinessError = { null },
            )
            val r = tool.run(input("NotifyTool crashes when the title is empty"), ctx())
            assertFalse("no model of any kind must be refused", r.ok)
            assertTrue(
                "the refusal must explain the missing cloud key: ${r.error}",
                r.error.orEmpty().contains("No cloud provider has a key"),
            )
        } finally {
            scope.cancel()
        }
    }
}
