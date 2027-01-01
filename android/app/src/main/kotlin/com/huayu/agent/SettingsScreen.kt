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
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.FolderCopy
import androidx.compose.material.icons.outlined.Group
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.huayu.agent.bridge.contracts.CredentialRef
import com.huayu.agent.debugapi.DebugSession
import com.huayu.agent.design.DawnCorners
import com.huayu.agent.design.DawnInlineErrorBanner
import com.huayu.agent.design.DawnListRow
import com.huayu.agent.design.DawnPalette
import com.huayu.agent.design.DawnSectionGroup
import com.huayu.agent.design.DawnSpacing
import com.huayu.agent.design.DawnSwitchRow
import com.huayu.agent.design.DawnTextStyles
import com.huayu.agent.platform.exec.HyCliCatalog
import com.huayu.agent.platform.exec.HyCliCatalogEntry
import com.huayu.agent.platform.exec.HyCliError
import com.huayu.agent.platform.exec.HyCliErrorCode
import com.huayu.agent.platform.exec.HyCliInstallState
import com.huayu.agent.platform.exec.HyCliInstaller
import com.huayu.agent.platform.exec.HyCliMirrorConfig
import com.huayu.agent.platform.exec.HyCliProgress
import com.huayu.agent.platform.exec.HyCliStatus
import com.huayu.agent.platform.exec.HyCliUninstallResult
import com.huayu.agent.platform.hyzuku.HyzukuEngine
import com.huayu.agent.platform.hyzuku.PrivilegeSnapshot
import com.huayu.agent.platform.hyzuku.WirelessPairingRequest
import com.huayu.agent.platform.hyzuku.WirelessPairingTarget
import com.huayu.agent.platform.keepalive.KeepAliveGuideStep
import com.huayu.agent.platform.keepalive.VivoKeepAliveGuide
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class AppLanguageChoice {
    System,
    ZhCn,
    EnUs,
}

@Immutable
private data class AppVersionInfo(
    val versionName: String,
    val versionCode: Long,
)

private enum class SettingsSheetRoute {
    None,
    Language,
    Updates,
    Privilege,
    KeepAlive,
    Accounts,
    CliHub,
}

/**
 * Clean 4-group borderless `Me` screen styled exclusively with DawnUI surface primitives.
 * Top page bar is rendered once by `MainActivity`.
 */
