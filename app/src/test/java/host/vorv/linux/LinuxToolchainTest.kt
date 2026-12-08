package host.vorv.linux

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.apache.commons.compress.archivers.ar.ArArchiveEntry
import org.apache.commons.compress.archivers.ar.ArArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/**
 * The toolchain is 203 MB from the internet, unpacked into the guest by dpkg-deb.
 * These tests cover what can silently ruin that: believing a wrong archive, never
 * noticing that dpkg-deb failed, and stamping a half-install as finished.
 *
 * The guest is simulated: `dpkg-deb -x` is stood in for by a plain tar extract, so
 * the download, sha256 check, exit-code handling and stamp logic are the real ones.
 * Whether Debian's own dpkg-deb accepts the packages is a phone question.
 */
class LinuxToolchainTest {

    private val server = MockWebServer()
    private val work: File = Files.createTempDirectory("vorv-toolchain").toFile()
    private val commands = mutableListOf<String>()
    private var forkServed = false

    @After fun tearDown() {
        server.shutdown()
        work.deleteRecursively()
    }

    private fun deb(files: Map<String, Pair<String, Int>>): ByteArray {
        val data = ByteArrayOutputStream()
        TarArchiveOutputStream(GzipCompressorOutputStream(data)).use { tar ->
            files.forEach { (path, spec) ->
                val bytes = spec.first.toByteArray()
                tar.putArchiveEntry(
                    TarArchiveEntry(path).apply { size = bytes.size.toLong(); mode = spec.second },
                )
                tar.write(bytes)
                tar.closeArchiveEntry()
            }
        }
        val out = ByteArrayOutputStream()
        ArArchiveOutputStream(out).use { ar ->
            val payload = data.toByteArray()
            ar.putArchiveEntry(ArArchiveEntry("data.tar.gz", payload.size.toLong()))
            ar.write(payload)
            ar.closeArchiveEntry()
        }
        return out.toByteArray()
    }

