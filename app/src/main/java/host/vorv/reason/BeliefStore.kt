package host.vorv.reason

/** Long-term belief store. Room persistence can wrap the same shape. */
interface BeliefStore {
    fun get(key: String): Belief?
    fun put(belief: Belief)
    fun all(): List<Belief>
    fun remove(key: String)
}

/** Deterministic in-memory store used by the core and unit tests. */
class InMemoryBeliefStore : BeliefStore {
    private val map = LinkedHashMap<String, Belief>()

    @Synchronized
    override fun get(key: String): Belief? = map[key]

    @Synchronized
    override fun put(belief: Belief) {
        map[belief.key] = belief
    }

    @Synchronized
    override fun all(): List<Belief> = map.values.toList()

    @Synchronized
    override fun remove(key: String) {
        map.remove(key)
    }
}
