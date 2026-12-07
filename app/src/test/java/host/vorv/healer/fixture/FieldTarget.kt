package host.vorv.healer.fixture

/**
 * A target with a real public field, for the PatchVerifier field/constructor
 * branches (A-121). The Java patch fixtures reuse this FQCN.
 */
class FieldTarget(@JvmField val count: Long = 0L) {
    fun go(): String = "original"
}
