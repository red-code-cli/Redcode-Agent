package ai.opencode.feature.voice

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.DateClient
import ai.opencode.core.dependencies.ImmediateClock
import ai.opencode.core.dependencies.withDependenciesSuspending
import ai.opencode.core.dependencies.DependencyValues
import ai.opencode.core.dependencies.UuidClient
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.SharedStore
import ai.opencode.core.sharing.shared
import ai.opencode.core.store.TestStore
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeSession
import ai.opencode.server.retry.NetworkRetry
import ai.opencode.server.retry.RetryPolicy
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Headers
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.ConnectException
import java.net.SocketException
import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class CallVoiceTests {
    private val server = OpenCodeServer(url = "http://localhost:4096", username = "", password = "")
    private val session = OpenCodeSession(id = "ses_voice", serverTitle = "Voice lab", projectID = "p", directory = "/Users/kit/project", updatedAt = Instant.parse("0001-01-01T00:00:00Z"))

    @Test fun defaultsToZephyrAndPersists() {
        SpeechTestShared().run {
            val callVoice = shared(VoiceSharedKeys.callVoice)
            callVoice.set(CallVoice.default)
            assertEquals(CallVoice.zephyr, callVoice.value)

            callVoice.set(CallVoice.aoede)
            val reread = shared(VoiceSharedKeys.callVoice)
            assertEquals("Another reader of the key sees the choice", CallVoice.aoede, reread.value)

            callVoice.set(CallVoice.default)
        }
    }

    @Test fun eachEngineOffersGeminiVoices() {
        val expected = listOf("zephyr", "aoede", "puck", "charon", "kore", "fenrir", "leda", "orus")
        assertEquals(expected, CallVoice.supported(VoiceEngine.geminiLive).map { it.rawValue })
        assertEquals(expected, CallVoice.supported(VoiceEngine.geminiLiveThinking).map { it.rawValue })
        assertEquals(8, CallVoice.allCases.size)
        for (voice in CallVoice.allCases) {
            assertEquals(VoiceProvider.gemini, voice.provider)
            assertTrue("$voice", voice.isSupported(VoiceEngine.geminiLive))
            assertTrue("$voice", voice.isSupported(VoiceEngine.geminiLiveThinking))
            assertNotNull(voice.accent)
        }
        assertEquals("Zephyr", CallVoice.zephyr.geminiVoiceName)
    }

    @Test fun anUnknownSerializedChoiceFallsBackToDefault() {
        assertEquals(CallVoice.aoede, CallVoice.aoede.resolved(VoiceEngine.geminiLive))
        assertEquals(CallVoice.kore, CallVoice.kore.resolved(VoiceEngine.geminiLiveThinking))
        val legacyDecoded = Json.decodeFromString(CallVoice.serializer(), "\"marin\"")
        assertEquals(CallVoice.zephyr, legacyDecoded)
    }

    @Test fun startConfigsCarryTheVoice() {
        val gemini = RealtimeSessionConfig(
            model = VoiceEngine.geminiLive.modelID,
            voice = CallVoice.aoede,
            instructions = "Be brief.",
            tools = emptyList(),
        )
        val setup = GeminiLiveSessionConfig.from(gemini).setupBody
        val speechConfig = setup["generationConfig"]
            ?.let { it as? kotlinx.serialization.json.JsonObject }
            ?.get("speechConfig")
            ?.let { it as? kotlinx.serialization.json.JsonObject }
        val prebuilt = speechConfig?.get("voiceConfig")
            ?.let { it as? kotlinx.serialization.json.JsonObject }
            ?.get("prebuiltVoiceConfig")
            ?.let { it as? kotlinx.serialization.json.JsonObject }
        assertEquals(JsonPrimitive("Aoede"), prebuilt?.get("voiceName"))

        assertEquals(CallVoice.zephyr, LiveSessionConfig(instructions = "").voice)
        assertEquals(CallVoice.zephyr, RealtimeSessionConfig(instructions = "", tools = emptyList()).voice)
    }

    @Test fun callsStartWithTheChosenVoiceForTheirEngine() = runTest {
        val shared = SpeechTestShared()
        val started = Locked(listOf<RealtimeSessionConfig>())
        val store = TestStore(shared.run { VoiceFeature.State(server, session) }, VoiceFeature(), this) {
            this[SharedStore] = shared.store
            this[DateClient] = DateClient.constant(Instant.EPOCH)
            // Android: the call's ongoing-notification ID.
            this[UuidClient] = UuidClient.incrementing()
            this[RealtimePreflightClient] = RealtimePreflightClient(verify = { _, _ -> })
            this[VoiceCallClient] = speechVoiceCall(start = { _, config ->
                started.update { it + config }
                emptyFlow()
            })
        }
        store.exhaustive = false
        val voiceEngine = store.withDependencies { shared(VoiceSharedKeys.voiceEngine) }
        val callVoice = store.withDependencies { shared(VoiceSharedKeys.callVoice) }
        store.withDependencies { shared(SharedKeys.geminiAPIKey).set("AIza-test") }
        val callEnded = { action: VoiceFeature.Action -> action is VoiceFeature.Action.CallEnded }

        voiceEngine.set(VoiceEngine.geminiLive)
        callVoice.set(CallVoice.puck)
        store.send(VoiceFeature.Action.Start)
        store.receive(callEnded, timeout = 1.seconds)
        assertEquals(VoiceEngine.geminiLive, started.value.lastOrNull()?.engine)
        assertEquals(CallVoice.puck, started.value.lastOrNull()?.voice)
        assertEquals(CallVoice.puck, store.state.activeVoice)

        voiceEngine.set(VoiceEngine.geminiLiveThinking)
        callVoice.set(CallVoice.aoede)
        store.send(VoiceFeature.Action.Start)
        store.receive(callEnded, timeout = 1.seconds)
        assertEquals(VoiceEngine.geminiLiveThinking, started.value.lastOrNull()?.engine)
        assertEquals(CallVoice.aoede, started.value.lastOrNull()?.voice)

        voiceEngine.set(VoiceEngine.geminiLive)
        callVoice.set(CallVoice.default)
        store.skipReceivedActions()
    }

    @Test fun theCallLogNamesTheVoice() = runTest {
        val shared = SpeechTestShared()
        shared.run {
            shared(VoiceSharedKeys.voiceEngine).set(VoiceEngine.geminiLive)
            shared(VoiceSharedKeys.callVoice).set(CallVoice.aoede)
        }
        val directory = Files.createTempDirectory("call-voice-").toFile()
        try {
            val date = DateClient.constant(Instant.EPOCH)
            val recorder = DependencyValues.withValues(DependencyValues.testing().update { this[DateClient] = date }) {
                VoiceCallLogRecorder(directory = directory)
            }
            val id = UUID.randomUUID()
            val store = TestStore(shared.run { VoiceFeature.State(server, session) }, VoiceFeature(), this) {
                this[SharedStore] = shared.store
                this[DateClient] = date
                this[UuidClient] = UuidClient { id }
                this[RealtimePreflightClient] = RealtimePreflightClient(verify = { _, _ -> })
                this[VoiceCallClient] = speechVoiceCall(start = { _, _ -> emptyFlow() })
                this[VoiceCallLogClient] = VoiceCallLogClient(recorder = recorder)
            }
            store.exhaustive = false
            store.withDependencies { shared(SharedKeys.geminiAPIKey).set("AIza-test") }

            store.send(VoiceFeature.Action.Start)
            store.receive({ it is VoiceFeature.Action.CallEnded }, timeout = 1.seconds)
            store.skipReceivedActions()
            val log = recorder.list().firstOrNull { it.id == id }
            assertNotNull(log)
            assertTrue(log!!.notes.any { it.kind == VoiceCallLog.Note.Kind.marker && it.text == "Voice: aoede" })

            val client = VoiceCallLogClient(recorder = recorder)
            assertEquals(listOf(id), client.list().map { it.id })
            client.delete(id)
            assertTrue(client.list().isEmpty())

            store.withDependencies { shared(VoiceSharedKeys.callVoice).set(CallVoice.default) }
        } finally {
            directory.deleteRecursively()
        }
    }

    // NetworkRetry sleeps between attempts; JVM tests resolve Clock's test value, so the retry needs an ImmediateClock.
    @Test fun previewSynthesizesWithGeminiTTSRetriesAndCachesOnDisk() = runBlocking {
      withDependenciesSuspending({ this[Clock] = ImmediateClock() }) {
        val directory = Files.createTempDirectory("voice-previews-").toFile()
        try {
            val cache = VoicePreviewCache(directory = directory)
            val requests = Locked(listOf<Request>())
            val playedBytes = Locked(listOf<ByteArray>())
            val failFirst = Locked(true)
            val samplePcm = ByteArray(48) { it.toByte() }
            val sampleBase64 = java.util.Base64.getEncoder().encodeToString(samplePcm)
            val ttsJson = """{"candidates":[{"content":{"parts":[{"inlineData":{"mimeType":"audio/L16;codec=pcm;rate=24000","data":"$sampleBase64"}}]}}]}""".toByteArray()

            val client = VoicePreviewClient.makeLive(
                cache = cache,
                send = { request ->
                    requests.update { it + request }
                    if (failFirst.withValue { false to it }) throw ConnectException("Connection refused")
                    VoiceHttpResponse(statusCode = 200, headers = Headers.headersOf(), body = ttsJson)
                },
                playAudio = { data -> playedBytes.update { it + data } },
            )

            val retryPolicy = RetryPolicy(maxAttempts = 2, baseDelay = Duration.ZERO, maxDelay = Duration.ZERO, retryWindow = 5.seconds, waitsForNetwork = false)
            NetworkRetry.policy.withValue(retryPolicy) {
                client.play(CallVoice.zephyr, VoiceProvider.gemini, "AIza-gemini")
            }
            assertEquals(2, requests.value.size)
            val geminiRequest = requests.value.last()
            assertEquals(VoicePreviewRequest.geminiTTSURL, geminiRequest.url.toString())
            assertEquals("AIza-gemini", geminiRequest.header("x-goog-api-key"))
            val bodyText = body(geminiRequest)
            assertTrue(bodyText.contains("Zephyr"))
            assertTrue(bodyText.contains("Ready when you are."))
            val cached = cache.load(CallVoice.zephyr, VoiceProvider.gemini)
            assertNotNull(cached)
            assertEquals(44 + samplePcm.size, cached!!.size)
            assertEquals("RIFF", cached.copyOfRange(0, 4).decodeToString())
            assertEquals(1, playedBytes.value.size)

            // Playing Zephyr again uses the on-disk cache without hitting the network.
            client.play(CallVoice.zephyr, VoiceProvider.gemini, "AIza-gemini")
            assertEquals("Cached clip is reused without another network request", 2, requests.value.size)
            assertEquals(2, playedBytes.value.size)

            // Ambiguous mid-flight failures must not retry a non-idempotent TTS POST.
            val interruptedClient = VoicePreviewClient.makeLive(
                cache = cache,
                send = { request ->
                    requests.update { it + request }
                    throw SocketException("Connection reset")
                },
                playAudio = {},
            )
            try {
                NetworkRetry.policy.withValue(retryPolicy) {
                    interruptedClient.play(CallVoice.aoede, VoiceProvider.gemini, "AIza-gemini")
                }
                fail("Expected VoicePreviewError.Failed")
            } catch (error: VoicePreviewError) {
                assertEquals(VoicePreviewError.Failed, error)
            }
            assertEquals("Ambiguous mid-flight failure is sent once and not retried", 3, requests.value.size)
        } finally {
            directory.deleteRecursively()
        }
      }
    }

    private fun body(request: Request): String = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
}
