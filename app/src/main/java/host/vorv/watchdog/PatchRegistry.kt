package host.vorv.watchdog

import android.util.Log

/**
 * PatchRegistry — the DISPATCH layer that makes a verified, approved patch
 * actually RUN (v0.6.8 fix for the audited "patches load but never run").
 *
 * THE BUG THIS FIXES: the old code called
 * `DexClassLoader.loadClass(fqcn)` and treated "class loaded" as "patch
 * applied". But the app's own code still constructed the ORIGINAL class —
 * `original.isAssignableFrom(patched)` is always false across classloaders,
 * so a patched class was dead weight that only LOOKED applied.
 *
 * THE MECHANISM:
 *  - Every patchable class implements a SHARED DISPATCH INTERFACE that
 *    lives in the app (parent) classloader: the tools implement
 *    [host.vorv.tools.Tool], the kernel implements
 *    [host.vorv.kernel.KernelApi], the healer implements
 *    [host.vorv.healer.HealerApi].
 *  - Construction sites call [create] instead of constructing directly.
 *    [create] asks the registered patch loaders for the class; if a patch
 *    class is found AND it implements the dispatch interface (checked
 *    against the PARENT-loader interface object), it is constructed and
 *    returned. Otherwise the caller falls back to the original class.
 *  - [isPatchableClass] exposes the honest patchable surface (see
 *    DISPATCH_BASES): a patch for a class OUTSIDE this surface can never
 *    dispatch, and the healer refuses to generate one.
 *
 * THREAD SAFETY: registration happens once at boot (before any dispatch);
 * dispatch afterwards is read-only over a concurrent map of per-class lists.
 */
object PatchRegistry {

    private const val TAG = "Vorv/PatchRegistry"

    /**
     * The honest patchable surface: FQCN → dispatch interface. A patch may
     * only override a class in this table, because only construction sites
     * that dispatch through these interfaces will ever RUN a patch.
     *
     * 0.9.93: nine more agent tools joined the surface. They were built
     * directly in the roster, so a patch for one of them could never run —
     * and they are exactly the tools the owner finds broken: the computer
     * runner, the app builder, the Linux runner, the native tester, the web
     * tester, the memory web and the three belief tools. "self_fix cannot
     * patch that class" was true of all nine and false of the twenty that
     * surrounded them.
     */
    val DISPATCH_BASES: Map<String, Class<*>> = mapOf(
        // ---- agent tools (dispatch as Tool) ----
        "host.vorv.tools.MemoryWriteTool" to host.vorv.tools.Tool::class.java,
        "host.vorv.tools.MemoryRecallTool" to host.vorv.tools.Tool::class.java,
        "host.vorv.tools.JsExecTool" to host.vorv.tools.Tool::class.java,
        "host.vorv.tools.FileReadTool" to host.vorv.tools.Tool::class.java,
        "host.vorv.tools.FileWriteTool" to host.vorv.tools.Tool::class.java,
        "host.vorv.tools.FileListTool" to host.vorv.tools.Tool::class.java,
        "host.vorv.tools.FileDeleteTool" to host.vorv.tools.Tool::class.java,
        "host.vorv.tools.CrashLogsTool" to host.vorv.tools.Tool::class.java,
        "host.vorv.tools.PythonExecTool" to host.vorv.tools.Tool::class.java,
        "host.vorv.tools.WebSearchTool" to host.vorv.tools.Tool::class.java,
        "host.vorv.tools.WebFetchTool" to host.vorv.tools.Tool::class.java,
        "host.vorv.tools.AppIntentTool" to host.vorv.tools.Tool::class.java,
        "host.vorv.tools.ShellTool" to host.vorv.tools.Tool::class.java,
        "host.vorv.tools.NotifyTool" to host.vorv.tools.Tool::class.java,
        "host.vorv.tools.ScheduleTool" to host.vorv.tools.Tool::class.java,
        "host.vorv.tools.ScheduleCancelTool" to host.vorv.tools.Tool::class.java,
        "host.vorv.tools.BrowserAutomateTool" to host.vorv.tools.Tool::class.java,
        "host.vorv.tools.SelfFixTool" to host.vorv.tools.Tool::class.java,
        "host.vorv.tools.SelfUpdateTool" to host.vorv.tools.Tool::class.java,
        // 0.9.93: the nine that were built directly and so could never be
        // repaired. Each one is now built through PatchRegistry.create.
        "host.vorv.tools.ComputerTool" to host.vorv.tools.Tool::class.java,
        "host.vorv.tools.BuildAppTool" to host.vorv.tools.Tool::class.java,
        "host.vorv.tools.LinuxRunTool" to host.vorv.tools.Tool::class.java,
        "host.vorv.tools.NativeTestTool" to host.vorv.tools.Tool::class.java,
        "host.vorv.tools.WebTestTool" to host.vorv.tools.Tool::class.java,
        "host.vorv.tools.MemoryWebTool" to host.vorv.tools.Tool::class.java,
        "host.vorv.tools.BeliefAssertTool" to host.vorv.tools.Tool::class.java,
        "host.vorv.tools.BeliefQueryTool" to host.vorv.tools.Tool::class.java,
        "host.vorv.tools.BeliefRetractTool" to host.vorv.tools.Tool::class.java,
        // ---- kernel (dispatch as KernelApi) ----
        "host.vorv.kernel.CognitiveKernel" to host.vorv.kernel.KernelApi::class.java,
        // ---- healer (dispatch as HealerApi) ----
        "host.vorv.healer.HealingAgent" to host.vorv.healer.HealerApi::class.java,
    )

