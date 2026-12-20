package ai.opencode.feature.voice.phonecontrol

import ai.opencode.core.sharing.shared
import ai.opencode.feature.voice.RealtimeFunctionTool
import ai.opencode.feature.voice.RealtimeJSON
import ai.opencode.feature.voice.RealtimeJSONs

/**
 * Declares all Gemini Live function tools for Full Phone Control, dynamically filtered by the
 * Phone Control toggles in Settings › Voice.
 */
object PhoneControlToolRegistry {

    fun isEnabled(): Boolean = runCatching { shared(PhoneControlSharedKeys.phoneControlEnabled).value }.getOrDefault(true)

    fun activeTools(): List<RealtimeFunctionTool> {
        if (!isEnabled()) return emptyList()
        val a11yOn = runCatching { shared(PhoneControlSharedKeys.accessibilityControlEnabled).value }.getOrDefault(true)
        val callsOn = runCatching { shared(PhoneControlSharedKeys.callsMessagesEnabled).value }.getOrDefault(true)
        val notifOn = runCatching { shared(PhoneControlSharedKeys.notificationsEnabled).value }.getOrDefault(true)
        val settingsOn = runCatching { shared(PhoneControlSharedKeys.systemSettingsEnabled).value }.getOrDefault(true)
        val appsOn = runCatching { shared(PhoneControlSharedKeys.appAutomationEnabled).value }.getOrDefault(true)

        return buildList {
            if (a11yOn) {
                add(screenReadTool)
                add(tapTool)
                add(gestureTool)
                add(textActionTool)
                add(systemNavTool)
                add(agentLoopTool)
            }
            if (callsOn) {
                add(callTool)
                add(smsTool)
                add(contactsTool)
                add(messagingAppTool)
            }
            if (notifOn) {
                add(notificationsTool)
            }
            if (settingsOn) {
                add(settingTool)
            }
            if (appsOn) {
                add(playMediaTool)
                add(appOrderTool)
            }
            add(deviceStatusTool)
            add(utilitiesTool)
            add(redcodeAgentTool)
            add(permissionsTool)
        }
    }

    val toolNames: Set<String> by lazy {
        setOf(
            "phone_screen_read",
            "phone_tap",
            "phone_gesture",
            "phone_text_action",
            "phone_system_nav",
            "phone_call",
            "phone_sms",
            "phone_contacts",
            "phone_messaging_app",
            "phone_notifications",
            "phone_setting",
            "phone_play_media",
            "phone_app_order_or_launch",
            "phone_agent_loop",
            "phone_device_status",
            "phone_utilities",
            "redcode_agent",
            "phone_permissions",
        )
    }

    private fun objSchema(
        properties: Map<String, RealtimeJSON>,
        required: List<String> = emptyList(),
    ): RealtimeJSON = RealtimeJSONs.obj(
        "type" to RealtimeJSONs.string("object"),
        "additionalProperties" to RealtimeJSONs.bool(false),
        "properties" to RealtimeJSONs.obj(properties),
        "required" to RealtimeJSONs.array(required.map(RealtimeJSONs::string)),
    )

    private fun str(desc: String, enumValues: List<String>? = null): RealtimeJSON =
        if (enumValues == null) {
            RealtimeJSONs.obj("type" to RealtimeJSONs.string("string"), "description" to RealtimeJSONs.string(desc))
        } else {
            RealtimeJSONs.obj(
                "type" to RealtimeJSONs.string("string"),
                "description" to RealtimeJSONs.string(desc),
                "enum" to RealtimeJSONs.array(enumValues.map(RealtimeJSONs::string)),
            )
        }

    private fun bool(desc: String) =
        RealtimeJSONs.obj("type" to RealtimeJSONs.string("boolean"), "description" to RealtimeJSONs.string(desc))

    private fun int(desc: String) =
        RealtimeJSONs.obj("type" to RealtimeJSONs.string("integer"), "description" to RealtimeJSONs.string(desc))

    private fun num(desc: String) =
        RealtimeJSONs.obj("type" to RealtimeJSONs.string("number"), "description" to RealtimeJSONs.string(desc))

    private val screenReadTool = RealtimeFunctionTool(
        name = "phone_screen_read",
        description = "Read the active Android screen's UI hierarchy across active windows (visible text, buttons, inputs, coordinates, popup hints), stream a compressed screen frame to Gemini vision, and extract on-device ML Kit OCR text boxes when needed.",
        parameters = objSchema(
            mapOf(
                "maxNodes" to int("Maximum UI elements to inspect (default 120)."),
                "captureVision" to bool("Also capture and stream a compressed screen frame to Gemini vision."),
                "ocr" to bool("Force ML Kit OCR scan across screen bitmap (auto-enabled when Accessibility nodes are sparse)."),
            ),
        ),
    )

