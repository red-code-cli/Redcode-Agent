package ai.opencode.feature.voice

import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.server.OpenCodeTransport
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import java.io.IOException

/** Checks a Gemini API key before a call. `verify` throws [RealtimePreflightError]. */
class RealtimePreflightClient(
    val verify: suspend (apiKey: String, model: String) -> Unit,
) {
    companion object Key : DependencyKey<RealtimePreflightClient> {
        override val liveValue: RealtimePreflightClient by lazy {
            if (VoiceLabFlags.isEnabled || VoiceLabFlags.hasStandInServer) VoiceLabFlags.preflight else network
        }

        override val testValue: RealtimePreflightClient = RealtimePreflightClient(verify = { _, _ -> })

        private val network = RealtimePreflightClient(verify = { apiKey, _ ->
            verifyGemini(apiKey)
        })

        /**
         * Verifies a Google AI Studio / Gemini API key against `GET /v1beta/models`
         * using `x-goog-api-key` so credentials stay out of logged query URLs.
         */
        private suspend fun verifyGemini(apiKey: String) {
            val trimmed = apiKey.trim()
            if (trimmed.isEmpty()) throw RealtimePreflightError.RejectedAPIKey
            val url = try {
                "https://generativelanguage.googleapis.com/v1beta/models?pageSize=1".toHttpUrl()
            } catch (_: IllegalArgumentException) {
                throw RealtimePreflightError.Service("The voice service address is invalid.")
            }
            val request = Request.Builder()
                .url(url)
                .header("x-goog-api-key", trimmed)
                .get()
                .build()
            val response = try {
                dependency(OpenCodeTransport).request.withVoiceTimeout(15).voiceSend(request)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                throw RealtimePreflightError.transport(error)
            }
            if (response.statusCode !in 200..<300) {
                if (response.statusCode == 429 || response.statusCode >= 500) {
                    return
                }
                throw RealtimePreflightError.geminiResponse(response.statusCode, response.body)
            }
        }
    }
}

/** Why a key check failed; [message] is the copy the call or Settings shows. */
sealed class RealtimePreflightError(override val message: String) : Exception(message) {
    data object RejectedAPIKey : RealtimePreflightError("Google Gemini rejected the API key.")
    data object NoConnection : RealtimePreflightError("No connection.")
    data class Service(val text: String) : RealtimePreflightError(text)

    companion object {
        fun geminiResponse(statusCode: Int, data: ByteArray): RealtimePreflightError {
            val message = decodeObject(data)?.let { it["error"] as? JsonObject }?.get("message")?.stringValue
            if (statusCode == 400 || statusCode == 401 || statusCode == 403) {
                if (message != null && (message.contains("API key", ignoreCase = true) || message.contains("API_KEY", ignoreCase = true))) {
                    return RejectedAPIKey
                }
                if (statusCode == 401 || statusCode == 403) return RejectedAPIKey
            }
            if (message != null && message.trim().isNotEmpty()) return Service(message)
            return Service("Google Gemini couldn’t verify this key (HTTP $statusCode).")
        }

        fun response(statusCode: Int, data: ByteArray): RealtimePreflightError = geminiResponse(statusCode, data)

        /** A network I/O error is no connection; anything else carries its own description. */
        fun transport(error: Throwable): RealtimePreflightError =
            if (error is IOException) NoConnection else Service(error.localizedMessage ?: error.toString())

        private fun decodeObject(data: ByteArray): JsonObject? = try {
            VoiceWireJson.parseToJsonElement(data.decodeToString()) as? JsonObject
        } catch (_: Exception) {
            null
        }
    }
}
