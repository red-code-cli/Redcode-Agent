package ai.opencode.app

import ai.opencode.core.log.AppLog

/**
 * Installs a process-wide uncaught exception handler so unexpected crashes are logged safely
 * (never printing tokens or sensitive user data) before delegating to the platform handler.
 */
object RedcodeCrashHandler {
    @Volatile
    private var installed = false

    fun install() {
        if (installed) return
        installed = true
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                AppLog.app.error {
                    "Uncaught exception on ${thread.name}: ${throwable.javaClass.simpleName}"
                }
            }
            previous?.uncaughtException(thread, throwable)
        }
    }
}
