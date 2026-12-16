package ai.opencode.feature.settings

import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.voice.ServerVoiceProvider
import ai.opencode.feature.voice.VoiceEngine
import ai.opencode.feature.voice.VoiceKeySource
import ai.opencode.feature.voice.VoiceProvider
import ai.opencode.feature.voice.VoiceServerChoice
import ai.opencode.feature.voice.VoiceSharedKeys
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class VoiceRoutingBaselineTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test fun phoneChoiceUsesGeminiPhoneKeyAcrossEngineChoices() {
        val shared = SettingsTestShared()
        val state = VoiceSettingsFeature.State()
        shared.set(VoiceSharedKeys.voiceServerChoice, VoiceServerChoice.Phone)
        shared.set(SharedKeys.geminiAPIKey, "AIza-baseline")
        for (engine in VoiceEngine.allCases) {
            shared.set(VoiceSharedKeys.voiceEngine, engine)
            shared.set(VoiceSharedKeys.serverVoiceProvider, ServerVoiceProvider.geminiLive)
            shared.read {
                assertEquals(VoiceKeySource.Phone(VoiceProvider.gemini), state.keySource)
                assertEquals("Gemini Key", state.keyRowTitle)
            }
        }
    }
}
