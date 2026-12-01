package ai.opencode.app.runtime

import android.content.Context
import com.google.android.play.core.assetpacks.AssetPackManagerFactory
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

@Serializable
data class BundledRuntimeManifest(
    val runtimeVersion: String = BundledRuntimeSource.BUNDLED_RUNTIME_VERSION,
    val opencodeVersion: String = BundledRuntimeSource.PINNED_OPENCODE_VERSION,
    val rootfsSha256: String = "",
    val rootfsSizeBytes: Long = 0L,
)

data class OpenedRuntimeArchive(
    val stream: InputStream,
    val totalBytes: Long,
    val sourceLabel: String,
)

/**
 * Locates the bundled Ubuntu rootfs + OpenCode archive from either:
 * 1) Play Asset Delivery install-time asset pack (`runtime_asset_pack`), or
 * 2) Direct APK / debug `assets/runtime/ubuntu-rootfs.tar.gz`.
 */
class BundledRuntimeSource(
    private val context: Context,
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun readManifest(): BundledRuntimeManifest {
        val packAssetsPath = resolveAssetPackDir()
        if (packAssetsPath != null) {
            val manifestFile = File(packAssetsPath, BUNDLED_MANIFEST_ASSET_PATH)
            if (manifestFile.exists()) {
                runCatching {
                    return json.decodeFromString(BundledRuntimeManifest.serializer(), manifestFile.readText())
                }
            }
        }
        runCatching {
            context.assets.open(BUNDLED_MANIFEST_ASSET_PATH).bufferedReader().use { reader ->
                return json.decodeFromString(BundledRuntimeManifest.serializer(), reader.readText())
            }
        }
        return BundledRuntimeManifest()
    }

    fun openRootfsArchive(): OpenedRuntimeArchive {
        val packAssetsPath = resolveAssetPackDir()
        if (packAssetsPath != null) {
            val packArchive = File(packAssetsPath, BUNDLED_ROOTFS_ASSET_PATH)
            if (packArchive.exists() && packArchive.length() > 0L) {
                return OpenedRuntimeArchive(
                    stream = FileInputStream(packArchive),
                    totalBytes = packArchive.length(),
                    sourceLabel = "asset-pack",
                )
            }
        }
        val length = runCatching {
            context.assets.openFd(BUNDLED_ROOTFS_ASSET_PATH).use { it.length }
        }.getOrDefault(-1L)
        val stream = context.assets.open(BUNDLED_ROOTFS_ASSET_PATH)
        return OpenedRuntimeArchive(
            stream = stream,
            totalBytes = if (length > 0L) length else 140L * 1024L * 1024L,
            sourceLabel = "assets",
        )
    }

    private fun resolveAssetPackDir(): File? = runCatching {
        val manager = AssetPackManagerFactory.getInstance(context)
        val location = manager.getPackLocation(ASSET_PACK_NAME) ?: return@runCatching null
        val path = location.assetsPath() ?: return@runCatching null
        File(path).takeIf { it.exists() }
    }.getOrNull()

    companion object {
        const val ASSET_PACK_NAME = "runtime_asset_pack"
        const val BUNDLED_ROOTFS_ASSET_PATH = "runtime/ubuntu-rootfs.tar.gz"
        const val BUNDLED_MANIFEST_ASSET_PATH = "runtime/runtime-manifest.json"
        const val BUNDLED_RUNTIME_VERSION = "2026.12.01-ubuntu24.04.5-opencode-v2.4.3"
        const val PINNED_OPENCODE_VERSION = "v2.4.3"
    }
}
