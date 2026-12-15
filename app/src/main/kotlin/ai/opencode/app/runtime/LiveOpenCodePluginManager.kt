package ai.opencode.app.runtime

import ai.opencode.core.dependencies.dependency
import ai.opencode.feature.settings.InstalledPluginItem
import ai.opencode.feature.settings.OpenCodePluginCatalog
import ai.opencode.feature.settings.PluginManagerClient
import ai.opencode.feature.settings.PluginManagerState
import ai.opencode.feature.settings.TerminalLineKind
import ai.opencode.feature.settings.WorkspaceTerminalClient
import ai.opencode.server.OpenCodeClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class LiveOpenCodePluginManager(
    private val localRuntimeProvider: () -> LocalRuntimeClient = { dependency(LocalRuntimeClient) },
    private val openCodeClientProvider: () -> OpenCodeClient = { dependency(OpenCodeClient) },
    private val terminalProvider: () -> WorkspaceTerminalClient = { dependency(WorkspaceTerminalClient) },
    private val npmRegistryBaseUrl: String = "https://registry.npmjs.org",
) : PluginManagerClient {

    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val latestVersionsCache = HashMap<String, String>()
    private val _state = MutableStateFlow(PluginManagerState())
    override val state: StateFlow<PluginManagerState> = _state.asStateFlow()

    override fun refresh(force: Boolean) {
        scope.launch {
            refreshInternal()
        }
    }

    override fun dismissFeedback() {
        _state.update { it.copy(statusMessage = null, errorMessage = null) }
    }

    override fun checkUpdates() {
        scope.launch {
            checkUpdatesInternal()
        }
    }

    override fun startInstallFromCommand(commandOrPackage: String) {
        val parsed = OpenCodePluginCatalog.parseInstallSpecs(commandOrPackage)
        if (parsed.isFailure) {
            val msg = parsed.exceptionOrNull()?.message ?: "Invalid npm command."
            _state.update { it.copy(errorMessage = msg, statusMessage = null) }
            terminalProvider().beginTask("Plugin Install Error", commandOrPackage.trim())
            terminalProvider().appendLine(msg, TerminalLineKind.Error)
            terminalProvider().completeTask(false, msg)
            return
        }
        val specs = parsed.getOrThrow()
        val job = scope.launch {
            installPluginSpecs(specs)
        }
        terminalProvider().registerJob(job)
    }

    override fun startInstallPlugin(packageName: String) {
        val job = scope.launch {
            installPluginSpecs(listOf(packageName))
        }
        terminalProvider().registerJob(job)
    }

    override fun startUpdatePlugin(packageName: String) {
        val job = scope.launch {
            val cleanPkg = stripVersionTag(packageName)
            installPluginSpecs(listOf("$cleanPkg@latest"), isUpdate = true)
        }
        terminalProvider().registerJob(job)
    }

    override fun startUpdateAllPlugins() {
        val outdated = (_state.value.items + _state.value.customInstalled)
            .filter { it.isInstalled && it.hasUpdate }
            .map { "${stripVersionTag(it.packageName)}@latest" }
            .distinct()
        if (outdated.isEmpty()) {
            checkUpdates()
            return
        }
        val job = scope.launch {
            installPluginSpecs(outdated, isUpdate = true)
        }
        terminalProvider().registerJob(job)
    }

    override fun startRemovePlugin(packageName: String) {
        val job = scope.launch {
            removePluginSpec(packageName)
        }
        terminalProvider().registerJob(job)
    }

    internal suspend fun installPluginSpecs(
        specs: List<String>,
        isUpdate: Boolean = false,
    ): Result<Unit> = mutex.withLock {
        val runtime = localRuntimeProvider()
        val terminal = terminalProvider()
        val cleanNames = specs.map { stripVersionTag(it) }.distinct()
        val displayTitle = when {
            isUpdate && cleanNames.size == 1 -> "Updating ${cleanNames.first()}"
            isUpdate -> "Updating ${cleanNames.size} Redcode plugins"
            cleanNames.size == 1 -> "Installing ${cleanNames.first()}"
            else -> "Installing ${cleanNames.size} Redcode plugins"
        }
        val commandLine = "npm --prefix ~/.config/redcode install --save ${specs.joinToString(" ")}"
        terminal.beginTask(title = displayTitle, commandPreview = commandLine)

        _state.update {
            it.copy(
                activePackage = cleanNames.firstOrNull(),
                statusMessage = null,
                errorMessage = null,
            )
        }

        try {
            if (!runtime.isSetupComplete()) {
                terminal.appendLine("Preparing Redcode workspace…", TerminalLineKind.Info)
                val setupRes = runtime.ensureSetupAndStart()
                if (setupRes.isFailure) {
                    val msg = setupRes.exceptionOrNull()?.message ?: "Workspace setup failed."
                    terminal.completeTask(false, msg)
                    _state.update { it.copy(activePackage = null, errorMessage = msg) }
                    refreshInternal()
                    return@withLock Result.failure(IllegalStateException(msg))
                }
            }

            val joinedArgs = specs.joinToString(" ") { "'${it.replace("'", "")}'" }
            val script = """
set -euo pipefail
command -v npm >/dev/null 2>&1 || { echo "Node.js/npm not found in workspace. Install Node/npm or repair runtime."; exit 1; }
mkdir -p /root/.config/redcode /root/.config/redcode/plugins /root/.cache/redcode
if [ ! -f /root/.config/redcode/package.json ]; then
  echo '{"name":"redcode-plugins","private":true}' > /root/.config/redcode/package.json
fi
echo "[redcode] Installing into /root/.config/redcode ..."
npm --prefix /root/.config/redcode install --save --no-audit --no-fund $joinedArgs
echo "[redcode] Updating /root/.config/redcode/redcode.json plugins list ..."
""".trimIndent()

            val res = runtime.runGuestShell(script) { line ->
                terminal.appendLine(line)
            }
            if (res.isFailure) {
                val msg = res.exceptionOrNull()?.message ?: "Plugin installation failed."
                _state.update { it.copy(activePackage = null, errorMessage = msg) }
                terminal.completeTask(false, msg)
                refreshInternal()
                return@withLock Result.failure(res.exceptionOrNull() ?: IllegalStateException(msg))
            }

            val rootDir = runtime.runtimeRootDirectory()
            if (rootDir != null) {
                registerPluginsInConfig(rootDir, cleanNames)
                terminal.appendLine("Registered ${cleanNames.joinToString(", ")} in ~/.config/redcode/redcode.json", TerminalLineKind.Info)
            }

            runCatching {
                openCodeClientProvider().reloadLocation(runtime.buildLocalServer())
                terminal.appendLine("Reloaded Redcode CLI configuration.", TerminalLineKind.Info)
            }

            refreshInternal()
            val okMsg = if (isUpdate) "Plugin(s) updated in ~/.config/redcode" else "Plugin(s) installed in ~/.config/redcode"
            _state.update { it.copy(activePackage = null, statusMessage = okMsg, errorMessage = null) }
            terminal.completeTask(true, okMsg)
            Result.success(Unit)
        } catch (t: CancellationException) {
            _state.update { it.copy(activePackage = null) }
            refreshInternal()
            throw t
        } catch (t: Throwable) {
            val msg = t.message ?: "Plugin install failed."
            _state.update { it.copy(activePackage = null, errorMessage = msg) }
            terminal.completeTask(false, msg)
            refreshInternal()
            Result.failure(t)
        }
    }

    internal suspend fun removePluginSpec(packageName: String): Result<Unit> = mutex.withLock {
        val runtime = localRuntimeProvider()
        val terminal = terminalProvider()
        val cleanName = stripVersionTag(packageName)
        terminal.beginTask(
            title = "Removing $cleanName",
            commandPreview = "npm --prefix ~/.config/redcode uninstall $cleanName",
        )
        _state.update { it.copy(activePackage = cleanName, statusMessage = null, errorMessage = null) }

        try {
            val safeArg = cleanName.replace("'", "")
            val script = """
set -euo pipefail
if command -v npm >/dev/null 2>&1 && [ -d /root/.config/redcode/node_modules ]; then
  npm --prefix /root/.config/redcode uninstall '$safeArg' || true
fi
echo "[redcode] Uninstalled $safeArg"
""".trimIndent()
            val res = runtime.runGuestShell(script) { line -> terminal.appendLine(line) }
            val rootDir = runtime.runtimeRootDirectory()
            if (rootDir != null) {
                unregisterPluginFromConfig(rootDir, cleanName)
                terminal.appendLine("Removed $cleanName from ~/.config/redcode/redcode.json", TerminalLineKind.Info)
            }
            runCatching { openCodeClientProvider().reloadLocation(runtime.buildLocalServer()) }
            refreshInternal()

            if (res.isFailure) {
                val msg = res.exceptionOrNull()?.message ?: "Could not remove $cleanName."
                _state.update { it.copy(activePackage = null, errorMessage = msg) }
                terminal.completeTask(false, msg)
                return@withLock Result.failure(res.exceptionOrNull() ?: IllegalStateException(msg))
            }

            _state.update {
                it.copy(activePackage = null, statusMessage = "$cleanName removed.", errorMessage = null)
            }
            terminal.completeTask(true, "$cleanName removed.")
            Result.success(Unit)
        } catch (t: CancellationException) {
            _state.update { it.copy(activePackage = null) }
            refreshInternal()
            throw t
        } catch (t: Throwable) {
            val msg = t.message ?: "Removal failed."
            _state.update { it.copy(activePackage = null, errorMessage = msg) }
            terminal.completeTask(false, msg)
            refreshInternal()
            Result.failure(t)
        }
    }

    private suspend fun checkUpdatesInternal() {
        _state.update { it.copy(isCheckingUpdates = true, errorMessage = null, statusMessage = "Checking npm updates…") }
        refreshInternal()
        val installedPkgs = (_state.value.items + _state.value.customInstalled)
            .filter { it.isInstalled }
            .map { stripVersionTag(it.packageName) }
            .distinct()

        if (installedPkgs.isEmpty()) {
            _state.update {
                it.copy(
                    isCheckingUpdates = false,
                    statusMessage = "No Redcode plugins installed yet.",
                )
            }
            return
        }

        val fetched = coroutineScope {
            installedPkgs.map { pkg ->
                async(Dispatchers.IO) {
                    pkg to fetchNpmLatestVersion(pkg)
                }
            }.awaitAll()
        }
        for ((pkg, ver) in fetched) {
            if (!ver.isNullOrBlank()) {
                latestVersionsCache[pkg] = ver
            }
        }
        refreshInternal()
        val outdatedCount = (_state.value.items + _state.value.customInstalled).count { it.isInstalled && it.hasUpdate }
        _state.update {
            it.copy(
                isCheckingUpdates = false,
                statusMessage = if (outdatedCount > 0) {
                    "$outdatedCount plugin update(s) available"
                } else {
                    "All installed plugins are up to date"
                },
            )
        }
    }

    private suspend fun refreshInternal() {
        val rootDir = localRuntimeProvider().runtimeRootDirectory()
        val snapshot = withContext(Dispatchers.IO) { scanInstalledPlugins(rootDir) }
        val catalogIds = OpenCodePluginCatalog.top30.map { it.packageName }.toSet()

        val topItems = OpenCodePluginCatalog.top30.map { desc ->
            val installedVer = snapshot.versions[desc.packageName]
            val configured = desc.packageName in snapshot.configured || installedVer != null
            val latestVer = latestVersionsCache[desc.packageName]
            val hasUpdate = configured && !installedVer.isNullOrBlank() && !latestVer.isNullOrBlank() &&
                isRemoteNewer(latestVer, installedVer)
            InstalledPluginItem(
                packageName = desc.packageName,
                displayName = desc.displayName,
                summary = desc.summary,
                category = desc.category,
                isInstalled = configured,
                installedVersion = installedVer,
                latestVersion = latestVer,
                hasUpdate = hasUpdate,
            )
        }

        val extraPackages = (snapshot.configured + snapshot.versions.keys)
            .map { stripVersionTag(it) }
            .distinct()
            .filter { it !in catalogIds }
            .sorted()

        val customItems = extraPackages.map { pkg ->
            val installedVer = snapshot.versions[pkg]
            val latestVer = latestVersionsCache[pkg]
            val hasUpdate = !installedVer.isNullOrBlank() && !latestVer.isNullOrBlank() &&
                isRemoteNewer(latestVer, installedVer)
            InstalledPluginItem(
                packageName = pkg,
                displayName = pkg.substringAfterLast('/'),
                summary = "Installed custom npm plugin ($pkg)",
                category = null,
                isInstalled = true,
                installedVersion = installedVer,
                latestVersion = latestVer,
                hasUpdate = hasUpdate,
            )
        }

        _state.update {
            it.copy(
                isRefreshing = false,
                items = topItems,
                customInstalled = customItems,
            )
        }
    }

    internal data class DiskPluginSnapshot(
        val configured: Set<String>,
        val versions: Map<String, String>,
    )

    internal fun scanInstalledPlugins(rootDir: File?): DiskPluginSnapshot {
        if (rootDir == null || !rootDir.isDirectory) {
            return DiskPluginSnapshot(emptySet(), emptyMap())
        }
        val configDir = File(rootDir, "root/.config/redcode")
        val configured = LinkedHashSet<String>()

        val cfgFile = listOf("redcode.json", "redcode.jsonc")
            .map { File(configDir, it) }
            .firstOrNull { it.isFile }
        if (cfgFile != null) {
            runCatching {
                val rootObj = json.parseToJsonElement(cfgFile.readText()).jsonObject
                val arr = (rootObj["plugins"] ?: rootObj["plugin"])?.jsonArray
                arr?.forEach { elem ->
                    val rawPkg = when (elem) {
                        is JsonPrimitive -> elem.contentOrNull
                        is JsonObject -> elem["package"]?.jsonPrimitive?.contentOrNull
                        else -> null
                    }?.trim()
                    if (!rawPkg.isNullOrBlank() && !rawPkg.startsWith("-")) {
                        configured += stripVersionTag(rawPkg)
                    }
                }
            }
        }

        val versions = LinkedHashMap<String, String>()
        val nodeModules = File(configDir, "node_modules")
        if (nodeModules.isDirectory) {
            nodeModules.listFiles()?.forEach { child ->
                if (!child.isDirectory) return@forEach
                if (child.name.startsWith("@")) {
                    child.listFiles()?.forEach { scopedPkg ->
                        if (scopedPkg.isDirectory) {
                            readPackageVersion(scopedPkg)?.let { ver ->
                                versions["${child.name}/${scopedPkg.name}"] = ver
                            }
                        }
                    }
                } else if (!child.name.startsWith(".")) {
                    readPackageVersion(child)?.let { ver ->
                        versions[child.name] = ver
                    }
                }
            }
        }

        val pkgJson = File(configDir, "package.json")
        if (pkgJson.isFile) {
            runCatching {
                val obj = json.parseToJsonElement(pkgJson.readText()).jsonObject
                obj["dependencies"]?.jsonObject?.forEach { (name, verElem) ->
                    configured += name
                    if (name !in versions) {
                        verElem.jsonPrimitive.contentOrNull?.trimStart('^', '~', '=')?.let { v ->
                            versions[name] = v
                        }
                    }
                }
            }
        }

        return DiskPluginSnapshot(configured = configured, versions = versions)
    }

    internal fun registerPluginsInConfig(rootDir: File, packageNames: List<String>) {
        val configDir = File(rootDir, "root/.config/redcode").apply { mkdirs() }
        val targetFile = File(configDir, "redcode.json")
        val existingObj = readConfigObject(targetFile, configDir)
        val existingList = extractPluginEntries(existingObj).toMutableList()
        val existingNames = existingList.mapNotNull { entryPackageName(it) }.toMutableSet()

        for (pkg in packageNames) {
            val clean = stripVersionTag(pkg)
            if (clean !in existingNames) {
                existingList += JsonPrimitive(clean)
                existingNames += clean
            }
        }

        val updated = buildJsonObject {
            existingObj.forEach { (k, v) ->
                if (k != "plugins" && k != "plugin") put(k, v)
            }
            put("plugins", JsonArray(existingList))
        }
        targetFile.writeText(json.encodeToString(JsonObject.serializer(), updated) + "\n")
    }

    internal fun unregisterPluginFromConfig(rootDir: File, packageName: String) {
        val configDir = File(rootDir, "root/.config/redcode")
        val targetFile = File(configDir, "redcode.json")
        if (!targetFile.isFile) return
        val existingObj = readConfigObject(targetFile, configDir)
        val cleanTarget = stripVersionTag(packageName)
        val filtered = extractPluginEntries(existingObj).filter { entry ->
            val entryName = entryPackageName(entry)
            entryName == null || stripVersionTag(entryName) != cleanTarget
        }
        val updated = buildJsonObject {
            existingObj.forEach { (k, v) ->
                if (k != "plugins" && k != "plugin") put(k, v)
            }
            if (filtered.isNotEmpty()) {
                put("plugins", JsonArray(filtered))
            }
        }
        targetFile.writeText(json.encodeToString(JsonObject.serializer(), updated) + "\n")
    }

    private fun readConfigObject(redcodeJson: File, configDir: File): JsonObject {
        val source = when {
            redcodeJson.isFile -> redcodeJson
            File(configDir, "redcode.jsonc").isFile -> File(configDir, "redcode.jsonc")
            else -> null
        } ?: return JsonObject(emptyMap())
        return runCatching {
            val raw = source.readText()
            if (raw.isBlank()) JsonObject(emptyMap()) else json.parseToJsonElement(raw).jsonObject
        }.getOrDefault(JsonObject(emptyMap()))
    }

    private fun extractPluginEntries(root: JsonObject): List<JsonElement> {
        val rawArr = root["plugins"] ?: root["plugin"] ?: return emptyList()
        return runCatching { rawArr.jsonArray.toList() }.getOrDefault(emptyList())
    }

    private fun entryPackageName(elem: JsonElement): String? = when (elem) {
        is JsonPrimitive -> elem.contentOrNull?.trim()
        is JsonObject -> elem["package"]?.jsonPrimitive?.contentOrNull?.trim()
        else -> null
    }

    private fun readPackageVersion(pkgDir: File): String? {
        val manifest = File(pkgDir, "package.json")
        if (!manifest.isFile) return null
        return runCatching {
            json.parseToJsonElement(manifest.readText()).jsonObject["version"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()
    }

    private fun fetchNpmLatestVersion(packageName: String): String? = runCatching {
        val encoded = URLEncoder.encode(packageName, "UTF-8").replace("+", "%20")
        val req = Request.Builder()
            .url("${npmRegistryBaseUrl.trimEnd('/')}/$encoded/latest")
            .get()
            .header("Accept", "application/json")
            .header("User-Agent", "OpenCode-Android-Plugins")
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val body = resp.body?.string().orEmpty()
            json.parseToJsonElement(body).jsonObject["version"]?.jsonPrimitive?.contentOrNull
        }
    }.getOrNull()

    companion object {
        internal fun stripVersionTag(spec: String): String {
            val trimmed = spec.trim()
            if (trimmed.startsWith("@")) {
                val slashIdx = trimmed.indexOf('/')
                if (slashIdx > 0) {
                    val atAfterScope = trimmed.indexOf('@', startIndex = slashIdx + 1)
                    if (atAfterScope > 0) return trimmed.substring(0, atAfterScope)
                }
                return trimmed
            }
            val atIdx = trimmed.indexOf('@')
            return if (atIdx > 0) trimmed.substring(0, atIdx) else trimmed
        }

        internal fun isRemoteNewer(remoteVersion: String, installedVersion: String): Boolean {
            val r = parseSemverParts(remoteVersion)
            val l = parseSemverParts(installedVersion)
            if (r.isEmpty() || l.isEmpty()) return remoteVersion != installedVersion
            val max = maxOf(r.size, l.size)
            for (i in 0 until max) {
                val rv = r.getOrElse(i) { 0 }
                val lv = l.getOrElse(i) { 0 }
                if (rv != lv) return rv > lv
            }
            return false
        }

        private fun parseSemverParts(raw: String): List<Int> =
            raw.trim()
                .removePrefix("v")
                .removePrefix("V")
                .substringBefore("-")
                .split(".")
                .mapNotNull { it.toIntOrNull() }
    }
}
