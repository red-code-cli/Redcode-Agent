package ai.opencode.feature.session

import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.shared
import ai.opencode.feature.session.SessionFeature.State
import ai.opencode.feature.session.SessionTestSupport.Harness
import ai.opencode.feature.session.SessionTestSupport.distantPast
import ai.opencode.feature.session.SessionTestSupport.sessionTest
import ai.opencode.feature.voice.ServerVoiceProvider
import ai.opencode.feature.voice.ServerVoiceSupport
import ai.opencode.feature.voice.VoiceEngine
import ai.opencode.feature.voice.VoiceRoute
import ai.opencode.feature.voice.VoiceServerChoice
import ai.opencode.feature.voice.VoiceSharedKeys
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceRouteTestsSession {
    private val server = OpenCodeServer(url = "http://localhost:4096", username = "", password = "")
    private val session = OpenCodeSession(id = "route", serverTitle = "Routing", projectID = "p", directory = "/project", updatedAt = distantPast)

    private fun Harness.preserveSettings() = state {
        shared(SharedKeys.voiceModeEnabled).set(true)
        shared(VoiceSharedKeys.voiceEngine).set(VoiceEngine.geminiLive)
        shared(SharedKeys.geminiAPIKey).set(null)
        shared(VoiceSharedKeys.serverVoiceProvider).set(ServerVoiceProvider.geminiLive)
        shared(VoiceSharedKeys.serverVoiceSupportByServer).set(emptyMap())
    }

    private fun Harness.isVoiceAvailable(): Boolean = state { State.session(server = server, session = session).isVoiceAvailable }

    @Test fun phoneKeyWorksWhenPhoneProviderIsChosen() = sessionTest { h ->
        h.preserveSettings()
        h.state {
            shared(VoiceSharedKeys.voiceServerChoice).set(VoiceServerChoice.Phone)
            shared(VoiceSharedKeys.serverVoiceProvider).set(ServerVoiceProvider.geminiLive)
        }
        assertFalse(h.isVoiceAvailable())

        h.state { shared(SharedKeys.geminiAPIKey).set("AIza-phone") }
        val detail = h.state { State.session(server = server, session = session) }
        assertTrue(h.state { detail.isVoiceAvailable })
        assertEquals(VoiceRoute.PhoneKey(VoiceEngine.geminiLive), h.state { detail.voiceRoute })
    }

    @Test fun unsupportedServerFallsBackToPhoneGeminiKey() = sessionTest { h ->
        h.preserveSettings()
        h.state {
            shared(VoiceSharedKeys.serverVoiceSupportByServer).set(mapOf(server.persistenceID to ServerVoiceSupport.unsupported))
            shared(SharedKeys.geminiAPIKey).set("AIza-test")
        }
        assertTrue(h.isVoiceAvailable())
    }
}