    private fun sha(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun pkg(name: String, bytes: ByteArray, shaOverride: String? = null) =
        LinuxToolchain.Package(
            name = name,
            version = "1.0",
            url = server.url("/$name.deb").toString(),
            sha256 = shaOverride ?: sha(bytes),
            size = bytes.size.toLong(),
        )

    /** A guest that answers like Debian would, and unpacks what it is handed. */
    private fun guest(
        rootfs: File,
        hasDpkg: Boolean = true,
        unpackExit: Int = 0,
        failNames: Set<String> = emptySet(),
        failMulti: Boolean = false,
        silentBatchFail: Boolean = false,
        forkOnce: Boolean = false,
    ): suspend (String) -> LinuxSystem.Shell = { command ->
        commands += command
        when {
            command.startsWith("command -v dpkg-deb") ->
                if (hasDpkg) LinuxSystem.Shell(0, "/usr/bin/dpkg-deb", null, false)
                else LinuxSystem.Shell(1, "", "not found", false)
            command.startsWith("J=") ->
                LinuxSystem.Shell(0, "JAVA_HOME=/usr/lib/jvm/java-17-openjdk-arm64", null, false)
            command == LinuxToolchain.VERIFY_COMMAND ->
                if (File(rootfs, "usr/bin/javac").canExecute() && File(rootfs, "usr/bin/aapt").canExecute()) {
                    LinuxSystem.Shell(0, "", null, false)
                } else {
                    LinuxSystem.Shell(1, "", null, false)
                }
            command.contains("for f in") -> {
                val paths = Regex("'([^']*\\.deb)'").findAll(command).map { it.groupValues[1] }.toList()
                when {
                    // A-157: a session that dies with NOTHING in its output.
                    silentBatchFail -> LinuxSystem.Shell(4, "", null, false)
                    // A-157: proot's own fork refusal, which earns one clean
                    // whole-batch retry before any package is blamed.
                    forkOnce && !forkServed && paths.size > 1 -> {
                        forkServed = true
                        LinuxSystem.Shell(4, "fork(): Resource temporarily unavailable", null, false)
                    }
                    failMulti && paths.size > 1 -> {
                    // A whole session dies, exactly as proot did on the phone in
                    // 0.9.7: every package in the batch looks broken, and none of
                    // them is.
                    val names = paths.map { File(it).name }
                    LinuxSystem.Shell(
                        4,
                        names.joinToString("\n") { "@@FAILED $it" } + "\n" +
                            LinuxToolchain.MISSING_MARK + " " + names.joinToString(" "),
                        null,
                        false,
                    )
                    }
                    else -> {
                    val log = StringBuilder()
                    val failed = mutableListOf<String>()
                    paths.forEach { path ->
                        val name = File(path).name
                        log.appendLine("@@PKG $name")
                        if (unpackExit == 0 && name !in failNames) {
                            val deb = File(rootfs, LinuxToolchain.DEBS_IN_GUEST.trim('/') + "/" + name)
                            unpackForTest(deb, rootfs)
                            log.appendLine("@@OK $name")
                        } else {
                            failed += name
                            log.appendLine("@@FAILED $name")
                            log.appendLine("proot error: execve(\"/bin/sh\"): No such file or directory")
                        }
                    }
                    if (failed.isEmpty()) LinuxSystem.Shell(0, log.toString(), null, false)
                    else LinuxSystem.Shell(
                        4,
                        log.appendLine("${LinuxToolchain.MISSING_MARK} ${failed.joinToString(" ")}").toString(),
                        null,
                        false,
                    )
                    }
                }
            }
            else -> LinuxSystem.Shell(127, "", "unexpected command", false)
        }
    }

    /** Stand-in for dpkg-deb: lay the payload down with the modes it carries. */
    private fun unpackForTest(deb: File, rootfs: File) {
        var payload: ByteArrayOutputStream? = null
        deb.inputStream().use { raw ->
            org.apache.commons.compress.archivers.ar.ArArchiveInputStream(raw).use { ar ->
                while (true) {
                    val entry = ar.nextEntry ?: break
                    if (!entry.name.startsWith("data.tar")) continue
                    payload = ByteArrayOutputStream().also { ar.copyTo(it) }
                }
            }
        }
        TarArchiveInputStream(GzipCompressorInputStream(ByteArrayInputStream(payload!!.toByteArray()))).use { tar ->
            while (true) {
                val entry = tar.nextEntry ?: break
                val target = File(rootfs, entry.name)
                if (entry.isDirectory) { target.mkdirs(); continue }
                target.parentFile?.mkdirs()
                target.outputStream().use { tar.copyTo(it) }
                target.setExecutable((entry.mode and 0b001_000_000) != 0, false)
            }
        }
    }

    @Test
    fun `a package whose bytes do not match its sha256 is refused and nothing lands`() = runTest {
        val bytes = deb(mapOf("usr/bin/javac" to ("#!/bin/sh\n" to 0b111_101_101)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(bytes)))
        val rootfs = File(work, "rootfs")
        val result = LinuxToolchain(rootfs, runInGuest = guest(rootfs))
            .install(listOf(pkg("openjdk", bytes, shaOverride = "0".repeat(64)))) { }

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.startsWith("REFUSED"))
        assertFalse(File(rootfs, "usr/bin/javac").exists())
        assertFalse(commands.any { it.startsWith("dpkg-deb -x") })
    }