    private val tapTool = RealtimeFunctionTool(
        name = "phone_tap",
        description = "Tap, double-tap, or long-press any UI element by label/text, viewId, index from phone_screen_read, or exact x/y coordinates, with automatic scroll-to-find and ML Kit OCR coordinate fallback.",
        parameters = objSchema(
            mapOf(
                "query" to str("Button text, label, or contentDescription to find and tap."),
                "viewId" to str("Resource view ID suffix if known."),
                "index" to int("Element index returned by phone_screen_read."),
                "x" to num("Optional X coordinate in pixels."),
                "y" to num("Optional Y coordinate in pixels."),
                "pressType" to str("Press gesture kind.", listOf("tap", "double_tap", "long_press")),
                "autoScroll" to bool("Automatically scroll down if element is below the visible viewport (default true)."),
                "ocrFallback" to bool("Fallback to on-device ML Kit OCR text coordinates if Accessibility node omits label (default true)."),
                "confirmToken" to str("Single-use token returned by confirmation_required after explicit user approval of a sensitive action."),
            ),
        ),
    )

    private val gestureTool = RealtimeFunctionTool(
        name = "phone_gesture",
        description = "Perform swipe, scroll (optionally scrolling until target text appears), drag, or pinch zoom in/out.",
        parameters = objSchema(
            mapOf(
                "kind" to str("Gesture kind.", listOf("swipe", "scroll", "drag", "pinch_in", "pinch_out")),
                "direction" to str("Direction for swipe/scroll.", listOf("down", "up", "left", "right")),
                "toText" to str("Optional text to scroll until visible."),
                "startX" to num("Drag start X pixel."),
                "startY" to num("Drag start Y pixel."),
                "endX" to num("Drag end X pixel."),
                "endY" to num("Drag end Y pixel."),
            ),
            required = listOf("kind"),
        ),
    )

    private val textActionTool = RealtimeFunctionTool(
        name = "phone_text_action",
        description = "Type text into an editable field, edit, select all, copy, cut, paste, clear, replace, or submit search/keyboard.",
        parameters = objSchema(
            mapOf(
                "action" to str("Text operation.", listOf("type", "select_all", "copy", "cut", "paste", "clear", "replace")),
                "text" to str("Text to type, paste, or replace."),
                "targetQuery" to str("Optional hint/label of the target input box."),
                "clearFirst" to bool("Clear existing text before typing (default true)."),
                "submit" to bool("Trigger IME Enter/Search submit after typing."),
            ),
            required = listOf("action"),
        ),
    )

    private val systemNavTool = RealtimeFunctionTool(
        name = "phone_system_nav",
        description = "Perform global Android navigation or system actions: back, home, recents, split_screen, notifications, quick_settings, power_menu, lock_screen, screenshot, or dismiss_popups.",
        parameters = objSchema(
            mapOf(
                "action" to str(
                    "System navigation or popup action.",
                    listOf("back", "home", "recents", "split_screen", "notifications", "quick_settings", "power_menu", "lock_screen", "screenshot", "dismiss_popups"),
                ),
            ),
            required = listOf("action"),
        ),
    )

    private val callTool = RealtimeFunctionTool(
        name = "phone_call",
        description = "Place outgoing phone calls (resolving contact names automatically), answer or hang up calls, toggle speakerphone or microphone mute, and read call logs.",
        parameters = objSchema(
            mapOf(
                "action" to str("Call action.", listOf("make", "answer", "end", "speaker_on", "speaker_off", "mute", "unmute", "call_log")),
                "target" to str("Contact name or phone number when making a call."),
                "filterType" to str("Call log filter.", listOf("all", "missed", "incoming", "outgoing")),
                "limit" to int("Max call log entries (default 15)."),
            ),
            required = listOf("action"),
        ),
    )

    private val smsTool = RealtimeFunctionTool(
        name = "phone_sms",
        description = "Read recent SMS messages (with OTP extraction) or send an SMS to a contact or phone number.",
        parameters = objSchema(
            mapOf(
                "action" to str("SMS action.", listOf("read", "send")),
                "recipient" to str("Contact name, phone number, or sender filter."),
                "message" to str("SMS text when sending."),
                "unreadOnly" to bool("Only return unread SMS messages."),
                "limit" to int("Max SMS messages to return."),
            ),
            required = listOf("action"),
        ),
    )

    private val contactsTool = RealtimeFunctionTool(
        name = "phone_contacts",
        description = "Search, add, update, or delete Android contacts. Always confirm before deleting a contact.",
        parameters = objSchema(
            mapOf(
                "action" to str("Contacts action.", listOf("search", "add", "update", "delete")),
                "name" to str("Contact display name or search query."),
                "phone" to str("Phone number when adding."),
                "email" to str("Optional email when adding."),
                "newName" to str("Updated name."),
                "newPhone" to str("Updated phone number."),
            ),
            required = listOf("action", "name"),
        ),
    )

