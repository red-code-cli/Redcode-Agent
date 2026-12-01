package ai.opencode.app.runtime

import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.sharing.SharedKey
import ai.opencode.server.OpenCodeServer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

const val LOCAL_SERVER_HOST = "127.0.0.1"
const val LOCAL_SERVER_PORT = 4440
const val LOCAL_SERVER_URL = "http://$LOCAL_SERVER_HOST:$LOCAL_SERVER_PORT"
const val LOCAL_SERVER_USERNAME = "opencode"
const val LOCAL_SERVER_DEFAULT_PASSWORD = "Redcode"
const val LOCAL_SERVER_DISPLAY_NAME = "Redcode Local"

@Serializable
enum class RuntimeInstallStep(val order: Int, val title: String) {
    PrepareRuntime(1, "Preparing your environment"),
    DownloadRootfs(2, "Downloading system components"),
    VerifyAndExtractRootfs(3, "Setting up system components"),
    ConfigureRuntime(4, "Configuring your workspace"),
    InstallPackages(5, "Installing required packages"),
    InstallOpenCode(6, "Setting up assistant runtime"),
    ConfigureCredentials(7, "Configuring permanent credentials"),
    StartServer(8, "Starting your server"),
}

@Serializable
data class RuntimeInstallState(
    val completedSteps: Set<RuntimeInstallStep> = emptySet(),
    val currentStep: RuntimeInstallStep? = null,
    val rootfsFileName: String = "",
    val rootfsSha256: String = "",
    val opencodeVersion: String = "",
    val runtimeVersion: String = "",
    val opencodeTarballName: String = "",
    val opencodeSha256: String = "",
)

enum class LocalRuntimePhase {
    Idle,
    CheckingEnvironment,
    DownloadingRootfs,
    VerifyingRootfs,
    ExtractingRootfs,
    ConfiguringUbuntu,
    InstallingPackages,
    InstallingOpenCode,
    ConfiguringServer,
    StartingServer,
    Running,
    Failed,
}

data class LocalRuntimeState(
    val phase: LocalRuntimePhase = LocalRuntimePhase.Idle,
    val stepTitle: String = "",
    val detail: String = "",
    val progress: Float? = null,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val opencodeVersion: String? = null,
    val completedSteps: Set<RuntimeInstallStep> = emptySet(),
    val currentStep: RuntimeInstallStep? = null,
    val terminalLines: List<String> = emptyList(),
    val errorMessage: String? = null,
    val serverReady: Boolean = false,
    val permissionsPrompted: Boolean = false,
)

object LocalRuntimeKeys {
    val serverPassword: SharedKey<String> = SharedKey.keychain("local_runtime_server_password", "")
    val setupComplete: SharedKey<Boolean> = SharedKey.appStorage("local_runtime_setup_complete", false)
    val opencodeVersion: SharedKey<String> = SharedKey.appStorage("local_runtime_opencode_version", "")
    val runtimeVersion: SharedKey<String> = SharedKey.appStorage("local_runtime_version", "")
    val installStateJson: SharedKey<String> = SharedKey.appStorage("local_runtime_install_state", "")
}

interface LocalRuntimeClient {
    val isManagedRuntimeEnabled: Boolean
    val state: StateFlow<LocalRuntimeState>
    fun isSetupComplete(): Boolean
    fun hasInstalledRuntimeOnDisk(): Boolean
    fun needsBundledUpgrade(): Boolean = false
    fun setActiveUser(uid: String?) {}
    fun activeUserHomeDir(): java.io.File? = null
    fun activeUserWorkspaceDir(): java.io.File? = null
    fun getOrCreateServerPassword(): String
    fun buildLocalServer(): OpenCodeServer
    suspend fun isServerHealthy(): Boolean
    suspend fun ensureSetupAndStart(): Result<OpenCodeServer>
    suspend fun startServerIfReady(): Result<OpenCodeServer>
    fun stopServer()
    fun markPermissionsPrompted()

    companion object Key : DependencyKey<LocalRuntimeClient> {
        private val inertState = MutableStateFlow(LocalRuntimeState())

        override val liveValue: LocalRuntimeClient by lazy { LiveLocalRuntimeClient() }

        override val testValue: LocalRuntimeClient = object : LocalRuntimeClient {
            override val isManagedRuntimeEnabled: Boolean = false
            override val state: StateFlow<LocalRuntimeState> = inertState
            override fun isSetupComplete(): Boolean = false
            override fun hasInstalledRuntimeOnDisk(): Boolean = false
            override fun getOrCreateServerPassword(): String = LOCAL_SERVER_DEFAULT_PASSWORD
            override fun buildLocalServer(): OpenCodeServer =
                OpenCodeServer(
                    url = LOCAL_SERVER_URL,
                    username = LOCAL_SERVER_USERNAME,
                    password = LOCAL_SERVER_DEFAULT_PASSWORD,
                    name = LOCAL_SERVER_DISPLAY_NAME,
                )

            override suspend fun isServerHealthy(): Boolean = false
            override suspend fun ensureSetupAndStart(): Result<OpenCodeServer> = Result.success(buildLocalServer())
            override suspend fun startServerIfReady(): Result<OpenCodeServer> = Result.success(buildLocalServer())
            override fun stopServer() {}
            override fun markPermissionsPrompted() {}
        }
    }
}
