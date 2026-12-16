package ai.opencode.feature.voice.phonecontrol

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** All permissions Full Phone Control uses, split into runtime & special system toggles. */
enum class PhonePermissionRequirement(
    val isSpecialSystemSetting: Boolean,
    val runtimePermissions: List<String> = emptyList(),
) {
    Microphone(isSpecialSystemSetting = false, runtimePermissions = listOf(Manifest.permission.RECORD_AUDIO)),
    Accessibility(isSpecialSystemSetting = true),
    Notifications(isSpecialSystemSetting = true),
    PostNotifications(isSpecialSystemSetting = false, runtimePermissions = listOf(Manifest.permission.POST_NOTIFICATIONS)),
    PhoneCalls(
        isSpecialSystemSetting = false,
        runtimePermissions = listOf(
            Manifest.permission.CALL_PHONE,
            Manifest.permission.ANSWER_PHONE_CALLS,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG,
        ),
    ),
    Sms(
        isSpecialSystemSetting = false,
        runtimePermissions = listOf(
            Manifest.permission.SEND_SMS,
            Manifest.permission.READ_SMS,
        ),
    ),
    Contacts(
        isSpecialSystemSetting = false,
        runtimePermissions = listOf(
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.WRITE_CONTACTS,
        ),
    ),
    Bluetooth(isSpecialSystemSetting = false, runtimePermissions = listOf(Manifest.permission.BLUETOOTH_CONNECT)),
    CameraTorch(isSpecialSystemSetting = false, runtimePermissions = listOf(Manifest.permission.CAMERA)),
    SystemSettings(isSpecialSystemSetting = true),
    DoNotDisturb(isSpecialSystemSetting = true),
    Overlay(isSpecialSystemSetting = true),
    ;

    fun isGranted(context: Context): Boolean = when (this) {
        Accessibility -> RedcodeAccessibilityService.isEnabledInSystem(context)
        Notifications -> RedcodeNotificationListenerService.isEnabledInSystem(context)
        SystemSettings -> runCatching { Settings.System.canWrite(context) }.getOrDefault(false)
        DoNotDisturb -> runCatching {
            context.getSystemService(NotificationManager::class.java)?.isNotificationPolicyAccessGranted == true
        }.getOrDefault(false)
        Overlay -> runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
        else -> runtimePermissions.all { perm ->
            context.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
        }
    }
}

data class PhoneControlPermissionSummary(
    val statuses: Map<PhonePermissionRequirement, Boolean> = emptyMap(),
) {
    fun isGranted(requirement: PhonePermissionRequirement): Boolean = statuses[requirement] == true
    val grantedCount: Int get() = statuses.values.count { it }
    val totalCount: Int get() = PhonePermissionRequirement.entries.size
    val allRuntimePermissions: List<String>
        get() = PhonePermissionRequirement.entries
            .filter { !it.isSpecialSystemSetting }
            .flatMap { it.runtimePermissions }
            .distinct()
}

/**
 * Activity bridge for requesting multiple runtime permissions from Compose or Voice tool calls,
 * plus safe navigation to Android's special permission screens (Accessibility, Notification Listener,
 * Write Settings, DND Policy, Overlay).
 */
class PhoneControlPermissionBridge {
    private val lock = Any()
    private var requester: (suspend (List<String>) -> Map<String, Boolean>)? = null

    fun register(requester: suspend (List<String>) -> Map<String, Boolean>): () -> Unit {
        synchronized(lock) { this.requester = requester }
        return { synchronized(lock) { if (this.requester === requester) this.requester = null } }
    }

    suspend fun requestPermissions(permissions: List<String>): Map<String, Boolean> {
        val context = runCatching { dependency(AppContext) }.getOrNull()
        val missing = if (context != null) {
            permissions.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        } else {
            permissions
        }
        if (missing.isEmpty()) return permissions.associateWith { true }
        val active = synchronized(lock) { requester } ?: return missing.associateWith { false }
        return withContext(Dispatchers.Main) {
            runCatching { active(missing) }.getOrElse { missing.associateWith { false } }
        }
    }

    suspend fun ensureRequirement(requirement: PhonePermissionRequirement): Boolean {
        val context = runCatching { dependency(AppContext) }.getOrNull() ?: return false
        if (requirement.isGranted(context)) return true
        if (requirement.isSpecialSystemSetting) {
            openSpecialSetting(requirement)
            return false
        }
        val results = requestPermissions(requirement.runtimePermissions)
        return requirement.isGranted(context) || results.values.all { it }
    }

    suspend fun requestAllRuntimePermissions(): PhoneControlPermissionSummary {
        val context = runCatching { dependency(AppContext) }.getOrNull() ?: return PhoneControlPermissionSummary()
        val allRuntime = PhonePermissionRequirement.entries
            .filter { !it.isSpecialSystemSetting }
            .flatMap { it.runtimePermissions }
            .distinct()
        requestPermissions(allRuntime)
        return readSummary(context)
    }

    fun readSummary(context: Context = dependency(AppContext)): PhoneControlPermissionSummary =
        PhoneControlPermissionSummary(
            statuses = PhonePermissionRequirement.entries.associateWith { req ->
                runCatching { req.isGranted(context) }.getOrDefault(false)
            },
        )

    fun openSpecialSetting(requirement: PhonePermissionRequirement) {
        val context = runCatching { dependency(AppContext) }.getOrNull() ?: return
        val pkgUri: Uri = "package:${context.packageName}".toUri()
        val primary: Intent = when (requirement) {
            PhonePermissionRequirement.Accessibility -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            PhonePermissionRequirement.Notifications -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            PhonePermissionRequirement.SystemSettings -> Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, pkgUri)
            PhonePermissionRequirement.DoNotDisturb -> Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            PhonePermissionRequirement.Overlay -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkgUri)
            else -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
        }
        val launched = launchSafely(context, primary)
        if (!launched) {
            launchSafely(context, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri))
        }
    }

    private fun launchSafely(context: Context, intent: Intent): Boolean = try {
        val resolved = intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (requirementCompExtraAvailable(intent)) {
            resolved.putExtra(
                ":settings:fragment_args_key",
                ComponentName(context, RedcodeAccessibilityService::class.java).flattenToString(),
            )
        }
        context.startActivity(resolved)
        true
    } catch (error: Exception) {
        AppLog.voice.notice("Couldn’t open permission screen (${error.javaClass.simpleName})")
        false
    }

    private fun requirementCompExtraAvailable(intent: Intent): Boolean =
        intent.action == Settings.ACTION_ACCESSIBILITY_SETTINGS

    companion object Key : DependencyKey<PhoneControlPermissionBridge> {
        override val liveValue: PhoneControlPermissionBridge by lazy { PhoneControlPermissionBridge() }
        override val testValue: PhoneControlPermissionBridge get() = PhoneControlPermissionBridge()
    }
}
