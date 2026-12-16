package ai.opencode.feature.voice

import ai.opencode.core.dependencies.DependencyValues
import ai.opencode.core.dependencies.UuidClient
import ai.opencode.core.dependencies.asContextElement
import ai.opencode.core.sharing.ExperimentalFeature
import ai.opencode.core.sharing.ExperimentalFeatures
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.store.TestStore
import ai.opencode.feature.voice.VoiceSessionDelegatorTestSupport.admittingFirstTurn
import ai.opencode.feature.voice.VoiceSessionDelegatorTestSupport.hearing
import ai.opencode.feature.voice.VoiceSessionDelegatorTestSupport.hungUp
import ai.opencode.feature.voice.VoiceSessionDelegatorTestSupport.mockServerID
import ai.opencode.feature.voice.VoiceSessionDelegatorTestSupport.preserveSettings
import ai.opencode.feature.voice.VoiceSessionDelegatorTestSupport.server
import ai.opencode.feature.voice.VoiceSessionDelegatorTestSupport.session
import ai.opencode.feature.voice.VoiceSessionDelegatorTestSupport.settlingFirstTurn
import ai.opencode.feature.voice.VoiceSessionDelegatorTestSupport.startingTurn
import ai.opencode.feature.voice.VoiceSessionDelegatorTestSupport.store
import ai.opencode.server.friendlyName
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.ServerIDClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Server Voice × delegator matrix, console fallback and reconnect. */
class VoiceSessionDelegatorServerVoiceTests {
    private val clientDelegation: RealtimeJSON = RealtimeJSONs.obj("type" to RealtimeJSONs.string("client"))

    private fun sessionDelegation(config: RealtimeSessionConfig): RealtimeJSON? =
        config.liveSessionConfig().sessionPayload(includeAudioFormat = false).jsonObject["delegation"]

    private fun functionCall(callID: String) = VoiceFeature.Action.CallEvent(
        VoiceCallEvent.FunctionCall(callID = callID, name = "delegate", arguments = RealtimeJSONs.obj()),
    )

    private fun userTranscript(itemID: String, text: String) =
        VoiceFeature.Action.CallEvent(VoiceCallEvent.UserTranscript(itemID = itemID, text = text, final = true))

    /** A built-in delegation starting. */
    private fun VoiceFeature.State.startingBuiltIn(callID: String): VoiceFeature.State {
        val acted = copy(replyWatch = replyWatch.noteUserActed())
        val captured = acted.tail.capture()
        return acted.copy(tail = captured.tail.accept(captured.capture), delegatorWork = listOf(callID))
            .stepping(ReplyWatch.Event.DelegatorStarted(requestID = callID))
    }

    private fun VoiceFeature.State.finishingBuiltIn(callID: String, responseID: String, reply: String): VoiceFeature.State =
        copy(delegatorWork = emptyList(), delegatorResponseID = responseID)
            .stepping(ReplyWatch.Event.Sent(emptyList()))
            .stepping(ReplyWatch.Event.DelegatorFinished(requestID = callID, spoken = reply))

    private fun VoiceFeature.State.started(route: VoiceRoute, usesDelegator: Boolean, usesSessionDelegator: Boolean): VoiceFeature.State =
        copy(
            startedTarget = VoiceWorkTarget(server = server, sessionID = session.id, directory = session.directory),
            activeRoute = route,
            activeVoice = CallVoice.zephyr,
            usesDelegator = usesDelegator,
            usesSessionDelegator = usesSessionDelegator,
            callPresenceID = UUID(0, 0),
        )

    private fun VoiceFeature.State.serverStarted(brand: VoiceProviderOption.Brand, usesDelegator: Boolean, usesSessionDelegator: Boolean) =
        started(VoiceRoute.Server(VoiceRoute.ServerRoute.GeminiLive, VoiceEngine.geminiLive), usesDelegator, usesSessionDelegator)
            .copy(diagnosesFailure = true, callPlace = VoiceCallPlace(server.friendlyName, brand))

