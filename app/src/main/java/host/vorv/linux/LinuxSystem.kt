package host.vorv.linux

import android.content.Context
import android.util.Log
import host.vorv.tools.Attempt
import host.vorv.tools.GuestShell
import host.vorv.tools.SessionGrants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * A real Linux system inside the app: its own filesystem, its own shell, its
 * own package manager.
 *
 * No root and no Termux. proot runs the whole userland unprivileged by
 * interposing on syscalls, so programs inside see a root filesystem that is
 * really a folder in Vorv's private storage. That is what makes the promise
 * "its own computer" true rather than decorative: `apt-get install -y gcc`
 * inside this system really does put a C compiler in it.
 *
 * Everything the system needs travels in the APK: the proot binary and its
 * loader (as native libraries, because Android only executes binaries the
 * installer unpacked into nativeLibraryDir) and a Debian 12 root filesystem
 * (as an asset, unpacked once into Vorv's storage).
 */
class LinuxSystem(private val context: Context) : GuestShell {

    val root: File get() = File(context.filesDir, "linux")
    val rootfs: File get() = File(root, "rootfs")

    /**
     * The guest's home. proot binds it over `/root`, so a program inside writes
     * here, and the folder reader reads `/root` from this same folder.
     */
    val home: File get() = File(root, HOME_DIR)
    private val loaderDir: File get() = File(root, "loader")
    private val stamp: File get() = File(root, "provisioned")

    private val nativeDir: File get() = File(context.applicationInfo.nativeLibraryDir ?: "")

    private val payload by lazy { LinuxPayload(context) }

    private val provisioner = RootfsProvisioner(STAMP)

    /** H-2: the loopback HTTP proxy every guest command is pointed at. */
    private val egressProxy = GuestEgressProxy()

    /**
     * 0.9.14 — set when the tree check found pieces missing and the rootfs was
     * rebuilt from the APK. Such a rebuild discards anything already inside the
     * computer (downloaded packages included), so whoever asked for the run is
     * told, instead of the loss being discovered later as a mystery ENOENT.
     */
    @Volatile
    var lastRebuildNote: String? = null
        private set

    /** The proot binary, at the path the runtime actually installed it. */
    fun prootExecutable(): File? = payload.executable()

    /**
     * proot's loader, from a place the kernel will execute.
     *
     * nativeLibraryDir comes first because it is the one directory Android lets
     * an app execute a binary from. The filesDir copy kept by older builds is
     * tried last: on Android 10+ it is expected to fail, which is the platform
     * saying the loader must not live in app storage at all.
     */
    fun resolveLoader(): File? = loaderFrom(nativeDir, loaderDir)

    private fun missingLoaderMessage(): String =
        "proot's loader cannot run on this install, so Linux cannot start. Android only runs " +
            "a binary the installer unpacked into nativeLibraryDir, and libforge-proot-loader.so " +
            (if (File(nativeDir, "libforge-proot-loader.so").isFile)
                "is there but not executable — reinstall the APK."
            else "is missing from it — uninstall Vorv and install this APK again.")

    /** True when this x86_64 phone runs the ARM64 payload through ARM translation (proot cannot run). */
    fun translationBlocked(): Boolean = armTranslationBlocksProot(
        System.getProperty("os.arch"),
        android.os.Build.SUPPORTED_ABIS?.toList().orEmpty(),
    )

    fun inspectPayload(): LinuxPayload.State = payload.inspect()

    fun payloadReport(): LinuxPayload.State = payload.payloadReport()

    override fun isAvailable(): Boolean = payload.executable() != null

    fun isProvisioned(): Boolean = provisioner.isProvisioned(rootfs, stamp)

    /** True once the system has answered a command or been started this session. */
    @Volatile
    var running: Boolean = false
        private set

    /** The one guest process a stop must end, when one is alive. */
    @Volatile
    private var live: Process? = null

    /** The one plain line Setup shows: running or stopped, and the real home. */
    fun statusLine(): String = statusText(isProvisioned(), running, home.absolutePath)

    /**
     * Starts the system: unpacks it on first use, then runs one real command and
     * keeps what it said. A failure says why and leaves [running] false.
     */
    suspend fun start(): Result<Shell> {
        val shell = run("cat /etc/debian_version; uname -m", 120_000, emptyList(), "/root")
        return if (shell.ok) {
            running = true
            Result.success(shell)
        } else {
            Result.failure(
                IllegalStateException(shell.error ?: "the Linux system did not answer"),
            )
        }
    }

    /**
     * Stops the guest: ends a command that is still running and marks the
     * system stopped. Nothing is deleted; the next command starts a new proot.
     */
    fun stop() {
        running = false
        live?.let { process -> Attempt.of("SIGTERM the guest on stop") { process.destroy() } }
    }

    /**
     * Why the system is or is not usable on this phone, in words the owner can
     * read off the Setup card. A missing payload is the one failure that
     * cannot be fixed from inside the app, so it has to name itself instead of
     * leaving a bare "not packaged".
     */
    fun diagnose(): String {
        val lines = mutableListOf<String>()
        lines += "version " + runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).let { "${it.versionName} (${it.longVersionCode})" }
        }.getOrElse { "unknown" }
        lines += "ABIs " + android.os.Build.SUPPORTED_ABIS.joinToString(",")
        if (translationBlocked()) {
            lines += "ABI translation: this x86_64 phone runs the ARM64 payload through ARM " +
                "translation; proot cannot run under it"
        }
        lines += "nativeLibraryDir " + nativeDir.absolutePath

        val state = inspectPayload()
        lines += "proot in APK: " + (state.apkEntry ?: "MISSING — this build really has no payload")
        lines += "runtime resolved: " + (state.resolvedPath ?: "not found by the ClassLoader")
        lines += "extracted copy: " + if (state.extracted) "present" else "MISSING"
        val loader = resolveLoader()
        lines += "proot loader: " + (loader?.absolutePath ?: "NOTHING EXECUTABLE — reinstall the APK")
        if (state.listing.isEmpty()) {
            lines += "nativeLibraryDir holds nothing — the installer unpacked no libraries for this install"
        } else {
            lines += "nativeLibraryDir holds " + state.listing.take(12).joinToString(",") +
                if (state.listing.size > 12) " (+${state.listing.size - 12})" else ""
        }

        val assets = runCatching { context.assets.list("forge/linux")?.toList() ?: emptyList() }.getOrElse { emptyList() }
        lines += "payload " + if (assets.contains("rootfs.tar")) "rootfs.tar present" else
            "rootfs.tar MISSING (assets/forge/linux has: " + (if (assets.isEmpty()) "nothing" else assets.joinToString(",")) + ")"
        lines += "rootfs " + if (isProvisioned()) "unpacked" else "not unpacked yet"
        return lines.joinToString("\n")
    }

    suspend fun provision(): Result<File> = withContext(Dispatchers.IO) {
        if (!isAvailable()) {
            val inApk = payload.inspect().payloadInApk
            return@withContext Result.failure(
                IllegalStateException(
                    if (inApk)
                        "The payload is in this APK but Android did not unpack it for this install, so it cannot run. " +
                            "Uninstall Vorv and install this APK again."
                    else "This build carries no Linux system. Package it with tools/forge/fetch-linux.sh.",
                ),
            )
        }
        // The loader is NOT copied into app storage. Android 10+ refuses to
        // execute a file the app itself wrote there (targetSdk >= 29), so a copy
        // in filesDir can never start proot — it has to stay where the installer
        // unpacked it, in nativeLibraryDir.
        val provisioned = provisioner
            .provision(
                rootfs = rootfs,
                stamp = stamp,
                loaderOk = { resolveLoader() != null },
                loaderFailure = { IllegalStateException(missingLoaderMessage()) },
                extract = { extractRootfs() },
            )
        // An install provisioned before R-2 was fixed already has a valid stamp and
        // will never be unpacked again, so the two hard links the old unpacker
        // dropped are put back in place. No re-extract: packages installed in the
        // guest survive.
        provisioned.onSuccess { RootfsLinks.repair(rootfs) }
        if (provisioned.isSuccess) {
            // A stamp only says the tar was unpacked, not that the pieces the guest
            // needs are really there. Check the tree itself, and unpack it again
            // once from the copy inside the APK before telling the owner it is bad.
            val first = GuestTree.broken(rootfs)
            if (first.isNotEmpty()) {
                lastRebuildNote = "the Linux system was rebuilt from the APK because these pieces " +
                    "failed the check: " + first.joinToString("; ")
                rootfs.deleteRecursively()
                stamp.delete()
                runCatching { extractRootfs() }
                RootfsLinks.repair(rootfs)
                // A-59: the rebuild deleted the stamp. It must be written
                // back, or provision reports success while the next launch
                // sees an unprovisioned tree and extracts again over the
                // packages the owner just installed.
                val recorded = provisioner.acceptRebuilt(rootfs, stamp, GuestTree.broken(rootfs))
                recorded.exceptionOrNull()?.let { return@withContext Result.failure(it) }
            }
        }
        provisioned.map { root }
    }

    /**
     * Runs one shell command inside the Linux system and returns what it said.
     *
     * proot is given the app's own view of /dev, /proc and /sys read-only where
     * the guest only needs to read them, and the guest's home is a folder
     * inside the computer, so work survives between commands.
     */
    override suspend fun run(
        command: String,
        timeoutMs: Long,
        binds: List<Pair<String, String>>,
        workDir: String,
    ): Shell = withContext(Dispatchers.IO) {
        // An x86_64 phone running this ARM64 payload through ARM translation
        // cannot run proot: the translator hangs on proot's ptrace and aborts
        // it before the guest starts. Fail at once with the reason instead of
        // waiting out the whole timeout.
        if (translationBlocked()) {
            return@withContext missingPiece(TRANSLATION_REFUSAL)
        }
        // A provisioning failure is NOT a timeout. The flag is what the tools
        // print, and calling it a timeout sent the owner looking at slow
        // commands instead of at the rootfs that never unpacked.
        provision().onFailure {
            return@withContext Shell(-1, "", "Linux was not provisioned: ${it.message ?: "unknown error"}", false)
        }
        // H-2: provisioning can delete and re-extract the rootfs, so the hosts
        // blocklist is (re)written after it and before anything runs.
        writeGuestHosts()
        // Fail closed: a guest command with no egress guard is the hole this
        // fixes, so if the proxy cannot start the command does not run.
        val proxyPort = try {
            egressProxy.ensureStarted()
        } catch (e: Exception) {
            return@withContext Shell(
                -1,
                "vorv: the guest egress guard could not start, so the command was not run (H-2).",
                null,
                false,
            )
        }
        val proot = payload.executable()
            ?: return@withContext missingPiece(
                "Android has not unpacked this app's Linux binaries, so proot cannot run here. " +
                    "The APK does contain them" +
                    (if (payload.inspect().payloadInApk) " (lib/…/libforge-proot.so)" else "") +
                    " — the unpack happens at install time, so uninstall Vorv and install the APK again.",
            )
        val home = home.apply { mkdirs() }
        val tmp = File(root, "tmp").apply { mkdirs() }
        val loader = resolveLoader()
            ?: return@withContext missingPiece(missingLoaderMessage())
        val argv = prootArgv(proot, rootfs, home, tmp, binds, workDir, command)
        val env = guestEnv(loader, tmp, proot.parentFile ?: File("/"), proxyPort)
        val first = launch(argv, env, home, timeoutMs)
        val firstSaid = first.output + first.error.orEmpty()
        if (first.exitCode == 0 || first.timedOut || !firstSaid.contains("execve(")) {
            return@withContext first
        }
        val broken = GuestTree.broken(rootfs)
        if (broken.isNotEmpty()) {
            return@withContext Shell(
                first.exitCode,
                first.output + "\nvorv: the unpacked Linux system is broken: " + broken.joinToString("; "),
                first.error,
                false,
            )
        }
        // Every file the guest asks for is there, so the refusal is in the way
        // proot was told to start it. Two things can cause that and both are
        // reversible here: the two symlinks between /bin/sh and dash, and
        // PROOT_NO_SECCOMP, which is a shortcut some kernels will not take.
        val altArgv = prootArgv(proot, rootfs, home, tmp, binds, workDir, command, program = "/usr/bin/dash")
        val second = launch(altArgv, env - "PROOT_NO_SECCOMP", home, timeoutMs)
        if (second.ok) {
            return@withContext Shell(
                second.exitCode,
                second.output + "\nvorv: the guest only started by its fallback route " +
                    "(dash directly, without the no-seccomp shortcut). It works, and the plain " +
                    "route still needs fixing.",
                null,
                false,
            )
        }
        Shell(
            first.exitCode,
            first.output + "\nvorv: every file the guest needs is present and both start routes " +
                "were refused, so proot itself cannot start the guest on this phone.\n" +
                "vorv: fallback route said: " +
                (second.output + second.error.orEmpty()).lineSequence().take(6).joinToString(" | "),
            first.error,
            false,
        )
    }

    /**
     * H-2: a best-effort blocklist inside the guest. 0.0.0.0, NOT 127.0.0.1:
     * proot shares the phone's network stack, so a loopback mapping could
     * reach a service the phone itself runs. Rewritten per command because
     * provisioning may re-extract the rootfs; ten lines cost nothing.
     */
    internal fun writeGuestHosts() = writeGuestHosts(rootfs)

    /** Closing a finished process's pipes is best-effort; the run's own result
     *  is what the model is told about, so these two closes stay quiet. */
    private fun closeQuietly(vararg streams: java.io.Closeable) {
        streams.forEach { runCatching { it.close() } }
    }

    /**
     * One proot run: start it, drain BOTH pipes, enforce the timeout.
     *
     * stdout and stderr are kept apart, because `shell` promises the model the
     * real stderr. They are drained on two threads for the reason
     * java.lang.Process states: "failure to promptly ... read the output stream
     * of the process may cause the process to block, or even deadlock" — a full
     * pipe leaves the child waiting forever while this thread waits for it.
     *
     * #9 (code review, 2026-11-20): the wait runs under [runInterruptible], so
     * cancelling the coroutine — STOP, or the kernel's per-tool timeout —
     * interrupts this thread and the guest process is killed. Before this, a
     * cancelled call left proot and everything it had started running: a
     * compile kept writing into the phone for a task that no longer existed,
     * and the next call raced it for the same files.
     */
    private suspend fun launch(
        argv: List<String>,
        env: Map<String, String>,
        home: File,
        timeoutMs: Long,
    ): Shell = runInterruptible(Dispatchers.IO) {
        val builder = ProcessBuilder(argv)
        builder.environment().putAll(env)
        builder.directory(home)
        val process = runCatching { builder.start() }.getOrElse {
            return@runInterruptible Shell(
                -1, "", "proot could not be started: ${it.message ?: it.javaClass.simpleName}", false,
            )
        }
        // Nothing is ever written to proot's stdin, and every pipe this leaves
        // open costs the app two file descriptors for the life of the process.
        runCatching { process.outputStream.close() }
        live = process

        try {
        val out = StringBuilder()
        val err = StringBuilder()
        fun drain(name: String, ins: java.io.InputStream, into: StringBuilder) = Thread {
            try {
                drainCapped(ins, into)
            } catch (e: Exception) {
                // A pipe that dies mid-read is data, not noise: the model gets
                // the note in place of the output it will never see.
                synchronized(into) {
                    into.append("\nvorv: this stream stopped early: ${e.message ?: e::class.java.simpleName}")
                }
            }
        }.apply { isDaemon = true; this.name = name; start() }
        // Reading on this thread would block *before* the timeout is checked: a
        // command that never exits and never prints would never time out. The
        // drains run on their own threads so waitFor() is the thing that decides.
        val drainOut = drain("vorv-guest-stdout", process.inputStream, out)
        val drainErr = drain("vorv-guest-stderr", process.errorStream, err)

        val finished = try {
            process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            // The coroutine was cancelled: the caller is gone, so nothing will
            // ever read this output. Stop the guest and let runInterruptible
            // surface the cancellation.
            endGuest(process)
            drainOut.join(500)
            drainErr.join(500)
            closeQuietly(process.inputStream, process.errorStream)
            throw CancellationException("the guest command was cancelled")
        }
        if (!finished) {
            val died = endGuest(process)
            drainOut.join(500)
            drainErr.join(500)
            closeQuietly(process.inputStream, process.errorStream)
            // #6: a kill that does not take is the wedge the dead-shell wall
            // exists for — arm it, so the next call fails fast instead of
            // queueing behind a process that is still there.
            if (!died) {
                SessionGrants.blockShell(
                    "proot ignored a kill after ${timeoutMs}ms; the Linux system is wedged in this session",
                )
            }
            val said = synchronized(err) { err.toString() }
            return@runInterruptible Shell(
                -1,
                synchronized(out) { out.toString() },
                listOf(said.trimEnd(), "vorv: stopped after ${timeoutMs}ms")
                    .filter { it.isNotBlank() }
                    .joinToString("\n"),
                true,
            )
        }
        drainOut.join(2_000)
        drainErr.join(2_000)
        closeQuietly(process.inputStream, process.errorStream)
        val code = process.exitValue()
        // A guest that answered really did start; Setup can say "running".
        if (code == 0) running = true
        Shell(
            code,
            synchronized(out) { out.toString() },
            synchronized(err) { err.toString() },
            false,
        )
        } finally {
            live = null
        }
    }

    /**
     * #9 (code review, 2026-11-20): stop proot and, with it, the guest.
     *
     * SIGTERM first, so proot can run its own `--kill-on-exit` teardown and
     * take the whole process tree down; SIGKILL only if it ignores that. The
     * old code went straight to `destroyForcibly`, which kills proot alone and
     * leaves the guest running. Returns true when the process is really gone.
     */
    private fun endGuest(process: Process): Boolean {
        Attempt.of("SIGTERM the guest") { process.destroy() }
        if (Attempt.orDefault("wait for the guest to leave", false) {
                process.waitFor(2, TimeUnit.SECONDS)
            }
        ) {
            return true
        }
        Attempt.of("SIGKILL the guest") { process.destroyForcibly() }
        return Attempt.orDefault("wait for the killed guest to leave", false) {
            process.waitFor(3, TimeUnit.SECONDS)
        }
    }

    companion object {
        /**
         * The proot command line, built as argv so no shell ever parses a path
         * (the same rule as [host.vorv.forge.ToolchainArgs]). Pure: the exact
         * instruction sequence is pinned by unit tests without a device.
         */
        internal fun prootArgv(
            proot: File,
            rootfs: File,
            home: File,
            tmp: File,
            binds: List<Pair<String, String>>,
            workDir: String,
            command: String,
            program: String = "/bin/sh",
        ): List<String> = buildList {
            add(proot.absolutePath)
            add("-0")
            // Android's storage refuses hard links for some files and proot then
            // answers "Permission denied". Packages such as libgl1-mesa-dri carry
            // a dozen files hard-linked to one another, so dpkg could not unpack
            // them. This proot build has the Termux fix: a link request becomes a
            // symlink instead of failing.
            add("--link2symlink")
            // #9 (code review, 2026-11-20): proot is the parent of everything a
            // command starts. Asked to leave, it takes its tracees with it —
            // without this flag `apt-get install` kept writing into the rootfs
            // after the tool call that started it was gone. Note it cannot help
            // once proot itself is SIGKILLed, which is why the kill path below
            // tries a plain terminate first.
            add("--kill-on-exit")
            add("-r"); add(rootfs.absolutePath)
            add("-b"); add("/dev")
            add("-b"); add("/proc")
            add("-b"); add("/sys")
            add("-b"); add("$home:/root")
            add("-b"); add("$tmp:/tmp")
            // Guest paths are what the command sees; host paths are real folders
            // on the phone (the user's workspace, for instance).
            binds.forEach { (hostPath, guestPath) ->
                add("-b"); add(if (hostPath == guestPath) hostPath else "$hostPath:$guestPath")
            }
            add("-w"); add(workDir)
            add(program); add("-lc"); add(command)
        }

        /**
         * Every place a proot loader might be, in the order they may be used.
         *
         * Pure and ordered so a test can pin it: the installer-unpacked library
         * in nativeLibraryDir must always be chosen over a copy in app storage.
         */
        /**
         * A-156: a native loader that is present but NOT executable must not
         * fall through to the filesDir copy. Android 10+ refuses to exec from
         * app storage, so that fallback would silently choose a path that
         * cannot run instead of reporting the reinstall fix. Pure, so the
         * half-installed state is testable without a device.
         */
        internal fun loaderFrom(nativeDir: File, legacyLoaderDir: File): File? {
            val native = loaderCandidates(nativeDir, legacyLoaderDir)
                .firstOrNull { it.parentFile == nativeDir && it.isFile }
                ?: return null
            return native.takeIf { it.canExecute() }
        }

        internal fun loaderCandidates(nativeDir: File, legacyLoaderDir: File): List<File> = listOf(
            File(nativeDir, "libforge-proot-loader.so"),
            File(nativeDir, "loader"),
            File(legacyLoaderDir, "loader"),
        )

        /** proot's environment: its loader, its libraries, a writable /tmp. */
        internal fun guestEnv(
            loader: File,
            tmp: File,
            nativeDir: File,
            proxyPort: Int? = null,
        ): Map<String, String> = buildMap {
            putAll(baseGuestEnv(loader, tmp, nativeDir))
            if (proxyPort != null) {
                // H-2: every guest HTTP(S) request goes through the loopback
                // guard. no_proxy is emptied on purpose: a default that skipped
                // the proxy for some host would be a hole in the policy.
                val proxy = "http://127.0.0.1:$proxyPort"
                put("http_proxy", proxy)
                put("https_proxy", proxy)
                put("HTTP_PROXY", proxy)
                put("HTTPS_PROXY", proxy)
                put("ALL_PROXY", proxy)
                put("no_proxy", "")
                put("NO_PROXY", "")
            }
        }

        private fun baseGuestEnv(loader: File, tmp: File, nativeDir: File): Map<String, String> = mapOf(
            // PROOT_LOADER is exec'd by proot, so it must sit in a directory the
            // platform allows execution from — never in filesDir on Android 10+.
            "PROOT_LOADER" to loader.absolutePath,
            "PROOT_TMP_DIR" to tmp.absolutePath,
            // proot is linked against libtalloc.so and libandroid-shmem.so, whose
            // compiled-in runpath is /data/data/com.termux/files/usr/lib — a Termux
            // path that does not exist here. Without this the dynamic linker fails
            // to resolve them and proot dies before main(). Our copies sit next to
            // the binary in nativeLibraryDir, which is where this points.
            "LD_LIBRARY_PATH" to nativeDir.absolutePath,
            // The app has no seccomp filter to inherit; avoids a needless probe.
            "PROOT_NO_SECCOMP" to "1",
            "HOME" to "/root",
            "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "TERM" to "dumb",
            "LANG" to "C.UTF-8",
        )

        /** H-2: writes the guest's /etc/hosts (see [GUEST_HOSTS]). */
        internal fun writeGuestHosts(rootfs: File) {
            try {
                File(rootfs, "etc").mkdirs()
                File(rootfs, "etc/hosts").writeText(GUEST_HOSTS)
            } catch (e: java.io.IOException) {
                Log.w("VorvLinux", "could not write the guest hosts blocklist: ${e.message}")
            }
        }

        /** H-2: the guest's /etc/hosts; metadata names point at 0.0.0.0. */
        internal const val GUEST_HOSTS =
            "127.0.0.1 localhost\n" +
                "::1 localhost ip6-localhost ip6-loopback\n" +
                "0.0.0.0 metadata.google.internal metadata.goog instance-data\n"

        /**
         * A-58 — a missing piece of the runtime (proot, its loader) is a setup
         * failure, not a timeout. The flag used to be true, so the tools told
         * the model and the owner that the command had run too long when
         * nothing had run at all.
         */
        internal fun missingPiece(why: String): Shell = Shell(-1, "", why, timedOut = false)

        /** The guest home under filesDir/linux; proot binds it over /root. */
        const val HOME_DIR = "home"

        /**
         * The plain status line the owner reads in Setup: running or stopped,
         * and the real home path. Pure, so its wording is pinned by a test.
         */
        internal fun statusText(provisioned: Boolean, running: Boolean, homePath: String): String = when {
            !provisioned ->
                "Linux system: stopped — not set up yet. Home will be $homePath. " +
                    "The first start unpacks Debian 12 (103 MB)."
            running -> "Linux system: running — home $homePath"
            else -> "Linux system: stopped — home $homePath. The next command starts it again."
        }

        /** Bumped when the payload layout changes, so provision() re-extracts. */
        internal const val STAMP = "debian-12-bookworm-arm64-proot-5.1.107"

        /**
         * Plain-language refusal for an x86_64 phone that runs this ARM64
         * payload through ARM translation. Measured on the x86_64 Android 14
         * emulator (ABIs x86_64,arm64-v8a): proot started and hung before the
         * guest ran; 180 s later the app reported "the guest did not answer",
         * and the tombstone was libndk_translation.so
         * GuestThread::ProcessPendingSignalsImpl -> guest_signal_handling.cc:145:
         * CHECK failed: 1 != 1 (SIGABRT) inside the binfmt_misc ARM64 runner.
         * proot works on ARM64 phones; the translator cannot trace the guest.
         */
        internal const val TRANSLATION_REFUSAL =
            "Vorv's Linux system cannot run on this phone: it is an x86_64 device running " +
                "Vorv's ARM64 Linux binaries through ARM translation, and proot (the engine of " +
                "the Linux system) does not work under that translation — the translator aborts " +
                "proot with SIGABRT before the guest starts. It works on ARM64 phones."

        /**
         * True when this x86_64 host runs the ARM64 payload through ARM
         * translation. The app process itself is ARM64 there (os.arch is
         * aarch64) while the device's supported ABIs lead with x86_64.
         */
        internal fun armTranslationBlocksProot(processArch: String?, supportedAbis: List<String>): Boolean =
            (processArch == "aarch64" || processArch == "arm64" || processArch?.startsWith("arm") == true) &&
                supportedAbis.any { it == "x86_64" || it == "x86" }



        /**
         * Output kept in memory per command. 12k chars cut real compiler logs
         * mid-diagnostic; 200k holds a full build log while a runaway command
         * still cannot eat the phone's memory.
         */
        internal const val MAX_OUTPUT = 200_000

        /** Appended once when a pipe produced more than [MAX_OUTPUT] chars. */
        internal const val TRUNCATED = "\nvorv: this stream was cut at $MAX_OUTPUT characters"

        /**
         * Copies one pipe into [into], stopping at [MAX_OUTPUT] chars and
         * appending [TRUNCATED] once. Here, not on the instance, so the ceiling
         * is testable without a proot rootfs: a command that floods a pipe must
         * not grow the app's heap. Both pipes are drained this way.
         */
        internal fun drainCapped(ins: java.io.InputStream, into: StringBuilder) {
            val reader = ins.bufferedReader()
            val buf = CharArray(8 * 1024)
            while (true) {
                val n = reader.read(buf)
                if (n <= 0) break
                synchronized(into) {
                    val room = MAX_OUTPUT - into.length
                    if (room > 0) into.append(buf, 0, minOf(n, room))
                    // A-153: the marker means "more bytes existed". Reaching
                    // the cap exactly is not evidence; a later read that finds
                    // another byte (n > room, where room is 0) is.
                    if (n > room && !into.endsWith(TRUNCATED)) into.append(TRUNCATED)
                }
            }
        }
    }

    /**
     * What one guest command produced.
     *
     * [output] is the command's stdout, [error] its stderr (both drained
     * separately, both capped at [MAX_OUTPUT]); neither is ever the other's
     * text. [exitCode] is -1 when no command ran at all — provisioning, the
     * egress guard, a missing loader or the timeout — and callers must say
     * "never ran", never "exited with code -1".
     */
    data class Shell(val exitCode: Int, val output: String, val error: String?, val timedOut: Boolean) {
        val ok: Boolean get() = exitCode == 0 && !timedOut
    }

    /** Unpacks the root filesystem, preserving the symlinks and hard links Debian needs. */
    private fun extractRootfs() {
        context.assets.open("forge/linux/rootfs.tar").use { raw ->
            RootfsTar.extract(raw, rootfs)
        }
    }

}

