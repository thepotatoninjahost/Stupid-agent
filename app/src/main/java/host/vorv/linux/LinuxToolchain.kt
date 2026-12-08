package host.vorv.linux

import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Installs the Android build tools into the Debian guest.
 *
 * The toolchain is 203 MB of Debian packages — too much to ship inside the APK —
 * so it is downloaded once, on the owner's connection, and verified package by
 * package against the sha256 apt published. Only then does anything get written.
 *
 * The unpacking is done by `dpkg-deb -x` *inside* the guest, not by this class.
 * 0.9.5 tried to lay the files down from the app and died with "Too many symbolic
 * links": Debian's packages are full of link chains, and resolving those through
 * the app's view of the filesystem is not the same as resolving them inside the
 * Linux system. dpkg-deb is the tool built for exactly this, and inside the guest
 * an absolute link means the guest's own root, as the package author intended.
 *
 * Nothing here runs on its own: the owner presses INSTALL BUILD TOOLS, and every
 * package name and byte count is reported as it happens.
 */
class LinuxToolchain(
    private val rootfs: File,
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build(),
    private val gson: Gson = Gson(),
    private val runInGuest: suspend (String) -> LinuxSystem.Shell,
    /** Set by the owner of [runInGuest] when the guest was just rebuilt. */
    private val rebuildNote: () -> String? = { null },
) {

    data class Package(
        val name: String,
        val version: String,
        val url: String,
        val sha256: String,
        val size: Long,
    )

    private data class Plan(val what: String = "", val packages: List<Package> = emptyList())

    data class Progress(
        val done: Int,
        val total: Int,
        val bytesDone: Long,
        val bytesTotal: Long,
        val current: String,
    ) {
        fun line(): String {
            // #116: without a Locale, a comma-decimal locale prints "1,5 MB"
            // in a line the owner reads to judge progress.
            fun mb(v: Long) = String.format(Locale.ROOT, "%.1f MB", v / 1e6)
            return "$done/$total packages — ${mb(bytesDone)} of ${mb(bytesTotal)} — $current"
        }
    }

    /**
     * Inside the guest, so `dpkg-deb` can read them without a bind mount and the
     * files stay with the computer rather than in a cache Android may clear.
     */
    private val debsDir: File get() = File(rootfs, DEBS_IN_GUEST.trim('/'))
    private val stampFile: File get() = File(rootfs, STAMP_PATH)

    /** First reason the guest gave for a package it refused. Cleared per install. */
    private var lastWhy: String = ""

    fun plan(planJson: String): List<Package> =
        (gson.fromJson(planJson, Plan::class.java)?.packages ?: emptyList())

    suspend fun install(
        plan: List<Package>,
        onProgress: (Progress) -> Unit,
    ): Result<Unit> = try {
        if (plan.isEmpty()) error("the toolchain plan is empty — this build carries no package list")
        lastWhy = ""
        ensureDir(rootfs)
        ensureDir(debsDir)
        requireDpkg()

        val total = plan.sumOf { it.size }
        var done = 0L
        val files = ArrayList<String>(plan.size)
        for ((index, pkg) in plan.withIndex()) {
            onProgress(Progress(index, plan.size, done, total, "fetching ${pkg.name}"))
            val file = download(pkg)
            files += DEBS_IN_GUEST.trimEnd('/') + "/" + file.name
            done += pkg.size
            onProgress(Progress(index + 1, plan.size, done, total, pkg.name))
        }

        // 0.9.6 started one proot for every one of the 169 packages and died on
        // the 31st with proot unable to exec /bin/sh. Each of those starts was a
        // fork, a ptrace attach and a fresh proot init on a phone; unpacking in
        // a few sessions instead is what proot-distro does, and it means 169
        // package installs cost six proot starts rather than 169.
        val batches = files.chunked(BATCH_SIZE)
        batches.forEachIndexed { index, batch ->
            val last = (index * BATCH_SIZE) + batch.size
            onProgress(
                Progress(
                    plan.size, plan.size, total, total,
                    "unpacking packages ${index * BATCH_SIZE + 1}-$last of ${plan.size}",
                ),
            )
            // unpackBatch retries a casualty over and over, one alone in a fresh
            // session, and only comes back with a name when that package still
            // refuses. Anything still refusing means a piece is missing, and a
            // computer missing a piece must never be handed to the owner: the
            // install stops here rather than carrying on to the next batch.
            val missing = unpackBatch(ensureOnDisk(batch, plan))
            rebuildNote()?.let { note -> if (missing.isNotEmpty()) lastWhy += " (" + note + ")" }
            if (missing.isNotEmpty()) error(unpackFailure(missing))
        }

        val javaHome = linkJavaTools()

        // Verified by asking the guest, not by looking at the app's own view of
        // the tree: a file can exist on one side and not the other.
        // `test -x` only reads mode bits: it is true for a program that cannot
        // actually start because the loader is gone. The loader is therefore
        // checked by name here too, and one tool is really run — a computer that
        // promises javac but cannot execute it must not be stamped "all good".
        val check = runInGuest(VERIFY_COMMAND)
        if (!check.ok) {
            error(
                                    "all packages unpacked, but the guest cannot run them: its own check of " +
                    "/lib/ld-linux-aarch64.so.1, javac and aapt failed (exit ${check.exitCode})" +
                    // A-61: javac and the shell write diagnostics to stderr.
                    combined(check).trim().take(300).let { if (it.isEmpty()) "" else ": $it" },
            )
        }
        stampFile.parentFile?.mkdirs()
        stampFile.writeText(
            plan.joinToString("\n") { "${it.name} ${it.version}" } + "\nJAVA_HOME=" + javaHome + "\n",
        )
        Result.success(Unit)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

    /**
     * 0.9.14 — a downloaded package that is no longer on disk is fetched again
     * before its batch runs.
     *
     * On the owner's phone an install reached dpkg-deb with 20 consecutive
     * archives absent ("failed to read archive ... No such file or directory")
     * although all 169 had downloaded and passed their sha256 minutes earlier.
     * Whatever removed them, carrying on cannot be right: the piece is fetched
     * again here, and if it cannot be, the install names it instead of handing
     * dpkg-deb a path to a file that is not there.
     */
    internal fun ensureOnDisk(batch: List<String>, plan: List<Package>): List<String> {
        val byName = plan.associateBy { it.name + "_" + it.version + ".deb" }
        return batch.map { path ->
            val name = File(path).name
            if (File(rootfs, path.trimStart('/')).isFile) return@map path
            val pkg = byName[name] ?: error("$name is not in the toolchain plan")
            download(pkg)
            path
        }
    }

    /**
     * Makes a folder and refuses to carry on without it.
     *
     * `mkdirs()` answers false and says nothing when it cannot make one, which is
     * how a missing package folder turns into a bare ENOENT several lines later.
     */
    private fun ensureDir(dir: File) {
        if (dir.isDirectory) return
        val cause = runCatching { java.nio.file.Files.createDirectories(dir.toPath()) }.exceptionOrNull()
        if (dir.isDirectory) return
        error(
            "the Linux system cannot make this folder: ${dir.absolutePath}" +
                (cause?.let { " (${it.javaClass.simpleName}: ${it.message ?: "no reason given"})" } ?: "") +
                " — its parent " + (dir.parentFile?.absolutePath ?: "?") +
                " exists: " + (dir.parentFile?.isDirectory == true) +
                ", that parent is writable: " + (dir.parentFile?.canWrite() == true),
        )
    }

    private suspend fun requireDpkg() {
        val probe = runInGuest("command -v dpkg-deb")
        if (!probe.ok) {
            error(
                "this Debian guest has no dpkg-deb, so packages cannot be unpacked " +
                    "(exit ${probe.exitCode}: ${probe.output.trim().take(120)})",
            )
        }
    }

    private fun debPath(pkg: Package) = File(debsDir, pkg.name + "_" + pkg.version + ".deb")

    private fun download(pkg: Package): File {
        val dest = debPath(pkg)
        if (dest.isFile && sha256(dest) == pkg.sha256) return dest
        dest.delete()
        // 0.9.11 on the owner's phone reached this line with the folder gone and
        // reported only "open failed: ENOENT". A directory that is not there is
        // made again here, and if it cannot be made the reason is named instead
        // of being left to a bare errno.
        ensureDir(debsDir)
        val part = File(dest.parentFile, dest.name + ".part")
        try {
            val request = Request.Builder().url(pkg.url).build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) error("${pkg.name}: HTTP ${response.code} from ${pkg.url}")
                val body = response.body ?: error("${pkg.name}: empty response")
                val stream = runCatching { part.outputStream() }.getOrElse {
                    error(
                        "${pkg.name}: the package cannot be written into the Linux system — " +
                            "${part.absolutePath} (${it.javaClass.simpleName}: ${it.message ?: "no reason given"}; " +
                            "folder exists: ${debsDir.isDirectory}, " +
                            "writable: ${debsDir.canWrite()})",
                    )
                }
                stream.use { out -> body.byteStream().copyTo(out) }
            }
            val got = sha256(part)
            if (got != pkg.sha256) {
                error("REFUSED ${pkg.name}: sha256 is $got, the plan says ${pkg.sha256}")
            }
            if (!part.renameTo(dest)) error("${pkg.name}: could not store the package")
            return dest
        } catch (t: Throwable) {
            // #115: a transfer that died midway left its .part file in the guest,
            // so every retry added another partial package. A .part is a
            // transfer artifact, never a package: remove it on every failure.
            part.delete()
            throw t
        }
    }

    /**
     * `dpkg-deb -x` lays files down but runs no post-install script, so Debian's
     * `/usr/bin/javac` (an update-alternatives link) is never created — the JDK
     * really lives at java-17-openjdk-arm64/bin/ under /usr/lib/jvm, found with
     * a `java-1*-openjdk-*` glob (AGENTS.md names the same path).
     * 0.9.6 found exactly that: aapt present, javac absent. Make the links here,
     * against whatever JDK the plan actually installed, and report its home.
     */
    private suspend fun linkJavaTools(): String {
        val shell = runInGuest(JAVA_LINK_COMMAND)
        if (!shell.ok) {
            error(
                "the JDK unpacked but its bin/ could not be linked into /usr/bin " +
                    "(exit ${shell.exitCode}: ${shell.output.trim().take(200)})",
            )
        }
        return shell.output.lineSequence()
            .firstOrNull { it.startsWith("JAVA_HOME=") }
            ?.removePrefix("JAVA_HOME=")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: error("the JDK unpacked but no home was reported: ${shell.output.trim().take(200)}")
    }

    /**
     * Unpacks one batch of packages in a single guest session.
     *
     * Each package is unpacked by Debian's own dpkg-deb; if that refuses, the
     * package is retried through `--fsys-tarfile | tar -xf`, which skips the
     * helper tar process dpkg-deb starts itself. A package that still fails is
     * named in the message together with the first thing proot or dpkg said,
     * because "exit 1" alone told us nothing on the phone in 0.9.6.
     */
    private suspend fun unpackBatch(paths: List<String>): List<String> {
        var shell = runInGuest(batchScript(paths))
        if (shell.ok) return emptyList()

        // proot's own child can be refused by the phone (fork/exec under memory
        // or process pressure). One clean retry costs seconds and is what the
        // owner should never see as an install failure.
        val blip = shell.output.contains("fork()") ||
            shell.output.contains("Resource temporarily unavailable")
        if (blip) {
            kotlinx.coroutines.delay(1_500)
            shell = runInGuest(batchScript(paths))
            if (shell.ok) return emptyList()
        }

        val lines = shell.output.lineSequence().toList()
        var missing = lines.firstOrNull { it.startsWith(MISSING_MARK) }
            ?.removePrefix(MISSING_MARK)
            ?.trim()
            ?.split(' ')
            ?.filter { it.isNotEmpty() }
            ?: emptyList()

        // 0.9.7 on the owner's phone: one batch of 25 died with "tar: not found"
        // even though /usr/bin/tar is in the rootfs (verified in the shipped
        // rootfs.tar). proot had refused to exec a child inside that session, so
        // every package in that batch looked broken. A batch-sized session is
        // convenient, not required — retry only the casualties, each alone, in a
        // session of its own, before anything is called failed.
        if (missing.isEmpty()) {
            // A failed session that printed no marker: retry the whole batch once
            // more alone, package at a time, rather than blaming the packages.
            missing = paths
        }
        val stillFailing = mutableListOf<String>()
        missing.forEach { name ->
            val path = paths.firstOrNull { it.endsWith("/$name") } ?: name
            var ok = false
            repeat(4) { attempt ->
                if (!ok) {
                    if (attempt > 0) kotlinx.coroutines.delay(1_500L * attempt)
                    val one = runInGuest(batchScript(listOf(path)))
                    ok = one.ok
                    if (!ok && lastWhy.isEmpty()) {
                        // A-61: dpkg-deb, tar and proot report on stderr, and the
                        // script's own @@FAILED marker names the package.
                        lastWhy = combined(one).lineSequence()
                            .filter {
                                it.contains("proot error") || it.startsWith("tar:") ||
                                    it.startsWith("dpkg-deb:") || it.startsWith("@@GONE") ||
                                    it.startsWith("@@BROKEN") || it.startsWith("@@FAILED")
                            }
                            .take(2).joinToString(" | ")
                    }
                }
            }
            if (!ok) stillFailing += File(name).name
        }
        if (stillFailing.isEmpty()) return emptyList()

        if (lastWhy.isEmpty()) {
            // A-61: the batch's stderr is part of the reason.
            lastWhy = (lines + (shell.error ?: "").lineSequence().toList())
                .filter {
                    it.contains("proot error") || it.startsWith("dpkg-deb:") ||
                        it.startsWith("tar:") || it.startsWith("sh:") ||
                        it.startsWith("@@GONE") || it.startsWith("@@BROKEN") || it.startsWith("@@FAILED")
                }
                .take(4)
                .joinToString(" | ")
        }
        if (shell.timedOut) lastWhy = (lastWhy + " the guest timed out").trim()
        return stillFailing
    }

    /** A-61: output and error together, still distinguishable by line. */
    private fun combined(shell: host.vorv.linux.LinuxSystem.Shell): String =
        listOfNotNull(shell.output, shell.error).filter { it.isNotEmpty() }.joinToString("\n")

    /** One sentence the owner can read: what is still missing, and what the guest said. */
    private fun unpackFailure(names: List<String>): String {
        val headline = "${names.size} package(s) could not be unpacked inside the guest: " +
            names.joinToString(", ").take(300)
        val why = if (lastWhy.isNotEmpty()) {
            " — proot/dpkg said: ${lastWhy.take(400)}"
        } else {
            " — the guest gave no reason"
        }
        return headline + why +
            ". The install stopped here and is not marked finished — Setup still says the " +
            "build tools are not installed. Tapping install again skips what already landed."
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                md.update(buffer, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val STAMP_PATH = "etc/vorv-toolchain"
        const val ASSET = "forge/linux/toolchain.json"
        /**
         * Picks the installed JDK whatever its exact version, then links the five
         * tools a build needs. `ln -sf` is idempotent, so a re-run is harmless.
         */
        const val JAVA_LINK_COMMAND =
            "J=\$(ls -d /usr/lib/jvm/java-1*-openjdk-* 2>/dev/null | head -1); " +
                "if [ -z \"\$J\" ]; then echo 'no openjdk under /usr/lib/jvm' >&2; exit 3; fi; " +
                "for t in java javac jar javap keytool; do " +
                "if [ -x \"\$J/bin/\$t\" ]; then ln -sf \"\$J/bin/\$t\" /usr/bin/\$t; fi; done; " +
                "echo \"JAVA_HOME=\$J\""

        /**
         * What "the tools really work" means, asked of the guest itself: the
         * loader exists, both tools are executable, and javac answers.
         */
        const val VERIFY_COMMAND =
            "test -e /lib/ld-linux-aarch64.so.1 && test -x /usr/bin/javac && " +
                "test -x /usr/bin/aapt && /usr/bin/javac -version >/dev/null 2>&1"

        /** Where the .debs live inside the guest. */
        const val DEBS_IN_GUEST = "/var/cache/vorv-debs"

        /** One marker per unpacked package, so a retried install resumes. */
        const val UNPACKED_DIR = "/var/cache/vorv-unpacked"

        /**
         * Packages unpacked per guest session. dpkg-deb asks the kernel for very
         * little, so a batch is cheap inside one proot; the number is about
         * keeping one failed session small enough to name its packages.
         */
        const val BATCH_SIZE = 25

        const val MISSING_MARK = "@@MISSING"

        /**
         * The shell program a batch of unpacks runs as. Built here, not inline,
         * so a test can pin the exact text that reaches the guest.
         */
        internal fun batchScript(
            paths: List<String>,
            unpackedDir: String = UNPACKED_DIR,
            root: String = "/",
            loader: String = "/lib/ld-linux-aarch64.so.1",
        ): String = buildString {
            append("d=").append(unpackedDir).append("; mkdir -p \"\$d\"; fail=''; ")
            append("for f in")
            paths.forEach { append(" '").append(it.replace("'", "")).append("'") }
            append("; do n=\${f##*/}; ")
            append("if [ -f \"\$d/\$n\" ]; then echo \"@@OK \$n (already unpacked)\"; continue; fi; ")
            // The archive is checked from inside the guest, where dpkg-deb reads
            // it: a file the app can see and the guest cannot is a different
            // fault from a corrupt archive, and must not be reported the same.
            append("if [ ! -f \"\$f\" ]; then echo \"@@GONE \$f\"; fail=\"\$fail \$n\"; continue; fi; ")
            // A-245: never unpack a package over an equal or newer one the
            // guest already has. The plan is a pre-security snapshot, and
            // dpkg-deb/tar write files WITHOUT consulting dpkg's database —
            // so an older pinned library silently replaces a security-patched
            // file while dpkg still records the newer version and a normal
            // apt upgrade sees nothing to repair. dpkg's own comparison
            // decides, so epochs, revisions and `~` are handled correctly.
            // If the archive or dpkg-query cannot answer, the check falls
            // through to the unpack exactly as before (it never skips blindly).
            append("p=\$(dpkg-deb -f \"\$f\" Package 2>/dev/null); ")
            append("v=\$(dpkg-deb -f \"\$f\" Version 2>/dev/null); ")
            append("have=\$(dpkg-query -W -f='\${Version}' \"\$p\" 2>/dev/null); ")
            append("if [ -n \"\$p\" ] && [ -n \"\$v\" ] && [ -n \"\$have\" ] && " +
                "dpkg --compare-versions \"\$have\" ge \"\$v\" 2>/dev/null; then " +
                "echo \"@@OK \$n (guest has \$p \$have, not older than \$v)\"; " +
                ": > \"\$d/\$n\"; continue; fi; ")
            append("echo \"@@PKG \$n\"; ")
            // 0.9.14 — unpack with tar keeping directory links, never with
            // `dpkg-deb -x` alone.
            //
            // Debian bookworm is merged-usr: /lib and /bin are links into
            // /usr/lib and /usr/bin. Packages such as libaudit1 still ship
            // ./lib/aarch64-linux-gnu/... entries. `dpkg-deb -x` runs plain
            // tar, which replaces the /lib link with a real folder holding only
            // that one package's files, and /lib/ld-linux-aarch64.so.1 — the
            // program loader — stops existing. The tree check then found the
            // loader gone, rebuilt the rootfs from the APK, and threw away the
            // 139 downloads already in it, which is why 0.9.13 reported 20
            // archives "not found" that had just been verified. Reproduced here
            // with the real debs: -x breaks it, --keep-directory-symlink does not.
            // The marker is written only after the loader check below, so a
            // package that broke the loader is never remembered as unpacked —
            // otherwise the retry would find the marker, answer "@@OK (already
            // unpacked)" and the install would finish on a broken system.
            append("unpacked=0; ")
            // A-60: /bin/sh in the guest is dash, and the exit status of a
            // pipeline is the LAST command's. `dpkg-deb --fsys-tarfile | tar`
            // therefore reported tar's success and marked the package @@OK
            // even when dpkg-deb had failed, so the fallback never ran. No
            // pipe, no pipefail: write the archive first, check THAT command,
            // then check tar. The temp archive is removed either way.
            append("t=\"\$d/\$n.tar\"; ")
            append("if dpkg-deb --fsys-tarfile \"\$f\" > \"\$t\" && [ -s \"\$t\" ]; then ")
            // -C stays before -f so the command still names the merged-usr
            // route explicitly; -f points at the archive written above.
            append("if tar -x --keep-directory-symlink -C ").append(root).append(" -f \"\$t\"")
                .append("; then unpacked=1; echo \"@@OK \$n\"; fi; fi; ")
            append("rm -f \"\$t\"; ")
            append("if [ \"\$unpacked\" = 0 ]; then if dpkg-deb -x \"\$f\" ").append(root)
                .append("; then unpacked=1; echo \"@@OK \$n (plain tar)\"; fi; fi; ")
            append("if [ \"\$unpacked\" = 0 ]; then echo \"@@FAILED \$n\"; fail=\"\$fail \$n\"; fi; ")
            // The loader is checked after every package: if any unpack broke the
            // merged-usr links, the install stops on the package that did it,
            // before more downloads are lost to a rebuild.
            append("if [ ! -e ").append(loader).append(" ]; then rm -f \"\$d/\$n\"; " +
                "echo \"@@BROKEN \$n lost ").append(loader).append("\"; fail=\"\$fail \$n\"; continue; fi; ")
            append("if [ \"\$unpacked\" = 1 ]; then : > \"\$d/\$n\"; fi; done; ")
            append("if [ -n \"\$fail\" ]; then echo \"$MISSING_MARK\$fail\"; exit 4; fi; ")
            append("echo '@@BATCH OK'")
        }

        /**
         * True when javac and aapt exist on disk, independent of any guest run.
         *
         * A-271: the install links the JDK tools to ABSOLUTE guest paths
         * (`/usr/lib/jvm/...`), as Debian intends. Asking the host's
         * `File.isFile` about `rootfs/usr/bin/javac` makes Android's kernel
         * resolve that target against Android's root, not the guest's, so a
         * perfectly good install was reported as missing beside its own
         * "ALL GOOD" sentence. Resolve each link under [rootfs] by hand,
         * bounded so a damaged link cannot loop, and refuse a target that
         * escapes the guest tree.
         */
        fun looksInstalled(rootfs: File): Boolean =
            existsUnderRootfs(rootfs, "usr/bin/javac") &&
                existsUnderRootfs(rootfs, "usr/bin/aapt")

        /** Link chains are short in practice; this only stops a loop. */
        private const val MAX_LINK_HOPS = 16

        private fun existsUnderRootfs(rootfs: File, relativePath: String): Boolean {
            val root = rootfs.toPath().toAbsolutePath().normalize()
            var path = root.resolve(relativePath).normalize()
            if (!path.startsWith(root)) return false
            repeat(MAX_LINK_HOPS) {
                if (Files.isSymbolicLink(path)) {
                    val target = host.vorv.tools.Attempt.of("reading the guest link $path") {
                        Files.readSymbolicLink(path)
                    } ?: return false
                    path = if (target.isAbsolute) {
                        // An absolute link names the guest's own root.
                        root.resolve(target.toString().trimStart('/')).normalize()
                    } else {
                        path.parent.resolve(target).normalize()
                    }
                    if (!path.startsWith(root)) return false
                } else {
                    return Files.isRegularFile(path)
                }
            }
            return false
        }
    }
}
