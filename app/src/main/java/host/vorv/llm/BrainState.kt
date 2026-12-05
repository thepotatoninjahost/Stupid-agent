package host.vorv.llm

import com.google.gson.Gson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * The live set of facts the brains publish, and the only place they are read.
 *
 * Anything that learns something about a brain — an HTTP reply, a failed
 * engine build, the compute unit that actually ran — writes it here, so the
 * header, the send gate, the Setup health card and the agent's own episode log
 * all describe the same reality. A restart keeps the last value.
 */
object BrainState {

    private val gson = Gson()
    private val _facts = MutableStateFlow(BrainFacts())
    val facts: StateFlow<BrainFacts> = _facts.asStateFlow()

    /** Persistence is injected (prefs on device, no-op in tests). */
    private val saver = AtomicReference<((String) -> Unit)?>(null)
    private val loader = AtomicReference<(() -> String?)?>(null)

    // #111: a fact is now saved on ONE background thread, never on the thread
    // that recorded it. A cloud exchange used to pay a JSON serialisation and
    // a synchronous file write on whatever thread called update(). While a
    // write is in flight only the newest snapshot is kept, so a burst of
    // updates collapses into one write instead of one write each.
    private val saveExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "vorv-brain-facts-save").apply { isDaemon = true }
    }
    private val saveLock = Any()
    private var savePending: BrainFacts? = null
    private var saveQueued = false

    fun attachStore(save: (String) -> Unit, load: () -> String?) {
        saver.set(save)
        loader.set(load)
        load()?.let { json ->
            runCatching { gson.fromJson(json, BrainFacts::class.java) }
                .getOrNull()
                ?.let { restored ->
                    // Device facts are re-measured every boot; the rest is history.
                    _facts.value = restored.copy(
                        localBytes = 0,
                        localExpectedBytes = 0,
                        freeStorageBytes = -1,
                        abis = emptyList(),
                    )
                }
        }
    }

    fun update(block: (BrainFacts) -> BrainFacts) {
        _facts.update { block(it) }
        persistLater(_facts.value)
    }

    private fun persistLater(facts: BrainFacts) {
        if (saver.get() == null) return
        synchronized(saveLock) {
            savePending = facts
            if (saveQueued) return
            saveQueued = true
        }
        saveExecutor.execute { drainSaves() }
    }

    private fun drainSaves() {
        while (true) {
            val next = synchronized(saveLock) {
                val facts = savePending
                savePending = null
                if (facts == null) saveQueued = false
                facts
            } ?: return
            saver.get()?.let { save -> runCatching { save(gson.toJson(next)) } }
        }
    }

    fun recordProbe(e: BrainFacts.Exchange) = update { it.copy(lastProbe = e) }

    fun recordExchange(e: BrainFacts.Exchange) = update { it.copy(lastExchange = e) }

    /** Clears the history a stale failure would otherwise keep asserting. */
    fun forgetFailures() = update { it.copy(lastProbe = null, lastExchange = null, lastRuntimeError = null) }

    /** Tests only: back to a blank slate. */
    fun resetForTest(facts: BrainFacts = BrainFacts()) {
        _facts.value = facts
    }
}
