package host.vorv.knowledge

import host.vorv.data.entity.KnowledgeEntry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The chain walk is what answers a question no single stored sentence answers.
 * Its contract is the opposite of the loose matcher's: it never returns a row
 * that merely shares a word, and it stops at an ambiguity or a cycle instead
 * of producing a plausible-looking path.
 *
 * Every case drives [MemoryChainWalk.walk] through its per-hop entry point, the
 * one `memory_recall` uses, so no case can pass through an API production does
 * not have.
 */
class MemoryChainWalkTest {

    private fun walk(query: String, rows: List<KnowledgeEntry>): MemoryChainWalk.Chain? =
        runBlocking { MemoryChainWalk.walk(query) { rows } }

    private fun entry(id: String, content: String, topic: String = "note") = KnowledgeEntry(
        id = id,
        topic = topic,
        content = content,
        source = "memory_write",
        citationType = "memory",
    )

    @Test
    fun `a location question follows an in-chain to its terminal row`() {
        val rows = listOf(
            entry("bag-car", "The bag is in the car."),
            entry("key-bag", "The key is in the bag."),
        )
        val chain = walk("where is the key", rows)!!
        assertEquals(listOf("key-bag", "bag-car"), chain.steps.map { it.entry.id })
        assertEquals(listOf("key", "bag"), chain.steps.map { it.from })
        assertEquals(listOf("bag", "car"), chain.steps.map { it.to })
        assertNull(chain.conclusion)
    }

    @Test
    fun `contains yields only its inverse location edge, which the walk follows`() {
        val rows = listOf(entry("bag-key", "The bag contains the key."))
        val steps = MemoryChainWalk.stepsOf(rows[0])
        assertEquals(1, steps.size)
        assertEquals("key", steps[0].from)
        assertEquals("in", steps[0].relation)
        assertEquals("bag", steps[0].to)

        val chain = walk("where is the key", rows)!!
        assertEquals(listOf("bag-key"), chain.steps.map { it.entry.id })
        assertEquals(listOf("key"), chain.steps.map { it.from })
        assertEquals(listOf("bag"), chain.steps.map { it.to })
    }

    @Test
    fun `two different locations stop the walk instead of guessing`() {
        val rows = listOf(
            entry("bag", "The key is in the bag."),
            entry("drawer", "The key is in the drawer."),
        )
        assertNull(walk("where is the key", rows))
    }

    @Test
    fun `a cycle ends the chain instead of looping`() {
        val rows = listOf(
            entry("a-b", "A is in B."),
            entry("b-a", "B is in A."),
        )
        val chain = walk("where is A", rows)!!
        assertEquals(listOf("a-b"), chain.steps.map { it.entry.id })
    }

    @Test
    fun `a truth question follows implications to a false terminal`() {
        val rows = listOf(
            entry("x-y", "X implies Y."),
            entry("y-z", "Y implies Z."),
            entry("z-false", "Z is false."),
        )
        val chain = walk("is X true", rows)!!
        assertEquals(listOf("x-y", "y-z", "z-false"), chain.steps.map { it.entry.id })
        assertEquals("X is false.", chain.conclusion)
    }

    @Test
    fun `a true terminal reached through an implication confirms the asked value`() {
        val rows = listOf(
            entry("x-y", "X implies Y."),
            entry("y-true", "Y is true."),
        )
        val chain = walk("is X true", rows)!!
        assertEquals(2, chain.steps.size)
        assertNull(chain.conclusion)
    }

    @Test
    fun `a direct verdict is its own terminal`() {
        val rows = listOf(entry("x-false", "X is false."))
        val chain = walk("is X true", rows)!!
        assertEquals(listOf("x-false"), chain.steps.map { it.entry.id })
        assertEquals("X is false.", chain.conclusion)
    }

    @Test
    fun `a stored true and false verdict yields no conclusion`() {
        val rows = listOf(
            entry("x-y", "X implies Y."),
            entry("y-true", "Y is true."),
            entry("y-false", "Y is false."),
        )
        val chain = walk("is X true", rows)!!
        assertEquals(listOf("x-y"), chain.steps.map { it.entry.id })
        assertNull(chain.conclusion)
    }

    @Test
    fun `a sentence with no readable relation yields no edge`() {
        val rows = listOf(entry("porch", "The porch light is on."))
        assertTrue(MemoryChainWalk.stepsOf(rows[0]).isEmpty())
        assertNull(walk("where is the porch light", rows))
    }

    @Test
    fun `a multi-clause sentence is not split`() {
        val rows = listOf(entry("both", "The key is in the bag and the bag is in the car."))
        assertNull(walk("where is the key", rows))
    }

    @Test
    fun `a question the walk does not read is left alone without querying`() {
        val rows = listOf(entry("x-y", "X implies Y."))
        assertNull(walk("deployment key", rows))
        assertNull(walk("is A installed", rows))
        // `memory_recall` relies on this: it no longer pre-checks the question
        // before calling the walk, so the walk itself must ask for nothing.
        val unread = runBlocking {
            MemoryChainWalk.walk("deployment key") {
                error("an unread question must not ask for rows")
            }
        }
        assertNull(unread)
    }

    @Test
    fun `case and articles do not change the entity`() {
        val rows = listOf(
            entry("bag-car", "The Bag is in the Car."),
            entry("key-bag", "The Key is in the Bag."),
        )
        val chain = walk("Where is the key?", rows)!!
        assertEquals(listOf("key-bag", "bag-car"), chain.steps.map { it.entry.id })
    }

    @Test
    fun `the walk asks only for the entities it reaches`() {
        val store = mapOf(
            "key" to listOf(entry("key-bag", "The key is in the bag.")),
            "bag" to listOf(entry("bag-car", "The bag is in the car.")),
            "car" to listOf(entry("car-red", "The car is red.")),
        )
        val asked = mutableListOf<String>()
        val chain = runBlocking {
            MemoryChainWalk.walk("where is the key") { entity ->
                asked += entity
                store[entity].orEmpty()
            }
        }!!
        assertEquals(listOf("key", "bag", "car"), asked)
        assertEquals(listOf("key-bag", "bag-car"), chain.steps.map { it.entry.id })
    }

    @Test
    fun `a truth walk asks once per hop`() {
        val store = mapOf(
            "x" to listOf(entry("x-y", "X implies Y.")),
            "y" to listOf(entry("y-z", "Y implies Z.")),
            "z" to listOf(entry("z-false", "Z is false.")),
        )
        val asked = mutableListOf<String>()
        val chain = runBlocking {
            MemoryChainWalk.walk("is X true") { entity ->
                asked += entity
                store[entity].orEmpty()
            }
        }!!
        assertEquals(listOf("x", "y", "z"), asked)
        assertEquals("X is false.", chain.conclusion)
    }

    @Test
    fun `relation verbs the walk does not follow yield no edge`() {
        for (sentence in listOf(
            "The key needs a bag.",
            "Alice owns the bag.",
            "The key links to the bag.",
            "The key depends on the bag.",
        )) {
            assertTrue(sentence, MemoryChainWalk.stepsOf(entry("verb", sentence)).isEmpty())
        }
    }
}
