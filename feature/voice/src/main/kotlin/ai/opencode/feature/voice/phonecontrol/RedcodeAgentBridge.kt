package ai.opencode.feature.voice.phonecontrol

import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import ai.opencode.feature.voice.RealtimeJSON
import ai.opencode.feature.voice.RealtimeJSONs
import ai.opencode.feature.voice.VoiceWorkClient
import ai.opencode.feature.voice.VoiceWorkTarget
import ai.opencode.feature.voice.get
import ai.opencode.feature.voice.stringValue
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeDelivery
import ai.opencode.server.model.OpenCodePermissionReply
import ai.opencode.server.model.OpenCodeTranscriptItem
import ai.opencode.server.sendPromptConfirming
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/**
 * Allows the Voice feature to ensure the local Ubuntu Redcode server (e.g. 127.0.0.1:4440)
 * is started and healthy on demand before delegating or reading session outputs.
 */
class LocalServerWakeClient(
    val ensureRunning: suspend (OpenCodeServer) -> OpenCodeServer? = { it },
) {
    companion object Key : DependencyKey<LocalServerWakeClient> {
        override val liveValue = LocalServerWakeClient()
        override val testValue = LocalServerWakeClient()
    }
}

/** Tracks the latest active voice call's [VoiceWorkTarget] for `redcode_agent` tool calls. */
object VoiceWorkTargetStore {
    @Volatile
    var current: VoiceWorkTarget? = null
        private set

    fun update(target: VoiceWorkTarget?) {
        current = target
    }
}

/**
 * Proper bridge connecting Gemini Live Voice directly to the Redcode Coding Agent:
 * - Auto-wakes the local Redcode server if idle/stopped
 * - Lists sessions, reads complete agent outputs / tool actions / diffs / pending approvals
 * - Sends coding/command prompts with optional wait + automatic fallback output reading
 * - Approves/denies permissions or aborts running sessions cleanly by voice
 */
class RedcodeAgentBridge {

    suspend fun execute(args: RealtimeJSON): JsonObject = withContext(Dispatchers.IO) {
        val action = args.strArg("action")?.trim()?.lowercase() ?: "status"
        val target = VoiceWorkTargetStore.current
            ?: return@withContext err("No active Redcode server target is attached to this voice session.")

        val server = runCatching {
            dependency(LocalServerWakeClient).ensureRunning(target.server)
        }.getOrNull() ?: target.server

        val client = dependency(OpenCodeClient)

        return@withContext when (action) {
            "status" -> handleStatus(client, server, target)
            "list_sessions" -> handleListSessions(client, server)
            "read_output", "read_session" -> handleReadOutput(
                client = client,
                server = server,
                target = target,
                requestedSessionID = args.strArg("sessionId"),
                limit = (args.intArg("limit") ?: 30).coerceIn(5, 80),
            )
            "send_prompt", "run" -> handleSendPrompt(
                client = client,
                server = server,
                target = target,
                prompt = args.strArg("prompt") ?: args.strArg("text").orEmpty(),
                requestedSessionID = args.strArg("sessionId"),
                waitSeconds = (args.intArg("waitSeconds") ?: 15).coerceIn(0, 45),
            )
            "abort", "stop" -> handleAbort(client, server, target, args.strArg("sessionId"))
            "reply_permission" -> handleReplyPermission(
                client = client,
                server = server,
                target = target,
                replyArg = args.strArg("reply") ?: "once",
                message = args.strArg("message"),
                requestedSessionID = args.strArg("sessionId"),
                requestedPermissionID = args.strArg("permissionId") ?: args.strArg("permission_id"),
            )
            else -> err("Unknown redcode_agent action '$action'.")
        }
    }

