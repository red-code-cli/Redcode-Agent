package ai.opencode.feature.settings

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.TestClock
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.SharedStore
import ai.opencode.core.store.TestStore
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.voice.ServerVoiceClient
import ai.opencode.feature.voice.ServerVoiceModel
import ai.opencode.feature.voice.ServerVoiceModelsAnswer
import ai.opencode.feature.voice.ServerVoiceSupport
import ai.opencode.feature.voice.VoiceEngine
import ai.opencode.feature.voice.VoiceKeyFingerprint
import ai.opencode.feature.voice.VoiceKeySource
import ai.opencode.feature.voice.VoiceProvider
import ai.opencode.feature.voice.VoiceProviderState
import ai.opencode.feature.voice.VoiceRoute
import ai.opencode.feature.voice.VoiceServerChoice
import ai.opencode.feature.voice.VoiceSharedKeys
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.ServerSharedKeys
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

class VoiceServerPickerTests {
    @get:Rule val isolation = TestIsolationRule()

    private val server = OpenCodeServer(url = "http://127.0.0.1:4096", username = "opencode", password = "secret", name = "My Mac")
    private val studio = OpenCodeServer(url = "http://studio.local:4096", username = "opencode", password = "studio", name = "Studio")
    private val otherBox = OpenCodeServer(url = "http://other.local:4096", username = "opencode", password = "other", name = "Other Box")
    private val oldBox = OpenCodeServer(url = "http://old.local:4096", username = "opencode", password = "old", name = "Old Box")
    private val geminiLive = ServerVoiceModel(model = "gemini-3.8-live", provider = "google", available = true)
    private val keyless = ServerVoiceModel(model = "gemini-3.8-live", provider = "google", available = false)

    private fun SettingsTestShared.save(servers: List<OpenCodeServer>, choice: VoiceServerChoice = VoiceServerChoice.Automatic) {
        set(ServerSharedKeys.savedServers, servers)
        set(ServerSharedKeys.savedServer, server)
        set(VoiceSharedKeys.voiceServerChoice, choice)
    }

    private fun SettingsTestShared.setSupport(support: Map<String, ServerVoiceSupport>) =
        set(VoiceSharedKeys.serverVoiceSupportByServer, support)

    private fun SettingsTestShared.savePhoneKey() {
        set(SharedKeys.geminiAPIKey, "AIza-phone")
        set(SharedKeys.verifiedVoiceKeyFingerprint, VoiceKeyFingerprint.make(key = "AIza-phone", model = VoiceEngine.geminiLive.modelID))
    }

    private fun serverVoice(models: suspend (OpenCodeServer) -> List<ServerVoiceModel>?) = ServerVoiceClient(
        checkSupport = { throw AssertionError("Unused") },
        models = models,
        createSession = { _, _ -> throw AssertionError("Unused") },
    )

    @Test fun settingsAsksTheConnectedServerAndTheProviderPageAsksTheOthers() = runTest {
        val shared = SettingsTestShared()
        shared.save(listOf(server, studio, otherBox, oldBox))
        val clock = TestClock()
        val asked = Locked(listOf<String>())
        val order = listOf(server, studio, otherBox, oldBox).map { it.persistenceID }
        val store = TestStore(VoiceSettingsFeature.State(server = server), VoiceSettingsFeature(), this) {
            this[SharedStore] = shared.store
            this[Clock] = clock
            this[ServerVoiceClient] = serverVoice { requested ->
                asked.update { it + requested.persistenceID }
                clock.sleep(((order.indexOf(requested.persistenceID).takeIf { it >= 0 } ?: 0) + 1).seconds)
                when (requested.persistenceID) {
                    server.persistenceID -> listOf(geminiLive)
                    studio.persistenceID -> listOf(geminiLive)
                    otherBox.persistenceID -> listOf(keyless)
                    else -> emptyList()
                }
            }
        }
        store.withDependencies {
            assertTrue(store.state.providerCatalog.others.isEmpty())
            assertTrue(store.state.providerCatalog.unavailable.isEmpty())
        }

        store.send(VoiceSettingsFeature.Action.Task)
        clock.advance(1.seconds)
        store.receive(VoiceSettingsFeature.Action.VoiceModelsLoaded(server.persistenceID, 0, ServerVoiceModelsAnswer.Listed(listOf(geminiLive))))
        clock.advance(10.seconds)
        assertEquals(listOf(server.persistenceID), asked.value)

        store.send(VoiceSettingsFeature.Action.ProviderPageAppeared)
        clock.advance(2.seconds)
        store.receive(VoiceSettingsFeature.Action.VoiceModelsLoaded(studio.persistenceID, 0, ServerVoiceModelsAnswer.Listed(listOf(geminiLive))))
        clock.advance(1.seconds)
        store.receive(VoiceSettingsFeature.Action.VoiceModelsLoaded(otherBox.persistenceID, 0, ServerVoiceModelsAnswer.Listed(listOf(keyless))))
        clock.advance(1.seconds)
        store.receive(VoiceSettingsFeature.Action.VoiceModelsLoaded(oldBox.persistenceID, 0, ServerVoiceModelsAnswer.Listed(emptyList())))
        assertEquals(order.sorted(), asked.value.sorted())
        store.withDependencies {
            val catalog = store.state.providerCatalog
            assertEquals("Gemini Live on My Mac", catalog.active.name)
            assertEquals(VoiceProviderState.ready, catalog.active.state)
            assertTrue(catalog.isAutomatic)
            assertEquals(listOf("Gemini Live on Studio"), catalog.others.map { it.name })
            assertEquals(listOf("Other Box", "Old Box"), catalog.unavailable.map { it.title })
        }
        store.finish()
    }

    @Test fun aPickBrokersAndAStaleOneChoosesAutomatically() {
        val shared = SettingsTestShared()
        shared.save(listOf(server, studio), choice = VoiceServerChoice.of(studio))
        val settings = VoiceSettingsFeature.State(server = server)
        shared.read {
            assertTrue(settings.broker.isEnabled && settings.broker.server == studio && !settings.broker.isAutomatic)
            assertEquals("Studio", settings.providerCatalog.active.placeName)
            assertFalse(settings.providerCatalog.isAutomatic)
        }

        shared.set(VoiceSharedKeys.voiceServerChoice, VoiceServerChoice.Phone)
        shared.read {
            assertTrue(!settings.broker.isEnabled && settings.broker.server == null)
            assertEquals("Your Gemini API Key on This Phone", settings.providerCatalog.active.name)
            assertEquals(VoiceProviderState.noKey, settings.providerCatalog.active.state)
        }
    }

    @Test fun thisPhoneUsesThePhonesGeminiKey() {
        val shared = SettingsTestShared()
        shared.save(listOf(server, studio), choice = VoiceServerChoice.Phone)
        shared.setSupport(mapOf(server.persistenceID to ServerVoiceSupport.supported, studio.persistenceID to ServerVoiceSupport.supported))
        shared.set(SharedKeys.voiceModeEnabled, true)
        shared.read {
            assertEquals(
                VoiceRoute.Unavailable(VoiceRoute.Reason.MissingPhoneKey(VoiceEngine.geminiLive)),
                VoiceSettingsFeature.State(server = server).route,
            )
        }

        shared.savePhoneKey()
        shared.read {
            val settings = VoiceSettingsFeature.State(server = server)
            assertEquals(VoiceRoute.PhoneKey(VoiceEngine.geminiLive), settings.route)
            assertEquals(VoiceKeySource.Phone(VoiceProvider.gemini), settings.keySource)
        }
    }
}
