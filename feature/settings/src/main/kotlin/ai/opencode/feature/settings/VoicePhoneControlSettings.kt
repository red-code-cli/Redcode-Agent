package ai.opencode.feature.settings

import ai.opencode.core.dependencies.dependency
import ai.opencode.core.sharing.SharedKey
import ai.opencode.core.sharing.shared
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeShape
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.opencode.feature.voice.phonecontrol.PhoneControlPermissionBridge
import ai.opencode.feature.voice.phonecontrol.PhoneControlSharedKeys
import ai.opencode.feature.voice.phonecontrol.PhonePermissionRequirement
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.launch

/**
 * Settings › Voice › Full Phone Control toggles and interactive Permission Center.
 */
internal fun LazyListScope.voicePhoneControlSections() {
    settingsSection(
        key = "phone_control",
        header = null,
    ) {
        PhoneControlToggleSection()
    }
    settingsSection(
        key = "phone_control_permissions",
        header = null,
    ) {
        PhoneControlPermissionsSection()
    }
}

@Composable
private fun PhoneControlToggleSection() {
    val masterOn by remember { shared(PhoneControlSharedKeys.phoneControlEnabled).flow }.collectAsState()
    val a11yOn by remember { shared(PhoneControlSharedKeys.accessibilityControlEnabled).flow }.collectAsState()
    val callsOn by remember { shared(PhoneControlSharedKeys.callsMessagesEnabled).flow }.collectAsState()
    val notifOn by remember { shared(PhoneControlSharedKeys.notificationsEnabled).flow }.collectAsState()
    val settingsOn by remember { shared(PhoneControlSharedKeys.systemSettingsEnabled).flow }.collectAsState()
    val appsOn by remember { shared(PhoneControlSharedKeys.appAutomationEnabled).flow }.collectAsState()
    val visionOn by remember { shared(PhoneControlSharedKeys.liveScreenVisionEnabled).flow }.collectAsState()
    val confirmOn by remember { shared(PhoneControlSharedKeys.confirmSensitiveActions).flow }.collectAsState()
    var expandedCapabilities by rememberSaveable { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OpenCodeIcon(SFSymbol.Sparkles, contentDescription = null, size = 18.dp, tint = MaterialTheme.colorScheme.primary)
            Text(
                stringResource(R.string.settings_voice_phone_control_header),
                style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.SemiBold),
                color = OpenCodeTheme.colors.text,
            )
        }
        SettingsDivider()
        SettingsToggleRow(
            stringResource(R.string.settings_voice_phone_control_enable),
            checked = masterOn,
            onCheckedChange = { shared(PhoneControlSharedKeys.phoneControlEnabled).set(it) },
        )
        if (masterOn) {
            SettingsDivider()
            SettingsRowFrame(onClick = { expandedCapabilities = !expandedCapabilities }) {
                Column(Modifier.weight(1f)) {
                    Text(
                        stringResource(R.string.settings_voice_phone_control_footer),
                        style = SettingsText.summary,
                        color = OpenCodeTheme.colors.secondaryText,
                    )
                }
                OpenCodeIcon(
                    SFSymbol.ChevronRight,
                    contentDescription = null,
                    size = 18.dp,
                    tint = OpenCodeTheme.colors.tertiaryText,
                    modifier = Modifier.rotate(if (expandedCapabilities) 90f else 0f),
                )
            }
            if (expandedCapabilities) {
                ToggleRowWithDivider(R.string.settings_voice_phone_control_accessibility, PhoneControlSharedKeys.accessibilityControlEnabled, a11yOn)
                ToggleRowWithDivider(R.string.settings_voice_phone_control_calls_sms, PhoneControlSharedKeys.callsMessagesEnabled, callsOn)
                ToggleRowWithDivider(R.string.settings_voice_phone_control_notifications, PhoneControlSharedKeys.notificationsEnabled, notifOn)
                ToggleRowWithDivider(R.string.settings_voice_phone_control_system_settings, PhoneControlSharedKeys.systemSettingsEnabled, settingsOn)
                ToggleRowWithDivider(R.string.settings_voice_phone_control_apps_media, PhoneControlSharedKeys.appAutomationEnabled, appsOn)
                ToggleRowWithDivider(R.string.settings_voice_phone_control_vision, PhoneControlSharedKeys.liveScreenVisionEnabled, visionOn)
                ToggleRowWithDivider(R.string.settings_voice_phone_control_confirm, PhoneControlSharedKeys.confirmSensitiveActions, confirmOn)
            }
        }
    }
}

@Composable
private fun ToggleRowWithDivider(titleRes: Int, key: SharedKey<Boolean>, checked: Boolean) {
    SettingsDivider()
    SettingsToggleRow(
        stringResource(titleRes),
        checked = checked,
        onCheckedChange = { shared(key).set(it) },
    )
}

