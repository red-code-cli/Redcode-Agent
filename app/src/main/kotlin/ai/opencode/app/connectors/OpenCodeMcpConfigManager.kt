package ai.opencode.app.connectors

import ai.opencode.app.runtime.UserDataPaths
import ai.opencode.core.log.AppLog
import ai.opencode.server.connectors.ConnectorCatalog
import ai.opencode.server.connectors.ConnectorCredentialRecord
import ai.opencode.server.connectors.ConnectorMcpTransport
import ai.opencode.server.connectors.ConnectorMetadata
import android.system.Os
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileOutputStream

class OpenCodeMcpConfigManager(
    private val runtimeBaseDirProvider: () -> File,
    private val activeUidProvider: () -> String? = { null },
) {
    private val lock = Any()
    private val prettyJson = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private val ubuntuRootDir: File
        get() = File(runtimeBaseDirProvider(), "ubuntu-rootfs")

    fun openCodeConfigDir(): File {
        val uid = activeUidProvider()?.trim()?.takeIf { it.isNotEmpty() }
        return if (uid != null) {
            UserDataPaths.openCodeConfigDir(runtimeBaseDirProvider(), uid)
        } else {
            File(ubuntuRootDir, "root/.config/opencode")
        }
    }

    fun primaryConfigFile(): File {
        val dir = openCodeConfigDir()
        val jsonFile = File(dir, "opencode.json")
        val jsoncFile = File(dir, "opencode.jsonc")
        return when {
            jsonFile.exists() -> jsonFile
            jsoncFile.exists() -> jsoncFile
            else -> jsonFile
        }
    }

    fun writeTargetConfigFile(): File = File(openCodeConfigDir(), "opencode.json")

    fun backupFile(): File = File(openCodeConfigDir(), "opencode.json.bak")

    private fun isolatedSecretsDir(): File {
        val uid = activeUidProvider()?.trim()?.takeIf { it.isNotEmpty() }
        return if (uid != null) {
            UserDataPaths.openCodeSecretsDir(runtimeBaseDirProvider(), uid)
        } else {
            File(ubuntuRootDir, "root/.local/share/opencode/redcode-secrets")
        }
    }

    private fun bridgeFile(): File = File(ubuntuRootDir, "opt/redcode-mcp/redcode_mcp_bridge.py")

    fun hasBackup(): Boolean = backupFile().exists()

    fun isRuntimePresentOnDisk(): Boolean = ubuntuRootDir.exists() || activeUidProvider() != null

    fun readExistingMcpKeys(): Set<String> = synchronized(lock) {
        val root = readRootConfigOrNull() ?: return@synchronized emptySet()
        (root["mcp"] as? JsonObject)?.keys ?: emptySet()
    }

    fun upsertConnector(
        connector: ConnectorMetadata,
        credential: ConnectorCredentialRecord,
        financialWritesConfirmed: Boolean,
    ): Result<String> = synchronized(lock) {
        runCatching {
            val configDir = openCodeConfigDir().apply { mkdirs() }
            val mcpSpec = connector.mcpSpec
                ?: error("Connector ${connector.displayName} has no MCP server specification")

            if (mcpSpec.transport == ConnectorMcpTransport.LocalBridge) {
                deployBridgeScript()
                writeIsolatedSecretFile(connector.id, credential, financialWritesConfirmed)
            } else {
                // Keep isolated runtime secret clean if previously used with LocalBridge.
                removeIsolatedSecretFile(connector.id)
            }

            val entryJson = buildMcpEntryObject(connector, credential)
            val target = writeTargetConfigFile()
            val existingRoot = readRootConfigOrNull() ?: buildJsonObject {
                put("\$schema", "https://opencode.ai/config.json")
            }

            val updatedMcpMap = LinkedHashMap<String, JsonElement>()
            val existingMcp = existingRoot["mcp"] as? JsonObject
            if (existingMcp != null) {
                for ((k, v) in existingMcp) {
                    updatedMcpMap[k] = v
                }
            }
            // Unique connector identifier prevents duplicate server registrations.
            val serverKey = connector.uniqueMcpKey
            updatedMcpMap[serverKey] = entryJson

            val updatedRootMap = LinkedHashMap<String, JsonElement>()
            if (!existingRoot.containsKey("\$schema")) {
                updatedRootMap["\$schema"] = JsonPrimitive("https://opencode.ai/config.json")
            }
            for ((k, v) in existingRoot) {
                if (k != "mcp") updatedRootMap[k] = v
            }
            updatedRootMap["mcp"] = JsonObject(updatedMcpMap)

            val encoded = prettyJson.encodeToString(JsonObject.serializer(), JsonObject(updatedRootMap)) + "\n"
            writeConfigAtomicallyWithBackup(configDir, target, encoded)
            target.absolutePath
        }
    }

    fun buildLiveMcpConfigJson(
        connector: ConnectorMetadata,
        credential: ConnectorCredentialRecord,
    ): String {
        val obj = buildMcpEntryObject(connector, credential)
        return prettyJson.encodeToString(JsonObject.serializer(), obj)
    }

    fun removeConnector(connectorId: String): Result<String> = synchronized(lock) {
        runCatching {
            removeIsolatedSecretFile(connectorId)
            val connector = ConnectorCatalog.findById(connectorId)
            val keyToRemove = connector?.uniqueMcpKey ?: connectorId

            val configDir = openCodeConfigDir()
            val target = writeTargetConfigFile()
            val existingRoot = readRootConfigOrNull() ?: return@runCatching target.absolutePath
            val existingMcp = existingRoot["mcp"] as? JsonObject ?: return@runCatching target.absolutePath
            if (keyToRemove !in existingMcp && connectorId !in existingMcp) {
                return@runCatching target.absolutePath
            }

            val updatedMcp = LinkedHashMap<String, JsonElement>()
            for ((k, v) in existingMcp) {
                if (k != keyToRemove && k != connectorId) {
                    updatedMcp[k] = v
                }
            }

            val updatedRoot = LinkedHashMap<String, JsonElement>()
            for ((k, v) in existingRoot) {
                if (k != "mcp") updatedRoot[k] = v
            }
            updatedRoot["mcp"] = JsonObject(updatedMcp)

            val encoded = prettyJson.encodeToString(JsonObject.serializer(), JsonObject(updatedRoot)) + "\n"
            configDir.mkdirs()
            writeConfigAtomicallyWithBackup(configDir, target, encoded)
            target.absolutePath
        }
    }

    fun rollbackLastBackup(): Result<String> = synchronized(lock) {
        runCatching {
            val bak = backupFile()
            if (!bak.exists()) error("No OpenCode configuration backup exists to restore")
            val content = bak.readText(Charsets.UTF_8)
            // Validate JSON before restoring so corrupted backups cannot break OpenCode.
            prettyJson.parseToJsonElement(stripJsonComments(content)).jsonObject
            val target = writeTargetConfigFile()
            val tmp = File(openCodeConfigDir(), "opencode.json.tmp")
            writeAtomicFile(tmp, target, content)
            target.absolutePath
        }
    }

    private fun buildMcpEntryObject(
        connector: ConnectorMetadata,
        credential: ConnectorCredentialRecord,
    ): JsonObject {
        val spec = connector.mcpSpec ?: error("Missing MCP spec for ${connector.id}")
        return when (spec.transport) {
            ConnectorMcpTransport.RemoteHttp -> {
                val resolvedUrl = resolveRemoteUrl(spec.remoteUrl, credential)
                val envPrefix = spec.envVarPrefix.ifBlank {
                    "REDCODE_MCP_${connector.id.uppercase().replace(Regex("[^A-Z0-9]"), "_")}"
                }
                buildJsonObject {
                    put("type", "remote")
                    put("url", resolvedUrl)
                    put("enabled", true)
                    if (credential.accessToken.isNotBlank() && spec.authHeaderName.isNotBlank()) {
                        // Store {env:...} placeholder instead of raw token so secrets stay out of opencode.json.
                        put("oauth", false)
                        put(
                            "headers",
                            buildJsonObject {
                                val headerVal = if (spec.tokenPrefix.isNotBlank()) {
                                    "${spec.tokenPrefix} {env:${envPrefix}_TOKEN}"
                                } else {
                                    "{env:${envPrefix}_TOKEN}"
                                }
                                put(spec.authHeaderName, headerVal)
                            },
                        )
                    } else if (connector.oauthSpec != null) {
                        put("oauth", buildJsonObject {})
                    }
                }
            }
            ConnectorMcpTransport.LocalBridge -> {
                buildJsonObject {
                    put("type", "local")
                    put(
                        "command",
                        buildJsonArray {
                            add(JsonPrimitive("python3"))
                            add(JsonPrimitive(RedcodeMcpBridgeScript.SCRIPT_GUEST_PATH))
                            add(JsonPrimitive("--provider"))
                            add(JsonPrimitive(connector.id))
                        },
                    )
                    put("enabled", true)
                }
            }
        }
    }

    private fun resolveRemoteUrl(templateUrl: String, credential: ConnectorCredentialRecord): String {
        val override = credential.customEndpointUrl.trim()
        if (override.startsWith("https://", ignoreCase = true)) return override
        val token = credential.accessToken.trim()
        if (token.startsWith("https://", ignoreCase = true) && "{secret}" in templateUrl) {
            return token
        }
        return templateUrl.replace("{secret}", token)
    }

    private fun deployBridgeScript() {
        val script = bridgeFile()
        script.parentFile?.mkdirs()
        val tmp = File(script.parentFile, "redcode_mcp_bridge.py.tmp")
        writeAtomicFile(tmp, script, RedcodeMcpBridgeScript.SOURCE)
        runCatching { Os.chmod(script.absolutePath, 493) } // 0755
    }

    private fun writeIsolatedSecretFile(
        connectorId: String,
        credential: ConnectorCredentialRecord,
        financialWritesConfirmed: Boolean,
    ) {
        val dir = isolatedSecretsDir().apply { mkdirs() }
        runCatching { Os.chmod(dir.absolutePath, 448) } // 0700
        val file = File(dir, "$connectorId.json")
        val tmp = File(dir, "$connectorId.json.tmp")
        val payload = buildJsonObject {
            put("connectorId", connectorId)
            put("authType", credential.authType.name)
            put("accessToken", credential.accessToken)
            put("secondarySecret", credential.secondarySecret)
            put("customEndpointUrl", credential.customEndpointUrl)
            put("financialWritesConfirmed", financialWritesConfirmed)
        }
        writeAtomicFile(tmp, file, prettyJson.encodeToString(JsonObject.serializer(), payload))
        runCatching { Os.chmod(file.absolutePath, 384) } // 0600
    }

    private fun removeIsolatedSecretFile(connectorId: String) {
        runCatching { File(isolatedSecretsDir(), "$connectorId.json").delete() }
    }

    private fun readRootConfigOrNull(): JsonObject? {
        val source = primaryConfigFile()
        if (!source.exists()) return null
        val text = runCatching { source.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        if (text.isBlank()) return null
        return runCatching {
            prettyJson.parseToJsonElement(stripJsonComments(text)).jsonObject
        }.getOrElse { error ->
            AppLog.app.error { "existing opencode config parse failed; keeping backup safe (${error.javaClass.simpleName})" }
            null
        }
    }

    private fun writeConfigAtomicallyWithBackup(configDir: File, target: File, content: String) {
        val bak = backupFile()
        val existingSource = primaryConfigFile()
        if (existingSource.exists()) {
            val bakTmp = File(configDir, "opencode.json.bak.tmp")
            writeAtomicFile(bakTmp, bak, existingSource.readText(Charsets.UTF_8))
        }
        val tmp = File(configDir, "opencode.json.tmp")
        try {
            writeAtomicFile(tmp, target, content)
        } catch (error: Throwable) {
            if (bak.exists()) {
                runCatching { writeAtomicFile(tmp, target, bak.readText(Charsets.UTF_8)) }
            }
            throw error
        }
    }

    private fun writeAtomicFile(tmp: File, dest: File, content: String) {
        tmp.parentFile?.mkdirs()
        FileOutputStream(tmp).use { fos ->
            fos.write(content.toByteArray(Charsets.UTF_8))
            fos.flush()
            runCatching { fos.fd.sync() }
        }
        if (dest.exists() && !tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        } else if (!dest.exists()) {
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
        }
    }

    companion object {
        /** Strips // and /* */ comments and trailing commas cleanly from JSONC without touching strings. */
        internal fun stripJsonComments(input: String): String {
            val sb = StringBuilder(input.length)
            var inString = false
            var escaped = false
            var inLineComment = false
            var inBlockComment = false
            var i = 0
            while (i < input.length) {
                val c = input[i]
                val next = if (i + 1 < input.length) input[i + 1] else '\u0000'
                when {
                    inLineComment -> {
                        if (c == '\n') {
                            inLineComment = false
                            sb.append(c)
                        }
                    }
                    inBlockComment -> {
                        if (c == '*' && next == '/') {
                            inBlockComment = false
                            i++
                        }
                    }
                    inString -> {
                        sb.append(c)
                        if (escaped) escaped = false
                        else if (c == '\\') escaped = true
                        else if (c == '"') inString = false
                    }
                    c == '"' -> {
                        inString = true
                        sb.append(c)
                    }
                    c == '/' && next == '/' -> {
                        inLineComment = true
                        i++
                    }
                    c == '/' && next == '*' -> {
                        inBlockComment = true
                        i++
                    }
                    else -> sb.append(c)
                }
                i++
            }
            return sb.toString().replace(Regex(",(\\s*[}\\]])"), "$1")
        }
    }
}
