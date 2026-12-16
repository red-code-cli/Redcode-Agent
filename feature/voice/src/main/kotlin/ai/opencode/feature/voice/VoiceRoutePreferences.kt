package ai.opencode.feature.voice

import ai.opencode.core.sharing.Shared
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.shared
import ai.opencode.server.OpenCodeServer

/**
 * Shared settings read by Home's call entry points, without loading a session.
 */
data class VoiceRoutePreferences(
    val enabled: Shared<Boolean> = shared(SharedKeys.voiceModeEnabled),
    val engine: Shared<VoiceEngine> = shared(VoiceSharedKeys.voiceEngine),
    val geminiKey: Shared<String?> = shared(SharedKeys.geminiAPIKey),
    val provider: Shared<ServerVoiceProvider> = shared(VoiceSharedKeys.serverVoiceProvider),
    val voiceServer: Shared<VoiceServerChoice> = shared(VoiceSharedKeys.voiceServerChoice),
    val support: Shared<Map<String, ServerVoiceSupport>> = shared(VoiceSharedKeys.serverVoiceSupportByServer),
    val voiceModels: Shared<Map<String, ServerVoiceModelsAnswer>> = shared(VoiceSharedKeys.voiceModelsByServer),
) {
    fun route(server: OpenCodeServer): VoiceRoute {
        val hasGeminiKey = !(geminiKey.value ?: "").trim().isEmpty()
        val (broker, _) = VoiceBroker.resolve(
            choice = voiceServer.value,
            provider = provider.value,
            connected = server,
            saved = VoiceFeature.savedServers,
            answers = voiceModels.value,
            support = support.value,
            hasGeminiKey = hasGeminiKey,
            engine = engine.value,
        )
        return broker.route(
            engine = engine.value,
            support = broker.support(support.value),
            hasGeminiKey = hasGeminiKey,
        )
    }

    fun isAvailable(server: OpenCodeServer): Boolean {
        if (VoiceLabFlags.isEnabled || VoiceLabFlags.hasStandInServer || VoiceLabFlags.labAPIKey != null) return true
        return enabled.value && route(server).isAvailable
    }
}
