package host.vorv.forge

/**
 * The payload file names, in ONE place (A-257).
 *
 * The names used to be hardcoded in [ForgeCompiler], [ForgeProbe] and
 * [ForgeRuntime] while `tools/forge/runtime-manifest.json` was the source of
 * truth. A version bump in the manifest fetched and packaged the new jar, then
 * the app looked for the old name on the phone and reported the payload
 * incomplete. [ToolchainInventoryTest] pins this list to the manifest, so the
 * two cannot drift in silence.
 */
object ForgeJars {
    const val KOTLIN_COMPILER = "kotlin-compiler-embeddable-2.4.21.jar"
    const val KOTLIN_STDLIB = "kotlin-stdlib-2.4.21.jar"
    const val COROUTINES = "kotlinx-coroutines-core-jvm-1.11.0.jar"
    const val ANNOTATIONS = "annotations-26.0.2.jar"
    const val D8 = "d8.jar"
    const val ANDROID = "android.jar"
    const val APKSIGNER = "apksigner.jar"

    /** The compiler's own classpath, in the order `kotlinc` needs it. */
    val COMPILER_CLASSPATH = listOf(KOTLIN_COMPILER, KOTLIN_STDLIB, COROUTINES, ANNOTATIONS)

    /** The manifest's `mavenFiles` entries, fetched from Maven Central. */
    val MAVEN = COMPILER_CLASSPATH

    /** The manifest's `sdkFiles` entries, copied out of the Android SDK. */
    val SDK = listOf(D8, ANDROID, APKSIGNER)

    /** Every jar the payload carries for the on-phone compiler. */
    val ALL = MAVEN + SDK
}