    /**
     * Patch classloaders registered at boot by HotPatcher, keyed by the FQCN
     * each loader was registered for. Per-class registration is what stops a
     * patch for one class from masking a patch for another: a loader that
     * does not carry the requested class must not win the dispatch.
     */
    private val loadersByClass =
        java.util.concurrent.ConcurrentHashMap<String, MutableList<ClassLoader>>()

    /** Called by HotPatcher after a patch dex passes every verification gate. */
    fun registerLoader(loader: ClassLoader, classes: Collection<String>) {
        var registered = 0
        for (fqcn in classes) {
            if (!isPatchableClass(fqcn)) {
                Log.w(TAG, "ignoring non-patchable class $fqcn in patch loader")
                continue
            }
            val loaders = loadersByClass.computeIfAbsent(fqcn) {
                java.util.concurrent.CopyOnWriteArrayList()
            }
            // #129: newest first. Appending meant the first patch registered in
            // a process was the only one [create] could ever reach, so a newer
            // patch for the same class stayed inert until a restart. Removing
            // first also keeps a re-registered loader from appearing twice.
            synchronized(loaders) {
                loaders.remove(loader)
                loaders.add(0, loader)
            }
            registered++
        }
        Log.i(TAG, "Patch loader registered for $registered class(es) " +
            "(${loadersByClass.size} classes active)")
    }

    /** Whether [fqcn] is in the honest patchable surface. */
    fun isPatchableClass(fqcn: String): Boolean = fqcn in DISPATCH_BASES

    /** The dispatch interface a patch for [fqcn] must implement, or null. */
    fun dispatchBaseFor(fqcn: String): Class<*>? = DISPATCH_BASES[fqcn]

    /**
     * Create [fqcn] from a registered patch if one exists and implements
     * [iface]; otherwise return null so the caller constructs the original.
     *
     * The interface check is the load-bearing line: it is done against the
     * PARENT-loader [iface] object, so a patch class that fails to
     * implement the real dispatch interface is rejected here instead of
     * silently never running.
     */
    fun <T : Any> create(iface: Class<T>, fqcn: String, vararg args: Any?): T? {
        if (!isPatchableClass(fqcn)) return null
        for (loader in loadersByClass[fqcn].orEmpty()) {
            // M-7 (code review, 2026-11-20): a dex compiled against another
            // app version fails to LINK, not with ClassNotFoundException —
            // NoClassDefFoundError, LinkageError, IncompatibleClassChangeError,
            // ExceptionInInitializerError are all Errors, which `catch
            // (Exception)` does not see. One such patch therefore crashed the
            // caller (the kernel, a tool, the healer) on EVERY dispatch, and
            // the watchdog read that as the app being broken. The failure is
            // logged, the loader is dropped so it is not retried, and the
            // unpatched original runs.
            val patched: Class<*> = try {
                loader.loadClass(fqcn)
            } catch (e: ClassNotFoundException) {
                continue
            } catch (e: Throwable) {
                Log.e(TAG, "Patch load failed for $fqcn (${e.javaClass.simpleName}): ${e.message}", e)
                dropLoader(loader, e)
                continue
            }
            // A loader that has no class for this FQCN hands back the app's
            // own class. Constructing it would "apply" a patch for a different
            // class and would let two patches never both run (review C-1).
            if (patched.classLoader === iface.classLoader) {
                Log.w(TAG, "loader returned the app's own $fqcn — refusing to dispatch it as a patch")
                continue
            }
            if (!iface.isAssignableFrom(patched)) {
                Log.e(TAG, "Patch for $fqcn does not implement ${iface.name} — refusing to dispatch")
                continue
            }
            return try {
                construct(patched, args)
            } catch (e: Throwable) {
                // Finding 24: construction failure is the same disease as a failed
                // load — a patch built against another app version. Without the
                // drop, every dispatch of $fqcn retried it and logged again, while
                // HotPatcher still listed it as applied.
                Log.e(TAG, "Patch construction failed for $fqcn: ${e.message}", e)
                dropLoader(loader, e)
                null
            }
        }
        return null
    }

