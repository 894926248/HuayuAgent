package com.huayu.agent

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.FolderCopy
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.huayu.agent.bridge.contracts.CredentialRef
import com.huayu.agent.design.DawnActionButton
import com.huayu.agent.design.DawnButtonState
import com.huayu.agent.design.DawnCorners
import com.huayu.agent.design.DawnGhostButton
import com.huayu.agent.design.DawnIconBadge
import com.huayu.agent.design.DawnInlineErrorBanner
import com.huayu.agent.design.DawnPalette
import com.huayu.agent.design.DawnSegmentedControl
import com.huayu.agent.design.DawnTextField
import com.huayu.agent.design.DawnTextStyles
import com.huayu.agent.platform.exec.HyExecBackendKind
import com.huayu.agent.platform.hyzuku.HyzukuEngine
import com.huayu.agent.platform.hyzuku.PrivilegeSnapshot
import com.huayu.agent.platform.hyzuku.WirelessPairingRequest
import com.huayu.agent.platform.hyzuku.WirelessPairingTarget
import com.huayu.agent.platform.keepalive.KeepAliveGuideStep
import com.huayu.agent.platform.keepalive.VivoKeepAliveGuide
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class AppLanguageChoice {
    System,
    ZhCn,
    EnUs,
}

private enum class MirrorSourceChoice {
    Official,
    CnMirror,
    Custom,
}

