package ai.opencode.feature.settings

import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.SharedStore
import ai.opencode.core.store.TestStore
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.voice.ServerVoiceClient
import ai.opencode.feature.voice.ServerVoiceModel
import ai.opencode.feature.voice.ServerVoiceModelsAnswer
import ai.opencode.feature.voice.ServerVoiceProvider
import ai.opencode.feature.voice.ServerVoiceSupport
import ai.opencode.feature.voice.VoiceEngine
import ai.opencode.feature.voice.VoiceKeyFingerprint
import ai.opencode.feature.voice.VoicePick
import ai.opencode.feature.voice.VoiceProviderOption
import ai.opencode.feature.voice.VoiceProviderState
import ai.opencode.feature.voice.VoiceReadiness
import ai.opencode.feature.voice.VoiceServerChoice
import ai.opencode.feature.voice.VoiceSharedKeys
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.ServerSharedKeys
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class VoiceProviderTestsSettings {
    @get:Rule val isolation = TestIsolationRule()

    private val server = OpenCodeServer(url = "http://127.0.0.1:4096", username = "opencode", password = "secret", name = "My Mac")
    private val studio = OpenCodeServer(url = "http://studio.local:4096", username = "opencode", password = "studio", name = "Studio")

    private fun SettingsTestShared.save(servers: List<OpenCodeServer>, choice: VoiceServerChoice = VoiceServerChoice.Automatic) {
        set(ServerSharedKeys.savedServers, servers)
        set(ServerSharedKeys.savedServer, server)
        set(VoiceSharedKeys.voiceServerChoice, choice)
    }

    private fun SettingsTestShared.savePhoneKey() {
        set(SharedKeys.geminiAPIKey, "AIza-phone")
        set(SharedKeys.verifiedVoiceKeyFingerprint, VoiceKeyFingerprint.make(key = "AIza-phone", model = VoiceEngine.geminiLive.modelID))
    }

    private fun SettingsTestShared.know(
        support: Map<String, ServerVoiceSupport> = emptyMap(),
        models: Map<String, ServerVoiceModelsAnswer> = emptyMap(),
    ) {
        set(VoiceSharedKeys.serverVoiceSupportByServer, support)
        set(VoiceSharedKeys.voiceModelsByServer, models)
    }

    @Test fun aLegacyConnectedPinBecomesTheConnectedServersOwn() = runTest {
        val shared = SettingsTestShared()
        shared.save(listOf(server, studio), choice = VoiceServerChoice.Connected)
        val store = TestStore(HomeSettingsFeature.State(server = server), HomeSettingsFeature(), this) {
            this[SharedStore] = shared.store
            this[ServerVoiceClient] = ServerVoiceClient(
                checkSupport = { requested ->
                    assertEquals(server, requested)
                    ServerVoiceSupport.supported
                },
                models = { throw AssertionError("A pick doesn't ask the models list") },
                createSession = { _, _ -> throw AssertionError("Unused") },
            )
        }
        store.send(HomeSettingsFeature.Action.CheckServerVoiceSupport)
        store.receive(HomeSettingsFeature.Action.ServerVoiceSupportLoaded(server.persistenceID, ServerVoiceSupport.supported))
        val choice = shared.get(VoiceSharedKeys.voiceServerChoice)
        assertEquals(VoiceServerChoice.of(server), choice)
        val pick = VoicePick.resolve(
            choice = choice,
            provider = ServerVoiceProvider.geminiLive,
            connected = studio,
            saved = listOf(server, studio),
            readiness = VoiceReadiness(),
        )
        assertEquals(VoicePick(VoiceProviderOption.Place.Server(server), ServerVoiceProvider.geminiLive, isAutomatic = false), pick)
        assertEquals(VoiceServerChoice.Automatic, VoiceServerChoice.Automatic.pinningConnected(server))
        store.finish()
    }

    @Test fun theRowNamesTheProviderItsPlaceAndItsState() {
        val shared = SettingsTestShared()
        shared.save(listOf(server, studio))
        val settings = VoiceSettingsFeature.State(server = server)
        shared.read {
            assertTrue(settings.showsProviderRow)
            assertEquals("Gemini 3.8 Live", settings.modelRowValue)
            assertEquals("Gemini Live on My Mac", settings.providerCatalog.active.name)
            assertEquals(VoiceProviderState.unknown, settings.providerCatalog.active.state)
        }

        shared.know(models = mapOf(server.persistenceID to ServerVoiceModelsAnswer.Listed(listOf(ServerVoiceModel(model = "gemini-3.8-live", provider = "google", available = true)))))
        shared.read {
            assertEquals("Gemini Live on My Mac", settings.providerCatalog.active.name)
            assertEquals(VoiceProviderState.ready, settings.providerCatalog.active.state)
        }

        shared.know(models = mapOf(server.persistenceID to ServerVoiceModelsAnswer.NoAnswer))
        shared.read {
            assertEquals("My Mac", settings.providerCatalog.active.name)
            assertEquals(VoiceProviderState.offline, settings.providerCatalog.active.state)
            assertEquals(VoiceProviderState.noKey, settings.providerCatalog.account.state)
        }

        shared.savePhoneKey()
        shared.read {
            assertEquals("Your Gemini API Key on This Phone", settings.providerCatalog.active.name)
            assertEquals(VoiceProviderState.ready, settings.providerCatalog.active.state)
            assertTrue(settings.providerCatalog.isAutomatic)
            assertEquals(listOf("My Mac"), settings.providerCatalog.unavailable.map { it.title })
        }
    }
}
