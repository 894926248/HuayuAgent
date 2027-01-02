package com.huayu.agent

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Group
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.VerifiedUser
import com.huayu.agent.design.DawnRoundedIcons
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.huayu.agent.design.DawnActionButton
import com.huayu.agent.design.DawnBadgeTone
import com.huayu.agent.design.DawnBottomSheet
import com.huayu.agent.design.DawnCorners
import com.huayu.agent.design.DawnDestructiveButton
import com.huayu.agent.design.DawnDialog
import com.huayu.agent.design.DawnEmptyState
import com.huayu.agent.design.DawnGhostButton
import com.huayu.agent.design.DawnGroupDivider
import com.huayu.agent.design.DawnInlineErrorBanner
import com.huayu.agent.design.DawnListRow
import com.huayu.agent.design.DawnMotion
import com.huayu.agent.design.DawnPalette
import com.huayu.agent.design.DawnProcessToggleRow
import com.huayu.agent.design.DawnSectionGroup
import com.huayu.agent.design.DawnSegmentedControl
import com.huayu.agent.design.DawnStatusBadge
import com.huayu.agent.design.DawnSwitchRow
import com.huayu.agent.design.DawnTextField
import com.huayu.agent.design.DawnTextStyles
import com.huayu.agent.platform.exec.HyCliCatalog
import com.huayu.agent.platform.exec.HyCliCatalogEntry
import com.huayu.agent.platform.exec.HyCliError
import com.huayu.agent.platform.exec.HyCliInstallMetadata
import com.huayu.agent.platform.exec.HyCliInstallMethod
import com.huayu.agent.platform.exec.HyCliInstallState
import com.huayu.agent.platform.exec.HyCliStatus
import com.huayu.agent.platform.exec.HyExecBackendKind
import com.huayu.agent.platform.hyzuku.PrivilegeSnapshot
import com.huayu.agent.platform.keepalive.KeepAliveGuideStep
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.huayu.agent.platform.exec.AccountRecord
import com.huayu.agent.platform.exec.HyCliAccountStore
import com.huayu.agent.platform.exec.HyGeminiOAuthManager
import com.huayu.agent.platform.exec.HyGeminiOAuthManager.State as OAuthState
import com.huayu.agent.platform.exec.HyNodeRunner
import com.huayu.agent.platform.exec.HyNpmRegistryInstaller
import androidx.compose.ui.platform.LocalContext
import android.content.Intent
import android.net.Uri
import java.io.File
import com.huayu.agent.platform.exec.HyCliRuntimeKind
import com.huayu.agent.platform.exec.HyLinuxBridgeClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

internal enum class UpdateChannelChoice {
    Stable,
    Beta,
}