    private fun connected(now: Instant): VoiceFeature.State.() -> VoiceFeature.State = {
        withPhase(VoiceFeature.State.Phase.Live).copy(connectedAt = now)
    }

    private fun admitting(promptText: String, submits: Locked<Int>) = VoiceSessionDelegator.Client(submit = { submission ->
        submits.update { it + 1 }
        VoiceSessionDelegator.Admission(
            sessionID = session.id,
            title = session.title,
            promptID = submission.messageID,
            promptText = promptText,
            explained = true,
            contextLine = submission.contextLine,
        )
    })

    private fun refusingSubmits(submits: Locked<Int>) = VoiceSessionDelegator.Client(submit = {
        submits.update { it + 1 }
        throw OpenCodeClientError("Unexpected session delegator submit")
    })

    private class CallStream {
        val channel = Channel<VoiceCallEvent>(Channel.UNLIMITED)
        val configs = Locked(listOf<Pair<String, RealtimeSessionConfig>>())

        fun start(key: String, config: RealtimeSessionConfig): Flow<VoiceCallEvent> {
            configs.update { it + (key to config) }
            channel.trySend(VoiceCallEvent.Connected)
            return channel.consumeAsFlow()
        }

        fun finish() {
            channel.close()
        }
    }

    /**
     * The user's words, the delegate call admitted into the viewed session, its reply settling the
     * turn, and the hang-up.
     */
    private suspend fun TestStore<VoiceFeature.State, VoiceFeature.Action>.sessionTurn(
        itemID: String,
        text: String,
        callID: String,
        promptID: String,
        promptText: String,
        reply: String,
        now: Instant,
    ) {
        send(userTranscript(itemID, text)) { it.hearing(itemID, text) }
        send(functionCall(callID)) {
            it.startingTurn(callID = callID, sessionID = session.id, admitting = true, saidTurn = 2, activeSessionID = session.id)
        }
        val expectedContext = "[Phone context] Call on session \"Session View\" (ses_view) · " + VoiceScreenVisibility.notLooking.unseenNote!!
        val expectedAdmission = VoiceSessionDelegator.Admission(
            sessionID = session.id,
            title = session.title,
            promptID = promptID,
            promptText = promptText,
            explained = true,
            contextLine = expectedContext,
        )
        receive(VoiceFeature.Action.Delegate(VoiceFeature.DelegateAction.PromptAdmitted(sessionID = session.id)))
        receive(VoiceFeature.Action.SessionDelegatorAdmitted(callID = callID, admission = expectedAdmission)) {
            it.admittingFirstTurn(sessionID = session.id, title = session.title, promptID = promptID, saidTurn = 2, contextLine = expectedContext, now = now)
        }
        receive(VoiceFeature.Action.ReplyWatch(ReplyWatch.Event.WaitSucceeded(promptID = promptID, reply = reply))) {
            it.settlingFirstTurn(sessionID = session.id, promptID = promptID, reply = reply)
        }
        send(VoiceFeature.Action.EndTapped) { it.hungUp() }
        receive(VoiceFeature.Action.Delegate(VoiceFeature.DelegateAction.Ended))
    }

    // MARK: - Server Voice × Delegator Matrix, Console Fallback & Reconnect

