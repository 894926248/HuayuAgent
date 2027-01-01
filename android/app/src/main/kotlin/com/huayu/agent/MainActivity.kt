package com.huayu.agent

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import android.os.LocaleList
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.huayu.agent.design.DawnCorners
import com.huayu.agent.design.DawnGhostButton
import com.huayu.agent.design.DawnIconBadge
import com.huayu.agent.design.DawnPalette
import com.huayu.agent.design.DawnTextStyles
import com.huayu.agent.design.DawnTheme
import com.huayu.agent.design.DawnTopBarActionDivider
import com.huayu.agent.design.DawnTopBarActionPill
import com.huayu.agent.design.DawnTopBarBrandMark
import com.huayu.agent.design.DawnTopBarIconSlot
import com.huayu.agent.feature.artifacts.ArtifactsScreen
import com.huayu.agent.feature.automations.AutomationsScreen
import com.huayu.agent.feature.chat.ChatWorkbenchScreen
import com.huayu.agent.feature.items.ItemsWorkspaceScreen
import com.huayu.agent.feature.workers.WorkersScreen
import com.huayu.agent.platform.browser.HyBrowserPanel
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private enum class AppDestination(
    val labelResId: Int,
    val icon: ImageVector,
) {
    Chat(R.string.app_nav_chat, Icons.Outlined.ChatBubbleOutline),
    Projects(R.string.app_nav_projects, Icons.Outlined.FolderOpen),
    Workers(R.string.app_nav_workers, Icons.Outlined.Hub),
    Automations(R.string.app_nav_automations, Icons.Outlined.Schedule),
    Artifacts(R.string.app_nav_artifacts, Icons.Outlined.Inventory2),
    Settings(R.string.app_nav_settings, Icons.Outlined.Settings),
}

