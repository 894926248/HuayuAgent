package com.huayu.agent

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.huayu.agent.design.DawnActionButton
import com.huayu.agent.design.DawnCorners
import com.huayu.agent.design.DawnGhostButton
import com.huayu.agent.design.DawnIconBadge
import com.huayu.agent.design.DawnPalette
import com.huayu.agent.design.DawnTextStyles
import com.huayu.agent.platform.exec.HyExecBackendKind

/**
 * First-launch smart onboarding step for `HyRuntime`.
 * Non-blocking: always exposes an explicit "Skip for now" action so users are never locked out.
 */
@Composable
fun OnboardingScreen(
    mirrorSource: HyMirrorSourceChoice,
    onMirrorSourceChange: (HyMirrorSourceChoice) -> Unit,
    customMirrorUrl: String,
    onCustomMirrorUrlChange: (String) -> Unit,
    hyRuntimeInstalled: Boolean,
    onInstalledChanged: (Boolean) -> Unit,
    onCompleteOrSkip: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val probe = remember(context) { probeHyRuntimeCapability(context) }
    var installed by remember(hyRuntimeInstalled) { mutableStateOf(hyRuntimeInstalled) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(DawnPalette.current().surfaceLayer1)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        DawnIconBadge(
                            icon = Icons.Outlined.AutoAwesome,
                            cornerRadius = DawnCorners.control,
                        )
                        Surface(
                            color = DawnPalette.accentSoft(),
                            shape = RoundedCornerShape(DawnCorners.chip),
                        ) {
                            Text(
                                text = stringResource(R.string.app_onb_step_badge),
                                style = DawnTextStyles.fieldLabel,
                                color = DawnPalette.accent(),
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }
                    Text(
                        text = stringResource(R.string.app_onb_title),
                        style = DawnTextStyles.sectionTitle,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = stringResource(R.string.app_onb_subtitle),
                        style = DawnTextStyles.body,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Auto-probe summary card: AVF / pKVM / Gunyah, free storage, recommended backend
            item {
                Surface(
                    color = DawnPalette.cardBg(),
                    shape = RoundedCornerShape(DawnCorners.card),
                    border = BorderStroke(0.75.dp, DawnPalette.hairline()),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.app_onb_probe_title),
                            style = DawnTextStyles.dialogTitle,
                            color = MaterialTheme.colorScheme.onSurface,
                        )

                        ProbeMetricRow(
                            icon = Icons.Outlined.Memory,
                            label = stringResource(R.string.app_onb_probe_virt_label),
                            badgeText = stringResource(
                                if (probe.avfSupported) {
                                    R.string.app_onb_probe_supported
                                } else {
                                    R.string.app_onb_probe_unsupported
                                },
                            ),
                            badgeFg = if (probe.avfSupported) DawnPalette.success() else DawnPalette.warning(),
                            badgeBg = if (probe.avfSupported) DawnPalette.successSoft() else DawnPalette.warningSoft(),
                        )

                        ProbeMetricRow(
                            icon = Icons.Outlined.Storage,
                            label = stringResource(R.string.app_onb_probe_storage_label),
                            badgeText = String.format(
                                stringResource(R.string.app_onb_probe_storage_value),
                                probe.freeStorageGb,
                            ),
                            badgeFg = if (probe.freeStorageGb >= 2.0) DawnPalette.success() else DawnPalette.warning(),
                            badgeBg = if (probe.freeStorageGb >= 2.0) DawnPalette.successSoft() else DawnPalette.warningSoft(),
                        )

                        val backendLabel = when (probe.recommendedBackend) {
                            HyExecBackendKind.HyVm -> stringResource(R.string.app_onb_backend_hyvm)
                            HyExecBackendKind.HySandbox -> stringResource(R.string.app_onb_backend_hysandbox)
                            HyExecBackendKind.HyExtBridge -> stringResource(R.string.app_onb_backend_hyext)
                            HyExecBackendKind.HyShell -> stringResource(R.string.app_onb_backend_hysandbox)
                        }
                        ProbeMetricRow(
                            icon = Icons.Outlined.Terminal,
                            label = stringResource(R.string.app_onb_probe_backend_label),
                            badgeText = backendLabel,
                            badgeFg = DawnPalette.accent(),
                            badgeBg = DawnPalette.accentSoft(),
                        )

                        if (probe.recommendedBackend != HyExecBackendKind.HyVm) {
                            Text(
                                text = stringResource(R.string.app_onb_backend_fallback_note),
                                style = DawnTextStyles.caption,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            // Shared one-tap HyRuntime install card with mirror selector & SHA-256 verification
            item {
                HyRuntimeInstallCard(
                    mirrorSource = mirrorSource,
                    onMirrorSourceChange = onMirrorSourceChange,
                    customMirrorUrl = customMirrorUrl,
                    onCustomMirrorUrlChange = onCustomMirrorUrlChange,
                    initiallyInstalled = installed,
                    onInstalledChanged = { nowInstalled ->
                        installed = nowInstalled
                        onInstalledChanged(nowInstalled)
                    },
                )
            }
        }

        HorizontalDivider(thickness = 0.5.dp, color = DawnPalette.hairline())

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(DawnPalette.cardBg())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (installed) {
                DawnActionButton(
                    text = stringResource(R.string.app_onb_enter),
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        HyRuntimePreferences.setOnboardingDismissed(context, true)
                        onCompleteOrSkip()
                    },
                )
            } else {
                DawnGhostButton(
                    text = stringResource(R.string.app_onb_skip),
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        HyRuntimePreferences.setOnboardingDismissed(context, true)
                        onCompleteOrSkip()
                    },
                )
            }
        }
    }
}

@Composable
private fun ProbeMetricRow(
    icon: ImageVector,
    label: String,
    badgeText: String,
    badgeFg: Color,
    badgeBg: Color,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 2.dp),
        )
        Text(
            text = label,
            style = DawnTextStyles.controlLabelMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = badgeText,
            style = DawnTextStyles.fieldLabel,
            color = badgeFg,
            modifier = Modifier
                .clip(RoundedCornerShape(DawnCorners.chip))
                .background(badgeBg)
                .padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}
