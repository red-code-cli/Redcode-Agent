package ai.opencode.feature.voice.phonecontrol

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import android.app.Notification
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import java.lang.ref.WeakReference
import java.time.Instant

@Serializable
data class PhoneNotificationItem(
    val key: String,
    val packageName: String,
    val appName: String,
    val title: String,
    val text: String,
    val postedAtIso: String,
    val isOngoing: Boolean,
    val canReply: Boolean,
    val category: String,
    val isImportant: Boolean,
    val detectedOtp: String? = null,
)

/**
 * Full Phone Control notification listener: reads live notifications, identifies OTPs
 * and urgent alerts, sends direct inline replies via [RemoteInput], dismisses, or snoozes.
 */
class RedcodeNotificationListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        synchronized(instanceLock) { activeInstance = WeakReference(this) }
        _isConnected.value = true
        AppLog.voice.notice("Redcode Notification Listener connected")
    }

    override fun onListenerDisconnected() {
        clearInstance()
        super.onListenerDisconnected()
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

    fun listNotifications(limit: Int = 20, onlyImportant: Boolean = false): List<PhoneNotificationItem> {
        val pm = packageManager
        val list = runCatching { activeNotifications?.toList() }.getOrNull().orEmpty()
        return list
            .sortedByDescending { it.postTime }
            .mapNotNull { sbn -> toItem(sbn, pm) }
            .filter { !onlyImportant || it.isImportant || it.detectedOtp != null }
            .take(limit.coerceIn(1, 50))
    }

    fun replyTo(keyOrApp: String, message: String): Boolean {
        val sbn = findNotification(keyOrApp) ?: return false
        val actions = sbn.notification.actions ?: return false
        for (action in actions) {
            val remoteInputs = action.remoteInputs ?: continue
            val primaryInput = remoteInputs.firstOrNull() ?: continue
            val fillIn = Intent()
            val bundle = Bundle().apply {
                putCharSequence(primaryInput.resultKey, message)
            }
            RemoteInput.addResultsToIntent(remoteInputs, fillIn, bundle)
            return runCatching {
                action.actionIntent.send(this, 0, fillIn)
                true
            }.getOrDefault(false)
        }
        return false
    }

    fun dismiss(keyOrApp: String): Boolean {
        if (keyOrApp.equals("all", ignoreCase = true)) {
            return runCatching {
                cancelAllNotifications()
                true
            }.getOrDefault(false)
        }
        val sbn = findNotification(keyOrApp) ?: return false
        return runCatching {
            cancelNotification(sbn.key)
            true
        }.getOrDefault(false)
    }

    fun snooze(keyOrApp: String, minutes: Long = 15L): Boolean {
        val sbn = findNotification(keyOrApp) ?: return false
        val durationMs = (minutes.coerceIn(1L, 480L)) * 60_000L
        return runCatching {
            snoozeNotification(sbn.key, durationMs)
            true
        }.getOrDefault(false)
    }

    private fun findNotification(keyOrApp: String): StatusBarNotification? {
        val active = runCatching { activeNotifications?.toList() }.getOrNull().orEmpty()
        val needle = keyOrApp.trim().lowercase()
        active.firstOrNull { it.key.lowercase() == needle }?.let { return it }
        val pm = packageManager
        return active.sortedByDescending { it.postTime }.firstOrNull { sbn ->
            val appName = resolveAppName(pm, sbn.packageName).lowercase()
            val title = sbn.notification.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.lowercase().orEmpty()
            sbn.packageName.lowercase().contains(needle) || appName.contains(needle) || title.contains(needle)
        }
    }

    private fun toItem(sbn: StatusBarNotification, pm: PackageManager): PhoneNotificationItem? {
        val extras = sbn.notification.extras ?: Bundle.EMPTY
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim().orEmpty()
        if (title.isEmpty() && text.isEmpty()) return null
        val combined = "$title $text"
        val otp = extractOtp(combined)
        val important = otp != null ||
            sbn.notification.category in setOf(
                Notification.CATEGORY_CALL,
                Notification.CATEGORY_ALARM,
                Notification.CATEGORY_MESSAGE,
                Notification.CATEGORY_EMAIL,
                Notification.CATEGORY_EVENT,
                Notification.CATEGORY_ERROR,
            ) ||
            IMPORTANT_KEYWORDS.any { combined.contains(it, ignoreCase = true) }
        val hasReply = sbn.notification.actions?.any { !it.remoteInputs.isNullOrEmpty() } == true
        return PhoneNotificationItem(
            key = sbn.key,
            packageName = sbn.packageName,
            appName = resolveAppName(pm, sbn.packageName),
            title = title,
            text = text.take(400),
            postedAtIso = Instant.ofEpochMilli(sbn.postTime).toString(),
            isOngoing = sbn.isOngoing,
            canReply = hasReply,
            category = sbn.notification.category ?: "",
            isImportant = important,
            detectedOtp = otp,
        )
    }

    private fun resolveAppName(pm: PackageManager, pkg: String): String = runCatching {
        val info = pm.getApplicationInfo(pkg, 0)
        pm.getApplicationLabel(info).toString()
    }.getOrDefault(pkg)

    companion object {
        private val instanceLock = Any()
        @Volatile
        private var activeInstance: WeakReference<RedcodeNotificationListenerService>? = null
        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val OTP_REGEX = Regex("(?i)(?:otp|code|pin|verification|passcode|cvv|one[- ]time)[^0-9]{0,20}(\\d{4,8})|(\\d{4,8})[^\\n]{0,24}(?i)(?:is your|otp|verification|code)")
        private val FALLBACK_CODE_REGEX = Regex("\\b(\\d{4,8})\\b")
        private val IMPORTANT_KEYWORDS = listOf(
            "otp", "verification", "urgent", "debited", "credited", "upi", "bank", "alert",
            "missed call", "delivery", "arriving", "rider", "driver", "order", "meeting", "payment",
        )

        fun instance(): RedcodeNotificationListenerService? = synchronized(instanceLock) { activeInstance?.get() }

        fun isEnabledInSystem(context: Context = dependency(AppContext)): Boolean {
            if (instance() != null) return true
            val expected = ComponentName(context, RedcodeNotificationListenerService::class.java)
            val flat = runCatching {
                Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
            }.getOrNull().orEmpty()
            return flat.split(':').any { ComponentName.unflattenFromString(it.trim()) == expected }
        }

        fun extractOtp(text: String): String? {
            if (text.isBlank()) return null
            OTP_REGEX.find(text)?.let { match ->
                return match.groupValues.drop(1).firstOrNull { it.isNotEmpty() }
            }
            if (listOf("otp", "verify", "verification", "passcode", "login code").any { text.contains(it, ignoreCase = true) }) {
                return FALLBACK_CODE_REGEX.find(text)?.groupValues?.getOrNull(1)
            }
            return null
        }
    }
}