@Composable
private fun PhoneControlPermissionsSection() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val bridge = remember { dependency(PhoneControlPermissionBridge) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var expandedAll by rememberSaveable { mutableStateOf(true) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val summary = remember(refreshTick) { bridge.readSummary(context) }

    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    stringResource(R.string.settings_voice_permissions_header),
                    style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.SemiBold),
                    color = OpenCodeTheme.colors.text,
                )
                Text(
                    stringResource(R.string.settings_voice_permissions_summary, summary.grantedCount, summary.totalCount),
                    style = SettingsText.summary,
                    color = OpenCodeTheme.colors.secondaryText,
                )
            }
            FilledTonalButton(
                onClick = {
                    scope.launch {
                        bridge.requestAllRuntimePermissions()
                        refreshTick++
                    }
                },
                shape = OpenCodeShape.control,
            ) {
                Text(stringResource(R.string.settings_voice_permissions_grant_all), style = OpenCodeTextStyles.footnote.copy(fontWeight = FontWeight.SemiBold))
            }
        }
        SettingsDivider()
        SettingsRowFrame(onClick = { expandedAll = !expandedAll }) {
            Text(
                if (expandedAll) stringResource(R.string.settings_voice_permissions_hide_all)
                else stringResource(R.string.settings_voice_permissions_show_all),
                style = SettingsText.title,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f),
            )
            OpenCodeIcon(
                SFSymbol.ChevronRight,
                contentDescription = null,
                size = 18.dp,
                tint = OpenCodeTheme.colors.tertiaryText,
                modifier = Modifier.rotate(if (expandedAll) 90f else 0f),
            )
        }
        if (expandedAll) {
            Text(
                stringResource(R.string.settings_voice_permissions_footer),
                style = SettingsText.summary,
                color = OpenCodeTheme.colors.secondaryText,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
            permissionEntries.forEach { entry ->
                SettingsDivider()
                val granted = summary.isGranted(entry.requirement)
                SettingsRowFrame(
                    onClick = {
                        scope.launch {
                            bridge.ensureRequirement(entry.requirement)
                            refreshTick++
                        }
                    },
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(stringResource(entry.titleRes), style = SettingsText.title, color = OpenCodeTheme.colors.text)
                        Text(stringResource(entry.descRes), style = SettingsText.summary, color = OpenCodeTheme.colors.secondaryText)
                    }
                    Row(
                        modifier = Modifier
                            .padding(start = 10.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(
                                if (granted) SettingsTint.Green.color().copy(alpha = 0.14f)
                                else MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                            )
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        OpenCodeIcon(
                            if (granted) SFSymbol.CheckmarkCircleFill else SFSymbol.ArrowUpRight,
                            contentDescription = null,
                            size = 14.dp,
                            tint = if (granted) SettingsTint.Green.color() else MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            if (granted) stringResource(R.string.settings_voice_permission_granted)
                            else stringResource(R.string.settings_voice_permission_enable),
                            style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.SemiBold),
                            color = if (granted) SettingsTint.Green.color() else MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }
}

private data class PermissionEntry(
    val requirement: PhonePermissionRequirement,
    val titleRes: Int,
    val descRes: Int,
)

private val permissionEntries = listOf(
    PermissionEntry(PhonePermissionRequirement.Accessibility, R.string.settings_voice_perm_accessibility_title, R.string.settings_voice_perm_accessibility_desc),
    PermissionEntry(PhonePermissionRequirement.Notifications, R.string.settings_voice_perm_notifications_title, R.string.settings_voice_perm_notifications_desc),
    PermissionEntry(PhonePermissionRequirement.Microphone, R.string.settings_voice_perm_microphone_title, R.string.settings_voice_perm_microphone_desc),
    PermissionEntry(PhonePermissionRequirement.PostNotifications, R.string.settings_voice_perm_post_notifications_title, R.string.settings_voice_perm_post_notifications_desc),
    PermissionEntry(PhonePermissionRequirement.PhoneCalls, R.string.settings_voice_perm_calls_title, R.string.settings_voice_perm_calls_desc),
    PermissionEntry(PhonePermissionRequirement.Sms, R.string.settings_voice_perm_sms_title, R.string.settings_voice_perm_sms_desc),
    PermissionEntry(PhonePermissionRequirement.Contacts, R.string.settings_voice_perm_contacts_title, R.string.settings_voice_perm_contacts_desc),
    PermissionEntry(PhonePermissionRequirement.SystemSettings, R.string.settings_voice_perm_system_settings_title, R.string.settings_voice_perm_system_settings_desc),
    PermissionEntry(PhonePermissionRequirement.DoNotDisturb, R.string.settings_voice_perm_dnd_title, R.string.settings_voice_perm_dnd_desc),
    PermissionEntry(PhonePermissionRequirement.Bluetooth, R.string.settings_voice_perm_bluetooth_title, R.string.settings_voice_perm_bluetooth_desc),
    PermissionEntry(PhonePermissionRequirement.CameraTorch, R.string.settings_voice_perm_camera_title, R.string.settings_voice_perm_camera_desc),
    PermissionEntry(PhonePermissionRequirement.Overlay, R.string.settings_voice_perm_overlay_title, R.string.settings_voice_perm_overlay_desc),
)
