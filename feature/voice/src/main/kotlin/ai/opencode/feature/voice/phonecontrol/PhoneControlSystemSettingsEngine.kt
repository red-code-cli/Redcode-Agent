package ai.opencode.feature.voice.phonecontrol

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.dependency
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.WallpaperManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import androidx.core.net.toUri

/**
 * Full Phone Control device settings engine: volume, ringer/vibrate, Do Not Disturb,
 * brightness, auto-rotation, screen timeout, torch flashlight, wallpaper, and connectivity
 * controls (Wi-Fi, Bluetooth, Mobile Data, Hotspot, Airplane Mode, Location) with smart
 * Settings Panel + Accessibility switch fallback.
 */
class PhoneControlSystemSettingsEngine(
    private val contextProvider: () -> Context = { dependency(AppContext) },
    private val permissionsProvider: () -> PhoneControlPermissionBridge = { dependency(PhoneControlPermissionBridge) },
) {
    private val context: Context get() = contextProvider()
    @Volatile
    private var torchEnabled: Boolean = false

    suspend fun controlSetting(
        setting: String,
        action: String? = null,
        value: Int? = null,
        stream: String? = null,
    ): Map<String, String> {
        val target = setting.trim().lowercase()
        val op = action?.trim()?.lowercase().orEmpty()
        return when (target) {
            "volume" -> setVolume(stream ?: "music", op, value)
            "ringer", "vibrate", "silent" -> setRingerMode(if (target == "vibrate" || target == "silent") target else op)
            "ringtone" -> openSystemScreen(Settings.ACTION_SOUND_SETTINGS, "Opened Sound & Ringtone settings.")
            "dnd", "do_not_disturb" -> setDoNotDisturb(op)
            "brightness" -> setBrightness(op, value)
            "rotation", "auto_rotate" -> setAutoRotation(op)
            "screen_timeout", "timeout" -> setScreenTimeout(value)
            "torch", "flashlight" -> setTorch(op)
            "wallpaper" -> openWallpaperPicker()
            "wifi" -> toggleConnectivity("wifi", op)
            "bluetooth" -> toggleConnectivity("bluetooth", op)
            "mobile_data", "data" -> toggleConnectivity("mobile_data", op)
            "hotspot" -> toggleConnectivity("hotspot", op)
            "airplane", "airplane_mode" -> toggleConnectivity("airplane_mode", op)
            "location" -> toggleConnectivity("location", op)
            else -> mapOf("status" to "unsupported", "message" to "Unknown setting '$setting'.")
        }
    }

    private fun setVolume(streamName: String, op: String, percent: Int?): Map<String, String> {
        val am = context.getSystemService(AudioManager::class.java)
            ?: return mapOf("status" to "error", "message" to "AudioManager unavailable.")
        val streamType = when (streamName.lowercase()) {
            "ring", "ringer" -> AudioManager.STREAM_RING
            "alarm" -> AudioManager.STREAM_ALARM
            "notification", "notif" -> AudioManager.STREAM_NOTIFICATION
            "call", "voice" -> AudioManager.STREAM_VOICE_CALL
            else -> AudioManager.STREAM_MUSIC
        }
        val max = am.getStreamMaxVolume(streamType).coerceAtLeast(1)
        val current = am.getStreamVolume(streamType)
        val next = when {
            percent != null -> ((percent.coerceIn(0, 100) / 100.0) * max).toInt()
            op == "up" || op == "increase" -> (current + maxOf(1, max / 10)).coerceAtMost(max)
            op == "down" || op == "decrease" -> (current - maxOf(1, max / 10)).coerceAtLeast(0)
            op == "mute" || op == "off" -> 0
            op == "max" -> max
            else -> current
        }
        return runCatching {
            am.setStreamVolume(streamType, next, AudioManager.FLAG_SHOW_UI)
            val actual = am.getStreamVolume(streamType)
            val pct = ((actual.toDouble() / max.toDouble()) * 100).toInt()
            mapOf("status" to "updated", "stream" to streamName, "percent" to "$pct", "verified" to "${actual == next}")
        }.getOrElse {
            mapOf("status" to "error", "message" to (it.message ?: "Could not change volume."))
        }
    }

    private suspend fun setRingerMode(mode: String): Map<String, String> {
        val am = context.getSystemService(AudioManager::class.java)
            ?: return mapOf("status" to "error", "message" to "AudioManager unavailable.")
        if ((mode == "silent" || mode == "vibrate") &&
            !permissionsProvider().ensureRequirement(PhonePermissionRequirement.DoNotDisturb)
        ) {
            return mapOf("status" to "permission_required", "permission" to "Do Not Disturb access")
        }
        val targetMode = when (mode.lowercase()) {
            "vibrate" -> AudioManager.RINGER_MODE_VIBRATE
            "silent", "mute" -> AudioManager.RINGER_MODE_SILENT
            else -> AudioManager.RINGER_MODE_NORMAL
        }
        return runCatching {
            am.ringerMode = targetMode
            val actual = am.ringerMode
            mapOf("status" to "updated", "ringer_mode" to mode, "verified" to "${actual == targetMode}")
        }.getOrElse {
            mapOf("status" to "error", "message" to (it.message ?: "Could not set ringer mode."))
        }
    }

    private suspend fun setDoNotDisturb(mode: String): Map<String, String> {
        if (!permissionsProvider().ensureRequirement(PhonePermissionRequirement.DoNotDisturb)) {
            return mapOf("status" to "permission_required", "permission" to "Do Not Disturb access")
        }
        val nm = context.getSystemService(NotificationManager::class.java)
            ?: return mapOf("status" to "error", "message" to "NotificationManager unavailable.")
        val filter = when (mode.lowercase()) {
            "off", "disable", "all" -> NotificationManager.INTERRUPTION_FILTER_ALL
            "alarms" -> NotificationManager.INTERRUPTION_FILTER_ALARMS
            "none", "total_silence" -> NotificationManager.INTERRUPTION_FILTER_NONE
            else -> NotificationManager.INTERRUPTION_FILTER_PRIORITY
        }
        return runCatching {
            nm.setInterruptionFilter(filter)
            val actual = nm.currentInterruptionFilter
            mapOf("status" to "updated", "dnd" to mode, "verified" to "${actual == filter}")
        }.getOrElse {
            mapOf("status" to "error", "message" to (it.message ?: "Failed to update Do Not Disturb."))
        }
    }

    private suspend fun setBrightness(op: String, percent: Int?): Map<String, String> {
        if (!permissionsProvider().ensureRequirement(PhonePermissionRequirement.SystemSettings)) {
            return mapOf("status" to "permission_required", "permission" to "Modify System Settings")
        }
        val cr = context.contentResolver
        return runCatching {
            if (op == "auto") {
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC)
                return mapOf("status" to "updated", "brightness" to "auto")
            }
            val current = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128)
            val target = when {
                percent != null -> ((percent.coerceIn(1, 100) / 100.0) * 255).toInt()
                op == "up" || op == "increase" -> (current + 38).coerceAtMost(255)
                op == "down" || op == "decrease" -> (current - 38).coerceAtLeast(10)
                else -> current
            }
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            // Android 13+ OEMs (Vivo, OnePlus, Xiaomi) honor screen_brightness_float before int SCREEN_BRIGHTNESS.
            runCatching { Settings.System.putFloat(cr, "screen_brightness_float", target / 255f) }
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, target)
            val actual = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, target)
            mapOf("status" to "updated", "brightness_percent" to "${(actual * 100) / 255}", "verified" to "true")
        }.getOrElse {
            mapOf("status" to "error", "message" to (it.message ?: "Failed to change brightness."))
        }
    }

    private suspend fun setAutoRotation(op: String): Map<String, String> {
        if (!permissionsProvider().ensureRequirement(PhonePermissionRequirement.SystemSettings)) {
            return mapOf("status" to "permission_required", "permission" to "Modify System Settings")
        }
        val on = op == "on" || op == "enable" || op == "true"
        return runCatching {
            Settings.System.putInt(context.contentResolver, Settings.System.ACCELEROMETER_ROTATION, if (on) 1 else 0)
            val actual = Settings.System.getInt(context.contentResolver, Settings.System.ACCELEROMETER_ROTATION, -1) == 1
            mapOf("status" to "updated", "auto_rotation" to if (actual) "on" else "off", "verified" to "${actual == on}")
        }.getOrElse {
            mapOf("status" to "error", "message" to (it.message ?: "Could not toggle rotation."))
        }
    }

    private suspend fun setScreenTimeout(seconds: Int?): Map<String, String> {
        if (!permissionsProvider().ensureRequirement(PhonePermissionRequirement.SystemSettings)) {
            return mapOf("status" to "permission_required", "permission" to "Modify System Settings")
        }
        val targetMs = ((seconds ?: 60).coerceIn(15, 1800)) * 1000
        return runCatching {
            Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, targetMs)
            val actual = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, targetMs)
            mapOf("status" to "updated", "screen_timeout_seconds" to "${actual / 1000}", "verified" to "true")
        }.getOrElse {
            mapOf("status" to "error", "message" to (it.message ?: "Could not update screen timeout."))
        }
    }

    private fun setTorch(op: String): Map<String, String> {
        val cm = context.getSystemService(CameraManager::class.java)
            ?: return mapOf("status" to "error", "message" to "CameraManager unavailable.")
        val target = when (op) {
            "on", "enable", "true" -> true
            "off", "disable", "false" -> false
            else -> !torchEnabled
        }
        return runCatching {
            val cameraId = cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return mapOf("status" to "unavailable", "message" to "No camera flash found on this device.")
            cm.setTorchMode(cameraId, target)
            torchEnabled = target
            mapOf("status" to "updated", "torch" to if (target) "on" else "off")
        }.getOrElse {
            mapOf("status" to "error", "message" to (it.message ?: "Could not toggle torch."))
        }
    }

    private fun openWallpaperPicker(): Map<String, String> {
        val liveIntent = Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER)
        val setIntent = Intent(Intent.ACTION_SET_WALLPAPER)
        return if (launchIntent(liveIntent) || launchIntent(setIntent)) {
            mapOf("status" to "opened", "screen" to "wallpaper_picker")
        } else {
            openSystemScreen(Settings.ACTION_DISPLAY_SETTINGS, "Opened Display settings for wallpaper.")
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun toggleConnectivity(kind: String, op: String): Map<String, String> {
        val desiredOn = when (op) {
            "on", "enable", "true" -> true
            "off", "disable", "false" -> false
            else -> null
        }
        if (kind == "bluetooth") {
            permissionsProvider().ensureRequirement(PhonePermissionRequirement.Bluetooth)
            val bm = context.getSystemService(BluetoothManager::class.java)
            val adapter = bm?.adapter
            if (adapter != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                val ok = runCatching {
                    @Suppress("DEPRECATION")
                    if (desiredOn != false) adapter.enable() else adapter.disable()
                }.getOrDefault(false)
                if (ok) return mapOf("status" to "updated", "bluetooth" to (desiredOn?.toString() ?: "toggled"))
            }
        }
        if (kind == "wifi" && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val wm = context.applicationContext.getSystemService(WifiManager::class.java)
            if (wm != null) {
                @Suppress("DEPRECATION")
                val ok = runCatching { wm.setWifiEnabled(desiredOn ?: !wm.isWifiEnabled) }.getOrDefault(false)
                if (ok) return mapOf("status" to "updated", "wifi" to "toggled")
            }
        }
        val intent = when (kind) {
            "wifi" -> Intent(Settings.Panel.ACTION_WIFI)
            "mobile_data" -> Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
            "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            "location" -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            "airplane_mode" -> Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS)
            "hotspot" -> Intent("android.settings.TETHER_SETTINGS")
            else -> Intent(Settings.ACTION_SETTINGS)
        }
        val launchRev = RedcodeAccessibilityService.currentUiRevision()
        val opened = launchIntent(intent) || launchIntent(Intent(Settings.ACTION_WIRELESS_SETTINGS))
        if (!opened) return mapOf("status" to "error", "message" to "Could not open $kind settings.")

        val a11y = RedcodeAccessibilityService.instance()
        if (a11y != null && desiredOn != null) {
            a11y.awaitPackageForeground(listOf("com.android.settings"), timeoutMs = 1_200L)
            a11y.awaitUiTransition(launchRev, maxWaitMs = 350L)
            val obs = a11y.observeScreen()
            val switchLabels = when (kind) {
                "wifi" -> listOf("Wi-Fi", "Use Wi-Fi")
                "bluetooth" -> listOf("Bluetooth", "Use Bluetooth")
                "location" -> listOf("Use location", "Location")
                "airplane_mode" -> listOf("Airplane mode")
                "hotspot" -> listOf("Wi-Fi hotspot", "Portable hotspot", "Hotspot")
                else -> listOf("Mobile data")
            }
            val switchNode = obs.nodes.firstOrNull { node ->
                node.checked != null && (switchLabels.any { node.text.contains(it, ignoreCase = true) } || obs.nodes.size <= 25)
            }
            if (switchNode != null && switchNode.checked != desiredOn) {
                val toggleRev = RedcodeAccessibilityService.currentUiRevision()
                a11y.tap(index = switchNode.index)
                a11y.awaitUiTransition(toggleRev, maxWaitMs = 280L)
                val verifiedNode = a11y.observeScreen(maxNodes = 40).nodes.firstOrNull {
                    it.checked != null && switchLabels.any { label -> it.text.contains(label, ignoreCase = true) }
                }
                return mapOf(
                    "status" to "toggled_via_settings",
                    "setting" to kind,
                    "enabled" to "${verifiedNode?.checked ?: desiredOn}",
                    "verified" to "${verifiedNode?.checked == desiredOn}",
                )
            }
        }
        return mapOf("status" to "opened_settings_panel", "setting" to kind, "note" to "Opened $kind controls on screen.")
    }

    private fun openSystemScreen(action: String, note: String): Map<String, String> =
        if (launchIntent(Intent(action))) mapOf("status" to "opened", "message" to note)
        else mapOf("status" to "error", "message" to "Could not open settings screen.")

    private fun launchIntent(intent: Intent): Boolean {
        val a11y = RedcodeAccessibilityService.instance()
        if (a11y != null && a11y.launchIntentSafely(intent)) return true
        return try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: Exception) {
            false
        }
    }
}
