package host.vorv.appbuild

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectMapTest {

    private val store = ProjectMap.Source(
        "src/Store.kt",
        """
        package app
        class Store {
            fun all(): List<String> = emptyList()
        }
        """.trimIndent(),
    )

    private val ui = ProjectMap.Source(
        "src/Ui.kt",
        """
        package app
        object Ui {
            fun draw(store: Store) {
                store.all()
            }
        }
        """.trimIndent(),
    )

    @Test
    fun `it names every file and its declarations`() {
        val map = ProjectMap.build(listOf(store, ui))
        assertTrue(map, map.contains("src/Store.kt"))
        assertTrue(map, map.contains("Store"))
        assertTrue(map, map.contains("src/Ui.kt"))
        assertTrue(map, map.contains("not type-checked"))
    }

    @Test
    fun `it says who mentions what, from the text`() {
        val map = ProjectMap.build(listOf(store, ui))
        assertTrue(map, map.contains("Store <- src/Ui.kt"))
    }

    @Test
    fun `it says which file can break when this one changes`() {
        val map = ProjectMap.build(listOf(store, ui))
        assertTrue(map, map.contains("IF A FILE CHANGES"))
        assertTrue(map, map.contains("src/Store.kt -> src/Ui.kt"))
    }

    @Test
    fun `a file that mentions nothing has no impact line`() {
        val lonely = ProjectMap.Source("src/Lonely.kt", "package app\nclass Lonely")
        val map = ProjectMap.build(listOf(lonely))
        assertTrue(map, map.contains("no file depends on another by name"))
    }

    @Test
    fun `the map is cut at its budget and says so`() {
        val many = (1..200).map { i ->
            ProjectMap.Source("src/File$i.kt", "package app\nclass Type$i" + "\n// padding ".repeat(40))
        }
        val map = ProjectMap.build(many, budgetChars = 1_000)
        assertTrue("a cut map must say it was cut", map.contains("map cut at 1000 chars"))
        assertTrue(map.length < 1_400)
    }

    @Test
    fun `the cache returns the same map for the same bytes and rebuilds after an edit`() {
        val first = ProjectMap.map(listOf(store, ui), budgetChars = 4_000)
        val second = ProjectMap.map(listOf(store, ui), budgetChars = 4_000)
        assertTrue("same bytes must give the same map", first == second)
        val edited = ProjectMap.map(
            listOf(store, ui.copy(text = ui.text + "\n// changed")),
            budgetChars = 4_000,
        )
        assertFalse("an edited file must not reuse the old map", edited == second)
    }

    @Test
    fun `an empty project says so instead of pretending a map`() {
        assertTrue(ProjectMap.build(emptyList()).contains("no source files"))
    }
}
