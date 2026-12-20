package ai.opencode.feature.voice

import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow

class GeminiCallCoordinator(
    timing: VoiceCallTiming = VoiceCallTiming.live,
    diagnostics: VoiceCallDiagnostics = dependency(VoiceCallDiagnostics),
    override val applyRetryJitter: Boolean = false,
) : VoiceSessionCoordinator<GeminiLiveServerEvent, GeminiLiveCommand, GeminiLiveContentTurn>(timing, diagnostics) {
    override val defaultSessionLimit = 10.0 * 60
    override val defaultDiagnosticDomain = "GeminiLiveClient"
    override val expiredDiagnosticDomain = "GeminiLive"
    override val canSwapToStandby get() = !assistantSpeaking && openCalls.isEmpty()
    private var apiKey = ""
    private var gemini: GeminiLiveClient? = null
    private var config: GeminiLiveSessionConfig? = null
    private val resampler = GeminiPCMResampler()
    private var history = VoiceTurnHistory()
    private val openCalls = mutableMapOf<String, String>()
    private val orphanCalls = mutableMapOf<String, String>()
    private val undelivered = mutableListOf<String>()
    private var currentUserItemID: String? = null
    private var currentUserText = ""
    private var currentAssistantItemID: String? = null
    private var currentAssistantText = ""
    private var assistantSpeaking = false
    private var interactionStatus = "IDLE"
    private var resumptionHandle: String? = null
    private var lastOpenUsedResumption = false
    private var lastOpenWasSeeded = false
    private var nextItemSequence = 0
    private var attachingSocketID: Int? = null
    private var droppedContextCount = 0

    suspend fun start(apiKey: String, config: GeminiLiveSessionConfig, gemini: GeminiLiveClient, audio: VoiceAudioClient): Flow<VoiceCallEvent> = serialized {
        this.apiKey = apiKey; this.config = config; this.gemini = gemini
        val mode = if (config.serverVoice != null) "server" else "phone_key"
        updateDiagnostics { it.copy(provider = config.model, serverMode = mode) }
        startAudioAndSocket(config.isAtEar, audio)
    }
    override suspend fun open(seeded: Boolean): VoiceCallSocket<GeminiLiveServerEvent, GeminiLiveCommand, GeminiLiveContentTurn> {
        val client = gemini ?: throw RealtimeClientError.Closed("The voice connection is closed.")
        val baseConfig = config ?: throw RealtimeClientError.Closed("The voice connection is closed.")
        val handle = if (seeded) resumptionHandle?.takeIf { it.isNotEmpty() } else null
        lastOpenWasSeeded = seeded
        lastOpenUsedResumption = handle != null
        if (handle != null) transitionState(VoiceSessionState.RESUMING)
        val effectiveConfig = if (handle != null) baseConfig.copy(resumptionHandle = handle) else baseConfig
        return try {
            openSocket(seeded, { client.connect(apiKey, effectiveConfig) })
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            if (handle != null) {
                resumptionHandle = null
                lastOpenUsedResumption = false
                updateDiagnostics { it.copy(resumptionStatus = VoiceResumptionStatus.RESUME_FAILED) }
                diagnostics.recordVoiceMark("voice_resume_failed_fresh_retry")
                val freshSocket = openSocket(seeded = true, { client.connect(apiKey, baseConfig) })
                return freshSocket
            }
            throw error
        }
    }
    override suspend fun activate(socket: VoiceCallSocket<GeminiLiveServerEvent, GeminiLiveCommand, GeminiLiveContentTurn>) {
        val previous = active
        active = socket
        if (standby?.id == socket.id) standby = null
        // Tool IDs are scoped to the connection, including a planned rotation.
        retireSessionState()
        activateAudio(socket)
        if (previous != null && previous.id != socket.id) discard(previous)
        if (!finished && socket.ready) attachActiveSocket()
    }
    override fun retireSessionState() {
        orphanCalls.putAll(openCalls); openCalls.clear()
        currentUserItemID = null; currentUserText = ""
        currentAssistantItemID = null; currentAssistantText = ""; assistantSpeaking = false
    }
    override suspend fun forwardCapture(chunk: ByteArray) {
        val socket = active?.takeIf { it.ready && it.attached } ?: return
        if (finished) return
        val pcm16k = resampler.downsample24kTo16k(chunk)
        if (pcm16k.isEmpty()) return
        uplinkSendStarted()
        try { socket.connection.send(GeminiLiveCommand.RealtimeInputAudio(pcm16k)) }
        catch (error: CancellationException) { throw error }
        catch (_: Exception) { /* Best-effort audio path. */ }
        finally {
            updateDiagnostics { it.copy(lastAudioPacketAtMs = System.currentTimeMillis()) }
            uplinkSendFinished()
        }
    }
    override suspend fun handleAudio(event: VoiceAudioEvent) {
        when (event) {
            VoiceAudioEvent.playbackDrained -> {
                assistantSpeaking = false
                transitionState(VoiceSessionState.LISTENING)
                emit(VoiceCallEvent.AssistantPlaybackFinished)
                swapToStandby()
            }
            VoiceAudioEvent.interrupted, VoiceAudioEvent.mediaServicesReset -> {
                assistantSpeaking = false
                transitionState(VoiceSessionState.INTERRUPTING)
                emit(VoiceCallEvent.AudioInterrupted)
            }
            VoiceAudioEvent.resumed -> {
                transitionState(VoiceSessionState.LISTENING)
                emit(VoiceCallEvent.AudioResumed)
            }
            VoiceAudioEvent.routeChanged -> emit(VoiceCallEvent.RouteChanged)
        }
    }
    override suspend fun handle(event: GeminiLiveServerEvent, socket: Int) {
        if (standby?.id == socket) {
            when (event) {
                GeminiLiveServerEvent.SetupComplete -> { standby?.ready = true; swapToStandby() }
                is GeminiLiveServerEvent.Error, is GeminiLiveServerEvent.GoAway -> discardStandbyAndRescheduleRotation()
                else -> Unit
            }
            return
        }
        if (finished || active?.id != socket) return
        when (event) {
            GeminiLiveServerEvent.SetupComplete -> {
                val resumeOutcome = when {
                    lastOpenUsedResumption -> VoiceResumptionStatus.RESUMED
                    lastOpenWasSeeded -> VoiceResumptionStatus.RECONNECTED
                    else -> VoiceResumptionStatus.NEW_SESSION
                }
                updateDiagnostics { it.copy(resumptionStatus = resumeOutcome) }
                noteSessionConfirmed(null)
                attachActiveSocket()
            }
            GeminiLiveServerEvent.Interrupted -> {
                assistantSpeaking = false
                transitionState(VoiceSessionState.INTERRUPTING)
                audio?.flush?.invoke()
                flushAssistantTextIfNeeded()
                emit(VoiceCallEvent.UserSpeechStarted)
            }
            is GeminiLiveServerEvent.InputTranscription -> {
                if (currentUserItemID == null) {
                    currentUserItemID = "gemini-user-${++nextItemSequence}"
                    if (assistantSpeaking) {
                        assistantSpeaking = false
                        transitionState(VoiceSessionState.INTERRUPTING)
                        audio?.flush?.invoke()
                    } else {
                        transitionState(VoiceSessionState.LISTENING)
                    }
                    emit(VoiceCallEvent.UserSpeechStarted)
                }
                val id = currentUserItemID!!
                val merged = mergeTranscriptChunk(currentUserText, event.text)
                if (merged != currentUserText) {
                    currentUserText = merged
                    updateDiagnostics { it.copy(lastTranscriptAtMs = System.currentTimeMillis()) }
                    if (!event.finished && currentUserText.isNotBlank()) {
                        emit(VoiceCallEvent.UserTranscript(id, currentUserText.trim(), false))
                    }
                }
                if (event.finished) flushUserTurnIfNeeded()
            }
            is GeminiLiveServerEvent.Audio -> {
                flushUserTurnIfNeeded()
                val id = ensureAssistantItemID()
                assistantSpeaking = true
                transitionState(VoiceSessionState.SPEAKING)
                audio?.enqueue?.invoke(event.pcm, id)
            }
            is GeminiLiveServerEvent.OutputTranscription -> { appendAssistantText(event.text); if (event.finished) flushAssistantTextIfNeeded() }
            is GeminiLiveServerEvent.ModelText -> appendAssistantText(event.text)
            is GeminiLiveServerEvent.FunctionCall -> {
                flushUserTurnIfNeeded()
                openCalls[event.call.id] = event.call.name
                transitionState(VoiceSessionState.THINKING)
                emit(VoiceCallEvent.FunctionCall(event.call.id, event.call.name, event.call.args))
            }
            is GeminiLiveServerEvent.ToolCallCancellation -> event.ids.forEach { openCalls.remove(it); orphanCalls.remove(it) }
            is GeminiLiveServerEvent.InteractionStatusChanged -> {
                interactionStatus = event.status
                if (event.status == "IDLE") {
                    if (!assistantSpeaking) transitionState(VoiceSessionState.LISTENING)
                    swapToStandby()
                } else {
                    transitionState(VoiceSessionState.THINKING)
                }
            }
            is GeminiLiveServerEvent.SessionResumptionUpdated -> {
                if (event.resumable && !event.handle.isNullOrEmpty()) resumptionHandle = event.handle
            }
            GeminiLiveServerEvent.TurnComplete -> {
                flushUserTurnIfNeeded(); flushAssistantTextIfNeeded()
                val supportsThinking = config?.supportsExtendedThinking == true
                if (!supportsThinking || interactionStatus == "IDLE") {
                    if (!assistantSpeaking) transitionState(VoiceSessionState.LISTENING)
                    swapToStandby()
                }
            }
            is GeminiLiveServerEvent.GoAway -> {
                flushUserTurnIfNeeded()
                flushAssistantTextIfNeeded()
                prepareStandby()
                if (standby?.ready == true) {
                    swapToStandby(force = true)
                }
            }
            is GeminiLiveServerEvent.Error -> {
                val category = VoiceErrorCategory.classify(null, event.message)
                updateDiagnostics { it.copy(lastErrorCategory = category) }
                if (category.retryable && lifecycle.hasConnected) {
                    socketLost(socket, VoiceSessionLoss.Expired(event.message, event.message))
                } else {
                    emit(VoiceCallEvent.ServiceError(event.message))
                    finish(RealtimeClientError.Closed(event.message))
                }
            }
            GeminiLiveServerEvent.Unknown -> Unit
        }
    }
    override suspend fun completeFunctionImpl(callID: String, output: String) {
        val orphanName = orphanCalls.remove(callID)
        val name = openCalls.remove(callID)
        val context = "Result of an earlier request, made before the call moved to this connection:\n$output"
        val socket = active
        if (orphanName != null || name == null || socket?.ready != true) { deliverContext(context, true); return }
        try {
            socket.connection.sendControl(GeminiLiveCommand.ToolResponse(listOf(GeminiLiveFunctionResponse(callID, name,
                RealtimeJSONs.obj("result" to RealtimeJSONs.string(output))))), "gemini.tool_response")
        } catch (error: CancellationException) { throw error }
        catch (_: Exception) { deliverContext(context, true) }
    }
    override suspend fun closeDelegationImpl(callID: String, reason: VoiceDelegationCloseReason) {
        val activeName = openCalls.remove(callID)
        val wasOrphan = orphanCalls.remove(callID) != null
        val socket = active
        if (activeName != null && socket != null && socket.ready) {
            val supportsThinking = config?.supportsExtendedThinking == true
            socket.connection.sendControlIfPossible(
                GeminiLiveCommand.ToolResponse(listOf(GeminiLiveFunctionResponse(
                    id = callID,
                    name = activeName,
                    response = RealtimeJSONs.obj("status" to RealtimeJSONs.string(reason.rawValue)),
                    scheduling = if (supportsThinking) null else "SILENT",
                ))),
                "gemini.tool_response",
            )
        }
        if (activeName != null || wasOrphan) discardStandbyAndRescheduleRotation()
    }
    suspend fun announce(text: String) = serialized { if (!finished) deliverContext(text, true) }
    suspend fun sendVideoFrame(jpegBytes: ByteArray) = serialized {
        if (finished || jpegBytes.isEmpty()) return@serialized
        val socket = active?.takeIf { it.ready && it.attached } ?: return@serialized
        try { socket.connection.send(GeminiLiveCommand.RealtimeInputVideo(jpegBytes)) }
        catch (error: CancellationException) { throw error }
        catch (error: Exception) { AppLog.voice.debug("Gemini video frame dropped (${error.javaClass.simpleName})") }
    }
    suspend fun sendRealtimeText(text: String) = serialized {
        if (finished || text.isBlank()) return@serialized
        val socket = active?.takeIf { it.ready && it.attached } ?: return@serialized
        try { socket.connection.sendControl(GeminiLiveCommand.RealtimeInputText(text), "gemini.realtime_text") }
        catch (error: CancellationException) { throw error }
        catch (error: Exception) { AppLog.voice.debug("Gemini realtime text send failed (${error.javaClass.simpleName})") }
    }
    override suspend fun setMutedImpl(muted: Boolean) {
        audio?.setMuted?.invoke(muted)
        if (muted) {
            flushUserTurnIfNeeded()
            val socket = active?.takeIf { it.ready && it.attached }
            socket?.connection?.sendControlIfPossible(GeminiLiveCommand.AudioStreamEnd, "gemini.audio_stream_end")
        }
    }
    override suspend fun updateInstructions(full: String, delta: String?) = serialized {
        if (finished) return@serialized
        config = config?.copy(instructions = full) ?: return@serialized
        if (!delta.isNullOrEmpty()) deliverContext(delta, false)
    }
    private fun appendAssistantText(text: String) {
        flushUserTurnIfNeeded()
        val id = ensureAssistantItemID()
        val merged = mergeTranscriptChunk(currentAssistantText, text)
        if (merged == currentAssistantText) return
        val delta = if (merged.startsWith(currentAssistantText)) merged.substring(currentAssistantText.length) else text
        currentAssistantText = merged
        updateDiagnostics { it.copy(lastTranscriptAtMs = System.currentTimeMillis()) }
        if (delta.isNotEmpty()) emit(VoiceCallEvent.AssistantDelta(id, delta))
    }
    private fun ensureAssistantItemID(): String = currentAssistantItemID ?: "gemini-assistant-${++nextItemSequence}".also { currentAssistantItemID = it }
    private fun flushUserTurnIfNeeded() {
        val id = currentUserItemID ?: return
        val text = currentUserText.trim(); currentUserItemID = null; currentUserText = ""
        if (text.isEmpty()) return
        history = history.upsert(id, VoiceTranscriptTail.Role.user, text)
        emit(VoiceCallEvent.UserTranscript(id, text, true))
    }
    private fun flushAssistantTextIfNeeded() {
        val id = currentAssistantItemID
        val text = currentAssistantText.trim(); currentAssistantItemID = null; currentAssistantText = ""
        if (id == null || text.isEmpty()) return
        history = history.upsert(id, VoiceTranscriptTail.Role.assistant, text)
        emit(VoiceCallEvent.AssistantDone(id, text))
    }
    private fun content(text: String, complete: Boolean) = GeminiLiveCommand.ClientContent(listOf(GeminiLiveContentTurn("user", text)), complete)
    private suspend fun attachActiveSocket() {
        val socket = active?.takeIf { it.ready && !it.attached && attachingSocketID != it.id } ?: return
        attachingSocketID = socket.id
        try {
            if (socket.seeded) {
                val mark = history.mark
                socket.connection.sendControl(content(history.seedText(), false), "gemini.seed")
                if (finished || active?.id != socket.id) return
                history = history.noteSeeded(mark)
            }
            while (undelivered.isNotEmpty()) {
                if (finished || active?.id != socket.id) return
                socket.connection.sendControl(content(undelivered.first(), true), "gemini.queued_context")
                if (finished || active?.id != socket.id) return
                undelivered.removeAt(0)
            }
            if (finished || active?.id != socket.id) return
            active?.attached = true; noteSocketAttached(resetLinkQuality = true)
            scheduleRotation(socket)
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) { socketLost(socket.id, VoiceSessionLoss.Closed(error)) }
        finally { if (attachingSocketID == socket.id) attachingSocketID = null }
    }
    private suspend fun deliverContext(text: String, turnComplete: Boolean) {
        if (finished) return
        val socket = active?.takeIf { it.ready && it.attached }
        if (socket == null) { enqueueUndelivered(text); return }
        try { socket.connection.sendControl(content(text, turnComplete), "gemini.context") }
        catch (error: CancellationException) { throw error }
        catch (_: Exception) { if (!finished) enqueueUndelivered(text) }
    }
    private fun enqueueUndelivered(text: String) {
        if (undelivered.size >= MAX_UNDELIVERED_CONTEXT) {
            undelivered.removeAt(0)
            droppedContextCount++
            updateDiagnostics { it.copy(droppedContextCount = droppedContextCount) }
        }
        undelivered += text
    }
    override fun finishing() { undelivered.clear() }

    companion object {
        internal const val MAX_UNDELIVERED_CONTEXT = 24
    }
}