/** Per-CLI UI state backed strictly by `HyCliInstaller` with zero secret material. */
@Immutable
internal data class CliRowUiState(
    val installState: HyCliInstallState = HyCliInstallState.Idle,
    val status: HyCliStatus? = null,
    val metadata: HyCliInstallMetadata? = null,
    val progressFraction: Float = 0f,
    val checking: Boolean = false,
    val uninstalling: Boolean = false,
    val cancelling: Boolean = false,
    val missingRuntime: Boolean = false,
    val missingRuntimeReason: String? = null,
    val rawError: HyCliError? = null,
    val errorMessage: String? = null,
    val notice: String? = null,
) {
    val isInstallingOrUpgrading: Boolean
        get() = installState is HyCliInstallState.ResolvingBackend ||
            installState is HyCliInstallState.Downloading ||
            installState is HyCliInstallState.Installing ||
            installState is HyCliInstallState.Verifying

    val isBusy: Boolean
        get() = isInstallingOrUpgrading || checking || uninstalling

    val installedVersion: String?
        get() = when {
            status is HyCliStatus.Installed -> status.version
            installState is HyCliInstallState.Installed -> installState.metadata.version
            metadata != null -> metadata.version
            else -> null
        }

    val activeBackend: HyExecBackendKind?
        get() = when {
            status is HyCliStatus.Installed -> status.backend
            installState is HyCliInstallState.Installed -> installState.metadata.backend
            installState is HyCliInstallState.Downloading -> installState.backend
            installState is HyCliInstallState.Installing -> installState.backend
            installState is HyCliInstallState.Verifying -> installState.backend
            metadata != null -> metadata.backend
            else -> null
        }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LanguagePickerSheet(
    selected: AppLanguageChoice,
    onSelect: (AppLanguageChoice) -> Unit,
    onDismiss: () -> Unit,
) {
    DawnBottomSheet(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.app_lang_title),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            DawnSectionGroup {
                AppLanguageChoice.entries.forEachIndexed { index, choice ->
                    val label = when (choice) {
                        AppLanguageChoice.System -> stringResource(R.string.app_lang_system)
                        AppLanguageChoice.ZhCn -> stringResource(R.string.app_lang_zh)
                        AppLanguageChoice.EnUs -> stringResource(R.string.app_lang_en)
                    }
                    DawnListRow(
                        title = label,
                        trailing = if (choice == selected) {
                            {
                                Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = null,
                                    tint = DawnPalette.accent(),
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        } else {
                            null
                        },
                        showDivider = index < AppLanguageChoice.entries.lastIndex,
                        onClick = {
                            onSelect(choice)
                            onDismiss()
                        },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun UpdateAndMirrorSheet(
    versionName: String,
    updateChannel: UpdateChannelChoice,
    onChannelChange: (UpdateChannelChoice) -> Unit,
    mirrorSource: HyMirrorSourceChoice,
    onMirrorSourceChange: (HyMirrorSourceChoice) -> Unit,
    customMirrorUrl: String,
    onCustomMirrorUrlChange: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var checkNotice by remember { mutableStateOf<String?>(null) }
    val notConfiguredMessage = stringResource(R.string.app_updater_not_configured)
    val channelStable = stringResource(R.string.app_updater_channel_stable)
    val channelBeta = stringResource(R.string.app_updater_channel_beta)
    val srcOfficial = stringResource(R.string.app_updater_source_official)
    val srcMirror = stringResource(R.string.app_updater_source_mirror)
    val srcCustom = stringResource(R.string.app_updater_source_custom)

    DawnBottomSheet(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.app_updater_title),
        subtitle = stringResource(R.string.app_updater_version_label, versionName),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            DawnSectionGroup(header = stringResource(R.string.app_updater_channel_label)) {
                Box(modifier = Modifier.padding(12.dp)) {
                    DawnSegmentedControl(
                        options = UpdateChannelChoice.entries,
                        selected = updateChannel,
                        labelOf = { ch ->
                            when (ch) {
                                UpdateChannelChoice.Stable -> channelStable
                                UpdateChannelChoice.Beta -> channelBeta
                            }
                        },
                        onSelect = {
                            onChannelChange(it)
                            checkNotice = null
                        },
                    )
                }
            }

            DawnSectionGroup(header = stringResource(R.string.app_updater_source_label)) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    DawnSegmentedControl(
                        options = HyMirrorSourceChoice.entries,
                        selected = mirrorSource,
                        labelOf = { src ->
                            when (src) {
                                HyMirrorSourceChoice.Official -> srcOfficial
                                HyMirrorSourceChoice.CnMirror -> srcMirror
                                HyMirrorSourceChoice.Custom -> srcCustom
                            }
                        },
                        onSelect = {
                            onMirrorSourceChange(it)
                            checkNotice = null
                        },
                    )
                    if (mirrorSource == HyMirrorSourceChoice.Custom) {
                        DawnTextField(
                            value = customMirrorUrl,
                            onValueChange = onCustomMirrorUrlChange,
                            label = stringResource(R.string.app_updater_custom_label),
                            placeholder = stringResource(R.string.app_updater_custom_placeholder),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            if (!checkNotice.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(DawnCorners.tile),
                    color = DawnPalette.bgSurfaceSubtle(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = checkNotice.orEmpty(),
                        style = DawnTextStyles.captionText,
                        color = DawnPalette.textSecondary(),
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    )
                }
            }

            DawnActionButton(
                text = stringResource(R.string.app_updater_check_action),
                modifier = Modifier.fillMaxWidth(),
                onClick = { checkNotice = notConfiguredMessage },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HyzukuPrivilegeSheet(
    snapshot: PrivilegeSnapshot?,
    pairHostPort: String,
    onPairHostPortChange: (String) -> Unit,
    pairCode: String,
    onPairCodeChange: (String) -> Unit,
    pairError: String?,
    onDismissError: () -> Unit,
    pairNotice: String?,
    onPairSubmit: () -> Unit,
    onDismiss: () -> Unit,
) {
    val isOwner = snapshot?.deviceOwnerStatus?.isDeviceOwner == true
    val isReady = snapshot?.isReady == true

    DawnBottomSheet(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.app_hyzuku_title),
        subtitle = stringResource(R.string.app_hyzuku_subtitle),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            DawnSectionGroup {
                DawnListRow(
                    title = stringResource(R.string.app_hyzuku_mode_owner),
                    trailing = {
                        DawnStatusBadge(
                            text = stringResource(
                                if (isOwner) R.string.app_hyzuku_status_ready else R.string.app_hyzuku_status_inactive,
                            ),
                            tone = if (isOwner) DawnBadgeTone.Success else DawnBadgeTone.Neutral,
                        )
                    },
                    showDivider = true,
                )
                DawnListRow(
                    title = stringResource(R.string.app_hyzuku_mode_wireless),
                    trailing = {
                        DawnStatusBadge(
                            text = stringResource(
                                if (isReady) R.string.app_hyzuku_status_ready else R.string.app_hyzuku_status_inactive,
                            ),
                            tone = if (isReady) DawnBadgeTone.Success else DawnBadgeTone.Neutral,
                        )
                    },
                )
            }

            DawnSectionGroup(
                footer = stringResource(R.string.app_hyzuku_pair_note),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        DawnTextField(
                            value = pairHostPort,
                            onValueChange = onPairHostPortChange,
                            label = stringResource(R.string.app_hyzuku_host_label),
                            modifier = Modifier.weight(1.2f),
                        )
                        DawnTextField(
                            value = pairCode,
                            onValueChange = onPairCodeChange,
                            label = stringResource(R.string.app_hyzuku_code_label),
                            isPassword = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    DawnInlineErrorBanner(message = pairError, onDismiss = onDismissError)
                    if (!pairNotice.isNullOrBlank()) {
                        Text(
                            text = pairNotice,
                            style = DawnTextStyles.captionText,
                            color = DawnPalette.textSecondary(),
                        )
                    }
                    DawnActionButton(
                        text = stringResource(R.string.app_hyzuku_pair_action),
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onPairSubmit,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun KeepAliveGuideSheet(
    steps: List<KeepAliveGuideStep>,
    onOpenStep: (KeepAliveGuideStep) -> Unit,
    onDismiss: () -> Unit,
) {
    DawnBottomSheet(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.app_keepalive_title),
        subtitle = stringResource(R.string.app_keepalive_subtitle),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            DawnSectionGroup {
                steps.forEachIndexed { index, step ->
                    DawnListRow(
                        title = stringResource(step.titleResId),
                        subtitle = stringResource(step.descriptionResId),
                        trailing = {
                            if (step.completed) {
                                DawnStatusBadge(
                                    text = stringResource(R.string.app_keepalive_done),
                                    tone = DawnBadgeTone.Success,
                                )
                            } else if (step.settingsIntent != null) {
                                DawnGhostButton(
                                    text = stringResource(R.string.app_keepalive_open),
                                    onClick = { onOpenStep(step) },
                                )
                            }
                        },
                        showDivider = index < steps.lastIndex,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AccountsSubSheet(
    autoSwitchAccount: Boolean,
    onAutoSwitchChange: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    DawnBottomSheet(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.app_accounts_title),
        subtitle = stringResource(R.string.app_accounts_subtitle),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            DawnSectionGroup(
                footer = stringResource(R.string.app_accounts_passive_note),
            ) {
                DawnSwitchRow(
                    title = stringResource(R.string.app_accounts_auto_switch_title),
                    subtitle = stringResource(R.string.app_accounts_auto_switch_subtitle),
                    checked = autoSwitchAccount,
                    onCheckedChange = onAutoSwitchChange,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                )
            }

            DawnSectionGroup {
                DawnEmptyState(
                    icon = Icons.Rounded.Group,
                    title = stringResource(R.string.app_accounts_empty_title),
                    subtitle = stringResource(R.string.app_accounts_empty_subtitle),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OfficialCliHubSheet(
    cliStates: Map<String, CliRowUiState>,
    onSelectCli: (HyCliCatalogEntry) -> Unit,
    onDismiss: () -> Unit,
) {
    DawnBottomSheet(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.app_cli_section_title),
        subtitle = stringResource(R.string.app_cli_section_subtitle),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            DawnSectionGroup {
                HyCliCatalog.entries.forEachIndexed { index, entry ->
                    val rowState = cliStates[entry.id] ?: CliRowUiState()
                    val (badgeText, badgeTone) = cliBadgeForState(rowState)
                    DawnListRow(
                        title = entry.displayName,
                        subtitle = cliRuntimeBadgeText(entry),
                        trailing = {
                            DawnStatusBadge(text = badgeText, tone = badgeTone)
                        },
                        showChevron = true,
                        showDivider = index < HyCliCatalog.entries.lastIndex,
                        onClick = { onSelectCli(entry) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CliDetailActionSheet(
    entry: HyCliCatalogEntry,
    rowState: CliRowUiState,
    localizedError: String?,
    onInstall: () -> Unit,
    onUpgrade: () -> Unit,
    onCheckStatus: () -> Unit,
    onUninstall: () -> Unit,
    onCancel: () -> Unit,
    onOpenHyRuntimeSheet: () -> Unit,
    onOpenPlan: () -> Unit,
    onDismiss: () -> Unit,
) {
    var detailsExpanded by remember(entry.id) { mutableStateOf(false) }
    var bridgeReady by remember(entry.id) { mutableStateOf(entry.runtimeKind != HyCliRuntimeKind.NativeLinuxTerminal) }
    val installedVersion = rowState.installedVersion
    val (badgeText, badgeTone) = cliBadgeForState(rowState)
    val animatedProgress by animateFloatAsState(
        targetValue = rowState.progressFraction.coerceIn(0f, 1f),
        animationSpec = tween(DawnMotion.STATE_MORPH_MS),
        label = "cli_sheet_progress_${entry.id}",
    )
    val stageDetail = when {
        rowState.cancelling -> stringResource(R.string.app_cli_stage_cancelling)
        rowState.installState is HyCliInstallState.ResolvingBackend ->
            stringResource(R.string.app_cli_status_resolving)
        rowState.installState is HyCliInstallState.Downloading -> rowState.installState.detail
        rowState.installState is HyCliInstallState.Installing -> rowState.installState.detail
        rowState.installState is HyCliInstallState.Verifying ->
            stringResource(R.string.app_cli_status_verifying)
        else -> null
    }

    DawnBottomSheet(
        onDismissRequest = onDismiss,
        title = entry.displayName,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = entry.id,
                        style = DawnTextStyles.mono,
                        color = DawnPalette.textSecondary(),
                    )
                    DawnStatusBadge(
                        text = cliRuntimeBadgeText(entry),
                        tone = DawnBadgeTone.Neutral,
                    )
                }
                DawnStatusBadge(text = badgeText, tone = badgeTone)
            }

            if (rowState.isInstallingOrUpgrading) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(DawnPalette.trackBg()),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(animatedProgress)
                                .clip(RoundedCornerShape(4.dp))
                                .background(DawnPalette.accent()),
                        )
                    }
                    if (!stageDetail.isNullOrBlank()) {
                        Text(
                            text = stageDetail,
                            style = DawnTextStyles.captionText,
                            color = DawnPalette.textSecondary(),
                        )
                    }
                }
            }

            if (entry.runtimeKind == HyCliRuntimeKind.NativeLinuxTerminal) {
                LinuxBridgeCard(entry.id, rowState.isBusy, bridgeReady, onCheckStatus) { bridgeReady = it }
            } else if (rowState.missingRuntime) {
                Surface(
                    color = DawnPalette.warningSoft(),
                    shape = RoundedCornerShape(DawnCorners.tile),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = stringResource(
                                mapHyVmMissingRuntimeStringRes(
                                    rowState.missingRuntimeReason ?: rowState.errorMessage,
                                ),
                            ),
                            style = DawnTextStyles.captionText,
                            color = DawnPalette.warning(),
                        )
                        DawnActionButton(
                            text = stringResource(R.string.app_cli_action_open_hyruntime),
                            icon = Icons.Rounded.CloudDownload,
                            onClick = {
                                onDismiss()
                                onOpenHyRuntimeSheet()
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            if (!rowState.notice.isNullOrBlank() && !rowState.isInstallingOrUpgrading) {
                Text(
                    text = rowState.notice,
                    style = DawnTextStyles.captionText,
                    color = DawnPalette.textSecondary(),
                )
            }

            if (rowState.isInstallingOrUpgrading) {
                DawnDestructiveButton(
                    text = stringResource(R.string.app_cli_action_cancel),
                    loading = rowState.cancelling,
                    loadingText = stringResource(R.string.app_cli_stage_cancelling),
                    enabled = !rowState.cancelling,
                    onClick = onCancel,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (installedVersion != null) {
                        DawnActionButton(
                            text = stringResource(R.string.app_cli_action_upgrade),
                            enabled = bridgeReady && !rowState.isBusy,
                            onClick = onUpgrade,
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        DawnActionButton(
                            text = stringResource(R.string.app_cli_action_install),
                            enabled = bridgeReady && !rowState.isBusy,
                            onClick = onInstall,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    DawnGhostButton(
                        text = stringResource(R.string.app_cli_action_check),
                        loading = rowState.checking,
                        enabled = bridgeReady && !rowState.isBusy,
                        onClick = onCheckStatus,
                        modifier = Modifier.weight(1f),
                    )
                }

                if (installedVersion != null) {
                    DawnDestructiveButton(
                        text = stringResource(R.string.app_cli_action_uninstall),
                        loading = rowState.uninstalling,
                        enabled = bridgeReady && !rowState.isBusy,
                        onClick = onUninstall,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            if (entry.runtimeKind == HyCliRuntimeKind.EmbeddedNode) {
                CliCredentialSection(entry.id, oauth = true)
                CliCredentialSection(entry.id, oauth = false)
            }

            DawnSectionGroup {
                DawnListRow(
                    title = stringResource(R.string.app_cli_action_plan),
                    leading = {
                        Icon(
                            imageVector = Icons.Rounded.OpenInBrowser,
                            contentDescription = null,
                            tint = DawnPalette.textSecondary(),
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    showChevron = true,
                    onClick = onOpenPlan,
                )
            }

            DawnProcessToggleRow(
                label = stringResource(R.string.app_cli_view_details),
                expanded = detailsExpanded,
                onToggle = { detailsExpanded = !detailsExpanded },
            ) {
                Surface(
                    shape = RoundedCornerShape(DawnCorners.tile),
                    color = DawnPalette.bgSurfaceSubtle(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.app_cli_dialog_official, entry.officialUrl),
                            style = DawnTextStyles.mono,
                            color = DawnPalette.textSecondary(),
                        )
                        rowState.activeBackend?.let { backend ->
                            Text(
                                text = stringResource(R.string.app_cli_meta_backend, backend.name),
                                style = DawnTextStyles.mono,
                                color = DawnPalette.textSecondary(),
                            )
                        }
                        if (!localizedError.isNullOrBlank()) {
                            DawnGroupDivider(startIndent = 0.dp)
                            Text(
                                text = localizedError,
                                style = DawnTextStyles.mono,
                                color = DawnPalette.errorFg(),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LinuxBridgeCard(
    cliId: String, busy: Boolean, ready: Boolean, refreshStatus: () -> Unit, onReady: (Boolean) -> Unit,
) {
    val client = (LocalContext.current.applicationContext as HuayuAgentApplication).linuxBridge
    val scope = rememberCoroutineScope()
    var endpoint by remember { mutableStateOf(HyLinuxBridgeClient.DEFAULT_ENDPOINT) }
    // Never serialize the decrypted token in Activity state.
    var token by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    suspend fun probe(initial: Boolean) {
        checking = true
        failed = false
        onReady(false)
        try {
            if (initial) {
                val saved = withContext(Dispatchers.IO) { client.endpoint() }
                endpoint = saved ?: HyLinuxBridgeClient.DEFAULT_ENDPOINT
                token = withContext(Dispatchers.IO) { client.setupToken(endpoint) }
                if (saved == null) return
            }
            if (token.isEmpty()) token = withContext(Dispatchers.IO) { client.setupToken(endpoint) }
            val ok = withContext(Dispatchers.IO) {
                if (initial) client.health().ok else client.testAndConfigure(endpoint, token).ok
            }
            onReady(ok)
            failed = !ok
            if (ok && !initial) refreshStatus()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        } finally {
            checking = false
        }
    }
    LaunchedEffect(client) { probe(true) }
    DawnSectionGroup {
        DawnListRow(title = stringResource(R.string.app_linux_bridge), trailing = {
            DawnStatusBadge(
                text = stringResource(if (ready) R.string.app_linux_bridge_up else R.string.app_linux_bridge_down),
                tone = if (ready) DawnBadgeTone.Success else DawnBadgeTone.Neutral,
            )
        })
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            DawnTextField(endpoint, {
                endpoint = it.trim()
                token = "" // Never offer a different host the previous credential.
                onReady(false)
                failed = false
            }, label = stringResource(R.string.app_linux_bridge_endpoint), enabled = !busy && !checking)
            DawnTextField(token, { token = it; onReady(false); failed = false },
                label = stringResource(R.string.app_linux_bridge_token), isPassword = true,
                enabled = !busy && !checking, supportingText = stringResource(R.string.app_linux_bridge_setup, cliId))
            if (failed) DawnInlineErrorBanner(message = stringResource(R.string.app_linux_bridge_error), onDismiss = { failed = false })
            DawnGhostButton(text = stringResource(R.string.app_linux_bridge_test), loading = checking,
                enabled = !busy && !checking, modifier = Modifier.fillMaxWidth(),
                onClick = { scope.launch { probe(false) } })
        }
    }
}

internal val LocalCliAccounts = staticCompositionLocalOf<HyCliAccountStore> { error("Missing CLI account store") }

@Composable
private fun CliCredentialSection(cliId: String, oauth: Boolean) {
    val store = LocalCliAccounts.current
    val revision by store.changes.collectAsState()
    val scope = rememberCoroutineScope()
    var records by remember(cliId) { mutableStateOf(emptyList<AccountRecord>()) }
    var present by remember(cliId) { mutableStateOf(emptySet<String>()) }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    var adding by remember(cliId) { mutableStateOf(false) }
    var removing by remember(cliId) { mutableStateOf<AccountRecord?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val error = if (failed) stringResource(R.string.app_cli_account_error) else null

    LaunchedEffect(cliId, revision) {
        try {
            val (rows, credentials) = withContext(Dispatchers.IO) {
                val rows = if (oauth) store.listAccounts(cliId) else store.listApiKeys(cliId)
                rows to rows.filter(store::hasOAuthCredentials).map { it.id }.toSet()
            }
            records = rows
            present = credentials
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
            return@LaunchedEffect
        }
        now = System.currentTimeMillis()
        for (expiry in records.mapNotNull { it.cooldownUntilEpochMs }.distinct().sorted()) {
            if (expiry > now) {
                delay(expiry - now)
                now = System.currentTimeMillis()
            }
        }
    }

    fun update(action: () -> Unit) {
        busy = true
        failed = false
        scope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
                adding = false
                removing = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true // Never expose vault exceptions or user input in diagnostics.
            } finally {
                busy = false
            }
        }
    }

    Text(stringResource(if (oauth) R.string.app_cli_accounts else R.string.app_cli_keys),
        style = DawnTextStyles.body, color = DawnPalette.textPrimary())
    if (error != null && !adding && removing == null) {
        DawnInlineErrorBanner(message = error, onDismiss = { failed = false })
    }
    for (record in records) {
        DawnSectionGroup {
            Row(Modifier.padding(14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(record.label, Modifier.weight(1f), style = DawnTextStyles.body, color = DawnPalette.textPrimary())
                if (record.active) DawnStatusBadge(stringResource(R.string.app_cli_active), DawnBadgeTone.Success)
                if (record.cooling(now)) DawnStatusBadge(stringResource(R.string.app_cli_cooling), DawnBadgeTone.Warning)
            }
            if (oauth && cliId == "gemini") {
                val ready = record.id in present
                Box(Modifier.padding(horizontal = 14.dp)) {
                    DawnStatusBadge(stringResource(if (ready) R.string.app_cli_present else R.string.app_cli_missing),
                        if (ready) DawnBadgeTone.Success else DawnBadgeTone.Warning)
                }
            }
            if (!oauth) DawnSwitchRow(
                title = stringResource(R.string.app_cli_rotate), checked = record.autoRotateOnQuota, enabled = !busy,
                onCheckedChange = { enabled -> update { store.setAutoRotate(record.id, enabled) } },
            )
            Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!record.active) DawnGhostButton(
                    text = stringResource(R.string.app_cli_make_active), enabled = !busy, modifier = Modifier.weight(1f),
                    onClick = { update { store.setActive(record.id) } },
                )
                DawnDestructiveButton(
                    text = stringResource(R.string.app_cli_remove), enabled = !busy, modifier = Modifier.weight(1f),
                    onClick = { failed = false; removing = record },
                )
            }
        }
    }
    if (!oauth && records.isNotEmpty()) Text(
        stringResource(R.string.app_cli_rotate_hint), style = DawnTextStyles.captionText, color = DawnPalette.textSecondary(),
    )
    if (oauth && cliId != "gemini") Text(stringResource(R.string.app_cli_oauth_unavailable),
        style = DawnTextStyles.captionText, color = DawnPalette.textSecondary())
    DawnGhostButton(
        text = stringResource(if (oauth) R.string.app_cli_add_account else R.string.app_cli_add_key),
        enabled = !busy && !adding && (!oauth || cliId == "gemini"), modifier = Modifier.fillMaxWidth(),
        onClick = { failed = false; adding = true },
    )
    removing?.let { record ->
        DawnDialog(
            onDismissRequest = { if (!busy) { removing = null; failed = false } },
            title = record.label, confirmLabel = stringResource(R.string.app_cli_remove), destructive = true,
            onConfirm = { update { store.remove(record.id) } }, confirmLoading = busy, errorMessage = error,
        ) { Text(stringResource(if (oauth) R.string.app_cli_remove_confirm else R.string.app_cli_remove_key),
            style = DawnTextStyles.body, color = DawnPalette.textPrimary()) }
    }
    if (adding && oauth) GeminiLoginStatus(store, records.size + 1) { adding = false }
    if (adding && !oauth) {
        // Intentionally not rememberSaveable: credentials must never enter saved instance state.
        var label by remember { mutableStateOf("") }
        var secret by remember { mutableStateOf("") }
        DawnDialog(
            onDismissRequest = { if (!busy) { adding = false; failed = false } },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = stringResource(R.string.app_cli_add_key), confirmLabel = stringResource(R.string.app_cli_save_key),
            confirmEnabled = label.isNotBlank() && secret.isNotBlank() && secret.trim() !in label && !busy,
            confirmLoading = busy, errorMessage = error,
            onConfirm = {
                val name = label
                val key = secret.trim()
                update { store.addApiKey(cliId, name, key) }
            },
        ) {
            DawnTextField(label, { label = it.take(80) }, stringResource(R.string.app_cli_key_label), enabled = !busy)
            DawnTextField(
                secret, { secret = it }, stringResource(R.string.app_cli_api_key), enabled = !busy, isPassword = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            )
        }
    }
}

@Composable
private fun GeminiLoginStatus(store: HyCliAccountStore, number: Int, dismiss: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val manager = remember(store) {
        HyGeminiOAuthManager(store, HyNodeRunner(context),
            HyNpmRegistryInstaller(installRootDir = File(context.filesDir, "hyruntime/cli")))
    }
    val state by manager.state.collectAsState()
    var browserFailed by remember { mutableStateOf(false) }
    val waiting = state as? OAuthState.WaitingBrowserAuth
    val failure = state as? OAuthState.Failed
    fun openBrowser(url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            browserFailed = false
        } catch (_: android.content.ActivityNotFoundException) {
            browserFailed = true
        } catch (_: SecurityException) {
            browserFailed = true
        }
    }
    LaunchedEffect(manager) { manager.signIn("Google $number") }
    LaunchedEffect(state) {
        waiting?.let { openBrowser(it.authUrl) }
        // finishGeminiLogin and setActive publish store.changes to the account list.
        if (state is OAuthState.SignedIn) dismiss()
    }
    if (failure != null) {
        DawnInlineErrorBanner(message = if (failure.redactedMessage == "OAUTH_LOGIN_FAILED")
            stringResource(R.string.app_cli_oauth_failed)
        else stringResource(R.string.app_cli_oauth_exit, failure.redactedMessage), onDismiss = dismiss)
        return
    }
    Text(stringResource(if (waiting == null) R.string.app_cli_verifying else R.string.app_cli_browser_hint),
        style = DawnTextStyles.body, color = DawnPalette.textPrimary())
    if (browserFailed) DawnInlineErrorBanner(message = stringResource(R.string.app_cli_browser_failed),
        onDismiss = { browserFailed = false })
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (waiting != null) DawnGhostButton(text = stringResource(R.string.app_cli_open_browser),
            modifier = Modifier.weight(1f), onClick = { openBrowser(waiting.authUrl) })
        DawnGhostButton(text = stringResource(R.string.app_cli_action_cancel), modifier = Modifier.weight(1f),
            onClick = { manager.cancel(); dismiss() })
    }
}

@Composable
internal fun DiagnosticsSessionDialog(
    onRevoke: () -> Unit,
    onDismiss: () -> Unit,
) {
    DawnDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.app_debug_status_unlocked),
        confirmLabel = stringResource(R.string.app_debug_revoke_action),
        dismissLabel = stringResource(R.string.app_cli_dialog_close),
        destructive = true,
        icon = Icons.Rounded.VerifiedUser,
        onConfirm = {
            onRevoke()
            onDismiss()
        },
    ) {
        Text(
            text = stringResource(R.string.app_debug_unlocked_note),
            style = DawnTextStyles.body,
            color = DawnPalette.textSecondary(),
        )
    }
}

@Composable
internal fun CliInstallPlanDialog(
    installer: HyCliCatalogEntry,
    onOpenOfficialPage: () -> Unit,
    onDismiss: () -> Unit,
) {
    DawnDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.app_cli_dialog_title, installer.displayName),
        confirmLabel = stringResource(R.string.app_cli_dialog_open_source),
        dismissLabel = stringResource(R.string.app_cli_dialog_close),
        icon = DawnRoundedIcons.Terminal,
        onConfirm = {
            onOpenOfficialPage()
            onDismiss()
        },
    ) {
        Text(
            text = stringResource(R.string.app_cli_dialog_official, installer.officialUrl),
            style = DawnTextStyles.mono,
            color = DawnPalette.textPrimary(),
        )
        val npmPackage = installer.npmPackage
        Text(
            text = if (npmPackage != null) {
                stringResource(R.string.app_cli_dialog_package, npmPackage)
            } else {
                stringResource(R.string.app_cli_dialog_package_none)
            },
            style = DawnTextStyles.mono,
            color = DawnPalette.textSecondary(),
        )
        Text(
            text = stringResource(R.string.app_cli_dialog_notice),
            style = DawnTextStyles.captionText,
            color = DawnPalette.textSecondary(),
        )
    }
}

@Composable
private fun cliRuntimeBadgeText(entry: HyCliCatalogEntry): String =
    if (entry.installMethod == HyCliInstallMethod.Npm) {
        stringResource(R.string.app_cli_runtime_node22)
    } else {
        stringResource(R.string.app_cli_runtime_native_binary)
    }

@Composable
private fun cliBadgeForState(rowState: CliRowUiState): Pair<String, DawnBadgeTone> {
    val installedVersion = rowState.installedVersion
    return when {
        rowState.missingRuntime ->
            stringResource(R.string.app_cli_status_missing_runtime) to DawnBadgeTone.Warning
        rowState.installState is HyCliInstallState.ResolvingBackend ->
            stringResource(R.string.app_cli_status_resolving) to DawnBadgeTone.Info
        rowState.installState is HyCliInstallState.Downloading ->
            stringResource(R.string.app_cli_status_downloading) to DawnBadgeTone.Info
        rowState.installState is HyCliInstallState.Installing ->
            stringResource(R.string.app_cli_status_installing) to DawnBadgeTone.Info
        rowState.installState is HyCliInstallState.Verifying ->
            stringResource(R.string.app_cli_status_verifying) to DawnBadgeTone.Info
        rowState.installState is HyCliInstallState.Failed || rowState.status is HyCliStatus.Error ->
            stringResource(R.string.app_cli_status_failed) to DawnBadgeTone.Danger
        installedVersion != null ->
            stringResource(R.string.app_cli_status_installed_version, formatCliVersion(installedVersion)) to DawnBadgeTone.Success
        rowState.installState is HyCliInstallState.Cancelled ->
            stringResource(R.string.app_cli_status_cancelled) to DawnBadgeTone.Warning
        else ->
            stringResource(R.string.app_cli_status_not_installed) to DawnBadgeTone.Neutral
    }
}

internal fun findHyVmMissingRuntimeStringResOrNull(rawMessage: String?): Int? {
    val upper = rawMessage?.trim()?.uppercase(Locale.ROOT).orEmpty()
    if (upper.isEmpty()) return null
    return when {
        upper.contains("NATIVE_LINUX_TERMINAL_REQUIRED") -> R.string.app_cli_error_native_linux_terminal_required
        upper.contains("HYVM_IMAGE_NOT_INSTALLED") -> R.string.app_cli_missing_runtime_hyvm_image_not_installed
        upper.contains("HYVM_IMAGE_NOT_EXTRACTED") -> R.string.app_cli_missing_runtime_hyvm_image_not_extracted
        upper.contains("HYVM_PERMISSION_REQUIRED") -> R.string.app_cli_missing_runtime_hyvm_permission_required
        upper.contains("HYVM_AVF_UNAVAILABLE") ||
            upper.contains("HYVM_AVF_NOT_SUPPORTED") -> R.string.app_cli_missing_runtime_hyvm_avf_unavailable
        upper.contains("HYVM_BRIDGE_UNAVAILABLE") -> R.string.app_cli_missing_runtime_hyvm_bridge_unavailable
        upper.contains("HYVM_KERNEL_MISSING") -> R.string.app_cli_missing_runtime_hyvm_kernel_missing
        upper.contains("HYVM_RUNTIME_NOT_ATTACHED") -> R.string.app_cli_missing_runtime_hyvm_runtime_not_attached
        upper.contains("HYVM_SDK_TOO_OLD") -> R.string.app_cli_missing_runtime_hyvm_sdk_too_old
        upper.contains("HYVM_INSUFFICIENT_STORAGE") -> R.string.app_cli_missing_runtime_hyvm_insufficient_storage
        upper.contains("HYVM_VM_START_FAILED") -> R.string.app_cli_missing_runtime_hyvm_vm_start_failed
        upper.contains("HYVM_PROBE_ERROR") -> R.string.app_cli_missing_runtime_hyvm_probe_error
        else -> null
    }
}

internal fun mapHyVmMissingRuntimeStringRes(rawMessage: String?): Int =
    findHyVmMissingRuntimeStringResOrNull(rawMessage) ?: R.string.app_cli_missing_runtime_hint

internal fun formatCliVersion(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return "unknown"
    return if (trimmed.first().isDigit()) "v$trimmed" else trimmed
}
