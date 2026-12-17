package ai.opencode.feature.voice.phonecontrol

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import ai.opencode.feature.voice.RealtimeJSON
import ai.opencode.feature.voice.RealtimeJSONs
import ai.opencode.feature.voice.VoiceWireJson
import ai.opencode.feature.voice.voiceSend
import ai.opencode.feature.voice.withVoiceTimeout
import ai.opencode.server.OpenCodeTransport
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import android.app.SearchManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.jsoup.Jsoup
import java.net.URLEncoder

data class KnownAppSpec(
    val id: String,
    val title: String,
    val category: String,
    val packages: List<String>,
    val searchBoxHints: List<String> = listOf("Search", "What are you looking for", "Where to", "Search for"),
)

/**
 * Full Phone Control app launcher, direct YouTube song resolver/player (via Jsoup + OkHttp +
 * deep links + Accessibility auto-skip-ad), active MediaSession controller, and Accessibility-assisted
 * flows for Food (Zomato, Swiggy), Grocery (Blinkit, Zepto), Shopping (Amazon, Flipkart),
 * and Cab (Uber, Ola, Rapido).
 */
class PhoneControlAppsAndMediaEngine(
    private val contextProvider: () -> Context = { dependency(AppContext) },
) {
    private val context: Context get() = contextProvider()

    suspend fun playMedia(action: String, query: String? = null, app: String = "youtube"): JsonObject {
        val op = action.trim().lowercase()
        val a11y = RedcodeAccessibilityService.instance()
        when (op) {
            "play_song", "search_and_play", "youtube" -> {
                val search = query?.trim().orEmpty()
                if (search.isEmpty()) return playPauseResume(resume = true)
                return playDirectMusic(query = search, preferredApp = app)
            }
            "play", "resume" -> return playPauseResume(resume = true)
            "pause" -> return playPauseResume(resume = false)
            "next", "skip" -> {
                dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
                return jsonObj("status" to "next_track", "now_playing" to activeNowPlayingJson())
            }
            "previous", "prev" -> {
                dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                return jsonObj("status" to "previous_track", "now_playing" to activeNowPlayingJson())
            }
            "stop" -> {
                dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_STOP)
                return jsonObj("status" to "stopped")
            }
            "skip_ad" -> {
                val skipped = a11y?.dismissPopupsAndAds().orEmpty()
                return jsonObj(
                    "status" to if (skipped.isNotEmpty()) "skipped_ad" else "no_ad_found",
                    "clicked" to RealtimeJSONs.array(skipped.map(RealtimeJSONs::string)),
                )
            }
            "status", "now_playing" -> return activeNowPlayingJson()
            else -> return jsonObj("status" to "error", "message" to "Unknown media action '$action'.")
        }
    }

    suspend fun playDirectMusic(query: String, preferredApp: String = "youtube"): JsonObject {
        val targetApp = preferredApp.trim().lowercase()
        if (targetApp == "youtube_music" || targetApp == "spotify") {
            val pkg = if (targetApp == "spotify") "com.spotify.music" else "com.google.android.apps.youtube.music"
            val searchIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/audio")
                putExtra(SearchManager.QUERY, query)
                putExtra(MediaStore.EXTRA_MEDIA_TITLE, query)
                setPackage(pkg)
            }
            if (launchIntent(searchIntent)) {
                delay(1_500)
                RedcodeAccessibilityService.instance()?.dismissPopupsAndAds()
                return jsonObj("status" to "playing_requested", "app" to targetApp, "query" to query)
            }
        }

        // Direct YouTube song resolution via Jsoup + OkHttp -> instant vnd.youtube:<videoId> launch.
        val resolved = resolveTopYouTubeVideo(query)
        if (resolved != null) {
            val (videoId, resolvedTitle) = resolved
            val directIntent = Intent(Intent.ACTION_VIEW, "vnd.youtube:$videoId".toUri()).apply {
                setPackage("com.google.android.youtube")
            }
            val webIntent = Intent(Intent.ACTION_VIEW, "https://www.youtube.com/watch?v=$videoId&autoplay=1".toUri())
            if (launchIntent(directIntent) || launchIntent(webIntent)) {
                val a11y = RedcodeAccessibilityService.instance()
                if (a11y != null) {
                    delay(1_800)
                    a11y.dismissPopupsAndAds()
                } else {
                    delay(1_000)
                }
                val musicActive = runCatching {
                    context.getSystemService(AudioManager::class.java)?.isMusicActive
                }.getOrNull() ?: false
                return jsonObj(
                    "status" to "playing_youtube",
                    "video_id" to videoId,
                    "title" to resolvedTitle,
                    "query" to query,
                    "audio_active_verified" to musicActive,
                    "now_playing" to activeNowPlayingJson(),
                )
            }
        }

        val encoded = URLEncoder.encode(query, "UTF-8")
        val searchUrl = "https://www.youtube.com/results?search_query=$encoded"
        val launched = launchIntent(Intent(Intent.ACTION_VIEW, searchUrl.toUri()).setPackage("com.google.android.youtube")) ||
            launchIntent(Intent(Intent.ACTION_VIEW, searchUrl.toUri()))
        if (!launched) {
            return jsonObj("status" to "error", "message" to "Could not launch YouTube or browser for '$query'.")
        }
        val a11y = RedcodeAccessibilityService.instance()
        if (a11y != null) {
            delay(1_600)
            a11y.dismissPopupsAndAds()
            a11y.tap(query = query)
            delay(1_000)
            a11y.dismissPopupsAndAds()
        }
        return jsonObj("status" to "opened_youtube_search", "query" to query)
    }

    suspend fun handleAppOrOrder(
        appName: String,
        task: String = "launch",
        query: String? = null,
        destination: String? = null,
        itemHint: String? = null,
    ): JsonObject {
        val spec = findKnownApp(appName)
        val op = task.trim().lowercase()
        val launchedPackage = if (spec != null) {
            launchAnyPackage(spec.packages)
        } else {
            launchByAppNameOrPackage(appName)
        }
        if (launchedPackage == null) {
            return jsonObj(
                "status" to "not_installed",
                "app" to (spec?.title ?: appName),
                "message" to "${spec?.title ?: appName} is not installed on this device.",
            )
        }
        if (op == "launch" || op == "open") {
            return jsonObj("status" to "opened", "app" to (spec?.title ?: appName), "package" to launchedPackage)
        }

        val a11y = RedcodeAccessibilityService.instance()
            ?: return jsonObj(
                "status" to "opened_needs_accessibility",
                "app" to (spec?.title ?: appName),
                "package" to launchedPackage,
                "note" to "App opened. Enable Redcode Phone Control Accessibility to automate inside it.",
            )

        delay(900)
        a11y.dismissPopupsAndAds()

        when (op) {
            "track_order", "track" -> {
                for (hint in listOf("Orders", "Your Orders", "My Orders", "Track", "Live Order", "Active", "My Rides")) {
                    if (a11y.tap(query = hint, autoScroll = false)) {
                        delay(900)
                        break
                    }
                }
                val obs = a11y.observeScreen()
                return jsonObj(
                    "status" to "screen_ready",
                    "app" to (spec?.title ?: appName),
                    "task" to "track_order",
                    "screen" to VoiceWireJson.encodeToJsonElement(obs),
                )
            }
            "search", "compare_prices", "add_to_cart", "book_cab" -> {
                val targetQuery = (destination ?: query)?.trim().orEmpty()
                if (targetQuery.isNotEmpty()) {
                    val hints = spec?.searchBoxHints ?: listOf("Search", "Where to", "Search products")
                    a11y.waitForElement(hints.first(), timeoutMs = 2_400L)
                    var tappedSearch = false
                    for (hint in hints) {
                        if (a11y.tap(query = hint, autoScroll = false)) {
                            tappedSearch = true
                            delay(550)
                            break
                        }
                    }
                    if (tappedSearch || a11y.observeScreen().nodes.any { it.editable }) {
                        a11y.typeText(targetQuery, clearFirst = true, submit = true)
                        delay(1_600)
                        a11y.dismissPopupsAndAds()
                    }
                }
                if (op == "add_to_cart") {
                    val pick = itemHint?.trim()?.takeIf { it.isNotEmpty() } ?: query?.trim().orEmpty()
                    if (pick.isNotEmpty()) {
                        a11y.tap(query = pick)
                        delay(800)
                    }
                    for (addLabel in listOf("Add to Cart", "ADD", "Add item", "Add +", "Add")) {
                        if (a11y.tap(query = addLabel)) {
                            delay(700)
                            break
                        }
                    }
                }
                val obs = a11y.observeScreen()
                return jsonObj(
                    "status" to "step_executed",
                    "app" to (spec?.title ?: appName),
                    "task" to op,
                    "safety_note" to "Never place an order, checkout, or confirm payment without explicit user confirmation.",
                    "screen" to VoiceWireJson.encodeToJsonElement(obs),
                )
            }
            else -> {
                val obs = a11y.observeScreen()
                return jsonObj(
                    "status" to "opened",
                    "app" to (spec?.title ?: appName),
                    "screen" to VoiceWireJson.encodeToJsonElement(obs),
                )
            }
        }
    }

    private suspend fun resolveTopYouTubeVideo(query: String): Pair<String, String>? = withContext(Dispatchers.IO) {
        try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val req = Request.Builder()
                .url("https://www.youtube.com/results?search_query=$encoded")
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36")
                .get()
                .build()
            val resp = dependency(OpenCodeTransport).request.withVoiceTimeout(10).voiceSend(req)
            if (resp.statusCode !in 200..<300) return@withContext null
            val html = resp.body.decodeToString()
            if (html.isEmpty()) return@withContext null
            val doc = Jsoup.parse(html)
            val match = YOUTUBE_WATCH_REGEX.find(html)
            val videoId = match?.groupValues?.getOrNull(1)
            if (!videoId.isNullOrBlank()) {
                val title = YOUTUBE_TITLE_REGEX.find(html)?.groupValues?.getOrNull(1)?.take(100) ?: query
                return@withContext videoId to title
            }
            val href = doc.select("a[href*=/watch?v=]").firstOrNull()?.attr("href").orEmpty()
            val hrefId = href.substringAfter("v=").substringBefore("&").take(11)
            if (hrefId.length == 11) {
                val linkTitle = doc.select("a[href*=/watch?v=]").firstOrNull()?.text()?.take(100).orEmpty()
                return@withContext hrefId to linkTitle.ifEmpty { query }
            }
            null
        } catch (error: Exception) {
            AppLog.voice.info { "YouTube HTML lookup fell back (${error.javaClass.simpleName})" }
            null
        }
    }

    private fun playPauseResume(resume: Boolean): JsonObject {
        val controllers = activeControllers()
        val first = controllers.firstOrNull()
        if (first != null) {
            if (resume) first.transportControls.play() else first.transportControls.pause()
            return jsonObj(
                "status" to if (resume) "playing" else "paused",
                "controller_package" to first.packageName,
                "now_playing" to controllerSummaryJson(first),
            )
        }
        dispatchMediaKey(if (resume) KeyEvent.KEYCODE_MEDIA_PLAY else KeyEvent.KEYCODE_MEDIA_PAUSE)
        return jsonObj("status" to if (resume) "play_dispatched" else "pause_dispatched")
    }

    private fun activeNowPlayingJson(): JsonObject {
        val first = activeControllers().firstOrNull()
            ?: return jsonObj("status" to "no_active_media_session", "note" to "Enable Notification Access to inspect third-party players.")
        return jsonObj("status" to "active", "now_playing" to controllerSummaryJson(first))
    }

    private fun controllerSummaryJson(controller: MediaController): JsonObject {
        val meta = controller.metadata
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
        val playing = controller.playbackState?.state == PlaybackState.STATE_PLAYING
        return jsonObj(
            "package" to controller.packageName,
            "title" to title,
            "artist" to artist,
            "is_playing" to playing.toString(),
        )
    }

    private fun jsonObj(vararg pairs: Pair<String, Any?>): JsonObject {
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

    private fun activeControllers(): List<MediaController> {
        if (!RedcodeNotificationListenerService.isEnabledInSystem(context)) return emptyList()
        val manager = context.getSystemService(MediaSessionManager::class.java) ?: return emptyList()
        val component = ComponentName(context, RedcodeNotificationListenerService::class.java)
        return runCatching { manager.getActiveSessions(component) }.getOrDefault(emptyList())
    }

    private fun dispatchMediaKey(keyCode: Int) {
        val am = context.getSystemService(AudioManager::class.java) ?: return
        val now = SystemClock.uptimeMillis()
        runCatching {
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
        }
    }

    private fun launchAnyPackage(packages: List<String>): String? {
        for (pkg in packages) {
            val intent = context.packageManager.getLaunchIntentForPackage(pkg)
            if (intent != null && launchIntent(intent)) return pkg
        }
        return null
    }

    private fun launchByAppNameOrPackage(name: String): String? {
        val trimmed = name.trim()
        context.packageManager.getLaunchIntentForPackage(trimmed)?.let {
            if (launchIntent(it)) return trimmed
        }
        val queryIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = runCatching { context.packageManager.queryIntentActivities(queryIntent, 0) }.getOrDefault(emptyList())
        val match = activities.firstOrNull { resolve ->
            val label = resolve.loadLabel(context.packageManager)?.toString().orEmpty()
            label.equals(trimmed, ignoreCase = true) || label.contains(trimmed, ignoreCase = true)
        } ?: return null
        val pkg = match.activityInfo.packageName
        val launch = context.packageManager.getLaunchIntentForPackage(pkg) ?: return null
        return if (launchIntent(launch)) pkg else null
    }

    private fun findKnownApp(name: String): KnownAppSpec? {
        val lower = name.trim().lowercase()
        return KNOWN_APPS.firstOrNull { spec ->
            spec.id == lower || spec.title.lowercase() == lower || lower.contains(spec.id)
        }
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

    companion object {
        private val YOUTUBE_WATCH_REGEX = Regex("\"videoId\"\\s*:\\s*\"([a-zA-Z0-9_-]{11})\"")
        private val YOUTUBE_TITLE_REGEX = Regex("\"title\"\\s*:\\s*\\{\"runs\"\\s*:\\s*\\[\\{\"text\"\\s*:\\s*\"([^\"]{2,120})\"")

        val KNOWN_APPS = listOf(
            KnownAppSpec("zomato", "Zomato", "food", listOf("com.application.zomato"), listOf("Search", "Restaurant name or a dish")),
            KnownAppSpec("swiggy", "Swiggy", "food", listOf("in.swiggy.android"), listOf("Search for", "Search restaurants", "Search")),
            KnownAppSpec("blinkit", "Blinkit", "grocery", listOf("com.grofers.customerapp"), listOf("Search", "Search \"milk\"")),
            KnownAppSpec("zepto", "Zepto", "grocery", listOf("com.zeptoconsumerapp"), listOf("Search for", "Search")),
            KnownAppSpec("amazon", "Amazon", "shopping", listOf("in.amazon.mShop.android.shopping", "com.amazon.mShop.android.shopping"), listOf("Search Amazon", "Search")),
            KnownAppSpec("flipkart", "Flipkart", "shopping", listOf("com.flipkart.android"), listOf("Search for products", "Search")),
            KnownAppSpec("uber", "Uber", "cab", listOf("com.ubercab"), listOf("Where to?", "Enter drop-off", "Search")),
            KnownAppSpec("ola", "Ola", "cab", listOf("com.olacabs.customer"), listOf("Search Drop Location", "Enter destination", "Where to")),
            KnownAppSpec("rapido", "Rapido", "cab", listOf("com.rapido.passenger"), listOf("Where are you going?", "Enter drop location", "Search")),
            KnownAppSpec("youtube", "YouTube", "media", listOf("com.google.android.youtube"), listOf("Search YouTube", "Search")),
            KnownAppSpec("youtube_music", "YouTube Music", "media", listOf("com.google.android.apps.youtube.music"), listOf("Search")),
            KnownAppSpec("spotify", "Spotify", "media", listOf("com.spotify.music"), listOf("Search", "What do you want to play")),
            KnownAppSpec("whatsapp", "WhatsApp", "messaging", listOf("com.whatsapp", "com.whatsapp.w4b"), listOf("Search", "Ask Meta AI or Search")),
            KnownAppSpec("telegram", "Telegram", "messaging", listOf("org.telegram.messenger"), listOf("Search")),
            KnownAppSpec("gmail", "Gmail", "messaging", listOf("com.google.android.gm"), listOf("Search in mail", "Search")),
            KnownAppSpec("chrome", "Chrome", "browser", listOf("com.android.chrome"), listOf("Search or type URL")),
            KnownAppSpec("settings", "Settings", "system", listOf("com.android.settings"), listOf("Search settings")),
        )
    }
}