/**
 * The provision decision, free of Android types so a JVM test can drive it.
 *
 * 0.9.2 shipped this ordering wrong: `provision()` asked `isProvisioned()` — which
 * requires the stamp — and only wrote the stamp afterwards, so on a fresh install
 * the check could not pass and the stamp was never written. Provisioning failed on
 * every run, on every phone, and said "the Linux root filesystem is incomplete"
 * while the tree it had just unpacked was fine. Nothing in the suite could see it
 * because only pure helpers were tested.
 *
 * The stamp is also read, not just tested for existence: the constant is bumped
 * when the payload layout changes, and a stamp that no longer equals it means the
 * unpacked tree is stale and must be built again.
 */
internal class RootfsProvisioner(private val stampValue: String) {

    fun isProvisioned(rootfs: File, stamp: File): Boolean =
        File(rootfs, MARKER).isFile &&
            stamp.isFile &&
            runCatching { stamp.readText().trim() == stampValue }.getOrDefault(false)

    /**
     * Extract when the tree is missing or stale, then confirm what landed and
     * record the stamp. A failure leaves no half-built tree and no stamp.
     */
    fun provision(
        rootfs: File,
        stamp: File,
        loaderOk: () -> Boolean = { true },
        loaderFailure: () -> Exception = { IllegalStateException(INCOMPLETE) },
        extract: () -> Unit,
    ): Result<Unit> {
        if (isProvisioned(rootfs, stamp)) return Result.success(Unit)
        try {
            rootfs.deleteRecursively()
            rootfs.mkdirs()
            extract()
            if (!loaderOk()) {
                rootfs.deleteRecursively()
                return Result.failure(loaderFailure())
            }
            if (!File(rootfs, MARKER).isFile) {
                rootfs.deleteRecursively()
                return Result.failure(IllegalStateException(INCOMPLETE))
            }
            writeStampAtomically(stamp, stampValue)
            return Result.success(Unit)
        } catch (e: Exception) {
            rootfs.deleteRecursively()
            return Result.failure(e)
        }
    }

