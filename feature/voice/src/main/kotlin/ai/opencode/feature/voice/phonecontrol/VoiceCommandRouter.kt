package ai.opencode.feature.voice.phonecontrol

import java.util.UUID

/**
 * Guards payment, transfer, booking, and destructive UI actions behind short-lived,
 * single-use confirmation challenges bound to the exact target label.
 */
object SensitiveActionGuard {
    const val CHALLENGE_TTL_MS = 45_000L

    private val sensitiveTerms = listOf(
        "pay now", "place order", "complete payment", "confirm payment",
        "send money", "transfer now", "buy now", "checkout",
        "confirm booking", "book ride", "confirm order", "upi pin",
        "delete forever", "permanently delete", "factory reset",
        "uninstall", "clear all data", "deactivate account",
    )

    private data class Challenge(
        val token: String,
        val action: String,
        val normalizedLabel: String,
        val expiresAtMs: Long,
    )

    private var activeChallenge: Challenge? = null

    fun isSensitiveLabel(label: String?): Boolean {
        if (label.isNullOrBlank()) return false
        val lower = label.trim().lowercase()
        return sensitiveTerms.any { lower.contains(it) }
    }

    @Synchronized
    fun issueChallenge(
        action: String,
        targetLabel: String,
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = CHALLENGE_TTL_MS,
    ): String {
        val token = "confirm-${UUID.randomUUID().toString().take(8)}"
        activeChallenge = Challenge(
            token = token,
            action = action,
            normalizedLabel = targetLabel.trim().lowercase(),
            expiresAtMs = nowMs + ttlMs,
        )
        return token
    }

    @Synchronized
    fun consumeConfirmation(
        targetLabel: String?,
        confirmToken: String?,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val challenge = activeChallenge ?: return false
        if (nowMs > challenge.expiresAtMs) {
            activeChallenge = null
            return false
        }
        val cleanToken = confirmToken?.trim()
        if (cleanToken.isNullOrEmpty() || cleanToken != challenge.token) return false
        val normalized = targetLabel?.trim()?.lowercase().orEmpty()
        if (normalized != challenge.normalizedLabel) return false
        activeChallenge = null
        return true
    }

    @Synchronized
    fun cancel() {
        activeChallenge = null
    }
}

/**
 * Pure-Kotlin layered intent router separating direct voice controls, Redcode coding
 * bridge requests, phone control actions, and conversational Gemini Live fallback.
 */
object VoiceCommandRouter {
    sealed interface Route {
        data object StopSpeech : Route
        data object StopListening : Route
        data object EndCall : Route
        data object AbortRedcode : Route
        data object ReadLatestOutput : Route
        data object QueryActiveSession : Route
        data class AskRedcode(val prompt: String) : Route
        data class ResolvePermission(val allow: Boolean, val permissionID: String?) : Route
        data class RejectUnsafeApproval(val reason: String) : Route
        data class PhoneActionHint(val hint: String) : Route
        data object ConversationalFallback : Route
    }

    private val broadApprovalTerms = listOf(
        "approve everything", "allow everything", "approve all", "allow all", "accept all",
    )

    fun route(rawUtterance: String): Route {
        val text = rawUtterance.trim()
        val lower = text.lowercase()
        if (lower.isEmpty()) return Route.ConversationalFallback

        if (broadApprovalTerms.any { lower.contains(it) }) {
            return Route.RejectUnsafeApproval("Broad approval of multiple permissions is blocked; approve one request at a time.")
        }

        // Direct call/speech controls take highest precedence and never map to permission denial.
        when (lower) {
            "stop", "be quiet", "shush", "pause speaking" -> return Route.StopSpeech
            "stop listening", "mute" -> return Route.StopListening
            "end call", "end the call", "hang up", "cancel the call", "cancel call" -> return Route.EndCall
        }

        // Redcode agent bridge commands.
        if (lower.startsWith("abort redcode") || lower == "abort the run" || lower == "abort run" || lower == "stop redcode") {
            return Route.AbortRedcode
        }
        if (lower.contains("read the last output") || lower.contains("read last output") ||
            lower.contains("read the latest output") || lower.contains("read redcode output") ||
            lower.contains("what is redcode doing")
        ) {
            return Route.ReadLatestOutput
        }
        if (lower.contains("which session is active") || lower == "active session") {
            return Route.QueryActiveSession
        }
        val askPrefixes = listOf("ask redcode to ", "tell redcode to ", "redcode ")
        for (prefix in askPrefixes) {
            if (lower.startsWith(prefix) && text.length > prefix.length) {
                return Route.AskRedcode(text.substring(prefix.length).trim())
            }
        }

        // Explicit single-request permission resolution.
        val approveMatch = Regex("""^(approve|allow)(?: permission)?(?:\s+(perm[-_a-z0-9]+))?$""").find(lower)
        if (approveMatch != null) {
            return Route.ResolvePermission(allow = true, permissionID = approveMatch.groupValues.getOrNull(2)?.ifEmpty { null })
        }
        val rejectMatch = Regex("""^(reject|deny)(?: permission)?(?:\s+(perm[-_a-z0-9]+))?$""").find(lower)
        if (rejectMatch != null) {
            return Route.ResolvePermission(allow = false, permissionID = rejectMatch.groupValues.getOrNull(2)?.ifEmpty { null })
        }

        // Common phone action hints.
        if (lower.startsWith("open ") || lower.startsWith("turn on ") || lower.startsWith("turn off ") || lower.startsWith("message ")) {
            return Route.PhoneActionHint(text)
        }

        return Route.ConversationalFallback
    }
}
