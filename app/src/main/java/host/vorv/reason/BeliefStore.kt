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

    /**
     * Every evidence row with [prefix] whose citation is [citationRef].
     *
     * The flat-memory bridge owns its evidence rows by a deterministic id
     * prefix and cites the flat row each one came from. When a flat row is
     * retired or edited, the bridge has to find exactly its own evidence for
     * that row: the prefix keeps it from touching evidence it does not own,
     * and the citation keeps the lookup proportional to one row instead of
     * every row the bridge ever imported.
     */
    fun evidenceWithPrefixAndCitation(prefix: String, citationRef: String): List<Evidence>

    /**
     * Every belief whose relation is [relation], with its evidence.
     *
     * A question only ever needs the relations its own rules can use: the
     * question's relation, and the two relations of the built-in rule that
     * derives it. Asking by relation keeps a query from reading the whole
     * truth layer — every belief and every evidence row in it — to answer one
     * question.
     */
    fun beliefsWithRelation(relation: String): List<Belief>

    /**
     * Every belief whose subject is [subject], with its evidence.
     *
     * A correction and an explicit forget both look for the beliefs that
     * mention one subject, and both are found by the index on `subject`.
     */
    fun beliefsWithSubject(subject: String): List<Belief>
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

    @Synchronized
    override fun evidenceWithPrefixAndCitation(prefix: String, citationRef: String): List<Evidence> {
        val rows = mutableListOf<Evidence>()
        for (belief in map.values) {
            for (evidence in belief.evidence) {
                if (evidence.id.startsWith(prefix) && evidence.citationRef == citationRef) rows += evidence
            }
        }
        return rows
    }

    @Synchronized
    override fun beliefsWithRelation(relation: String): List<Belief> =
        map.values.filter { it.term.relation == relation }

    @Synchronized
    override fun beliefsWithSubject(subject: String): List<Belief> =
        map.values.filter { it.term.subject == subject }
}
