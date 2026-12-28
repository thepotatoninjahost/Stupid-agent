package host.vorv.reason

/** Long-term belief store. Room persistence can wrap the same shape. */
interface BeliefStore {
    fun get(key: String): Belief?
    fun put(belief: Belief)
    fun all(): List<Belief>
    fun remove(key: String)

    /**
     * One evidence row by its id.
     *
     * A citation resolves an evidence id to the row a reader can open. That
     * lookup must not walk the whole store: a proof can cite many evidence
     * rows and the store can hold many beliefs. Implementations that persist
     * answer this with an indexed query.
     */
    fun evidenceById(id: String): Evidence?

    /**
     * Every evidence row whose id starts with [prefix].
     *
     * The flat-memory bridge owns its evidence rows by a deterministic id
     * prefix, and it has to find the ones it owns on every turn. Asking for
     * them by prefix keeps that lookup a range read instead of a walk over
     * every belief in the store.
     */
    fun evidenceWithPrefix(prefix: String): List<Evidence>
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

    @Synchronized
    override fun evidenceById(id: String): Evidence? {
        for (belief in map.values) {
            for (evidence in belief.evidence) {
                if (evidence.id == id) return evidence
            }
        }
        return null
    }

    @Synchronized
    override fun evidenceWithPrefix(prefix: String): List<Evidence> {
        val rows = mutableListOf<Evidence>()
        for (belief in map.values) {
            for (evidence in belief.evidence) {
                if (evidence.id.startsWith(prefix)) rows += evidence
            }
        }
        return rows
    }
}