    private suspend fun handleStatus(
        client: OpenCodeClient,
        server: OpenCodeServer,
        target: VoiceWorkTarget,
    ): JsonObject {
        val healthy = runCatching {
            client.health(server)
            true
        }.getOrDefault(false)
        if (!healthy) {
            return RealtimeJSONs.obj(
                "status" to RealtimeJSONs.string("server_unreachable"),
                "server_url" to RealtimeJSONs.string(server.url),
                "message" to RealtimeJSONs.string("Redcode server is not reachable yet; try retrying in a moment."),
            ) as JsonObject
        }
        val snapshot = runCatching { client.homeSnapshot(server) }.getOrNull()
        val resolvedSessionId = target.sessionID ?: snapshot?.sessions?.firstOrNull()?.id
        val isActive = if (resolvedSessionId != null) {
            runCatching { client.isSessionActive(server, resolvedSessionId) }.getOrDefault(false)
        } else {
            false
        }
        val pending = if (resolvedSessionId != null) {
            runCatching { client.familyPendingRequests(server, listOf(resolvedSessionId), target.directory) }.getOrNull()
        } else {
            null
        }
        val isLocal = isLocalServerUrl(server.url)
        val pendingPerm = pending?.permissions?.firstOrNull()
        if (pendingPerm != null && resolvedSessionId != null) {
            PendingPermissionTracker.record(server.url, resolvedSessionId, pendingPerm.id, pendingPerm.action, pendingPerm.resources)
        }
        return RealtimeJSONs.obj(
            "status" to RealtimeJSONs.string("connected"),
            "server_url" to RealtimeJSONs.string(server.url),
            "server_mode" to RealtimeJSONs.string(if (isLocal) "local" else "remote"),
            "is_local_server" to RealtimeJSONs.bool(isLocal),
            "directory" to RealtimeJSONs.string(target.directory),
            "current_session_id" to RealtimeJSONs.string(resolvedSessionId.orEmpty()),
            "is_running" to RealtimeJSONs.bool(isActive),
            "sessions_count" to RealtimeJSONs.number(snapshot?.sessions?.size ?: 0),
            "pending_permissions" to RealtimeJSONs.number(pending?.permissions?.size ?: 0),
            "pending_permission_id" to RealtimeJSONs.string(pendingPerm?.id.orEmpty()),
            "pending_questions" to RealtimeJSONs.number(pending?.forms?.size ?: 0),
        ) as JsonObject
    }

    private suspend fun handleListSessions(
        client: OpenCodeClient,
        server: OpenCodeServer,
    ): JsonObject {
        val snapshot = client.homeSnapshot(server)
        val items = snapshot.sessions.take(12).map { session ->
            RealtimeJSONs.obj(
                "id" to RealtimeJSONs.string(session.id),
                "title" to RealtimeJSONs.string(session.title),
                "directory" to RealtimeJSONs.string(session.directory),
                "active" to RealtimeJSONs.bool(session.id in snapshot.activeSessionIDs),
            )
        }
        return RealtimeJSONs.obj(
            "status" to RealtimeJSONs.string("ok"),
            "count" to RealtimeJSONs.number(items.size),
            "sessions" to RealtimeJSONs.array(items),
        ) as JsonObject
    }

    private suspend fun handleReadOutput(
        client: OpenCodeClient,
        server: OpenCodeServer,
        target: VoiceWorkTarget,
        requestedSessionID: String?,
        limit: Int,
    ): JsonObject {
        val sessionID = resolveSessionId(client, server, target, requestedSessionID)
            ?: return RealtimeJSONs.obj(
                "status" to RealtimeJSONs.string("no_session"),
                "message" to RealtimeJSONs.string("No Redcode coding session exists yet. Send a prompt or delegate first."),
            ) as JsonObject

        val items = client.transcript(server, sessionID, limit)
        val isActive = runCatching { client.isSessionActive(server, sessionID) }.getOrDefault(false)
        val latestReply = VoiceWorkClient.replyAfterPrompt(items, afterPromptID = null)
            ?: extractLatestReadableOutput(items)
        val turns = formatReadableTurns(items)
        val pending = runCatching { client.familyPendingRequests(server, listOf(sessionID), target.directory) }.getOrNull()
        val pendingSummaries = buildList {
            pending?.permissions?.forEach { perm ->
                PendingPermissionTracker.record(server.url, perm.sessionID, perm.id, perm.action, perm.resources)
                add("Permission(${perm.id} / ${perm.action}): ${perm.resources.joinToString()}")
            }
            pending?.forms?.forEach { form ->
                add("Question/Form(${form.id})")
            }
        }

        return RealtimeJSONs.obj(
            "status" to RealtimeJSONs.string("ok"),
            "session_id" to RealtimeJSONs.string(sessionID),
            "is_running" to RealtimeJSONs.bool(isActive),
            "latest_output" to RealtimeJSONs.string(latestReply.orEmpty()),
            "recent_turns" to RealtimeJSONs.array(turns.map(RealtimeJSONs::string)),
            "pending_permissions" to RealtimeJSONs.number(pending?.permissions?.size ?: 0),
            "pending_questions" to RealtimeJSONs.number(pending?.forms?.size ?: 0),
            "pending_details" to RealtimeJSONs.array(pendingSummaries.map(RealtimeJSONs::string)),
        ) as JsonObject
    }

