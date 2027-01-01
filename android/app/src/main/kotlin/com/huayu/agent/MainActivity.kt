package com.huayu.agent

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color as AndroidColor
import android.os.Bundle
import android.os.LocaleList
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.AddComment
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material.icons.outlined.PersonOutline
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.huayu.agent.design.DawnBottomNavBar
import com.huayu.agent.design.DawnCorners
import com.huayu.agent.design.DawnFloatingTopBar
import com.huayu.agent.design.DawnGroupDivider
import com.huayu.agent.design.DawnIconBadge
import com.huayu.agent.design.DawnListRow
import com.huayu.agent.design.DawnNavItem
import com.huayu.agent.design.DawnPageTopBar
import com.huayu.agent.design.DawnPalette
import com.huayu.agent.design.DawnProjectPill
import com.huayu.agent.design.DawnTextStyles
import com.huayu.agent.design.DawnTheme
import com.huayu.agent.design.DawnTopBarActionDivider
import com.huayu.agent.design.DawnTopBarIconSlot
import com.huayu.agent.feature.artifacts.ArtifactsScreen
import com.huayu.agent.feature.automations.AutomationsScreen
import com.huayu.agent.feature.chat.ChatWorkbenchScreen
import com.huayu.agent.feature.items.ItemsWorkspaceScreen
import com.huayu.agent.feature.workers.WorkersScreen
import com.huayu.agent.platform.browser.HyBrowserPanel
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class AppRoute(
    val key: String,
    val labelResId: Int,
    val isPrimaryTab: Boolean,
    val icon: ImageVector,
    val selectedIcon: ImageVector = icon,
) {
    Chat(
        key = "chat",
        labelResId = R.string.app_nav_chat,
        isPrimaryTab = true,
        icon = Icons.Outlined.ChatBubbleOutline,
        selectedIcon = Icons.Rounded.ChatBubble,
    ),
    Automations(
        key = "automations",
        labelResId = R.string.app_nav_automations,
        isPrimaryTab = true,
        icon = Icons.Outlined.Schedule,
        selectedIcon = Icons.Rounded.Schedule,
    ),
    Artifacts(
        key = "artifacts",
        labelResId = R.string.app_nav_artifacts,
        isPrimaryTab = true,
        icon = Icons.Outlined.Inventory2,
        selectedIcon = Icons.Rounded.Inventory2,
    ),
    Me(
        key = "me",
        labelResId = R.string.app_nav_settings,
        isPrimaryTab = true,
        icon = Icons.Outlined.PersonOutline,
        selectedIcon = Icons.Rounded.Person,
    ),
    Projects(
        key = "projects",
        labelResId = R.string.app_nav_projects,
        isPrimaryTab = false,
        icon = Icons.Outlined.FolderOpen,
    ),
    Workers(
        key = "workers",
        labelResId = R.string.app_nav_workers,
        isPrimaryTab = false,
        icon = Icons.Outlined.Hub,
    ),
}

private val PRIMARY_TABS: List<AppRoute> = listOf(
    AppRoute.Chat,
    AppRoute.Automations,
    AppRoute.Artifacts,
    AppRoute.Me,
)

