package ai.opencode.app

import ai.opencode.app.auth.AuthFeature
import ai.opencode.app.runtime.LocalRuntimeClient
import ai.opencode.app.runtime.LocalRuntimePermissionActions
import ai.opencode.app.runtime.LocalRuntimePhase
import ai.opencode.app.runtime.LocalServerService
import ai.opencode.app.runtime.RuntimePermissionActions
import ai.opencode.app.runtime.hasRuntimeStoragePermission
import ai.opencode.app.runtime.runtimeInitialPermissions
import ai.opencode.app.update.UpdateClient
import ai.opencode.core.auth.AuthClient
import ai.opencode.core.auth.AuthState
import ai.opencode.feature.system.LeftToRight
import ai.opencode.feature.system.NotificationDestination
import ai.opencode.feature.system.SystemAction
import ai.opencode.feature.system.share.ShareConversation
import ai.opencode.server.LocalNetworkPermission
import ai.opencode.server.OpenCodePairingLink
import ai.opencode.server.TranscriptCachePersistence
import ai.opencode.server.connectors.ConnectorMarketplaceClient
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.diagnostics.PerfFrameSampler
import ai.opencode.core.diagnostics.PerfTimeline
import ai.opencode.core.sharing.shared
import ai.opencode.core.ui.ThemeSharedKeys
import ai.opencode.feature.composer.DictationPermissionClient
import ai.opencode.feature.system.notifications.NotificationPermission
import ai.opencode.feature.system.notifications.NotificationPermissionClient
import ai.opencode.feature.voice.VoiceMicrophonePermission
import android.Manifest
import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.CompletableDeferred
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import ai.opencode.devtools.DevTools
import ai.opencode.devtools.DevToolsOverlay
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import ai.opencode.feature.drawer.HomeFeature
import ai.opencode.feature.system.SessionWindowTarget
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The app's window. Its [Store] lives in a retained [RootStore] so configuration changes keep state
 * and in-flight effects. [route] turns intents into [AppFeature.Action]s.
 */
class MainActivity : ComponentActivity() {
    private val root: RootStore by viewModels()
    private val store get() = root.store

