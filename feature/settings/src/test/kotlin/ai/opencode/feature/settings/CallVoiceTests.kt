package ai.opencode.feature.settings

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.TestClock
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.SharedStore
import ai.opencode.core.store.TestStore
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.settings.VoiceSettingsFeature.Action
import ai.opencode.feature.voice.CallVoice
import ai.opencode.feature.voice.RealtimePreflightClient
import ai.opencode.feature.voice.ServerVoiceProvider
import ai.opencode.feature.voice.VoiceEngine
import ai.opencode.feature.voice.VoiceKeyFingerprint
import ai.opencode.feature.voice.VoicePreviewClient
import ai.opencode.feature.voice.VoicePreviewError
import ai.opencode.feature.voice.VoiceProvider
import ai.opencode.feature.voice.VoiceServerChoice
import ai.opencode.feature.voice.VoiceSharedKeys
import ai.opencode.server.OpenCodeServer
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class CallVoiceTests {
    @get:Rule val isolation = TestIsolationRule()

    private val server = OpenCodeServer(url = "http://localhost:4096", username = "", password = "")

    @Test fun geminiVoicesResolveAcrossEngines() {
        assertEquals("Zephyr", CallVoicePicker.rowValue(CallVoice.zephyr, engine = VoiceEngine.geminiLive))
        assertEquals("Aoede", CallVoicePicker.rowValue(CallVoice.aoede, engine = VoiceEngine.geminiLiveThinking))
        assertEquals("Fenrir", CallVoicePicker.rowValue(CallVoice.fenrir, engine = VoiceEngine.geminiLive))
    }

    @Test fun keyRowTracksGeminiKeyAndVerificationState() = runTest {
        val clock = TestClock()
        val shared = SettingsTestShared()
        shared.set(SharedKeys.voiceModeEnabled, true)
        shared.set(VoiceSharedKeys.voiceEngine, VoiceEngine.geminiLive)
        shared.set(SharedKeys.geminiAPIKey, null)
        shared.set(SharedKeys.verifiedVoiceKeyFingerprint, null)
        shared.set(VoiceSharedKeys.voiceServerChoice, VoiceServerChoice.Phone)

        val store = TestStore(VoiceSettingsFeature.State(server = server), VoiceSettingsFeature(), this) {
            this[SharedStore] = shared.store
            this[Clock] = clock
            this[RealtimePreflightClient] = RealtimePreflightClient(verify = { _, _ -> })
        }

        store.withDependencies {
            assertEquals("Gemini 3.8 Live", store.state.modelRowValue)
            assertEquals("Gemini Key", store.state.keyRowTitle)
            assertEquals(VoiceKeyStatus.Missing, store.state.keyStatus)
            assertEquals("Missing", store.state.keyBadgeTitle)
        }

        store.send(Action.KeyRowTapped) { it.copy(isEditingKey = true) }
        store.send(Action.ApiKeyEdited("AIza-gemini-123"))
        assertEquals("AIza-gemini-123", shared.get(SharedKeys.geminiAPIKey))
        store.withDependencies {
            assertEquals("Gemini Key", store.state.keyRowTitle)
            assertEquals(VoiceKeyStatus.Saved, store.state.keyStatus)
            assertEquals("Saved", store.state.keyBadgeTitle)
        }

        val fp = VoiceKeyFingerprint.make(key = "AIza-gemini-123", model = VoiceEngine.geminiLive.modelID)
        clock.advance(800.milliseconds)
        store.receive(Action.KeyVerificationFinished("AIza-gemini-123", VoiceEngine.geminiLive.modelID, Result.success(fp)))
        assertEquals(fp, shared.get(SharedKeys.verifiedVoiceKeyFingerprint))
        store.withDependencies {
            assertEquals(VoiceKeyStatus.Verified, store.state.keyStatus)
            assertEquals("Verified", store.state.keyBadgeTitle)
        }

        store.send(Action.VoiceEngineChanged(VoiceEngine.geminiLiveThinking))
        assertEquals(VoiceEngine.geminiLiveThinking, shared.get(VoiceSharedKeys.voiceEngine))
        val fpThinking = VoiceKeyFingerprint.make(key = "AIza-gemini-123", model = VoiceEngine.geminiLiveThinking.modelID)
        clock.advance(800.milliseconds)
        store.receive(Action.KeyVerificationFinished("AIza-gemini-123", VoiceEngine.geminiLiveThinking.modelID, Result.success(fpThinking)))

        shared.set(VoiceSharedKeys.voiceServerChoice, VoiceServerChoice.Connected)
        shared.set(VoiceSharedKeys.serverVoiceProvider, ServerVoiceProvider.geminiLive)
        store.send(Action.RouteChanged) { it.copy(isEditingKey = false) }
        store.withDependencies {
            assertEquals("Key on Your Server", store.state.keyRowTitle)
            assertEquals("Gemini Live", store.state.keyBadgeTitle)
        }
        store.send(Action.KeyRowTapped)
        store.finish()
    }

    @Test fun previewRequiresAKeyPlaysOneAtATimeAndStopsOnTapOrDisappear() = runTest {
        val clock = TestClock()
        val played = Locked(listOf<Triple<CallVoice, VoiceProvider, String>>())
        val stopCount = Locked(0)
        val shared = SettingsTestShared()
        shared.set(SharedKeys.voiceModeEnabled, true)
        shared.set(VoiceSharedKeys.voiceEngine, VoiceEngine.geminiLive)
        shared.set(SharedKeys.geminiAPIKey, null)
        shared.set(SharedKeys.verifiedVoiceKeyFingerprint, null)

        val store = TestStore(VoiceSettingsFeature.State(), VoiceSettingsFeature(), this) {
            this[SharedStore] = shared.store
            this[Clock] = clock
            this[RealtimePreflightClient] = RealtimePreflightClient(verify = { _, _ -> })
            this[VoicePreviewClient] = VoicePreviewClient(
                play = { voice, provider, apiKey ->
                    played.update { it + Triple(voice, provider, apiKey) }
                    if (voice == CallVoice.fenrir) throw VoicePreviewError.Failed
                    clock.sleep(10.seconds)
                },
                stop = { stopCount.update { it + 1 } },
            )
        }

        store.withDependencies {
            assertFalse(store.state.canPreviewVoices)
            assertEquals("Add your Gemini key to preview voices", store.state.previewDisabledHint)
        }
        store.send(Action.PreviewVoiceTapped(CallVoice.zephyr))
        assertTrue(played.value.isEmpty())

        val previewKeyFingerprint = VoiceKeyFingerprint.make(key = "AIza-preview", model = VoiceEngine.geminiLive.modelID)
        store.send(Action.ApiKeyEdited("AIza-preview"))
        clock.advance(800.milliseconds)
        store.receive(Action.KeyVerificationFinished("AIza-preview", VoiceEngine.geminiLive.modelID, Result.success(previewKeyFingerprint)))
        store.withDependencies {
            assertTrue(store.state.canPreviewVoices)
            assertNull(store.state.previewDisabledHint)
        }

        store.send(Action.PreviewVoiceTapped(CallVoice.zephyr)) { it.copy(previewingVoice = CallVoice.zephyr) }
        store.send(Action.PreviewVoiceTapped(CallVoice.aoede)) { it.copy(previewingVoice = CallVoice.aoede) }
        testScheduler.runCurrent()
        assertEquals(listOf(CallVoice.zephyr, CallVoice.aoede), played.value.map { it.first })
        assertEquals(VoiceProvider.gemini, played.value.first().second)
        assertEquals("AIza-preview", played.value.first().third)

        store.send(Action.PreviewVoiceTapped(CallVoice.aoede)) { it.copy(previewingVoice = null) }
        testScheduler.runCurrent()
        assertEquals(1, stopCount.value)

        store.send(Action.PreviewVoiceTapped(CallVoice.puck)) { it.copy(previewingVoice = CallVoice.puck) }
        store.send(Action.VoicePickerDisappeared) { it.copy(previewingVoice = null) }
        testScheduler.runCurrent()
        assertEquals(2, stopCount.value)

        store.send(Action.PreviewVoiceTapped(CallVoice.fenrir)) { it.copy(previewingVoice = CallVoice.fenrir) }
        store.receive(Action.VoicePreviewFailed(CallVoice.fenrir)) { it.copy(previewingVoice = null, previewError = "Couldn’t play preview") }
        store.finish()
    }
}
