package host.vorv.appbuild

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Order 8: the plan prompt must not invite extra values/manifest files by
 * default. A real model read "then layouts and other files" as a request for
 * a large model.xml that duplicated scaffold strings, and the whole job
 * stopped at the build.
 */
class PlanFilesGuidanceTest {

    @Test
    fun `the plan schema says extra files are only for real need`() {
        val schema = AppPlan.schemaText()
        assertTrue("schema must limit extra files: $schema", schema.contains("only when", ignoreCase = true))
        assertTrue("schema must say most apps need none: $schema", schema.contains("most apps", ignoreCase = true))
    }
}