    private suspend fun handleSendPrompt(
        client: OpenCodeClient,
        server: OpenCodeServer,
        target: VoiceWorkTarget,
        prompt: String,
        requestedSessionID: String?,
        waitSeconds: Int,
    ): JsonObject {
        val cleanPrompt = prompt.trim()
        if (cleanPrompt.isEmpty()) return err("Missing prompt text for redcode_agent.")

        var sessionID = resolveSessionId(client, server, target, requestedSessionID)
        if (sessionID == null) {
            val created = client.createSession(server, target.directory, target.newSessionID)
            sessionID = created.id
            VoiceWorkTargetStore.update(target.copy(sessionID = sessionID))
        }
        val promptID = client.sendPromptConfirming(server, sessionID, cleanPrompt, OpenCodeDelivery.Steer)

        if (waitSeconds > 0) {
            withTimeoutOrNull(waitSeconds * 1_000L) {
                client.waitForIdle(server, sessionID)
            }
        }

        val isActive = runCatching { client.isSessionActive(server, sessionID) }.getOrDefault(false)
        val directReply = runCatching { client.assistantReply(server, sessionID, promptID) }.getOrNull()
            ?: runCatching { client.runReply(server, sessionID, promptID) }.getOrNull()
            ?: runCatching {
                val transcript = client.transcript(server, sessionID, 30)
                VoiceWorkClient.replyAfterPrompt(transcript, afterPromptID = promptID)
                    ?: extractLatestReadableOutput(transcript)
            }.getOrNull()

        return RealtimeJSONs.obj(
            "status" to RealtimeJSONs.string(if (isActive) "running" else "completed"),
            "session_id" to RealtimeJSONs.string(sessionID),
            "prompt_id" to RealtimeJSONs.string(promptID),
            "is_running" to RealtimeJSONs.bool(isActive),
            "output" to RealtimeJSONs.string(directReply.orEmpty()),
        ) as JsonObject
    }

    private suspend fun handleAbort(
        client: OpenCodeClient,
        server: OpenCodeServer,
        target: VoiceWorkTarget,
        requestedSessionID: String?,
    ): JsonObject {
        val sessionID = resolveSessionId(client, server, target, requestedSessionID)
            ?: return RealtimeJSONs.obj(
                "status" to RealtimeJSONs.string("no_session"),
                "message" to RealtimeJSONs.string("No active Redcode session found to abort."),
            ) as JsonObject
        val wasActive = runCatching { client.isSessionActive(server, sessionID) }.getOrNull()
        if (wasActive == false) {
            return RealtimeJSONs.obj(
                "status" to RealtimeJSONs.string("no_active_run"),
                "session_id" to RealtimeJSONs.string(sessionID),
            ) as JsonObject
        }
        val outcome = runCatching { client.interrupt(server, sessionID) }
        val status = when {
            outcome.isFailure -> "abort_failed"
            outcome.getOrDefault(false) -> "abort_confirmed"
            else -> "no_active_run"
        }
        return RealtimeJSONs.obj(
            "status" to RealtimeJSONs.string(status),
            "session_id" to RealtimeJSONs.string(sessionID),
        ) as JsonObject
    }