    /**
     * A-59 — used after the tree-check rebuild in [LinuxSystem.provision]. That
     * rebuild deletes the stamp and unpacks the tree again; nothing used to
     * write the stamp back, so provision reported success while
     * [isProvisioned] was false and the next launch deleted the freshly rebuilt
     * tree and extracted it once more over the owner's packages. Record the
     * stamp for the tree that passed the check, and refuse success if the
     * record did not take.
     */
    fun acceptRebuilt(rootfs: File, stamp: File, broken: List<String>): Result<Unit> {
        if (broken.isNotEmpty()) return Result.failure(IllegalStateException(GuestTree.describe(broken)))
        writeStampAtomically(stamp, stampValue)
        return if (isProvisioned(rootfs, stamp)) Result.success(Unit)
        else Result.failure(IllegalStateException(INCOMPLETE))
    }

    companion object {
        /** Present in every Debian rootfs and in nothing else we unpack. */
        const val MARKER = "etc/debian_version"
        const val INCOMPLETE = "the Debian root filesystem is incomplete"
    }
}

/**
 * #117 — writes the provisioning stamp as a whole file, never half of one.
 *
 * The stamp used to be a plain `writeText`. A process killed mid-write left a
 * torn value, which no longer matched [RootfsProvisioner]'s stamp, so the NEXT
 * launch treated the tree as stale and deleted the entire rootfs — including
 * every package the owner had installed into it. The write goes to a sibling
 * temporary file, is flushed to disk, and is then renamed over the old stamp:
 * POSIX requires rename to replace the destination atomically, so a reader
 * sees either the previous stamp or the new one, never a partial value.
 *
 * [write] is a seam for the torn-write test; production always syncs.
 */
