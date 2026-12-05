package host.vorv.healer

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #37: the owner approves one class; the rest of the file must come back
 * unchanged, including top-level code between the classes.
 */
class HealingAgentSiblingScopeTest {

    private val original = """
        package host.vorv.kernel

        import host.vorv.tools.Tool

        class Target {
            fun a() = 1
        }

        object Helper {
            fun keep() = 2
        }
    """.trimIndent()

    @Test
    fun `changing only the approved class is allowed`() {
        val fixed = original.replace("fun a() = 1", "fun a() = 3")
        assertEquals(emptyList<String>(), changedSiblingCode(original, fixed, "Target"))
    }

    @Test
    fun `a changed sibling is refused by name`() {
        val fixed = original.replace("fun keep() = 2", "fun keep() = 9")
        assertEquals(listOf("changed Helper"), changedSiblingCode(original, fixed, "Target"))
    }

    @Test
    fun `a removed sibling is refused`() {
        val fixed = original.substringBefore("object Helper")
        // Removing the class also leaves its text outside every block, which is
        // a second, truthful reason the file changed outside the approved class.
        assertEquals(
            listOf("changed code outside the classes", "removed Helper"),
            changedSiblingCode(original, fixed, "Target"),
        )
    }

    @Test
    fun `a new top-level class is refused`() {
        val fixed = original + "\n\nclass Extra\n"
        assertEquals(
            listOf("added Extra", "changed code outside the classes"),
            changedSiblingCode(original, fixed, "Target"),
        )
    }

    @Test
    fun `top-level code outside the classes cannot change`() {
        val fixed = original.replace("import host.vorv.tools.Tool", "import host.vorv.tools.Other")
        assertEquals(
            listOf("changed code outside the classes"),
            changedSiblingCode(original, fixed, "Target"),
        )
    }

    @Test
    fun `a nested class of the approved target may change`() {
        val before = "class Target {\n    class Inner { fun x() = 1 }\n}\n"
        val after = "class Target {\n    class Inner { fun x() = 2 }\n}\n"
        assertEquals(emptyList<String>(), changedSiblingCode(before, after, "Target"))
    }

    @Test
    fun `an annotation above a sibling is part of that sibling`() {
        val before = "class Target\n\n@Deprecated(\"x\")\nobject Helper\n"
        val after = "class Target\n\n@Deprecated(\"y\")\nobject Helper\n"
        assertEquals(listOf("changed Helper"), changedSiblingCode(before, after, "Target"))
    }
}