    @Test
    fun `every verified package is handed to dpkg-deb inside the guest and an exit 0 stamps the install`() = runTest {
        val bytes = deb(
            mapOf(
                "usr/bin/javac" to ("#!/bin/sh\n" to 0b111_101_101),
                "usr/bin/aapt" to ("#!/bin/sh\n" to 0b111_101_101),
            ),
        )
        server.enqueue(MockResponse().setBody(okio.Buffer().write(bytes)))
        val rootfs = File(work, "rootfs")
        val seen = mutableListOf<String>()
        val result = LinuxToolchain(rootfs, runInGuest = guest(rootfs))
            .install(listOf(pkg("jdk", bytes))) { seen += it.line() }

        assertTrue(result.exceptionOrNull()?.message, result.isSuccess)
        assertTrue(File(rootfs, "usr/bin/javac").canExecute())
        assertTrue(
            commands.any {
                it.contains("dpkg-deb -x") && it.contains("'${LinuxToolchain.DEBS_IN_GUEST}/jdk_1.0.deb'")
            },
        )
        assertTrue(File(rootfs, LinuxToolchain.STAMP_PATH).isFile)
        // The link step is what makes /usr/bin/javac exist after dpkg-deb -x.
        assertTrue(commands.any { it.startsWith("J=") })
        assertTrue(File(rootfs, LinuxToolchain.STAMP_PATH).readText().contains("JAVA_HOME=/usr/lib/jvm/"))
        assertTrue(seen.isNotEmpty())
        assertTrue(seen.last().contains("1/1 packages"))
    }

    @Test
    fun `a dpkg-deb that fails is reported and nothing is stamped`() = runTest {
        val bytes = deb(mapOf("usr/bin/javac" to ("x" to 0b111_101_101)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(bytes)))
        val rootfs = File(work, "rootfs")
        val result = LinuxToolchain(rootfs, runInGuest = guest(rootfs, unpackExit = 2))
            .install(listOf(pkg("jdk", bytes))) { }

        assertTrue(result.isFailure)
        val message = result.exceptionOrNull()!!.message!!
        assertTrue(message, message.contains("could not be unpacked inside the guest: jdk_1.0.deb"))
        assertFalse(File(rootfs, LinuxToolchain.STAMP_PATH).exists())
    }

