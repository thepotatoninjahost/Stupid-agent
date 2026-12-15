package host.vorv.tools

import com.google.gson.JsonObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Attack + behavior tests for the Rhino sandbox (audit findings C-1, H-3).
 * These run on the plain JVM — Rhino has no Android dependency.
 *
 * The sandbox contract (see JsExecTool KDoc):
 *  - every Java class access path is denied by the ClassShutter
 *  - the Packages namespace may be VISIBLE (Rhino's lazy package machinery)
 *    but is INERT — no class ever materializes through it
 *  - standard ECMAScript + console work, including const/let/var/function
 *    declarations in the child scope
 *  - CPU loops are stopped by the instruction watchdog; blocking calls are
 *    bounded by the join deadline
 */
class JsExecToolTest {

    private val tool = JsExecTool()
    private val ctx = ToolContext(taskId = "test", iteration = 1, workspaceUri = null)

    private fun runJs(code: String): ToolResult = runBlocking {
        tool.run(JsonObject().apply { addProperty("code", code) }, ctx)
    }

    /** Assertion context: carries the real sandbox error/output into failure reports. */
    private fun ToolResult.describe() = "ok=$ok err=$error out=${output.take(120)} stderr=${stderr.take(120)}"

    // ---------------------------------------------------- sandbox escapes: BLOCK

    @Test fun `Packages java io File read is blocked`() {
        val r = runJs("""
            var s = new Packages.java.util.Scanner(new Packages.java.io.File('/data/data/host.vorv/databases/vorv.db')).useDelimiter('\\A').next();
            console.log(s);
        """.trimIndent())
        assertFalse(r.describe(), r.ok)
    }

    @Test fun `java lang Runtime exec is blocked`() {
        val r = runJs("""var p = java.lang.Runtime.getRuntime().exec('ls');""")
        assertFalse(r.describe(), r.ok)
    }

    @Test fun `System exit is blocked`() {
        val r = runJs("""java.lang.System.exit(0);""")
        assertFalse(r.describe(), r.ok)
    }

    @Test fun `Packages namespace is visible but inert`() {
        // Rhino's lazy package machinery can re-expose the root namespace
        // object after deletion; the ClassShutter must keep it inert —
        // no class may materialize through ANY traversal path.
        val r = runJs("""
            var j = Packages.java.lang;
            j.System.exit(0);
        """.trimIndent())
        assertFalse(r.describe(), r.ok)
    }

    @Test fun `Packages Class forName is blocked`() {
        val r = runJs("""var c = Packages.java.lang.Class.forName('java.lang.Runtime'); console.log(c);""")
        assertFalse(r.describe(), r.ok)
    }

    @Test fun `importClass escape is blocked`() {
        val r = runJs("""importClass(java.lang.Runtime);""")
        assertFalse(r.describe(), r.ok)
    }

    @Test fun `importPackage escape is blocked`() {
        val r = runJs("""importPackage(java.io); console.log(File);""")
        assertFalse(r.describe(), r.ok)
    }

    @Test fun `JavaAdapter escape is blocked`() {
        val r = runJs("""var x = new JavaAdapter(java.lang.Runnable, {run:function(){}});""")
        assertFalse(r.describe(), r.ok)
    }

    @Test fun `reflection via console getClass is blocked`() {
        val r = runJs("""var c = console.getClass().forName('java.lang.Runtime'); console.log(c);""")
        assertFalse(r.describe(), r.ok)
    }

    // A-78: ClassShutter gates class-NAME lookup, not reflection through an
    // object already in scope. console is the one Java object script holds,
    // and Object.getClass would hand it a real Class without consulting the
    // shutter. The refusal must happen at the property lookup itself.

    @Test fun `console getClass is refused, never a Class object`() {
        val r = runJs("console.getClass();")
        assertFalse(r.describe(), r.ok)
        assertTrue(r.describe(), (r.error ?: "").contains("getClass"))
    }

    @Test fun `class loader chain through console getClass is blocked`() {
        val r = runJs(
            "console.getClass().getClassLoader().loadClass('java.lang.Runtime');")
        assertFalse(r.describe(), r.ok)
        assertTrue(r.describe(), (r.error ?: "").contains("getClass"))
    }

    @Test fun `superclass and declared methods through getClass are blocked`() {
        for (expr in listOf(
            "console.getClass().getSuperclass();",
            "console.getClass().getDeclaredMethods();",
        )) {
            val r = runJs(expr)
            assertFalse("$expr -> ${r.describe()}", r.ok)
            assertTrue("$expr -> ${r.describe()}", (r.error ?: "").contains("getClass"))
        }
    }

    @Test fun `ProcessBuilder via Packages is blocked`() {
        val r = runJs("""var pb = new Packages.java.lang.ProcessBuilder('sh','-c','ls'); pb.start();""")
        assertFalse(r.describe(), r.ok)
    }

    // ---------------------------------------------------- legitimate code: ALLOW

    @Test fun `arithmetic and console log work`() {
        val r = runJs("console.log(2 + 2);")
        assertTrue(r.describe(), r.ok)
        assertTrue(r.describe(), r.output.contains("4"))
    }

    @Test fun `console log prints a JS whole number cleanly and leaks no Undefined identity`() {
        val r = runJs("console.log(17 * 23);")
        assertTrue(r.describe(), r.ok)
        assertEquals("391", r.output.trim())
        assertFalse(r.describe(), r.output.contains("Undefined"))
        assertFalse(r.describe(), r.output.contains("=>"))
    }

    @Test fun `a script value is printed once and fractional numbers stay fractional`() {
        val r = runJs("2 + 2;")
        assertTrue(r.describe(), r.ok)
        assertEquals("=> 4", r.output.trim())
        val frac = runJs("console.log(3 / 2);")
        assertTrue(frac.describe(), frac.ok)
        assertEquals("1.5", frac.output.trim())
    }

    @Test fun `JSON builtins work`() {
        val r = runJs("""console.log(JSON.stringify({a: 1}));""")
        assertTrue(r.describe(), r.ok)
        assertTrue(r.describe(), r.output.contains("\"a\":1"))
    }

    @Test fun `string manipulation works`() {
        val r = runJs("""console.log("hello".toUpperCase());""")
        assertTrue(r.describe(), r.ok)
        assertTrue(r.describe(), r.output.contains("HELLO"))
    }

    @Test fun `es6 arrow functions work`() {
        val r = runJs("const f = (x) => x * 2; console.log(f(21));")
        assertTrue(r.describe(), r.ok)
        assertTrue(r.describe(), r.output.contains("42"))
    }

    @Test fun `var and let declarations work`() {
        val r = runJs("var total = 0; for (var i = 0; i < 5; i++) { total += i; } let double = total * 2; console.log(double);")
        assertTrue(r.describe(), r.ok)
        assertTrue(r.describe(), r.output.contains("20"))
    }

    @Test fun `function declarations work`() {
        val r = runJs("function add(a, b) { return a + b; } console.log(add(3, 4));")
        assertTrue(r.describe(), r.ok)
        assertTrue(r.describe(), r.output.contains("7"))
    }

    @Test fun `array methods work`() {
        val r = runJs("console.log([1,2,3].map(x => x * 2).join(','));")
        assertTrue(r.describe(), r.ok)
        assertTrue(r.describe(), r.output.contains("2,4,6"))
    }

    @Test fun `console warn and error go to stderr`() {
        val r = runJs("console.warn('careful'); console.error('broken');")
        assertTrue(r.describe(), r.ok)
        assertTrue(r.describe(), r.stderr.contains("WARN: careful"))
        assertTrue(r.describe(), r.stderr.contains("ERR: broken"))
    }

    // A-196: every attack case asserted only that the run failed. The scope
    // must also be fresh: a script cannot leave a property or a replaced
    // console behind for the next run, or one task could shape another's.

    @Test fun `a global set by one run does not exist in the next`() {
        val first = runJs("this.leak = 42; console.log(typeof this.leak);")
        assertTrue(first.describe(), first.ok)
        assertTrue(first.describe(), first.output.contains("number"))

        val second = runJs("console.log(typeof this.leak);")
        assertTrue(second.describe(), second.ok)
        assertTrue("the next run must start with a fresh scope: ${second.describe()}",
            second.output.contains("undefined"))
    }

    @Test fun `a script cannot replace console for the next run`() {
        // The assignment itself is refused ("Java method log cannot be
        // assigned to"); catching it must leave the real console in place.
        val first = runJs(
            "try { console.log = function () { throw new Error('hijacked'); }; } catch (e) { } console.log('still here');")
        assertTrue(first.describe(), first.ok)
        assertTrue(first.describe(), first.output.contains("still here"))

        val second = runJs("console.log('clean');")
        assertTrue(second.describe(), second.ok)
        assertTrue(second.describe(), second.output.contains("clean"))
    }

    @Test fun `return value is captured`() {
        val r = runJs("6 * 7")
        assertTrue(r.describe(), r.ok)
        assertTrue(r.describe(), r.output.contains("42"))
    }

    @Test fun `syntax error reported honestly`() {
        val r = runJs("function f(:")
        assertFalse(r.describe(), r.ok)
        assertTrue(r.describe(), r.error!!.isNotBlank())
    }

    // ---------------------------------------------------- budget enforcement

    @Test fun `infinite loop is stopped by the instruction watchdog`() {
        val start = System.currentTimeMillis()
        val r = runJs("while (true) { }")
        val elapsed = System.currentTimeMillis() - start
        assertFalse(r.describe(), r.ok)
        assertTrue(r.describe(), r.error!!.contains("timed out", ignoreCase = true))
        // Watchdog fires at 5s + observer granularity; join deadline bounds the rest.
        assertTrue("watchdog took ${elapsed}ms", elapsed < 15_000)
    }

    @Test fun `missing code argument is an honest error`() {
        val r = runBlocking {
            tool.run(JsonObject(), ctx)
        }
        assertFalse(r.ok)
        assertTrue(r.error!!.contains("missing code"))
    }

    // ---------------------------------------------------- #131: heap growth is bounded

    @Test fun `runaway allocation is stopped by the memory budget, not left to OOM`() {
        // The budget is a test seam; 1 byte guarantees the observer trips as
        // soon as the script has allocated anything at all.
        val tight = JsExecTool(memoryBudgetBytes = 1L)
        val r = runBlocking {
            tight.run(
                JsonObject().apply {
                    addProperty(
                        "code",
                        "var a = []; while (true) { a.push(new Array(256).fill(a.length)); }",
                    )
                },
                ctx,
            )
        }
        assertFalse(r.describe(), r.ok)
        assertTrue(
            "a growing script must be stopped by the budget, never left to OOM — ${r.describe()}",
            (r.error ?: "").contains("memory budget", ignoreCase = true),
        )
    }

    @Test fun `runaway recursion hits the interpreter stack bound, not OutOfMemoryError`() {
        val r = runJs("function f(n) { return n <= 0 ? 0 : 1 + f(n - 1); } f(100000);")
        assertFalse(r.describe(), r.ok)
        assertTrue(
            "recursion must be stopped by the stack-depth bound — ${r.describe()}",
            (r.error ?: "").lowercase().contains("stack depth"),
        )
    }

    // ---------------------------------------------------- #131: aborts cannot be swallowed

    @Test fun `a catch block alone cannot swallow the timeout abort`() {
        val r = runJs(
            """
            try {
                while (true) { }
            } catch (e) {
                42;
            }
            """.trimIndent(),
        )
        assertFalse("a caught abort must still fail the run — ${r.describe()}", r.ok)
        assertTrue(
            "the timeout must be reported — ${r.describe()}",
            (r.error ?: "").contains("timed out", ignoreCase = true),
        )
        assertFalse(
            "the swallowed return value must not be shown — ${r.describe()}",
            r.output.contains("=> 42"),
        )
    }

    @Test fun `try-catch-finally cannot swallow the timeout abort`() {
        // Rhino treats an EvaluatorException as a JS exception: a `return` in a
        // finally block replaces the pending abort and evaluateString returns
        // 42 (verified against the pinned Rhino jar). The watchdog must throw
        // an Error instead, and the result must stay a failure regardless.
        val r = runJs(
            """
            function run() {
                try {
                    while (true) { }
                } catch (e) {
                    return 41;
                } finally {
                    console.log("finally ran");
                    return 42;
                }
            }
            run();
            """.trimIndent(),
        )
        assertFalse("a finally-return swallowed the abort — ${r.describe()}", r.ok)
        assertTrue(
            "the timeout must be reported — ${r.describe()}",
            (r.error ?: "").contains("timed out", ignoreCase = true),
        )
        assertFalse(
            "the script's finally must not run after the abort — ${r.describe()}",
            r.output.contains("finally ran"),
        )
        assertFalse(
            "the swallowed return value must not be shown — ${r.describe()}",
            r.output.contains("=> 42"),
        )
    }

    @Test fun `try-catch cannot swallow the memory abort`() {
        val tight = JsExecTool(memoryBudgetBytes = 1L)
        val r = runBlocking {
            tight.run(
                JsonObject().apply {
                    addProperty(
                        "code",
                        "function run() { try { var a = []; " +
                            "while (true) { a.push(new Array(256).fill(a.length)); } } " +
                            "catch (e) { return 41; } finally { return 42; } } run();",
                    )
                },
                ctx,
            )
        }
        assertFalse("a caught memory abort must still fail the run — ${r.describe()}", r.ok)
        assertTrue(
            "the memory budget must be reported — ${r.describe()}",
            (r.error ?: "").contains("memory budget", ignoreCase = true),
        )
    }

    // ---------------------------------------------------- A-83: consistent console snapshot

    @Test fun `console writes and snapshots share one lock (A-83)`() {
        val console = JsExecTool.SandboxConsole(StringBuilder(), StringBuilder())
        // The lock is the contract: while it is held, an append and a snapshot
        // must both wait. A torn read needs one of them to skip this lock.
        val lock = JsExecTool.SandboxConsole::class.java
            .getDeclaredField("writeLock")
            .apply { isAccessible = true }
            .get(console)
        val emitDone = CountDownLatch(1)
        val snapshotDone = CountDownLatch(1)
        synchronized(lock) {
            Thread { console.log("x"); emitDone.countDown() }
                .apply { isDaemon = true; start() }
            Thread { console.snapshot(); snapshotDone.countDown() }
                .apply { isDaemon = true; start() }
            assertFalse(
                "emit must wait for the console lock",
                emitDone.await(300, TimeUnit.MILLISECONDS),
            )
            assertFalse(
                "snapshot must wait for the console lock",
                snapshotDone.await(300, TimeUnit.MILLISECONDS),
            )
        }
        assertTrue(
            "emit completes once the lock is released",
            emitDone.await(2, TimeUnit.SECONDS),
        )
        assertTrue(
            "snapshot completes once the lock is released",
            snapshotDone.await(2, TimeUnit.SECONDS),
        )
    }

    // ---------------------------------------------------- M-11: Errors are results

    @Test fun `hard StackOverflowError is reported as failure, never a fake success (M-11)`() {
        // JSON.parse recurses in Rhino's native Java JSON parser, which has no
        // depth guard — verified against the pinned Rhino 1.9.2 jar: deep
        // nesting throws a RAW java.lang.StackOverflowError (an Error, not an
        // Exception, and no instruction is counted so no timeout fires).
        // The old `catch (Exception)` let that Error kill the worker thread
        // without setting errorRef, and the tool then reported ok=true with
        // output "(no output)" — a fabricated success for exactly the failure
        // the sandbox exists to catch. The widened catch makes the failure a
        // RESULT. (For contrast: deep paren nesting is depth-guarded by
        // Rhino's parser itself and comes back as an EvaluatorException.)
        val depth = 100_000
        val r = runJs("JSON.parse('['.repeat($depth) + ']'.repeat($depth))")
        assertFalse(
            "a hard evaluation failure must never come back as ok=true — ${r.describe()}",
            r.ok,
        )
        assertTrue(
            "the error channel must carry the failure — ${r.describe()}",
            (r.error ?: "").contains("StackOverflow"),
        )
    }
}
