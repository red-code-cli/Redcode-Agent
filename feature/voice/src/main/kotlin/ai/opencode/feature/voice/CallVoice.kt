package ai.opencode.feature.voice

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.strings.localized
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeTransport
import ai.opencode.server.retry.NetworkRetry
import ai.opencode.server.retry.RequestIdempotency
import ai.opencode.server.retry.TransportFailure
import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin

/**
 * Prebuilt voices for Gemini Live (`BidiGenerateContent` `prebuiltVoiceConfig`).
 * Changing the voice applies to the next call.
 */
@Suppress("EnumEntryName")
@Serializable(with = CallVoice.Serializer::class)
enum class CallVoice {
    zephyr, aoede, puck, charon, kore, fenrir, leda, orus;

    val rawValue: String get() = name
    val id: CallVoice get() = this

    val title: String get() = name.replaceFirstChar(Char::uppercaseChar)

    /** Official Gemini prebuilt voice name (`Zephyr`, `Aoede`, …). */
    val geminiVoiceName: String get() = title

    /** Expressive character note shown under the voice name. */
    val accent: String?
        get() = when (this) {
            zephyr -> localized(R.string.voice_gemini_style_bright)
            aoede -> localized(R.string.voice_gemini_style_light)
            puck -> localized(R.string.voice_gemini_style_cheerful)
            charon -> localized(R.string.voice_gemini_style_informative)
            kore -> localized(R.string.voice_gemini_style_firm)
            fenrir -> localized(R.string.voice_gemini_style_excited)
            leda -> localized(R.string.voice_gemini_style_youthful)
            orus -> localized(R.string.voice_gemini_style_steady)
        }

    val provider: VoiceProvider get() = VoiceProvider.gemini

    fun isSupported(@Suppress("UNUSED_PARAMETER") engine: VoiceEngine): Boolean = true

    fun resolved(engine: VoiceEngine): CallVoice = if (isSupported(engine)) this else fallback(engine)

    /** Short fixed sample spoken when previewing a voice in Settings › Voice. */
    val previewPrompt: String get() = "Hi, I’m $title. Ready when you are."

    object Serializer : kotlinx.serialization.KSerializer<CallVoice> {
        override val descriptor = kotlinx.serialization.descriptors.PrimitiveSerialDescriptor(
            "CallVoice",
            kotlinx.serialization.descriptors.PrimitiveKind.STRING,
        )
        override fun serialize(encoder: kotlinx.serialization.encoding.Encoder, value: CallVoice) =
            encoder.encodeString(value.rawValue)

        override fun deserialize(decoder: kotlinx.serialization.encoding.Decoder): CallVoice {
            val raw = runCatching { decoder.decodeString() }.getOrDefault("")
            return ofRawValue(raw) ?: default
        }
    }

    companion object {
        val default = zephyr

        val allCases: List<CallVoice> get() = entries

        fun supported(engine: VoiceEngine): List<CallVoice> = entries.filter { it.isSupported(engine) }

        fun fallback(@Suppress("UNUSED_PARAMETER") engine: VoiceEngine): CallVoice = default

        fun ofRawValue(rawValue: String): CallVoice? = entries.firstOrNull { it.name.equals(rawValue, ignoreCase = true) }
    }
}

sealed class VoicePreviewError : Exception("Couldn’t play preview") {
    data object MissingAPIKey : VoicePreviewError()

    data object Failed : VoicePreviewError()

    val errorDescription: String get() = localized(R.string.voice_preview_error)

    override fun fillInStackTrace(): Throwable = this
}

/**
 * Builds the TTS synthesis request for Gemini Live prebuilt voices via Gemini's audio output API
 * (`POST https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash-preview-tts:generateContent`),
 * converting the returned 24 kHz PCM16 audio into a standard WAV clip for playback & caching.
 */
object VoicePreviewRequest {
    const val geminiTTSURL =
        "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash-preview-tts:generateContent"

    /** Applied by the client that sends it. */
    const val timeoutSeconds = 15L

    private val encoder = kotlinx.serialization.json.Json { encodeDefaults = true }

