package com.huayu.agent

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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.huayu.agent.design.DawnActionButton
import com.huayu.agent.design.DawnCorners
import com.huayu.agent.design.DawnGhostButton
import com.huayu.agent.design.DawnIconBadge
import com.huayu.agent.design.DawnPalette
import com.huayu.agent.design.DawnTextStyles
import com.huayu.agent.platform.exec.HyRuntimeInstaller
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * First-launch smart onboarding step for `HyRuntime`.
 * Non-blocking: always exposes an explicit "Skip for now" action so users are never locked out.
 */
@Composable
fun OnboardingScreen(
    hyRuntimeInstaller: HyRuntimeInstaller,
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
    val appContext = remember(context) { context.applicationContext }
    var probe by remember { mutableStateOf<HyRuntimeProbeSnapshot?>(null) }
    var isProbing by remember { mutableStateOf(true) }
    var probeRetryNonce by remember { mutableIntStateOf(0) }
    var installed by remember(hyRuntimeInstalled) { mutableStateOf(hyRuntimeInstalled) }

    LaunchedEffect(appContext, probeRetryNonce) {
        isProbing = true
        probe = withContext(Dispatchers.IO) { probeHyRuntimeCapability(appContext) }
        isProbing = false
    }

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

            // Live HyVmCapabilityProbe readout (AVF / pKVM / Gunyah, free storage, backend, ProbeUnknown)
            item {
                HyVmCapabilityProbeCard(
                    probe = probe,
                    isProbing = isProbing,
                    onRetry = { probeRetryNonce++ },
                )
            }

            // Shared one-tap HyRuntime install card wired to real HyRuntimeInstaller
            item {
                HyRuntimeInstallCard(
                    installer = hyRuntimeInstaller,
                    mirrorSource = mirrorSource,
                    onMirrorSourceChange = onMirrorSourceChange,
                    customMirrorUrl = customMirrorUrl,
                    onCustomMirrorUrlChange = onCustomMirrorUrlChange,
                    initiallyInstalled = installed,
                    onInstalledChanged = { nowInstalled ->
                        installed = nowInstalled
                        onInstalledChanged(nowInstalled)
                    },
                    showProbeReadout = false,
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
                        HyRuntimePreferences.setOnboardingDismissed(appContext, true)
                        onCompleteOrSkip()
                    },
                )
            } else {
                DawnGhostButton(
                    text = stringResource(R.string.app_onb_skip),
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        HyRuntimePreferences.setOnboardingDismissed(appContext, true)
                        onCompleteOrSkip()
                    },
                )
            }
        }
    }
}
