package ai.opencode.feature.settings

import ai.opencode.core.R as CoreR
import ai.opencode.core.auth.AuthClient
import ai.opencode.core.auth.AuthRecentLoginRequiredException
import ai.opencode.core.auth.AuthState
import ai.opencode.core.auth.AuthUser
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.ui.OpenCodeAlertDialog
import ai.opencode.core.ui.OpenCodeTextField
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URL

@Composable
internal fun ProfileAvatar(
    user: AuthUser,
    size: Dp,
    modifier: Modifier = Modifier,
) {
    val colors = OpenCodeTheme.colors
    var bitmap by remember(user.photoUrl) { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(user.photoUrl) {
        val raw = user.photoUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return@LaunchedEffect
        bitmap = withContext(Dispatchers.IO) {
            runCatching {
                val conn = URL(raw).openConnection().apply {
                    connectTimeout = 5_000
                    readTimeout = 5_000
                }
                conn.getInputStream().use { stream ->
                    BitmapFactory.decodeStream(stream)?.asImageBitmap()
                }
            }.getOrNull()
        }
    }

    val initial = (user.displayName.ifBlank { user.email }.trim().firstOrNull() ?: 'R').uppercaseChar().toString()
    val fontSize = (size.value * 0.42f).sp

    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
        contentAlignment = Alignment.Center,
    ) {
        val loaded = bitmap
        if (loaded != null) {
            Image(
                bitmap = loaded,
                contentDescription = user.displayName,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Text(
                text = initial,
                style = OpenCodeTextStyles.title2.copy(fontSize = fontSize, fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
internal fun ProfileSettingsView(store: SettingsStore) {
    val authClient = remember { dependency(AuthClient) }
    val authState by authClient.state.collectAsState()
    val user = (authState as? AuthState.Authenticated)?.user
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    var showEditNameDialog by rememberSaveable { mutableStateOf(false) }
    var nameDraft by rememberSaveable { mutableStateOf("") }
    var nameError by rememberSaveable { mutableStateOf<String?>(null) }

    var showLogoutDialog by rememberSaveable { mutableStateOf(false) }
    var showDeleteDialog by rememberSaveable { mutableStateOf(false) }
    var showPasswordReauthDialog by rememberSaveable { mutableStateOf(false) }
    var reauthPassword by rememberSaveable { mutableStateOf("") }
    var showGoogleReauthDialog by rememberSaveable { mutableStateOf(false) }

    var busy by remember { mutableStateOf(false) }
    var errorDialogMessage by remember { mutableStateOf<String?>(null) }

    CompositionLocalProvider(LocalSettingsRowIcons provides true) {
        SettingsPageScaffold(title = stringResource(R.string.profile_title), store = store) {
            if (user != null) {
                item(key = "profile-header") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        ProfileAvatar(user = user, size = 72.dp)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = user.displayName.ifBlank { stringResource(R.string.profile_member_fallback) },
                            style = OpenCodeTextStyles.title2.copy(fontWeight = FontWeight.SemiBold),
                            color = OpenCodeTheme.colors.strongText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = user.email,
                            style = OpenCodeTextStyles.subheadline,
                            color = OpenCodeTheme.colors.secondaryText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                settingsSection(key = "profile-actions") {
                    SettingsRow(
                        title = stringResource(R.string.profile_edit_name),
                        symbol = "person.fill",
                        tint = SettingsTint.Blue,
                    ) {
                        if (!busy) {
                            nameDraft = user.displayName
                            nameError = null
                            showEditNameDialog = true
                        }
                    }
                    SettingsDivider(inset = true)
                    SettingsRow(
                        title = stringResource(R.string.settings_account_logout),
                        symbol = "power",
                        tint = SettingsTint.Gray,
                    ) {
                        if (!busy) showLogoutDialog = true
                    }
                }

                settingsSection(key = "profile-danger") {
                    SettingsRow(
                        title = stringResource(R.string.settings_account_delete),
                        symbol = "trash",
                        tint = SettingsTint.Red,
                    ) {
                        if (!busy) showDeleteDialog = true
                    }
                }
            }
        }
    }

    if (showEditNameDialog && user != null) {
        val emptyError = stringResource(R.string.profile_edit_name_empty)
        val saveError = stringResource(R.string.profile_edit_name_error)
        OpenCodeAlertDialog(
            onDismissRequest = { if (!busy) showEditNameDialog = false },
            title = { Text(stringResource(R.string.profile_edit_name_title)) },
            text = {
                OpenCodeTextField(
                    value = nameDraft,
                    onValueChange = {
                        nameDraft = it
                        nameError = null
                    },
                    label = stringResource(R.string.profile_edit_name),
                    placeholder = stringResource(R.string.profile_edit_name_placeholder),
                    isError = nameError != null,
                    supportingText = nameError,
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        val trimmed = nameDraft.trim()
                        if (trimmed.isEmpty()) {
                            nameError = emptyError
                            return@TextButton
                        }
                        busy = true
                        scope.launch {
                            val res = authClient.updateDisplayName(trimmed)
                            busy = false
                            if (res.isSuccess) {
                                showEditNameDialog = false
                            } else {
                                errorDialogMessage = saveError
                            }
                        }
                    },
                ) { Text(stringResource(CoreR.string.common_save)) }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { showEditNameDialog = false }) {
                    Text(stringResource(CoreR.string.common_cancel))
                }
            },
        )
    }

    if (showLogoutDialog) {
        OpenCodeAlertDialog(
            onDismissRequest = { if (!busy) showLogoutDialog = false },
            title = { Text(stringResource(R.string.settings_account_logout_confirm_title)) },
            text = { Text(stringResource(R.string.settings_account_logout_confirm_message)) },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        scope.launch {
                            authClient.signOut()
                            busy = false
                            showLogoutDialog = false
                        }
                    },
                ) { Text(stringResource(R.string.settings_account_logout)) }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { showLogoutDialog = false }) {
                    Text(stringResource(CoreR.string.common_cancel))
                }
            },
        )
    }

    if (showDeleteDialog && user != null) {
        val deleteErrorText = stringResource(R.string.settings_account_delete_error)
        OpenCodeAlertDialog(
            onDismissRequest = { if (!busy) showDeleteDialog = false },
            title = { Text(stringResource(R.string.settings_account_delete_confirm_title)) },
            text = { Text(stringResource(R.string.settings_account_delete_confirm_message)) },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        scope.launch {
                            val res = authClient.deleteAccount()
                            busy = false
                            showDeleteDialog = false
                            res.onFailure { err ->
                                if (err is AuthRecentLoginRequiredException) {
                                    if (user.isGoogleUser) {
                                        showGoogleReauthDialog = true
                                    } else {
                                        reauthPassword = ""
                                        showPasswordReauthDialog = true
                                    }
                                } else {
                                    errorDialogMessage = deleteErrorText
                                }
                            }
                        }
                    },
                ) {
                    Text(
                        stringResource(CoreR.string.common_delete),
                        color = OpenCodeTheme.colors.destructive,
                    )
                }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { showDeleteDialog = false }) {
                    Text(stringResource(CoreR.string.common_cancel))
                }
            },
        )
    }

    if (showPasswordReauthDialog) {
        val deleteErrorText = stringResource(R.string.settings_account_delete_error)
        OpenCodeAlertDialog(
            onDismissRequest = { if (!busy) showPasswordReauthDialog = false },
            title = { Text(stringResource(R.string.profile_reauth_password_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.profile_reauth_password_message))
                    OpenCodeTextField(
                        value = reauthPassword,
                        onValueChange = { reauthPassword = it },
                        label = stringResource(R.string.profile_reauth_password_label),
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && reauthPassword.isNotEmpty(),
                    onClick = {
                        busy = true
                        scope.launch {
                            val res = authClient.reauthenticateAndDeleteAccount(password = reauthPassword)
                            busy = false
                            showPasswordReauthDialog = false
                            reauthPassword = ""
                            if (res.isFailure) {
                                errorDialogMessage = deleteErrorText
                            }
                        }
                    },
                ) {
                    Text(
                        stringResource(CoreR.string.common_delete),
                        color = OpenCodeTheme.colors.destructive,
                    )
                }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { showPasswordReauthDialog = false }) {
                    Text(stringResource(CoreR.string.common_cancel))
                }
            },
        )
    }

    if (showGoogleReauthDialog) {
        val deleteErrorText = stringResource(R.string.settings_account_delete_error)
        OpenCodeAlertDialog(
            onDismissRequest = { if (!busy) showGoogleReauthDialog = false },
            title = { Text(stringResource(R.string.profile_reauth_google_title)) },
            text = { Text(stringResource(R.string.profile_reauth_google_message)) },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        scope.launch {
                            val res = authClient.reauthenticateAndDeleteAccount(activityContext = context)
                            busy = false
                            showGoogleReauthDialog = false
                            if (res.isFailure) {
                                errorDialogMessage = deleteErrorText
                            }
                        }
                    },
                ) {
                    Text(
                        stringResource(R.string.profile_reauth_google_button),
                        color = OpenCodeTheme.colors.destructive,
                    )
                }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { showGoogleReauthDialog = false }) {
                    Text(stringResource(CoreR.string.common_cancel))
                }
            },
        )
    }

    errorDialogMessage?.let { msg ->
        OpenCodeAlertDialog(
            onDismissRequest = { errorDialogMessage = null },
            title = { Text(stringResource(R.string.profile_title)) },
            text = { Text(msg) },
            confirmButton = {
                TextButton(onClick = { errorDialogMessage = null }) {
                    Text(stringResource(CoreR.string.common_ok))
                }
            },
        )
    }
}
