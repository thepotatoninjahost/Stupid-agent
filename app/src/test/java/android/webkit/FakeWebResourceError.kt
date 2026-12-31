package android.webkit

/**
 * A [WebResourceError] for tests.
 *
 * The real class has a package-private constructor, so a test cannot build one
 * outside `android.webkit`. This lives in that package for that reason: it is
 * the only way to hand the guarded client a real error object and check that
 * the reason survives the callback.
 */
class FakeWebResourceError(
    private val code: Int,
    private val text: String,
) : WebResourceError() {
    override fun getErrorCode(): Int = code
    override fun getDescription(): CharSequence = text
}