internal fun writeStampAtomically(
    stamp: File,
    value: String,
    write: (File, ByteArray) -> Unit = ::writeSyncedStamp,
) {
    stamp.parentFile?.mkdirs()
    val tmp = File(stamp.parentFile, stamp.name + ".tmp")
    tmp.delete()
    try {
        write(tmp, value.toByteArray())
        if (!tmp.renameTo(stamp)) {
            // Android's filesystems replace an existing name atomically. If one
            // refuses, fall back to replacing the stamp explicitly — the old
            // value is still whole until this point.
            if (!stamp.delete() || !tmp.renameTo(stamp)) error("could not write ${stamp.path}")
        }
    } finally {
        tmp.delete()
    }
}

private fun writeSyncedStamp(file: File, bytes: ByteArray) {
    java.io.FileOutputStream(file).use { out ->
        out.write(bytes)
        out.flush()
        out.fd.sync()
    }
}

/**
 * The two hard links Debian's rootfs carries, and the in-place repair for installs
 * that were provisioned before R-2 (review 2026-11-14) dropped them.
 *
 * Those installs hold a valid stamp, so the tree is never unpacked again; without
 * this, `usr/bin/perl5.36.0` and `usr/bin/uncompress` would stay missing for the
 * life of the install. Repairing only what is absent keeps it idempotent and never
 * overwrites a file a package installed in the guest owns.
 */