    /** The microphone prompt in flight (one at a time; a second ask joins it). */
    private var microphoneRequest: CompletableDeferred<Boolean>? = null
    private val microphoneLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        microphoneRequest?.complete(granted)
        microphoneRequest = null
    }
    private var localNetworkRequest: CompletableDeferred<Boolean>? = null
    private val localNetworkLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        localNetworkRequest?.complete(granted)
        localNetworkRequest = null
    }
    private var runtimeStorageGranted by mutableStateOf(false)
    private val runtimePermissionsLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        runtimeStorageGranted = hasRuntimeStoragePermission(this)
    }
    private var removeRequesters: List<() -> Unit> = emptyList()

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        applyOverrideConfiguration(LeftToRight.configuration())
    }

    private class TouchModeExit(val at: Long, val hadFocus: Boolean)
    private val typedNavigationKeys = setOf(KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)
    private var touchModeLeft: TouchModeExit? = null

    /**
     * A typed key with nothing focused would give key focus to the first control (Home's ☰), so the
     * key that leaves touch mode takes that focus back. Space and Return are consumed on press to
     * leave touch mode, so for those the release does.
     */
    private fun dropsTypedFocus(event: KeyEvent): Boolean {
        val exit = touchModeLeft ?: return false
        val consumedPress = event.action == KeyEvent.ACTION_UP && event.keyCode in typedNavigationKeys
        if (event.action != KeyEvent.ACTION_DOWN && !consumedPress) return false
        touchModeLeft = null
        val focused = currentFocus
        if (event.downTime > exit.at || exit.hadFocus || focused == null) return false
        val content = findViewById<ViewGroup>(android.R.id.content)
        val focusability = content.descendantFocusability
        content.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        focused.clearFocus()
        content.descendantFocusability = focusability
        return true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Debug lab hooks run before anything reads the store.
        if (savedInstanceState == null) LabLaunch.apply(intent)
        // The transcript cache decodes off the main thread; the store's first read takes it.
        dependency(TranscriptCachePersistence).prefetch()
        // The window's store: the first window's, or a further window's on its own session.
        root.resolve(this, RootStore.target(intent, savedInstanceState))
        val splash = installSplashScreen()
        LaunchBloomController.start()
        splash.setKeepOnScreenCondition { LaunchBloomController.keepsCover(store.state.isColdLaunchContentReady) }
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> {
                        store.send(AppFeature.Action.ForegroundChanged(true))
                        runCatching { dependency(UpdateClient).checkOnAppLaunch() }
                        val runtime = runCatching { dependency(LocalRuntimeClient) }.getOrNull()
                        val authedUid = runCatching { dependency(ai.opencode.core.auth.AuthClient).currentUid }.getOrNull()
                        if (runtime != null && runtime.isManagedRuntimeEnabled) {
                            if (authedUid != null && runtime.isSetupComplete()) {
                                runtime.setActiveUser(authedUid)
                                LocalServerService.startSafely(this)
                            } else if (store.state.localRuntimeMode == AppFeature.State.LocalRuntimeMode.Setup) {
                                LocalServerService.startInstallAndServe(this)
                            }
                        }
                    }
                    // Take what the share sheet left.
                    Lifecycle.Event.ON_RESUME -> {
                        runtimeStorageGranted = hasRuntimeStoragePermission(this)
                        runCatching { dependency(UpdateClient).onHostResumed(packageManager.canRequestPackageInstalls()) }
                        runCatching {
                            val authClient = dependency(AuthClient)
                            if (authClient.state.value is AuthState.NeedsEmailVerification) {
                                lifecycleScope.launch { authClient.reloadAndCheckEmailVerified() }
                            }
                        }
                        SceneWindows.resumed(root)
                        store.send(AppFeature.Action.PendingSharesRequested)
                        registerPermissionRequesters()
                    }
                    Lifecycle.Event.ON_PAUSE -> {
                        removeRequesters.forEach { it() }
                        removeRequesters = emptyList()
                    }
                    Lifecycle.Event.ON_STOP -> if (!isChangingConfigurations) store.send(AppFeature.Action.ForegroundChanged(false))
                    else -> Unit
                }
            },
        )
        // Developer tools (summon gesture, Tuning Panel, perf HUD): inert outside debug builds unless Developer Mode is on.
        if (savedInstanceState == null) {
            DevTools.handleLaunchIntent(intent)
            PerfTimeline.appLaunched()
            PerfFrameSampler.startIfRequested()
        }
        keepCallOnBack()
        runtimeStorageGranted = hasRuntimeStoragePermission(this)
        setContent {
            DevToolsOverlay {
                CompositionLocalProvider(
                    LocalRuntimePermissionActions provides RuntimePermissionActions(
                        hasStorageAccess = { runtimeStorageGranted },
                        requestStandardPermissions = { requestRuntimePermissions(allowAllFilesSettings = false) },
                        requestRuntimePermissions = { requestRuntimePermissions(allowAllFilesSettings = true) },
                    ),
                ) {
                    AppView(store)
                }
            }
        }
        window.decorView.viewTreeObserver.addOnTouchModeChangeListener { inTouchMode ->
            touchModeLeft = if (inTouchMode) null else TouchModeExit(SystemClock.uptimeMillis(), currentFocus != null)
        }
        val callback = window.callback
        window.callback = object : Window.Callback by callback {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean = dropsTypedFocus(event) || callback.dispatchKeyEvent(event)
        }
        if (root.follows) followShownSession()
        followAppearanceNightMode()
        followLocalRuntimeSetupService()
        // A recreated activity already handled its launch intent.
        if (savedInstanceState == null) handle(intent)
    }

    private fun followLocalRuntimeSetupService() {
        lifecycleScope.launch {
            store.states
                .map { it.localRuntimeMode }
                .distinctUntilChanged()
                .collect { mode ->
                    if (mode == AppFeature.State.LocalRuntimeMode.Setup &&
                        lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                    ) {
                        LocalServerService.startInstallAndServe(this@MainActivity)
                    }
                }
        }
        lifecycleScope.launch {
            val runtime = dependency(LocalRuntimeClient)
            runtime.state
                .map { it.phase }
                .distinctUntilChanged()
                .collect { phase ->
                    if (!runtime.isSetupComplete() &&
                        phase != LocalRuntimePhase.Idle &&
                        phase != LocalRuntimePhase.Failed &&
                        phase != LocalRuntimePhase.Running &&
                        lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                    ) {
                        LocalServerService.startInstallAndServe(this@MainActivity)
                    }
                }
        }
    }

    /**
     * Back with a call live puts the window behind the others instead of closing it, so the call is
     * still there on coming back. Added before the content, so it runs first.
     */
    private fun keepCallOnBack() {
        val callback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                moveTaskToBack(true)
            }
        }
        onBackPressedDispatcher.addCallback(this, callback)
        lifecycleScope.launch {
            store.states.map { it.hasLiveCall }.distinctUntilChanged().collect { callback.isEnabled = it }
        }
    }

    /**
     * Calls and dictation ask for the microphone as they start; a call's first ask also asks for
     * notifications, for its ongoing notification.
     */
    private fun registerPermissionRequesters() {
        removeRequesters.forEach { it() }
        removeRequesters = listOf(
            dependency(VoiceMicrophonePermission).register {
                val granted = requestMicrophone()
                val notifications = dependency(NotificationPermissionClient)
                if (granted && notifications.status() == NotificationPermission.NotDetermined) notifications.request()
                granted
            },
            dependency(DictationPermissionClient).register { requestMicrophone() },
            dependency(LocalNetworkPermission).register { requestLocalNetwork() },
        )
    }

    private suspend fun requestLocalNetwork(): Boolean {
        val pending = localNetworkRequest ?: CompletableDeferred<Boolean>().also {
            localNetworkRequest = it
            localNetworkLauncher.launch(LocalNetworkPermission.PERMISSION)
        }
        return pending.await()
    }

    private suspend fun requestMicrophone(): Boolean {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) return true
        val pending = microphoneRequest ?: CompletableDeferred<Boolean>().also {
            microphoneRequest = it
            microphoneLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
        return pending.await()
    }

    private fun requestRuntimePermissions(allowAllFilesSettings: Boolean) {
        val missing = runtimeInitialPermissions().filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            runtimePermissionsLauncher.launch(missing.toTypedArray())
            return
        }
        if (allowAllFilesSettings && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName"),
                    ),
                )
            }.onFailure {
                runCatching { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
            }
        }
    }

    /** The splash's day/night colour follows the app's night mode, so that mirrors Appearance. */
    private fun followAppearanceNightMode() {
        val uiModeManager = getSystemService(UiModeManager::class.java)
        lifecycleScope.launch {
            shared(ThemeSharedKeys.appearanceColorScheme).flow.collect { scheme ->
                val mode = when (scheme.isDark) {
                    true -> UiModeManager.MODE_NIGHT_YES
                    false -> UiModeManager.MODE_NIGHT_NO
                    null -> UiModeManager.MODE_NIGHT_AUTO
                }
                uiModeManager.setApplicationNightMode(mode)
            }
        }
    }

    /** On a tablet the window's restorable value follows the session it shows. */
    private fun followShownSession() {
        lifecycleScope.launch {
            store.states.collect { state ->
                val pending = root.pendingTarget ?: return@collect
                val home = state.home ?: return@collect
                if (root.shown?.sessionID == pending.sessionID) {
                    root.pendingTarget = null
                    return@collect
                }
                if (!home.snapshotLoaded || home.server.persistenceID != pending.serverID) return@collect
                root.pendingTarget = null
                store.send(AppFeature.Action.Home(HomeFeature.Action.SessionTapped(pending.sessionID)))
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!root.follows) return
        val shown = root.shown ?: root.pendingTarget ?: return
        outState.putString(SessionWindowTarget.EXTRA_SERVER_ID, shown.serverID)
        outState.putString(SessionWindowTarget.EXTRA_SESSION_ID, shown.sessionID)
    }

    override fun onDestroy() {
        if (isFinishing) root.activityFinished()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // A window asked again for its own session shows it.
        if (intent.action == SessionWindowTarget.ACTION && root.follows) {
            val next = RootStore.target(intent, null) ?: return
            if (next != root.shown) store.send(AppFeature.Action.Home(HomeFeature.Action.SessionTapped(next.sessionID)))
            return
        }
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) {
            val data = intent.data
            if (data != null && isFirebaseAuthActionUri(data)) {
                val parsed = extractAuthActionParams(data)
                if (parsed != null) {
                    LaunchBloomController.completeColdLaunch()
                    store.send(AppFeature.Action.Auth(AuthFeature.Action.HandleAuthActionLink(parsed.first, parsed.second)))
                }
                return
            }
            val isRedcodeOAuth = data != null && (
                (data.scheme.equals("redcode", ignoreCase = true) && data.host.equals("oauth", ignoreCase = true)) ||
                    (data.scheme.equals("ai.redcode.mobile", ignoreCase = true) && data.host.equals("oauth", ignoreCase = true)) ||
                    (data.scheme.orEmpty().startsWith("com.googleusercontent.apps.", ignoreCase = true))
                )
            if (isRedcodeOAuth) {
                val callbackUri = intent.dataString ?: return
                lifecycleScope.launch {
                    dependency(ConnectorMarketplaceClient).handleOAuthRedirectUri(callbackUri)
                }
                return
            }
        }
        val action = route(intent) ?: return
        LaunchBloomController.completeColdLaunch()
        if (action is AppFeature.Action.NotificationOpened) {
            // The window showing that session, else the one in use on its server, else the one
            // doing the app-wide work.
            val window = SceneWindows.window(action.destination, receiving = root)
            if (window !== root) SceneWindows.bringToFront(window, this)
            window.store.send(action)
            return
        }
        store.send(action)
    }

    private fun isFirebaseAuthActionUri(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase() ?: return false
        val host = uri.host?.lowercase() ?: return false
        val path = uri.path.orEmpty()
        val matchingHost = host == "redcode-9410e.web.app" || host == "redcode-9410e.firebaseapp.com"
        return scheme == "https" && matchingHost && path.startsWith("/auth/action")
    }

    private fun extractAuthActionParams(uri: Uri): Pair<String, String>? {
        var mode = uri.getQueryParameter("mode")
        var oobCode = uri.getQueryParameter("oobCode")
        if (mode.isNullOrBlank() || oobCode.isNullOrBlank()) {
            val nestedLink = uri.getQueryParameter("link")?.let { runCatching { Uri.parse(it) }.getOrNull() }
            if (nestedLink != null) {
                mode = mode ?: nestedLink.getQueryParameter("mode")
                oobCode = oobCode ?: nestedLink.getQueryParameter("oobCode")
            }
        }
        val cleanMode = mode?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val cleanCode = oobCode?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return cleanMode to cleanCode
    }

    companion object {
        /** A notification tap, an `opencode://` system action link, or a pairing link. */
        fun route(intent: Intent?): AppFeature.Action? {
            intent ?: return null
            if (intent.action == NotificationDestination.ACTION_OPEN) {
                val server = intent.getStringExtra(NotificationDestination.EXTRA_SERVER) ?: return null
                val session = intent.getStringExtra(NotificationDestination.EXTRA_SESSION) ?: return null
                return AppFeature.Action.NotificationOpened(NotificationDestination(server, session))
            }
            if (intent.action != Intent.ACTION_VIEW) return null
            val url = intent.dataString ?: return null
            val host = intent.data?.host?.lowercase()
            if (host == "scrawl" || host == "tether") return null
            // Continue in OpenCode: the share waiting in Shares/ says where to go.
            if (ShareConversation.isContinueURL(url)) return AppFeature.Action.PendingSharesRequested
            SystemAction.fromUrl(url)?.let { return AppFeature.Action.SystemActionReceived(it) }
            if (!OpenCodePairingLink.shouldHandleOpenURL(url)) return null
            return AppFeature.Action.PairingURLOpened(url)
        }
    }
}

