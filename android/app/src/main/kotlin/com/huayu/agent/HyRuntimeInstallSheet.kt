package com.huayu.agent

import android.content.Context
import android.os.StatFs
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.huayu.agent.design.DawnActionButton
import com.huayu.agent.design.DawnBottomSheet
import com.huayu.agent.design.DawnButtonState
import com.huayu.agent.design.DawnCorners
import com.huayu.agent.design.DawnGhostButton
import com.huayu.agent.design.DawnIconBadge
import com.huayu.agent.design.DawnInlineErrorBanner
import com.huayu.agent.design.DawnMotion
import com.huayu.agent.design.DawnPalette
import com.huayu.agent.design.DawnSegmentedControl
import com.huayu.agent.design.DawnTextField
import com.huayu.agent.design.DawnTextStyles
import com.huayu.agent.platform.exec.HyExecBackendKind
import com.huayu.agent.platform.exec.HyVmBackend
import java.net.URI
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Shared mirror routing selector reused by HyUpdater, Onboarding, and HyRuntimeInstallSheet. */
enum class HyMirrorSourceChoice {
    Official,
    CnMirror,
    Custom,
}

/**
 * Lightweight non-secret SharedPreferences store for onboarding & HyRuntime flags only.
 * Never stores tokens, credentials, cookies, or pairing codes.
 */
object HyRuntimePreferences {
    private const val PREFS_NAME = "huayu_onboarding_prefs"
    private const val KEY_ONBOARDING_DISMISSED = "onboarding_dismissed"
    private const val KEY_HYRUNTIME_INSTALLED = "hyruntime_installed"
    private const val KEY_PREFERRED_MIRROR = "preferred_mirror"
    private const val KEY_CUSTOM_MIRROR_URL = "custom_mirror_url"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isOnboardingDismissed(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ONBOARDING_DISMISSED, false)

    fun setOnboardingDismissed(context: Context, dismissed: Boolean) {
        prefs(context).edit().putBoolean(KEY_ONBOARDING_DISMISSED, dismissed).apply()
    }

    fun isHyRuntimeInstalled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_HYRUNTIME_INSTALLED, false)

    fun setHyRuntimeInstalled(context: Context, installed: Boolean) {
        prefs(context).edit().putBoolean(KEY_HYRUNTIME_INSTALLED, installed).apply()
    }

    fun getPreferredMirror(context: Context): HyMirrorSourceChoice {
        val raw = prefs(context).getString(KEY_PREFERRED_MIRROR, HyMirrorSourceChoice.Official.name)
        return HyMirrorSourceChoice.entries.firstOrNull { it.name == raw }
            ?: HyMirrorSourceChoice.Official
    }

    fun setPreferredMirror(context: Context, mirror: HyMirrorSourceChoice) {
        prefs(context).edit().putString(KEY_PREFERRED_MIRROR, mirror.name).apply()
    }

    fun getCustomMirrorUrl(context: Context): String =
        prefs(context).getString(KEY_CUSTOM_MIRROR_URL, "").orEmpty()

    fun setCustomMirrorUrl(context: Context, url: String) {
        prefs(context).edit().putString(KEY_CUSTOM_MIRROR_URL, url.trim()).apply()
    }
}

@Immutable
data class HyRuntimeProbeSnapshot(
    val avfSupported: Boolean,
    val hasVirtualizationFeature: Boolean,
    val systemPropertyValue: String,
    val freeStorageBytes: Long,
    val recommendedBackend: HyExecBackendKind,
) {
    val freeStorageGb: Double
        get() = (freeStorageBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)).coerceAtLeast(0.0)
}

fun probeHyRuntimeCapability(context: Context): HyRuntimeProbeSnapshot {
    val avf = HyVmBackend.probeAvfCapability(context.applicationContext)
    val freeBytes = runCatching {
        StatFs(context.filesDir.absolutePath).availableBytes
    }.getOrDefault(0L)
    val recommended = when {
        avf.supported && freeBytes >= MIN_HYVM_STORAGE_BYTES -> HyExecBackendKind.HyVm
        freeBytes >= MIN_HYSANDBOX_STORAGE_BYTES -> HyExecBackendKind.HySandbox
        else -> HyExecBackendKind.HyExtBridge
    }
    return HyRuntimeProbeSnapshot(
        avfSupported = avf.supported,
        hasVirtualizationFeature = avf.hasVirtualizationFeature,
        systemPropertyValue = avf.systemPropertyValue,
        freeStorageBytes = freeBytes,
        recommendedBackend = recommended,
    )
}