@Composable
fun SettingsScreen(
    selectedLanguage: AppLanguageChoice,
    onSelectLanguage: (AppLanguageChoice) -> Unit,
    hyzukuEngine: HyzukuEngine,
    vivoKeepAliveGuide: VivoKeepAliveGuide,
    cliInstaller: HyCliInstaller,
    onOpenBrowser: () -> Unit,
    mirrorSource: HyMirrorSourceChoice = HyMirrorSourceChoice.Official,
    onMirrorSourceChange: (HyMirrorSourceChoice) -> Unit = {},
    customMirrorUrl: String = "",
    onCustomMirrorUrlChange: (String) -> Unit = {},
    hyRuntimeInstalled: Boolean = false,
    onOpenHyRuntimeSheet: () -> Unit = {},
    onReopenOnboarding: () -> Unit = {},
    hostActivity: Activity? = null,
    darkTheme: Boolean = false,
    onToggleTheme: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val resolvedActivity = hostActivity ?: remember(context) { context.findActivity() }
    val appVersion = remember(context) { readAppVersionInfo(context) }
    val scope = rememberCoroutineScope()

    var activeSheet by remember { mutableStateOf(SettingsSheetRoute.None) }
    var storageGranted by remember { mutableStateOf(hasAllFilesAccess()) }
    var updateChannel by remember { mutableStateOf(UpdateChannelChoice.Stable) }
    var autoSwitchAccount by remember { mutableStateOf(true) }

    var activeCliEntry by remember { mutableStateOf<HyCliCatalogEntry?>(null) }
    var selectedCliPlan by remember { mutableStateOf<HyCliCatalogEntry?>(null) }
    val cliStates = remember { mutableStateMapOf<String, CliRowUiState>() }
    val cliCancelFlags = remember { mutableMapOf<String, AtomicBoolean>() }
    val cliMirrorConfig = remember(mirrorSource, customMirrorUrl) {
        HyCliMirrorConfig(
            preferChinaMirror = mirrorSource == HyMirrorSourceChoice.CnMirror,
            customRegistryUrl = if (mirrorSource == HyMirrorSourceChoice.Custom) {
                customMirrorUrl.trim().takeIf { it.isNotEmpty() }
            } else {
                null
            },
        )
    }

    var privilegeSnapshot by remember { mutableStateOf<PrivilegeSnapshot?>(null) }
    var pairHostPort by remember { mutableStateOf("127.0.0.1:37123") }
    var pairCode by remember { mutableStateOf("") }
    var pairError by remember { mutableStateOf<String?>(null) }
    var pairNotice by remember { mutableStateOf<String?>(null) }
    var guideSteps by remember { mutableStateOf<List<KeepAliveGuideStep>>(emptyList()) }

    var debugTapCount by remember { mutableIntStateOf(0) }
    var debugLastTapMs by remember { mutableLongStateOf(0L) }
    var debugUnlocked by remember { mutableStateOf(false) }
    var showDiagnosticsDialog by remember { mutableStateOf(false) }
    var debugError by remember { mutableStateOf<String?>(null) }
    var debugNotice by remember { mutableStateOf<String?>(null) }

    val pairErrorMsg = stringResource(R.string.app_hyzuku_pair_error)
    val pairNoteMsg = stringResource(R.string.app_hyzuku_pair_note)
    val debugPromptTitle = stringResource(R.string.app_debug_prompt_title)
    val debugErrUnavailable = stringResource(R.string.app_debug_error_unavailable)
    val debugErrAuthTemplate = stringResource(R.string.app_debug_error_auth)
    val debugErrNoActivity = stringResource(R.string.app_debug_error_no_activity)
    val debugRevokedNote = stringResource(R.string.app_debug_revoked_note)
    val cliNoticeUninstalledTemplate = stringResource(R.string.app_cli_notice_uninstalled)
    val cliNoticeCancelled = stringResource(R.string.app_cli_notice_cancelled)
    val cliNoticeNotInstalled = stringResource(R.string.app_cli_notice_not_installed)
    val cliErrorFallbackTemplate = stringResource(R.string.app_cli_error_fallback)
    val cliErrorWithExitTemplate = stringResource(R.string.app_cli_error_with_exit)

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                storageGranted = hasAllFilesAccess()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            cliCancelFlags.values.forEach { it.set(true) }
        }
    }

    LaunchedEffect(Unit) {
        storageGranted = hasAllFilesAccess()
        guideSteps = vivoKeepAliveGuide.buildGuideSteps()
        privilegeSnapshot = hyzukuEngine.querySnapshot()
    }

    LaunchedEffect(cliInstaller) {
        val loaded = withContext(Dispatchers.IO) {
            HyCliCatalog.entries.associate { entry ->
                entry.id to cliInstaller.loadMetadata(entry.id)
            }
        }
        loaded.forEach { (cliId, meta) ->
            val current = cliStates[cliId] ?: CliRowUiState()
            if (current.metadata == null && meta != null) {
                cliStates[cliId] = current.copy(metadata = meta)
            }
        }
    }

    fun launchCliInstallOrUpgrade(entry: HyCliCatalogEntry, isUpgrade: Boolean) {
        val current = cliStates[entry.id] ?: CliRowUiState()
        if (current.isBusy) return
        val cancelFlag = AtomicBoolean(false)
        cliCancelFlags[entry.id] = cancelFlag
        cliStates[entry.id] = current.copy(
            installState = HyCliInstallState.ResolvingBackend(entry.id),
            progressFraction = 0.05f,
            cancelling = false,
            missingRuntime = false,
            missingRuntimeReason = null,
            rawError = null,
            errorMessage = null,
            notice = null,
        )
        scope.launch {
            val progressChannel = Channel<HyCliProgress>(Channel.UNLIMITED)
            val collector = launch {
                for (progress in progressChannel) {
                    val prev = cliStates[entry.id] ?: CliRowUiState()
                    cliStates[entry.id] = applyCliProgress(
                        previous = prev,
                        progress = progress,
                        noticeCancelled = cliNoticeCancelled,
                        errorFallbackTemplate = cliErrorFallbackTemplate,
                        errorWithExitTemplate = cliErrorWithExitTemplate,
                    )
                }
            }
            val finalState = try {
                withContext(Dispatchers.IO) {
                    if (isUpgrade) {
                        cliInstaller.upgrade(
                            cliId = entry.id,
                            mirrorConfig = cliMirrorConfig,
                            onProgress = { progressChannel.trySend(it) },
                            isCancelled = { cancelFlag.get() },
                        )
                    } else {
                        cliInstaller.install(
                            cliId = entry.id,
                            mirrorConfig = cliMirrorConfig,
                            onProgress = { progressChannel.trySend(it) },
                            isCancelled = { cancelFlag.get() },
                        )
                    }
                }
            } finally {
                progressChannel.close()
                collector.join()
                cliCancelFlags.remove(entry.id)
            }
            val latest = cliStates[entry.id] ?: CliRowUiState()
            cliStates[entry.id] = applyCliTerminalState(
                previous = latest,
                finalState = finalState,
                noticeCancelled = cliNoticeCancelled,
                errorFallbackTemplate = cliErrorFallbackTemplate,
                errorWithExitTemplate = cliErrorWithExitTemplate,
            )
        }
    }

    fun launchCliCheckStatus(entry: HyCliCatalogEntry) {
        val current = cliStates[entry.id] ?: CliRowUiState()
        if (current.isBusy) return
        cliStates[entry.id] = current.copy(
            checking = true,
            missingRuntime = false,
            missingRuntimeReason = null,
            rawError = null,
            errorMessage = null,
            notice = null,
        )
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                cliInstaller.checkStatus(entry.id)
            }
            val prev = cliStates[entry.id] ?: CliRowUiState()
            cliStates[entry.id] = when (result) {
                is HyCliStatus.Installed -> prev.copy(
                    checking = false,
                    status = result,
                    metadata = result.metadata ?: prev.metadata,
                    missingRuntime = false,
                    missingRuntimeReason = null,
                    rawError = null,
                    errorMessage = null,
                    notice = null,
                )
                is HyCliStatus.NotInstalled -> prev.copy(
                    checking = false,
                    status = result,
                    metadata = null,
                    installState = HyCliInstallState.Idle,
                    progressFraction = 0f,
                    missingRuntime = false,
                    missingRuntimeReason = null,
                    rawError = null,
                    errorMessage = null,
                    notice = cliNoticeNotInstalled,
                )
                is HyCliStatus.MissingRuntime -> prev.copy(
                    checking = false,
                    status = result,
                    missingRuntime = true,
                    missingRuntimeReason = result.message,
                    rawError = null,
                    errorMessage = null,
                    notice = null,
                )
                is HyCliStatus.UnknownCli -> prev.copy(
                    checking = false,
                    status = result,
                    missingRuntime = false,
                    missingRuntimeReason = null,
                    rawError = null,
                    errorMessage = String.format(Locale.getDefault(), cliErrorFallbackTemplate, HyCliErrorCode.UNKNOWN_CLI.name),
                    notice = null,
                )
                is HyCliStatus.Error -> {
                    val isMissing = result.error.code == HyCliErrorCode.MISSING_RUNTIME
                    prev.copy(
                        checking = false,
                        status = result,
                        missingRuntime = isMissing,
                        missingRuntimeReason = if (isMissing) result.error.message else null,
                        rawError = if (isMissing) null else result.error,
                        errorMessage = if (isMissing) {
                            null
                        } else {
                            formatCliError(result.error, cliErrorFallbackTemplate, cliErrorWithExitTemplate)
                        },
                        notice = null,
                    )
                }
            }
        }
    }

    fun launchCliUninstall(entry: HyCliCatalogEntry) {
        val current = cliStates[entry.id] ?: CliRowUiState()
        if (current.isBusy) return
        val cancelFlag = AtomicBoolean(false)
        cliCancelFlags[entry.id] = cancelFlag
        cliStates[entry.id] = current.copy(
            uninstalling = true,
            cancelling = false,
            missingRuntime = false,
            missingRuntimeReason = null,
            rawError = null,
            errorMessage = null,
            notice = null,
        )
        scope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    cliInstaller.uninstall(
                        cliId = entry.id,
                        isCancelled = { cancelFlag.get() },
                    )
                }
            } finally {
                cliCancelFlags.remove(entry.id)
            }
            val prev = cliStates[entry.id] ?: CliRowUiState()
            cliStates[entry.id] = when (result) {
                is HyCliUninstallResult.Success -> prev.copy(
                    uninstalling = false,
                    cancelling = false,
                    installState = HyCliInstallState.Idle,
                    status = HyCliStatus.NotInstalled(entry.id),
                    metadata = null,
                    progressFraction = 0f,
                    missingRuntime = false,
                    missingRuntimeReason = null,
                    rawError = null,
                    errorMessage = null,
                    notice = String.format(Locale.getDefault(), cliNoticeUninstalledTemplate, result.backend.name),
                )
                is HyCliUninstallResult.Failed -> {
                    val isMissing = result.error.code == HyCliErrorCode.MISSING_RUNTIME
                    prev.copy(
                        uninstalling = false,
                        cancelling = false,
                        missingRuntime = isMissing,
                        missingRuntimeReason = if (isMissing) result.error.message else null,
                        rawError = if (isMissing) null else result.error,
                        errorMessage = if (isMissing) {
                            null
                        } else {
                            formatCliError(result.error, cliErrorFallbackTemplate, cliErrorWithExitTemplate)
                        },
                        notice = null,
                    )
                }
                is HyCliUninstallResult.Cancelled -> prev.copy(
                    uninstalling = false,
                    cancelling = false,
                    installState = HyCliInstallState.Cancelled(entry.id, stage = "Uninstall"),
                    missingRuntimeReason = null,
                    rawError = null,
                    errorMessage = null,
                    notice = cliNoticeCancelled,
                )
            }
        }
    }

    fun cancelCliOperation(cliId: String) {
        cliCancelFlags[cliId]?.set(true)
        val prev = cliStates[cliId] ?: return
        if (prev.isInstallingOrUpgrading || prev.uninstalling) {
            cliStates[cliId] = prev.copy(cancelling = true)
        }
    }

    when (activeSheet) {
        SettingsSheetRoute.None -> Unit
        SettingsSheetRoute.Language -> LanguagePickerSheet(
            selected = selectedLanguage,
            onSelect = onSelectLanguage,
            onDismiss = { activeSheet = SettingsSheetRoute.None },
        )
        SettingsSheetRoute.Updates -> UpdateAndMirrorSheet(
            versionName = appVersion.versionName,
            updateChannel = updateChannel,
            onChannelChange = { updateChannel = it },
            mirrorSource = mirrorSource,
            onMirrorSourceChange = {
                onMirrorSourceChange(it)
                HyRuntimePreferences.setPreferredMirror(context, it)
            },
            customMirrorUrl = customMirrorUrl,
            onCustomMirrorUrlChange = {
                onCustomMirrorUrlChange(it)
                HyRuntimePreferences.setCustomMirrorUrl(context, it)
            },
            onDismiss = { activeSheet = SettingsSheetRoute.None },
        )
        SettingsSheetRoute.Privilege -> HyzukuPrivilegeSheet(
            snapshot = privilegeSnapshot,
            pairHostPort = pairHostPort,
            onPairHostPortChange = { pairHostPort = it; pairError = null },
            pairCode = pairCode,
            onPairCodeChange = { pairCode = it; pairError = null },
            pairError = pairError,
            onDismissError = { pairError = null },
            pairNotice = pairNotice,
            onPairSubmit = {
                val parts = pairHostPort.trim().split(":")
                val host = parts.getOrNull(0).orEmpty()
                val port = parts.getOrNull(1)?.toIntOrNull()
                val codeDigits = pairCode.trim()
                if (host.isBlank() || port == null || port !in 1..65535 || codeDigits.length != 6) {
                    pairError = pairErrorMsg
                    return@HyzukuPrivilegeSheet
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
            onDismiss = { activeSheet = SettingsSheetRoute.None },
        )
        SettingsSheetRoute.KeepAlive -> KeepAliveGuideSheet(
            steps = guideSteps,
            onOpenStep = { step ->
                step.settingsIntent?.let { intent -> runCatching { context.startActivity(intent) } }
            },
            onDismiss = { activeSheet = SettingsSheetRoute.None },
        )
        SettingsSheetRoute.Accounts -> AccountsSubSheet(
            autoSwitchAccount = autoSwitchAccount,
            onAutoSwitchChange = { autoSwitchAccount = it },
            onDismiss = { activeSheet = SettingsSheetRoute.None },
        )
        SettingsSheetRoute.CliHub -> OfficialCliHubSheet(
            cliStates = cliStates,
            onSelectCli = { entry -> activeCliEntry = entry },
            onDismiss = { activeSheet = SettingsSheetRoute.None },
        )
    }

    activeCliEntry?.let { entry ->
        val rowState = cliStates[entry.id] ?: CliRowUiState()
        val localizedError = resolveCliErrorBannerMessage(
            rowState = rowState,
            fallbackTemplate = cliErrorFallbackTemplate,
            withExitTemplate = cliErrorWithExitTemplate,
        )
        CliDetailActionSheet(
            entry = entry,
            rowState = rowState,
            localizedError = localizedError,
            onInstall = { launchCliInstallOrUpgrade(entry, isUpgrade = false) },
            onUpgrade = { launchCliInstallOrUpgrade(entry, isUpgrade = true) },
            onCheckStatus = { launchCliCheckStatus(entry) },
            onUninstall = { launchCliUninstall(entry) },
            onCancel = { cancelCliOperation(entry.id) },
            onOpenHyRuntimeSheet = {
                activeCliEntry = null
                activeSheet = SettingsSheetRoute.None
                onOpenHyRuntimeSheet()
            },
            onOpenPlan = { selectedCliPlan = entry },
            onDismiss = { activeCliEntry = null },
        )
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

    if (showDiagnosticsDialog) {
        DiagnosticsSessionDialog(
            onRevoke = {
                DebugSession.revoke()
                debugUnlocked = false
                debugTapCount = 0
                debugError = null
                debugNotice = debugRevokedNote
            },
            onDismiss = { showDiagnosticsDialog = false },
        )
    }

    val currentLangLabel = when (selectedLanguage) {
        AppLanguageChoice.System -> stringResource(R.string.app_lang_system)
        AppLanguageChoice.ZhCn -> stringResource(R.string.app_lang_zh)
        AppLanguageChoice.EnUs -> stringResource(R.string.app_lang_en)
    }
    val privilegeReady = privilegeSnapshot?.isReady == true ||
        privilegeSnapshot?.deviceOwnerStatus?.isDeviceOwner == true
    val installedCliCount = HyCliCatalog.entries.count { cliStates[it.id]?.installedVersion != null }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(DawnPalette.bgCanvas()),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        // 1. General
        item {
            DawnSectionGroup(header = stringResource(R.string.app_settings_group_general)) {
                DawnListRow(
                    title = stringResource(R.string.app_lang_title),
                    leading = { SettingsRowIcon(Icons.Outlined.Language) },
                    trailing = {
                        Text(
                            text = currentLangLabel,
                            style = DawnTextStyles.captionText,
                            color = DawnPalette.textSecondary(),
                        )
                    },
                    showChevron = true,
                    showDivider = false,
                    dividerStartIndent = 48.dp,
                    onClick = { activeSheet = SettingsSheetRoute.Language },
                )
                DawnSwitchRow(
                    title = stringResource(R.string.app_settings_dark_mode),
                    leadingIcon = Icons.Outlined.DarkMode,
                    checked = darkTheme,
                    onCheckedChange = { onToggleTheme() },
                    modifier = Modifier
                        .heightIn(min = DawnSpacing.rowMinHeight)
                        .padding(horizontal = 16.dp),
                )
            }
        }

        // 2. Permissions & Environment
        item {
            DawnSectionGroup(header = stringResource(R.string.app_settings_group_permissions)) {
                DawnListRow(
                    title = stringResource(R.string.app_storage_title),
                    leading = { SettingsRowIcon(Icons.Outlined.FolderCopy) },
                    trailing = {
                        SettingsStatusText(
                            text = stringResource(
                                if (storageGranted) {
                                    R.string.app_storage_granted_badge
                                } else {
                                    R.string.app_storage_missing_badge
                                },
                            ),
                            dotColor = if (storageGranted) DawnPalette.textPrimary().copy(alpha = 0.85f) else DawnPalette.textMuted(),
                            muted = false,
                        )
                    },
                    showChevron = true,
                    showDivider = false,
                    dividerStartIndent = 48.dp,
                    onClick = {
                        launchAllFilesAccessSettings(context)
                        storageGranted = hasAllFilesAccess()
                    },
                )
                DawnListRow(
                    title = stringResource(R.string.app_settings_row_runtime),
                    leading = { SettingsRowIcon(Icons.Outlined.CloudDownload) },
                    trailing = {
                        SettingsStatusText(
                            text = stringResource(
                                if (hyRuntimeInstalled) {
                                    R.string.app_hyruntime_entry_ready
                                } else {
                                    R.string.app_hyruntime_entry_pending
                                },
                            ),
                            dotColor = if (hyRuntimeInstalled) DawnPalette.textPrimary().copy(alpha = 0.85f) else null,
                            muted = !hyRuntimeInstalled,
                        )
                    },
                    showChevron = true,
                    showDivider = false,
                    dividerStartIndent = 48.dp,
                    onClick = onOpenHyRuntimeSheet,
                )
                DawnListRow(
                    title = stringResource(R.string.app_settings_row_privilege),
                    leading = { SettingsRowIcon(Icons.Outlined.Security) },
                    trailing = {
                        SettingsStatusText(
                            text = stringResource(
                                if (privilegeReady) {
                                    R.string.app_hyzuku_status_ready
                                } else {
                                    R.string.app_hyzuku_status_inactive
                                },
                            ),
                            dotColor = if (privilegeReady) DawnPalette.textPrimary().copy(alpha = 0.85f) else null,
                            muted = !privilegeReady,
                        )
                    },
                    showChevron = true,
                    showDivider = false,
                    dividerStartIndent = 48.dp,
                    onClick = { activeSheet = SettingsSheetRoute.Privilege },
                )
                DawnListRow(
                    title = stringResource(R.string.app_settings_row_keepalive),
                    leading = { SettingsRowIcon(Icons.Outlined.BatteryChargingFull) },
                    showChevron = true,
                    onClick = { activeSheet = SettingsSheetRoute.KeepAlive },
                )
            }
        }

        // 3. Accounts & Tools
        item {
            DawnSectionGroup(header = stringResource(R.string.app_settings_group_tools)) {
                DawnListRow(
                    title = stringResource(R.string.app_settings_row_cli),
                    leading = { SettingsRowIcon(Icons.Outlined.Terminal) },
                    trailing = {
                        if (installedCliCount > 0) {
                            SettingsStatusText(
                                text = installedCliCount.toString(),
                                muted = false,
                            )
                        }
                    },
                    showChevron = true,
                    showDivider = false,
                    dividerStartIndent = 48.dp,
                    onClick = { activeSheet = SettingsSheetRoute.CliHub },
                )
                DawnListRow(
                    title = stringResource(R.string.app_settings_row_accounts),
                    leading = { SettingsRowIcon(Icons.Outlined.Group) },
                    trailing = {
                        SettingsStatusText(
                            text = stringResource(R.string.app_accounts_count_empty),
                            muted = true,
                        )
                    },
                    showChevron = true,
                    showDivider = false,
                    dividerStartIndent = 48.dp,
                    onClick = { activeSheet = SettingsSheetRoute.Accounts },
                )
                DawnListRow(
                    title = stringResource(R.string.app_settings_row_browser),
                    leading = { SettingsRowIcon(Icons.Outlined.Public) },
                    showChevron = true,
                    onClick = onOpenBrowser,
                )
            }
        }

        // 4. About & Updates
        item {
            DawnSectionGroup(header = stringResource(R.string.app_settings_group_about)) {
                DawnListRow(
                    title = stringResource(R.string.app_settings_row_check_update),
                    leading = { SettingsRowIcon(Icons.Outlined.SystemUpdate) },
                    trailing = {
                        Text(
                            text = "v${appVersion.versionName}",
                            style = DawnTextStyles.captionText,
                            color = DawnPalette.textSecondary(),
                        )
                    },
                    showChevron = true,
                    showDivider = false,
                    dividerStartIndent = 48.dp,
                    onClick = { activeSheet = SettingsSheetRoute.Updates },
                )
                DawnListRow(
                    title = stringResource(R.string.app_settings_row_version),
                    subtitle = if (debugTapCount in 2..4 && !debugUnlocked) {
                        stringResource(R.string.app_debug_taps_remaining, 5 - debugTapCount)
                    } else {
                        null
                    },
                    leading = { SettingsRowIcon(Icons.Outlined.Info) },
                    trailing = {
                        if (debugUnlocked) {
                            SettingsStatusText(
                                text = stringResource(R.string.app_debug_status_unlocked),
                                dotColor = DawnPalette.textPrimary().copy(alpha = 0.85f),
                                muted = false,
                            )
                        } else {
                            Text(
                                text = "${appVersion.versionName} (${appVersion.versionCode})",
                                style = DawnTextStyles.captionText,
                                color = DawnPalette.textMuted(),
                            )
                        }
                    },
                    onClick = {
                        if (debugUnlocked) {
                            showDiagnosticsDialog = true
                            return@DawnListRow
                        }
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
                            return@DawnListRow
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
                )
            }
        }

        if (!debugError.isNullOrBlank()) {
            item {
                DawnInlineErrorBanner(
                    message = debugError,
                    onDismiss = { debugError = null },
                )
            }
        }

        if (!debugNotice.isNullOrBlank()) {
            item {
                Text(
                    text = debugNotice.orEmpty(),
                    style = DawnTextStyles.captionText,
                    color = DawnPalette.textSecondary(),
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
            }
        }

        item {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp, bottom = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(R.string.app_settings_onboarding_rerun),
                    style = DawnTextStyles.captionText,
                    color = DawnPalette.textMuted(),
                    modifier = Modifier
                        .clip(RoundedCornerShape(DawnCorners.chip))
                        .clickable(role = Role.Button, onClick = onReopenOnboarding)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }
    }
}

@Composable
private fun SettingsRowIcon(icon: ImageVector) {
    Icon(
        imageVector = icon,
        contentDescription = null,
        tint = DawnPalette.textPrimary().copy(alpha = 0.85f),
        modifier = Modifier.size(20.dp),
    )
}

@Composable
private fun SettingsStatusText(
    text: String,
    dotColor: Color? = null,
    muted: Boolean = false,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (dotColor != null) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(dotColor.copy(alpha = 0.85f)),
            )
        }
        Text(
            text = text,
            style = DawnTextStyles.captionText,
            color = if (muted) DawnPalette.textMuted() else DawnPalette.textSecondary(),
            maxLines = 1,
            softWrap = false,
        )
    }
}

