package ai.opencode.feature.voice.phonecontrol

import ai.opencode.feature.voice.RealtimeJSONs
import ai.opencode.feature.voice.VoiceWireJson
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement

/**
 * Manages the multi-step Agent Loop telemetry and execution cycle:
 * Goal -> Plan -> Screen Observe -> Single Action -> Result Verify -> Next/Retry/Ask -> Complete.
 */
class PhoneControlAgentLoop(
    private val visionPush: suspend (ByteArray) -> Unit = {},
) {
    fun beginPlan(goal: String, steps: List<String>, currentStepIndex: Int = 1): JsonObject {
        val cleanSteps = steps.filter { it.isNotBlank() }
        val stepText = cleanSteps.getOrNull((currentStepIndex - 1).coerceAtLeast(0)) ?: goal
        PhoneAgentLoopStateStore.update {
            PhoneAgentLoopSnapshot(
                isActive = true,
                goal = goal,
                currentStepIndex = currentStepIndex.coerceAtLeast(1),
                totalSteps = cleanSteps.size.coerceAtLeast(1),
                currentStepDescription = stepText,
                lastActionResult = "Plan initialized",
                status = "planning",
                pendingQuestion = null,
            )
        }
        return RealtimeJSONs.obj(
            "status" to RealtimeJSONs.string("plan_started"),
            "goal" to RealtimeJSONs.string(goal),
            "total_steps" to RealtimeJSONs.number(cleanSteps.size.coerceAtLeast(1)),
            "current_step" to RealtimeJSONs.number(currentStepIndex.coerceAtLeast(1)),
            "step_description" to RealtimeJSONs.string(stepText),
        ) as JsonObject
    }

    suspend fun observeAndVerify(
        stepIndex: Int? = null,
        stepDescription: String? = null,
        dismissPopups: Boolean = true,
        includeVisionScreenshot: Boolean = true,
        settleDelayMs: Long = 60L,
    ): JsonObject {
        val a11y = RedcodeAccessibilityService.instance()
            ?: return RealtimeJSONs.obj(
                "status" to RealtimeJSONs.string("accessibility_disabled"),
                "message" to RealtimeJSONs.string("Redcode Accessibility Service is off. Ask user or open Accessibility Settings."),
            ) as JsonObject
        if (settleDelayMs > 0) delay(settleDelayMs.coerceAtMost(2_500L))
        val prevRev = RedcodeAccessibilityService.currentUiRevision()
        val dismissed = if (dismissPopups) a11y.dismissPopupsAndAds() else emptyList()
        if (dismissed.isNotEmpty()) a11y.awaitUiTransition(prevRev, maxWaitMs = 240L)

        val observation = a11y.observeScreenSettled(maxNodes = 120)
        var visionSent = false
        if (includeVisionScreenshot) {
            val jpeg = a11y.captureScreenJpeg(maxWidth = 640, quality = 58)
            if (jpeg != null && jpeg.isNotEmpty()) {
                runCatching { visionPush(jpeg) }
                visionSent = true
            }
        }
        PhoneAgentLoopStateStore.update { prev ->
            prev.copy(
                isActive = true,
                currentStepIndex = stepIndex ?: prev.currentStepIndex,
                currentStepDescription = stepDescription ?: prev.currentStepDescription,
                lastActionResult = if (dismissed.isNotEmpty()) "Dismissed popup: ${dismissed.joinToString()}" else "Screen observed (${observation.packageName})",
                status = "executing",
                pendingQuestion = null,
            )
        }
        return RealtimeJSONs.obj(
            "status" to RealtimeJSONs.string("observed"),
            "package" to RealtimeJSONs.string(observation.packageName),
            "window" to RealtimeJSONs.string(observation.windowTitle),
            "dismissed_popups" to RealtimeJSONs.array(dismissed.map(RealtimeJSONs::string)),
            "popup_detected" to RealtimeJSONs.bool(observation.popupDetected),
            "popup_hints" to RealtimeJSONs.array(observation.popupHints.map(RealtimeJSONs::string)),
            "vision_frame_sent" to RealtimeJSONs.bool(visionSent),
            "elements_count" to RealtimeJSONs.number(observation.nodes.size),
            "elements" to VoiceWireJson.encodeToJsonElement(observation.nodes),
        ) as JsonObject
    }

    fun askUserForMissingInfo(question: String): JsonObject {
        PhoneAgentLoopStateStore.update { prev ->
            prev.copy(
                isActive = true,
                status = "waiting_for_user",
                pendingQuestion = question,
            )
        }
        return RealtimeJSONs.obj(
            "status" to RealtimeJSONs.string("awaiting_user_input"),
            "question" to RealtimeJSONs.string(question),
        ) as JsonObject
    }

    fun completeGoal(summary: String, success: Boolean = true): JsonObject {
        PhoneAgentLoopStateStore.update { prev ->
            prev.copy(
                isActive = false,
                status = if (success) "completed" else "failed",
                lastActionResult = summary,
                pendingQuestion = null,
            )
        }
        return RealtimeJSONs.obj(
            "status" to RealtimeJSONs.string(if (success) "completed" else "failed"),
            "summary" to RealtimeJSONs.string(summary),
        ) as JsonObject
    }
}