internal object RootfsLinks {

    val LINKS = listOf(
        "usr/bin/perl5.36.0" to "usr/bin/perl",
        "usr/bin/uncompress" to "usr/bin/gunzip",
    )

    fun repair(rootfs: File) {
        for ((name, target) in LINKS) {
            val link = File(rootfs, name)
            if (link.exists()) continue
            val source = File(rootfs, target)
            if (!source.isFile) continue
            link.parentFile?.mkdirs()
            val linked = runCatching {
                java.nio.file.Files.createLink(link.toPath(), source.toPath())
            }.isSuccess
            if (!linked) {
                runCatching {
                    source.inputStream().use { input ->
                        link.outputStream().use { input.copyTo(it) }
                    }
                    link.setExecutable(source.canExecute(), false)
                }
            }
        }
    }
}

/**
 * The files a Debian guest must have before anything is asked of it, checked the
 * way the guest will follow them.
 *
 * 0.9.10 on the owner's phone reported proot's bare `execve("/usr/bin/sh"): No
 * such file or directory` for every command, which names the program proot tried
 * and nothing about why. A missing or dangling piece in the unpacked tree looks
 * exactly like that, and so does a tree that is complete; this decides which,
 * and names the paths instead of leaving the owner with proot's guess list.
 */
internal object GuestTree {