    fun make(voice: CallVoice, @Suppress("UNUSED_PARAMETER") provider: VoiceProvider, apiKey: String): Request {
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isEmpty()) throw VoicePreviewError.MissingAPIKey
        val payload = RealtimeJSONs.obj(
            "contents" to RealtimeJSONs.array(
                listOf(
                    RealtimeJSONs.obj(
                        "parts" to RealtimeJSONs.array(
                            listOf(RealtimeJSONs.obj("text" to RealtimeJSONs.string(voice.previewPrompt))),
                        ),
                    ),
                ),
            ),
            "generationConfig" to RealtimeJSONs.obj(
                "responseModalities" to RealtimeJSONs.array(listOf(RealtimeJSONs.string("AUDIO"))),
                "speechConfig" to RealtimeJSONs.obj(
                    "voiceConfig" to RealtimeJSONs.obj(
                        "prebuiltVoiceConfig" to RealtimeJSONs.obj(
                            "voiceName" to RealtimeJSONs.string(voice.geminiVoiceName),
                        ),
                    ),
                ),
            ),
        )
        val body = encoder.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), payload)
        return Request.Builder()
            .url(geminiTTSURL)
            .header("x-goog-api-key", trimmedKey)
            .header("Content-Type", "application/json")
            .post(body.toByteArray().toRequestBody(voiceJsonMediaType))
            .build()
    }

    internal fun extractWavAudio(responseBytes: ByteArray): ByteArray {
        val root = VoiceWireJson.parseToJsonElement(responseBytes.decodeToString()) as? kotlinx.serialization.json.JsonObject
            ?: throw VoicePreviewError.Failed
        val candidates = root["candidates"] as? kotlinx.serialization.json.JsonArray ?: throw VoicePreviewError.Failed
        val first = candidates.firstOrNull() as? kotlinx.serialization.json.JsonObject ?: throw VoicePreviewError.Failed
        val content = first["content"] as? kotlinx.serialization.json.JsonObject ?: throw VoicePreviewError.Failed
        val parts = content["parts"] as? kotlinx.serialization.json.JsonArray ?: throw VoicePreviewError.Failed
        for (part in parts) {
            val inline = (part as? kotlinx.serialization.json.JsonObject)?.get("inlineData") as? kotlinx.serialization.json.JsonObject
                ?: continue
            val data = inline["data"]?.stringValue ?: continue
            val mime = inline["mimeType"]?.stringValue ?: ""
            val decoded = decodeBase64OrNull(data) ?: continue
            if (decoded.isEmpty()) continue
            return if (mime.startsWith("audio/wav") || mime.startsWith("audio/mpeg") || mime.startsWith("audio/mp3")) {
                decoded
            } else {
                pcm16ToWav(decoded, sampleRate = 24_000, channels = 1)
            }
        }
        throw VoicePreviewError.Failed
    }

    internal fun pcm16ToWav(pcm: ByteArray, sampleRate: Int = 24_000, channels: Int = 1): ByteArray {
        val byteRate = sampleRate * channels * 2
        val blockAlign = channels * 2
        val dataSize = pcm.size
        val chunkSize = 36 + dataSize
        val header = ByteArray(44)
        fun writeAscii(offset: Int, value: String) {
            value.forEachIndexed { index, ch -> header[offset + index] = ch.code.toByte() }
        }
        fun writeIntLE(offset: Int, value: Int) {
            header[offset] = (value and 0xFF).toByte()
            header[offset + 1] = ((value shr 8) and 0xFF).toByte()
            header[offset + 2] = ((value shr 16) and 0xFF).toByte()
            header[offset + 3] = ((value shr 24) and 0xFF).toByte()
        }
        fun writeShortLE(offset: Int, value: Int) {
            header[offset] = (value and 0xFF).toByte()
            header[offset + 1] = ((value shr 8) and 0xFF).toByte()
        }
        writeAscii(0, "RIFF")
        writeIntLE(4, chunkSize)
        writeAscii(8, "WAVE")
        writeAscii(12, "fmt ")
        writeIntLE(16, 16)
        writeShortLE(20, 1)
        writeShortLE(22, channels)
        writeIntLE(24, sampleRate)
        writeIntLE(28, byteRate)
        writeShortLE(32, blockAlign)
        writeShortLE(34, 16)
        writeAscii(36, "data")
        writeIntLE(40, dataSize)
        return header + pcm
    }
}

/** On-disk cache for synthesized voice preview clips, keyed by provider and voice. */
class VoicePreviewCache(val directory: File = defaultDirectory()) {
    fun fileURL(voice: CallVoice, provider: VoiceProvider): File = File(directory, "${provider.rawValue}-${voice.rawValue}.wav")

    fun load(voice: CallVoice, provider: VoiceProvider): ByteArray? {
        val data = try { fileURL(voice, provider).readBytes() } catch (_: Exception) { return null }
        return data.takeIf { it.isNotEmpty() }
    }

