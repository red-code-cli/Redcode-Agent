package ai.opencode.feature.voice.phonecontrol

import ai.opencode.core.log.AppLog
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Serializes UI-mutating phone control actions so burst tool calls from Gemini Live
 * never race on Accessibility focus, stale view trees, or transient animations.
 *
 * Adapted from Jarvis `SerializedActionExecutor` with generation-based preemption support.
 */
object PhoneActionSerializer {

    private const val ACTION_TIMEOUT_MS = 15_000L

    private val mutex = Mutex()
    private val active = AtomicBoolean(false)
    private val taskGeneration = AtomicLong(0L)

    fun currentGeneration(): Long = taskGeneration.get()

    fun cancelActiveEpoch(): Long {
        val next = taskGeneration.incrementAndGet()
        active.set(false)
        return next
    }

    fun isRunning(): Boolean = active.get()

    suspend fun <T> execute(
        actionName: String,
        timeoutMs: Long = ACTION_TIMEOUT_MS,
        block: suspend () -> T,
    ): T {
        val epoch = taskGeneration.get()
        return mutex.withLock {
            if (epoch != taskGeneration.get()) {
                AppLog.voice.debug("PhoneActionSerializer: running latest queued $actionName")
            }
            active.set(true)
            val started = System.currentTimeMillis()
            try {
                withTimeoutOrNull(timeoutMs) {
                    block()
                } ?: throw IllegalStateException("Phone action '$actionName' timed out after ${timeoutMs}ms")
            } finally {
                active.set(false)
                val elapsed = System.currentTimeMillis() - started
                AppLog.voice.debug("PhoneActionSerializer: $actionName finished in ${elapsed}ms")
            }
        }
    }
}
