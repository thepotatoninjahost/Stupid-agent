package host.vorv.forge.res

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The resource compiler, on its own: strings, colors, themes, a layout with
 * ids, a drawable and an adaptive icon. The bytes are checked here by their
 * documented headers; the end-to-end test checks the finished APK with the real
 * `aapt2`, which is the only authority on whether Android reads them.
 */
class ResCompilerTest {

    private val strings = """
        <?xml version="1.0" encoding="utf-8"?>
        <resources>
            <string name="app_name">Notes</string>
            <string name="home_title">My notes</string>
        </resources>
    """.trimIndent()

    private val colors = """
        <?xml version="1.0" encoding="utf-8"?>
        <resources>
            <color name="primary">#FF3355</color>
            <color name="background">#FFFFFFFF</color>
        </resources>
    """.trimIndent()

    private val themes = """
        <?xml version="1.0" encoding="utf-8"?>
        <resources>
            <style name="AppTheme" parent="android:Theme.Material.Light.NoActionBar">
                <item name="android:colorPrimary">@color/primary</item>
                <item name="android:windowBackground">@color/background</item>
            </style>
        </resources>
    """.trimIndent()

    private val layout = """
        <?xml version="1.0" encoding="utf-8"?>
        <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:orientation="vertical"
            android:layout_width="match_parent"
            android:layout_height="match_parent"
            android:padding="20dp"
            android:background="@color/background">
            <TextView android:id="@+id/title"
                android:layout_width="wrap_content"
                android:layout_height="wrap_content"
                android:text="@string/home_title"
                android:textSize="26sp"/>
            <LinearLayout android:id="@+id/list"
                android:layout_width="match_parent"
                android:layout_height="wrap_content"
                android:orientation="vertical"/>
        </LinearLayout>
    """.trimIndent()

    private val drawable = """
        <shape xmlns:android="http://schemas.android.com/apk/res/android" android:shape="rectangle">
            <solid android:color="@color/primary"/>
        </shape>
    """.trimIndent()

    private val adaptive = """
        <adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
            <background android:drawable="@color/primary"/>
            <foreground android:drawable="@drawable/block"/>
        </adaptive-icon>
    """.trimIndent()

    private val manifest = """
        <?xml version="1.0" encoding="utf-8"?>
        <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="host.vorv.app.notes">
            <uses-sdk android:minSdkVersion="24" android:targetSdkVersion="34"/>
            <application android:label="@string/app_name" android:icon="@mipmap/ic_launcher"
                android:theme="@style/AppTheme">
                <activity android:name="host.vorv.app.Main" android:exported="true">
                    <intent-filter>
                        <action android:name="android.intent.action.MAIN"/>
                        <category android:name="android.intent.category.LAUNCHER"/>
                    </intent-filter>
                </activity>
            </application>
        </manifest>
    """.trimIndent()

    @Test
    fun `strings colors themes layouts drawables and an icon all compile`() {
        val res = tree()
        val compiled = ResCompiler("host.vorv.app.notes", "Notes").compile(res, manifest)

        for (key in listOf(
            "string/app_name", "string/home_title", "color/primary", "style/AppTheme",
            "layout/activity_main", "id/list", "id/title", "drawable/block", "mipmap/ic_launcher",
        )) {
            assertNotNull("the table has no id for $key", compiled.ids[key])
        }
        assertEquals("the type is not part of the id", 0x7f, (compiled.ids.getValue("string/app_name") ushr 24))

        // RES_TABLE_TYPE = 0x0002, header size 12 (the size is at offset 2).
        assertEquals(0x02, compiled.arsc[0].toInt() and 0xff)
        assertEquals(12, le16(compiled.arsc, 2))
        // RES_XML_TYPE = 0x0003, header size 8.
        assertEquals(0x03, compiled.manifest[0].toInt() and 0xff)
        assertEquals(8, le16(compiled.manifest, 2))
        assertTrue("the manifest must carry the activity name", compiled.manifest.containsAscii("host.vorv.app.Main"))

        assertTrue(compiled.resFiles.containsKey("res/layout/activity_main.xml"))
        assertTrue(compiled.resFiles.containsKey("res/drawable/block.xml"))
        assertTrue(compiled.resFiles.containsKey("res/mipmap-anydpi-v26/ic_launcher.xml"))
        assertTrue(compiled.resFiles.containsKey("res/mipmap-mdpi/ic_launcher.png"))
        val layoutBytes = compiled.resFiles.getValue("res/layout/activity_main.xml")
        assertEquals("a layout must be binary XML", 0x03, layoutBytes[0].toInt() and 0xff)

        assertTrue("the R class must be Kotlin", compiled.rClass.contains("object R"))
        assertTrue(compiled.rClass.contains("activity_main"))
        assertTrue(compiled.rClass.contains("list"))
    }

