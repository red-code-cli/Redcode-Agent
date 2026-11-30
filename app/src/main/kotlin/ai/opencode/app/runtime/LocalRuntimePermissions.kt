package ai.opencode.app.runtime

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.core.content.ContextCompat

data class RuntimePermissionActions(
    val hasStorageAccess: () -> Boolean = { false },
    val requestStandardPermissions: () -> Unit = {},
    val requestRuntimePermissions: () -> Unit = {},
)

val LocalRuntimePermissionActions = staticCompositionLocalOf { RuntimePermissionActions() }

fun hasRuntimeStoragePermission(context: Context): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        if (Environment.isExternalStorageManager()) return true
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) ==
            PackageManager.PERMISSION_GRANTED
    }
    return ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) ==
        PackageManager.PERMISSION_GRANTED
}

fun runtimeInitialPermissions(): List<String> {
    val perms = ArrayList<String>()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        perms += Manifest.permission.POST_NOTIFICATIONS
        perms += Manifest.permission.READ_MEDIA_IMAGES
    } else {
        perms += Manifest.permission.READ_EXTERNAL_STORAGE
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q) {
            perms += Manifest.permission.WRITE_EXTERNAL_STORAGE
        }
    }
    return perms
}
