package ai.opencode.app

import ai.opencode.app.runtime.LOCAL_SERVER_PORT
import ai.opencode.app.runtime.LOCAL_SERVER_URL
import ai.opencode.app.runtime.LiveOpenCodePluginManager
import ai.opencode.app.runtime.LiveToolchainManager
import ai.opencode.app.runtime.LiveWorkspaceTerminalManager
import ai.opencode.app.runtime.LocalRuntimeClient
import ai.opencode.app.update.LiveUnifiedUpdateManager
import ai.opencode.core.dependencies.DependencyValues
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.diagnostics.DiagnosticsErrorCategory
import ai.opencode.core.diagnostics.DiagnosticsRecorder
import ai.opencode.core.diagnostics.LabMarks
import ai.opencode.core.tuning.DeveloperMode
import ai.opencode.feature.composer.PendingPrompt
import ai.opencode.feature.composer.PromptOutbox
import ai.opencode.feature.composer.ComposerFileAttachment
import ai.opencode.feature.settings.PluginManagerClient
import ai.opencode.feature.settings.ToolchainClient
import ai.opencode.feature.settings.UnifiedUpdateClient
import ai.opencode.feature.settings.WorkspaceTerminalClient
import ai.opencode.feature.voice.ShutterSystemSound
import ai.opencode.feature.voice.VoiceAdmissionRecorder
import ai.opencode.feature.voice.VoiceCallDiagnostics
import ai.opencode.feature.voice.VoiceCallLogUploadClient
import ai.opencode.feature.voice.VoiceDiagnostics
import ai.opencode.feature.voice.VoiceLogUploader
import ai.opencode.feature.voice.VoiceScreenActivityRegistry
import ai.opencode.feature.voice.phonecontrol.LocalServerWakeClient
import ai.opencode.server.DeveloperModeUploads
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.config.OpenCodeConfigHostBridge
import ai.opencode.devtools.SavedVoiceLogUploads
import ai.opencode.feature.voice.AudioSessionOwner
import ai.opencode.feature.voice.VoiceCallLogClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import ai.opencode.core.capture.ScreenCaptureShutterSound
import ai.opencode.core.sound.AudioSessionIdleState
import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.util.Locale

/**
 * Cross-module services installed at the root because they live above the module that calls them.
 */