    @Test
    fun `a guest without dpkg-deb is reported, not half-installed`() = runTest {
        val bytes = deb(mapOf("usr/bin/javac" to ("x" to 0b111_101_101)))
        val rootfs = File(work, "rootfs")
        val result = LinuxToolchain(rootfs, runInGuest = guest(rootfs, hasDpkg = false))
            .install(listOf(pkg("jdk", bytes))) { }

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("no dpkg-deb"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a package set without javac or aapt is reported by the guest check, not stamped`() = runTest {
        val bytes = deb(mapOf("usr/share/doc/readme" to ("x" to 0b110_100_100)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(bytes)))
        val rootfs = File(work, "rootfs")
        val result = LinuxToolchain(rootfs, runInGuest = guest(rootfs))
            .install(listOf(pkg("docs", bytes))) { }

        assertTrue(result.isFailure)
        val why = result.exceptionOrNull()!!.message!!
        assertTrue("the message must say the tools cannot run: $why", why.contains("cannot run them"))
        assertTrue("and it must name what was checked: $why", why.contains("javac") && why.contains("ld-linux"))
        assertFalse(File(rootfs, LinuxToolchain.STAMP_PATH).exists())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a package the guest refuses is named, with what proot said, and nothing is stamped`() = runTest {
        val bytes = deb(mapOf("usr/share/doc/a" to ("a" to 0b110_100_100)))
        val other = deb(mapOf("usr/share/doc/b" to ("b" to 0b110_100_100)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(bytes)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(other)))
        val rootfs = File(work, "rootfs")
        val result = LinuxToolchain(
            rootfs,
            runInGuest = guest(rootfs, failNames = setOf("bad_1.0.deb")),
        ).install(listOf(pkg("good", bytes), pkg("bad", other))) { }

        val message = result.exceptionOrNull()?.message ?: error("expected a failure")
        assertTrue(message, message.contains("1 package(s) could not be unpacked"))
        assertTrue(message, message.contains("bad_1.0.deb"))
        assertTrue(message, message.contains("proot error"))
        assertFalse(File(rootfs, LinuxToolchain.STAMP_PATH).exists())
    }

    @Test
    fun `packages are unpacked a batch per guest session, not one proot each`() = runTest {
        val bytes = deb(mapOf("usr/bin/javac" to ("#!/bin/sh\n" to 0b111_101_101), "usr/bin/aapt" to ("x" to 0b111_101_101)))
        val count = 60
        repeat(count) { server.enqueue(MockResponse().setBody(okio.Buffer().write(bytes))) }
        val rootfs = File(work, "rootfs")
        val plan = (1..count).map { pkg("p$it", bytes) }
        val result = LinuxToolchain(rootfs, runInGuest = guest(rootfs)).install(plan) { }

        assertTrue(result.exceptionOrNull()?.message, result.isSuccess)
        val sessions = commands.count { it.contains("for f in") }
        assertEquals((count + LinuxToolchain.BATCH_SIZE - 1) / LinuxToolchain.BATCH_SIZE, sessions)
        // Every package still reached dpkg-deb exactly once.
        val handed = commands.sumOf { c -> Regex("'/var/cache/vorv-debs/[^']+\\.deb'").findAll(c).count() }
        assertEquals(count, handed)
    }

    @Test
    fun `a batch session that dies is retried package by package before anything is called failed`() = runTest {
        // 0.9.7 on the owner's phone reported 20 packages as broken when the
        // truth was one dead proot session: /usr/bin/tar was in the rootfs all
        // along. The install must recover on its own.
        val bytes = deb(
            mapOf(
                "usr/bin/javac" to ("#!/bin/sh\n" to 0b111_101_101),
                "usr/bin/aapt" to ("#!/bin/sh\n" to 0b111_101_101),
            ),
        )
        val other = deb(mapOf("usr/lib/libfoo.so" to ("x" to 0b110_100_100)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(bytes)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(other)))
        val rootfs = File(work, "rootfs")
        val result = LinuxToolchain(
            rootfs,
            runInGuest = guest(rootfs, failMulti = true),
        ).install(listOf(pkg("jdk", bytes), pkg("libfoo", other))) { }

        assertTrue(result.exceptionOrNull()?.message, result.isSuccess)
        assertTrue(File(rootfs, "usr/bin/javac").exists())
        assertTrue(File(rootfs, "usr/lib/libfoo.so").exists())
        // One batch session that dies, then one session per casualty: alone, in
        // a fresh session, each package unpacks first time.
        val sessions = commands.count { it.contains("for f in") }
        assertEquals(3, sessions)
        assertTrue(File(rootfs, LinuxToolchain.STAMP_PATH).exists())
    }

    @Test
    fun `a package that still refuses stops the install and no later batch runs`() = runTest {
        // The owner's rule: a computer missing one piece is never handed over, so
        // the install must stop at the batch that failed instead of unpacking the
        // rest and leaving a half-built guest behind.
        val bytes = deb(
            mapOf(
                "usr/bin/javac" to ("#!/bin/sh\n" to 0b111_101_101),
                "usr/bin/aapt" to ("#!/bin/sh\n" to 0b111_101_101),
            ),
        )
        val count = LinuxToolchain.BATCH_SIZE + 5
        val plan = (1..count).map { pkg("p$it", bytes) }
        plan.forEach { server.enqueue(MockResponse().setBody(okio.Buffer().write(bytes))) }

        val rootfs = File(work, "rootfs")
        val result = LinuxToolchain(
            rootfs,
            runInGuest = guest(rootfs, failNames = setOf("p1_1.0.deb")),
        ).install(plan) { }

        val message = result.exceptionOrNull()?.message ?: error("expected a failure")
        assertTrue(message, message.contains("1 package(s) could not be unpacked"))
        // One batch session, then four attempts at the single bad package, and
        // nothing from the second batch was ever touched.
        val sessions = commands.count { it.contains("for f in") }
        assertEquals(1 + 4, sessions)
        val handed = commands.flatMap { c -> Regex("'([^']*\\.deb)'").findAll(c).map { it.groupValues[1] } }
        assertTrue(handed.none { it.contains("p${LinuxToolchain.BATCH_SIZE + 1}_") })
        assertFalse(File(rootfs, LinuxToolchain.STAMP_PATH).exists())
    }

    @Test
    fun `a failing dpkg-deb cannot be masked by a tar that succeeds`() {
        // A-60: /bin/sh is dash, where `a | b` reports b's status. dpkg-deb
        // failing while tar succeeded read as @@OK, so the fallback never ran.
        // This runs the real script under /bin/sh with a dpkg-deb that fails
        // and a tar that always succeeds.
        val bin = File(work, "fakebin").apply { mkdirs() }
        File(bin, "dpkg-deb").apply {
            writeText("#!/bin/sh\ncase \"\$1\" in --fsys-tarfile) echo corrupt; exit 1;; -x) exit 1;; esac\nexit 1\n")
            setExecutable(true)
        }
        File(bin, "tar").apply {
            writeText("#!/bin/sh\nexit 0\n")
            setExecutable(true)
        }
        val root = File(work, "script-root").apply { mkdirs() }
        val loader = File(root, "lib/ld-linux-aarch64.so.1").apply {
            parentFile?.mkdirs()
            writeText("loader")
        }
        val unpacked = File(work, "script-unpacked").apply { mkdirs() }
        val deb = File(work, "a_1.0.deb").apply { writeText("not an archive") }

        val script = LinuxToolchain.batchScript(
            listOf(deb.absolutePath),
            unpackedDir = unpacked.absolutePath,
            root = root.absolutePath,
            loader = loader.absolutePath,
        )
        val process = ProcessBuilder("/bin/sh", "-c", script).apply {
            environment()["PATH"] = bin.absolutePath + ":" + System.getenv("PATH").orEmpty()
        }.start()
        val output = process.inputStream.bufferedReader().readText()
        val exit = process.waitFor()

        assertEquals("the batch must fail: $output", 4, exit)
        assertTrue("the package must be named as failed: $output", output.contains("@@FAILED a_1.0.deb"))
        assertFalse("a successful tar must not hide dpkg-deb's failure: $output", output.contains("@@OK"))
        assertFalse(
            "a package that never unpacked must not get a marker",
            File(unpacked, "a_1.0.deb").exists(),
        )
    }

    @Test
    fun `the unpack script skips a package whose marker is already in the guest`() {
        val script = LinuxToolchain.batchScript(listOf("/var/cache/vorv-debs/a_1.0.deb"))
        assertTrue(script.contains(LinuxToolchain.UNPACKED_DIR))
        assertTrue(script.contains("-f \"\$d/\$n\""))
    }

    @Test
    fun `an archive that is not there is named by the guest, not blamed on dpkg`() {
        // 0.9.13 on the owner's phone: 20 archives that had just downloaded came
        // back from dpkg-deb as "No such file or directory", which reads as a
        // corrupt package. The script now says GONE, with the path, first.
        val script = LinuxToolchain.batchScript(listOf("/var/cache/vorv-debs/a_1.0.deb"))
        val gone = script.indexOf("@@GONE")
        val unpack = script.indexOf("--fsys-tarfile")
        assertTrue("the script must test for the archive", gone > 0)
        assertTrue("the GONE test must come before dpkg-deb", gone < unpack)
        assertTrue(script.contains("[ ! -f \"\$f\" ]"))
    }

    @Test
    fun `unpacking keeps the merged-usr links, because -x alone replaces them`() {
        // 0.9.14: with the real debs, `dpkg-deb -x` turned /lib (a link into
        // /usr/lib) into a folder holding only libaudit, and the program loader
        // disappeared. The script must extract through the links instead.
        val script = LinuxToolchain.batchScript(listOf("/var/cache/vorv-debs/a_1.0.deb"))
        val keeps = script.indexOf("tar -x --keep-directory-symlink -C /")
        val plain = script.indexOf("dpkg-deb -x")
        assertTrue("tar with --keep-directory-symlink must be tried", keeps > 0)
        assertTrue("it must come before any plain -x: $script", keeps < plain)
        assertTrue(
            "the loader must be checked after every package",
            script.contains("[ ! -e /lib/ld-linux-aarch64.so.1 ]"),
        )
        assertTrue(script.contains("@@BROKEN"))
    }

    @Test
    fun `a package that broke the loader is not remembered as unpacked`() {
        // The review found this: the marker was written before the loader check,
        // so the retry read "@@OK (already unpacked)" and the install carried on
        // on a system with no /lib/ld-linux-aarch64.so.1. The marker write must
        // therefore sit after the @@BROKEN branch, which also clears it.
        val script = LinuxToolchain.batchScript(listOf("/var/cache/vorv-debs/a_1.0.deb"))
        val broken = script.indexOf("@@BROKEN")
        val clears = script.indexOf("rm -f")
        val marker = script.indexOf("if [ \"\$unpacked\" = 1 ]; then : > \"\$d/\$n\"")
        assertTrue("the script must name a broken loader", broken > 0)
        assertTrue("@@BROKEN must come before the marker is written: $script", broken < marker)
        assertTrue("the marker must be cleared on breakage", clears in 1 until marker)
        assertTrue("success is recorded in a flag, not before the check", script.contains("unpacked=1"))
    }

    @Test
    fun `all good requires a loader and a javac that really runs`() {
        val cmd = LinuxToolchain.VERIFY_COMMAND
        assertTrue("the loader must be checked", cmd.contains("/lib/ld-linux-aarch64.so.1"))
        assertTrue("the tools must exist", cmd.contains("test -x /usr/bin/javac"))
        assertTrue("javac must actually answer", cmd.contains("javac -version"))
    }

    @Test
    fun `a package that vanished from the guest folder is downloaded again`() = runTest {
        val bytes = deb(mapOf("usr/bin/javac" to ("" to 493)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(bytes)))
        val rootfs = File(work, "rootfs")
        val p = pkg("a", bytes)
        val toolchain = LinuxToolchain(rootfs, runInGuest = guest(rootfs))
        assertFalse(File(rootfs, "var/cache/vorv-debs/a_1.0.deb").exists())
        toolchain.ensureOnDisk(listOf("/var/cache/vorv-debs/a_1.0.deb"), listOf(p))
        val landed = File(rootfs, "var/cache/vorv-debs/a_1.0.deb")
        assertTrue("the archive must be back on disk", landed.isFile)
        assertEquals(sha(bytes), sha(landed.readBytes()))
        assertTrue(commands.isEmpty())
    }

    @Test
    fun `a transfer that dies midway leaves no part file in the guest`() = runTest {
        // #115: the .part file survived every failed transfer, so repeated
        // attempts accumulated partial packages in the guest.
        val bytes = deb(mapOf("usr/bin/javac" to ("#!/bin/sh\n" to 0b111_101_101)))
        server.enqueue(
            MockResponse()
                .setBody(okio.Buffer().write(bytes))
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )
        val rootfs = File(work, "rootfs")
        val result = LinuxToolchain(rootfs, runInGuest = guest(rootfs))
            .install(listOf(pkg("jdk", bytes))) { }

        assertTrue(result.isFailure)
        val debs = File(rootfs, LinuxToolchain.DEBS_IN_GUEST.trim('/'))
        val leftovers = debs.listFiles().orEmpty().filter { it.name.endsWith(".part") }
        assertTrue(
            "a failed transfer must not leave ${leftovers.map { it.name }}",
            leftovers.isEmpty(),
        )
    }

    @Test
    fun `a package with the wrong hash leaves no part file either`() = runTest {
        val bytes = deb(mapOf("usr/bin/javac" to ("#!/bin/sh\n" to 0b111_101_101)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(bytes)))
        val rootfs = File(work, "rootfs")
        val result = LinuxToolchain(rootfs, runInGuest = guest(rootfs))
            .install(listOf(pkg("jdk", bytes, shaOverride = "0".repeat(64)))) { }

        assertTrue(result.isFailure)
        val debs = File(rootfs, LinuxToolchain.DEBS_IN_GUEST.trim('/'))
        assertTrue(debs.listFiles().orEmpty().none { it.name.endsWith(".part") })
    }

    /**
     * #116: `String.format` without a Locale used the phone's locale, so many
     * owners saw "1,5 MB" in the progress line the screen shows.
     */
    @Test
    fun `progress uses a dot decimal under a comma locale`() {
        val previous = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY)
            val line = LinuxToolchain.Progress(0, 1, 1_500_000, 2_000_000, "fetching jdk").line()
            assertTrue("a locale-independent line must use a dot: $line", line.contains("1.5 MB"))
            assertFalse("no decimal comma may reach the screen: $line", line.contains("1,5"))
        } finally {
            java.util.Locale.setDefault(previous)
        }
    }

