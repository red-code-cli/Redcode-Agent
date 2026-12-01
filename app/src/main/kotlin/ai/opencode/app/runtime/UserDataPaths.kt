package ai.opencode.app.runtime

import java.io.File

/**
 * Per-Firebase-UID directory layout so workspace, projects, chat history, OpenCode config, and
 * isolated connector secrets are never mixed between users on the same device and survive app
 * updates intact outside `ubuntu-rootfs`.
 */
object UserDataPaths {
    private const val OWNER_MARKER = "legacy-home-owner.uid"
    private val UNSAFE_CHARS = Regex("[^A-Za-z0-9._-]")

    fun sanitizeUid(uid: String): String =
        uid.trim().ifEmpty { "anonymous" }.replace(UNSAFE_CHARS, "_")

    fun userdataRoot(filesBaseDir: File): File = File(filesBaseDir, "userdata")

    fun userDir(filesBaseDir: File, uid: String): File =
        File(userdataRoot(filesBaseDir), sanitizeUid(uid))

    fun userHomeDir(filesBaseDir: File, uid: String): File =
        File(userDir(filesBaseDir, uid), "home")

    fun userWorkspaceDir(filesBaseDir: File, uid: String): File =
        File(userDir(filesBaseDir, uid), "workspace")

    fun openCodeConfigDir(filesBaseDir: File, uid: String): File =
        File(userHomeDir(filesBaseDir, uid), ".config/opencode")

    fun openCodeSecretsDir(filesBaseDir: File, uid: String): File =
        File(userHomeDir(filesBaseDir, uid), ".local/share/opencode/redcode-secrets")

    fun ensureUserDirs(filesBaseDir: File, uid: String) {
        userHomeDir(filesBaseDir, uid).mkdirs()
        userWorkspaceDir(filesBaseDir, uid).mkdirs()
        openCodeConfigDir(filesBaseDir, uid).mkdirs()
        openCodeSecretsDir(filesBaseDir, uid).mkdirs()
    }

    /**
     * Migrates pre-multiuser `ubuntu-rootfs/root/` data (projects, chat history, OpenCode config)
     * non-destructively into the first signed-in user's `userdata/{uid}/home/` directory once.
     */
    fun migrateLegacyHomeIfNeeded(filesBaseDir: File, runtimeRootDir: File, uid: String) {
        if (uid.isBlank()) return
        ensureUserDirs(filesBaseDir, uid)
        val metaDir = File(filesBaseDir, "redcode-runtime").apply { mkdirs() }
        val ownerMarker = File(metaDir, OWNER_MARKER)
        val legacyRootHome = File(runtimeRootDir, "root")
        if (!legacyRootHome.exists() || !legacyRootHome.isDirectory) return
        val hasUserContent = legacyRootHome.listFiles()?.isNotEmpty() == true
        if (!hasUserContent) return

        synchronized(this) {
            if (ownerMarker.exists()) {
                val claimedUid = runCatching { ownerMarker.readText().trim() }.getOrDefault("")
                if (claimedUid.isNotBlank() && claimedUid != uid) return
            }
            val targetHome = userHomeDir(filesBaseDir, uid)
            copyMissingRecursively(legacyRootHome, targetHome)
            if (!ownerMarker.exists()) {
                ownerMarker.writeText(uid)
            }
        }
    }

    fun deleteUserData(filesBaseDir: File, uid: String) {
        if (uid.isBlank()) return
        runCatching { userDir(filesBaseDir, uid).deleteRecursively() }
    }

    private fun copyMissingRecursively(src: File, dst: File) {
        if (src.isDirectory) {
            dst.mkdirs()
            src.listFiles()?.forEach { child ->
                copyMissingRecursively(child, File(dst, child.name))
            }
            return
        }
        if (!dst.exists()) {
            dst.parentFile?.mkdirs()
            runCatching { src.copyTo(dst, overwrite = false) }
        }
    }
}