/**
 * Single-Activity Compose shell for HuayuAgent aligned with DawnUI mobile patterns.
 * Places the Projects pill directly next to the menu button in the top-left corner of Chat.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val app = application as HuayuAgentApplication
        setContent {
            val systemDark = isSystemInDarkTheme()
            var darkTheme by remember { mutableStateOf(systemDark) }
            var languageChoice by remember { mutableStateOf(AppLanguageChoice.System) }
            val localizedContext = remember(languageChoice, this) {
                wrapLocaleContext(this, languageChoice)
            }

            val view = LocalView.current
            if (!view.isInEditMode) {
                DisposableEffect(darkTheme) {
                    val transparent = AndroidColor.TRANSPARENT
                    enableEdgeToEdge(
                        statusBarStyle = if (darkTheme) {
                            SystemBarStyle.dark(transparent)
                        } else {
                            SystemBarStyle.light(transparent, transparent)
                        },
                        navigationBarStyle = if (darkTheme) {
                            SystemBarStyle.dark(transparent)
                        } else {
                            SystemBarStyle.light(transparent, transparent)
                        },
                    )
                    val applySystemBars = {
                        val controller = WindowCompat.getInsetsController(window, view)
                        controller.isAppearanceLightStatusBars = !darkTheme
                        controller.isAppearanceLightNavigationBars = !darkTheme
                    }
                    applySystemBars()
                    window.decorView.post { applySystemBars() }
                    onDispose {}
                }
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
    val scope = rememberCoroutineScope()
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)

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

    var currentRoute by remember { mutableStateOf(AppRoute.Chat) }
    var lastPrimaryTab by remember { mutableStateOf(AppRoute.Chat) }
    var activeProjectId by remember { mutableStateOf<String?>("proj_huayu") }
    var showingBrowser by remember { mutableStateOf(false) }
    var chatSessionNonce by remember { mutableIntStateOf(0) }

    fun navigateTo(route: AppRoute) {
        if (route.isPrimaryTab) {
            lastPrimaryTab = route
        }
        currentRoute = route
    }

    fun startNewChat() {
        chatSessionNonce++
        showingBrowser = false
        navigateTo(AppRoute.Chat)
    }

    BackHandler(enabled = drawerState.isOpen) {
        scope.launch { drawerState.close() }
    }
    BackHandler(enabled = showingBrowser && !drawerState.isOpen) {
        showingBrowser = false
    }
    BackHandler(enabled = !showingBrowser && !drawerState.isOpen && !currentRoute.isPrimaryTab) {
        currentRoute = lastPrimaryTab
    }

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

    val defaultProjectLabel = stringResource(R.string.app_nav_projects)
    val activeProjectLabel = remember(activeProjectId, defaultProjectLabel) {
        resolveProjectPillLabel(activeProjectId, defaultProjectLabel)
    }

    if (showingBrowser) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(DawnPalette.bgCanvas())
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
        ) {
            HyBrowserPanel(
                engine = app.browserEngine,
                modifier = Modifier.fillMaxSize(),
            )
            Surface(
                shape = CircleShape,
                color = DawnPalette.floatingPillBg(),
                tonalElevation = 0.dp,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(horizontal = 12.dp, vertical = 10.dp)
                    .size(36.dp)
                    .shadow(
                        elevation = if (darkTheme) 0.dp else 4.dp,
                        shape = CircleShape,
                        ambientColor = Color.Black.copy(alpha = 0.08f),
                        spotColor = Color.Black.copy(alpha = 0.12f),
                    )
                    .clip(CircleShape)
                    .clickable(role = Role.Button) { showingBrowser = false },
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                        contentDescription = stringResource(R.string.app_browser_close),
                        tint = DawnPalette.textPrimary(),
                        modifier = Modifier.size(19.dp),
                    )
                }
            }
        }
        return
    }

    val imeOpen = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val showBottomBar = currentRoute.isPrimaryTab && !imeOpen
    val navItems = PRIMARY_TABS.map { tab ->
        DawnNavItem(
            key = tab.key,
            label = stringResource(tab.labelResId),
            icon = tab.icon,
            selectedIcon = tab.selectedIcon,
        )
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = currentRoute.isPrimaryTab,
        drawerContent = {
            AppDrawerContent(
                activeProjectLabel = activeProjectLabel,
                darkTheme = darkTheme,
                onNewChat = {
                    scope.launch { drawerState.close() }
                    startNewChat()
                },
                onOpenProjects = {
                    scope.launch { drawerState.close() }
                    navigateTo(AppRoute.Projects)
                },
                onOpenWorkers = {
                    scope.launch { drawerState.close() }
                    navigateTo(AppRoute.Workers)
                },
                onToggleTheme = onToggleTheme,
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(DawnPalette.bgCanvas())
                .statusBarsPadding(),
        ) {
            // Single unified top bar per route — zero duplicate headers
            when (currentRoute) {
                AppRoute.Chat -> DawnFloatingTopBar(
                    title = stringResource(R.string.app_nav_chat),
                    onMenuClick = { scope.launch { drawerState.open() } },
                    menuContentDescription = stringResource(R.string.app_action_open_drawer),
                    leadingContent = {
                        DawnProjectPill(
                            label = activeProjectLabel,
                            onClick = { navigateTo(AppRoute.Projects) },
                            compact = false,
                        )
                    },
                    trailingActions = {
                        DawnTopBarIconSlot(
                            icon = Icons.Outlined.AddComment,
                            contentDescription = stringResource(R.string.app_action_new_chat),
                            tint = DawnPalette.textPrimary(),
                            onClick = ::startNewChat,
                        )
                        DawnTopBarActionDivider()
                        DawnTopBarIconSlot(
                            icon = Icons.Outlined.FolderOpen,
                            contentDescription = stringResource(R.string.app_action_all_artifacts),
                            tint = DawnPalette.textPrimary(),
                            onClick = { navigateTo(AppRoute.Artifacts) },
                        )
                    },
                )

                AppRoute.Automations,
                AppRoute.Artifacts,
                AppRoute.Me,
                -> DawnPageTopBar(
                    title = stringResource(currentRoute.labelResId),
                    navigationIcon = Icons.Outlined.Menu,
                    navigationContentDescription = stringResource(R.string.app_action_open_drawer),
                    onNavigationClick = { scope.launch { drawerState.open() } },
                )

                AppRoute.Projects -> DawnPageTopBar(
                    title = stringResource(R.string.app_nav_projects),
                    navigationIcon = Icons.AutoMirrored.Outlined.ArrowBack,
                    navigationContentDescription = stringResource(R.string.app_action_back),
                    onNavigationClick = { currentRoute = lastPrimaryTab },
                    trailingAction = {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .clickable(role = Role.Button) { showHyRuntimeSheet = true },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.CloudDownload,
                                contentDescription = stringResource(R.string.app_settings_row_runtime),
                                tint = DawnPalette.textSecondary(),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    },
                )

                AppRoute.Workers -> DawnPageTopBar(
                    title = stringResource(R.string.app_nav_workers),
                    navigationIcon = Icons.AutoMirrored.Outlined.ArrowBack,
                    navigationContentDescription = stringResource(R.string.app_action_back),
                    onNavigationClick = { currentRoute = lastPrimaryTab },
                )
            }

            // Main content slot
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .imePadding()
                    .then(if (!showBottomBar) Modifier.navigationBarsPadding() else Modifier),
            ) {
                when (currentRoute) {
                    AppRoute.Chat -> key(chatSessionNonce) {
                        ChatWorkbenchScreen(
                            rpcClient = app.rpcClient,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }

                    AppRoute.Projects -> ItemsWorkspaceScreen(
                        rpcClient = app.rpcClient,
                        activeProjectId = activeProjectId,
                        onSelectProject = { activeProjectId = it },
                        modifier = Modifier.fillMaxSize(),
                    )

                    AppRoute.Workers -> WorkersScreen(
                        rpcClient = app.rpcClient,
                        modifier = Modifier.fillMaxSize(),
                    )

                    AppRoute.Automations -> AutomationsScreen(
                        rpcClient = app.rpcClient,
                        modifier = Modifier.fillMaxSize(),
                    )

                    AppRoute.Artifacts -> ArtifactsScreen(
                        rpcClient = app.rpcClient,
                        modifier = Modifier.fillMaxSize(),
                    )

                    AppRoute.Me -> SettingsScreen(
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
                        darkTheme = darkTheme,
                        onToggleTheme = onToggleTheme,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }

            if (showBottomBar) {
                DawnBottomNavBar(
                    items = navItems,
                    selectedKey = currentRoute.key,
                    onSelect = { key ->
                        PRIMARY_TABS.firstOrNull { it.key == key }?.let(::navigateTo)
                    },
                )
            }
        }
    }
}

@Composable
private fun AppDrawerContent(
    activeProjectLabel: String,
    darkTheme: Boolean,
    onNewChat: () -> Unit,
    onOpenProjects: () -> Unit,
    onOpenWorkers: () -> Unit,
    onToggleTheme: () -> Unit,
) {
    ModalDrawerSheet(
        drawerContainerColor = DawnPalette.bgSurface(),
        drawerTonalElevation = 0.dp,
        modifier = Modifier
            .width(292.dp)
            .fillMaxHeight(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp)
                        .clip(RoundedCornerShape(DawnCorners.tile))
                        .background(DawnPalette.bgSurfaceSubtle())
                        .clickable(role = Role.Button, onClick = onNewChat)
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.AddComment,
                        contentDescription = null,
                        tint = DawnPalette.textPrimary(),
                        modifier = Modifier.size(19.dp),
                    )
                    Text(
                        text = stringResource(R.string.app_drawer_new_chat),
                        style = DawnTextStyles.rowTitle.copy(fontWeight = FontWeight.SemiBold),
                        color = DawnPalette.textPrimary(),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Spacer(modifier = Modifier.height(6.dp))

                val drawerProjectsTitle = stringResource(R.string.app_drawer_projects)
                val drawerProjectsSubtitle = if (activeProjectLabel == drawerProjectsTitle) {
                    stringResource(R.string.app_drawer_projects_subtitle_default)
                } else {
                    activeProjectLabel
                }

                DawnListRow(
                    title = drawerProjectsTitle,
                    subtitle = drawerProjectsSubtitle,
                    leading = {
                        Icon(
                            imageVector = Icons.Outlined.Folder,
                            contentDescription = null,
                            tint = DawnPalette.textSecondary(),
                            modifier = Modifier.size(20.dp),
                        )
                    },
                    showChevron = true,
                    onClick = onOpenProjects,
                )

                DawnListRow(
                    title = stringResource(R.string.app_drawer_agents),
                    leading = {
                        Icon(
                            imageVector = Icons.Outlined.Hub,
                            contentDescription = null,
                            tint = DawnPalette.textSecondary(),
                            modifier = Modifier.size(20.dp),
                        )
                    },
                    showChevron = true,
                    onClick = onOpenWorkers,
                )
            }

            DawnGroupDivider(startIndent = 16.dp)

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.app_drawer_history_today),
                    style = DawnTextStyles.sectionHeader,
                    color = DawnPalette.textMuted(),
                    maxLines = 1,
                    softWrap = false,
                )
                Text(
                    text = stringResource(R.string.app_drawer_history_empty),
                    style = DawnTextStyles.captionText,
                    color = DawnPalette.textSecondary(),
                )
            }

            DawnGroupDivider(startIndent = 0.dp)

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                DawnIconBadge(
                    icon = Icons.Outlined.AutoAwesome,
                    tint = DawnPalette.textSecondary(),
                    containerColor = DawnPalette.bgSurfaceSubtle(),
                    cornerRadius = DawnCorners.chip,
                )
                Text(
                    text = stringResource(R.string.app_name),
                    style = DawnTextStyles.rowTitle.copy(fontWeight = FontWeight.SemiBold),
                    color = DawnPalette.textPrimary(),
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(DawnPalette.bgSurfaceSubtle())
                        .clickable(role = Role.Button, onClick = onToggleTheme),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (darkTheme) Icons.Outlined.LightMode else Icons.Outlined.DarkMode,
                        contentDescription = stringResource(R.string.app_action_theme),
                        tint = DawnPalette.textPrimary(),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

private fun resolveProjectPillLabel(projectId: String?, defaultLabel: String): String {
    val clean = projectId?.trim().orEmpty()
    return if (clean.isEmpty() || clean == "proj_huayu") {
        defaultLabel
    } else {
        clean.removePrefix("proj_").ifBlank { defaultLabel }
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
