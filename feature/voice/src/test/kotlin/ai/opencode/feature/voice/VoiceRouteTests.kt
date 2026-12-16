package ai.opencode.feature.voice

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.DateClient
import ai.opencode.core.dependencies.DependencyValues
import ai.opencode.core.dependencies.TestClock
import ai.opencode.core.dependencies.UuidClient
import ai.opencode.core.dependencies.asContextElement
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeSession
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

class VoiceRouteTests {
    private val server = OpenCodeServer(url = "http://localhost:4096", username = "", password = "")
    private val session = OpenCodeSession(id = "route", serverTitle = "Routing", projectID = "p", directory = "/project", updatedAt = Instant.EPOCH)

    /**
     * 192 combinations. Expected precedence is tabulated independently of the resolver:
     * Grok always phone; active Gemini always server; a broker whose support is
     * supported/undetermined owns remaining OpenAI; confirmed 404 falls back.
     */
    @Test fun completePrecedenceTable() {
        var count = 0
        for (engine in VoiceEngine.allCases) {
            for (provider in ServerVoiceProvider.allCases) {
                for (enabled in listOf(false, true)) {
                    for (support in listOf(ServerVoiceSupport.unknown, ServerVoiceSupport.checking, ServerVoiceSupport.supported, ServerVoiceSupport.unsupported)) {
                        for (geminiKey in listOf(false, true)) {
                            for (fallsBack in listOf(false, true)) {
                                val expected: VoiceRoute = when {
                                    enabled && provider == ServerVoiceProvider.geminiLive && support != ServerVoiceSupport.unsupported ->
                                        VoiceRoute.Server(VoiceRoute.ServerRoute.GeminiLive, engine)
                                    enabled && !fallsBack ->
                                        VoiceRoute.Unavailable(VoiceRoute.Reason.ServerUnsupported)
                                    geminiKey ->
                                        VoiceRoute.PhoneKey(engine)
                                    else ->
                                        VoiceRoute.Unavailable(VoiceRoute.Reason.MissingPhoneKey(engine))
                                }
                                val route = VoiceRoute.resolve(
                                    selectedEngine = engine,
                                    serverVoiceEnabled = enabled,
                                    serverVoiceProvider = provider,
                                    serverVoiceSupport = support,
                                    hasGeminiKey = geminiKey,
                                    fallsBackToPhoneKey = fallsBack,
                                )
                                assertEquals(expected, route)
                                assertFalse(route.warmsPhoneConnection)
                                count += 1
                            }
                        }
                    }
                }
            }
        }
        assertEquals(64, count)
    }

    /** Each test's in-memory shared store starts from these values. */
    private fun preserveSettings(): VoiceTestShared {
        val shared = VoiceTestShared()
        shared.set(SharedKeys.voiceModeEnabled, true)
        shared.set(VoiceSharedKeys.voiceEngine, VoiceEngine.geminiLive)
        shared.set(SharedKeys.geminiAPIKey, null)
        shared.set(SharedKeys.openAIAPIKey, null)
        shared.set(SharedKeys.xaiAPIKey, null)
        shared.set(VoiceSharedKeys.serverVoiceProvider, ServerVoiceProvider.geminiLive)
        shared.set(VoiceSharedKeys.voiceServerChoice, VoiceServerChoice.Automatic)
        shared.set(VoiceSharedKeys.serverVoiceSupportByServer, emptyMap())
        shared.set(VoiceSharedKeys.voiceTranscripts, emptyMap())
        return shared
    }

    @Test fun serverEnabledStartupUsesResolvedModelAndCredentials() {
        for (engine in listOf(VoiceEngine.geminiLive, VoiceEngine.geminiLiveThinking)) {
            serverEnabledStartupUsesResolvedModelAndCredentials(engine)
        }
    }