    fun save(data: ByteArray, voice: CallVoice, provider: VoiceProvider) {
        if (data.isEmpty()) return
        val url = fileURL(voice, provider)
        try {
            directory.mkdirs()
            // Atomic: a temporary file renamed over the clip.
            val temporary = File(directory, url.name + ".tmp")
            temporary.writeBytes(data)
            if (!temporary.renameTo(url)) temporary.delete()
        } catch (_: Exception) {
        }
    }

    companion object {
        /** `Caches/OpenCode/voice-previews` (Android: `cacheDir/OpenCode/voice-previews`). */
        fun defaultDirectory(): File = File(File(dependency(AppContext).cacheDir, "OpenCode"), "voice-previews")
    }
}

/**
 * Plays a short fixed voice preview sample, caching the synthesized audio clip
 * per provider and voice on disk and ensuring at most one preview plays at a time.
 */
class VoicePreviewClient(
    /** Throws [VoicePreviewError] (or cancellation). */
    val play: suspend (voice: CallVoice, provider: VoiceProvider, apiKey: String) -> Unit,
    val stop: suspend () -> Unit,
) {
    companion object Key : DependencyKey<VoicePreviewClient> {
        override val liveValue: VoicePreviewClient by lazy { makeLive() }

        override val testValue: VoicePreviewClient = VoicePreviewClient(
            play = { _, _, _ -> },
            stop = {},
        )

        fun makeLive(
            cache: VoicePreviewCache = VoicePreviewCache(),
            send: suspend (Request) -> VoiceHttpResponse = { request ->
                dependency(OpenCodeTransport).request.withVoiceTimeout(VoicePreviewRequest.timeoutSeconds).voiceSend(request)
            },
            playAudio: (suspend (ByteArray) -> Unit)? = null,
        ): VoicePreviewClient {
            val defaultPlayAudio: suspend (ByteArray) -> Unit = { data -> VoicePreviewAudioPlayer.play(data) }
            val defaultStopAudio: suspend () -> Unit = { VoicePreviewAudioPlayer.stop() }
            val noOpStopAudio: suspend () -> Unit = {}
            val coordinator = VoicePreviewCoordinator(
                cache = cache,
                send = send,
                playAudio = playAudio ?: defaultPlayAudio,
                stopAudio = if (playAudio == null) defaultStopAudio else noOpStopAudio,
            )
            return VoicePreviewClient(
                play = { voice, provider, apiKey -> coordinator.play(voice, provider, apiKey) },
                stop = { coordinator.stop() },
            )
        }

        /** Fetches the TTS clip using `NetworkRetry.run(idempotency: .unsafe)`. */
        suspend fun synthesize(
            voice: CallVoice,
            provider: VoiceProvider,
            apiKey: String,
            send: suspend (Request) -> VoiceHttpResponse,
        ): ByteArray {
            val request = VoicePreviewRequest.make(voice, provider, apiKey)
            val label = "POST ${VoicePreviewRequest.geminiTTSURL}"
            val failed = VoicePreviewError.Failed.errorDescription
            try {
                val rawResponse = NetworkRetry.run(idempotency = RequestIdempotency.Unsafe, label = label) { _ ->
                    val response = try {
                        send(request)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        throw OpenCodeClientError(failed, transport = TransportFailure.of(error))
                    }
                    if (response.statusCode !in 200..<300 || response.body.isEmpty()) {
                        throw OpenCodeClientError(
                            failed,
                            statusCode = response.statusCode,
                            retryAfter = OpenCodeClientError.retryAfter(response.header("Retry-After")),
                        )
                    }
                    response.body
                }
                return VoicePreviewRequest.extractWavAudio(rawResponse)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                throw VoicePreviewError.Failed
            }
        }
    }
}