    val REQUIRED = listOf(
        "bin/sh",
        "usr/bin/dash",
        "usr/bin/tar",
        "usr/bin/dpkg-deb",
        "usr/bin/apt-get",
        "lib/ld-linux-aarch64.so.1",
        "usr/lib/aarch64-linux-gnu/libc.so.6",
        "etc/debian_version",
    )

    private const val MAX_LINKS = 16

    /**
     * Why each required path is unusable, one sentence per path. Empty means the
     * tree is whole as far as can be seen from outside the guest.
     *
     * Symlinks are followed by hand, from the guest's root: a link written as
     * `/lib/x` or `../usr/lib/x` must resolve inside the rootfs and nowhere else.
     */
    fun broken(rootfs: File): List<String> = REQUIRED.mapNotNull { path ->
        when (val verdict = resolve(rootfs, path)) {
            null -> null
            else -> "$path — $verdict"
        }
    }

    fun describe(broken: List<String>): String =
        "The Linux system on this phone is incomplete, so it was refused rather than half-started: " +
            broken.joinToString("; ") +
            ". Uninstalling Vorv and installing the APK again rebuilds it from the copy in the app."

    /** null when [path] resolves to a readable regular file inside [rootfs]. */
    private fun resolve(rootfs: File, path: String): String? {
        var current = path
        var links = 0
        while (true) {
            val file = File(rootfs, current)
            if (!file.exists() && !java.nio.file.Files.isSymbolicLink(file.toPath())) {
                return "missing"
            }
            if (!java.nio.file.Files.isSymbolicLink(file.toPath())) {
                return if (file.isFile) null else "is a folder, not a file"
            }
            if (++links > MAX_LINKS) return "is a symlink that never ends"
            val target = java.nio.file.Files.readSymbolicLink(file.toPath()).toString()
            val before = current
            current = if (target.startsWith("/")) target.trimStart('/') else
                java.nio.file.Paths.get(current).parent?.resolve(target)?.normalize()?.toString()
                    ?: target
            if (current.startsWith("..")) return "is a symlink pointing outside the Linux system"
            // #120: compare with the path the link was read from, both guest-relative.
            // The old comparison used file.path (absolute), so it never matched
            // and a link to itself was only caught at the 16-link cap.
            if (current == before) return "is a symlink to itself"
        }
    }
}

