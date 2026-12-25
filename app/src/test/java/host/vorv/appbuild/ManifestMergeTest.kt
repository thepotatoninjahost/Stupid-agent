package host.vorv.appbuild

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ManifestMergeTest {

    private val base = """
        <?xml version="1.0" encoding="utf-8"?>
        <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="host.vorv.app.notes">
            <application android:label="@string/app_name">
                <activity android:name="host.vorv.app.Main" android:exported="true"/>
            </application>
        </manifest>
    """.trimIndent()

    private val extra = """
        <manifest xmlns:android="http://schemas.android.com/apk/res/android">
            <application>
                <activity android:name=".InfoActivity" android:exported="false"/>
            </application>
        </manifest>
    """.trimIndent()

    @Test
    fun `an extra activity is merged with its full class name`() {
        val result = ManifestMerge.merge(base, extra, "host.vorv.app")
        assertTrue("expected Ok, got $result", result is ManifestMerge.Result.Ok)
        val merged = (result as ManifestMerge.Result.Ok).merged
        assertEquals(listOf("host.vorv.app.InfoActivity"), merged.activities)
        assertTrue("the merged text must carry the activity", merged.text.contains("host.vorv.app.InfoActivity"))
        assertTrue("the base launcher must survive", merged.text.contains("host.vorv.app.Main"))
        assertTrue("the package must survive", merged.text.contains("host.vorv.app.notes"))
    }

    @Test
    fun `a permission is refused, and named`() {
        val bad = """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                <uses-permission android:name="android.permission.INTERNET"/>
            </manifest>
        """.trimIndent()
        val result = ManifestMerge.merge(base, bad, "host.vorv.app")
        assertTrue("expected Bad, got $result", result is ManifestMerge.Result.Bad)
        val reason = (result as ManifestMerge.Result.Bad).reason
        assertTrue("the refusal must name the element: $reason", reason.contains("uses-permission"))
    }

    @Test
    fun `an activity outside the app package is refused`() {
        val bad = """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                <application>
                    <activity android:name="com.other.Evil"/>
                </application>
            </manifest>
        """.trimIndent()
        val result = ManifestMerge.merge(base, bad, "host.vorv.app")
        assertTrue("expected Bad, got $result", result is ManifestMerge.Result.Bad)
        assertTrue((result as ManifestMerge.Result.Bad).reason.contains("com.other.Evil"))
    }

    @Test
    fun `a fragment that is not XML is refused`() {
        val result = ManifestMerge.merge(base, "I added a screen for you.", "host.vorv.app")
        assertTrue(result is ManifestMerge.Result.Bad)
    }
}
