package ai.opencode.core.sharing

import ai.opencode.core.R
import ai.opencode.core.strings.localized
import androidx.annotation.StringRes
import java.time.Instant
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/** Keys whose values are server or voice types live with those types. */
object SharedKeys {
    /**
     * When the app last went to the background, cleared once it's back. A long enough gap opens a
     * new session (`HomeFeature.newSessionAfterAway`), even when the system ended the app meanwhile.
     */
    val appLeftAt = SharedKey<Instant?>(
        id = "app-left-at",
        default = null,
        serializer = InstantSerializer.nullable,
        storage = SharedStorageKind.AppStorage,
    )

    /** Whether an iPad-wide window shows the sessions sidebar (large-screen Android: list-detail pane). On by default. */
    val sidebarShown = SharedKey.appStorage("sidebar-shown", true)

    /**
     * Whether the Return key sends the message (`true`) or inserts a new line (`false`, default).
     * On a hardware keyboard, Ctrl/Cmd-Enter always sends and Shift-Enter always inserts a new line.
     */
    val returnKeySends = SharedKey.appStorage("return-key-sends", false)
    val sendVoiceAsAudio = SharedKey.appStorage("send-voice-as-audio", false)

    /** Settings › Sessions › Show Thinking: the transcript shows the model's thoughts. Off by default. */
    val showThinking = SharedKey.appStorage("show-thinking", false)

    /** Settings › Sessions › Verbosity. [TranscriptVerbosity.Low] by default. */
    val transcriptVerbosity = SharedKey.appStorage("transcript-verbosity", TranscriptVerbosity.Low)

    /** Settings › Sessions › Dictation: the composer shows the mic. On by default. */
    val dictation = SharedKey.appStorage("dictation", true)

    /** The file viewer's Wrap Lines choice, kept across files and launches. Off by default. */
    val fileViewerWrapsLines = SharedKey.appStorage("file-viewer-wraps-lines", false)

    /** Voice Mode switch in Settings › Voice. On by default for Gemini Live. */
    val voiceModeEnabled = SharedKey.appStorage("voice-mode-enabled", true)

    /** Developer Mode: upload voice calls and traces to the log server. Off by default. Keeps the voice-only switch's key. */
    val developerMode = SharedKey.appStorage("voice-call-uploads", false)

    /** Demo Mode: voice calls play as media so a recording captures them. Off by default. */
    val voiceDemoMode = SharedKey.appStorage("voice-demo-mode", false)

    /** Raise to Talk: raising the phone to your ear on a session starts an earpiece call. On by default. */
    val raiseToTalk = SharedKey.appStorage("raise-to-talk", true)

    /** Settings › Sessions › Agent Selection: the composer shows the agent and sends with the one picked. On by default. */
    val agentSelection = SharedKey.appStorage("agent-selection", true)

    /** Agent Selection: the agent new sessions start with (an agent ID); empty is the server's default. */
    val defaultAgentID = SharedKey.appStorage("default-agent", "")

    /** Whether the one-time migration moving saved voice engines to Gemini Live has run on this install. */
    val voiceEngineMigratedToGPTLive = SharedKey.appStorage("voice-engine-migrated-to-gpt-live", false)
    val voiceEngineMigratedToGeminiLive = SharedKey.appStorage("voice-engine-migrated-to-gemini-live", false)

    /** Thinking effort level used when Gemini 3.8 Live Extended Thinking is active (`low`, `medium`, `high`). */
    val geminiThinkingLevel = SharedKey.appStorage("gemini-thinking-level", "low")

    /** Whether the OpenCode Console sign-in earlier builds kept has been deleted (no-op on Android; kept for parity). */
    val consoleSignInRemoved = SharedKey.appStorage("console-sign-in-removed", false)

    /** Google Gemini API key for direct Gemini Live voice calls; never sent to the Redcode server. */
    val geminiAPIKey = SharedKey.keychain<String?>("gemini-api-key", null)

    /** Durable DataStore fallback mirror for Gemini API key if Android Keystore resets across updates/OEMs. */
    val geminiAPIKeyBackup = SharedKey.appStorage<String?>("gemini-api-key-backup", null)

    /** Legacy keys retained only for one-time migration compatibility. */
    val openAIAPIKey = SharedKey.keychain<String?>("openai-api-key", null)

    /** Legacy key retained only for one-time migration compatibility. */
    val xaiAPIKey = SharedKey.keychain<String?>("xai-api-key", null)

    /** The random key that owns this phone's uploaded voice calls; whoever has it can view them. Made on first upload. */
    val developerModeOwner = SharedKey.keychain<String?>("voice-call-upload-owner", null)

