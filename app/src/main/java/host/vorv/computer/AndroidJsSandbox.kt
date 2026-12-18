package host.vorv.computer

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Message ids shared by [AndroidJsSandbox] and [JsSandboxService]. */
internal object JsSandboxProtocol {
    const val MSG_RUN = 1
    const val MSG_LINE = 2
    const val MSG_RESULT = 3
    const val MSG_KILL = 4
    const val KEY_CODE = "code"
    const val KEY_TIMEOUT = "timeoutMs"
    const val KEY_MAX_OUTPUT = "maxOutput"
    const val KEY_LINE = "line"
    const val KEY_TIMED_OUT = "timedOut"
    const val KEY_ERROR = "error"
}

/**
 * Android's process boundary for the JS interpreter.
 *
 * The script runs inside [JsSandboxService], declared in its own `:js`
 * process. When the caller's deadline expires — including the case where
 * Rhino is stuck in a long native call the instruction observer cannot reach —
 * this client sends `MSG_KILL` and the service kills its process. The stuck
 * thread dies with that process, and the next call binds a fresh one.
 */
class AndroidJsSandbox(context: Context) : JsSandbox {

    private val appContext = context.applicationContext
    private val lock = Any()

    override fun run(code: String, timeoutMs: Long, maxOutput: Int): EngineRun =
        synchronized(lock) { runOnce(code, timeoutMs.coerceAtLeast(1L), maxOutput) }

    private fun runOnce(code: String, timeoutMs: Long, maxOutput: Int): EngineRun {
        val lines = Collections.synchronizedList(mutableListOf<String>())
        val connected = CountDownLatch(1)
        val result = CountDownLatch(1)
        val dead = CountDownLatch(1)
        val serviceMessenger = java.util.concurrent.atomic.AtomicReference<Messenger?>(null)
        val disconnected = java.util.concurrent.atomic.AtomicReference<String?>(null)
        var resultTimedOut = false
        var resultError: String? = null

        val replyThread = HandlerThread("vorv-js-reply").apply { start() }
        val replyHandler = Handler(replyThread.looper) { msg ->
            when (msg.what) {
                JsSandboxProtocol.MSG_LINE -> {
                    msg.data.getString(JsSandboxProtocol.KEY_LINE)?.let { lines += it }
                }
                JsSandboxProtocol.MSG_RESULT -> {
                    resultTimedOut = msg.data.getBoolean(JsSandboxProtocol.KEY_TIMED_OUT, false)
                    resultError = msg.data.getString(JsSandboxProtocol.KEY_ERROR)
                    result.countDown()
                }
            }
            true
        }
        val replyMessenger = Messenger(replyHandler)

        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                serviceMessenger.set(Messenger(binder))
                connected.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName) {
                disconnected.set("the isolated JS process was killed before it returned a result")
                connected.countDown()
                result.countDown()
                dead.countDown()
            }

            override fun onBindingDied(name: ComponentName) {
                disconnected.set("the isolated JS process binding died")
                connected.countDown()
                result.countDown()
                dead.countDown()
            }
        }

        val bound = host.vorv.tools.Attempt.orDefault("bind the isolated JS process", false) {
            appContext.bindService(
                Intent(appContext, JsSandboxService::class.java),
                connection,
                Context.BIND_AUTO_CREATE,
            )
        }
        if (!bound) {
            replyThread.quitSafely()
            return EngineRun(emptyList(), false, "could not bind the isolated JS process")
        }

        try {
            if (!connected.await(3_000, TimeUnit.MILLISECONDS)) {
                return EngineRun(emptyList(), false, "the isolated JS process did not start within 3 s")
            }
            val service = serviceMessenger.get()
                ?: return EngineRun(
                    emptyList(),
                    false,
                    disconnected.get() ?: "the isolated JS process did not provide a messenger",
                )
            val request = Message.obtain(null, JsSandboxProtocol.MSG_RUN).apply {
                replyTo = replyMessenger
                data = Bundle().apply {
                    putString(JsSandboxProtocol.KEY_CODE, code)
                    putLong(JsSandboxProtocol.KEY_TIMEOUT, timeoutMs)
                    putInt(JsSandboxProtocol.KEY_MAX_OUTPUT, maxOutput)
                }
            }
            val sendFailure = try {
                service.send(request)
                null
            } catch (e: Exception) {
                host.vorv.tools.Attempt.note("send the script to the isolated JS process", e)
                e.message ?: e.javaClass.simpleName
            }
            if (sendFailure != null) {
                return EngineRun(emptyList(), false, "could not send the script to the isolated JS process: $sendFailure")
            }

            val finished = result.await(timeoutMs + 1_500L, TimeUnit.MILLISECONDS)
            if (!finished) {
                kill(service, dead)
                return EngineRun(snapshot(lines), true, null)
            }
            if (resultTimedOut) {
                kill(service, dead)
                return EngineRun(snapshot(lines), true, null)
            }
            disconnected.get()?.let { return EngineRun(snapshot(lines), false, it) }
            return EngineRun(snapshot(lines), false, resultError)
        } finally {
            host.vorv.tools.Attempt.of("unbind the isolated JS process") {
                appContext.unbindService(connection)
            }
            replyThread.quitSafely()
        }
    }

    private fun kill(service: Messenger, dead: CountDownLatch) {
        host.vorv.tools.Attempt.of("kill the isolated JS process") {
            service.send(Message.obtain(null, JsSandboxProtocol.MSG_KILL))
        }
        dead.await(500, TimeUnit.MILLISECONDS)
    }

    private fun snapshot(lines: MutableList<String>): List<String> = synchronized(lines) { lines.toList() }
}