    private suspend fun handleReplyPermission(
        client: OpenCodeClient,
        server: OpenCodeServer,
        target: VoiceWorkTarget,
        replyArg: String,
        message: String?,
        requestedSessionID: String?,
        requestedPermissionID: String? = null,
    ): JsonObject {
        val normalizedReply = replyArg.trim().lowercase()
        if (normalizedReply in setOf("all", "approve_all", "allow_all", "everything")) {
            return err("Broad approval of all permissions is not allowed. Specify one pending permission ID.")
        }
        val sessionID = resolveSessionId(client, server, target, requestedSessionID)
            ?: return err("No active Redcode session found.")
        val pending = client.familyPendingRequests(server, listOf(sessionID), target.directory)
        val matched = when {
            !requestedPermissionID.isNullOrBlank() -> {
                if (PendingPermissionTracker.isExpired(requestedPermissionID.trim())) {
                    return RealtimeJSONs.obj(
                        "status" to RealtimeJSONs.string("permission_expired"),
                        "permission_id" to RealtimeJSONs.string(requestedPermissionID.trim()),
                    ) as JsonObject
                }
                pending.permissions.firstOrNull { it.id == requestedPermissionID.trim() }
                    ?: return RealtimeJSONs.obj(
                        "status" to RealtimeJSONs.string("permission_not_found"),
                        "session_id" to RealtimeJSONs.string(sessionID),
                        "permission_id" to RealtimeJSONs.string(requestedPermissionID.trim()),
                    ) as JsonObject
            }
            pending.permissions.size > 1 -> {
                return RealtimeJSONs.obj(
                    "status" to RealtimeJSONs.string("ambiguous_permissions"),
                    "session_id" to RealtimeJSONs.string(sessionID),
                    "permission_ids" to RealtimeJSONs.array(pending.permissions.map { RealtimeJSONs.string(it.id) }),
                    "message" to RealtimeJSONs.string("Multiple permissions are pending. Ask the user which permission ID to resolve."),
                ) as JsonObject
            }
            else -> pending.permissions.firstOrNull()
        } ?: return RealtimeJSONs.obj(
            "status" to RealtimeJSONs.string("none_pending"),
            "session_id" to RealtimeJSONs.string(sessionID),
        ) as JsonObject

        val reply = when (normalizedReply) {
            "always", "allow_always" -> OpenCodePermissionReply.Always
            "deny", "reject", "no" -> OpenCodePermissionReply.Reject
            "once", "allow", "approve", "yes" -> OpenCodePermissionReply.Once
            else -> return err("Unrecognized permission reply '$replyArg'. Use once, always, or deny.")
        }
        client.replyPermission(server, matched.sessionID, matched.id, reply, message)
        PendingPermissionTracker.clear(matched.id)
        return RealtimeJSONs.obj(
            "status" to RealtimeJSONs.string("permission_replied"),
            "session_id" to RealtimeJSONs.string(matched.sessionID),
            "permission_id" to RealtimeJSONs.string(matched.id),
            "reply" to RealtimeJSONs.string(reply.name.lowercase()),
        ) as JsonObject
    }

    private suspend fun resolveSessionId(
        client: OpenCodeClient,
        server: OpenCodeServer,
        target: VoiceWorkTarget,
        requestedSessionID: String?,
    ): String? {
        requestedSessionID?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        target.sessionID?.takeIf { it.isNotEmpty() }?.let { return it }
        return runCatching { client.homeSnapshot(server).sessions.firstOrNull()?.id }.getOrNull()
    }

    private fun extractLatestReadableOutput(items: List<OpenCodeTranscriptItem>): String? =
        latestAgentReplyFromTranscript(items, afterPromptID = null)

    private fun formatReadableTurns(items: List<OpenCodeTranscriptItem>): List<String> {
        val out = mutableListOf<String>()
        for (item in items.takeLast(16)) {
            when (item) {
                is OpenCodeTranscriptItem.UserText -> {
                    val t = item.text.trim()
                    if (t.isNotEmpty()) out += "User: ${t.take(300)}"
                }
                is OpenCodeTranscriptItem.AssistantMarkdown -> {
                    val t = item.text.trim()
                    if (t.isNotEmpty()) out += "Redcode: ${t.take(1_200)}"
                }
                is OpenCodeTranscriptItem.Tool -> {
                    val toolOut = item.call.output.lastOrNull()?.trim().orEmpty()
                    val summary = if (toolOut.isNotEmpty()) "${item.call.name} (${item.call.status.rawValue}): ${toolOut.take(240)}"
                    else "${item.call.name} (${item.call.status.rawValue})"
                    out += "Tool: $summary"
                }
                is OpenCodeTranscriptItem.RunError -> out += "Error: ${item.error.message}"
                else -> Unit
            }
        }
        return out
    }

    private fun err(message: String): JsonObject {
        AppLog.voice.info { "RedcodeAgentBridge: $message" }
        return RealtimeJSONs.obj(
            "status" to RealtimeJSONs.string("error"),
            "message" to RealtimeJSONs.string(message),
        ) as JsonObject
    }
}