    /**
     * SHA-256 fingerprint of the last voice key and model accepted by the preflight. Not a
     * credential; only avoids redundant checks. Keeps its OpenAI-only file name.
     */
    val verifiedVoiceKeyFingerprint = SharedKey.fileStorage<String?>(FileDirectory.Caches, "verified-openai-key.json", null)

    /** Starred models pinned to the top of the model picker. */
    val favoriteModelIDs = SharedKey.fileStorage<Set<String>>(FileDirectory.Documents, "favorite-models.json", emptySet())

    val manuallyUnreadSessionKeys =
        SharedKey.fileStorage<Set<String>>(FileDirectory.Documents, "manually-unread-sessions.json", emptySet())

    /** Phone-local, server-scoped (`serverID|sessionID`) like pins: muted sessions never reach Catch Up or an unread badge. */
    val mutedSessionKeys = SharedKey.fileStorage<Set<String>>(FileDirectory.Documents, "muted-sessions.json", emptySet())

    /** Phone-local, server-scoped (`serverID|sessionID`) like pins: hidden sessions leave the drawer's list but still turn up in search. */
    val hiddenSessionKeys = SharedKey.fileStorage<Set<String>>(FileDirectory.Documents, "hidden-sessions.json", emptySet())

    val initializedInboxServerIDs =
        SharedKey.fileStorage<Set<String>>(FileDirectory.Documents, "initialized-inbox-servers.json", emptySet())

    /** Servers (by persistence ID) whose upload route is missing this launch. In memory only. */
    val uploadUnsupportedServerIDs = SharedKey.inMemory<Set<String>>("upload-unsupported-servers", emptySet())

    val sessionReadDates = SharedKey(
        id = "session-read-dates.json",
        default = emptyMap(),
        serializer = MapSerializer(String.serializer(), InstantSerializer),
        storage = SharedStorageKind.File(FileDirectory.Documents),
    )

    /** Last root chat opened on each server. The transcript cache provides its first frame while the server revalidates. */
    val lastViewedSessionIDs =
        SharedKey.fileStorage<Map<String, String>>(FileDirectory.Documents, "last-viewed-sessions.json", emptyMap())

    /** Remembered reasoning variant per model (`model.id` → variant), restored when picking that model again. */
    val modelVariants = SharedKey.fileStorage<Map<String, String>>(FileDirectory.Documents, "model-variants.json", emptyMap())

    /** Pinned sessions. */
    val pinnedSessionKeys = SharedKey.fileStorage<List<String>>(FileDirectory.Documents, "followed-sessions.json", emptyList())

    /** Recently picked models (`model.id`), most recent first. */
    val recentModelIDs = SharedKey.fileStorage<List<String>>(FileDirectory.Documents, "recent-models.json", emptyList())

    /** Sessions opened and not closed since, the last opened first, keyed as the pins are. */
    val openSessionKeys = SharedKey.fileStorage<List<String>>(FileDirectory.Documents, "open-sessions.json", emptyList())

    /** The drawer keeps opened sessions in an Open section. */
    val sessionListShowsOpen = SharedKey.appStorage("session-list-shows-open", true)

    val sessionListGrouping = SharedKey.appStorage("session-list-grouping", SessionListGrouping.None)

    /** The saved servers (by `persistenceID`) whose sessions the drawer leaves out while another is in use. */
    val sessionListHiddenServerIDs = SharedKey.appStorage<Set<String>>("session-list-hidden-servers", emptySet())

    /** In-memory 10-tap unlock for Developer settings (hidden by default on launch). */
    val developerUnlocked = SharedKey.inMemory("developer-settings-unlocked", false)

    /** In-memory 10-tap unlock for Server address/loopback & Add Server options (hidden as Redcode Health by default). */
    val serverAccessUnlocked = SharedKey.inMemory("server-access-unlocked", false)
}

/** How the drawer groups the sessions under Pinned and Open. */
@Serializable
enum class SessionListGrouping(@StringRes private val titleRes: Int) {
    @SerialName("none") None(R.string.core_session_list_grouping_none_title),
    @SerialName("date") Date(R.string.core_session_list_grouping_date_title),
    @SerialName("project") Project(R.string.core_session_list_grouping_project_title),
    ;

    val title: String get() = localized(titleRes)
}

/** ISO-8601 instants, for keys that store dates. */
object InstantSerializer : KSerializer<Instant> {
    override val descriptor = PrimitiveSerialDescriptor("Instant", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: Instant) = encoder.encodeString(value.toString())
    override fun deserialize(decoder: Decoder): Instant = Instant.parse(decoder.decodeString())
}