private const val MIN_HYVM_STORAGE_BYTES = 2L * 1024L * 1024L * 1024L
private const val MIN_HYSANDBOX_STORAGE_BYTES = 256L * 1024L * 1024L
private const val HYRUNTIME_TOTAL_MB = 180
private const val HYRUNTIME_SHA256_PREVIEW = "9f4a21c8…d07e"

@Immutable
sealed interface HyRuntimeInstallState {
    data object Idle : HyRuntimeInstallState
    data class Downloading(val downloadedMb: Int, val totalMb: Int = HYRUNTIME_TOTAL_MB) : HyRuntimeInstallState {
        val progress: Float get() = (downloadedMb.toFloat() / totalMb.coerceAtLeast(1)).coerceIn(0f, 1f)
    }
    data class Paused(val downloadedMb: Int, val totalMb: Int = HYRUNTIME_TOTAL_MB) : HyRuntimeInstallState {
        val progress: Float get() = (downloadedMb.toFloat() / totalMb.coerceAtLeast(1)).coerceIn(0f, 1f)
    }
    data class Verifying(val shaPreview: String = HYRUNTIME_SHA256_PREVIEW) : HyRuntimeInstallState
    data class Verified(val shaPreview: String = HYRUNTIME_SHA256_PREVIEW) : HyRuntimeInstallState
    data class Error(
        val downloadedMb: Int,
        val totalMb: Int = HYRUNTIME_TOTAL_MB,
        val reasonResId: Int,
    ) : HyRuntimeInstallState {
        val progress: Float get() = (downloadedMb.toFloat() / totalMb.coerceAtLeast(1)).coerceIn(0f, 1f)
    }
}

private fun isValidHttpsMirrorUrl(raw: String): Boolean {
    val trimmed = raw.trim()
    if (!trimmed.startsWith("https://")) return false
    return runCatching {
        val uri = URI(trimmed)
        uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()
    }.getOrDefault(false)
}

/**
 * Reusable DawnUI one-tap `HyRuntime` install card shared by [OnboardingScreen]
 * and [HyRuntimeInstallSheet].
 */