class VoicePreviewCoordinator(
    private val cache: VoicePreviewCache,
    private val send: suspend (Request) -> VoiceHttpResponse,
    private val playAudio: suspend (ByteArray) -> Unit,
    private val stopAudio: suspend () -> Unit,
) {
    private val lock = Any()
    private var activeID: UUID? = null

    private fun isActive(id: UUID): Boolean = synchronized(lock) { activeID == id }

    suspend fun play(voice: CallVoice, provider: VoiceProvider, apiKey: String) {
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isEmpty()) throw VoicePreviewError.MissingAPIKey
        val id = UUID.randomUUID()
        synchronized(lock) { activeID = id }
        stopAudio()

        try {
            val clip: ByteArray
            val cached = cache.load(voice, provider)
            if (cached != null) {
                clip = cached
            } else {
                val fetched = fetchClip(voice, provider, trimmedKey)
                currentCoroutineContext().ensureActive()
                if (!isActive(id)) throw CancellationException()
                cache.save(fetched, voice, provider)
                clip = fetched
            }
            currentCoroutineContext().ensureActive()
            if (!isActive(id)) throw CancellationException()
            try {
                playAudio(clip)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (!currentCoroutineContext().isActive || !isActive(id)) throw CancellationException()
                throw VoicePreviewError.Failed
            }
            if (!isActive(id)) throw CancellationException()
            synchronized(lock) { activeID = null }
        } catch (error: CancellationException) {
            // A cancelled preview stops its own audio, never a newer one.
            if (!currentCoroutineContext().isActive) withContext(NonCancellable) { cancel(id) }
            throw error
        }
    }

    suspend fun stop() {
        synchronized(lock) { activeID = null }
        stopAudio()
    }

    private suspend fun cancel(id: UUID) {
        val wasActive = synchronized(lock) {
            if (activeID != id) return@synchronized false
            activeID = null
            true
        }
        if (wasActive) stopAudio()
    }

    // VoiceLabDemo is not ported.
    private suspend fun fetchClip(voice: CallVoice, provider: VoiceProvider, apiKey: String): ByteArray =
        VoicePreviewClient.synthesize(voice, provider, apiKey, send)
}

/** One process-wide player. */
private object VoicePreviewAudioPlayer {
    private var player: MediaPlayer? = null
    private var continuation: kotlinx.coroutines.CancellableContinuation<Unit>? = null

    suspend fun play(data: ByteArray) = withContext(Dispatchers.Main) {
        stopNow()
        if (VoiceLabEnvironment.string("OPENCODE_LAB_VOICE_MUTE_OUTPUT") == "1") {
            delay(1_400)
            return@withContext
        }
        val audioPlayer = MediaPlayer()
        try {
            audioPlayer.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            audioPlayer.setDataSource(ByteArrayMediaSource(data))
            withContext(Dispatchers.IO) { audioPlayer.prepare() }
        } catch (_: Exception) {
            audioPlayer.release()
            throw VoicePreviewError.Failed
        }
        player = audioPlayer
        suspendCancellableCoroutine { cont ->
            continuation = cont
            audioPlayer.setOnCompletionListener { finished(it, successfully = true) }
            audioPlayer.setOnErrorListener { mp, _, _ ->
                finished(mp, successfully = false)
                true
            }
            cont.invokeOnCancellation { android.os.Handler(android.os.Looper.getMainLooper()).post { stopNow() } }
            try {
                audioPlayer.start()
            } catch (_: Exception) {
                finished(audioPlayer, successfully = false)
            }
        }
    }

    suspend fun stop() = withContext(Dispatchers.Main) { stopNow() }

    private fun stopNow() {
        player?.let {
            try { it.stop() } catch (_: Exception) {}
            it.setOnCompletionListener(null)
            it.setOnErrorListener(null)
            it.release()
        }
        player = null
        continuation?.let {
            continuation = null
            if (it.isActive) it.resumeWithException(CancellationException())
        }
    }

    private fun finished(mediaPlayer: MediaPlayer, successfully: Boolean) {
        if (player !== mediaPlayer) return
        player = null
        mediaPlayer.release()
        continuation?.let {
            continuation = null
            if (!it.isActive) return
            if (successfully) it.resume(Unit) else it.resumeWithException(VoicePreviewError.Failed)
        }
    }

    private class ByteArrayMediaSource(private val data: ByteArray) : MediaDataSource() {
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= data.size) return -1
            val count = min(size.toLong(), data.size - position).toInt()
            System.arraycopy(data, position.toInt(), buffer, offset, count)
            return count
        }

        override fun getSize(): Long = data.size.toLong()
        override fun close() {}
    }

    /** Generates a short syllable-shaped PCM16 WAV clip for lab demos. */
    @Suppress("unused")
    fun makeDemoWAV(duration: Double, frequency: Double): ByteArray {
        val sampleRate = PCM.sampleRate
        val frameCount = maxOf(1, (duration * sampleRate).toInt())
        val samples = FloatArray(frameCount)
        for (i in 0 until frameCount) {
            val t = i / sampleRate
            val envelope = sin(PI * min(1.0, t / 0.08)) * sin(PI * min(1.0, (duration - t) / 0.12))
            val syllable = 0.35 + 0.65 * abs(sin(t * PI * 4.2))
            samples[i] = (sin(2 * PI * frequency * t) * envelope * syllable * 0.25).toFloat()
        }
        return VoiceCallSoundBank.wavData(samples)
    }
}
/** Only read in lab mode. */
val VoiceLabDemo.previewDemoKey: String get() = "lab-voice-preview-key"