    private fun serverEnabledStartupUsesResolvedModelAndCredentials(engine: VoiceEngine) = runTest {
        val shared = preserveSettings()
        shared.set(VoiceSharedKeys.voiceEngine, engine)
        shared.set(VoiceSharedKeys.serverVoiceProvider, ServerVoiceProvider.geminiLive)
        val route: VoiceRoute = VoiceRoute.Server(VoiceRoute.ServerRoute.GeminiLive, engine)
        val state = shared.read { VoiceFeature.State(server, session) }.copy(serverVoiceSupport = ServerVoiceSupport.supported)
        val configs = mutableListOf<RealtimeSessionConfig>()
        val stream = CallEvents()
        val directory = Files.createTempDirectory("voice-route-").toFile()
        val logID = UUID.randomUUID()
        val recorder = DependencyValues.withValues(DependencyValues.testing().update { this[DateClient] = DateClient.constant(Instant.ofEpochSecond(100)) }) {
            VoiceCallLogRecorder(directory = directory)
        }
        try {
            val store = voiceTestStore(shared, { state }) {
                this[DateClient] = DateClient.constant(Instant.ofEpochSecond(100))
                this[UuidClient] = UuidClient { logID }
                this[VoiceCallLogClient] = VoiceCallLogClient(recorder = recorder)
                this[RealtimePreflightClient] = RealtimePreflightClient(verify = { _, _ ->
                    throw AssertionError("Unexpected preflight for server-brokered $engine")
                })
                this[VoiceWorkClient] = testVoiceWork()
                this[ServerVoiceClient] = ServerVoiceClient(
                    checkSupport = { throw AssertionError("No probe needed") },
                    models = { null },
                    createSession = { _, _ -> throw AssertionError("Unused") },
                )
                this[VoiceCallClient] = testVoiceCall(
                    start = { key, config ->
                        assertEquals("", key)
                        configs += config
                        stream.yieldEvent(VoiceCallEvent.Connected)
                        stream.flow
                    },
                    setAtEar = { },
                    end = { stream.finish() },
                )
            }
            val activeVoice = shared.read { state.callVoice.resolved(engine) }
            store.send(VoiceFeature.Action.Start) {
                it.copy(
                    callLogID = logID,
                    startedTarget = state.target,
                    activeRoute = route,
                    activeVoice = activeVoice,
                    diagnosesFailure = true,
                    callPlace = VoiceCallPlace("Localhost", VoiceProviderOption.Brand.gemini),
                    callPresenceID = logID,
                )
            }
            store.receive(VoiceFeature.Action.CallEvent(VoiceCallEvent.Connected)) {
                it.withPhase(VoiceFeature.State.Phase.Live).copy(connectedAt = Instant.ofEpochSecond(100))
            }
            stream.finish()
            store.receive(VoiceFeature.Action.CallEnded(errorMessage = null)) {
                it.withPhase(VoiceFeature.State.Phase.Ended).copy(callLogID = null)
            }
            assertEquals(
                mapOf("${server.id}:${session.id}" to VoiceTranscriptRecord(endedAt = Instant.ofEpochSecond(100), tail = emptyList(), log = emptyList())),
                shared.get(VoiceSharedKeys.voiceTranscripts),
            )
            store.receive(VoiceFeature.Action.Delegate(VoiceFeature.DelegateAction.Ended))
            store.finish()
            val config = configs.firstOrNull() ?: throw AssertionError("The call started ($engine)")
            assertEquals(route.engine, config.engine)
            assertEquals(server, config.serverVoice)
            assertEquals(route.logEngine, recorder.list().firstOrNull()?.engine)
            assertTrue(config.instructions.contains("Gemini Live"))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun retargetUsesTheStartedRouteEvenAfterSettingsChange() = runTest {
        val shared = preserveSettings()
        val state = shared.read { VoiceFeature.State(server, session) }
            .withPhase(VoiceFeature.State.Phase.Live)
            .copy(usesDelegator = true, activeRoute = VoiceRoute.PhoneKey(VoiceEngine.geminiLive))
        var updates = 0
        val store = voiceTestStore(shared, { state }) {
            this[VoiceWorkClient] = testVoiceWork()
            this[VoiceCallClient] = testVoiceCall(
                retarget = { },
                updateInstructions = { _, _ -> },
                updateDelegatorInstructions = { updates += 1 },
            )
        }
        store.send(VoiceFeature.Action.TargetChanged)
        store.finish()
        assertEquals(0, updates)
    }

    @Test fun hangingUpDuringProbeOrPreflightNeverStartsTheCall() {
        for (probing in listOf(false, true)) hangingUpDuringProbeOrPreflightNeverStartsTheCall(probing)
    }

    private fun hangingUpDuringProbeOrPreflightNeverStartsTheCall(probing: Boolean) = runTest {
        val shared = preserveSettings()
        shared.set(SharedKeys.geminiAPIKey, "AIza-phone")
        if (!probing) shared.set(VoiceSharedKeys.voiceServerChoice, VoiceServerChoice.Phone)
        val clock = TestClock()
        val entered = Channel<Unit>(Channel.UNLIMITED)
        val state = shared.read { VoiceFeature.State(server, session) }
        val store = voiceTestStore(shared, { state }) {
            this[DateClient] = DateClient.constant(Instant.ofEpochSecond(100))
            this[Clock] = clock
            this[VoiceWorkClient] = testVoiceWork()
            this[ServerVoiceClient] = ServerVoiceClient(
                checkSupport = {
                    entered.trySend(Unit)
                    clock.sleep(60.seconds)
                    ServerVoiceSupport.supported
                },
                models = { null },
                createSession = { _, _ -> throw AssertionError("Unused") },
            )
            this[RealtimePreflightClient] = RealtimePreflightClient(verify = { _, _ ->
                entered.trySend(Unit)
                clock.sleep(60.seconds)
            })
            this[VoiceCallClient] = testVoiceCall(
                start = { _, _ -> throw AssertionError("A cancelled startup must never open a call") },
                end = { },
            )
        }
        store.send(VoiceFeature.Action.Start) {
            it.copy(
                startedTarget = state.target,
                activeRoute = if (probing) VoiceRoute.serverGeminiLive else VoiceRoute.PhoneKey(VoiceEngine.geminiLive),
                activeVoice = CallVoice.zephyr,
                diagnosesFailure = true,
                callPlace = if (probing) VoiceCallPlace("Localhost", VoiceProviderOption.Brand.gemini) else null,
                callPresenceID = UUID(0, 0),
            )
        }
        entered.receive()
        store.send(VoiceFeature.Action.EndTapped) { it.withPhase(VoiceFeature.State.Phase.Ended) }
        assertEquals(
            "probing: $probing",
            mapOf("${server.id}:${session.id}" to VoiceTranscriptRecord(endedAt = Instant.ofEpochSecond(100), tail = emptyList(), log = emptyList())),
            shared.get(VoiceSharedKeys.voiceTranscripts),
        )
        store.receive(VoiceFeature.Action.Delegate(VoiceFeature.DelegateAction.Ended))
        store.finish()
    }

    /** The server brokers a WebSocket transport and preserves refusals. */
    @Test fun theServerBrokerSendsTheCallsSessionAndReturnsWebSocketTransport() = runTest {
        val values = DependencyValues.testing().update {
            this[ServerVoiceClient] = ServerVoiceClient(
                checkSupport = { ServerVoiceSupport.supported },
                models = { null },
                createSession = { requested, _ ->
                    assertEquals(server, requested)
                    ServerVoiceTransportResponse.Websocket(
                        url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContentConstrained",
                        token = "auth_tokens/test",
                        expiresAt = 1_900_000_000L,
                    )
                },
            )
        }
        val transport = withContext(values.asContextElement()) {
            VoiceBrokerTransport(server).webSocket(model = GeminiLiveSessionConfig.defaultModel, session = null)
        }
        assertEquals("auth_tokens/test", transport.token)
    }

    @Test fun serverBrokerRejectsWrongTransportAndPreservesRefusals() = runTest {
        val refusals: List<Pair<ServerVoiceError, LiveRTCRejected>> = listOf(
            ServerVoiceError.UnsupportedRoute to LiveRTCRejected(status = 404, message = ServerVoiceError.unsupportedServerNotice),
            ServerVoiceError.Rejected(status = 0, message = "Couldn’t start voice: The network connection was lost.") to
                LiveRTCRejected(status = 0, message = "Couldn’t start voice: The network connection was lost."),
            ServerVoiceError.Rejected(status = 503, message = "Couldn’t start voice: Voice needs a Gemini API key on the server") to
                LiveRTCRejected(status = 503, message = "Couldn’t start voice: Voice needs a Gemini API key on the server"),
        )
        suspend fun exchange(createSession: suspend (OpenCodeServer, ServerVoiceSessionRequest) -> ServerVoiceTransportResponse): Throwable? {
            val values = DependencyValues.testing().update {
                this[ServerVoiceClient] = ServerVoiceClient(checkSupport = { ServerVoiceSupport.supported }, models = { null }, createSession = createSession)
            }
            return withContext(values.asContextElement()) {
                runCatching { VoiceBrokerTransport(server).exchange(config = LiveSessionConfig(instructions = "test"), sdp = "offer") }.exceptionOrNull()
            }
        }
        for ((error, rejected) in refusals) {
            assertEquals(rejected, exchange { _, _ -> throw error })
        }
        assertEquals(
            LiveRTCRejected(status = 0, message = ServerVoiceError.InvalidResponse.errorDescription),
            exchange { _, _ -> ServerVoiceTransportResponse.Websocket(url = "unused", token = "unused", expiresAt = null) },
        )
    }
}
