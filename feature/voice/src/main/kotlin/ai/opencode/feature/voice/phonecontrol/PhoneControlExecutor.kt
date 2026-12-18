package ai.opencode.feature.voice.phonecontrol

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import ai.opencode.core.sharing.shared
import ai.opencode.feature.voice.RealtimeJSON
import ai.opencode.feature.voice.RealtimeJSONs
import ai.opencode.feature.voice.VoiceCallClient
import ai.opencode.feature.voice.VoiceWireJson
import ai.opencode.feature.voice.get
import ai.opencode.feature.voice.stringValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull

/**
 * Executes Gemini Live Phone Control tool calls safely with permission verification,
 * error handling, fallback paths, and live screen-vision streaming.
 */
class PhoneControlExecutor(
    private val callSmsEngine: PhoneControlCallSmsEngine = PhoneControlCallSmsEngine(),
    private val settingsEngine: PhoneControlSystemSettingsEngine = PhoneControlSystemSettingsEngine(),
    private val appsMediaEngine: PhoneControlAppsAndMediaEngine = PhoneControlAppsAndMediaEngine(),
    private val jarvisEngine: JarvisCapabilitiesEngine = JarvisCapabilitiesEngine(),
    private val agentBridge: RedcodeAgentBridge = RedcodeAgentBridge(),
    private val agentLoop: PhoneControlAgentLoop = PhoneControlAgentLoop(
        visionPush = { jpeg -> dependency(VoiceCallClient).sendVideoFrame(jpeg) },
    ),
) {
    suspend fun execute(name: String, args: RealtimeJSON): String {
        if (name != "redcode_agent" && !PhoneControlToolRegistry.isEnabled()) {
            return failure("Full Phone Control is disabled in Voice Settings.")
        }
        AppLog.voice.info { "PhoneControl tool executing: $name" }
        return try {
            val result: JsonObject = when (name) {
                "phone_screen_read" -> handleScreenRead(args)
                "phone_tap" -> PhoneActionSerializer.execute(name) { handleTap(args) }
                "phone_gesture" -> PhoneActionSerializer.execute(name) { handleGesture(args) }
                "phone_text_action" -> PhoneActionSerializer.execute(name) { handleTextAction(args) }
                "phone_system_nav" -> PhoneActionSerializer.execute(name) { handleSystemNav(args) }
                "phone_call" -> handleCall(args)
                "phone_sms" -> handleSms(args)
                "phone_contacts" -> handleContacts(args)
                "phone_messaging_app" -> PhoneActionSerializer.execute(name) { handleMessagingApp(args) }
                "phone_notifications" -> handleNotifications(args)
                "phone_setting" -> handleSetting(args)
                "phone_play_media" -> handlePlayMedia(args)
                "phone_app_order_or_launch" -> PhoneActionSerializer.execute(name) { handleAppOrder(args) }
                "phone_agent_loop" -> handleAgentLoop(args)
                "phone_device_status" -> jarvisEngine.readDeviceStatus()
                "phone_utilities" -> handleUtilities(args)
                "redcode_agent" -> agentBridge.execute(args)
                "phone_permissions" -> handlePermissions(args)
                else -> errorObj("Unknown phone control tool: $name")
            }
            VoiceWireJson.encodeToString(JsonObject.serializer(), result)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppLog.voice.error { "PhoneControl tool $name failed (${error.javaClass.simpleName})" }
            failure(error.message ?: "Phone control action failed safely.")
        }
    }

    private suspend fun requireAccessibility(): RedcodeAccessibilityService? {
        val a11y = RedcodeAccessibilityService.instance()
        if (a11y != null) return a11y
        return null
    }

    private fun accessibilityMissingResponse(): JsonObject = RealtimeJSONs.obj(
        "status" to RealtimeJSONs.string("permission_required"),
        "permission" to RealtimeJSONs.string("Accessibility"),
        "message" to RealtimeJSONs.string("Redcode Phone Control Accessibility Service is not enabled yet. Tell the user to enable it in Settings > Voice > Permissions or use phone_permissions open_setting."),
    ) as JsonObject

    private suspend fun handleScreenRead(args: RealtimeJSON): JsonObject {
        val a11y = requireAccessibility() ?: return accessibilityMissingResponse()
        val maxNodes = args.intArg("maxNodes") ?: 120
        val captureVision = args.boolArg("captureVision")
            ?: runCatching { shared(PhoneControlSharedKeys.liveScreenVisionEnabled).value }.getOrDefault(true)
        val includeOcr = args.boolArg("ocr") ?: false
        val obs = withContext(Dispatchers.Main) { a11y.observeScreen(maxNodes) }
        val needOcr = includeOcr || obs.nodes.size <= 10
        val (jpeg, ocrBoxes) = a11y.captureScreenVisionAndOcr(
            needVision = captureVision,
            needOcr = needOcr,
            maxWidth = 640,
            quality = 60,
        )
        var visionSent = false
        if (jpeg != null && jpeg.isNotEmpty()) {
            runCatching { dependency(VoiceCallClient).sendVideoFrame(jpeg) }
            visionSent = true
        }
        return RealtimeJSONs.obj(
            "status" to RealtimeJSONs.string("ok"),
            "vision_frame_sent" to RealtimeJSONs.bool(visionSent),
            "ocr_boxes" to VoiceWireJson.encodeToJsonElement(ocrBoxes),
            "observation" to VoiceWireJson.encodeToJsonElement(obs),
        ) as JsonObject
    }

    private suspend fun handleTap(args: RealtimeJSON): JsonObject {
        val a11y = requireAccessibility() ?: return accessibilityMissingResponse()
        val query = args.strArg("query")
        val viewId = args.strArg("viewId")
        val index = args.intArg("index")
        val x = args.floatArg("x")
        val y = args.floatArg("y")
        val pressType = args.strArg("pressType")?.lowercase() ?: "tap"

        if (isBlockedDestructiveTap(query)) {
            return RealtimeJSONs.obj(
                "status" to RealtimeJSONs.string("confirmation_required"),
                "message" to RealtimeJSONs.string("Button '$query' looks like a payment/checkout/delete confirmation. Ask the user explicitly before tapping."),
            ) as JsonObject
        }

        val beforeRev = RedcodeAccessibilityService.currentUiRevision()
        val beforeSig = withContext(Dispatchers.Main) { a11y.screenSignature() }
        val ok = when (pressType) {
            "double_tap" -> a11y.doubleTap(query = query, x = x, y = y)
            "long_press" -> a11y.longPress(query = query, viewId = viewId, x = x, y = y)
            else -> a11y.tap(
                query = query,
                viewId = viewId,
                index = index,
                x = x,
                y = y,
                autoScroll = args.boolArg("autoScroll") ?: true,
                ocrFallback = args.boolArg("ocrFallback") ?: true,
            )
        }
        return if (ok) {
            a11y.awaitUiTransition(beforeRev, maxWaitMs = 220L)
            val updated = withContext(Dispatchers.Main) { a11y.observeScreen(maxNodes = 90) }
            val afterSig = a11y.screenSignature(updated)
            RealtimeJSONs.obj(
                "status" to RealtimeJSONs.string("tapped"),
                "pressType" to RealtimeJSONs.string(pressType),
                "screen_changed" to RealtimeJSONs.bool(beforeSig != afterSig),
                "screen" to VoiceWireJson.encodeToJsonElement(updated),
            ) as JsonObject
        } else {
            RealtimeJSONs.obj(
                "status" to RealtimeJSONs.string("not_found"),
                "message" to RealtimeJSONs.string("Could not find element to $pressType. Read screen with ocr=true or scroll first."),
            ) as JsonObject
        }
    }

    private suspend fun handleGesture(args: RealtimeJSON): JsonObject {
        val a11y = requireAccessibility() ?: return accessibilityMissingResponse()
        val kind = args.strArg("kind")?.lowercase() ?: "swipe"
        val direction = args.strArg("direction")?.lowercase() ?: "down"
        val toText = args.strArg("toText")
        val beforeRev = RedcodeAccessibilityService.currentUiRevision()
        val ok = when (kind) {
            "swipe" -> a11y.swipe(direction)
            "scroll" -> a11y.scroll(direction = direction, toText = toText)
            "drag" -> {
                val sx = args.floatArg("startX")
                val sy = args.floatArg("startY")
                val ex = args.floatArg("endX")
                val ey = args.floatArg("endY")
                if (sx != null && sy != null && ex != null && ey != null) {
                    a11y.drag(sx, sy, ex, ey)
                } else {
                    false
                }
            }
            "pinch_in" -> a11y.pinchZoom(zoomIn = false)
            "pinch_out" -> a11y.pinchZoom(zoomIn = true)
            else -> false
        }
        if (ok) a11y.awaitUiTransition(beforeRev, maxWaitMs = 220L)
        val screen = withContext(Dispatchers.Main) { a11y.observeScreen(maxNodes = 80) }
        return RealtimeJSONs.obj(
            "status" to RealtimeJSONs.string(if (ok) "ok" else "failed"),
            "kind" to RealtimeJSONs.string(kind),
            "screen" to VoiceWireJson.encodeToJsonElement(screen),
        ) as JsonObject
    }

    private suspend fun handleTextAction(args: RealtimeJSON): JsonObject {
        val a11y = requireAccessibility() ?: return accessibilityMissingResponse()
        val action = args.strArg("action")?.lowercase() ?: "type"
        val text = args.strArg("text")
        val targetQuery = args.strArg("targetQuery")
        val clearFirst = args.boolArg("clearFirst") ?: true
        val submit = args.boolArg("submit") ?: false
        val ok = if (action == "type") {
            a11y.typeText(text = text.orEmpty(), targetQuery = targetQuery, clearFirst = clearFirst, submit = submit)
        } else {
            a11y.editField(action = action, text = text)
        }
        return RealtimeJSONs.obj(
            "status" to RealtimeJSONs.string(if (ok) "ok" else "failed"),
            "action" to RealtimeJSONs.string(action),
        ) as JsonObject
    }

    private suspend fun handleSystemNav(args: RealtimeJSON): JsonObject {
        val a11y = requireAccessibility() ?: return accessibilityMissingResponse()
        val action = args.strArg("action")?.lowercase() ?: return errorObj("Missing action")
        if (action == "dismiss_popups") {
            val clicked = a11y.dismissPopupsAndAds()
            return RealtimeJSONs.obj(
                "status" to RealtimeJSONs.string(if (clicked.isNotEmpty()) "dismissed" else "none_found"),
                "clicked" to RealtimeJSONs.array(clicked.map(RealtimeJSONs::string)),
            ) as JsonObject
        }
        val ok = a11y.performSystemAction(action)
        return RealtimeJSONs.obj(
            "status" to RealtimeJSONs.string(if (ok) "ok" else "unsupported"),
            "action" to RealtimeJSONs.string(action),
        ) as JsonObject
    }

    private suspend fun handleCall(args: RealtimeJSON): JsonObject {
        val action = args.strArg("action")?.lowercase() ?: return errorObj("Missing action")
        return when (action) {
            "make" -> mapToJson(callSmsEngine.makeCall(args.strArg("target").orEmpty()))
            "answer" -> mapToJson(callSmsEngine.answerCall())
            "end" -> mapToJson(callSmsEngine.endCall())
            "speaker_on" -> mapToJson(callSmsEngine.setCallAudio(speakerOn = true))
            "speaker_off" -> mapToJson(callSmsEngine.setCallAudio(speakerOn = false))
            "mute" -> mapToJson(callSmsEngine.setCallAudio(muteMic = true))
            "unmute" -> mapToJson(callSmsEngine.setCallAudio(muteMic = false))
            "call_log" -> {
                val logs = callSmsEngine.readCallLog(
                    limit = args.intArg("limit") ?: 15,
                    filterType = args.strArg("filterType") ?: "all",
                )
                RealtimeJSONs.obj(
                    "status" to RealtimeJSONs.string("ok"),
                    "count" to RealtimeJSONs.number(logs.size),
                    "entries" to VoiceWireJson.encodeToJsonElement(logs),
                ) as JsonObject
            }
            else -> errorObj("Unknown call action: $action")
        }
    }

    private suspend fun handleSms(args: RealtimeJSON): JsonObject {
        val action = args.strArg("action")?.lowercase() ?: return errorObj("Missing action")
        return when (action) {
            "read" -> {
                val items = callSmsEngine.readSms(
                    limit = args.intArg("limit") ?: 15,
                    unreadOnly = args.boolArg("unreadOnly") ?: false,
                    senderFilter = args.strArg("recipient"),
                )
                RealtimeJSONs.obj(
                    "status" to RealtimeJSONs.string("ok"),
                    "count" to RealtimeJSONs.number(items.size),
                    "messages" to VoiceWireJson.encodeToJsonElement(items),
                ) as JsonObject
            }
            "send" -> mapToJson(callSmsEngine.sendSms(args.strArg("recipient").orEmpty(), args.strArg("message").orEmpty()))
            else -> errorObj("Unknown sms action: $action")
        }
    }

    private suspend fun handleContacts(args: RealtimeJSON): JsonObject {
        val action = args.strArg("action")?.lowercase() ?: return errorObj("Missing action")
        val name = args.strArg("name").orEmpty()
        return when (action) {
            "search" -> {
                val found = callSmsEngine.searchContacts(name)
                RealtimeJSONs.obj(
                    "status" to RealtimeJSONs.string("ok"),
                    "count" to RealtimeJSONs.number(found.size),
                    "contacts" to VoiceWireJson.encodeToJsonElement(found),
                ) as JsonObject
            }
            "add" -> mapToJson(callSmsEngine.addContact(name, args.strArg("phone").orEmpty(), args.strArg("email")))
            "update" -> mapToJson(callSmsEngine.updateContact(name, args.strArg("newName"), args.strArg("newPhone")))
            "delete" -> mapToJson(callSmsEngine.deleteContact(name))
            else -> errorObj("Unknown contacts action: $action")
        }
    }

    private suspend fun handleMessagingApp(args: RealtimeJSON): JsonObject = mapToJson(
        callSmsEngine.openMessagingAppFlow(
            app = args.strArg("app").orEmpty(),
            action = args.strArg("action") ?: "open",
            recipient = args.strArg("recipient"),
            subject = args.strArg("subject"),
            message = args.strArg("message"),
        ),
    )

    private fun handleNotifications(args: RealtimeJSON): JsonObject {
        val listener = RedcodeNotificationListenerService.instance()
            ?: return RealtimeJSONs.obj(
                "status" to RealtimeJSONs.string("permission_required"),
                "permission" to RealtimeJSONs.string("Notifications"),
                "message" to RealtimeJSONs.string("Notification Access is off. Open Notification Settings in Voice Settings to allow."),
            ) as JsonObject
        val action = args.strArg("action")?.lowercase() ?: "list"
        val target = args.strArg("target").orEmpty()
        return when (action) {
            "list", "otps_and_alerts" -> {
                val important = action == "otps_and_alerts" || (args.boolArg("onlyImportant") == true)
                val items = listener.listNotifications(args.intArg("limit") ?: 20, important)
                RealtimeJSONs.obj(
                    "status" to RealtimeJSONs.string("ok"),
                    "count" to RealtimeJSONs.number(items.size),
                    "notifications" to VoiceWireJson.encodeToJsonElement(items),
                ) as JsonObject
            }
            "reply" -> {
                val ok = listener.replyTo(target, args.strArg("message").orEmpty())
                RealtimeJSONs.obj("status" to RealtimeJSONs.string(if (ok) "replied" else "failed")) as JsonObject
            }
            "dismiss" -> RealtimeJSONs.obj("status" to RealtimeJSONs.string(if (listener.dismiss(target)) "dismissed" else "not_found")) as JsonObject
            "dismiss_all" -> RealtimeJSONs.obj("status" to RealtimeJSONs.string(if (listener.dismiss("all")) "dismissed_all" else "failed")) as JsonObject
            "snooze" -> {
                val mins = (args.intArg("snoozeMinutes") ?: 15).toLong()
                RealtimeJSONs.obj("status" to RealtimeJSONs.string(if (listener.snooze(target, mins)) "snoozed" else "failed")) as JsonObject
            }
            else -> errorObj("Unknown notifications action: $action")
        }
    }

    private suspend fun handleSetting(args: RealtimeJSON): JsonObject = mapToJson(
        settingsEngine.controlSetting(
            setting = args.strArg("setting").orEmpty(),
            action = args.strArg("action"),
            value = args.intArg("value"),
            stream = args.strArg("stream"),
        ),
    )

    private suspend fun handlePlayMedia(args: RealtimeJSON): JsonObject =
        appsMediaEngine.playMedia(
            action = args.strArg("action") ?: "play_song",
            query = args.strArg("query"),
            app = args.strArg("app") ?: "youtube",
        )

    private suspend fun handleAppOrder(args: RealtimeJSON): JsonObject =
        appsMediaEngine.handleAppOrOrder(
            appName = args.strArg("app").orEmpty(),
            task = args.strArg("task") ?: "launch",
            query = args.strArg("query"),
            destination = args.strArg("destination"),
            itemHint = args.strArg("itemHint"),
        )

    private suspend fun handleAgentLoop(args: RealtimeJSON): JsonObject {
        val phase = args.strArg("phase")?.lowercase() ?: return errorObj("Missing phase")
        return when (phase) {
            "begin_plan" -> agentLoop.beginPlan(
                goal = args.strArg("goal").orEmpty(),
                steps = args.strListArg("steps"),
                currentStepIndex = args.intArg("stepIndex") ?: 1,
            )
            "observe_and_verify" -> agentLoop.observeAndVerify(
                stepIndex = args.intArg("stepIndex"),
                stepDescription = args.strArg("stepDescription"),
                dismissPopups = args.boolArg("dismissPopups") ?: true,
                includeVisionScreenshot = args.boolArg("captureVision") ?: true,
            )
            "ask_user" -> agentLoop.askUserForMissingInfo(args.strArg("question").orEmpty())
            "complete" -> agentLoop.completeGoal(
                summary = args.strArg("summary").orEmpty(),
                success = args.boolArg("success") ?: true,
            )
            else -> errorObj("Unknown agent loop phase: $phase")
        }
    }

    private suspend fun handleUtilities(args: RealtimeJSON): JsonObject {
        val action = args.strArg("action")?.lowercase() ?: return errorObj("Missing action")
        return when (action) {
            "set_alarm" -> jarvisEngine.setAlarm(
                hour = args.intArg("hour") ?: 7,
                minutes = args.intArg("minutes") ?: 0,
                message = args.strArg("title") ?: args.strArg("text"),
            )
            "set_timer" -> jarvisEngine.setTimer(
                seconds = args.intArg("seconds") ?: ((args.intArg("delayMinutes") ?: 5) * 60),
                message = args.strArg("title") ?: args.strArg("text"),
            )
            "show_alarms" -> jarvisEngine.showAlarmsOrTimers(timers = false)
            "show_timers" -> jarvisEngine.showAlarmsOrTimers(timers = true)
            "add_calendar_event" -> jarvisEngine.addCalendarEvent(
                title = args.strArg("title") ?: args.strArg("query") ?: "Reminder",
                durationMinutes = args.intArg("durationMinutes") ?: 30,
                location = args.strArg("destination"),
                description = args.strArg("text"),
            )
            "navigate", "find_place" -> jarvisEngine.navigateTo(
                destination = args.strArg("destination") ?: args.strArg("query").orEmpty(),
                startTurnByTurn = action == "navigate",
            )
            "clipboard_get", "clipboard_set", "clipboard_clear" -> jarvisEngine.clipboard(
                action = action.removePrefix("clipboard_"),
                text = args.strArg("text"),
            )
            "schedule_reminder" -> {
                val secs = (args.intArg("seconds")?.toLong())
                    ?: ((args.intArg("delayMinutes") ?: 5).toLong() * 60L)
                jarvisEngine.scheduleReminder(
                    title = args.strArg("title") ?: "J.A.R.V.I.S. Reminder",
                    message = args.strArg("text") ?: args.strArg("title").orEmpty(),
                    delaySeconds = secs,
                )
            }
            "list_installed_apps" -> jarvisEngine.listInstalledApps(
                query = args.strArg("query"),
                limit = args.intArg("limit") ?: 35,
            )
            "web_open" -> jarvisEngine.openWebOrSearch(
                urlOrQuery = args.strArg("query") ?: args.strArg("text").orEmpty(),
            )
            else -> errorObj("Unknown utility action: $action")
        }
    }

    private suspend fun handlePermissions(args: RealtimeJSON): JsonObject {
        val bridge = dependency(PhoneControlPermissionBridge)
        val context = dependency(AppContext)
        return when (args.strArg("action")?.lowercase() ?: "check") {
            "request_runtime" -> {
                val summary = bridge.requestAllRuntimePermissions()
                RealtimeJSONs.obj(
                    "status" to RealtimeJSONs.string("requested"),
                    "granted_count" to RealtimeJSONs.number(summary.grantedCount),
                    "total" to RealtimeJSONs.number(summary.totalCount),
                    "permissions" to RealtimeJSONs.obj(summary.statuses.map { it.key.name to RealtimeJSONs.bool(it.value) }.toMap()),
                ) as JsonObject
            }
            "open_setting" -> {
                val reqName = args.strArg("requirement").orEmpty()
                val req = PhonePermissionRequirement.entries.firstOrNull { it.name.equals(reqName, ignoreCase = true) }
                if (req != null) {
                    bridge.ensureRequirement(req)
                    RealtimeJSONs.obj("status" to RealtimeJSONs.string("opened"), "requirement" to RealtimeJSONs.string(req.name)) as JsonObject
                } else {
                    errorObj("Unknown requirement '$reqName'")
                }
            }
            else -> {
                val summary = bridge.readSummary(context)
                RealtimeJSONs.obj(
                    "status" to RealtimeJSONs.string("ok"),
                    "granted_count" to RealtimeJSONs.number(summary.grantedCount),
                    "total" to RealtimeJSONs.number(summary.totalCount),
                    "permissions" to RealtimeJSONs.obj(summary.statuses.map { it.key.name to RealtimeJSONs.bool(it.value) }.toMap()),
                ) as JsonObject
            }
        }
    }

    private fun isBlockedDestructiveTap(query: String?): Boolean {
        val confirm = runCatching { shared(PhoneControlSharedKeys.confirmSensitiveActions).value }.getOrDefault(true)
        if (!confirm || query.isNullOrBlank()) return false
        val lower = query.trim().lowercase()
        val sensitiveWords = listOf("pay now", "place order", "complete payment", "confirm booking", "book ride", "upi pin", "delete forever")
        return sensitiveWords.any { lower.contains(it) }
    }

    private fun mapToJson(map: Map<String, String>): JsonObject =
        RealtimeJSONs.obj(map.mapValues { RealtimeJSONs.string(it.value) }) as JsonObject

    private fun errorObj(message: String): JsonObject =
        RealtimeJSONs.obj("status" to RealtimeJSONs.string("error"), "message" to RealtimeJSONs.string(message)) as JsonObject

    private fun failure(message: String): String =
        VoiceWireJson.encodeToString(JsonObject.serializer(), errorObj(message))

    private fun RealtimeJSON.strArg(key: String): String? = this[key]?.stringValue
    private fun RealtimeJSON.intArg(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
    private fun RealtimeJSON.floatArg(key: String): Float? = (this[key] as? JsonPrimitive)?.doubleOrNull?.toFloat()
    private fun RealtimeJSON.boolArg(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
    private fun RealtimeJSON.strListArg(key: String): List<String> =
        (this[key] as? JsonArray)?.mapNotNull { it.stringValue }.orEmpty()

    companion object Key : DependencyKey<PhoneControlExecutor> {
        override val liveValue: PhoneControlExecutor by lazy { PhoneControlExecutor() }
        override val testValue: PhoneControlExecutor = PhoneControlExecutor()
    }
}
