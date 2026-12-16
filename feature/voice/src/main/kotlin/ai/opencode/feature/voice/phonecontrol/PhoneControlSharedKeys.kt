package ai.opencode.feature.voice.phonecontrol

import ai.opencode.core.sharing.SharedKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Shared preferences and live telemetry for Full Phone Control.
 * Every user-facing capability toggle defaults to ON (`true`) so Gemini Live Voice
 * is ready to assist across the device as soon as permissions are granted.
 */
object PhoneControlSharedKeys {
    val phoneControlEnabled = SharedKey.appStorage("phone-control-enabled", true)
    val accessibilityControlEnabled = SharedKey.appStorage("phone-control-accessibility-enabled", true)
    val callsMessagesEnabled = SharedKey.appStorage("phone-control-calls-messages-enabled", true)
    val notificationsEnabled = SharedKey.appStorage("phone-control-notifications-enabled", true)
    val systemSettingsEnabled = SharedKey.appStorage("phone-control-system-settings-enabled", true)
    val appAutomationEnabled = SharedKey.appStorage("phone-control-app-automation-enabled", true)
    val liveScreenVisionEnabled = SharedKey.appStorage("phone-control-live-screen-vision-enabled", true)
    val confirmSensitiveActions = SharedKey.appStorage("phone-control-confirm-sensitive-actions", true)
}

data class PhoneAgentLoopSnapshot(
    val isActive: Boolean = false,
    val goal: String = "",
    val currentStepIndex: Int = 0,
    val totalSteps: Int = 0,
    val currentStepDescription: String = "",
    val lastActionResult: String = "",
    val status: String = "idle",
    val pendingQuestion: String? = null,
)

object PhoneAgentLoopStateStore {
    private val _snapshot = MutableStateFlow(PhoneAgentLoopSnapshot())
    val snapshot: StateFlow<PhoneAgentLoopSnapshot> = _snapshot.asStateFlow()

    fun update(transform: (PhoneAgentLoopSnapshot) -> PhoneAgentLoopSnapshot) {
        _snapshot.value = transform(_snapshot.value)
    }

    fun reset() {
        _snapshot.value = PhoneAgentLoopSnapshot()
    }
}