/**
 * Single-Activity Compose shell for HuayuAgent styled exclusively with `DawnUI`.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as HuayuAgentApplication
        setContent {
            val systemDark = isSystemInDarkTheme()
            var darkTheme by remember { mutableStateOf(systemDark) }
            var languageChoice by remember { mutableStateOf(AppLanguageChoice.System) }
            val localizedContext = remember(languageChoice, this) {
                wrapLocaleContext(this, languageChoice)
            }

            CompositionLocalProvider(
                LocalContext provides localizedContext,
                LocalConfiguration provides localizedContext.resources.configuration,
            ) {
                DawnTheme(darkTheme = darkTheme) {
                    HuayuAgentShell(
                        app = app,
                        hostActivity = this,
                        darkTheme = darkTheme,
                        onToggleTheme = { darkTheme = !darkTheme },
                        languageChoice = languageChoice,
                        onSelectLanguage = { languageChoice = it },
                    )
                }
            }
        }
    }
}

@Composable
private fun HuayuAgentShell(
    app: HuayuAgentApplication,
    hostActivity: Activity,
    darkTheme: Boolean,
    onToggleTheme: () -> Unit,
    languageChoice: AppLanguageChoice,
    onSelectLanguage: (AppLanguageChoice) -> Unit,
) {
    val context = LocalContext.current
    var onboardingDismissed by remember {
        mutableStateOf(HyRuntimePreferences.isOnboardingDismissed(context))
    }
    var hyRuntimeInstalled by remember {
        mutableStateOf(HyRuntimePreferences.isHyRuntimeInstalled(context))
    }
    var mirrorSource by remember {
        mutableStateOf(HyRuntimePreferences.getPreferredMirror(context))
    }
    var customMirrorUrl by remember {
        mutableStateOf(HyRuntimePreferences.getCustomMirrorUrl(context))
    }
    var showHyRuntimeSheet by remember { mutableStateOf(false) }

    LaunchedEffect(app.hyRuntimeInstaller) {
        val persistedInstalled = withContext(Dispatchers.IO) {
            readPersistedHyRuntimeMetadata(app.hyRuntimeInstaller) != null
        }
        hyRuntimeInstalled = persistedInstalled
        HyRuntimePreferences.setHyRuntimeInstalled(context, persistedInstalled)
    }

    var destination by remember { mutableStateOf(AppDestination.Chat) }
    var activeProjectId by remember { mutableStateOf<String?>("proj_huayu") }
    var showingBrowser by remember { mutableStateOf(false) }

    if (!onboardingDismissed) {
        OnboardingScreen(
            hyRuntimeInstaller = app.hyRuntimeInstaller,
            mirrorSource = mirrorSource,
            onMirrorSourceChange = { mirrorSource = it },
            customMirrorUrl = customMirrorUrl,
            onCustomMirrorUrlChange = { customMirrorUrl = it },
            hyRuntimeInstalled = hyRuntimeInstalled,
            onInstalledChanged = { hyRuntimeInstalled = it },
            onCompleteOrSkip = { onboardingDismissed = true },
            modifier = Modifier.fillMaxSize(),
        )
        return
    }

    if (showHyRuntimeSheet) {
        HyRuntimeInstallSheet(
            installer = app.hyRuntimeInstaller,
            mirrorSource = mirrorSource,
            onMirrorSourceChange = { mirrorSource = it },
            customMirrorUrl = customMirrorUrl,
            onCustomMirrorUrlChange = { customMirrorUrl = it },
            initiallyInstalled = hyRuntimeInstalled,
            onInstalledChanged = { hyRuntimeInstalled = it },
            onDismissRequest = { showHyRuntimeSheet = false },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DawnPalette.current().surfaceLayer1)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        // Unified DawnUI WorkBuddy top bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            DawnTopBarBrandMark(
                title = stringResource(R.string.app_name),
                leadingBadge = {
                    DawnIconBadge(
                        icon = Icons.Outlined.AutoAwesome,
                        cornerRadius = DawnCorners.control,
                    )
                },
            )
            if (showingBrowser) {
                DawnGhostButton(
                    text = stringResource(R.string.app_browser_close),
                    onClick = { showingBrowser = false },
                )
            } else {
                DawnTopBarActionPill {
                    DawnTopBarIconSlot(
                        icon = if (darkTheme) Icons.Outlined.LightMode else Icons.Outlined.DarkMode,
                        contentDescription = stringResource(R.string.app_action_theme),
                        onClick = onToggleTheme,
                    )
                    DawnTopBarActionDivider()
                    DawnTopBarIconSlot(
                        icon = Icons.Outlined.Settings,
                        contentDescription = stringResource(R.string.app_nav_settings),
                        tint = if (destination == AppDestination.Settings) {
                            DawnPalette.accent()
                        } else {
                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.84f)
                        },
                        onClick = { destination = AppDestination.Settings },
                    )
                }
            }
        }

        HorizontalDivider(thickness = 0.5.dp, color = DawnPalette.hairline())

        // Main content slot
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (showingBrowser) {
                HyBrowserPanel(
                    engine = app.browserEngine,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                when (destination) {
                    AppDestination.Chat -> ChatWorkbenchScreen(
                        rpcClient = app.rpcClient,
                        modifier = Modifier.fillMaxSize(),
                    )

                    AppDestination.Projects -> Column(modifier = Modifier.fillMaxSize()) {
                        if (!hyRuntimeInstalled) {
                            HyRuntimeInstallBanner(
                                onOpenSheet = { showHyRuntimeSheet = true },
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                            )
                        }
                        ItemsWorkspaceScreen(
                            rpcClient = app.rpcClient,
                            activeProjectId = activeProjectId,
                            onSelectProject = { activeProjectId = it },
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                        )
                    }

                    AppDestination.Workers -> WorkersScreen(
                        rpcClient = app.rpcClient,
                        modifier = Modifier.fillMaxSize(),
                    )

                    AppDestination.Automations -> AutomationsScreen(
                        rpcClient = app.rpcClient,
                        modifier = Modifier.fillMaxSize(),
                    )

                    AppDestination.Artifacts -> ArtifactsScreen(
                        rpcClient = app.rpcClient,
                        modifier = Modifier.fillMaxSize(),
                    )

                    AppDestination.Settings -> SettingsScreen(
                        selectedLanguage = languageChoice,
                        onSelectLanguage = onSelectLanguage,
                        hyzukuEngine = app.hyzukuEngine,
                        vivoKeepAliveGuide = app.vivoKeepAliveGuide,
                        cliInstaller = app.cliInstaller,
                        onOpenBrowser = { showingBrowser = true },
                        mirrorSource = mirrorSource,
                        onMirrorSourceChange = { mirrorSource = it },
                        customMirrorUrl = customMirrorUrl,
                        onCustomMirrorUrlChange = { customMirrorUrl = it },
                        hyRuntimeInstalled = hyRuntimeInstalled,
                        onOpenHyRuntimeSheet = { showHyRuntimeSheet = true },
                        onReopenOnboarding = { onboardingDismissed = false },
                        hostActivity = hostActivity,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }

        if (!showingBrowser) {
            HorizontalDivider(thickness = 0.5.dp, color = DawnPalette.hairline())
            // Compact DawnUI bottom navigation bar
            Surface(
                color = DawnPalette.cardBg(),
                border = BorderStroke(0.dp, DawnPalette.hairline()),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AppDestination.entries.forEach { dest ->
                        val selected = dest == destination
                        val tint = if (selected) DawnPalette.accent() else MaterialTheme.colorScheme.onSurfaceVariant
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(DawnCorners.control))
                                .background(if (selected) DawnPalette.accentSoft() else DawnPalette.cardBg())
                                .clickable(role = Role.Tab) { destination = dest }
                                .padding(vertical = 6.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Icon(
                                imageVector = dest.icon,
                                contentDescription = null,
                                tint = tint,
                                modifier = Modifier.size(19.dp),
                            )
                            Text(
                                text = stringResource(dest.labelResId),
                                style = DawnTextStyles.fieldLabel,
                                color = tint,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun wrapLocaleContext(base: Context, choice: AppLanguageChoice): Context {
    val locale = when (choice) {
        AppLanguageChoice.System -> return base
        AppLanguageChoice.ZhCn -> Locale.SIMPLIFIED_CHINESE
        AppLanguageChoice.EnUs -> Locale.US
    }
    val config = Configuration(base.resources.configuration)
    config.setLocales(LocaleList(locale))
    return base.createConfigurationContext(config)
}
