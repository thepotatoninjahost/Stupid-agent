package host.vorv.forge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The bundled JVM could not boot on a phone or emulator for two reasons the
 * old argv hid: Android forbids execve from filesDir, so the launcher has to
 * stay in nativeLibraryDir while libjli derives java.home from argv[0]; and
 * the launchers were handed `-Djava.home=...` as ordinary arguments (javac
 * rejects that) and no `-XX:-UseBlockZeroing`, which HotSpot's AArch64 startup
 * needs when DC ZVA is prohibited (as under the emulator's ARM translation).
 */
class ForgeRuntimeLauncherTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class Fixture(val native: File, val home: File) {
        fun launcher(name: String): File = File(native, "libforge-$name.so").apply {
            parentFile.mkdirs()
            writeText("launcher $name")
        }

        fun homeBin(name: String): File = File(home, "bin/$name").apply {
            parentFile.mkdirs()
            writeText("copy of launcher $name")
        }
    }

    private fun fixture(): Fixture {
        val native = tmp.newFolder("native")
        val home = tmp.newFolder("jvm")
        return Fixture(native, home)
    }

    @Test
    fun `java runs through sh exec -a with the jvm home as argv0 and block zeroing off`() {
        val f = fixture()
        f.launcher("java")
        f.homeBin("java")

        val argv = forgeToolArgv(f.native, f.home, "java", listOf("-version"))

        assertEquals("/system/bin/sh", argv[0])
        assertEquals("-c", argv[1])
        assertEquals("a0=\"\$1\"; shift; exec -a \"\$a0\" \"\$@\"", argv[2])
        assertEquals("vorv-java", argv[3])
        assertEquals(f.homeBin("java").absolutePath, argv[4])
        assertEquals(f.launcher("java").absolutePath, argv[5])
        assertTrue("HotSpot must not build DC ZVA stubs on a CPU without ZVA", argv.contains("-XX:-UseBlockZeroing"))
        assertTrue(argv.contains("-Djava.home=${f.home.absolutePath}"))
        assertTrue(argv.contains("-Djava.io.tmpdir=${File(f.home.parentFile, "tmp").absolutePath}"))
        assertEquals("-version", argv.last())
    }

    @Test
    fun `javac jar and keytool take the jvm flag through -J not as tool arguments`() {
        val f = fixture()
        for (name in listOf("javac", "jar", "keytool")) {
            f.launcher(name)
            f.homeBin(name)
            val argv = forgeToolArgv(f.native, f.home, name, listOf("-version"))
            assertEquals(f.homeBin(name).absolutePath, argv[4])
            assertTrue(argv.contains("-J-XX:-UseBlockZeroing"))
            assertFalse("javac rejects a bare -XX flag", argv.contains("-XX:-UseBlockZeroing"))
            assertFalse("javac rejects a bare -Djava.home", argv.any { it.startsWith("-Djava.home=") })
            assertTrue(argv.contains("-J-Djava.io.tmpdir=${File(f.home.parentFile, "tmp").absolutePath}"))
            assertEquals("-version", argv.last())
        }
    }

    @Test
    fun `the layout check requires lib modules, jvm cfg and bin java`() {
        val home = tmp.newFolder("home")
        File(home, "lib").mkdirs()
        File(home, "lib/modules").writeText("image")
        File(home, "lib/jvm.cfg").writeText("-server KNOWN")
        File(home, "lib/jrt-fs.jar").writeText("jar")
        File(home, "lib/tzdb.dat").writeText("tz")
        File(home, "bin").mkdirs()
        File(home, "bin/java").writeText("copy")
        assertNull(forgeJvmLayoutProblems(home))

        File(home, "bin/java").delete()
        assertTrue(forgeJvmLayoutProblems(home)!!.contains("bin/java"))
        File(home, "bin/java").writeText("copy")

        File(home, "lib/jrt-fs.jar").delete()
        assertTrue(forgeJvmLayoutProblems(home)!!.contains("jrt-fs.jar"))
        File(home, "lib/jrt-fs.jar").writeText("jar")

        File(home, "lib/tzdb.dat").delete()
        assertTrue(forgeJvmLayoutProblems(home)!!.contains("tzdb.dat"))
        File(home, "lib/tzdb.dat").writeText("tz")

        File(home, "lib/jvm.cfg").delete()
        assertTrue(forgeJvmLayoutProblems(home)!!.contains("jvm.cfg"))
        File(home, "lib/jvm.cfg").writeText("-server KNOWN")

        File(home, "lib/modules").delete()
        assertTrue(forgeJvmLayoutProblems(home)!!.contains("lib/modules"))
    }

    @Test
    fun `provisioning copies the JVM libs into the home and leaves other native libs alone`() {
        val f = fixture()
        for (name in listOf("libforge-java.so", "libforge-javac.so", "libforge-proot.so",
            "libjvm.so", "libjava.so", "libmanagement_ext.so", "libandroid-shmem.so", "libc++_shared.so", "libzip.so",
            "libQnnHtpPrepare.so", "libgeniex.so")) {
            File(f.native, name).writeText(name)
        }
        val copies = forgeJvmNativeCopies(f.native, f.home).map { (from, to) ->
            from.name to to.relativeTo(f.home).invariantSeparatorsPath
        }.toMap()
        assertEquals("bin/java", copies["libforge-java.so"])
        assertEquals("bin/javac", copies["libforge-javac.so"])
        assertEquals("lib/server/libjvm.so", copies["libjvm.so"])
        assertEquals("lib/libjava.so", copies["libjava.so"])
        assertEquals("lib/libandroid-shmem.so", copies["libandroid-shmem.so"])
        assertEquals("lib/libc++_shared.so", copies["libc++_shared.so"])
        assertEquals("lib/libzip.so", copies["libzip.so"])
        assertEquals("lib/libmanagement_ext.so", copies["libmanagement_ext.so"])
        assertFalse(copies.containsKey("libQnnHtpPrepare.so"))
        assertFalse(copies.containsKey("libgeniex.so"))
        assertFalse(copies.containsKey("libforge-proot.so"))
    }

    @Test
    fun `kotlinc and d8 keep the whole java command prefix in order`() {
        val prefix = listOf(
            "/system/bin/sh", "-c", "script", "vorv-java",
            "/files/forge/jvm/bin/java", "/lib/libforge-java.so", "-XX:-UseBlockZeroing",
        )
        val work = tmp.newFolder("work")
        val kotlinc = ToolchainArgs.kotlincCommand(
            javaCommand = prefix,
            compilerClasspath = listOf(File(work, "kotlin.jar")),
            targetClasspath = listOf(File(work, "android.jar")),
            outputDir = File(work, "out"),
            sources = listOf(File(work, "Main.kt")),
        )
        assertEquals(prefix, kotlinc.take(prefix.size))
        val d8 = ToolchainArgs.d8Command(
            javaCommand = prefix,
            d8Jar = File(work, "d8.jar"),
            classFiles = listOf(File(work, "Main.class")),
            outputDir = File(work, "dex"),
            minApi = 24,
            androidJar = File(work, "android.jar"),
        )
        assertEquals(prefix, d8.take(prefix.size))
    }
}