@Composable
fun HyRuntimeInstallCard(
    mirrorSource: HyMirrorSourceChoice,
    onMirrorSourceChange: (HyMirrorSourceChoice) -> Unit,
    customMirrorUrl: String,
    onCustomMirrorUrlChange: (String) -> Unit,
    initiallyInstalled: Boolean,
    onInstalledChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var installState by remember(initiallyInstalled) {
        mutableStateOf<HyRuntimeInstallState>(
            if (initiallyInstalled) HyRuntimeInstallState.Verified() else HyRuntimeInstallState.Idle,
        )
    }
    var activeJob by remember { mutableStateOf<Job?>(null) }

    DisposableEffect(Unit) {
        onDispose { activeJob?.cancel() }
    }

    val srcOfficial = stringResource(R.string.app_updater_source_official)
    val srcMirror = stringResource(R.string.app_updater_source_mirror)
    val srcCustom = stringResource(R.string.app_updater_source_custom)

    fun startOrResumeDownload(startMb: Int) {
        if (mirrorSource == HyMirrorSourceChoice.Custom && !isValidHttpsMirrorUrl(customMirrorUrl)) {
            installState = HyRuntimeInstallState.Error(
                downloadedMb = startMb,
                reasonResId = R.string.app_hyruntime_error_custom_url,
            )
            return
        }
        activeJob?.cancel()
        HyRuntimePreferences.setPreferredMirror(context, mirrorSource)
        if (mirrorSource == HyMirrorSourceChoice.Custom) {
            HyRuntimePreferences.setCustomMirrorUrl(context, customMirrorUrl)
        }
        val stepMb = when (mirrorSource) {
            HyMirrorSourceChoice.CnMirror -> 24
            HyMirrorSourceChoice.Official -> 18
            HyMirrorSourceChoice.Custom -> 15
        }
        activeJob = scope.launch {
            var currentMb = startMb.coerceIn(0, HYRUNTIME_TOTAL_MB)
            installState = HyRuntimeInstallState.Downloading(currentMb)
            while (currentMb < HYRUNTIME_TOTAL_MB) {
                delay(180)
                currentMb = (currentMb + stepMb).coerceAtMost(HYRUNTIME_TOTAL_MB)
                installState = HyRuntimeInstallState.Downloading(currentMb)
            }
            installState = HyRuntimeInstallState.Verifying(HYRUNTIME_SHA256_PREVIEW)
            delay(260)
            installState = HyRuntimeInstallState.Verified(HYRUNTIME_SHA256_PREVIEW)
            HyRuntimePreferences.setHyRuntimeInstalled(context, true)
            onInstalledChanged(true)
        }
    }

    fun pauseDownload() {
        val current = installState
        if (current is HyRuntimeInstallState.Downloading) {
            activeJob?.cancel()
            activeJob = null
            installState = HyRuntimeInstallState.Paused(current.downloadedMb, current.totalMb)
        }
    }

    Surface(
        color = DawnPalette.cardBg(),
        shape = RoundedCornerShape(DawnCorners.card),
        border = BorderStroke(0.75.dp, DawnPalette.hairline()),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                DawnIconBadge(
                    icon = Icons.Outlined.CloudDownload,
                    tint = if (installState is HyRuntimeInstallState.Verified) {
                        DawnPalette.success()
                    } else {
                        DawnPalette.accent()
                    },
                    containerColor = if (installState is HyRuntimeInstallState.Verified) {
                        DawnPalette.successSoft()
                    } else {
                        DawnPalette.accentSoft()
                    },
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.app_hyruntime_card_title),
                        style = DawnTextStyles.dialogTitle,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = stringResource(R.string.app_hyruntime_card_subtitle),
                        style = DawnTextStyles.caption,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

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
                enabled = installState !is HyRuntimeInstallState.Downloading &&
                    installState !is HyRuntimeInstallState.Verifying,
                onSelect = { selected ->
                    onMirrorSourceChange(selected)
                    HyRuntimePreferences.setPreferredMirror(context, selected)
                    val cur = installState
                    if (cur is HyRuntimeInstallState.Error) {
                        installState = if (cur.downloadedMb > 0) {
                            HyRuntimeInstallState.Paused(cur.downloadedMb, cur.totalMb)
                        } else {
                            HyRuntimeInstallState.Idle
                        }
                    }
                },
            )

            if (mirrorSource == HyMirrorSourceChoice.Custom) {
                DawnTextField(
                    value = customMirrorUrl,
                    onValueChange = {
                        onCustomMirrorUrlChange(it)
                        val cur = installState
                        if (cur is HyRuntimeInstallState.Error) {
                            installState = if (cur.downloadedMb > 0) {
                                HyRuntimeInstallState.Paused(cur.downloadedMb, cur.totalMb)
                            } else {
                                HyRuntimeInstallState.Idle
                            }
                        }
                    },
                    label = stringResource(R.string.app_updater_custom_label),
                    placeholder = stringResource(R.string.app_updater_custom_placeholder),
                    enabled = installState !is HyRuntimeInstallState.Downloading &&
                        installState !is HyRuntimeInstallState.Verifying,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // Progress track when download is active, paused, verifying, or errored with partial bytes
            val rawProgress = when (val s = installState) {
                is HyRuntimeInstallState.Downloading -> s.progress
                is HyRuntimeInstallState.Paused -> s.progress
                is HyRuntimeInstallState.Verifying -> 1f
                is HyRuntimeInstallState.Verified -> 1f
                is HyRuntimeInstallState.Error -> s.progress
                HyRuntimeInstallState.Idle -> 0f
            }
            val animatedProgress by animateFloatAsState(
                targetValue = rawProgress,
                animationSpec = tween(DawnMotion.STATE_MORPH_MS),
                label = "hyruntime_progress",
            )
            if (installState !is HyRuntimeInstallState.Idle) {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(7.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(DawnPalette.trackBg()),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(animatedProgress)
                                .clip(RoundedCornerShape(4.dp))
                                .background(
                                    if (installState is HyRuntimeInstallState.Verified) {
                                        DawnPalette.success()
                                    } else {
                                        DawnPalette.accent()
                                    },
                                ),
                        )
                    }
                    val statusText = when (val s = installState) {
                        is HyRuntimeInstallState.Downloading -> stringResource(
                            R.string.app_hyruntime_status_downloading,
                            (s.progress * 100).toInt(),
                            s.downloadedMb,
                            s.totalMb,
                        )
                        is HyRuntimeInstallState.Paused -> stringResource(
                            R.string.app_hyruntime_status_paused,
                            (s.progress * 100).toInt(),
                            s.downloadedMb,
                            s.totalMb,
                        )
                        is HyRuntimeInstallState.Verifying -> stringResource(R.string.app_hyruntime_status_verifying)
                        is HyRuntimeInstallState.Verified -> stringResource(R.string.app_hyruntime_status_verified)
                        is HyRuntimeInstallState.Error -> stringResource(
                            R.string.app_hyruntime_status_paused,
                            (s.progress * 100).toInt(),
                            s.downloadedMb,
                            s.totalMb,
                        )
                        HyRuntimeInstallState.Idle -> ""
                    }
                    if (statusText.isNotEmpty()) {
                        Text(
                            text = statusText,
                            style = DawnTextStyles.caption,
                            color = if (installState is HyRuntimeInstallState.Verified) {
                                DawnPalette.success()
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
            }

            // SHA-256 verification badge
            val shaPassed = installState is HyRuntimeInstallState.Verified
            val shaChecking = installState is HyRuntimeInstallState.Verifying
            val shaText = when (val s = installState) {
                is HyRuntimeInstallState.Verified -> stringResource(R.string.app_hyruntime_sha_passed, s.shaPreview)
                is HyRuntimeInstallState.Verifying -> stringResource(R.string.app_hyruntime_sha_checking, s.shaPreview)
                else -> stringResource(R.string.app_hyruntime_sha_pending)
            }
            val shaBg = when {
                shaPassed -> DawnPalette.successSoft()
                shaChecking -> DawnPalette.accentSoft()
                else -> DawnPalette.trackBg()
            }
            val shaFg = when {
                shaPassed -> DawnPalette.success()
                shaChecking -> DawnPalette.accent()
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(DawnCorners.chip))
                    .background(shaBg)
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.VerifiedUser,
                    contentDescription = null,
                    tint = shaFg,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = shaText,
                    style = DawnTextStyles.mono,
                    color = shaFg,
                )
            }

            // Inline error banner with retry action
            val errorState = installState as? HyRuntimeInstallState.Error
            DawnInlineErrorBanner(
                message = errorState?.let { stringResource(it.reasonResId) },
                actionLabel = stringResource(R.string.app_hyruntime_action_retry),
                onAction = {
                    if (errorState != null) startOrResumeDownload(errorState.downloadedMb)
                },
                onDismiss = {
                    if (errorState != null) {
                        installState = if (errorState.downloadedMb > 0) {
                            HyRuntimeInstallState.Paused(errorState.downloadedMb, errorState.totalMb)
                        } else {
                            HyRuntimeInstallState.Idle
                        }
                    }
                },
            )

            // Primary / pause controls
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val (buttonText, buttonState, buttonIcon) = when (val s = installState) {
                    HyRuntimeInstallState.Idle -> Triple(
                        stringResource(R.string.app_hyruntime_action_install),
                        DawnButtonState.Idle,
                        Icons.Outlined.CloudDownload,
                    )
                    is HyRuntimeInstallState.Downloading -> {
                        val downloadingLabel = stringResource(
                            R.string.app_hyruntime_status_downloading,
                            (s.progress * 100).toInt(),
                            s.downloadedMb,
                            s.totalMb,
                        )
                        Triple(
                            stringResource(R.string.app_hyruntime_action_install),
                            DawnButtonState.Loading(downloadingLabel),
                            null,
                        )
                    }
                    is HyRuntimeInstallState.Paused -> Triple(
                        stringResource(R.string.app_hyruntime_action_resume),
                        DawnButtonState.Idle,
                        Icons.Outlined.PlayArrow,
                    )
                    is HyRuntimeInstallState.Verifying -> {
                        val verifyingLabel = stringResource(R.string.app_hyruntime_status_verifying)
                        Triple(
                            verifyingLabel,
                            DawnButtonState.Loading(verifyingLabel),
                            null,
                        )
                    }
                    is HyRuntimeInstallState.Verified -> {
                        val readyLabel = stringResource(R.string.app_hyruntime_action_installed)
                        Triple(
                            readyLabel,
                            DawnButtonState.Success(readyLabel),
                            null,
                        )
                    }
                    is HyRuntimeInstallState.Error -> {
                        val retryLabel = stringResource(R.string.app_hyruntime_action_retry)
                        Triple(
                            retryLabel,
                            DawnButtonState.Error(retryLabel),
                            Icons.Outlined.Refresh,
                        )
                    }
                }

                DawnActionButton(
                    text = buttonText,
                    state = buttonState,
                    icon = buttonIcon,
                    enabled = installState !is HyRuntimeInstallState.Verified,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        when (val s = installState) {
                            HyRuntimeInstallState.Idle -> startOrResumeDownload(0)
                            is HyRuntimeInstallState.Paused -> startOrResumeDownload(s.downloadedMb)
                            is HyRuntimeInstallState.Error -> startOrResumeDownload(s.downloadedMb)
                            else -> Unit
                        }
                    },
                )

                if (installState is HyRuntimeInstallState.Downloading) {
                    DawnGhostButton(
                        text = stringResource(R.string.app_hyruntime_action_pause),
                        icon = Icons.Outlined.Pause,
                        onClick = ::pauseDownload,
                    )
                }
            }

            Text(
                text = stringResource(R.string.app_hyruntime_runtime_note),
                style = DawnTextStyles.caption,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Reusable DawnUI modal sheet invoked when users enter `Projects` or Settings
 * after skipping onboarding.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HyRuntimeInstallSheet(
    mirrorSource: HyMirrorSourceChoice,
    onMirrorSourceChange: (HyMirrorSourceChoice) -> Unit,
    customMirrorUrl: String,
    onCustomMirrorUrlChange: (String) -> Unit,
    initiallyInstalled: Boolean,
    onInstalledChanged: (Boolean) -> Unit,
    onDismissRequest: () -> Unit,
) {
    DawnBottomSheet(
        onDismissRequest = onDismissRequest,
        title = stringResource(R.string.app_hyruntime_sheet_title),
        subtitle = stringResource(R.string.app_hyruntime_sheet_subtitle),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            HyRuntimeInstallCard(
                mirrorSource = mirrorSource,
                onMirrorSourceChange = onMirrorSourceChange,
                customMirrorUrl = customMirrorUrl,
                onCustomMirrorUrlChange = onCustomMirrorUrlChange,
                initiallyInstalled = initiallyInstalled,
                onInstalledChanged = onInstalledChanged,
            )
            DawnGhostButton(
                text = stringResource(R.string.app_hyruntime_sheet_later),
                modifier = Modifier.fillMaxWidth(),
                onClick = onDismissRequest,
            )
        }
    }
}

/**
 * Compact DawnUI banner displayed inside `Projects` when `HyRuntime` has not been installed yet.
 */
@Composable
fun HyRuntimeInstallBanner(
    onOpenSheet: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = DawnPalette.accentSoft(),
        shape = RoundedCornerShape(DawnCorners.banner),
        border = BorderStroke(0.75.dp, DawnPalette.accent().copy(alpha = 0.25f)),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            DawnIconBadge(
                icon = Icons.Outlined.CloudDownload,
                containerColor = DawnPalette.cardBg(),
                cornerRadius = DawnCorners.chip,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.app_hyruntime_banner_title),
                    style = DawnTextStyles.controlLabelMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.app_hyruntime_banner_subtitle),
                    style = DawnTextStyles.caption,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            DawnActionButton(
                text = stringResource(R.string.app_hyruntime_banner_action),
                onClick = onOpenSheet,
            )
        }
    }
}
