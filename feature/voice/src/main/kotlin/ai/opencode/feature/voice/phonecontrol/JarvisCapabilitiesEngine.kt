package ai.opencode.feature.voice.phonecontrol

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.dependency
import ai.opencode.feature.voice.RealtimeJSON
import ai.opencode.feature.voice.RealtimeJSONs
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.location.LocationManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.Settings
import androidx.core.net.toUri
import androidx.work.Data
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Provides J.A.R.V.I.S. full situational awareness (`phone_device_status`) and everyday
 * autonomous OS utilities (`phone_utilities`: alarms, timers, calendar, Maps navigation,
 * clipboard read/write, WorkManager reminders, installed app search, and web lookup).
 */
class JarvisCapabilitiesEngine(
    private val contextProvider: () -> Context = { dependency(AppContext) },
) {
    private val context: Context get() = contextProvider()

    @SuppressLint("MissingPermission")
    suspend fun readDeviceStatus(): JsonObject {
        val batteryManager = context.getSystemService(BatteryManager::class.java)
        val batteryPct = runCatching {
            batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        }.getOrNull() ?: -1
        val isCharging = runCatching { batteryManager?.isCharging }.getOrNull() ?: false

        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = runCatching { cm?.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
        val hasInternet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val networkType = when {
            caps == null -> "offline"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }

        val am = context.getSystemService(AudioManager::class.java)
        val ringerMode = when (runCatching { am?.ringerMode }.getOrNull()) {
            AudioManager.RINGER_MODE_SILENT -> "silent"
            AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
            else -> "normal"
        }
        val musicMax = runCatching { am?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrNull()?.coerceAtLeast(1) ?: 1
        val musicVol = runCatching { am?.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrNull() ?: 0
        val musicPct = (musicVol * 100) / musicMax
        val isMusicPlaying = runCatching { am?.isMusicActive }.getOrNull() ?: false

        val cr = context.contentResolver
        val brightnessVal = runCatching { Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, -1) }.getOrDefault(-1)
        val brightnessPct = if (brightnessVal >= 0) (brightnessVal * 100) / 255 else -1
        val autoBrightness = runCatching {
            Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, 0) == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
        }.getOrDefault(false)
        val autoRotation = runCatching {
            Settings.System.getInt(cr, Settings.System.ACCELEROMETER_ROTATION, 0) == 1
        }.getOrDefault(false)
        val airplaneMode = runCatching {
            Settings.Global.getInt(cr, Settings.Global.AIRPLANE_MODE_ON, 0) == 1
        }.getOrDefault(false)

        val wifiEnabled = runCatching {
            context.applicationContext.getSystemService(WifiManager::class.java)?.isWifiEnabled
        }.getOrNull()
        val btEnabled = runCatching {
            context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled
        }.getOrNull()
        val locationEnabled = runCatching {
            context.getSystemService(LocationManager::class.java)?.isLocationEnabled
        }.getOrNull()
        val nm = context.getSystemService(NotificationManager::class.java)
        val dndState = when (runCatching { nm?.currentInterruptionFilter }.getOrNull()) {
            NotificationManager.INTERRUPTION_FILTER_NONE -> "total_silence"
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> "alarms_only"
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "priority"
            else -> "off"
        }

        val a11y = RedcodeAccessibilityService.instance()
        val fgScreen = a11y?.observeScreen(maxNodes = 12)
        val listener = RedcodeNotificationListenerService.instance()
        val notifs = listener?.listNotifications(limit = 15, onlyImportant = false).orEmpty()
        val latestOtp = notifs.firstOrNull { !it.detectedOtp.isNullOrBlank() }?.detectedOtp
        val clipboardText = withContext(Dispatchers.Main) {
            runCatching {
                val clip = (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.primaryClip
                if (clip != null && clip.itemCount > 0) clip.getItemAt(0)?.coerceToText(context)?.toString()?.take(240) else null
            }.getOrNull()
        }

        return RealtimeJSONs.obj(
            "status" to RealtimeJSONs.string("ok"),
            "battery_percent" to RealtimeJSONs.number(batteryPct),
            "is_charging" to RealtimeJSONs.bool(isCharging),
            "network_type" to RealtimeJSONs.string(networkType),
            "internet_connected" to RealtimeJSONs.bool(hasInternet),
            "wifi_enabled" to (wifiEnabled?.let(RealtimeJSONs::bool) ?: RealtimeJSONs.NULL),
            "bluetooth_enabled" to (btEnabled?.let(RealtimeJSONs::bool) ?: RealtimeJSONs.NULL),
            "location_enabled" to (locationEnabled?.let(RealtimeJSONs::bool) ?: RealtimeJSONs.NULL),
            "airplane_mode" to RealtimeJSONs.bool(airplaneMode),
            "dnd_mode" to RealtimeJSONs.string(dndState),
            "ringer_mode" to RealtimeJSONs.string(ringerMode),
            "music_volume_percent" to RealtimeJSONs.number(musicPct),
            "is_music_active" to RealtimeJSONs.bool(isMusicPlaying),
            "brightness_percent" to RealtimeJSONs.number(brightnessPct),
            "auto_brightness" to RealtimeJSONs.bool(autoBrightness),
            "auto_rotation" to RealtimeJSONs.bool(autoRotation),
            "accessibility_connected" to RealtimeJSONs.bool(a11y != null),
            "foreground_package" to RealtimeJSONs.string(fgScreen?.packageName.orEmpty()),
            "foreground_window" to RealtimeJSONs.string(fgScreen?.windowTitle.orEmpty()),
            "notification_access_connected" to RealtimeJSONs.bool(listener != null),
            "active_notification_count" to RealtimeJSONs.number(notifs.size),
            "important_notification_count" to RealtimeJSONs.number(notifs.count { it.isImportant }),
            "latest_notification_otp" to (latestOtp?.let(RealtimeJSONs::string) ?: RealtimeJSONs.NULL),
            "clipboard_preview" to (clipboardText?.let(RealtimeJSONs::string) ?: RealtimeJSONs.NULL),
        ) as JsonObject
    }

    suspend fun setAlarm(hour: Int, minutes: Int, message: String? = null): JsonObject {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour.coerceIn(0, 23))
            putExtra(AlarmClock.EXTRA_MINUTES, minutes.coerceIn(0, 59))
            if (!message.isNullOrBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, message.trim())
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        }
        val launched = launchIntent(intent)
        return obj(
            "status" to if (launched) "alarm_set" else "error",
            "hour" to hour.coerceIn(0, 23),
            "minutes" to minutes.coerceIn(0, 59),
            "label" to message.orEmpty(),
        )
    }

    suspend fun setTimer(seconds: Int, message: String? = null): JsonObject {
        val safeSec = seconds.coerceAtLeast(1)
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, safeSec)
            if (!message.isNullOrBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, message.trim())
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        }
        val launched = launchIntent(intent)
        return obj(
            "status" to if (launched) "timer_started" else "error",
            "seconds" to safeSec,
            "label" to message.orEmpty(),
        )
    }

    fun showAlarmsOrTimers(timers: Boolean = false): JsonObject {
        val action = if (timers) AlarmClock.ACTION_SHOW_TIMERS else AlarmClock.ACTION_SHOW_ALARMS
        val launched = launchIntent(Intent(action))
        return obj("status" to if (launched) "opened" else "error", "view" to if (timers) "timers" else "alarms")
    }

    fun addCalendarEvent(
        title: String,
        startEpochMs: Long? = null,
        durationMinutes: Int = 30,
        location: String? = null,
        description: String? = null,
    ): JsonObject {
        val start = startEpochMs ?: (System.currentTimeMillis() + 3_600_000L)
        val end = start + durationMinutes.coerceAtLeast(5) * 60_000L
        val intent = Intent(Intent.ACTION_INSERT).apply {
            data = CalendarContract.Events.CONTENT_URI
            putExtra(CalendarContract.Events.TITLE, title)
            putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, start)
            putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end)
            if (!location.isNullOrBlank()) putExtra(CalendarContract.Events.EVENT_LOCATION, location)
            if (!description.isNullOrBlank()) putExtra(CalendarContract.Events.DESCRIPTION, description)
        }
        val launched = launchIntent(intent)
        return obj("status" to if (launched) "calendar_opened" else "error", "title" to title)
    }

    fun navigateTo(destination: String, startTurnByTurn: Boolean = true): JsonObject {
        val clean = destination.trim()
        if (clean.isEmpty()) return obj("status" to "error", "message" to "Destination is empty.")
        val encoded = URLEncoder.encode(clean, "UTF-8")
        val navIntent = Intent(Intent.ACTION_VIEW, "google.navigation:q=$encoded".toUri()).setPackage("com.google.android.apps.maps")
        val geoIntent = Intent(Intent.ACTION_VIEW, "geo:0,0?q=$encoded".toUri())
        val webIntent = Intent(Intent.ACTION_VIEW, "https://www.google.com/maps/search/?api=1&query=$encoded".toUri())
        val launched = if (startTurnByTurn) {
            launchIntent(navIntent) || launchIntent(geoIntent) || launchIntent(webIntent)
        } else {
            launchIntent(geoIntent) || launchIntent(navIntent) || launchIntent(webIntent)
        }
        return obj("status" to if (launched) "maps_opened" else "error", "destination" to clean)
    }

    suspend fun clipboard(action: String, text: String? = null): JsonObject = withContext(Dispatchers.Main) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return@withContext obj("status" to "error", "message" to "ClipboardManager unavailable.")
        when (action.lowercase()) {
            "set", "copy" -> {
                val value = text.orEmpty()
                cm.setPrimaryClip(ClipData.newPlainText("jarvis", value))
                obj("status" to "copied", "length" to value.length)
            }
            "clear" -> {
                cm.clearPrimaryClip()
                obj("status" to "cleared")
            }
            else -> {
                val clip = cm.primaryClip
                val read = if (clip != null && clip.itemCount > 0) {
                    clip.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                } else ""
                obj("status" to "ok", "text" to read)
            }
        }
    }

    fun scheduleReminder(title: String, message: String, delaySeconds: Long): JsonObject {
        val safeDelay = delaySeconds.coerceAtLeast(5L)
        val data = Data.Builder()
            .putString(JarvisReminderWorker.KEY_TITLE, title.ifBlank { "J.A.R.V.I.S. Reminder" })
            .putString(JarvisReminderWorker.KEY_MESSAGE, message.ifBlank { title })
            .build()
        val request = OneTimeWorkRequestBuilder<JarvisReminderWorker>()
            .setInitialDelay(safeDelay, TimeUnit.SECONDS)
            .setInputData(data)
            .build()
        return runCatching {
            WorkManager.getInstance(context).enqueue(request)
            obj("status" to "scheduled", "delay_seconds" to safeDelay.toInt(), "request_id" to request.id.toString())
        }.getOrElse {
            obj("status" to "error", "message" to (it.message ?: "Could not schedule WorkManager reminder."))
        }
    }

    fun listInstalledApps(query: String? = null, limit: Int = 35): JsonObject {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { pm.queryIntentActivities(intent, 0) }.getOrDefault(emptyList())
        val needle = query?.trim()?.lowercase().orEmpty()
        val apps = resolved.mapNotNull { info ->
            val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
            val label = info.loadLabel(pm)?.toString()?.trim().orEmpty().ifEmpty { pkg }
            if (needle.isNotEmpty() && !label.lowercase().contains(needle) && !pkg.lowercase().contains(needle)) {
                return@mapNotNull null
            }
            RealtimeJSONs.obj("label" to RealtimeJSONs.string(label), "package" to RealtimeJSONs.string(pkg))
        }.distinct().take(limit.coerceIn(1, 100))
        return RealtimeJSONs.obj(
            "status" to RealtimeJSONs.string("ok"),
            "count" to RealtimeJSONs.number(apps.size),
            "apps" to RealtimeJSONs.array(apps),
        ) as JsonObject
    }

    fun openWebOrSearch(urlOrQuery: String): JsonObject {
        val raw = urlOrQuery.trim()
        if (raw.isEmpty()) return obj("status" to "error", "message" to "Missing URL or search query.")
        val uri = if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
            raw.toUri()
        } else if (raw.contains('.') && !raw.contains(' ')) {
            "https://$raw".toUri()
        } else {
            "https://www.google.com/search?q=${URLEncoder.encode(raw, "UTF-8")}".toUri()
        }
        val launched = launchIntent(Intent(Intent.ACTION_VIEW, uri))
        return obj("status" to if (launched) "opened" else "error", "url" to uri.toString())
    }

    private fun obj(vararg pairs: Pair<String, Any?>): JsonObject {
        val mapped = pairs.map { (k, v) ->
            k to when (v) {
                is RealtimeJSON -> v
                is Boolean -> RealtimeJSONs.bool(v)
                is Int -> RealtimeJSONs.number(v)
                null -> RealtimeJSONs.NULL
                else -> RealtimeJSONs.string(v.toString())
            }
        }
        return RealtimeJSONs.obj(*mapped.toTypedArray()) as JsonObject
    }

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