/** Tar handling for the root filesystem, kept separate so it can be tested without Android. */
internal object RootfsTar {
    /**
     * Accepts a plain tar or a gzipped one. The asset is a plain tar because AGP
     * strips a .gz suffix from asset names, but a gzipped stream is still read
     * so the payload can be swapped without touching this code.
     */
    fun extract(tarData: java.io.InputStream, rootfs: File) {
        val base = rootfs.canonicalFile
        val buffered = java.io.BufferedInputStream(tarData).apply { mark(2) }
        val gzipped = buffered.read() == 0x1f && buffered.read() == 0x8b
        buffered.reset()
        val stream: java.io.InputStream =
            if (gzipped) GzipCompressorInputStream(buffered) else buffered
        stream.use {
            TarArchiveInputStream(it).use { tar ->
                while (true) {
                    val entry = tar.nextEntry ?: break
                    val name = entry.name.removePrefix("./").trimEnd('/')
                    if (name.isEmpty()) continue
                    val target = File(base, name).canonicalFile
                    // A tar entry must never resolve outside the rootfs.
                    if (!target.path.startsWith(base.path + File.separator) && target != base) {
                        throw SecurityException("rootfs entry escapes the tree: ${entry.name}")
                    }
                    when {
                        entry.isDirectory -> target.mkdirs()
                        entry.isSymbolicLink -> {
                            target.parentFile?.mkdirs()
                            target.delete()
                            java.nio.file.Files.createSymbolicLink(
                                target.toPath(), java.nio.file.Paths.get(entry.linkName),
                            )
                        }
                        entry.isLink -> {
                            // R-2 (review 2026-11-14): the Debian rootfs this app ships
                            // DOES contain hard links (usr/bin/perl5.36.0 -> usr/bin/perl,
                            // usr/bin/uncompress -> usr/bin/gunzip). Skipping them silently
                            // removed those paths from the guest, so commands Debian
                            // packaging expects later failed with "not found". Link the
                            // already-extracted target; copy it if the filesystem refuses.
                            val source = File(base, entry.linkName.removePrefix("./")).canonicalFile
                            if (!source.path.startsWith(base.path + File.separator)) {
                                throw SecurityException(
                                    "rootfs hard link escapes the tree: ${entry.name} -> ${entry.linkName}")
                            }
                            target.parentFile?.mkdirs()
                            target.delete()
                            if (!source.isFile) {
                                throw IllegalStateException(
                                    "rootfs hard link ${entry.name} -> ${entry.linkName} " +
                                        "names an entry that was not extracted before it")
                            }
                            val linked = runCatching {
                                java.nio.file.Files.createLink(target.toPath(), source.toPath())
                            }.isSuccess
                            if (!linked) {
                                source.inputStream().use { input ->
                                    target.outputStream().use { input.copyTo(it) }
                                }
                                target.setExecutable(source.canExecute(), false)
                            }
                        }
                        entry.isFile -> {
                            target.parentFile?.mkdirs()
                            target.outputStream().use { tar.copyTo(it) }
                            // #119: any exec bit makes the file executable. The
                            // owner bit alone lost programs a payload marks
                            // 0111/0555, which the guest then could not run.
                            target.setExecutable((entry.mode and 0b001_001_001) != 0, false)
                        }
                        // Entries after this point are neither directory, symlink,
                        // hard link nor regular file: ignored deliberately, and the
                        // payload is checked for completeness elsewhere (RootfsProvisioner
                        // tests the Debian marker, and the rootfs is our own asset).
                    }
                }
            }
        }
    }
}
