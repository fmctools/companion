package tools.fmc.companion

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * One run at a time: concurrent callers share the run already under way and get its Job; once it finishes the next
 * caller starts a new run. The run lives in [scope], so a caller that stops waiting doesn't cancel it.
 */
class SingleFlight(private val scope: CoroutineScope) {
    private var running: Job? = null

    @Synchronized
    fun run(block: suspend () -> Unit): Job {
        running?.takeIf { it.isActive }?.let { return it }
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                block()
            } finally {
                clear(job)
            }
        }
        running = job
        job.start()
        return job
    }

    @Synchronized
    private fun clear(job: Job) {
        if (running === job) running = null
    }
}

/** A one-at-a-time gate: [enter] succeeds for one caller until [exit]. */
class BusyGate {
    private var held = false

    val isHeld: Boolean
        @Synchronized get() = held

    @Synchronized
    fun enter(): Boolean {
        if (held) return false
        held = true
        return true
    }

    @Synchronized
    fun exit() {
        held = false
    }
}
