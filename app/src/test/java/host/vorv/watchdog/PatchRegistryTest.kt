package host.vorv.watchdog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import androidx.test.core.app.ApplicationProvider
import android.content.Context
import host.vorv.testutil.JavacFixture

/**
 * PatchRegistry dispatch tests (v0.6.8 patch-dispatch fix).
 *
 * Pins the honest patchable surface and the interface-based dispatch
 * contract: a patch class that does not implement its dispatch interface
 * must NEVER be dispatched, and only classes in DISPATCH_BASES are
 * patchable at all.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PatchRegistryTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `the dispatch surface is exactly the 30 dispatchable classes`() {
        // Night session 2026-11-08: 18 → 19 — crash_logs joined the patchable
        // surface (the agent's eyes on its own crash evidence).
        // 2026-11-28: 19 → 20 — self_update joined it (the tool that changes
        // Vorv's own source and installs the rebuilt app; it must be
        // repairable by the same pipeline it uses).
        // 2026-12-29: 20 → 21 — file_delete joined it, beside the other three
        // file tools: it changes the owner's files, so a broken build of it
        // must be repairable by the same pipeline they use.
        // 2026-12-31: 21 → 30 — the nine tools that were built directly in
        // ToolRoster and could therefore never run a patch.
        assertEquals(30, PatchRegistry.DISPATCH_BASES.size)
        assertTrue(PatchRegistry.isPatchableClass("host.vorv.tools.ShellTool"))
        assertTrue(PatchRegistry.isPatchableClass("host.vorv.tools.SelfFixTool"))
        assertTrue(PatchRegistry.isPatchableClass("host.vorv.tools.SelfUpdateTool"))
        assertTrue(PatchRegistry.isPatchableClass("host.vorv.tools.CrashLogsTool"))
        assertTrue(PatchRegistry.isPatchableClass("host.vorv.tools.FileDeleteTool"))
        assertTrue(PatchRegistry.isPatchableClass("host.vorv.kernel.CognitiveKernel"))
        assertTrue(PatchRegistry.isPatchableClass("host.vorv.healer.HealingAgent"))
    }

    /**
     * 0.9.93: the nine tools that were constructed directly in the roster.
     *
     * A patch for any of them could never run while the app built its own
     * copy of the class, so "self_fix cannot patch that class" was true of
     * exactly the tools the owner finds broken. Each one is now on the
     * surface.
     */
    @Test
    fun `the nine directly-built tools are on the patchable surface`() {
        val nine = listOf(
            "host.vorv.tools.ComputerTool",
            "host.vorv.tools.BuildAppTool",
            "host.vorv.tools.LinuxRunTool",
            "host.vorv.tools.NativeTestTool",
            "host.vorv.tools.WebTestTool",
            "host.vorv.tools.MemoryWebTool",
            "host.vorv.tools.BeliefAssertTool",
            "host.vorv.tools.BeliefQueryTool",
            "host.vorv.tools.BeliefRetractTool",
        )
        for (fqcn in nine) {
            assertTrue("$fqcn must be patchable", PatchRegistry.isPatchableClass(fqcn))
            assertEquals(
                "$fqcn must dispatch as a Tool",
                host.vorv.tools.Tool::class.java,
                PatchRegistry.dispatchBaseFor(fqcn),
            )
        }
    }

    // A-213 moved to ToolRosterPatchTest: it BUILDS the production roster,
    // instead of grepping source text for `patched("..."`.

    @Test
    fun `non-dispatch surface classes are refused`() {
        // Activities, Application, helpers — a patch for them can never run.
        assertFalse(PatchRegistry.isPatchableClass("host.vorv.MainActivity"))
        assertFalse(PatchRegistry.isPatchableClass("host.vorv.VorvApplication"))
        assertFalse(PatchRegistry.isPatchableClass("host.vorv.watchdog.WatchdogService"))
        assertFalse(PatchRegistry.isPatchableClass("com.example.Anything"))
    }

    @Test
    fun `every dispatch base is an interface the original classes implement`() {
        for ((fqcn, base) in PatchRegistry.DISPATCH_BASES) {
            assertTrue("$fqcn base must be an interface", base.isInterface)
            val original = Class.forName(fqcn)
            assertTrue(
                "$fqcn must implement its dispatch interface ${base.name}",
                base.isAssignableFrom(original),
            )
        }
    }

    @Test
    fun `create returns null when no patch loader is registered`() {
        PatchRegistry.resetForTest()
        val result = PatchRegistry.create(
            host.vorv.tools.Tool::class.java,
            "host.vorv.tools.NotifyTool",
            context,
        )
        assertNull("no loaders registered — must fall back to the original", result)
    }

    @Test
    fun `create refuses classes outside the patchable surface`() {
        PatchRegistry.resetForTest()
        val result = PatchRegistry.create(
            host.vorv.tools.Tool::class.java,
            "host.vorv.MainActivity",
            context,
        )
        assertNull(result)
    }

    /**
     * The v0.6.7 dispatch bug, pinned: a same-FQCN class loaded under a
     * different classloader is a DIFFERENT runtime identity, so the old
     * `original.isAssignableFrom(patched)` check was always false and
     * patches never ran. Interface-based dispatch must instead accept a
     * patched class through the PARENT-loader interface object.
     */
    @Test
    fun `interface dispatch accepts a cross-loader implementor`() {
        // A classloader whose parent is THIS test's loader, hosting an
        // implementor of Tool created via Proxy — the cheapest way to prove
        // the interface check crosses classloader boundaries.
        val loader = object : ClassLoader(javaClass.classLoader) {}
        val proxy = java.lang.reflect.Proxy.newProxyInstance(
            loader,
            arrayOf(host.vorv.tools.Tool::class.java),
        ) { _, _, _ -> null }
        assertTrue(
            "interface check must be done against the parent-loader interface",
            host.vorv.tools.Tool::class.java.isAssignableFrom(proxy.javaClass),
        )
    }

    @Test
    fun `shadowsPatch matches the class and its nested classes only`() {
        val shadowed = setOf("host.vorv.tools.NotifyTool")
        assertTrue(shadowsPatch("host.vorv.tools.NotifyTool", shadowed))
        assertTrue(shadowsPatch("host.vorv.tools.NotifyTool\$Companion", shadowed))
        assertFalse(shadowsPatch("host.vorv.tools.NotifyToolOther", shadowed))
        assertFalse(shadowsPatch("host.vorv.tools.ShellTool", shadowed))
    }

    @Test
    fun `a parent-first loader returns the app class and a shadowing loader the patch`() {
        val parent = JavacFixture.compile(
            "probe.Same",
            """
            package probe;
            public class Same { public static String who() { return "parent"; } }
            """.trimIndent(),
        )
        val child = JavacFixture.compile(
            "probe.Same",
            """
            package probe;
            public class Same { public static String who() { return "child"; } }
            """.trimIndent(),
        )
        val parentLoader = java.net.URLClassLoader(parent.urls, javaClass.classLoader)
        val plainChild = java.net.URLClassLoader(child.urls, parentLoader)
        assertEquals(
            "parent-first delegation must hand back the app's class",
            "parent",
            plainChild.loadClass("probe.Same").getMethod("who").invoke(null),
        )

        val shadowing = UrlShadowLoader(child.urls, parentLoader, setOf("probe.Same"))
        val patched = shadowing.loadClass("probe.Same")
        assertEquals(
            "the shadowing loader must hand back the patch's class",
            "child",
            patched.getMethod("who").invoke(null),
        )
        assertTrue(
            "and it must be a different runtime class",
            patched !== parentLoader.loadClass("probe.Same"),
        )
    }

    /**
     * C-1 pinned end to end: a patch dex for host.vorv.tools.NotifyTool is
     * dispatched ONLY when the loader really shadows that class. Registering
     * the app's own loader must never count as "a patch ran".
     */
    @Test
    fun `a loader registered for the class dispatches its patch`() {
        PatchRegistry.resetForTest()
        val compiled = JavacFixture.compile("host.vorv.tools.NotifyTool", NOTIFY_PATCH_SOURCE)
        val loader = UrlShadowLoader(
            compiled.urls, javaClass.classLoader, setOf("host.vorv.tools.NotifyTool"),
        )
        PatchRegistry.registerLoader(loader, listOf("host.vorv.tools.NotifyTool"))

        val tool = PatchRegistry.create(
            host.vorv.tools.Tool::class.java,
            "host.vorv.tools.NotifyTool",
            context,
        )
        assertNotNull("the registered patch must be dispatched", tool)
        assertEquals("notify-patched", tool!!.name)
        assertSame("the patched class, not the app's", loader, tool.javaClass.classLoader)
        PatchRegistry.resetForTest()
    }

    @Test
    fun `a loader that does not shadow the class is refused`() {
        PatchRegistry.resetForTest()
        PatchRegistry.registerLoader(javaClass.classLoader, listOf("host.vorv.tools.NotifyTool"))
        val tool = PatchRegistry.create(
            host.vorv.tools.Tool::class.java,
            "host.vorv.tools.NotifyTool",
            context,
        )
        assertNull("the app's own class is not a patch — must not be dispatched", tool)
        PatchRegistry.resetForTest()
    }

    /**
     * M-7 (code review, 2026-11-20): a patch dex built against a different app
     * version does not throw ClassNotFoundException — it throws an Error when
     * it links. `catch (Exception)` did not see those, so one bad patch made
     * every dispatch of that class throw, i.e. the kernel, a tool or the
     * healer died on every call. The registry must contain the failure and
     * fall back to the unpatched class.
     */
    private class ExplodingLoader(private val error: Throwable) : ClassLoader(null) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> = throw error
    }

    @Test
    fun `a patch that cannot link is contained and dropped`() {
        val errors = listOf(
            NoClassDefFoundError("host/vorv/llm/Llm\$Model"),
            LinkageError("dalvik.system.BaseDexClassLoader"),
            IncompatibleClassChangeError("Tool.run"),
            ExceptionInInitializerError(IllegalStateException("static init")),
            OutOfMemoryError("dex map"),
        )
        for (e in errors) {
            PatchRegistry.resetForTest()
            PatchRegistry.registerLoader(ExplodingLoader(e), listOf("host.vorv.tools.ShellTool"))
            val created = PatchRegistry.create(host.vorv.tools.Tool::class.java, "host.vorv.tools.ShellTool")
            assertNull("${e.javaClass.simpleName} escaped create()", created)
            // Dropped: the same broken loader is not retried on the next call.
            assertEquals(0, PatchRegistry.activeLoadersForTest())
            assertNull(PatchRegistry.create(host.vorv.tools.Tool::class.java, "host.vorv.tools.ShellTool"))
        }
        PatchRegistry.resetForTest()
    }

    /**
     * Finding 24 (code review, 2026-11-20): a patch whose *constructor* throws
     * was caught and thrown away silently, and the loader stayed registered, so
     * every dispatch retried it and logged again while the manifest still said
     * "applied". It must be dropped like an unlinkable one.
     *
     * The fixture is compiled into its own classloader on purpose: the C-1
     * guard refuses a loader that hands back the app's own class object, so a
     * test class cannot stand in for a patch.
     */
    /**
     * #129: registration only appended, and `create` takes the first match, so
     * a newer patch for a class already loaded in this process could never take
     * effect until a restart. The claim pinned here is "the newest registered
     * patch wins", not "a patch applies at next boot".
     */
    @Test
    fun `a newer patch for an already-loaded class wins without a restart`() {
        PatchRegistry.resetForTest()
        val first = UrlShadowLoader(
            JavacFixture.compile("host.vorv.tools.NotifyTool", notifyPatch("v1")).urls,
            javaClass.classLoader, setOf("host.vorv.tools.NotifyTool"),
        )
        PatchRegistry.registerLoader(first, listOf("host.vorv.tools.NotifyTool"))
        val before = PatchRegistry.create(
            host.vorv.tools.Tool::class.java, "host.vorv.tools.NotifyTool", context,
        )
        assertEquals("notify-v1", before!!.name)

        val second = UrlShadowLoader(
            JavacFixture.compile("host.vorv.tools.NotifyTool", notifyPatch("v2")).urls,
            javaClass.classLoader, setOf("host.vorv.tools.NotifyTool"),
        )
        PatchRegistry.registerLoader(second, listOf("host.vorv.tools.NotifyTool"))
        val after = PatchRegistry.create(
            host.vorv.tools.Tool::class.java, "host.vorv.tools.NotifyTool", context,
        )
        assertEquals(
            "the newest registered patch must take effect without a restart",
            "notify-v2", after!!.name,
        )
        assertSame("and it must be the newer loader", second, after!!.javaClass.classLoader)
        PatchRegistry.resetForTest()
    }

    /**
     * #130: constructor choice was by ARITY only, so an overload with the same
     * number of parameters could be picked although the argument types do not
     * fit — the patch then failed to construct (silently falling back to the
     * original) or misbehaved at first use. The fixture's only two-argument
     * constructor cannot take (String, Integer), so the old arity-first pick
     * throws; the compatible fallback constructor must be chosen instead.
     */
    @Test
    fun `a constructor is chosen by argument types, not by arity alone`() {
        PatchRegistry.resetForTest()
        val compiled = JavacFixture.compile(
            "host.vorv.tools.NotifyTool", OVERLOADED_NOTIFY_PATCH_SOURCE,
        )
        val loader = UrlShadowLoader(
            compiled.urls, javaClass.classLoader, setOf("host.vorv.tools.NotifyTool"),
        )
        PatchRegistry.registerLoader(loader, listOf("host.vorv.tools.NotifyTool"))
        // The only two-argument constructor is (int, String), which cannot take
        // (String, Integer); the three-argument one can (its trailing parameter
        // is the Kotlin synthetic-marker shape the registry already supports).
        val tool = PatchRegistry.create(
            host.vorv.tools.Tool::class.java, "host.vorv.tools.NotifyTool", "hello", 7,
        )
        assertNotNull(
            "the arity-first constructor cannot take these arguments; " +
                "a compatible constructor must be chosen instead",
            tool,
        )
        assertEquals("three", tool!!.name)
        PatchRegistry.resetForTest()
    }

    @Test
    fun `a patch whose constructor throws is contained and dropped`() {
        PatchRegistry.resetForTest()
        val compiled = JavacFixture.compile("host.vorv.tools.ShellTool", THROWING_SHELL_PATCH_SOURCE)
        val loader = UrlShadowLoader(
            compiled.urls, javaClass.classLoader, setOf("host.vorv.tools.ShellTool"),
        )
        PatchRegistry.registerLoader(loader, listOf("host.vorv.tools.ShellTool"))
        val created = PatchRegistry.create(host.vorv.tools.Tool::class.java, "host.vorv.tools.ShellTool")
        assertNull("a throwing constructor must fall back to the original", created)
        assertEquals("the bad loader must not be retried", 0, PatchRegistry.activeLoadersForTest())
        assertNull(PatchRegistry.create(host.vorv.tools.Tool::class.java, "host.vorv.tools.ShellTool"))
        PatchRegistry.resetForTest()
    }

    /**
     * A-214: the loader's failure branch was never exercised. A declared FQCN
     * the dex does not carry must throw (the C-1 "patch never ran" outcome is
     * not a silent fallback), while a nested class absent from the dex must
     * still come from the parent (Foo$WhenMappings).
     */
    @Test
    fun `a declared class missing from the dex throws instead of falling back`() {
        val loader = UrlShadowLoader(
            emptyArray(), javaClass.classLoader, setOf("probe.Missing"),
        )
        var thrown: ClassNotFoundException? = null
        try {
            loader.loadClass("probe.Missing")
        } catch (e: ClassNotFoundException) {
            thrown = e
        }
        assertNotNull("a shadowed class the dex lacks must be a miss, not the app's class", thrown)
    }

    @Test
    fun `a nested class absent from the dex falls back to the parent`() {
        val loader = UrlShadowLoader(
            emptyArray(), javaClass.classLoader, setOf("probe.Missing"),
        )
        assertEquals(
            "a non-shadowed nested name must come from the parent loader",
            java.util.Map.Entry::class.java,
            loader.loadClass("java.util.Map\$Entry"),
        )
    }

    @Test
    fun `a loader is not consulted for a class it was not registered for`() {
        PatchRegistry.resetForTest()
        val compiled = JavacFixture.compile("host.vorv.tools.NotifyTool", NOTIFY_PATCH_SOURCE)
        val loader = UrlShadowLoader(
            compiled.urls, javaClass.classLoader, setOf("host.vorv.tools.NotifyTool"),
        )
        PatchRegistry.registerLoader(loader, listOf("host.vorv.tools.ShellTool"))
        val tool = PatchRegistry.create(
            host.vorv.tools.Tool::class.java,
            "host.vorv.tools.NotifyTool",
            context,
        )
        assertNull(tool)
        PatchRegistry.resetForTest()
    }

    @Test
    fun `a good patch still wins over the original`() {
        PatchRegistry.resetForTest()
        val compiled = JavacFixture.compile("host.vorv.tools.ShellTool", GOOD_SHELL_PATCH_SOURCE)
        val loader = UrlShadowLoader(
            compiled.urls, javaClass.classLoader, setOf("host.vorv.tools.ShellTool"),
        )
        PatchRegistry.registerLoader(loader, listOf("host.vorv.tools.ShellTool"))
        val created = PatchRegistry.create(host.vorv.tools.Tool::class.java, "host.vorv.tools.ShellTool")
        assertNotNull(created)
        assertEquals("shell-patched", created!!.name)
        assertSame("the patched class, not the app's", loader, created.javaClass.classLoader)
        assertEquals(1, PatchRegistry.activeLoadersForTest())
        PatchRegistry.resetForTest()
    }

    private companion object {
        fun notifyPatch(marker: String): String =
            NOTIFY_PATCH_SOURCE.replace("notify-patched", "notify-$marker")

        val NOTIFY_PATCH_SOURCE = """
            package host.vorv.tools;
            import com.google.gson.JsonObject;
            import kotlin.coroutines.Continuation;

            public class NotifyTool implements Tool {
                public NotifyTool(Object ignored) {}
                @Override public String getName() { return "notify-patched"; }
                @Override public String getDescription() { return "patched fixture"; }
                @Override public JsonObject schema() { return new JsonObject(); }
                @Override public long getTimeoutMs() { return 70000L; }
                @Override public int getMaxCallsPerTask() { return 10; }
                @Override public Object run(
                    JsonObject input, ToolContext ctx,
                    Continuation<? super ToolResult> continuation) {
                    return null;
                }
            }
        """.trimIndent()

        val GOOD_SHELL_PATCH_SOURCE = """
            package host.vorv.tools;
            import com.google.gson.JsonObject;
            import kotlin.coroutines.Continuation;

            public class ShellTool implements Tool {
                public ShellTool() {}
                @Override public String getName() { return "shell-patched"; }
                @Override public String getDescription() { return "patched fixture"; }
                @Override public JsonObject schema() { return new JsonObject(); }
                @Override public long getTimeoutMs() { return 70000L; }
                @Override public int getMaxCallsPerTask() { return 10; }
                @Override public Object run(
                    JsonObject input, ToolContext ctx,
                    Continuation<? super ToolResult> continuation) {
                    return null;
                }
            }
        """.trimIndent()

        val OVERLOADED_NOTIFY_PATCH_SOURCE = """
            package host.vorv.tools;
            import com.google.gson.JsonObject;
            import kotlin.coroutines.Continuation;

            public class NotifyTool implements Tool {
                private final String which;
                public NotifyTool(int number, String text) { which = "int-string"; }
                public NotifyTool(String text, Object extra, Object marker) { which = "three"; }
                @Override public String getName() { return which; }
                @Override public String getDescription() { return "patched fixture"; }
                @Override public JsonObject schema() { return new JsonObject(); }
                @Override public long getTimeoutMs() { return 70000L; }
                @Override public int getMaxCallsPerTask() { return 10; }
                @Override public Object run(
                    JsonObject input, ToolContext ctx,
                    Continuation<? super ToolResult> continuation) {
                    return null;
                }
            }
        """.trimIndent()

        val THROWING_SHELL_PATCH_SOURCE = """
            package host.vorv.tools;
            import com.google.gson.JsonObject;
            import kotlin.coroutines.Continuation;

            public class ShellTool implements Tool {
                public ShellTool() {
                    throw new IllegalStateException("patch built against another version");
                }
                @Override public String getName() { return "shell-patched"; }
                @Override public String getDescription() { return "patched fixture"; }
                @Override public JsonObject schema() { return new JsonObject(); }
                @Override public long getTimeoutMs() { return 70000L; }
                @Override public int getMaxCallsPerTask() { return 10; }
                @Override public Object run(
                    JsonObject input, ToolContext ctx,
                    Continuation<? super ToolResult> continuation) {
                    return null;
                }
            }
        """.trimIndent()
    }
}