    /** Kotlin convenience reified form. */
    inline fun <reified T : Any> create(fqcn: String, vararg args: Any?): T? =
        create(T::class.java, fqcn, *args)

    /**
     * Best-effort constructor matching by shape (Kotlin classes from kotlinc).
     *
     * #130: the choice is made on the ARGUMENT TYPES, not on arity alone.
     * Several overloads can share a parameter count, and taking the first one
     * meant a patch could be built with the wrong types: it either threw at
     * construction (silently falling back to the original) or produced an
     * object that misbehaved at first use. The exact arity is tried first; a
     * Kotlin synthetic constructor with extra parameters is the fallback, and
     * trailing parameters are left null as before.
     */
    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> construct(cls: Class<*>, args: Array<out Any?>): T? {
        val ctors = cls.constructors
        if (ctors.isEmpty()) return null
        val exact = ctors.filter { it.parameterCount == args.size }
        val longer = ctors.filter { it.parameterCount > args.size }
            .sortedBy { it.parameterCount }
        val candidate = (exact + longer).maxByOrNull { constructorScore(it, args) }
            ?: return null
        val expanded: Array<Any?> = arrayOfNulls(candidate.parameterCount)
        System.arraycopy(args, 0, expanded, 0, minOf(args.size, candidate.parameterCount))
        // Finding 24: deliberately not caught here. A constructor that throws
        // (wrong shape, or an Error from a patch built against another app
        // version) is handled one level up, where the loader can be dropped so
        // it is not retried on every dispatch of this class.
        return candidate.newInstance(*expanded) as? T
    }

    /** How well [ctor]'s parameter types accept [args]; each mismatch is -100. */
    private fun constructorScore(
        ctor: java.lang.reflect.Constructor<*>,
        args: Array<out Any?>,
    ): Int {
        var score = 0
        for (i in args.indices) {
            if (i >= ctor.parameterCount) break
            score += argumentScore(ctor.parameterTypes[i], args[i])
        }
        return score
    }

    /**
     * 4 = exact type, 3 = the primitive/boxed pair, 2 = a supertype or
     * interface, 1 = null for a reference parameter, -100 = cannot be passed.
     */
    private fun argumentScore(type: Class<*>, arg: Any?): Int {
        if (arg == null) return if (type.isPrimitive) -100 else 1
        val actual = arg.javaClass
        return when {
            type == actual -> 4
            boxed(type) == actual -> 3
            type.isInstance(arg) -> 2
            else -> -100
        }
    }

    private fun boxed(type: Class<*>): Class<*> = when (type) {
        java.lang.Boolean.TYPE -> java.lang.Boolean::class.java
        java.lang.Byte.TYPE -> java.lang.Byte::class.java
        java.lang.Character.TYPE -> java.lang.Character::class.java
        java.lang.Short.TYPE -> java.lang.Short::class.java
        java.lang.Integer.TYPE -> java.lang.Integer::class.java
        java.lang.Long.TYPE -> java.lang.Long::class.java
        java.lang.Float.TYPE -> java.lang.Float::class.java
        java.lang.Double.TYPE -> java.lang.Double::class.java
        else -> type
    }

    /**
     * Removes a loader whose patch cannot link on this build. It will never
     * link later in the same process, and retrying it on every dispatch only
     * repeats the same failure.
     */
    private fun dropLoader(loader: ClassLoader, cause: Throwable) {
        var removed = 0
        for (loaders in loadersByClass.values) {
            while (loaders.remove(loader)) removed++
        }
        if (removed > 0) {
            Log.w(
                TAG,
                "Patch loader dropped after ${cause.javaClass.simpleName} " +
                    "(removed from $removed class list(s))",
            )
        }
    }

    /** Test hook: how many distinct patch loaders are live. */
    internal fun activeLoadersForTest(): Int =
        loadersByClass.values.flatMap { it }.toSet().size

    /** Test hook: clear registered loaders. */
    fun resetForTest() {
        loadersByClass.clear()
    }
}