private fun applyCliProgress(
    previous: CliRowUiState,
    progress: HyCliProgress,
    noticeCancelled: String,
    errorFallbackTemplate: String,
    errorWithExitTemplate: String,
): CliRowUiState {
    val state = progress.state
    return when (state) {
        HyCliInstallState.Idle -> previous.copy(
            installState = state,
            progressFraction = progress.progressFraction,
        )
        is HyCliInstallState.ResolvingBackend,
        is HyCliInstallState.Downloading,
        is HyCliInstallState.Installing,
        is HyCliInstallState.Verifying,
        -> previous.copy(
            installState = state,
            progressFraction = progress.progressFraction,
            missingRuntime = false,
            missingRuntimeReason = null,
            rawError = null,
            errorMessage = null,
            notice = null,
        )
        is HyCliInstallState.Installed -> previous.copy(
            installState = state,
            metadata = state.metadata,
            status = HyCliStatus.Installed(
                cliId = state.cliId,
                version = state.metadata.version,
                backend = state.metadata.backend,
                metadata = state.metadata,
            ),
            progressFraction = 1f,
            cancelling = false,
            missingRuntime = false,
            missingRuntimeReason = null,
            rawError = null,
            errorMessage = null,
            notice = null,
        )
        is HyCliInstallState.Failed -> {
            val isMissing = state.error.code == HyCliErrorCode.MISSING_RUNTIME
            previous.copy(
                installState = state,
                progressFraction = 0f,
                cancelling = false,
                missingRuntime = isMissing,
                missingRuntimeReason = if (isMissing) state.error.message else null,
                rawError = if (isMissing) null else state.error,
                errorMessage = if (isMissing) {
                    null
                } else {
                    formatCliError(state.error, errorFallbackTemplate, errorWithExitTemplate)
                },
                notice = null,
            )
        }
        is HyCliInstallState.Cancelled -> previous.copy(
            installState = state,
            progressFraction = 0f,
            cancelling = false,
            missingRuntime = false,
            missingRuntimeReason = null,
            rawError = null,
            errorMessage = null,
            notice = noticeCancelled,
        )
    }
}

