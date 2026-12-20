package ai.opencode.feature.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** Explicit authoritative lifecycle states for an active Gemini Live / voice session. */
enum class VoiceSessionState {
    IDLE,
    PREPARING,
    CONNECTING,
    READY,
    LISTENING,
    THINKING,
    SPEAKING,
    INTERRUPTING,
    RESUMING,
    RECONNECTING,
    ENDING,
    ERROR,
}

/** Truthful outcome of session setup or recovery. */
enum class VoiceResumptionStatus {
    NONE,
    RESUMED,
    RECONNECTED,
    NEW_SESSION,
    RESUME_FAILED,
}

/** Secret-free error classification used for retry decisions, fallback routing, and diagnostics. */
enum class VoiceErrorCategory(val retryable: Boolean) {
    NONE(retryable = false),
    TRANSPORT(retryable = true),
    TIMEOUT(retryable = true),
    PROVIDER_QUOTA(retryable = true),
    PROVIDER_TRANSIENT(retryable = true),
    AUTH_SERVER(retryable = false),
    AUTH_PHONE(retryable = false),
    MIC_PERMISSION(retryable = false),
    AUDIO_DEVICE(retryable = false),
    INVALID_REQUEST(retryable = false),
    UNKNOWN(retryable = true),
    ;

    companion object {
        fun classify(error: Throwable?, message: String? = error?.message): VoiceErrorCategory {
            if (error == null && message.isNullOrBlank()) return NONE
            val text = (message ?: error?.message.orEmpty()).lowercase()
            return when {
                error is SocketTimeoutException || text.contains("timed out") || text.contains("timeout") -> TIMEOUT
                error is UnknownHostException || error is SSLException || error is IOException -> TRANSPORT
                text.contains("microphone") && text.contains("permission") || text.contains("record_audio") -> MIC_PERMISSION
                text.contains("audio format") || text.contains("dead object") || text.contains("audio reset") -> AUDIO_DEVICE
                text.contains("api key") || text.contains("api_key") || text.contains("unauthorized") ||
                    text.contains("invalid_argument") && text.contains("key") || text.contains("permission_denied") ||
                    text.contains("401") || text.contains("403") -> if (text.contains("server")) AUTH_SERVER else AUTH_PHONE
                text.contains("quota") || text.contains("rate limit") || text.contains("resource_exhausted") ||
                    text.contains("429") -> PROVIDER_QUOTA
                text.contains("unavailable") || text.contains("overloaded") || text.contains("internal error") ||
                    text.contains("try again") || text.contains("500") || text.contains("503") || text.contains("504") -> PROVIDER_TRANSIENT
                text.contains("safety filter") || text.contains("invalid url") || text.contains("unsupported") ||
                    text.contains("bad request") || text.contains("invalid model") -> INVALID_REQUEST
                else -> UNKNOWN
            }
        }
    }
}

/** Secret-free snapshot exposed to diagnostics and in-app status observers. */
data class VoiceSessionSnapshot(
    val state: VoiceSessionState = VoiceSessionState.IDLE,
    val generation: Long = 0L,
    val resumptionStatus: VoiceResumptionStatus = VoiceResumptionStatus.NONE,
    val reconnectAttempts: Int = 0,
    val provider: String = "gemini-live",
    val serverMode: String = "unknown",
    val activeRedcodeSessionID: String? = null,
    val audioRoute: String = "default",
    val pendingPermissionID: String? = null,
    val pendingPhoneAction: String? = null,
    val lastErrorCategory: VoiceErrorCategory = VoiceErrorCategory.NONE,
    val lastTransitionAtMs: Long = 0L,
    val lastAudioPacketAtMs: Long = 0L,
    val lastTranscriptAtMs: Long = 0L,
    val hardwareRecoveries: Int = 0,
    val droppedContextCount: Int = 0,
    val foregroundServiceActive: Boolean = false,
)

/**
 * Side-effect-aware state machine enforcing valid lifecycle transitions and
 * generation isolation so stale callbacks cannot corrupt a newer voice session.
 */
