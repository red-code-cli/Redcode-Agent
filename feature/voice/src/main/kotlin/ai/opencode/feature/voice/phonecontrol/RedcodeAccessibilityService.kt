package ai.opencode.feature.voice.phonecontrol

import ai.opencode.core.log.AppLog
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

data class UiChange(
    val revision: Long,
    val packageName: String,
    val eventType: Int,
    val timestamp: Long,
)

@Serializable
data class ScreenNodeInfo(
    val index: Int,
    val text: String = "",
    val contentDescription: String = "",
    val hint: String = "",
    val viewId: String = "",
    val className: String = "",
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val checked: Boolean? = null,
    val focused: Boolean = false,
    val bounds: List<Int> = emptyList(),
    val centerX: Int = 0,
    val centerY: Int = 0,
)

@Serializable
data class ScreenObservation(
    val connected: Boolean,
    val packageName: String = "",
    val windowTitle: String = "",
    val nodes: List<ScreenNodeInfo> = emptyList(),
    val popupDetected: Boolean = false,
    val popupHints: List<String> = emptyList(),
    val error: String? = null,
)

/**
 * Full Phone Control Accessibility engine.
 * Reads all interactive screen trees, finds controls semantically, dispatches taps/swipes/drags/
 * pinch-zoom gestures, performs typing/editing/selection/paste, executes system global actions,
 * captures screenshots for Gemini Live vision, and dismisses intrusive popups & ads.
 */
class RedcodeAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        synchronized(instanceLock) { activeInstance = WeakReference(this) }
        _isConnected.value = true
        AppLog.voice.notice("Redcode Accessibility Service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isNotEmpty()) lastObservedPackage = pkg

        // Auto-extract OTP codes from incoming notification banners for instant fill
        if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            val raw = event.text.joinToString(" ").trim()
            if (raw.contains("otp", ignoreCase = true) ||
                raw.contains("code", ignoreCase = true) ||
                raw.contains("verification", ignoreCase = true) ||
                raw.contains("pin", ignoreCase = true)
            ) {
                val otpMatch = Regex("\\b(\\d{4,8})\\b").find(raw)
                if (otpMatch != null) {
                    latestExtractedOtp = otpMatch.groupValues[1]
                    latestOtpTimestamp = System.currentTimeMillis()
                }
            }
        }

        val rev = uiRevisionCounter.incrementAndGet()
        _uiChanges.value = UiChange(
            revision = rev,
            packageName = pkg.ifEmpty { lastObservedPackage },
            eventType = event.eventType,
            timestamp = System.currentTimeMillis(),
        )
    }

    override fun onInterrupt() {
        AppLog.voice.notice("Redcode Accessibility Service interrupted")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        clearInstance()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearInstance()
        super.onDestroy()
    }

    private fun clearInstance() {
        synchronized(instanceLock) {
            if (activeInstance?.get() === this) activeInstance = null
        }
        _isConnected.value = false
    }

    suspend fun observeScreenSettled(
        maxNodes: Int = 140,
        emptyWindowWaitMs: Long = 650L,
    ): ScreenObservation {
        val first = observeScreen(maxNodes)
        if (first.connected && first.nodes.isNotEmpty()) return first
        val prevRev = uiRevisionCounter.get()
        awaitUiTransition(prevRev, maxWaitMs = emptyWindowWaitMs.coerceIn(150L, 2_000L))
        return observeScreen(maxNodes)
    }

    fun observeScreen(maxNodes: Int = 140): ScreenObservation {
        val collected = collectAllWindowNodes(maxNodes)
        val root = currentRootNode()
        if (root == null && collected.isEmpty()) {
            return ScreenObservation(
                connected = true,
                packageName = lastObservedPackage,
                error = "No active window content available yet.",
            )
        }
        val packageName = root?.packageName?.toString()?.ifEmpty { lastObservedPackage } ?: lastObservedPackage
        val windowTitle = runCatching {
            windows.firstOrNull { it.isActive }?.title?.toString()
        }.getOrNull().orEmpty()
        val popupTerms = listOf(
            "skip ad", "skip ads", "skip", "no thanks", "no, thanks", "not now", "maybe later",
            "dismiss", "close ad", "close", "got it", "later", "remind me later",
        )
        val popupHints = collected.mapNotNull { (info, _) ->
            val label = listOf(info.text, info.contentDescription).firstOrNull { it.isNotBlank() }?.trim() ?: return@mapNotNull null
            val lower = label.lowercase()
            if (info.clickable && popupTerms.any { lower == it || lower.startsWith("$it ") }) label else null
        }.distinct()

        return ScreenObservation(
            connected = collected.isNotEmpty() || root != null,
            packageName = packageName,
            windowTitle = windowTitle,
            nodes = collected.map { it.first },
            popupDetected = popupHints.isNotEmpty(),
            popupHints = popupHints,
        )
    }

    fun screenSignature(obs: ScreenObservation = observeScreen(maxNodes = 60)): String {
        val sample = obs.nodes.take(25).joinToString("|") {
            "${it.text}:${it.contentDescription}:${it.checked}:${it.centerX},${it.centerY}"
        }
        return "${obs.packageName}#${obs.windowTitle}#${obs.nodes.size}#${sample.hashCode()}"
    }

    suspend fun waitForElement(query: String, timeoutMs: Long = 3_000L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(250L, 10_000L)
        while (true) {
            if (locateNode(query = query) != null) return true
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0L) return false
            val currentRev = uiRevisionCounter.get()
            withTimeoutOrNull(min(remaining, 280L)) {
                _uiChanges.first { it.revision > currentRev }
            }
        }
    }

    /**
     * Event-driven transition wait: returns immediately as soon as an Accessibility event
     * advances [uiRevisionCounter] beyond [afterRevision] (with a short settle margin),
     * instead of blindly sleeping 400-1800ms.
     */
    suspend fun awaitUiTransition(afterRevision: Long, maxWaitMs: Long = 260L): Boolean {
        val clamped = maxWaitMs.coerceIn(40L, 3_000L)
        if (uiRevisionCounter.get() > afterRevision) {
            delay(45L)
            return true
        }
        val changed = withTimeoutOrNull(clamped) {
            _uiChanges.first { it.revision > afterRevision }
        } != null
        if (changed) delay(45L)
        return changed
    }

    suspend fun awaitPackageForeground(
        expectedPackages: Collection<String>,
        timeoutMs: Long = 1_800L,
    ): Boolean {
        val targets = expectedPackages.map { it.lowercase() }.toSet()
        if (targets.isEmpty()) return false
        val currentPkg = (currentRootNode()?.packageName?.toString() ?: lastObservedPackage).lowercase()
        if (currentPkg in targets) return true
        val matched = withTimeoutOrNull(timeoutMs.coerceIn(200L, 6_000L)) {
            _uiChanges.first { it.packageName.lowercase() in targets }
        } != null
        if (matched) delay(80L)
        return matched
    }

    suspend fun recognizeOcrOnScreen(): List<OcrTextBox> {
        val bitmap = captureRawScreenBitmap() ?: return emptyList()
        return try {
            JarvisScreenOcr.recognize(bitmap)
        } finally {
            runCatching { bitmap.recycle() }
        }
    }

    /**
     * Single-capture helper so vision JPEG + ML Kit OCR never pay two takeScreenshot round-trips.
     */
    suspend fun captureScreenVisionAndOcr(
        needVision: Boolean,
        needOcr: Boolean,
        maxWidth: Int = 720,
        quality: Int = 62,
    ): Pair<ByteArray?, List<OcrTextBox>> {
        if (!needVision && !needOcr) return null to emptyList()
        val bitmap = captureRawScreenBitmap() ?: return null to emptyList()
        return try {
            val ocr = if (needOcr) JarvisScreenOcr.recognize(bitmap) else emptyList()
            val jpeg = if (needVision) encodeScaledJpeg(bitmap, maxWidth, quality, recycleSource = false) else null
            jpeg to ocr
        } finally {
            runCatching { bitmap.recycle() }
        }
    }

    fun verifyTyping(targetQuery: String?, expectedText: String): Boolean {
        val target = findEditableNode(targetQuery) ?: findFocusedNode() ?: return false
        val current = target.text?.toString().orEmpty()
        val cleanExpected = expectedText.trim()
        if (cleanExpected.isEmpty()) return current.isEmpty()
        return current.contains(cleanExpected, ignoreCase = true) ||
            (cleanExpected.length > 6 && current.contains(cleanExpected.take(6), ignoreCase = true))
    }

    private fun isVoiceOrMicNode(node: AccessibilityNodeInfo): Boolean {
        val id = node.viewIdResourceName?.lowercase().orEmpty()
        val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
        val text = node.text?.toString()?.lowercase().orEmpty()
        if (id.contains("voice_note") || id.contains("mic") || id.contains("record_btn")) return true
        if ((desc.contains("voice message") || desc.contains("mic") || desc.contains("audio") || desc.contains("record")) &&
            !desc.contains("send")
        ) {
            return true
        }
        if ((text.contains("voice") || text.contains("mic") || text.contains("record")) && !text.contains("send")) {
            return true
        }
        return false
    }

    suspend fun clickWhatsAppSendFast(expectedText: String? = null): Boolean {
        val root = currentRootNode() ?: return false
        if (!expectedText.isNullOrBlank()) {
            val entryNodes = root.findAccessibilityNodeInfosByViewId("com.whatsapp:id/entry")
                .ifEmpty { root.findAccessibilityNodeInfosByViewId("com.whatsapp.w4b:id/entry") }
            val entry = entryNodes.firstOrNull()
            if (entry != null && entry.text?.toString()?.contains(expectedText.take(12), ignoreCase = true) != true) {
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, expectedText)
                }
                entry.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                delay(70L)
            }
        }
        val refreshed = currentRootNode() ?: root
        val sendIds = listOf("com.whatsapp:id/send", "com.whatsapp.w4b:id/send")
        for (id in sendIds) {
            val candidates = refreshed.findAccessibilityNodeInfosByViewId(id)
            for (node in candidates) {
                if (isVoiceOrMicNode(node)) continue
                val clickable = findClickableAncestor(node) ?: node
                if (clickable.isClickable && !isVoiceOrMicNode(clickable)) {
                    if (clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                }
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.height() > 0 && dispatchTap(rect.exactCenterX(), rect.exactCenterY())) {
                    return true
                }
            }
        }
        val collected = collectAllWindowNodes(120)
        val descSend = collected.firstOrNull { (info, node) ->
            val desc = info.contentDescription.lowercase()
            (desc == "send" || desc == "bhejo") && !isVoiceOrMicNode(node)
        }?.second
        if (descSend != null) {
            val clickable = findClickableAncestor(descSend) ?: descSend
            if (clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        }
        // Fallback: IME enter/send action on entry field (never hits Mic button)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val entry = refreshed.findAccessibilityNodeInfosByViewId("com.whatsapp:id/entry").firstOrNull()
                ?: findEditableNode(null)
            if (entry != null && entry.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
                return true
            }
        }
        return false
    }

    suspend fun tapWhatsAppCallFast(isVideo: Boolean): Boolean {
        val root = currentRootNode() ?: return false
        val primaryIds = if (isVideo) {
            listOf("com.whatsapp:id/video_call", "com.whatsapp.w4b:id/video_call")
        } else {
            listOf("com.whatsapp:id/voice_call", "com.whatsapp.w4b:id/voice_call")
        }
        var tapped = false
        for (id in primaryIds) {
            val nodes = root.findAccessibilityNodeInfosByViewId(id)
            val node = nodes.firstOrNull() ?: continue
            val clickable = findClickableAncestor(node) ?: node
            if (clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                tapped = true
                break
            }
        }
        if (!tapped) {
            val query = if (isVideo) "Video call" else "Voice call"
            tapped = tap(query = query, autoScroll = false, ocrFallback = false)
        }
        if (!tapped) return false
        delay(220L)
        // Confirm WhatsApp "Start call?" dialog if shown
        val confirmRoot = currentRootNode()
        val confirmBtn = confirmRoot?.findAccessibilityNodeInfosByViewId("android:id/button1")?.firstOrNull()
            ?: locateNode(query = "Call", exactFirst = true)
        if (confirmBtn != null) {
            val clickable = findClickableAncestor(confirmBtn) ?: confirmBtn
            if (clickable.isClickable) clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        return true
    }

    suspend fun tap(
        query: String? = null,
        viewId: String? = null,
        index: Int? = null,
        x: Float? = null,
        y: Float? = null,
        autoScroll: Boolean = true,
        ocrFallback: Boolean = true,
    ): Boolean {
        if (x != null && y != null) return dispatchTap(x, y)
        var node = locateNode(query = query, viewId = viewId, index = index)
        if (node == null && !query.isNullOrBlank() && autoScroll) {
            repeat(2) {
                if (scroll(direction = "down", maxScrolls = 1)) {
                    delay(280)
                    node = locateNode(query = query, viewId = viewId)
                    if (node != null) return@repeat
                }
            }
        }
        val target = node
        if (target != null) {
            val clickableTarget = findClickableAncestor(target)
            if (clickableTarget != null && clickableTarget.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            val rect = Rect()
            target.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) {
                return dispatchTap(rect.exactCenterX(), rect.exactCenterY())
            }
        }
        if (!query.isNullOrBlank() && ocrFallback) {
            val ocrBoxes = recognizeOcrOnScreen()
            val match = JarvisScreenOcr.findBestTarget(ocrBoxes, query)
            if (match != null && match.centerX > 0 && match.centerY > 0) {
                return dispatchTap(match.centerX.toFloat(), match.centerY.toFloat())
            }
        }
        return false
    }

    suspend fun doubleTap(query: String? = null, x: Float? = null, y: Float? = null): Boolean {
        val (tx, ty) = resolvePoint(query = query, x = x, y = y) ?: return false
        if (!dispatchTap(tx, ty)) return false
        delay(95)
        return dispatchTap(tx, ty)
    }

    suspend fun longPress(query: String? = null, viewId: String? = null, x: Float? = null, y: Float? = null, durationMs: Long = 750L): Boolean {
        if (x == null || y == null) {
            val node = locateNode(query = query, viewId = viewId)
            if (node != null) {
                val target = findClickableAncestor(node) ?: node
                if (target.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) return true
            }
        }
        val (tx, ty) = resolvePoint(query = query, viewId = viewId, x = x, y = y) ?: return false
        return dispatchStroke(tx, ty, tx, ty, durationMs.coerceIn(550L, 2500L))
    }

    suspend fun swipe(direction: String, distanceFraction: Float = 0.65f, durationMs: Long = 380L): Boolean {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()
        val cx = w * 0.5f
        val cy = h * 0.5f
        val dx = w * 0.4f * distanceFraction.coerceIn(0.15f, 1.0f)
        val dy = h * 0.42f * distanceFraction.coerceIn(0.15f, 1.0f)
        return when (direction.lowercase()) {
            "up" -> dispatchStroke(cx, cy + dy * 0.5f, cx, cy - dy * 0.5f, durationMs)
            "down" -> dispatchStroke(cx, cy - dy * 0.5f, cx, cy + dy * 0.5f, durationMs)
            "left" -> dispatchStroke(cx + dx * 0.5f, cy, cx - dx * 0.5f, cy, durationMs)
            "right" -> dispatchStroke(cx - dx * 0.5f, cy, cx + dx * 0.5f, cy, durationMs)
            else -> false
        }
    }

    suspend fun scroll(direction: String = "down", toText: String? = null, maxScrolls: Int = 6): Boolean {
        val lowerDir = direction.lowercase()
        repeat(if (toText.isNullOrBlank()) 1 else maxScrolls) {
            if (!toText.isNullOrBlank() && locateNode(query = toText) != null) return true
            val scrollable = findScrollableNode()
            val scrolledNode = if (scrollable != null) {
                val action = when (lowerDir) {
                    "up", "backward", "left" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    else -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                }
                scrollable.performAction(action)
            } else false
            if (!scrolledNode) {
                val swipeDir = when (lowerDir) {
                    "down", "forward" -> "up"
                    "up", "backward" -> "down"
                    "right" -> "left"
                    "left" -> "right"
                    else -> "up"
                }
                if (!swipe(swipeDir, distanceFraction = 0.72f, durationMs = 420L)) return false
            }
            delay(450)
            if (!toText.isNullOrBlank() && locateNode(query = toText) != null) return true
        }
        return toText.isNullOrBlank()
    }

    suspend fun drag(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Long = 650L): Boolean =
        dispatchStroke(startX, startY, endX, endY, durationMs.coerceIn(200L, 2500L))

    suspend fun pinchZoom(zoomIn: Boolean, centerX: Float? = null, centerY: Float? = null): Boolean {
        val dm = resources.displayMetrics
        val cx = centerX ?: (dm.widthPixels * 0.5f)
        val cy = centerY ?: (dm.heightPixels * 0.5f)
        val inner = min(dm.widthPixels, dm.heightPixels) * 0.08f
        val outer = min(dm.widthPixels, dm.heightPixels) * 0.32f
        val pts = if (zoomIn) {
            floatArrayOf(cx - inner, cy - inner, cx - outer, cy - outer, cx + inner, cy + inner, cx + outer, cy + outer)
        } else {
            floatArrayOf(cx - outer, cy - outer, cx - inner, cy - inner, cx + outer, cy + outer, cx + inner, cy + inner)
        }
        val path1 = Path().apply { moveTo(pts[0], pts[1]); lineTo(pts[2], pts[3]) }
        val path2 = Path().apply { moveTo(pts[4], pts[5]); lineTo(pts[6], pts[7]) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path1, 0L, 420L))
            .addStroke(GestureDescription.StrokeDescription(path2, 0L, 420L))
            .build()
        return dispatchGestureAwait(gesture)
    }

    suspend fun typeText(
        text: String,
        targetQuery: String? = null,
        clearFirst: Boolean = true,
        submit: Boolean = false,
    ): Boolean {
        val target = findEditableNode(targetQuery)
        if (target != null) {
            val prevRev = currentUiRevision()
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val updatedInitial = findEditableNode(targetQuery) ?: target
            val textToSet = if (clearFirst || updatedInitial.text.isNullOrEmpty()) text else "${updatedInitial.text}$text"
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, textToSet)
            }
            var ok = updatedInitial.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            var activeNode = updatedInitial
            if (!ok) {
                val rect = Rect()
                target.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.height() > 0) {
                    dispatchTap(rect.exactCenterX(), rect.exactCenterY())
                    awaitUiTransition(prevRev, maxWaitMs = 130L)
                }
                activeNode = findEditableNode(targetQuery) ?: target
                ok = activeNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }
            if (!ok) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                if (cm != null) {
                    if (clearFirst && !activeNode.text.isNullOrEmpty()) {
                        val sel = Bundle().apply {
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, activeNode.text.length)
                        }
                        activeNode.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
                    }
                    withContext(Dispatchers.Main) {
                        cm.setPrimaryClip(ClipData.newPlainText("redcode-input", text))
                    }
                    ok = activeNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                }
            }
            if (ok && submit) {
                awaitUiTransition(prevRev, maxWaitMs = 120L)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    activeNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                }
            }
            return ok
        }
        return false
    }

    suspend fun editField(action: String, text: String? = null): Boolean {
        val target = findEditableNode(null) ?: findFocusedNode() ?: return false
        return when (action.lowercase()) {
            "select_all" -> {
                val len = target.text?.length ?: return false
                target.performAction(
                    AccessibilityNodeInfo.ACTION_SET_SELECTION,
                    Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, len)
                    },
                )
            }
            "copy" -> target.performAction(AccessibilityNodeInfo.ACTION_COPY)
            "cut" -> target.performAction(AccessibilityNodeInfo.ACTION_CUT)
            "paste" -> {
                if (!text.isNullOrEmpty()) {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    withContext(Dispatchers.Main) {
                        cm?.setPrimaryClip(ClipData.newPlainText("redcode-paste", text))
                    }
                }
                target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            }
            "clear" -> target.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "") },
            )
            "replace" -> typeText(text.orEmpty(), clearFirst = true, submit = false)
            else -> false
        }
    }

    fun performSystemAction(action: String): Boolean = when (action.lowercase()) {
        "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
        "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
        "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        "split_screen" -> performGlobalAction(GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)
        "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        "quick_settings" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
        "power_menu" -> performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
        "lock_screen" -> performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        "screenshot" -> performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
        else -> false
    }

    suspend fun dismissPopupsAndAds(): List<String> {
        val dismissed = mutableListOf<String>()
        val candidates = listOf(
            "Skip Ad", "Skip Ads", "Skip", "No thanks", "No, thanks", "Not now", "Maybe later",
            "Close ad", "Close", "Dismiss", "Got it", "Remind me later", "Continue",
        )
        for (term in candidates) {
            val node = locateNode(query = term, exactFirst = true) ?: continue
            val clickable = findClickableAncestor(node) ?: continue
            val label = listOf(node.text?.toString(), node.contentDescription?.toString())
                .firstOrNull { !it.isNullOrBlank() }?.trim() ?: term
            if (clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                dismissed += label
                delay(300)
                break
            }
        }
        if (dismissed.isEmpty()) {
            val ocrBoxes = recognizeOcrOnScreen()
            for (term in listOf("Skip Ad", "Skip Ads", "No thanks", "Not now", "Dismiss")) {
                val match = JarvisScreenOcr.findBestTarget(ocrBoxes, term) ?: continue
                if (dispatchTap(match.centerX.toFloat(), match.centerY.toFloat())) {
                    dismissed += match.text
                    delay(300)
                    break
                }
            }
        }
        return dismissed
    }

    private suspend fun captureRawScreenBitmap(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val deferred = CompletableDeferred<Bitmap?>()
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val bitmap = runCatching {
                            val hw = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                            hw?.copy(Bitmap.Config.ARGB_8888, false).also { hw?.recycle() }
                        }.getOrNull()
                        runCatching { screenshot.hardwareBuffer.close() }
                        deferred.complete(bitmap)
                    }

                    override fun onFailure(errorCode: Int) {
                        deferred.complete(null)
                    }
                },
            )
        } catch (_: Exception) {
            deferred.complete(null)
        }
        return withTimeoutOrNull(2_500L) { deferred.await() }
    }

    suspend fun captureScreenJpeg(maxWidth: Int = 720, quality: Int = 62): ByteArray? {
        val bitmap = captureRawScreenBitmap() ?: return null
        return encodeScaledJpeg(bitmap, maxWidth, quality, recycleSource = true)
    }

    private suspend fun encodeScaledJpeg(
        bitmap: Bitmap,
        maxWidth: Int,
        quality: Int,
        recycleSource: Boolean,
    ): ByteArray? = withContext(Dispatchers.Default) {
        var scaled: Bitmap? = null
        try {
            scaled = if (bitmap.width > maxWidth) {
                val ratio = maxWidth.toFloat() / bitmap.width.toFloat()
                val h = max(1, (bitmap.height * ratio).toInt())
                Bitmap.createScaledBitmap(bitmap, maxWidth, h, true)
            } else {
                bitmap
            }
            ByteArrayOutputStream().use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(30, 90), out)
                out.toByteArray()
            }
        } catch (_: Exception) {
            null
        } finally {
            if (scaled != null && scaled !== bitmap) {
                runCatching { scaled.recycle() }
            }
            if (recycleSource) {
                runCatching { bitmap.recycle() }
            }
        }
    }

    fun launchIntentSafely(intent: Intent): Boolean = try {
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: Exception) {
        false
    }

    private fun currentRootNode(): AccessibilityNodeInfo? =
        rootInActiveWindow ?: runCatching {
            windows.firstOrNull { it.isActive }?.root ?: windows.firstOrNull()?.root
        }.getOrNull()

    private fun collectAllWindowNodes(limit: Int): List<Pair<ScreenNodeInfo, AccessibilityNodeInfo>> {
        val collected = mutableListOf<Pair<ScreenNodeInfo, AccessibilityNodeInfo>>()
        val visitedRoots = linkedSetOf<AccessibilityNodeInfo>()
        val activeRoot = currentRootNode()
        if (activeRoot != null && visitedRoots.add(activeRoot)) {
            collectNodes(activeRoot, collected, limit)
        }
        val allWindows = runCatching { windows.orEmpty() }.getOrDefault(emptyList())
        for (window in allWindows.sortedByDescending { it.isActive }) {
            if (collected.size >= limit) break
            val winRoot = runCatching { window.root }.getOrNull() ?: continue
            if (visitedRoots.add(winRoot)) {
                collectNodes(winRoot, collected, limit)
            }
        }
        return collected
    }

    private fun collectNodes(
        node: AccessibilityNodeInfo?,
        out: MutableList<Pair<ScreenNodeInfo, AccessibilityNodeInfo>>,
        limit: Int,
    ) {
        if (node == null || out.size >= limit) return
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) node.hintText?.toString()?.trim().orEmpty() else ""
        val viewId = node.viewIdResourceName?.substringAfterLast("/")?.trim().orEmpty()
        val interesting = text.isNotEmpty() || desc.isNotEmpty() || hint.isNotEmpty() ||
            node.isClickable || node.isEditable || node.isScrollable
        if (interesting && rect.width() > 0 && rect.height() > 0) {
            out += ScreenNodeInfo(
                index = out.size,
                text = text.take(120),
                contentDescription = desc.take(120),
                hint = hint.take(80),
                viewId = viewId.take(80),
                className = node.className?.toString()?.substringAfterLast(".")?.take(40).orEmpty(),
                clickable = node.isClickable,
                editable = node.isEditable,
                scrollable = node.isScrollable,
                checked = if (node.isCheckable) node.isChecked else null,
                focused = node.isFocused,
                bounds = listOf(rect.left, rect.top, rect.right, rect.bottom),
                centerX = rect.centerX(),
                centerY = rect.centerY(),
            ) to node
        }
        for (i in 0 until node.childCount) {
            if (out.size >= limit) break
            collectNodes(node.getChild(i), out, limit)
        }
    }

    private fun locateNode(
        query: String? = null,
        viewId: String? = null,
        index: Int? = null,
        exactFirst: Boolean = false,
    ): AccessibilityNodeInfo? {
        val collected = collectAllWindowNodes(200)
        if (collected.isEmpty()) return null
        if (index != null) return collected.firstOrNull { it.first.index == index }?.second
        if (!viewId.isNullOrBlank()) {
            collected.firstOrNull {
                it.first.viewId.equals(viewId, ignoreCase = true) ||
                    it.second.viewIdResourceName.orEmpty().endsWith(viewId, ignoreCase = true)
            }?.second?.let { return it }
        }
        val needle = query?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        // 1. Exact text/desc/hint match (clickable prioritized)
        val exactMatches = collected.filter { (info, _) ->
            info.text.lowercase() == needle ||
                info.contentDescription.lowercase() == needle ||
                info.hint.lowercase() == needle
        }
        if (exactMatches.isNotEmpty()) {
            return exactMatches.firstOrNull { it.first.clickable }?.second ?: exactMatches.first().second
        }
        if (exactFirst) return null
        // 2. Partial contains match (clickable or editable prioritized)
        val partialMatches = collected.filter { (info, _) ->
            info.text.lowercase().contains(needle) ||
                info.contentDescription.lowercase().contains(needle) ||
                info.hint.lowercase().contains(needle) ||
                info.viewId.lowercase().contains(needle)
        }
        return partialMatches.firstOrNull { it.first.clickable || it.first.editable }?.second
            ?: partialMatches.firstOrNull()?.second
    }

    private fun findEditableNode(query: String?): AccessibilityNodeInfo? {
        val collected = collectAllWindowNodes(180)
        if (collected.isEmpty()) return null
        val editables = collected.filter { it.first.editable }
        if (!query.isNullOrBlank()) {
            val needle = query.trim().lowercase()
            editables.firstOrNull { (info, _) ->
                info.text.lowercase().contains(needle) ||
                    info.hint.lowercase().contains(needle) ||
                    info.contentDescription.lowercase().contains(needle) ||
                    info.viewId.lowercase().contains(needle)
            }?.second?.let { return it }
        }
        return editables.firstOrNull { it.first.focused }?.second ?: editables.firstOrNull()?.second
    }

    private fun findFocusedNode(): AccessibilityNodeInfo? =
        currentRootNode()?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

    private fun findScrollableNode(): AccessibilityNodeInfo? {
        val collected = collectAllWindowNodes(140)
        return collected.firstOrNull { it.first.scrollable }?.second
    }

    private fun findClickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = node
        repeat(6) {
            val candidate = cur ?: return null
            if (candidate.isClickable) return candidate
            cur = candidate.parent
        }
        return node
    }

    private suspend fun resolvePoint(
        query: String? = null,
        viewId: String? = null,
        x: Float? = null,
        y: Float? = null,
    ): Pair<Float, Float>? {
        if (x != null && y != null) return x to y
        val node = locateNode(query = query, viewId = viewId) ?: return null
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() <= 0 || rect.height() <= 0) return null
        return rect.exactCenterX() to rect.exactCenterY()
    }

    private suspend fun dispatchTap(x: Float, y: Float): Boolean = dispatchStroke(x, y, x, y, 55L)

    private suspend fun dispatchStroke(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        val safeX1 = max(1f, x1)
        val safeY1 = max(1f, y1)
        val safeX2 = max(1f, x2)
        val safeY2 = max(1f, y2)
        val path = Path().apply {
            moveTo(safeX1, safeY1)
            if (safeX1 != safeX2 || safeY1 != safeY2) lineTo(safeX2, safeY2)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs.coerceAtLeast(30L)))
            .build()
        return dispatchGestureAwait(gesture)
    }

    private suspend fun dispatchGestureAwait(gesture: GestureDescription): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        val accepted = try {
            dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        deferred.complete(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        deferred.complete(false)
                    }
                },
                null,
            )
        } catch (_: Exception) {
            false
        }
        if (!accepted) return false
        return withTimeoutOrNull(3_500L) { deferred.await() } ?: false
    }

    companion object {
        private val instanceLock = Any()
        @Volatile
        private var activeInstance: WeakReference<RedcodeAccessibilityService>? = null
        @Volatile
        private var lastObservedPackage: String = ""
        @Volatile
        private var latestExtractedOtp: String? = null
        @Volatile
        private var latestOtpTimestamp: Long = 0L

        private val uiRevisionCounter = AtomicLong(0L)
        private val _uiChanges = MutableStateFlow(UiChange(0L, "", 0, 0L))
        val uiChanges: StateFlow<UiChange> = _uiChanges.asStateFlow()

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        fun currentUiRevision(): Long = uiRevisionCounter.get()

        fun getRecentOtp(maxAgeMs: Long = 120_000L): String? {
            val otp = latestExtractedOtp ?: return null
            if (System.currentTimeMillis() - latestOtpTimestamp > maxAgeMs) return null
            return otp
        }

        fun instance(): RedcodeAccessibilityService? = synchronized(instanceLock) { activeInstance?.get() }

        fun isEnabledInSystem(context: Context): Boolean {
            if (instance() != null) return true
            val expected = ComponentName(context, RedcodeAccessibilityService::class.java)
            val enabled = runCatching {
                Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            }.getOrNull().orEmpty()
            return enabled.split(':').any {
                ComponentName.unflattenFromString(it.trim()) == expected
            }
        }
    }
}
