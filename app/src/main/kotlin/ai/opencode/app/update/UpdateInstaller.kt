package ai.opencode.app.update

import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import ai.opencode.core.scene.ActiveScene
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.IOException

interface UpdateInstallPlatform {
    fun canRequestPackageInstalls(): Boolean
    fun openInstallPermissionSettings(): Boolean
    suspend fun installApk(apkFile: File, release: UpdateReleaseMetadata): Result<Unit>
    fun launchUserConfirmation(confirmIntent: Intent)
}

class AndroidUpdateInstallPlatform(
    private val contextProvider: () -> Context,
) : UpdateInstallPlatform {

    override fun canRequestPackageInstalls(): Boolean = runCatching {
        contextProvider().packageManager.canRequestPackageInstalls()
    }.getOrDefault(false)

    override fun openInstallPermissionSettings(): Boolean {
        val context = contextProvider()
        val activity = ActiveScene.activity(null)
        val packageIntent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).apply {
            if (activity == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            (activity ?: context).startActivity(packageIntent)
            true
        }.getOrElse {
            runCatching {
                val fallback = Intent(Settings.ACTION_SECURITY_SETTINGS).apply {
                    if (activity == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                (activity ?: context).startActivity(fallback)
                true
            }.getOrDefault(false)
        }
    }

    override suspend fun installApk(
        apkFile: File,
        release: UpdateReleaseMetadata,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val context = contextProvider()
            if (!apkFile.exists() || apkFile.length() <= 0L) {
                throw IOException("Verified APK file is no longer available")
            }

            val installer = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(context.packageName)
                setSize(apkFile.length())
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }

            val sessionId = installer.createSession(params)
            val session = installer.openSession(sessionId)
            try {
                val totalBytes = apkFile.length().coerceAtLeast(1L)
                var copied = 0L
                session.openWrite("redcode-update.apk", 0L, totalBytes).use { output ->
                    FileInputStream(apkFile).use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            copied += read
                            session.setStagingProgress((copied.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f))
                        }
                    }
                    session.fsync(output)
                }

                val callbackIntent = Intent(context, UpdateInstallResultReceiver::class.java).apply {
                    action = ACTION_INSTALL_RESULT
                    putExtra(EXTRA_VERSION_CODE, release.versionCode)
                }
                val pendingIntent = PendingIntent.getBroadcast(
                    context,
                    sessionId,
                    callbackIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                session.commit(pendingIntent.intentSender)
                session.close()
                AppLog.app.notice { "committed PackageInstaller session $sessionId for ${release.versionName}" }
            } catch (error: Throwable) {
                runCatching { session.abandon() }
                throw error
            }
        }
    }

    override fun launchUserConfirmation(confirmIntent: Intent) {
        val context = contextProvider()
        val activity = ActiveScene.activity(null)
        runCatching {
            if (activity != null) {
                activity.startActivity(confirmIntent)
            } else {
                val launch = Intent(confirmIntent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launch)
            }
        }.onFailure { error ->
            AppLog.app.error { "failed to launch package installer confirmation: ${error.javaClass.simpleName}" }
        }
    }

    companion object {
        const val ACTION_INSTALL_RESULT = "ai.opencode.app.update.INSTALL_RESULT"
        const val EXTRA_VERSION_CODE = "ai.opencode.app.update.VERSION_CODE"
    }
}

class UpdateInstaller(
    private val platform: UpdateInstallPlatform,
) {
    fun hasPermission(): Boolean = platform.canRequestPackageInstalls()

    fun openPermissionSettings(): Boolean = platform.openInstallPermissionSettings()

    suspend fun install(apkFile: File, release: UpdateReleaseMetadata): Result<Unit> =
        platform.installApk(apkFile, release)

    fun launchConfirmation(intent: Intent) = platform.launchUserConfirmation(intent)

    companion object {
        const val FRIENDLY_INSTALL_ERROR = "Update could not be installed. Please try again."

        fun statusName(status: Int): String = when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> "STATUS_PENDING_USER_ACTION"
            PackageInstaller.STATUS_SUCCESS -> "STATUS_SUCCESS"
            PackageInstaller.STATUS_FAILURE -> "STATUS_FAILURE"
            PackageInstaller.STATUS_FAILURE_BLOCKED -> "STATUS_FAILURE_BLOCKED"
            PackageInstaller.STATUS_FAILURE_ABORTED -> "STATUS_FAILURE_ABORTED"
            PackageInstaller.STATUS_FAILURE_INVALID -> "STATUS_FAILURE_INVALID"
            PackageInstaller.STATUS_FAILURE_CONFLICT -> "STATUS_FAILURE_CONFLICT"
            PackageInstaller.STATUS_FAILURE_STORAGE -> "STATUS_FAILURE_STORAGE"
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "STATUS_FAILURE_INCOMPATIBLE"
            else -> "STATUS_UNKNOWN($status)"
        }

        fun describeFailure(status: Int, rawMessage: String?): String {
            AppLog.app.error {
                "PackageInstaller failure status=${statusName(status)} detail=${rawMessage.orEmpty()}"
            }
            return FRIENDLY_INSTALL_ERROR
        }
    }
}

class UpdateInstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val statusMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        val versionCode = intent.getLongExtra(AndroidUpdateInstallPlatform.EXTRA_VERSION_CODE, -1L)
        AppLog.app.notice {
            "PackageInstaller callback status=${UpdateInstaller.statusName(status)} versionCode=$versionCode msg=${statusMessage.orEmpty()}"
        }
        val confirmIntent = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        runCatching {
            dependency(UpdateClient).handleInstallStatus(status, statusMessage, confirmIntent)
        }.onFailure { error ->
            AppLog.app.error { "install receiver dispatch error: ${error.javaClass.simpleName}" }
        }
    }
}
