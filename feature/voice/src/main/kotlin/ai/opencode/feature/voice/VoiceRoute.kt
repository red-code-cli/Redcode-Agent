package ai.opencode.feature.voice

import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.shared
import ai.opencode.core.strings.localized
import ai.opencode.feature.voice.phonecontrol.PhoneControlToolRegistry
import ai.opencode.server.OpenCodeServer

/** The only precedence table for a new call. Never contains a phone key. */
sealed interface VoiceRoute {
    data class Server(val server: ServerRoute, override val engine: VoiceEngine? = VoiceEngine.geminiLive) : VoiceRoute
    data class PhoneKey(override val engine: VoiceEngine) : VoiceRoute
    data class Unavailable(val reason: Reason) : VoiceRoute {
        override val engine: VoiceEngine? get() = null
    }

    /** Named `ServerRoute`: Kotlin can't nest it beside the `Server` case. */
    sealed interface ServerRoute {
        data object GeminiLive : ServerRoute
    }

    sealed interface Reason {
        data class MissingPhoneKey(val engine: VoiceEngine) : Reason
        data object ServerUnsupported : Reason

        val message: String
            get() = when (this) {
                is MissingPhoneKey -> "Add your ${engine.provider.displayName} API key in Settings to use Voice."
                ServerUnsupported -> ServerVoiceError.unsupportedServerNotice
            }
    }

    val isAvailable: Boolean get() = this !is Unavailable

    val isServer: Boolean get() = this is Server

    val warmsPhoneConnection: Boolean get() = false
    val usesBrokerDelegator: Boolean get() = false
    val sendsContextDelta: Boolean get() = this is Server || this is PhoneKey

    val engine: VoiceEngine?

    val logEngine: String get() = engine?.rawValue ?: if (this is Server) "gemini-live" else "unavailable"
    val provider: ServerVoiceProvider get() = ServerVoiceProvider.geminiLive
    val modelID: String get() = engine?.modelID ?: GeminiLiveSessionConfig.defaultModel

    val keySource: VoiceKeySource
        get() = when (this) {
            is Server -> VoiceKeySource.Server(providerName = "Gemini Live")
            is Unavailable -> when (val reason = reason) {
                Reason.ServerUnsupported -> VoiceKeySource.Server(providerName = "Gemini Live")
                is Reason.MissingPhoneKey -> VoiceKeySource.Phone(reason.engine.provider)
            }
            is PhoneKey -> VoiceKeySource.Phone(engine.provider)
        }

    fun sessionConfig(
        voice: CallVoice,
        context: VoiceInstructions.Context,
        isAtEar: Boolean,
        server: OpenCodeServer,
        delegation: LiveDelegation = LiveDelegation.client,
        unboundSpeechUsesInstructions: Boolean = false,
    ): RealtimeSessionConfig = RealtimeSessionConfig(
        engine = engine ?: VoiceEngine.geminiLive,
        model = modelID,
        voice = voice,
        instructions = VoiceInstructions.build(context, route = this),
        tools = (VoiceInstructions.tools + PhoneControlToolRegistry.redcodeAgentTool + PhoneControlToolRegistry.activeTools()).distinctBy { it.name },
        isAtEar = isAtEar,
        serverVoice = if (isServer) server else null,
        provider = provider,
        liveDelegation = delegation,
        unboundSpeechUsesInstructions = unboundSpeechUsesInstructions,
        geminiThinkingLevel = runCatching { shared(SharedKeys.geminiThinkingLevel).value }.getOrDefault("low"),
    )

