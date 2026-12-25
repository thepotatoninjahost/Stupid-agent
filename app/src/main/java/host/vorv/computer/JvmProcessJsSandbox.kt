package host.vorv.computer

import java.io.BufferedReader
import java.io.File
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * Desktop-JVM isolation for the JavaScript engine (used by the unit tests and
 * any non-Android host that has a `java` launcher). Each evaluation runs in a
 * fresh child JVM. If the script is stuck in a native call, killing that child
 * ends the stuck thread; the next run starts a clean child process.
 *
 * Android uses [AndroidJsSandbox] instead, because an APK has no `java`
 * executable on PATH; the `:js` service process provides the same boundary.
 */
internal class JvmProcessJsSandbox(
    private val java: File,
) : JsSandbox {

    private val classpath: String by lazy { buildClasspath() }

    override fun run(code: String, timeoutMs: Long, maxOutput: Int): EngineRun {
        val command = listOf(
            java.absolutePath, "-cp", classpath,
            JsProcessWorker::class.java.name,
            timeoutMs.toString(),
            maxOutput.toString(),
        )
        val process = try {
            ProcessBuilder(command).start()
        } catch (e: Exception) {
            return EngineRun(emptyList(), false, "could not start the isolated JS process: ${e.message ?: e.javaClass.simpleName}")
        }

        val lines = Collections.synchronizedList(mutableListOf<String>())
        var workerTimedOut = false
        var workerError: String? = null
        var sawDone = false
        val stderr = StringBuilder()
        val stdoutReader = Thread {
            process.inputStream.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    when {
                        line.startsWith("L:") -> decode(line.substring(2))?.let { lines += it }
                        line.startsWith("T:") -> workerTimedOut = line.substring(2) == "1"
                        line.startsWith("E:") -> workerError = decode(line.substring(2))?.takeIf { it.isNotEmpty() }
                        line == "Z" -> sawDone = true
                    }
                }
            }
        }.apply { isDaemon = true; name = "vorv-js-stdout"; start() }

        val stderrReader = Thread {
            process.errorStream.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (stderr.length < 4_000) stderr.appendLine(line)
                }
            }
        }.apply { isDaemon = true; name = "vorv-js-stderr"; start() }

        try {
            process.outputStream.use { out ->
                out.write(code.toByteArray(StandardCharsets.UTF_8))
            }
        } catch (_: Exception) {
            // The child may already have died; the exit path below reports it.
        }

        // The worker itself returns at deadline + 500 ms for a stuck caller;
        // this outer wait only covers JVM startup and kills a child that never
        // reached its own deadline handling.
        val finished = process.waitFor(timeoutMs + 2_500L, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            process.waitFor(2, TimeUnit.SECONDS)
        }
        stdoutReader.join(1_000)
        stderrReader.join(250)

        if (!finished || !sawDone) {
            if (finished && !workerTimedOut && stderr.isNotBlank() && lines.isEmpty()) {
                return EngineRun(
                    emptyList(),
                    false,
                    "the isolated JS process failed: ${stderr.toString().trim().take(300)}",
                )
            }
            return EngineRun(synchronized(lines) { lines.toList() }, true, null)
        }
        return EngineRun(
            synchronized(lines) { lines.toList() },
            workerTimedOut,
            workerError,
        )
    }

    private fun decode(value: String): String? =
        host.vorv.tools.Attempt.of("decode JS worker output") {
            String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8)
        }

    private fun buildClasspath(): String {
        val entries = LinkedHashSet<String>()
        System.getProperty("java.class.path")
            ?.split(File.pathSeparator)
            ?.filter { it.isNotBlank() }
            ?.let { entries += it }
        var loader: ClassLoader? = JsEngine::class.java.classLoader
        while (loader != null) {
            if (loader is URLClassLoader) {
                for (url in loader.urLs) {
                    host.vorv.tools.Attempt.of("add JS worker classpath $url") {
                        entries += File(url.toURI()).absolutePath
                    }
                }
            }
            loader = loader.parent
        }
        for (cls in listOf(
            JsEngine::class.java,
            JsRuntime::class.java,
            org.mozilla.javascript.Context::class.java,
            kotlin.Unit::class.java,
        )) {
            host.vorv.tools.Attempt.of("add JS worker classpath for ${cls.name}") {
                cls.protectionDomain?.codeSource?.location?.let { location ->
                    entries += File(location.toURI()).absolutePath
                }
            }
        }
        return entries.joinToString(File.pathSeparator)
    }
}

/** Entry point of the child JVM; it runs one script and reports one result. */
object JsProcessWorker {
    @JvmStatic
    fun main(args: Array<String>) {
        val timeoutMs = args.getOrNull(0)?.toLongOrNull() ?: 1_000L
        val maxOutput = args.getOrNull(1)?.toIntOrNull() ?: 8_000
        val code = System.`in`.readBytes().toString(StandardCharsets.UTF_8)
        val encoder = Base64.getEncoder()
        fun emit(prefix: String, value: String) {
            println(prefix + encoder.encodeToString(value.toByteArray(StandardCharsets.UTF_8)))
            System.out.flush()
        }
        val result = JsRuntime.run(
            code = code,
            timeoutMs = timeoutMs,
            maxOutput = maxOutput,
            onLine = { line -> emit("L:", line) },
        )
        println("T:" + if (result.timedOut) "1" else "0")
        emit("E:", result.error ?: "")
        println("Z")
        System.out.flush()
    }
}