    // A-157: the fake always printed @@MISSING, so the no-marker fallback and
    // the fork blip branch were never reached.
    @Test
    fun `a failed session with no marker retries every package and names the silent guest`() = runTest {
        val bytes = deb(
            mapOf("usr/bin/javac" to ("#!/bin/sh\n" to 0b111_101_101)),
        )
        server.enqueue(MockResponse().setBody(okio.Buffer().write(bytes)))
        val rootfs = File(work, "rootfs-silent")
        val result = LinuxToolchain(
            rootfs,
            runInGuest = guest(rootfs, silentBatchFail = true),
        ).install(listOf(pkg("jdk", bytes))) { }

        assertTrue("a guest that cannot unpack must fail the install", result.isFailure)
        assertTrue(
            "the refusal must say the guest gave no reason: ${result.exceptionOrNull()?.message}",
            result.exceptionOrNull()!!.message!!.contains("the guest gave no reason"),
        )
        // One dead batch, then four attempts at the single package.
        assertEquals(5, commands.count { it.contains("for f in") })
    }

    @Test
    fun `a fork refusal earns one whole-batch retry`() = runTest {
        val bytes = deb(
            mapOf(
                "usr/bin/javac" to ("#!/bin/sh\n" to 0b111_101_101),
                "usr/bin/aapt" to ("#!/bin/sh\n" to 0b111_101_101),
            ),
        )
        val other = deb(mapOf("usr/lib/libfoo.so" to ("x" to 0b110_100_100)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(bytes)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(other)))
        val rootfs = File(work, "rootfs-fork")
        val result = LinuxToolchain(
            rootfs,
            runInGuest = guest(rootfs, forkOnce = true),
        ).install(listOf(pkg("jdk", bytes), pkg("libfoo", other))) { }

        assertTrue(result.exceptionOrNull()?.message, result.isSuccess)
        // The fork refusal retried the batch once and succeeded; no package was
        // tried alone.
        assertEquals(2, commands.count { it.contains("for f in") })
    }