    companion object {
        val serverGeminiLive: VoiceRoute = Server(ServerRoute.GeminiLive, VoiceEngine.geminiLive)

        fun resolve(
            selectedEngine: VoiceEngine,
            serverVoiceEnabled: Boolean,
            serverVoiceProvider: ServerVoiceProvider,
            serverVoiceSupport: ServerVoiceSupport,
            hasGeminiKey: Boolean,
            fallsBackToPhoneKey: Boolean = true,
        ): VoiceRoute {
            if (serverVoiceEnabled && serverVoiceProvider == ServerVoiceProvider.geminiLive &&
                serverVoiceSupport != ServerVoiceSupport.unsupported
            ) {
                return Server(ServerRoute.GeminiLive, selectedEngine)
            }
            if (serverVoiceEnabled && !fallsBackToPhoneKey) return Unavailable(Reason.ServerUnsupported)
            return if (hasGeminiKey) PhoneKey(selectedEngine) else Unavailable(Reason.MissingPhoneKey(selectedEngine))
        }
    }
}

sealed interface VoiceKeySource {
    data class Phone(val provider: VoiceProvider) : VoiceKeySource
    data class Server(val providerName: String) : VoiceKeySource
    data object OpenCode : VoiceKeySource

    val rowTitle: String
        get() = when (this) {
            is Phone -> provider.keyRowTitle
            is Server, OpenCode -> localized(R.string.voice_key_source_server_row_title)
        }

    /** Settings › Voice's footer: whose key, or which workspace, pays for calls. */
    val footer: String
        get() = when (this) {
            is Phone -> localized(R.string.voice_key_source_phone_footer)
            is Server -> localized(R.string.voice_key_source_server_footer, providerName)
            OpenCode -> localized(R.string.voice_key_source_opencode_footer)
        }

    val isPhoneKey: Boolean get() = this is Phone
}

class VoiceBroker(
    choice: VoiceServerChoice,
    provider: ServerVoiceProvider = ServerVoiceProvider.geminiLive,
    connected: OpenCodeServer?,
    saved: List<OpenCodeServer>,
    readiness: VoiceReadiness = VoiceReadiness(),
) {
    val isEnabled: Boolean
    val server: OpenCodeServer?
    val isAutomatic: Boolean
    val provider: ServerVoiceProvider

    init {
        val pick = VoicePick.resolve(choice, provider, connected, saved, readiness)
        if (pick.place == VoiceProviderOption.Place.Phone) {
            isEnabled = false
            server = null
        } else {
            isEnabled = true
            server = pick.server ?: connected
        }
        isAutomatic = pick.isAutomatic
        this.provider = pick.provider
    }

    companion object {
        fun resolve(
            choice: VoiceServerChoice,
            provider: ServerVoiceProvider = ServerVoiceProvider.geminiLive,
            connected: OpenCodeServer?,
            saved: List<OpenCodeServer>,
            answers: Map<String, ServerVoiceModelsAnswer>,
            support: Map<String, ServerVoiceSupport>,
            hasGeminiKey: Boolean,
            engine: VoiceEngine,
        ): Pair<VoiceBroker, VoiceReadiness> {
            val readiness = VoiceReadiness(answers = answers, support = support, hasPhoneKey = hasGeminiKey, engine = engine)
            val broker = VoiceBroker(choice, provider, connected, saved, readiness)
            return broker to readiness
        }
    }

    fun support(supportByServer: Map<String, ServerVoiceSupport>): ServerVoiceSupport =
        server?.let { supportByServer[it.persistenceID] } ?: ServerVoiceSupport.unknown

    fun route(engine: VoiceEngine, support: ServerVoiceSupport, hasGeminiKey: Boolean): VoiceRoute =
        VoiceRoute.resolve(
            selectedEngine = engine,
            serverVoiceEnabled = isEnabled,
            serverVoiceProvider = provider,
            serverVoiceSupport = support,
            hasGeminiKey = hasGeminiKey,
            fallsBackToPhoneKey = !isEnabled || isAutomatic,
        )

    override fun equals(other: Any?): Boolean =
        other is VoiceBroker && other.isEnabled == isEnabled && other.server == server &&
            other.isAutomatic == isAutomatic && other.provider == provider

    override fun hashCode(): Int = listOf(isEnabled, server, isAutomatic, provider).hashCode()
    override fun toString(): String =
        "VoiceBroker(isEnabled=$isEnabled, server=${server?.persistenceID?.let { "set" }}, isAutomatic=$isAutomatic, provider=$provider)"
}
