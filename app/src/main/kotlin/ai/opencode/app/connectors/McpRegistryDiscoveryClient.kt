package ai.opencode.app.connectors

import ai.opencode.core.log.AppLog
import ai.opencode.server.connectors.DiscoveredMcpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

class McpRegistryDiscoveryClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val registryBaseUrl: String = DEFAULT_REGISTRY_URL,
    private val allowInsecureHttpForTests: Boolean = false,
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun discoverServers(limit: Int = 40): Result<List<DiscoveredMcpServer>> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${registryBaseUrl.trimEnd('/')}/v0/servers?limit=$limit"
            if (!url.startsWith("https://", ignoreCase = true) && !(allowInsecureHttpForTests && url.startsWith("http://", ignoreCase = true))) {
                throw IOException("HTTPS required for MCP registry discovery")
            }
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("User-Agent", USER_AGENT)
                .get()
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("MCP registry returned HTTP ${response.code}")
                }
                parseRegistryPayload(response.body.string())
            }
        }.onFailure { err ->
            AppLog.network.info { "MCP registry discovery offline/unavailable: ${err.javaClass.simpleName}" }
        }
    }

    internal fun parseRegistryPayload(raw: String): List<DiscoveredMcpServer> {
        val root = json.parseToJsonElement(raw).jsonObject
        val items = root["servers"] as? JsonArray ?: return emptyList()
        val result = ArrayList<DiscoveredMcpServer>(items.size)
        for (item in items) {
            val wrapper = item as? JsonObject ?: continue
            val serverObj = (wrapper["server"] as? JsonObject) ?: wrapper
            val name = serverObj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (name.isEmpty()) continue
            val title = serverObj["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifBlank { name }
            val description = serverObj["description"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val version = serverObj["version"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val websiteUrl = serverObj["websiteUrl"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val repoUrl = (serverObj["repository"] as? JsonObject)
                ?.get("url")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val remoteUrl = (serverObj["remotes"] as? JsonArray)
                ?.firstOrNull()?.let { (it as? JsonObject)?.get("url")?.jsonPrimitive?.contentOrNull?.trim() }
                .orEmpty()
            result += DiscoveredMcpServer(
                registryName = name,
                title = title,
                description = description,
                version = version,
                websiteUrl = websiteUrl,
                remoteUrl = remoteUrl,
                repositoryUrl = repoUrl,
            )
        }
        return result
    }

    companion object {
        const val DEFAULT_REGISTRY_URL = "https://registry.modelcontextprotocol.io"
        private const val USER_AGENT = "Redcode-Android-Connector-Registry/1.0"

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }
}
