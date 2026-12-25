package host.vorv.healer

import host.vorv.healer.fixture.DependsTarget
import host.vorv.healer.fixture.FieldTarget
import host.vorv.healer.fixture.FixtureTarget
import host.vorv.testutil.JavacFixture
import host.vorv.watchdog.UrlShadowLoader
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * M-3 pinned: PatchVerifier.verify had no test at all, and the audit found
 * that its parent-first loader compared the ORIGINAL class with itself, so
 * every patch "passed". These tests run the real comparison logic
 * (verifyWithLoader) against compiled fixtures.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PatchVerifierTest {

    private val fqcn = FixtureTarget::class.java.name

    private fun patchLoader(source: String): ClassLoader = loaderFor(fqcn, source)

    private fun loaderFor(target: String, source: String): ClassLoader = UrlShadowLoader(
        JavacFixture.compile(target, source).urls,
        javaClass.classLoader,
        setOf(target),
    )

    @Test
    fun `a complete patch passes and is marked as shadowing`() {
        val v = PatchVerifier.verifyWithLoader(
            patchLoader(
                """
                package host.vorv.healer.fixture;
                public class FixtureTarget {
                    // The Kotlin/Compose compiler emits this on the original.
                    public static final int ${'$'}stable = 0;
                    public FixtureTarget() {}
                    public String alpha() { return "patched-a"; }
                    public String beta() { return "patched-b"; }
                }
                """.trimIndent(),
            ),
            FixtureTarget::class.java,
        )
        assertTrue(
            "complete patch must pass: ctors=${v.missingConstructors} " +
                "methods=${v.missingMethods} fields=${v.missingFields} problems=${v.problems}",
            v.ok,
        )
        assertTrue("it must be the patch's class", v.shadowsOriginal)
        assertTrue(v.missingMethods.isEmpty())
        assertTrue(v.problems.isEmpty())
    }

    @Test
    fun `a patch with the same method bodies is rejected as not a code change`() {
        val v = PatchVerifier.verifyWithLoader(
            patchLoader(
                """
                package host.vorv.healer.fixture;
                public class FixtureTarget {
                    public static final int ${'$'}stable = 0;
                    public FixtureTarget() {}
                    public String alpha() { return "original-a"; }
                    public String beta() { return "original-b"; }
                }
                """.trimIndent(),
            ),
            FixtureTarget::class.java,
        )
        assertFalse(
            "same bodies must be rejected even when the API surface matches: problems=${v.problems}",
            v.ok,
        )
        assertTrue(
            "the rejection must name the unchanged body: ${v.problems}",
            v.problems.any { it.contains("body", ignoreCase = true) },
        )
    }

    @Test
    fun `a patch with a different method body is accepted when the surface is kept`() {
        val v = PatchVerifier.verifyWithLoader(
            patchLoader(
                """
                package host.vorv.healer.fixture;
                public class FixtureTarget {
                    public static final int ${'$'}stable = 0;
                    public FixtureTarget() {}
                    public String alpha() { return "fixed-a"; }
                    public String beta() { return "original-b"; }
                }
                """.trimIndent(),
            ),
            FixtureTarget::class.java,
        )
        assertTrue(
            "a different body with the same surface must pass: problems=${v.problems}",
            v.ok,
        )
    }

    @Test
    fun `a patch missing one public method is rejected and the method is named`() {
        val v = PatchVerifier.verifyWithLoader(
            patchLoader(
                """
                package host.vorv.healer.fixture;
                public class FixtureTarget {
                    // The Kotlin/Compose compiler emits this on the original.
                    public static final int ${'$'}stable = 0;
                    public FixtureTarget() {}
                    public String alpha() { return "patched-a"; }
                }
                """.trimIndent(),
            ),
            FixtureTarget::class.java,
        )
        assertFalse("a partial patch must be rejected", v.ok)
        assertTrue(
            "the missing method must be named: ${v.missingMethods}",
            v.missingMethods.any { it.contains("beta") },
        )
        assertTrue("the feedback must explain the rejection", v.asFeedback().contains("INCOMPLETE"))
    }

    @Test
    fun `a loader that returns the running original is rejected`() {
        val v = PatchVerifier.verifyWithLoader(
            FixtureTarget::class.java.classLoader!!,
            FixtureTarget::class.java,
        )
        assertFalse("comparing the original with itself must never pass", v.ok)
        assertFalse(v.shadowsOriginal)
        assertTrue(
            "the reason must say the patch dex was not used: ${v.problems}",
            v.problems.any { it.contains("running original") },
        )
    }

    // A-121: the field-type branch and the constructor branch had no fixture.
    @Test
    fun `a patch that changes a public field's type is rejected`() {
        val type = FieldTarget::class.java.name
        val v = PatchVerifier.verifyWithLoader(
            loaderFor(
                type,
                """
                package host.vorv.healer.fixture;
                public class FieldTarget {
                    public String count;
                    public FieldTarget(long count) {}
                    public String go() { return "patched"; }
                }
                """.trimIndent(),
            ),
            FieldTarget::class.java,
        )
        assertFalse("a changed field type must be rejected", v.ok)
        assertTrue(
            "the field and both types must be named: ${v.missingFields}",
            v.missingFields.any { it.contains("count") && it.contains("String") },
        )
    }

    @Test
    fun `a patch that drops the public constructor is rejected`() {
        val type = FieldTarget::class.java.name
        val v = PatchVerifier.verifyWithLoader(
            loaderFor(
                type,
                """
                package host.vorv.healer.fixture;
                public class FieldTarget {
                    public long count;
                    public FieldTarget() {}
                    public String go() { return "patched"; }
                }
                """.trimIndent(),
            ),
            FieldTarget::class.java,
        )
        assertFalse("a missing public constructor must be rejected", v.ok)
        assertTrue(
            "the missing constructor and its parameter must be named: ${v.missingConstructors}",
            v.missingConstructors.any { it.contains("constructor") && it.contains("long") },
        )
    }

    @Test
    fun `an abstract patch class is rejected`() {
        val type = FieldTarget::class.java.name
        val v = PatchVerifier.verifyWithLoader(
            loaderFor(
                type,
                """
                package host.vorv.healer.fixture;
                public abstract class FieldTarget {
                    public long count;
                    public FieldTarget(long count) {}
                    public String go() { return "patched"; }
                }
                """.trimIndent(),
            ),
            FieldTarget::class.java,
        )
        assertFalse("an abstract patch cannot be instantiated", v.ok)
        assertTrue(
            "the reason must say abstract or interface: ${v.problems}",
            v.problems.any { it.contains("abstract") },
        )
    }

    @Test
    fun `a patch for a registered tool without its dispatch interface is rejected`() {
        val type = host.vorv.tools.JsExecTool::class.java.name
        val v = PatchVerifier.verifyWithLoader(
            loaderFor(
                type,
                """
                package host.vorv.tools;
                public class JsExecTool {
                    public JsExecTool() {}
                }
                """.trimIndent(),
            ),
            host.vorv.tools.JsExecTool::class.java,
        )
        assertFalse(v.ok)
        assertTrue(
            "the missing dispatch interface must be named: ${v.problems}",
            v.problems.any { it.contains("dispatch interface") },
        )
    }

    /** #45: one.Bar and two.Bar share a simple name; only the binary name is identity. */
    @Test
    fun `a parameter type with the same simple name in another package is rejected`() {
        val v = PatchVerifier.verifyWithLoader(
            loaderFor(
                DependsTarget::class.java.name,
                """
                package host.vorv.healer.fixture;
                import host.vorv.healer.fixture.two.Bar;
                public class DependsTarget {
                    public DependsTarget() {}
                    public void take(Bar value) {}
                }
                """.trimIndent(),
            ),
            DependsTarget::class.java,
        )
        assertFalse(v.ok)
        // The feedback names the ORIGINAL signature that the patch no longer
        // provides; the simple name alone (Bar) would have matched two.Bar.
        assertTrue(
            "the missing full signature must be named: ${v.missingMethods}",
            v.missingMethods.any { it.contains("one.Bar") },
        )
        assertTrue("only take() may be missing: ${v.missingMethods}", v.missingMethods.size == 1)
    }

    /** #46: an unreadable surface is a reported failure, never an escaping Error. */
    @Test
    fun `a patch whose parameter type cannot be resolved is reported, not thrown`() {
        val patch = JavacFixture.compile(
            DependsTarget::class.java.name,
            """
            package host.vorv.healer.fixture;
            import host.vorv.healer.fixture.one.Bar;
            public class DependsTarget {
                public DependsTarget() {}
                public void take(Bar value) {}
            }
            """.trimIndent(),
        )
        // No parent loader: one.Bar cannot be resolved when the surface is read.
        val isolated = java.net.URLClassLoader(patch.urls, null)
        val v = PatchVerifier.verifyWithLoader(isolated, DependsTarget::class.java)
        assertFalse("a surface that cannot be read must not pass", v.ok)
        assertTrue("the reason must be stated: ${v.problems}", v.problems.isNotEmpty())
    }

    @Test
    fun `a dex without the class is rejected`() {
        val other = JavacFixture.compile(
            "host.vorv.healer.fixture.Unrelated",
            """
            package host.vorv.healer.fixture;
            public class Unrelated { public Unrelated() {} }
            """.trimIndent(),
        )
        val v = PatchVerifier.verifyWithLoader(
            UrlShadowLoader(other.urls, javaClass.classLoader!!, setOf(fqcn)),
            FixtureTarget::class.java,
        )
        assertFalse(v.ok)
        assertTrue(
            "the reason must name the missing class: ${v.problems}",
            v.problems.any { it.contains(fqcn) },
        )
    }
}
