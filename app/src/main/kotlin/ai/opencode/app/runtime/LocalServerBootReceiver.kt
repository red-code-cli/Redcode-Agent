package ai.opencode.app.runtime

import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters

class LocalServerBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val runtime = runCatching { dependency(LocalRuntimeClient) }.getOrNull() ?: return
        if (!runtime.isManagedRuntimeEnabled || !runtime.isSetupComplete()) return

        runCatching {
            val request = OneTimeWorkRequestBuilder<LocalServerBootWorker>().build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                BOOT_WORK_NAME,
                ExistingWorkPolicy.KEEP,
                request,
            )
            AppLog.app.info { "scheduled local runtime startup after $action" }
        }.onFailure { error ->
            AppLog.app.error { "boot work enqueue failed: ${error.javaClass.simpleName}" }
        }
    }

    companion object {
        private const val BOOT_WORK_NAME = "redcode_local_runtime_boot"
    }
}

class LocalServerBootWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val runtime = runCatching { dependency(LocalRuntimeClient) }.getOrNull() ?: return Result.success()
        if (!runtime.isManagedRuntimeEnabled || !runtime.isSetupComplete()) return Result.success()

        LocalServerService.startSafely(applicationContext)
        val outcome = runtime.startServerIfReady()
        return if (outcome.isSuccess) Result.success() else Result.retry()
    }
}