    @Test
    fun `an empty plan is refused before anything runs`() = runTest {
        val rootfs = File(work, "rootfs")
        val result = LinuxToolchain(rootfs, runInGuest = guest(rootfs)).install(emptyList()) { }
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("no package list"))
        assertTrue(commands.isEmpty())
    }

    // A-245: the plan is a pre-security snapshot. Unpacking it over the guest's
    // own security-patched copy downgrades the file while dpkg's database still
    // records the newer version, so apt never repairs it. The script asks
    // dpkg's own comparison before touching the archive.
    @Test
    fun `a package older than the guest's own copy is skipped, not unpacked`() {
        val bin = File(work, "older-bin").apply { mkdirs() }
        File(bin, "dpkg-deb").apply {
            writeText(
                "#!/bin/sh\n" +
                    "case \"\$1\" in\n" +
                    "  -f) case \"\$3\" in Package) echo liblzma5;; Version) echo 5.4.1-1+deb12u1;; esac;;\n" +
                    "  --fsys-tarfile) echo payload; exit 0;;\n" +
                    "  -x) exit 0;;\n" +
                    "esac\nexit 0\n",
            )
            setExecutable(true)
        }
        File(bin, "dpkg-query").apply {
            writeText("#!/bin/sh\necho 5.4.1-1+deb12u2\n")
            setExecutable(true)
        }
        // Debian's own comparison is the rule; this fixture stands it in: the
        // guest's 5.4.1-1+deb12u2 is newer than the pinned 5.4.1-1+deb12u1.
        File(bin, "dpkg").apply {
            writeText(
                "#!/bin/sh\n" +
                    "[ \"\$1\" = --compare-versions ] && [ \"\$2\" = 5.4.1-1+deb12u2 ] && " +
                    "[ \"\$3\" = ge ] && [ \"\$4\" = 5.4.1-1+deb12u1 ] && exit 0\nexit 1\n",
            )
            setExecutable(true)
        }
        val tarRan = File(work, "tar-ran-older")
        File(bin, "tar").apply {
            writeText("#!/bin/sh\n: > '$tarRan'\nexit 0\n")
            setExecutable(true)
        }
        val root = File(work, "older-root").apply { mkdirs() }
        val loader = File(root, "lib/ld-linux-aarch64.so.1").apply {
            parentFile?.mkdirs()
            writeText("loader")
        }
        val unpacked = File(work, "older-unpacked").apply { mkdirs() }
        val deb = File(work, "liblzma5_5.4.1-1+deb12u1_arm64.deb").apply { writeText("archive") }

        val script = LinuxToolchain.batchScript(
            listOf(deb.absolutePath),
            unpackedDir = unpacked.absolutePath,
            root = root.absolutePath,
            loader = loader.absolutePath,
        )
        val process = ProcessBuilder("/bin/sh", "-c", script).apply {
            environment()["PATH"] = bin.absolutePath + ":" + System.getenv("PATH").orEmpty()
        }.start()
        val output = process.inputStream.bufferedReader().readText()
        val exit = process.waitFor()

        assertEquals("the batch must succeed: $output", 0, exit)
        assertTrue(
            "the skip must name the guest's version: $output",
            output.contains("@@OK ${deb.name} (guest has liblzma5 5.4.1-1+deb12u2"),
        )
        assertFalse("an older archive must not be unpacked over the guest's copy", tarRan.exists())
        assertTrue(
            "the skipped package must keep a marker so a retry skips it again",
            File(unpacked, deb.name).exists(),
        )
    }

    @Test
    fun `a package newer than the guest's own copy is still unpacked`() {
        val bin = File(work, "newer-bin").apply { mkdirs() }
        File(bin, "dpkg-deb").apply {
            writeText(
                "#!/bin/sh\n" +
                    "case \"\$1\" in\n" +
                    "  -f) case \"\$3\" in Package) echo liblzma5;; Version) echo 5.4.1-1+deb12u2;; esac;;\n" +
                    "  --fsys-tarfile) echo payload; exit 0;;\n" +
                    "  -x) exit 0;;\n" +
                    "esac\nexit 0\n",
            )
            setExecutable(true)
        }
        File(bin, "dpkg-query").apply {
            writeText("#!/bin/sh\necho 5.4.1-1+deb12u1\n")
            setExecutable(true)
        }
        // The guest is older, so the comparison must fail and the archive must
        // still be unpacked exactly as before.
        File(bin, "dpkg").apply {
            writeText("#!/bin/sh\nexit 1\n")
            setExecutable(true)
        }
        val tarRan = File(work, "tar-ran-newer")
        File(bin, "tar").apply {
            writeText("#!/bin/sh\n: > '$tarRan'\nexit 0\n")
            setExecutable(true)
        }
        val root = File(work, "newer-root").apply { mkdirs() }
        val loader = File(root, "lib/ld-linux-aarch64.so.1").apply {
            parentFile?.mkdirs()
            writeText("loader")
        }
        val unpacked = File(work, "newer-unpacked").apply { mkdirs() }
        val deb = File(work, "liblzma5_5.4.1-1+deb12u2_arm64.deb").apply { writeText("archive") }

        val script = LinuxToolchain.batchScript(
            listOf(deb.absolutePath),
            unpackedDir = unpacked.absolutePath,
            root = root.absolutePath,
            loader = loader.absolutePath,
        )
        val process = ProcessBuilder("/bin/sh", "-c", script).apply {
            environment()["PATH"] = bin.absolutePath + ":" + System.getenv("PATH").orEmpty()
        }.start()
        val output = process.inputStream.bufferedReader().readText()
        val exit = process.waitFor()

        assertEquals("the batch must succeed: $output", 0, exit)
        assertTrue("a newer archive must still be unpacked: $output", tarRan.exists())
        assertTrue(output, output.contains("@@OK ${deb.name}"))
    }
}