    @Test fun phoneKeyAndServerVoiceUseGeminiLiveClientDelegation() = runBlocking {
        val shared = preserveSettings()
        val at = 9_000L
        val now = Instant.ofEpochSecond(at)

        // 1. Phone Key -> Gemini Live with client delegation.
        shared.set(VoiceSharedKeys.voiceServerChoice, VoiceServerChoice.Phone)
        shared.set(SharedKeys.geminiAPIKey, "AIza-phone")
        shared.set(SharedKeys.verifiedVoiceKeyFingerprint, VoiceKeyFingerprint.make(key = "AIza-phone", model = VoiceEngine.geminiLive.modelID))

        val pkStream = CallStream()
        val pkEffects = detachedScope(coroutineContext)
        val pkStore = store(shared, shared.read { VoiceFeature.State(server, session) }, pkEffects, now = at) {
            this[UuidClient] = UuidClient.incrementing()
            this[VoiceWorkClient] = testVoiceWork(recentMessages = { _, _, _ -> emptyList() })
            this[VoiceCallClient] = speechVoiceCall(start = pkStream::start, end = { pkStream.finish() })
        }

        pkStore.send(VoiceFeature.Action.Start) {
            it.started(VoiceRoute.PhoneKey(VoiceEngine.geminiLive), usesDelegator = false, usesSessionDelegator = false).copy(diagnosesFailure = true)
        }
        pkStore.receive(VoiceFeature.Action.CallEvent(VoiceCallEvent.Connected), update = connected(now))
        assertEquals("AIza-phone", pkStream.configs.value.first().first)
        assertEquals(LiveDelegation.client, pkStream.configs.value.first().second.liveDelegation)
        pkStore.send(VoiceFeature.Action.EndTapped) { it.hungUp() }
        pkStore.receive(VoiceFeature.Action.Delegate(VoiceFeature.DelegateAction.Ended))
        pkStore.finish()
        pkEffects.skipInFlightEffects()

        // 2. Server Voice -> Gemini Live without requiring a phone key.
        shared.set(SharedKeys.geminiAPIKey, null)
        shared.set(SharedKeys.verifiedVoiceKeyFingerprint, null)
        shared.set(VoiceSharedKeys.voiceServerChoice, VoiceServerChoice.Automatic)
        shared.set(VoiceSharedKeys.serverVoiceProvider, ServerVoiceProvider.geminiLive)
        shared.set(VoiceSharedKeys.serverVoiceSupportByServer, mapOf(server.persistenceID to ServerVoiceSupport.supported))

        val svStream = CallStream()
        val svInitial = shared.read { VoiceFeature.State(server, session) }.copy(serverVoiceSupport = ServerVoiceSupport.supported)
        val svEffects = detachedScope(coroutineContext)
        val svStore = store(shared, svInitial, svEffects, now = at) {
            this[UuidClient] = UuidClient.incrementing()
            this[VoiceWorkClient] = testVoiceWork(recentMessages = { _, _, _ -> emptyList() })
            this[VoiceCallClient] = speechVoiceCall(start = svStream::start, end = { svStream.finish() })
        }

        svStore.send(VoiceFeature.Action.Start) {
            it.serverStarted(VoiceProviderOption.Brand.gemini, usesDelegator = false, usesSessionDelegator = false)
        }
        svStore.receive(VoiceFeature.Action.CallEvent(VoiceCallEvent.Connected), update = connected(now))
        assertTrue(svStream.configs.value.first().first.isEmpty())
        assertEquals(LiveDelegation.client, svStream.configs.value.first().second.liveDelegation)
        svStore.send(VoiceFeature.Action.EndTapped) { it.hungUp() }
        svStore.receive(VoiceFeature.Action.Delegate(VoiceFeature.DelegateAction.Ended))
        svStore.finish()
        svEffects.skipInFlightEffects()
    }

