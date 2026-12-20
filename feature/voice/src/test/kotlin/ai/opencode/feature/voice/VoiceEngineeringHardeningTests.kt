package ai.opencode.feature.voice

import ai.opencode.core.dependencies.DependencyValues
import ai.opencode.core.dependencies.TestClock
import ai.opencode.core.dependencies.asContextElement
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.voice.phonecontrol.PendingPermissionTracker
import ai.opencode.feature.voice.phonecontrol.RedcodeAgentBridge
import ai.opencode.feature.voice.phonecontrol.SensitiveActionGuard
import ai.opencode.feature.voice.phonecontrol.VoiceCommandRouter
import ai.opencode.feature.voice.phonecontrol.VoiceWorkTargetStore
import ai.opencode.feature.voice.phonecontrol.isLocalServerUrl
import ai.opencode.feature.voice.phonecontrol.latestAgentReplyFromTranscript
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeJSONValue
import ai.opencode.server.model.OpenCodePendingRequests
import ai.opencode.server.model.OpenCodePermissionReply
import ai.opencode.server.model.OpenCodePermissionRequest
import ai.opencode.server.model.OpenCodeToolCall
import ai.opencode.server.model.OpenCodeTranscriptItem
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * Focused regression tests for voice state machine, error classification,
 * transcript deduplication, Gemini Live resumption/bounds, Redcode bridge
 * permission correlation, sensitive action guard, and layered command routing.
 */
class VoiceEngineeringHardeningTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test fun stateMachineEnforcesTransitionsAndRejectsStaleGeneration() {
        var now = 100L
        val sm = VoiceSessionStateMachine(nowMs = { now })
        val gen1 = sm.beginNewSession(provider = "gemini-3.8-live", serverMode = "phone_key", activeRedcodeSessionID = "s1")
        assertEquals(VoiceSessionState.PREPARING, sm.current.state)
        assertTrue(sm.transition(VoiceSessionState.CONNECTING, gen1))
        assertFalse("Cannot jump directly from CONNECTING to SPEAKING", sm.transition(VoiceSessionState.SPEAKING, gen1))
        assertTrue(sm.transition(VoiceSessionState.READY, gen1))
        assertTrue(sm.transition(VoiceSessionState.SPEAKING, gen1))
        assertTrue(sm.transition(VoiceSessionState.INTERRUPTING, gen1))
        assertTrue(sm.transition(VoiceSessionState.LISTENING, gen1))

        val gen2 = sm.beginNewSession(provider = "gemini-3.8-live", serverMode = "phone_key", activeRedcodeSessionID = "s2")
        assertFalse("Stale generation must not mutate new session", sm.transition(VoiceSessionState.ERROR, gen1))
        assertEquals(gen2, sm.current.generation)
        assertEquals(VoiceSessionState.PREPARING, sm.current.state)