    @Test
    fun `a layout with an attribute this compiler does not know fails, naming the file`() {
        val res = tree()
        File(res, "layout/activity_main.xml").writeText(
            layout.replace("android:padding=\"20dp\"", "android:frobnicate=\"yes\""),
        )
        try {
            ResCompiler("host.vorv.app.notes", "Notes").compile(res, manifest)
            fail("an unknown attribute must not compile")
        } catch (e: ResCompiler.ResException) {
            assertTrue("the failure must name the layout: ${e.message}", e.message!!.contains("activity_main.xml"))
            assertTrue("the failure must name the attribute: ${e.message}", e.message!!.contains("frobnicate"))
        }
    }

    @Test
    fun `a reference to a resource that does not exist fails, naming the reference`() {
        val res = tree()
        File(res, "layout/activity_main.xml").writeText(
            layout.replace("@string/home_title", "@string/no_such_string"),
        )
        try {
            ResCompiler("host.vorv.app.notes", "Notes").compile(res, manifest)
            fail("a dangling reference must not compile")
        } catch (e: ResCompiler.ResException) {
            assertTrue("the failure must name the reference: ${e.message}", e.message!!.contains("no_such_string"))
        }
    }

    @Test
    fun `a broken layout fails the compile and names the file`() {
        val res = tree()
        File(res, "layout/activity_main.xml").writeText("<LinearLayout><TextView></LinearLayout>")
        try {
            ResCompiler("host.vorv.app.notes", "Notes").compile(res, manifest)
            fail("broken XML must not compile")
        } catch (e: ResCompiler.ResException) {
            assertTrue("the failure must name the layout: ${e.message}", e.message!!.contains("activity_main.xml"))
            assertTrue("the failure must say it is XML: ${e.message}", e.message!!.contains("XML"))
        }
    }

    @Test
    fun `a values file that repeats a name is refused`() {
        val res = tree()
        File(res, "values/colors_again.xml").writeText(
            "<resources><color name=\"primary\">#000000</color></resources>",
        )
        try {
            ResCompiler("host.vorv.app.notes", "Notes").compile(res, manifest)
            fail("a repeated resource name must not compile")
        } catch (e: ResCompiler.ResException) {
            assertTrue("the failure must name the resource: ${e.message}", e.message!!.contains("primary"))
        }
    }

    /** A small res/ tree with one of everything the scaffold writes. */
    private fun tree(): File {
        val root = Files.createTempDirectory("res-compiler").toFile()
        fun write(path: String, text: String) {
            val file = File(root, path)
            file.parentFile.mkdirs()
            file.writeText(text)
        }
        write("values/strings.xml", strings)
        write("values/colors.xml", colors)
        write("values/themes.xml", themes)
        write("layout/activity_main.xml", layout)
        write("drawable/block.xml", drawable)
        write("mipmap-anydpi-v26/ic_launcher.xml", adaptive)
        for (density in listOf("mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi")) {
            val png = File(root, "mipmap-$density/ic_launcher.png")
            png.parentFile.mkdirs()
            png.writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3))
        }
        return root
    }

    private fun ByteArray.containsAscii(text: String): Boolean =
        String(this, Charsets.ISO_8859_1).contains(text)

    private fun le16(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xff) or ((b[at + 1].toInt() and 0xff) shl 8)
}