internal object AppDependencies {
    /** Detached uploads. */
    private val uploadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun install(application: Application) {
        val registry = VoiceScreenActivityRegistry()
        DependencyValues.installRoot {
            // Sound Effects borrow the idle audio session through voice's owner: none plays while a
            // call, dictation or media holds it.
            this[AudioSessionIdleState] = object : AudioSessionIdleState {
                override fun <T> withIdleState(body: (isIdle: Boolean) -> T): T =
                    dependency(AudioSessionOwner).withIdleState(body)

                override fun onHolderActivating(stop: () -> Unit) =
                    dependency(AudioSessionOwner).onHolderActivating(stop)
            }
            this[ScreenCaptureShutterSound] = ShutterSystemSound.live()
            // `PromptOutbox.recordAdmitted` with the send voice made.
            this[VoiceAdmissionRecorder] = VoiceAdmissionRecorder { prompt, sessionID, serverKey ->
                dependency(PromptOutbox).recordAdmitted(
                    PendingPrompt(
                        messageID = prompt.messageID,
                        text = prompt.text,
                        attachments = emptyList(),
                        files = prompt.files.map { ComposerFileAttachment(uploaded = it) },
                        ownsRun = prompt.ownsRun,
                        delivery = prompt.delivery,
                        requestEpoch = prompt.requestEpoch,
                    ),
                    sessionID,
                    serverKey,
                )
            }
            this[VoiceLogUploader] = VoiceLogUploader(
                isEnabled = { DeveloperMode.isEnabled },
                upload = { log -> DeveloperModeUploads.uploadVoiceLog(log.id, log.boundedJSON()) },
                url = { id -> "${DeveloperModeUploads.webURL()}/${id.toString().uppercase(Locale.ROOT)}" },
            )
            // A finished call's log, uploaded when Developer Mode is on (the recorder gates it).
            this[VoiceCallLogUploadClient] = VoiceCallLogUploadClient { log ->
                DeveloperModeUploads.uploadVoiceLog(log.id, log.boundedJSON())
            }
            // Every saved call log goes up, detached.
            this[SavedVoiceLogUploads] = SavedVoiceLogUploads {
                uploadScope.launch {
                    for (log in dependency(VoiceCallLogClient).list()) DeveloperModeUploads.uploadVoiceLog(log.id, log.boundedJSON())
                }
            }
            this[VoiceDiagnostics] = VoiceDiagnostics(
                voice = { name, sessionID, detail, excerpt -> DiagnosticsRecorder.shared.recordVoice(name, sessionID, detail, excerpt) },
                labMark = { name -> LabMarks.mark(name) },
            )
            this[VoiceCallDiagnostics] = VoiceCallDiagnostics(
                recordMark = { name -> DiagnosticsRecorder.shared.recordMark(name, null) },
                recordSocketEvent = { event ->
                    DiagnosticsRecorder.shared.recordVoiceSocketEvent(
                        name = event.name,
                        domain = event.domain,
                        code = event.code,
                        closeCode = event.closeCode,
                        underlyingDomain = event.underlyingDomain,
                        underlyingCode = event.underlyingCode,
                        closeReason = event.closeReason,
                        errorCategory = event.errorCategory?.let(::errorCategory),
                    )
                },
            )
            this[VoiceScreenActivityRegistry] = registry
            val workspaceTerminal = LiveWorkspaceTerminalManager()
            this[WorkspaceTerminalClient] = workspaceTerminal
            this[UnifiedUpdateClient] = LiveUnifiedUpdateManager()
            this[ToolchainClient] = LiveToolchainManager(terminalProvider = { workspaceTerminal })
            this[PluginManagerClient] = LiveOpenCodePluginManager(terminalProvider = { workspaceTerminal })
            this[OpenCodeConfigHostBridge] = object : OpenCodeConfigHostBridge {
                private fun isLocalServer(server: OpenCodeServer): Boolean =
                    server.url.startsWith(LOCAL_SERVER_URL) || server.url.contains("127.0.0.1:$LOCAL_SERVER_PORT")

                override fun resolveHostFile(server: OpenCodeServer, serverPath: String) =
                    if (isLocalServer(server)) dependency(LocalRuntimeClient).resolveHostFile(serverPath) else null

                override suspend fun restartServer(server: OpenCodeServer): Result<Unit> =
                    if (isLocalServer(server)) {
                        dependency(LocalRuntimeClient).restartServer()
                    } else {
                        super.restartServer(server)
                    }
            }
            this[LocalServerWakeClient] = LocalServerWakeClient { server ->
                val isLocal = server.url.startsWith(LOCAL_SERVER_URL) || server.url.contains("127.0.0.1:$LOCAL_SERVER_PORT")
                if (!isLocal) return@LocalServerWakeClient server
                val runtime = dependency(LocalRuntimeClient)
                if (runtime.isServerHealthy()) return@LocalServerWakeClient runtime.buildLocalServer()
                val started = if (runtime.isSetupComplete()) runtime.startServerIfReady() else runtime.ensureSetupAndStart()
                started.getOrNull() ?: server
            }
        }
        // The call's screen hold goes to whichever activity is in front.
        application.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(activity: Activity) = registry.attach(activity)
                override fun onActivityPaused(activity: Activity) = registry.detach(activity)
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
                override fun onActivityStarted(activity: Activity) = Unit
                override fun onActivityStopped(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) = Unit
            },
        )
    }

    /** Voice's category description (`unauthorized`, `server(500)`, …) as the recorder's. */
    private fun errorCategory(description: String): DiagnosticsErrorCategory = when (description) {
        "unauthorized" -> DiagnosticsErrorCategory.Unauthorized
        "notFound" -> DiagnosticsErrorCategory.NotFound
        "timeout" -> DiagnosticsErrorCategory.Timeout
        "offline" -> DiagnosticsErrorCategory.Offline
        "cancelled" -> DiagnosticsErrorCategory.Cancelled
        else -> description.removePrefix("server(").removeSuffix(")").toIntOrNull()?.let { DiagnosticsErrorCategory.Server(it) }
            ?: DiagnosticsErrorCategory.Transport
    }
}