    private val messagingAppTool = RealtimeFunctionTool(
        name = "phone_messaging_app",
        description = "Open, read, send messages, or place WhatsApp voice/video calls via WhatsApp, Telegram, or Gmail using deep links + Accessibility screen control.",
        parameters = objSchema(
            mapOf(
                "app" to str("Messaging app.", listOf("whatsapp", "telegram", "gmail")),
                "action" to str("Operation.", listOf("open", "read", "send", "whatsapp_voice_call", "whatsapp_video_call")),
                "recipient" to str("Contact name, phone number, @username, or email address."),
                "subject" to str("Email subject for Gmail."),
                "message" to str("Message body text."),
            ),
            required = listOf("app", "action"),
        ),
    )

    private val notificationsTool = RealtimeFunctionTool(
        name = "phone_notifications",
        description = "Read active phone notifications so you can speak them aloud, detect OTPs/important alerts, reply inline, dismiss, or snooze notifications.",
        parameters = objSchema(
            mapOf(
                "action" to str("Notification action.", listOf("list", "otps_and_alerts", "reply", "dismiss", "dismiss_all", "snooze")),
                "target" to str("Notification key, app name, or sender title."),
                "message" to str("Reply message text when replying inline."),
                "snoozeMinutes" to int("Minutes to snooze (default 15)."),
                "limit" to int("Max notifications to read (default 20)."),
                "onlyImportant" to bool("Filter for important alerts / OTPs / messages."),
            ),
            required = listOf("action"),
        ),
    )

    private val settingTool = RealtimeFunctionTool(
        name = "phone_setting",
        description = "Adjust Android phone settings: volume, ringer/vibrate/silent/ringtone, Do Not Disturb, brightness, auto-rotation, screen timeout, torch flashlight, wallpaper, Wi-Fi, Bluetooth, mobile data, hotspot, airplane mode, and location.",
        parameters = objSchema(
            mapOf(
                "setting" to str(
                    "Target device setting.",
                    listOf("volume", "ringer", "vibrate", "silent", "ringtone", "dnd", "brightness", "rotation", "screen_timeout", "torch", "wallpaper", "wifi", "bluetooth", "mobile_data", "hotspot", "airplane_mode", "location"),
                ),
                "action" to str("Action e.g. on, off, toggle, up, down, auto, vibrate, silent, normal, mute, max."),
                "value" to int("Numeric percentage (0-100) for volume/brightness, or seconds for screen_timeout."),
                "stream" to str("Volume stream: music, ring, alarm, notification, call."),
            ),
            required = listOf("setting"),
        ),
    )

    private val playMediaTool = RealtimeFunctionTool(
        name = "phone_play_media",
        description = "Play a song/video directly on YouTube, YouTube Music, or Spotify (bypassing search friction), skip ads, or control active media playback (play, pause, next, previous, stop, now_playing).",
        parameters = objSchema(
            mapOf(
                "action" to str("Media action.", listOf("play_song", "play", "pause", "next", "previous", "stop", "skip_ad", "status")),
                "query" to str("Song, artist, or video name when action is play_song."),
                "app" to str("Preferred media app.", listOf("youtube", "youtube_music", "spotify")),
            ),
            required = listOf("action"),
        ),
    )

    private val appOrderTool = RealtimeFunctionTool(
        name = "phone_app_order_or_launch",
        description = "Launch any app OR autonomously complete flows inside Zomato, Swiggy, Blinkit, Zepto, Amazon, Flipkart, Uber, Ola, or Rapido via Accessibility (search item, compare prices across apps, add to cart, book cab flow, track live order), verifying each screen transition automatically. Pause only if a payment/checkout confirmation gate requires user approval.",
        parameters = objSchema(
            mapOf(
                "app" to str("App name (e.g. Zomato, Swiggy, Blinkit, Zepto, Amazon, Flipkart, Uber, Ola, Rapido, or any installed app name/package)."),
                "task" to str("Task to perform.", listOf("launch", "search", "compare_prices", "add_to_cart", "track_order", "book_cab")),
                "query" to str("Dish, grocery item, product, or query to search."),
                "destination" to str("Cab destination when booking Uber/Ola/Rapido."),
                "itemHint" to str("Specific item label to pick before adding to cart."),
            ),
            required = listOf("app"),
        ),
    )