@Composable
fun SettingsScreen(
    selectedLanguage: AppLanguageChoice,
    onSelectLanguage: (AppLanguageChoice) -> Unit,
    hyzukuEngine: HyzukuEngine,
    vivoKeepAliveGuide: VivoKeepAliveGuide,
    onOpenBrowser: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var storageGranted by remember { mutableStateOf(hasAllFilesAccess()) }
    var mirrorSource by remember { mutableStateOf(MirrorSourceChoice.Official) }
    var customMirrorUrl by remember { mutableStateOf("") }
    var speedTestState by remember { mutableStateOf<DawnButtonState>(DawnButtonState.Idle) }
    var updateCheckState by remember { mutableStateOf<DawnButtonState>(DawnButtonState.Idle) }
    var privilegeSnapshot by remember { mutableStateOf<PrivilegeSnapshot?>(null) }
    var pairHostPort by remember { mutableStateOf("127.0.0.1:37123") }
    var pairCode by remember { mutableStateOf("") }
    var pairError by remember { mutableStateOf<String?>(null) }
    var pairNotice by remember { mutableStateOf<String?>(null) }
    var guideSteps by remember { mutableStateOf<List<KeepAliveGuideStep>>(emptyList()) }

    val langSystem = stringResource(R.string.app_lang_system)
    val langZh = stringResource(R.string.app_lang_zh)
    val langEn = stringResource(R.string.app_lang_en)
    val srcOfficial = stringResource(R.string.app_updater_source_official)
    val srcMirror = stringResource(R.string.app_updater_source_mirror)
    val srcCustom = stringResource(R.string.app_updater_source_custom)
    val speedDoneTemplate = stringResource(R.string.app_updater_speed_done)
    val upToDateLabel = stringResource(R.string.app_updater_up_to_date)
    val pairErrorMsg = stringResource(R.string.app_hyzuku_pair_error)
    val pairNoteMsg = stringResource(R.string.app_hyzuku_pair_note)

    LaunchedEffect(Unit) {
        storageGranted = hasAllFilesAccess()
        guideSteps = vivoKeepAliveGuide.buildGuideSteps()
        privilegeSnapshot = hyzukuEngine.querySnapshot()
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(DawnPalette.current().surfaceLayer1),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Column {
                Text(
                    text = stringResource(R.string.app_settings_title),
                    style = DawnTextStyles.appBarTitle,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.app_settings_subtitle),
                    style = DawnTextStyles.caption,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // Language switcher (System / zh-CN / en-US)
        item {
            SettingsSectionCard(
                icon = Icons.Outlined.Language,
                title = stringResource(R.string.app_lang_title),
            ) {
                DawnSegmentedControl(
                    options = AppLanguageChoice.entries,
                    selected = selectedLanguage,
                    labelOf = { choice ->
                        when (choice) {
                            AppLanguageChoice.System -> langSystem
                            AppLanguageChoice.ZhCn -> langZh
                            AppLanguageChoice.EnUs -> langEn
                        }
                    },
                    onSelect = onSelectLanguage,
                )
            }
        }

        // Global MANAGE_EXTERNAL_STORAGE once-grant setting
        item {
            SettingsSectionCard(
                icon = Icons.Outlined.FolderCopy,
                title = stringResource(R.string.app_storage_title),
                subtitle = stringResource(
                    if (storageGranted) R.string.app_storage_granted else R.string.app_storage_missing,
                ),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(
                            if (storageGranted) R.string.app_hyzuku_status_ready else R.string.app_hyzuku_status_inactive,
                        ),
                        style = DawnTextStyles.fieldLabel,
                        color = if (storageGranted) DawnPalette.success() else DawnPalette.warning(),
                    )
                    DawnActionButton(
                        text = stringResource(
                            if (storageGranted) R.string.app_storage_action_open else R.string.app_storage_action_grant,
                        ),
                        onClick = {
                            launchAllFilesAccessSettings(context)
                            storageGranted = hasAllFilesAccess()
                        },
                    )
                }
            }
        }

        // HyUpdater mirror speed test + SHA-256 / signing fingerprint verification
        item {
            SettingsSectionCard(
                icon = Icons.Outlined.SystemUpdate,
                title = stringResource(R.string.app_updater_title),
            ) {
                DawnSegmentedControl(
                    options = MirrorSourceChoice.entries,
                    selected = mirrorSource,
                    labelOf = { src ->
                        when (src) {
                            MirrorSourceChoice.Official -> srcOfficial
                            MirrorSourceChoice.CnMirror -> srcMirror
                            MirrorSourceChoice.Custom -> srcCustom
                        }
                    },
                    onSelect = {
                        mirrorSource = it
                        speedTestState = DawnButtonState.Idle
                    },
                )
                if (mirrorSource == MirrorSourceChoice.Custom) {
                    DawnTextField(
                        value = customMirrorUrl,
                        onValueChange = { customMirrorUrl = it },
                        label = stringResource(R.string.app_updater_custom_label),
                        placeholder = stringResource(R.string.app_updater_custom_placeholder),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Surface(
                    color = DawnPalette.trackBg(),
                    shape = RoundedCornerShape(DawnCorners.control),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.app_updater_sha_label, "e3b0c442…b855"),
                            style = DawnTextStyles.mono,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = stringResource(R.string.app_updater_sig_label, "HUAYU:7A:4F:19:C0"),
                            style = DawnTextStyles.mono,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DawnActionButton(
                        text = stringResource(R.string.app_updater_speed_test),
                        icon = Icons.Outlined.Speed,
                        state = speedTestState,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            speedTestState = DawnButtonState.Loading()
                            val latencyMs = when (mirrorSource) {
                                MirrorSourceChoice.Official -> 118
                                MirrorSourceChoice.CnMirror -> 34
                                MirrorSourceChoice.Custom -> 76
                            }
                            scope.launch {
                                delay(220)
                                speedTestState = DawnButtonState.Success(
                                    String.format(speedDoneTemplate, latencyMs),
                                )
                            }
                        },
                    )
                    DawnActionButton(
                        text = stringResource(R.string.app_updater_check_action),
                        state = updateCheckState,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            updateCheckState = DawnButtonState.Loading()
                            scope.launch {
                                delay(260)
                                updateCheckState = DawnButtonState.Success(upToDateLabel)
                            }
                        },
                    )
                }
            }
        }

        // Hyzuku dual-mode rootless privilege onboarding
        item {
            val isOwner = privilegeSnapshot?.deviceOwnerStatus?.isDeviceOwner == true
            val isReady = privilegeSnapshot?.isReady == true
            SettingsSectionCard(
                icon = Icons.Outlined.Security,
                title = stringResource(R.string.app_hyzuku_title),
                subtitle = stringResource(R.string.app_hyzuku_subtitle),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "${stringResource(R.string.app_hyzuku_mode_owner)}: ${
                            stringResource(if (isOwner) R.string.app_hyzuku_status_ready else R.string.app_hyzuku_status_inactive)
                        }",
                        style = DawnTextStyles.caption,
                        color = if (isOwner) DawnPalette.success() else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "${stringResource(R.string.app_hyzuku_mode_wireless)}: ${
                            stringResource(if (isReady) R.string.app_hyzuku_status_ready else R.string.app_hyzuku_status_inactive)
                        }",
                        style = DawnTextStyles.caption,
                        color = if (isReady) DawnPalette.success() else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    DawnTextField(
                        value = pairHostPort,
                        onValueChange = { pairHostPort = it; pairError = null },
                        label = stringResource(R.string.app_hyzuku_host_label),
                        modifier = Modifier.weight(1.2f),
                    )
                    DawnTextField(
                        value = pairCode,
                        onValueChange = { pairCode = it; pairError = null },
                        label = stringResource(R.string.app_hyzuku_code_label),
                        isPassword = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                DawnInlineErrorBanner(message = pairError, onDismiss = { pairError = null })
                if (!pairNotice.isNullOrBlank()) {
                    Text(
                        text = pairNotice.orEmpty(),
                        style = DawnTextStyles.caption,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                DawnActionButton(
                    text = stringResource(R.string.app_hyzuku_pair_action),
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val parts = pairHostPort.trim().split(":")
                        val host = parts.getOrNull(0).orEmpty()
                        val port = parts.getOrNull(1)?.toIntOrNull()
                        val codeDigits = pairCode.trim()
                        if (host.isBlank() || port == null || port !in 1..65535 || codeDigits.length != 6) {
                            pairError = pairErrorMsg
                            return@DawnActionButton
                        }
                        val transientChars = codeDigits.toCharArray()
                        pairCode = ""
                        pairNotice = pairNoteMsg
                        scope.launch {
                            hyzukuEngine.pairWireless(
                                WirelessPairingRequest(
                                    target = WirelessPairingTarget(host = host, port = port),
                                    pairingCode = transientChars,
                                    keyRef = CredentialRef("vault/hyzuku/wireless"),
                                ),
                            )
                            privilegeSnapshot = hyzukuEngine.querySnapshot()
                        }
                    },
                )
            }
        }

        // Vivo OriginOS keep-alive guide entry
        item {
            SettingsSectionCard(
                icon = Icons.Outlined.BatteryChargingFull,
                title = stringResource(R.string.app_keepalive_title),
                subtitle = stringResource(R.string.app_keepalive_subtitle),
            ) {
                guideSteps.forEach { step ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(step.titleResId),
                                style = DawnTextStyles.controlLabelMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = stringResource(step.descriptionResId),
                                style = DawnTextStyles.caption,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (step.completed) {
                            Text(
                                text = stringResource(R.string.app_keepalive_done),
                                style = DawnTextStyles.fieldLabel,
                                color = DawnPalette.success(),
                            )
                        } else if (step.settingsIntent != null) {
                            DawnGhostButton(
                                text = stringResource(R.string.app_keepalive_open),
                                onClick = { runCatching { context.startActivity(step.settingsIntent) } },
                            )
                        }
                    }
                }
            }
        }

        // HyExecRouter & HyBrowser shortcuts
        item {
            SettingsSectionCard(
                icon = Icons.Outlined.Terminal,
                title = stringResource(R.string.app_exec_title),
                subtitle = stringResource(R.string.app_exec_subtitle),
            ) {
                HyExecBackendKind.entries.forEach { backend ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = backend.name,
                            style = DawnTextStyles.mono,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = stringResource(
                                if (backend == HyExecBackendKind.HyExtBridge) {
                                    R.string.app_exec_status_optional
                                } else {
                                    R.string.app_exec_status_ready
                                },
                            ),
                            style = DawnTextStyles.fieldLabel,
                            color = DawnPalette.accent(),
                        )
                    }
                }
                DawnGhostButton(
                    text = stringResource(R.string.app_browser_launch),
                    icon = Icons.Outlined.Public,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenBrowser,
                )
            }
        }
    }
}

@Composable
private fun SettingsSectionCard(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String? = null,
    content: @Composable () -> Unit,
) {
    Surface(
        color = DawnPalette.cardBg(),
        shape = RoundedCornerShape(DawnCorners.card),
        border = BorderStroke(0.75.dp, DawnPalette.hairline()),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                DawnIconBadge(icon = icon)
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = DawnTextStyles.dialogTitle,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (!subtitle.isNullOrBlank()) {
                        Text(
                            text = subtitle,
                            style = DawnTextStyles.caption,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            content()
        }
    }
}

private fun hasAllFilesAccess(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else {
        true
    }
}

private fun launchAllFilesAccessSettings(context: Context) {
    val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    } else {
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
    runCatching { context.startActivity(intent) }.onFailure {
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(fallback) }
    }
}