internal fun latestAgentReplyFromTranscript(
    items: List<OpenCodeTranscriptItem>,
    afterPromptID: String? = null,
): String? {
    val anchorIdx = if (!afterPromptID.isNullOrBlank()) {
        items.indexOfLast { it is OpenCodeTranscriptItem.UserText && it.id == afterPromptID }
    } else {
        items.indexOfLast { it is OpenCodeTranscriptItem.UserText }
    }
    val slice = if (anchorIdx >= 0 && anchorIdx + 1 < items.size) {
        items.subList(anchorIdx + 1, items.size)
    } else {
        items.takeLast(8)
    }
    val chunks = mutableListOf<String>()
    val seen = HashSet<String>()
    for (item in slice) {
        val line = when (item) {
            is OpenCodeTranscriptItem.AssistantMarkdown -> item.text.trim().takeIf { it.isNotEmpty() }
            is OpenCodeTranscriptItem.Tool -> {
                val toolOut = item.call.output.joinToString("\n").trim()
                val detail = when {
                    !item.call.error.isNullOrBlank() -> "error: ${item.call.error}"
                    toolOut.isNotEmpty() -> toolOut.take(600)
                    else -> item.call.status.rawValue
                }
                "[Tool ${item.call.name}: $detail]"
            }
            is OpenCodeTranscriptItem.RunError -> "[Error: ${item.error.message}]"
            else -> null
        } ?: continue
        if (seen.add(line)) chunks += line
    }
    val combined = chunks.joinToString("\n").trim()
    if (combined.isEmpty()) return null
    return if (combined.length > 6_000) combined.take(5_950) + "…" else combined
}

/** Tracks observed pending permissions with server/session binding and TTL expiry. */
object PendingPermissionTracker {
    const val DEFAULT_TTL_MS = 120_000L

    data class Entry(
        val serverUrl: String,
        val sessionID: String,
        val permissionID: String,
        val action: String,
        val resources: List<String>,
        val recordedAtMs: Long,
        val expiresAtMs: Long,
    )

    private val entries = LinkedHashMap<String, Entry>()

    @Synchronized
    fun record(
        serverUrl: String,
        sessionID: String,
        permissionID: String,
        action: String,
        resources: List<String>,
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = DEFAULT_TTL_MS,
    ) {
        pruneExpired(nowMs)
        entries[permissionID] = Entry(
            serverUrl = serverUrl,
            sessionID = sessionID,
            permissionID = permissionID,
            action = action,
            resources = resources,
            recordedAtMs = nowMs,
            expiresAtMs = nowMs + ttlMs,
        )
        ai.opencode.feature.voice.VoiceDiagnosticsRegistry.publish(
            ai.opencode.feature.voice.VoiceDiagnosticsRegistry.snapshot.value.copy(pendingPermissionID = permissionID),
        )
    }

    @Synchronized
    fun get(permissionID: String, nowMs: Long = System.currentTimeMillis()): Entry? {
        val entry = entries[permissionID] ?: return null
        return if (nowMs > entry.expiresAtMs) null else entry
    }

    @Synchronized
    fun isExpired(permissionID: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val entry = entries[permissionID] ?: return false
        return nowMs > entry.expiresAtMs
    }

    @Synchronized
    fun clear(permissionID: String) {
        entries.remove(permissionID)
        val snap = ai.opencode.feature.voice.VoiceDiagnosticsRegistry.snapshot.value
        if (snap.pendingPermissionID == permissionID) {
            ai.opencode.feature.voice.VoiceDiagnosticsRegistry.publish(snap.copy(pendingPermissionID = entries.keys.lastOrNull()))
        }
    }

    @Synchronized
    fun reset() {
        entries.clear()
        val snap = ai.opencode.feature.voice.VoiceDiagnosticsRegistry.snapshot.value
        if (snap.pendingPermissionID != null) {
            ai.opencode.feature.voice.VoiceDiagnosticsRegistry.publish(snap.copy(pendingPermissionID = null))
        }
    }

    private fun pruneExpired(nowMs: Long) {
        entries.entries.removeIf { nowMs > it.value.expiresAtMs }
    }
}

internal fun isLocalServerUrl(url: String): Boolean {
    val lower = url.trim().lowercase()
    return lower.contains("127.0.0.1") || lower.contains("localhost") || lower.contains("::1")
}

internal fun RealtimeJSON.strArg(key: String): String? = this[key]?.stringValue
internal fun RealtimeJSON.intArg(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