    private val agentLoopTool = RealtimeFunctionTool(
        name = "phone_agent_loop",
        description = "Drive multi-step autonomous phone tasks end-to-end without stopping between steps using Goal -> Plan -> Screen Observe -> Action -> Self-Verify Outcome -> Recover/Retry or Next Step -> Complete.",
        parameters = objSchema(
            mapOf(
                "phase" to str("Loop phase.", listOf("begin_plan", "observe_and_verify", "ask_user", "complete")),
                "goal" to str("Overall user goal."),
                "steps" to RealtimeJSONs.obj(
                    "type" to RealtimeJSONs.string("array"),
                    "items" to RealtimeJSONs.obj("type" to RealtimeJSONs.string("string")),
                    "description" to RealtimeJSONs.string("Ordered short steps for the plan."),
                ),
                "stepIndex" to int("Current 1-based step index."),
                "stepDescription" to str("Current step description."),
                "question" to str("Clarifying question if required info (address, OTP, payment confirm) is missing."),
                "summary" to str("Final outcome summary when complete."),
                "success" to bool("Whether goal succeeded when phase is complete."),
                "dismissPopups" to bool("Dismiss popups/ads automatically during observe_and_verify."),
                "captureVision" to bool("Send compressed screen image into Gemini Live vision."),
            ),
            required = listOf("phase"),
        ),
    )

    private val deviceStatusTool = RealtimeFunctionTool(
        name = "phone_device_status",
        description = "Read live phone telemetry in one call: battery %, charging state, Wi-Fi/Cellular/internet status, Bluetooth, GPS location, DND, ringer, music volume, brightness, auto-rotation, foreground app, media playback state, latest notification OTP, and clipboard preview.",
        parameters = objSchema(emptyMap()),
    )

    private val utilitiesTool = RealtimeFunctionTool(
        name = "phone_utilities",
        description = "Run built-in J.A.R.V.I.S. Android utilities: silent alarms, countdown timers, calendar events, Google Maps navigation/place lookup, clipboard read/write, WorkManager background reminders, installed app search, and web/URL open.",
        parameters = objSchema(
            mapOf(
                "action" to str(
                    "Utility action.",
                    listOf(
                        "set_alarm", "set_timer", "show_alarms", "show_timers",
                        "add_calendar_event", "navigate", "find_place",
                        "clipboard_get", "clipboard_set", "clipboard_clear",
                        "schedule_reminder", "list_installed_apps", "web_open",
                    ),
                ),
                "hour" to int("24-hour value (0-23) for set_alarm."),
                "minutes" to int("Minute value (0-59) for set_alarm."),
                "seconds" to int("Duration in seconds for set_timer or schedule_reminder."),
                "delayMinutes" to int("Delay in minutes for schedule_reminder."),
                "durationMinutes" to int("Event duration in minutes for add_calendar_event."),
                "title" to str("Alarm/timer/reminder/event title."),
                "text" to str("Text body, clipboard content, or reminder message."),
                "query" to str("App name filter, search query, or URL."),
                "destination" to str("Destination address/place or calendar location."),
                "limit" to int("Max apps returned by list_installed_apps."),
            ),
            required = listOf("action"),
        ),
    )

    val redcodeAgentTool = RealtimeFunctionTool(
        name = "redcode_agent",
        description = "Directly connect to the Redcode Coding Agent server: auto-wake the local server, inspect status, list sessions, send coding/command prompts, read complete assistant outputs & command results (`read_output`), reply to permissions, or abort active runs.",
        parameters = objSchema(
            mapOf(
                "action" to str(
                    "Redcode Agent operation.",
                    listOf("status", "read_output", "read_session", "list_sessions", "send_prompt", "reply_permission", "abort"),
                ),
                "sessionId" to str("Optional Redcode session ID (defaults to active voice target or latest session)."),
                "prompt" to str("Coding, shell command, or workspace task prompt when action is send_prompt."),
                "waitSeconds" to int("Max seconds to wait for output on send_prompt before returning live status (default 15)."),
                "limit" to int("Max transcript items to inspect on read_output (default 30)."),
                "reply" to str("Permission reply when action is reply_permission.", listOf("once", "always", "reject")),
                "permissionId" to str("Exact pending permission ID to reply to (required when multiple permissions are pending)."),
                "message" to str("Optional note when replying to a permission."),
            ),
            required = listOf("action"),
        ),
    )

    private val permissionsTool = RealtimeFunctionTool(
        name = "phone_permissions",
        description = "Check which Android permissions are granted for Phone Control, request runtime permissions, or open a missing system setting (Accessibility, Notifications, DND, Write Settings, Overlay).",
        parameters = objSchema(
            mapOf(
                "action" to str("Permission action.", listOf("check", "request_runtime", "open_setting")),
                "requirement" to str("Requirement name when opening setting (Accessibility, Notifications, SystemSettings, DoNotDisturb, Overlay, PhoneCalls, Sms, Contacts, Bluetooth, CameraTorch)."),
            ),
            required = listOf("action"),
        ),
    )
}