private fun applyCliTerminalState(
    previous: CliRowUiState,
    finalState: HyCliInstallState,
    noticeCancelled: String,
    errorFallbackTemplate: String,
    errorWithExitTemplate: String,
): CliRowUiState = applyCliProgress(
    previous = previous,
    progress = HyCliProgress(
        cliId = when (finalState) {
            is HyCliInstallState.Installed -> finalState.cliId
            is HyCliInstallState.Failed -> finalState.cliId
            is HyCliInstallState.Cancelled -> finalState.cliId
            is HyCliInstallState.ResolvingBackend -> finalState.cliId
            is HyCliInstallState.Downloading -> finalState.cliId
            is HyCliInstallState.Installing -> finalState.cliId
            is HyCliInstallState.Verifying -> finalState.cliId
            HyCliInstallState.Idle -> ""
        },
        state = finalState,
        progressFraction = if (finalState is HyCliInstallState.Installed) 1f else 0f,
    ),
    noticeCancelled = noticeCancelled,
    errorFallbackTemplate = errorFallbackTemplate,
    errorWithExitTemplate = errorWithExitTemplate,
)

@Composable
private fun resolveCliErrorBannerMessage(
    rowState: CliRowUiState,
    fallbackTemplate: String,
    withExitTemplate: String,
): String? {
    val error = rowState.rawError
    if (error != null) {
        val hyVmRes = findHyVmMissingRuntimeStringResOrNull(error.message)
        if (hyVmRes != null) {
            val localized = stringResource(hyVmRes)
            return if (error.exitCode != null) {
                String.format(Locale.getDefault(), withExitTemplate, localized, error.exitCode)
            } else {
                localized
            }
        }
        return formatCliError(error, fallbackTemplate, withExitTemplate)
    }
    return rowState.errorMessage
}

private fun formatCliError(
    error: HyCliError,
    fallbackTemplate: String,
    withExitTemplate: String,
): String {
    val message = error.message.ifBlank {
        String.format(Locale.getDefault(), fallbackTemplate, error.code.name)
    }
    return if (error.exitCode != null) {
        String.format(Locale.getDefault(), withExitTemplate, message, error.exitCode)
    } else {
        message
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
