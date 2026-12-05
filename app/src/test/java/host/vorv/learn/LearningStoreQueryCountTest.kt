package host.vorv.learn

import host.vorv.data.dao.LearningDao
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * #60: `LearningStore.record` ran `count()` twice per inserted row — once to
 * decide whether the table was over its cap and once to size the delete. On the
 * ingest path of every interaction that is two aggregate queries where one is
 * enough. This counts the calls the store actually makes; Room is not needed to
 * answer "how many times did you ask the table its size".
 */
class LearningStoreQueryCountTest {

    private class CountingDao(private val size: Int) : InvocationHandler {
        var countCalls = 0
        var deleteCalls = 0
        var lastDeleted = -1

        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? =
            when (method.name) {
                "count" -> {
                    countCalls++
                    size
                }
                "byKey" -> null
                "upsert" -> 0L
                "deleteLowestWeight" -> {
                    deleteCalls++
                    lastDeleted = args!![0] as Int
                    Unit
                }
                "toString" -> "CountingDao"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.get(0)
                else -> error("unexpected DAO call ${method.name}")
            }
    }

    private fun dao(size: Int): Pair<LearningDao, CountingDao> {
        val handler = CountingDao(size)
        val proxy = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(LearningDao::class.java),
            handler,
        ) as LearningDao
        return proxy to handler
    }

    private fun row() = LearningLedger.Row(
        ts = 1_700_000_000_000,
        kind = LearningLedger.Kind.CHAT_ASSISTANT,
        inputText = "what is the release key",
        outputText = "it is not stored here",
    )

    @Test
    fun `one insert asks the table its size once`() = runBlocking {
        val (learning, counter) = dao(size = 3)
        LearningStore(learning).record(row())
        assertEquals("count() calls for one insert", 1, counter.countCalls)
        assertEquals(0, counter.deleteCalls)
    }

    @Test
    fun `the same single count sizes the delete`() = runBlocking {
        val over = LearningLedger.MAX_ROWS + 5
        val (learning, counter) = dao(size = over)
        LearningStore(learning).record(row())
        assertEquals(1, counter.countCalls)
        assertEquals(1, counter.deleteCalls)
        assertEquals("the five rows over the cap are deleted", 5, counter.lastDeleted)
        assertTrue(over > LearningLedger.MAX_ROWS)
    }
}
