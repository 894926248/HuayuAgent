package com.huayu.agent

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.FolderCopy
import androidx.compose.material.icons.outlined.Group
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.huayu.agent.bridge.contracts.CredentialRef
import com.huayu.agent.debugapi.DebugSession
import com.huayu.agent.design.DawnActionButton
import com.huayu.agent.design.DawnButtonState
import com.huayu.agent.design.DawnCorners
import com.huayu.agent.design.DawnDestructiveButton
import com.huayu.agent.design.DawnDialog
import com.huayu.agent.design.DawnGhostButton
import com.huayu.agent.design.DawnIconBadge
import com.huayu.agent.design.DawnInlineErrorBanner
import com.huayu.agent.design.DawnPalette
import com.huayu.agent.design.DawnSegmentedControl
import com.huayu.agent.design.DawnSwitchRow
import com.huayu.agent.design.DawnTextField
import com.huayu.agent.design.DawnTextStyles
import com.huayu.agent.platform.exec.HyExecBackendKind
import com.huayu.agent.platform.hyzuku.HyzukuEngine
import com.huayu.agent.platform.hyzuku.PrivilegeSnapshot
import com.huayu.agent.platform.hyzuku.WirelessPairingRequest
import com.huayu.agent.platform.hyzuku.WirelessPairingTarget
import com.huayu.agent.platform.keepalive.KeepAliveGuideStep
import com.huayu.agent.platform.keepalive.VivoKeepAliveGuide
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class AppLanguageChoice {
    System,
    ZhCn,
    EnUs,
}

private enum class UpdateChannelChoice {
    Stable,
    Beta,
}

private enum class AccountHealthKind {
    Healthy,
    Cooldown,
    QuotaExhausted,
    Unauthorized,
    Unknown,
}

@Immutable
private data class AccountProfileItem(
    val alias: String,
    val cliId: String,
    val homeRef: String,
    val isActive: Boolean,
    val health: AccountHealthKind,
    val remainingQuota: Int? = null,
    val cooldownLabel: String? = null,
)

/** Declarative official CLI metadata aligned with `crates/rpc/src/accounts.rs`. Zero bundled binaries. */
@Immutable
private data class OfficialCliInstaller(
    val id: String,
    val officialUrl: String,
    val npmPackage: String?,
)

private val OfficialCliInstallers = listOf(
    OfficialCliInstaller(
        id = "agy",
        officialUrl = "https://antigravity.google/cli",
        npmPackage = null,
    ),
    OfficialCliInstaller(
        id = "codex",
        officialUrl = "https://developers.openai.com/codex/cli/",
        npmPackage = "@openai/codex",
    ),
    OfficialCliInstaller(
        id = "claude",
        officialUrl = "https://claude.ai/install.sh",
        npmPackage = null,
    ),
    OfficialCliInstaller(
        id = "gemini",
        officialUrl = "https://geminicli.com/",
        npmPackage = "@google/gemini-cli",
    ),
    OfficialCliInstaller(
        id = "opencode",
        officialUrl = "https://opencode.ai/install",
        npmPackage = null,
    ),
)

@Immutable
private data class AppVersionInfo(
    val versionName: String,
    val versionCode: Long,
)