    @Test fun serverVoiceReconnectPreservesClientDelegationInBrokerSessionRequests() = runTest {
        val brokerRequests = Locked(listOf<ServerVoiceSessionRequest>())
        val opened = Channel<FakeLiveSocket>(Channel.UNLIMITED)
        val capture = Channel<ByteArray>(Channel.UNLIMITED)
        val audioEvents = Channel<VoiceAudioEvent>(Channel.UNLIMITED)
        // The shared harness only lends its virtual-time coordinator: this call connects through the broker.
        val harness = LiveHarness(
            this,
            VoiceCallTiming(
                rotateAfter = 3_000.0,
                forceRotateAfter = 3_500.0,
                retryDelays = listOf(0.01, 0.01),
                liveDelegationSettle = Duration.ZERO,
                liveTranscriptSettle = 5.seconds,
                liveAcknowledgementWait = Duration.ZERO,
                liveUnbackedClaimWait = VoiceCallTiming.sessionDelegatorUnbackedClaimWait,
                liveAppendQuiet = Duration.ZERO,
            ),
        )

        val route = VoiceRoute.serverGeminiLive
        val context = VoiceInstructions.Context(
            sessionTitle = session.title,
            directoryName = "project",
            recentMessages = emptyList(),
            previousTail = emptyList(),
            previousEndedAt = null,
            isNewSession = false,
            managesSessions = true,
            viewing = null,
        )
        val realtimeConfig = route.sessionConfig(
            voice = CallVoice.zephyr,
            context = context,
            isAtEar = false,
            server = server,
            delegation = LiveDelegation.client,
            unboundSpeechUsesInstructions = true,
        )

        val brokerValues = DependencyValues.testing().update {
            this[ServerVoiceClient] = ServerVoiceClient(
                checkSupport = { ServerVoiceSupport.supported },
                models = { null },
                createSession = { requestedServer, request ->
                    assertEquals(server, requestedServer)
                    brokerRequests.update { it + request }
                    ServerVoiceTransportResponse.Webrtc(sdp = "v=0-answer")
                },
            )
        }
        val live = LiveClient { key, config ->
            assertTrue(key.isEmpty())
            val broker = VoiceBrokerTransport(requireNotNull(config.serverVoice))
            val answer = withContext(brokerValues.asContextElement()) { broker.exchange(config = config, sdp = "v=0-offer") }
            assertEquals("v=0-answer", answer)
            val socket = FakeLiveSocket(config)
            opened.trySend(socket)
            LiveConnection(events = socket.events, send = { socket.send(it) }, close = { socket.close() })
        }
        val audio = VoiceAudioClient(start = {
            VoiceAudioLevels.shared.reset()
            VoiceAudioSession(
                capture = capture.consumeAsFlow(),
                events = audioEvents.consumeAsFlow(),
                enqueue = { _, _ -> },
                flush = { 0 },
                setMuted = { },
                stop = { },
            )
        })

        val events = EventIterator(
            harness.coordinator.start(apiKey = "", config = realtimeConfig.liveSessionConfig(), live = live, audio = audio),
            backgroundScope,
        )

        val firstSocket = opened.receive()
        firstSocket.yieldEvent(LiveServerEvent.SessionStarted(id = "live_sv_1", expiresAt = null))
        assertEquals(VoiceCallEvent.Connected, events.next())
        assertEquals(1, brokerRequests.value.size)
        assertEquals(clientDelegation, brokerRequests.value[0].session?.jsonObject?.get("delegation"))
        assertNull(brokerRequests.value[0].session?.jsonObject?.get("input"))

        firstSocket.yieldEvent(LiveServerEvent.InputTranscriptDelta(delta = "Check server voice.", startMilliseconds = 0, endMilliseconds = 300))
        assertEquals(VoiceCallEvent.UserTranscript(itemID = "live-u-1", text = "Check server voice.", final = true), events.next())
        firstSocket.yieldEvent(LiveServerEvent.DelegationCreated(id = "del_sv_1", target = "client", offsetMilliseconds = 300))
        assertEquals(VoiceCallEvent.FunctionCall(callID = "del_sv_1", name = "delegate", arguments = RealtimeJSONs.obj()), events.next())

        // Expire the first WebRTC session so `LiveCallCoordinator` reconnects via `open(seeded: true)` through `VoiceBrokerTransport`.
        firstSocket.yieldEvent(LiveServerEvent.SessionClosed(reason = LiveCloseReason.Expired, usageSeconds = null))
        val secondSocket = opened.receive()
        secondSocket.yieldEvent(LiveServerEvent.SessionStarted(id = "live_sv_2", expiresAt = null))
        while (true) {
            val next = events.next() ?: break
            if (next == VoiceCallEvent.Reconnected) break
        }

        assertEquals(2, brokerRequests.value.size)
        assertEquals(
            "Server Voice reconnect must re-send client delegation alongside seeded input",
            clientDelegation,
            brokerRequests.value[1].session?.jsonObject?.get("delegation"),
        )
        assertNotNull(brokerRequests.value[1].session?.jsonObject?.get("input"))

        harness.coordinator.end()
        capture.close()
        audioEvents.close()
    }