        now = 200L
        assertTrue(sm.transition(VoiceSessionState.ENDING, gen2))
        assertTrue(sm.resetToIdle(gen2))
        assertEquals(VoiceSessionState.IDLE, sm.current.state)
    }

    @Test fun errorClassificationSeparatesRetryableFromNonRetryable() {
        assertTrue(VoiceErrorCategory.classify(SocketTimeoutException("timeout")).retryable)
        assertTrue(VoiceErrorCategory.classify(IOException("reset")).retryable)
        assertTrue(VoiceErrorCategory.classify(null, "429 RESOURCE_EXHAUSTED quota").retryable)
        assertTrue(VoiceErrorCategory.classify(null, "503 service overloaded").retryable)

        assertFalse(VoiceErrorCategory.classify(null, "Google Gemini rejected the API key.").retryable)
        assertFalse(VoiceErrorCategory.classify(null, "Microphone permission denied").retryable)
        assertFalse(VoiceErrorCategory.classify(null, "Invalid URL").retryable)
        assertFalse(VoiceErrorCategory.classify(null, "401 Unauthorized server").retryable)
    }

    @Test fun transcriptMergeDeduplicatesReplaysAndBoundaryOverlaps() {
        assertEquals("hello world", mergeTranscriptChunk("hello ", "world"))
        assertEquals("hello world", mergeTranscriptChunk("hello world", "hello world"))
        assertEquals("hello world", mergeTranscriptChunk("hello world", "world"))
        assertEquals("hello world today", mergeTranscriptChunk("hello world", "world today"))
        assertEquals("build completed cleanly", mergeTranscriptChunk("build completed", "build completed cleanly"))
    }

    @Test fun pendingPermissionTrackerEnforcesExpiryAndSingleSelection() = runBlocking {
        PendingPermissionTracker.reset()
        PendingPermissionTracker.record(
            serverUrl = "http://127.0.0.1:4440",
            sessionID = "sess-1",
            permissionID = "perm-expired",
            action = "bash",
            resources = listOf("rm -rf /tmp/x"),
            nowMs = 1_000L,
            ttlMs = 5_000L,
        )
        assertTrue(PendingPermissionTracker.isExpired("perm-expired", nowMs = 10_000L))
        assertNull(PendingPermissionTracker.get("perm-expired", nowMs = 10_000L))

        val server = OpenCodeServer(url = "http://127.0.0.1:4440", username = "", password = "")
        VoiceWorkTargetStore.update(VoiceWorkTarget(server, "sess-1", "/root"))
        val replied = mutableListOf<Pair<String, OpenCodePermissionReply>>()

        val permA = OpenCodePermissionRequest(id = "perm-a", sessionID = "sess-1", action = "bash", resources = listOf("ls"))
        val permB = OpenCodePermissionRequest(id = "perm-b", sessionID = "sess-1", action = "write", resources = listOf("a.kt"))
        val fakeClient = OpenCodeClient.testValue.copy(
            health = {},
            familyPendingRequests = { _, _, _ -> OpenCodePendingRequests(permissions = listOf(permA, permB), forms = emptyList()) },
            replyPermission = { _, _, permID, reply, _ -> replied += permID to reply },
            isSessionActive = { _, _ -> false },
            interrupt = { _, _ -> false },
        )
        withContext(DependencyValues.current.with(OpenCodeClient, fakeClient).asContextElement()) {
            val bridge = RedcodeAgentBridge()

            // Broad approval rejected
            val broad = bridge.execute(RealtimeJSONs.obj("action" to RealtimeJSONs.string("reply_permission"), "reply" to RealtimeJSONs.string("approve_all")))
            assertEquals(JsonPrimitive("error"), broad["status"])

            // Ambiguous multiple permissions rejected when permissionId omitted
            val ambiguous = bridge.execute(RealtimeJSONs.obj("action" to RealtimeJSONs.string("reply_permission"), "reply" to RealtimeJSONs.string("once")))
            assertEquals(JsonPrimitive("ambiguous_permissions"), ambiguous["status"])

            // Exact ID approves only perm-b
            val exact = bridge.execute(
                RealtimeJSONs.obj(
                    "action" to RealtimeJSONs.string("reply_permission"),
                    "reply" to RealtimeJSONs.string("once"),
                    "permissionId" to RealtimeJSONs.string("perm-b"),
                ),
            )
            assertEquals(JsonPrimitive("permission_replied"), exact["status"])
            assertEquals(listOf("perm-b" to OpenCodePermissionReply.Once), replied)

            // Abort reports truthful no_active_run when session is idle
            val abort = bridge.execute(RealtimeJSONs.obj("action" to RealtimeJSONs.string("abort")))
            assertEquals(JsonPrimitive("no_active_run"), abort["status"])
        }
        assertTrue(isLocalServerUrl("http://127.0.0.1:4440"))
        assertFalse(isLocalServerUrl("https://api.example.com"))
        PendingPermissionTracker.reset()
        VoiceWorkTargetStore.update(null)
    }

    @Test fun transcriptDeduplicationSuppressesRepeatedToolLines() {
        val repeated = OpenCodeTranscriptItem.Tool(
            id = "t1",
            call = OpenCodeToolCall(
                callID = "c1",
                name = "bash",
                status = OpenCodeToolCall.Status.Completed,
                input = OpenCodeJSONValue.Object(emptyMap()),
                output = listOf("ok"),
                metadata = emptyMap(),
            ),
        )
        val out = latestAgentReplyFromTranscript(
            listOf(
                OpenCodeTranscriptItem.UserText(id = "u1", text = "check"),
                repeated,
                repeated.copy(id = "t2"),
                OpenCodeTranscriptItem.AssistantMarkdown(id = "a1", text = "Done."),
            ),
            afterPromptID = "u1",
        )
        assertNotNull(out)
        assertEquals(1, Regex("\\[Tool bash: ok\\]").findAll(out!!).count())
        assertTrue(out.contains("Done."))
    }

    @Test fun sensitiveActionGuardEnforcesSingleUseAndExpiry() {
        SensitiveActionGuard.cancel()
        assertTrue(SensitiveActionGuard.isSensitiveLabel("Pay Now ₹499"))
        assertTrue(SensitiveActionGuard.isSensitiveLabel("Factory Reset"))
        assertFalse(SensitiveActionGuard.isSensitiveLabel("Open Settings"))

        val token = SensitiveActionGuard.issueChallenge("phone_tap", "Pay Now", nowMs = 1_000L, ttlMs = 10_000L)
        assertFalse(SensitiveActionGuard.consumeConfirmation("Pay Now", "wrong-token", nowMs = 2_000L))
        assertFalse(SensitiveActionGuard.consumeConfirmation("Delete Forever", token, nowMs = 2_000L))
        assertTrue(SensitiveActionGuard.consumeConfirmation("Pay Now", token, nowMs = 3_000L))
        assertFalse("Single-use token cannot be replayed", SensitiveActionGuard.consumeConfirmation("Pay Now", token, nowMs = 4_000L))

        val expired = SensitiveActionGuard.issueChallenge("phone_tap", "Confirm Payment", nowMs = 1_000L, ttlMs = 1_000L)
        assertFalse(SensitiveActionGuard.consumeConfirmation("Confirm Payment", expired, nowMs = 5_000L))
    }

    @Test fun commandRouterDisambiguatesCallsPermissionsAndBroadApprovals() {
        assertEquals(VoiceCommandRouter.Route.StopSpeech, VoiceCommandRouter.route("stop"))
        assertEquals(VoiceCommandRouter.Route.EndCall, VoiceCommandRouter.route("cancel the call"))
        assertEquals(VoiceCommandRouter.Route.AbortRedcode, VoiceCommandRouter.route("abort Redcode"))
        assertEquals(VoiceCommandRouter.Route.ReadLatestOutput, VoiceCommandRouter.route("read the last output"))
        assertEquals(VoiceCommandRouter.Route.QueryActiveSession, VoiceCommandRouter.route("which session is active?"))
        assertEquals(VoiceCommandRouter.Route.AskRedcode("run unit tests"), VoiceCommandRouter.route("ask Redcode to run unit tests"))
        assertEquals(VoiceCommandRouter.Route.ResolvePermission(true, "perm-42"), VoiceCommandRouter.route("approve permission perm-42"))
        assertTrue(VoiceCommandRouter.route("approve everything") is VoiceCommandRouter.Route.RejectUnsafeApproval)
        assertTrue(VoiceCommandRouter.route("open WhatsApp") is VoiceCommandRouter.Route.PhoneActionHint)
        assertEquals(VoiceCommandRouter.Route.ConversationalFallback, VoiceCommandRouter.route("how is the weather today"))
    }

    @Test fun geminiCoordinatorEmitsPartialTranscriptsAndTracksResumptionStatus() = runBlocking {
        val inbound = MutableSharedFlow<GeminiLiveServerEvent>(extraBufferCapacity = 16)
        val sent = mutableListOf<GeminiLiveCommand>()
        val fakeAudio = VoiceAudioClient(
            start = {
                VoiceAudioSession(
                    capture = emptyFlow(),
                    events = emptyFlow(),
                    enqueue = { _, _ -> },
                    flush = { 0 },
                    setMuted = {},
                    setAtEar = {},
                    noteConnected = {},
                    stop = {},
                )
            },
        )
        var connectCount = 0
        val fakeGemini = GeminiLiveClient { _, cfg ->
            connectCount++
            if (connectCount == 2 && cfg.resumptionHandle == "stale-handle") {
                throw IOException("resume handle expired")
            }
            GeminiLiveConnection(
                events = inbound,
                send = { sent += it },
                close = {},
            )
        }
        val coordinator = GeminiCallCoordinator(timing = VoiceCallTiming(retryDelays = listOf(0.0, 0.0)))
        val collected = mutableListOf<VoiceCallEvent>()
        val stream = coordinator.start(
            apiKey = "test-key",
            config = GeminiLiveSessionConfig(instructions = "Test", tools = emptyList()),
            gemini = fakeGemini,
            audio = fakeAudio,
        )
        val job = launch {
            withTimeout(2_000L) {
                stream.take(4).toList(collected)
            }
        }
        inbound.emit(GeminiLiveServerEvent.SetupComplete)
        inbound.emit(GeminiLiveServerEvent.InputTranscription("hello ", finished = false))
        inbound.emit(GeminiLiveServerEvent.InputTranscription("hello world", finished = true))
        job.join()

        assertTrue(collected.any { it is VoiceCallEvent.UserTranscript && !it.final && it.text == "hello" })
        assertTrue(collected.any { it is VoiceCallEvent.UserTranscript && it.final && it.text == "hello world" })
        assertEquals(VoiceResumptionStatus.NEW_SESSION, coordinator.sessionSnapshot().resumptionStatus)

        coordinator.end()
    }
}