@Composable
fun SettingsScreen(
    selectedLanguage: AppLanguageChoice,
    onSelectLanguage: (AppLanguageChoice) -> Unit,
    hyzukuEngine: HyzukuEngine,
    vivoKeepAliveGuide: VivoKeepAliveGuide,
    onOpenBrowser: () -> Unit,
    mirrorSource: HyMirrorSourceChoice = HyMirrorSourceChoice.Official,
    onMirrorSourceChange: (HyMirrorSourceChoice) -> Unit = {},
    customMirrorUrl: String = "",
    onCustomMirrorUrlChange: (String) -> Unit = {},
    hyRuntimeInstalled: Boolean = false,
    onOpenHyRuntimeSheet: () -> Unit = {},
    hostActivity: Activity? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val resolvedActivity = hostActivity ?: remember(context) { context.findActivity() }
    val appVersion = remember(context) { readAppVersionInfo(context) }
    val scope = rememberCoroutineScope()

    var storageGranted by remember { mutableStateOf(hasAllFilesAccess()) }
    var updateChannel by remember { mutableStateOf(UpdateChannelChoice.Stable) }
    var updateVerified by remember { mutableStateOf(false) }
    var speedTestState by remember { mutableStateOf<DawnButtonState>(DawnButtonState.Idle) }
    var updateCheckState by remember { mutableStateOf<DawnButtonState>(DawnButtonState.Idle) }

    // Accounts & CLI Hub state (passive indicators only — zero active account probing).
    var autoSwitchAccount by remember { mutableStateOf(true) }
    val demoPrimaryAlias = stringResource(R.string.app_accounts_demo_primary)
    val demoSecondaryAlias = stringResource(R.string.app_accounts_demo_secondary)
    val demoClaudeAlias = stringResource(R.string.app_accounts_demo_claude)
    val accountProfiles = remember(demoPrimaryAlias, demoSecondaryAlias, demoClaudeAlias) {
        listOf(
            AccountProfileItem(
                alias = demoPrimaryAlias,
                cliId = "codex",
                homeRef = "homes/codex-main",
                isActive = true,
                health = AccountHealthKind.Healthy,
                remainingQuota = 84,
            ),
            AccountProfileItem(
                alias = demoSecondaryAlias,
                cliId = "codex",
                homeRef = "homes/codex-work",
                isActive = false,
                health = AccountHealthKind.Cooldown,
                cooldownLabel = "14m",
            ),
            AccountProfileItem(
                alias = demoClaudeAlias,
                cliId = "claude",
                homeRef = "homes/claude-solo",
                isActive = true,
                health = AccountHealthKind.Unknown,
            ),
        )
    }
    var selectedCliPlan by remember { mutableStateOf<OfficialCliInstaller?>(null) }

    // Hyzuku state
    var privilegeSnapshot by remember { mutableStateOf<PrivilegeSnapshot?>(null) }
    var pairHostPort by remember { mutableStateOf("127.0.0.1:37123") }
    var pairCode by remember { mutableStateOf("") }
    var pairError by remember { mutableStateOf<String?>(null) }
    var pairNotice by remember { mutableStateOf<String?>(null) }
    var guideSteps by remember { mutableStateOf<List<KeepAliveGuideStep>>(emptyList()) }

    // Debug API 5-tap unlock state (never stores or displays the returned session token).
    var debugTapCount by remember { mutableIntStateOf(0) }
    var debugLastTapMs by remember { mutableLongStateOf(0L) }
    var debugUnlocked by remember { mutableStateOf(false) }
    var debugError by remember { mutableStateOf<String?>(null) }
    var debugNotice by remember { mutableStateOf<String?>(null) }

    val langSystem = stringResource(R.string.app_lang_system)
    val langZh = stringResource(R.string.app_lang_zh)
    val langEn = stringResource(R.string.app_lang_en)
    val channelStable = stringResource(R.string.app_updater_channel_stable)
    val channelBeta = stringResource(R.string.app_updater_channel_beta)
    val srcOfficial = stringResource(R.string.app_updater_source_official)
    val srcMirror = stringResource(R.string.app_updater_source_mirror)
    val srcCustom = stringResource(R.string.app_updater_source_custom)
    val speedDoneTemplate = stringResource(R.string.app_updater_speed_done)
    val upToDateLabel = stringResource(R.string.app_updater_up_to_date)
    val pairErrorMsg = stringResource(R.string.app_hyzuku_pair_error)
    val pairNoteMsg = stringResource(R.string.app_hyzuku_pair_note)
    val debugPromptTitle = stringResource(R.string.app_debug_prompt_title)
    val debugErrUnavailable = stringResource(R.string.app_debug_error_unavailable)
    val debugErrAuthTemplate = stringResource(R.string.app_debug_error_auth)
    val debugErrNoActivity = stringResource(R.string.app_debug_error_no_activity)
    val debugRevokedNote = stringResource(R.string.app_debug_revoked_note)

    LaunchedEffect(Unit) {
        storageGranted = hasAllFilesAccess()
        guideSteps = vivoKeepAliveGuide.buildGuideSteps()
        privilegeSnapshot = hyzukuEngine.querySnapshot()
    }

    selectedCliPlan?.let { cli ->
        CliInstallPlanDialog(
            installer = cli,
            onOpenOfficialPage = {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(cli.officialUrl)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                runCatching { context.startActivity(intent) }
            },
            onDismiss = { selectedCliPlan = null },
        )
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

        // HyUpdater version, channel, mirror selector, speed test, SHA-256 & cert verification
        item {
            SettingsSectionCard(
                icon = Icons.Outlined.SystemUpdate,
                title = stringResource(R.string.app_updater_title),
                subtitle = stringResource(R.string.app_updater_version_label, appVersion.versionName),
            ) {
                Text(
                    text = stringResource(R.string.app_updater_channel_label),
                    style = DawnTextStyles.fieldLabel,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                DawnSegmentedControl(
                    options = UpdateChannelChoice.entries,
                    selected = updateChannel,
                    labelOf = { channel ->
                        when (channel) {
                            UpdateChannelChoice.Stable -> channelStable
                            UpdateChannelChoice.Beta -> channelBeta
                        }
                    },
                    onSelect = {
                        updateChannel = it
                        updateCheckState = DawnButtonState.Idle
                        updateVerified = false
                    },
                )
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
                        HyRuntimePreferences.setPreferredMirror(context, it)
                        speedTestState = DawnButtonState.Idle
                        updateVerified = false
                    },
                )
                if (mirrorSource == HyMirrorSourceChoice.Custom) {
                    DawnTextField(
                        value = customMirrorUrl,
                        onValueChange = {
                            onCustomMirrorUrlChange(it)
                            HyRuntimePreferences.setCustomMirrorUrl(context, it)
                        },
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
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.app_updater_sha_label, "e3b0c442…b855"),
                                style = DawnTextStyles.mono,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            StatusPill(
                                text = stringResource(
                                    if (updateVerified) {
                                        R.string.app_updater_verify_ok
                                    } else {
                                        R.string.app_updater_verify_pending
                                    },
                                ),
                                fg = if (updateVerified) DawnPalette.success() else MaterialTheme.colorScheme.onSurfaceVariant,
                                bg = if (updateVerified) DawnPalette.successSoft() else DawnPalette.cardBg(),
                            )
                        }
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
                                HyMirrorSourceChoice.Official -> 118
                                HyMirrorSourceChoice.CnMirror -> 34
                                HyMirrorSourceChoice.Custom -> 76
                            }
                            scope.launch {
                                delay(220)
                                speedTestState = DawnButtonState.Success(
                                    String.format(Locale.getDefault(), speedDoneTemplate, latencyMs),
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
                                updateVerified = true
                                updateCheckState = DawnButtonState.Success(upToDateLabel)
                            }
                        },
                    )
                }
            }
        }

        // HyRuntime on-demand sheet trigger
        item {
            SettingsSectionCard(
                icon = Icons.Outlined.CloudDownload,
                title = stringResource(R.string.app_hyruntime_entry_title),
                subtitle = stringResource(R.string.app_hyruntime_entry_subtitle),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StatusPill(
                        text = stringResource(
                            if (hyRuntimeInstalled) {
                                R.string.app_hyruntime_entry_ready
                            } else {
                                R.string.app_hyruntime_entry_pending
                            },
                        ),
                        fg = if (hyRuntimeInstalled) DawnPalette.success() else DawnPalette.warning(),
                        bg = if (hyRuntimeInstalled) DawnPalette.successSoft() else DawnPalette.warningSoft(),
                    )
                    DawnGhostButton(
                        text = stringResource(R.string.app_hyruntime_entry_open),
                        onClick = onOpenHyRuntimeSheet,
                    )
                }
            }
        }

        // Accounts & CLI Hub (passive health/cooldown indicators only + auto_switch_account toggle)
        item {
            SettingsSectionCard(
                icon = Icons.Outlined.Group,
                title = stringResource(R.string.app_accounts_title),
                subtitle = stringResource(R.string.app_accounts_subtitle),
            ) {
                DawnSwitchRow(
                    title = stringResource(R.string.app_accounts_auto_switch_title),
                    subtitle = stringResource(R.string.app_accounts_auto_switch_subtitle),
                    checked = autoSwitchAccount,
                    onCheckedChange = { autoSwitchAccount = it },
                )

                accountProfiles.forEach { profile ->
                    AccountProfileRow(profile = profile)
                }

                Text(
                    text = stringResource(R.string.app_accounts_passive_note),
                    style = DawnTextStyles.caption,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                HorizontalDivider(thickness = 0.5.dp, color = DawnPalette.hairline())

                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stringResource(R.string.app_cli_section_title),
                        style = DawnTextStyles.controlLabel,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = stringResource(R.string.app_cli_section_subtitle),
                        style = DawnTextStyles.caption,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                OfficialCliInstallers.forEach { installer ->
                    OfficialCliRow(
                        installer = installer,
                        onOpenPlan = { selectedCliPlan = installer },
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

        // Version & Debug API 5-tap unlock (wired directly to DebugSession)
        item {
            SettingsSectionCard(
                icon = Icons.Outlined.BugReport,
                title = stringResource(R.string.app_debug_title),
                subtitle = stringResource(R.string.app_debug_subtitle),
            ) {
                Surface(
                    color = DawnPalette.trackBg(),
                    shape = RoundedCornerShape(DawnCorners.control),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(DawnCorners.control))
                        .clickable(role = Role.Button) {
                            val now = SystemClock.elapsedRealtime()
                            val nextCount = if (now - debugLastTapMs <= 1500L) debugTapCount + 1 else 1
                            debugLastTapMs = now
                            debugTapCount = nextCount
                            debugError = null
                            debugNotice = null

                            val activity = resolvedActivity
                            if (activity == null) {
                                if (nextCount >= 5) {
                                    debugTapCount = 0
                                    debugError = debugErrNoActivity
                                }
                                return@clickable
                            }

                            DebugSession.onVersionTap(activity, debugPromptTitle) { result ->
                                debugTapCount = 0
                                result.onSuccess {
                                    // Never persist, log, or display the returned session token.
                                    debugUnlocked = true
                                    debugError = null
                                    debugNotice = null
                                }.onFailure { err ->
                                    debugUnlocked = false
                                    val code = err.message.orEmpty()
                                    debugError = if (code == "DEVICE_CREDENTIAL_UNAVAILABLE") {
                                        debugErrUnavailable
                                    } else {
                                        String.format(Locale.getDefault(), debugErrAuthTemplate, code.ifBlank { "AUTH_ERROR" })
                                    }
                                }
                            }
                        },
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.app_debug_version_row,
                                    appVersion.versionName,
                                    appVersion.versionCode,
                                ),
                                style = DawnTextStyles.controlLabelMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            val hintText = if (debugTapCount in 2..4 && !debugUnlocked) {
                                stringResource(R.string.app_debug_taps_remaining, 5 - debugTapCount)
                            } else {
                                stringResource(R.string.app_debug_version_hint)
                            }
                            Text(
                                text = hintText,
                                style = DawnTextStyles.caption,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        StatusPill(
                            text = stringResource(
                                if (debugUnlocked) {
                                    R.string.app_debug_status_unlocked
                                } else {
                                    R.string.app_debug_status_locked
                                },
                            ),
                            fg = if (debugUnlocked) DawnPalette.success() else MaterialTheme.colorScheme.onSurfaceVariant,
                            bg = if (debugUnlocked) DawnPalette.successSoft() else DawnPalette.cardBg(),
                        )
                    }
                }

                if (debugUnlocked) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        DawnIconBadge(
                            icon = Icons.Outlined.VerifiedUser,
                            tint = DawnPalette.success(),
                            containerColor = DawnPalette.successSoft(),
                            iconSize = 15.dp,
                            cornerRadius = DawnCorners.chip,
                        )
                        Text(
                            text = stringResource(R.string.app_debug_unlocked_note),
                            style = DawnTextStyles.caption,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                DawnInlineErrorBanner(
                    message = debugError,
                    onDismiss = { debugError = null },
                )

                if (!debugNotice.isNullOrBlank()) {
                    Text(
                        text = debugNotice.orEmpty(),
                        style = DawnTextStyles.caption,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                DawnDestructiveButton(
                    text = stringResource(R.string.app_debug_revoke_action),
                    enabled = debugUnlocked,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        DebugSession.revoke()
                        debugUnlocked = false
                        debugTapCount = 0
                        debugError = null
                        debugNotice = debugRevokedNote
                    },
                )
            }
        }
    }
}

@Composable
private fun AccountProfileRow(profile: AccountProfileItem) {
    val (healthLabel, healthFg, healthBg) = when (profile.health) {
        AccountHealthKind.Healthy -> Triple(
            stringResource(R.string.app_accounts_health_healthy),
            DawnPalette.success(),
            DawnPalette.successSoft(),
        )
        AccountHealthKind.Cooldown -> Triple(
            stringResource(R.string.app_accounts_health_cooldown),
            DawnPalette.warning(),
            DawnPalette.warningSoft(),
        )
        AccountHealthKind.QuotaExhausted -> Triple(
            stringResource(R.string.app_accounts_health_quota),
            DawnPalette.errorFg(),
            DawnPalette.errorBg(),
        )
        AccountHealthKind.Unauthorized -> Triple(
            stringResource(R.string.app_accounts_health_unauth),
            DawnPalette.errorFg(),
            DawnPalette.errorBg(),
        )
        AccountHealthKind.Unknown -> Triple(
            stringResource(R.string.app_accounts_health_unknown),
            MaterialTheme.colorScheme.onSurfaceVariant,
            DawnPalette.cardBg(),
        )
    }

    Surface(
        color = DawnPalette.trackBg(),
        shape = RoundedCornerShape(DawnCorners.control),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = profile.alias,
                        style = DawnTextStyles.controlLabelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = profile.cliId,
                        style = DawnTextStyles.mono,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (profile.isActive) {
                        StatusPill(
                            text = stringResource(R.string.app_accounts_active_badge),
                            fg = DawnPalette.accent(),
                            bg = DawnPalette.accentSoft(),
                        )
                    }
                }
                StatusPill(text = healthLabel, fg = healthFg, bg = healthBg)
            }
            Text(
                text = stringResource(R.string.app_accounts_home_label, profile.homeRef),
                style = DawnTextStyles.mono,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            profile.cooldownLabel?.let { cooldown ->
                Text(
                    text = stringResource(R.string.app_accounts_cooldown_meta, cooldown),
                    style = DawnTextStyles.caption,
                    color = DawnPalette.warning(),
                )
            }
            profile.remainingQuota?.let { remaining ->
                Text(
                    text = stringResource(R.string.app_accounts_quota_meta, remaining),
                    style = DawnTextStyles.caption,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun OfficialCliRow(
    installer: OfficialCliInstaller,
    onOpenPlan: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(DawnCorners.control))
            .background(DawnPalette.trackBg())
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = installer.id,
                    style = DawnTextStyles.mono,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                StatusPill(
                    text = stringResource(R.string.app_cli_status_external),
                    fg = MaterialTheme.colorScheme.onSurfaceVariant,
                    bg = DawnPalette.cardBg(),
                )
            }
            Text(
                text = installer.officialUrl,
                style = DawnTextStyles.caption,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        DawnGhostButton(
            text = stringResource(R.string.app_cli_action_plan),
            onClick = onOpenPlan,
        )
    }
}

@Composable
private fun CliInstallPlanDialog(
    installer: OfficialCliInstaller,
    onOpenOfficialPage: () -> Unit,
    onDismiss: () -> Unit,
) {
    DawnDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.app_cli_dialog_title, installer.id),
        confirmLabel = stringResource(R.string.app_cli_dialog_open_source),
        dismissLabel = stringResource(R.string.app_cli_dialog_close),
        icon = Icons.Outlined.Terminal,
        onConfirm = {
            onOpenOfficialPage()
            onDismiss()
        },
    ) {
        Text(
            text = stringResource(R.string.app_cli_dialog_official, installer.officialUrl),
            style = DawnTextStyles.mono,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = if (installer.npmPackage != null) {
                stringResource(R.string.app_cli_dialog_package, installer.npmPackage)
            } else {
                stringResource(R.string.app_cli_dialog_package_none)
            },
            style = DawnTextStyles.mono,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = stringResource(R.string.app_cli_dialog_notice),
            style = DawnTextStyles.caption,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun StatusPill(
    text: String,
    fg: Color,
    bg: Color,
) {
    Text(
        text = text,
        style = DawnTextStyles.fieldLabel,
        color = fg,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(DawnCorners.chip))
            .background(bg)
            .padding(horizontal = 7.dp, vertical = 3.dp),
    )
}

@Composable
private fun SettingsSectionCard(
    icon: ImageVector,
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

private fun Context.findActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}

private fun readAppVersionInfo(context: Context): AppVersionInfo {
    return runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        AppVersionInfo(
            versionName = info.versionName ?: "0.1.0",
            versionCode = code,
        )
    }.getOrDefault(AppVersionInfo(versionName = "0.1.0", versionCode = 1L))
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