class VoiceSessionStateMachine(
    private val nowMs: () -> Long = System::currentTimeMillis,
    initial: VoiceSessionSnapshot = VoiceSessionSnapshot(),
) {
    private val _snapshot = MutableStateFlow(initial)
    val snapshot: StateFlow<VoiceSessionSnapshot> = _snapshot.asStateFlow()

    val current: VoiceSessionSnapshot get() = _snapshot.value

    @Synchronized
    fun beginNewSession(
        provider: String = "gemini-live",
        serverMode: String = "unknown",
        activeRedcodeSessionID: String? = null,
    ): Long {
        val nextGen = _snapshot.value.generation + 1L
        _snapshot.value = VoiceSessionSnapshot(
            state = VoiceSessionState.PREPARING,
            generation = nextGen,
            provider = provider,
            serverMode = serverMode,
            activeRedcodeSessionID = activeRedcodeSessionID,
            lastTransitionAtMs = nowMs(),
        )
        return nextGen
    }

    @Synchronized
    fun transition(target: VoiceSessionState, expectedGeneration: Long = _snapshot.value.generation): Boolean {
        val snap = _snapshot.value
        if (expectedGeneration != snap.generation) return false
        if (snap.state == target) return true
        val allowed = ALLOWED_TRANSITIONS[snap.state].orEmpty()
        if (target !in allowed) return false
        _snapshot.value = snap.copy(state = target, lastTransitionAtMs = nowMs())
        return true
    }

    @Synchronized
    fun update(
        expectedGeneration: Long = _snapshot.value.generation,
        transform: (VoiceSessionSnapshot) -> VoiceSessionSnapshot,
    ): Boolean {
        val snap = _snapshot.value
        if (expectedGeneration != snap.generation) return false
        _snapshot.value = transform(snap)
        return true
    }

    @Synchronized
    fun resetToIdle(expectedGeneration: Long = _snapshot.value.generation): Boolean {
        val snap = _snapshot.value
        if (expectedGeneration != snap.generation) return false
        _snapshot.value = snap.copy(
            state = VoiceSessionState.IDLE,
            pendingPermissionID = null,
            pendingPhoneAction = null,
            foregroundServiceActive = false,
            lastTransitionAtMs = nowMs(),
        )
        return true
    }

    companion object {
        private val ACTIVE_STATES = setOf(
            VoiceSessionState.READY,
            VoiceSessionState.LISTENING,
            VoiceSessionState.THINKING,
            VoiceSessionState.SPEAKING,
            VoiceSessionState.INTERRUPTING,
        )

        val ALLOWED_TRANSITIONS: Map<VoiceSessionState, Set<VoiceSessionState>> = mapOf(
            VoiceSessionState.IDLE to setOf(VoiceSessionState.PREPARING, VoiceSessionState.CONNECTING),
            VoiceSessionState.PREPARING to setOf(VoiceSessionState.CONNECTING, VoiceSessionState.ENDING, VoiceSessionState.ERROR, VoiceSessionState.IDLE),
            VoiceSessionState.CONNECTING to setOf(VoiceSessionState.READY, VoiceSessionState.RESUMING, VoiceSessionState.RECONNECTING, VoiceSessionState.ENDING, VoiceSessionState.ERROR),
            VoiceSessionState.READY to setOf(VoiceSessionState.LISTENING, VoiceSessionState.THINKING, VoiceSessionState.SPEAKING, VoiceSessionState.RESUMING, VoiceSessionState.RECONNECTING, VoiceSessionState.ENDING, VoiceSessionState.ERROR),
            VoiceSessionState.LISTENING to setOf(VoiceSessionState.THINKING, VoiceSessionState.SPEAKING, VoiceSessionState.INTERRUPTING, VoiceSessionState.READY, VoiceSessionState.RESUMING, VoiceSessionState.RECONNECTING, VoiceSessionState.ENDING, VoiceSessionState.ERROR),
            VoiceSessionState.THINKING to setOf(VoiceSessionState.SPEAKING, VoiceSessionState.LISTENING, VoiceSessionState.INTERRUPTING, VoiceSessionState.READY, VoiceSessionState.RESUMING, VoiceSessionState.RECONNECTING, VoiceSessionState.ENDING, VoiceSessionState.ERROR),
            VoiceSessionState.SPEAKING to setOf(VoiceSessionState.LISTENING, VoiceSessionState.INTERRUPTING, VoiceSessionState.THINKING, VoiceSessionState.READY, VoiceSessionState.RESUMING, VoiceSessionState.RECONNECTING, VoiceSessionState.ENDING, VoiceSessionState.ERROR),
            VoiceSessionState.INTERRUPTING to setOf(VoiceSessionState.LISTENING, VoiceSessionState.THINKING, VoiceSessionState.SPEAKING, VoiceSessionState.READY, VoiceSessionState.RESUMING, VoiceSessionState.RECONNECTING, VoiceSessionState.ENDING, VoiceSessionState.ERROR),
            VoiceSessionState.RESUMING to setOf(VoiceSessionState.READY, VoiceSessionState.LISTENING, VoiceSessionState.RECONNECTING, VoiceSessionState.ENDING, VoiceSessionState.ERROR),
            VoiceSessionState.RECONNECTING to setOf(VoiceSessionState.CONNECTING, VoiceSessionState.RESUMING, VoiceSessionState.READY, VoiceSessionState.LISTENING, VoiceSessionState.ENDING, VoiceSessionState.ERROR),
            VoiceSessionState.ENDING to setOf(VoiceSessionState.IDLE, VoiceSessionState.ERROR),
            VoiceSessionState.ERROR to setOf(VoiceSessionState.IDLE, VoiceSessionState.PREPARING, VoiceSessionState.CONNECTING, VoiceSessionState.ENDING),
        )

        fun isActive(state: VoiceSessionState): Boolean = state in ACTIVE_STATES
    }
}

/** Process-wide read-only diagnostics mirror updated only by the active voice coordinator/service. */
object VoiceDiagnosticsRegistry {
    private val _snapshot = MutableStateFlow(VoiceSessionSnapshot())
    val snapshot: StateFlow<VoiceSessionSnapshot> = _snapshot.asStateFlow()

    fun publish(snapshot: VoiceSessionSnapshot) {
        _snapshot.value = snapshot
    }

    fun updateForegroundService(active: Boolean) {
        _snapshot.value = _snapshot.value.copy(foregroundServiceActive = active)
    }
}

/**
 * Merges streaming transcript chunks without duplicating exact replays or
 * overlapping suffix/prefix word boundaries.
 */
internal fun mergeTranscriptChunk(existing: String, incoming: String): String {
    if (incoming.isEmpty()) return existing
    if (existing.isEmpty()) return incoming
    if (incoming == existing || existing.endsWith(incoming)) return existing
    if (incoming.startsWith(existing)) return incoming
    val maxOverlap = minOf(existing.length, incoming.length, 160)
    for (len in maxOverlap downTo 4) {
        if (existing.regionMatches(existing.length - len, incoming, 0, len)) {
            return existing + incoming.substring(len)
        }
    }
    return existing + incoming
}