    @Test fun serverVoiceMoveOnToPhoneKeyPreservesClientDelegation() = runBlocking {
        val shared = preserveSettings()
        val at = 9_800L
        val now = Instant.ofEpochSecond(at)

        shared.set(VoiceSharedKeys.serverVoiceProvider, ServerVoiceProvider.geminiLive)
        shared.set(VoiceSharedKeys.voiceServerChoice, VoiceServerChoice.Automatic)
        shared.set(VoiceSharedKeys.serverVoiceSupportByServer, mapOf(server.persistenceID to ServerVoiceSupport.unknown))
        shared.set(SharedKeys.geminiAPIKey, "AIza-fallback")
        shared.set(SharedKeys.verifiedVoiceKeyFingerprint, VoiceKeyFingerprint.make(key = "AIza-fallback", model = VoiceEngine.geminiLive.modelID))

        val callStream = Channel<VoiceCallEvent>(Channel.UNLIMITED)
        val started = Locked(listOf<Pair<String, RealtimeSessionConfig>>())
        val connectGate = CompletableDeferred<Unit>()
        val effects = detachedScope(coroutineContext)
        val store = store(shared, shared.read { VoiceFeature.State(server, session) }, effects, now = at) {
            this[UuidClient] = UuidClient.incrementing()
            this[ServerVoiceClient] = ServerVoiceClient(
                checkSupport = { ServerVoiceSupport.unsupported },
                models = { null },
                createSession = { _, _ -> throw AssertionError("Unused") },
            )
            this[VoiceWorkClient] = testVoiceWork(recentMessages = { _, _, _ -> emptyList() })
            this[VoiceCallClient] = speechVoiceCall(
                start = { key, config ->
                    started.update { it + (key to config) }
                    connectGate.await()
                    callStream.trySend(VoiceCallEvent.Connected)
                    callStream.consumeAsFlow()
                },
                end = { callStream.close() },
            )
        }

        store.send(VoiceFeature.Action.Start) {
            it.serverStarted(VoiceProviderOption.Brand.gemini, usesDelegator = false, usesSessionDelegator = false)
        }
        store.receive(VoiceFeature.Action.ServerVoiceSupportUpdated(ServerVoiceSupport.unsupported)) {
            it.copy(serverVoiceSupport = ServerVoiceSupport.unsupported)
        }
        assertEquals(ServerVoiceSupport.unsupported, shared.get(VoiceSharedKeys.serverVoiceSupportByServer)[server.persistenceID])
        store.receive(VoiceFeature.Action.Delegate(VoiceFeature.DelegateAction.ServerVoiceSupportChanged(ServerVoiceSupport.unsupported)))
        store.receive(VoiceFeature.Action.CallPlaceChanged(null)) { it.copy(callPlace = null) }
        store.receive(
            VoiceFeature.Action.CallRouteResolved(VoiceRoute.PhoneKey(VoiceEngine.geminiLive), usesDelegator = false, usesSessionDelegator = false),
        ) {
            it.copy(activeRoute = VoiceRoute.PhoneKey(VoiceEngine.geminiLive))
        }
        connectGate.complete(Unit)
        store.receive(VoiceFeature.Action.CallEvent(VoiceCallEvent.Connected), update = connected(now))
        assertEquals("AIza-fallback", started.value.firstOrNull()?.first)
        assertEquals(LiveDelegation.client, started.value.firstOrNull()?.second?.liveDelegation)

        store.send(VoiceFeature.Action.EndTapped) { it.hungUp() }
        store.receive(VoiceFeature.Action.Delegate(VoiceFeature.DelegateAction.Ended))
        store.finish()
        effects.skipInFlightEffects()
    }
}
