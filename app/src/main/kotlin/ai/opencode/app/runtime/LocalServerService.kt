package ai.opencode.app.runtime

import ai.opencode.app.MainActivity
import ai.opencode.app.R
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class LocalServerService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeTaskJob: Job? = null
    private var progressObserverJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        promoteToForeground("Preparing your environment")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            progressObserverJob?.cancel()
            activeTaskJob?.cancel()
            runCatching { dependency(LocalRuntimeClient).stopServer() }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val runtime = runCatching { dependency(LocalRuntimeClient) }.getOrNull()
        if (runtime == null || !runtime.isManagedRuntimeEnabled) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val isInstallRequest = intent?.action == ACTION_INSTALL_AND_START || !runtime.isSetupComplete()
        if (isInstallRequest) {
            promoteToForeground("Installing Redcode runtime...")
            startObservingSetupProgress(runtime)
            if (activeTaskJob?.isActive != true) {
                activeTaskJob = scope.launch {
                    val outcome = runtime.ensureSetupAndStart()
                    progressObserverJob?.cancel()
                    if (outcome.isSuccess) {
                        updateNotification("Redcode OpenCode server running locally")
                    } else {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
            return START_STICKY
        }

        promoteToForeground("Redcode local Ubuntu runtime active")
        scope.launch {
            if (runtime.isServerHealthy() && runtime.state.value.serverReady) {
                updateNotification("Redcode OpenCode server running locally")
                return@launch
            }
            runtime.startServerIfReady()
                .onSuccess {
                    updateNotification("Redcode OpenCode server running locally")
                }
                .onFailure { error ->
                    AppLog.app.error { "foreground service server start error: ${error.message ?: error.javaClass.simpleName}" }
                    updateNotification("Waiting to restart local server")
                }
        }
        return START_STICKY
    }

    private fun startObservingSetupProgress(runtime: LocalRuntimeClient) {
        if (progressObserverJob?.isActive == true) return
        progressObserverJob = scope.launch {
            var lastText = ""
            var lastPercent = -1
            runtime.state.collectLatest { st ->
                val pct = st.progress?.let { (it.coerceIn(0f, 1f) * 100).toInt() } ?: -1
                val title = st.stepTitle.ifBlank { "Installing Redcode runtime..." }
                val text = if (pct in 0..100 && st.phase != LocalRuntimePhase.Running && st.phase != LocalRuntimePhase.Failed) {
                    "$title ($pct%)"
                } else {
                    title
                }
                if (text != lastText || pct != lastPercent) {
                    lastText = text
                    lastPercent = pct
                    updateNotification(text, pct.takeIf { it in 0..100 })
                    delay(400)
                }
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun promoteToForeground(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(text: String, progressPercent: Int? = null) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(text, progressPercent))
    }

    private fun buildNotification(text: String, progressPercent: Int? = null): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(pendingIntent)
            .apply {
                if (progressPercent != null) {
                    setProgress(100, progressPercent, false)
                }
            }
            .build()
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.runtime_notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.runtime_notification_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        private const val CHANNEL_ID = "redcode_local_runtime"
        private const val NOTIFICATION_ID = 44401
        const val ACTION_START = "ai.opencode.app.runtime.START"
        const val ACTION_INSTALL_AND_START = "ai.opencode.app.runtime.INSTALL_AND_START"
        const val ACTION_STOP = "ai.opencode.app.runtime.STOP"

        fun startSafely(context: Context) {
            startActionSafely(context, ACTION_START)
        }

        fun startInstallAndServe(context: Context) {
            startActionSafely(context, ACTION_INSTALL_AND_START)
        }

        private fun startActionSafely(context: Context, action: String) {
            val intent = Intent(context, LocalServerService::class.java).apply {
                this.action = action
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (t: Throwable) {
                // Background start restrictions (Android 12+ / 15+) may block FGS outside foreground;
                // AppFeature / BootWorker also calls LocalRuntimeClient safely.
                AppLog.app.info { "deferred foreground service start (${t.javaClass.simpleName})" }
            }
        }
    }
}
