package com.huayu.agent

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color as AndroidColor
import android.graphics.drawable.ColorDrawable
import android.os.Build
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
import androidx.compose.foundation.layout.add
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.LightMode
import com.huayu.agent.design.DawnRoundedIcons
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
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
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
import com.huayu.agent.feature.chat.ModelOption
import com.huayu.agent.platform.exec.CliAuthKind
import kotlinx.coroutines.CancellationException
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
        icon = DawnRoundedIcons.NavChat,
        selectedIcon = DawnRoundedIcons.NavChatFilled,
    ),
    Automations(
        key = "automations",
        labelResId = R.string.app_nav_automations,
        isPrimaryTab = true,
        icon = DawnRoundedIcons.NavClock,
        selectedIcon = DawnRoundedIcons.NavClockFilled,
    ),
    Artifacts(
        key = "artifacts",
        labelResId = R.string.app_nav_artifacts,
        isPrimaryTab = true,
        icon = DawnRoundedIcons.NavArtifacts,
        selectedIcon = DawnRoundedIcons.NavArtifactsFilled,
    ),
    Me(
        key = "me",
        labelResId = R.string.app_nav_settings,
        isPrimaryTab = true,
        icon = DawnRoundedIcons.NavPerson,
        selectedIcon = DawnRoundedIcons.NavPersonFilled,
    ),
    Projects(
        key = "projects",
        labelResId = R.string.app_nav_projects,
        isPrimaryTab = false,
        icon = DawnRoundedIcons.Folder,
    ),
    Workers(
        key = "workers",
        labelResId = R.string.app_nav_workers,
        isPrimaryTab = false,
        icon = Icons.Rounded.Hub,
    ),
}

private val PRIMARY_TABS: List<AppRoute> = listOf(
    AppRoute.Chat,
    AppRoute.Automations,
    AppRoute.Artifacts,
    AppRoute.Me,
)

// Matches DawnBottomNavBar Row height (DawnSurfaces.kt) excluding navigationBarsPadding.
private val BOTTOM_NAV_CONTENT_HEIGHT = 58.dp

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
            CompositionLocalProvider(
                LocalCliAccounts provides app.cliAccounts,
                LocalContext provides localizedContext,
                LocalConfiguration provides localizedContext.resources.configuration,
            ) {
                DawnTheme(darkTheme = darkTheme) {
                    val windowBgArgb = DawnPalette.bgCanvas().toArgb()
                    if (!view.isInEditMode) {
                        DisposableEffect(darkTheme, windowBgArgb) {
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
                                WindowCompat.setDecorFitsSystemWindows(window, false)
                                window.setBackgroundDrawable(ColorDrawable(windowBgArgb))
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                    window.isStatusBarContrastEnforced = false
                                    window.isNavigationBarContrastEnforced = false
                                }
                                val controller = WindowCompat.getInsetsController(window, window.decorView)
                                controller.isAppearanceLightStatusBars = !darkTheme
                                controller.isAppearanceLightNavigationBars = !darkTheme
                            }
                            applySystemBars()
                            window.decorView.post { applySystemBars() }
                            onDispose {}
                        }
                    }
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
    var automationCreateNonce by remember { mutableIntStateOf(0) }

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
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = stringResource(R.string.app_browser_close),
                        tint = DawnPalette.textPrimary(),
                        modifier = Modifier.size(19.dp),
                    )
                }
            }
        }
        return
    }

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
                    title = stringResource(R.string.app_name),
                    projectLabel = activeProjectLabel,
                    onProjectClick = { navigateTo(AppRoute.Projects) },
                    onMenuClick = { scope.launch { drawerState.open() } },
                    menuContentDescription = stringResource(R.string.app_action_open_drawer),
                    trailingActions = {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .clickable(role = Role.Button, onClick = ::startNewChat),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = DawnRoundedIcons.Plus,
                                contentDescription = stringResource(R.string.app_action_new_chat),
                                tint = DawnPalette.textPrimary(),
                                modifier = Modifier.size(21.dp),
                            )
                        }
                    },
                )

                AppRoute.Automations -> DawnPageTopBar(
                    title = stringResource(currentRoute.labelResId),
                    centered = true,
                    floatingControls = true,
                    useStaggeredMenuGlyph = true,
                    navigationContentDescription = stringResource(R.string.app_action_open_drawer),
                    onNavigationClick = { scope.launch { drawerState.open() } },
                    trailingAction = {
                        FloatingCircleActionButton(
                            icon = DawnRoundedIcons.Plus,
                            contentDescription = stringResource(R.string.app_nav_automations),
                            darkTheme = darkTheme,
                            onClick = { automationCreateNonce++ },
                        )
                    },
                )

                AppRoute.Artifacts,
                AppRoute.Me,
                -> DawnPageTopBar(
                    title = stringResource(currentRoute.labelResId),
                    centered = true,
                    floatingControls = true,
                    useStaggeredMenuGlyph = true,
                    navigationContentDescription = stringResource(R.string.app_action_open_drawer),
                    onNavigationClick = { scope.launch { drawerState.open() } },
                )

                AppRoute.Projects -> DawnPageTopBar(
                    title = stringResource(R.string.app_nav_projects),
                    centered = true,
                    floatingControls = true,
                    navigationIcon = Icons.AutoMirrored.Rounded.ArrowBack,
                    navigationContentDescription = stringResource(R.string.app_action_back),
                    onNavigationClick = { currentRoute = lastPrimaryTab },
                    trailingAction = {
                        FloatingCircleActionButton(
                            icon = Icons.Rounded.CloudDownload,
                            contentDescription = stringResource(R.string.app_settings_row_runtime),
                            darkTheme = darkTheme,
                            onClick = { showHyRuntimeSheet = true },
                        )
                    },
                )

                AppRoute.Workers -> DawnPageTopBar(
                    title = stringResource(R.string.app_nav_workers),
                    centered = true,
                    floatingControls = true,
                    navigationIcon = Icons.AutoMirrored.Rounded.ArrowBack,
                    navigationContentDescription = stringResource(R.string.app_action_back),
                    onNavigationClick = { currentRoute = lastPrimaryTab },
                )
            }

            val navBarsInsets = WindowInsets.navigationBars
            val bottomReservedInsets = remember(currentRoute.isPrimaryTab, navBarsInsets) {
                if (currentRoute.isPrimaryTab) {
                    WindowInsets(bottom = BOTTOM_NAV_CONTENT_HEIGHT).add(navBarsInsets)
                } else {
                    navBarsInsets
                }
            }

            // Bottom bar stays mounted underneath; content reserves only constant safe area
            // and leaves WindowInsets.ime untouched so children can track IME on GPU layers.
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                if (currentRoute.isPrimaryTab) {
                    DawnBottomNavBar(
                        items = navItems,
                        selectedKey = currentRoute.key,
                        onSelect = { key ->
                            PRIMARY_TABS.firstOrNull { it.key == key }?.let(::navigateTo)
                        },
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(bottomReservedInsets),
                ) {
                    when (currentRoute) {
                        AppRoute.Chat -> key(chatSessionNonce) {
                            val revision by app.cliAccounts.changes.collectAsState()
                            var ready by remember { mutableStateOf(false) }
                            LaunchedEffect(revision) {
                                ready = try {
                                    withContext(Dispatchers.IO) {
                                        app.cliAccounts.list("gemini").any { account ->
                                            account.active && (account.authKind == CliAuthKind.ApiKey ||
                                                app.cliAccounts.hasOAuthCredentials(account))
                                        }
                                    }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    android.widget.Toast.makeText(context, R.string.app_cli_account_error,
                                        android.widget.Toast.LENGTH_LONG).show()
                                    false
                                }
                            }
                            var agyReady by remember { mutableStateOf(false) }
                            LaunchedEffect(app.linuxBridge) {
                                agyReady = try {
                                    withContext(Dispatchers.IO) {
                                        app.linuxBridge.endpoint() != null && app.linuxBridge.health().let {
                                            it.ok && "agy" in it.installed
                                        }
                                    }
                                } catch (_: java.io.IOException) {
                                    false // Offline endpoints are not selectable.
                                }
                            }
                            val channel = "CLI"
                            ChatWorkbenchScreen(
                                rpcClient = app.rpcClient,
                                cliChannel = channel,
                                cliModels = buildList {
                                    if (ready) {
                                        add(ModelOption(channel, "gemini-cli-auto", stringResource(R.string.app_gemini_auto)))
                                        add(ModelOption(channel, "gemini-2.5-pro", stringResource(R.string.app_gemini_pro)))
                                        add(ModelOption(channel, "gemini-2.5-flash", stringResource(R.string.app_gemini_flash)))
                                    }
                                    if (agyReady) add(ModelOption(channel, "agy-auto", stringResource(R.string.app_agy_auto)))
                                },
                                sendCliPrompt = send@{ model, text ->
                                    if (model == "agy-auto") {
                                        return@send try {
                                            val result = withContext(Dispatchers.IO) { app.linuxBridge.runPrompt("agy", text) }
                                            when {
                                                !result.ok -> context.getString(R.string.app_agy_failed, result.exitCode) +
                                                    "\n" + result.stderr.trim().take(280)
                                                result.stdout.isBlank() -> context.getString(R.string.app_agy_empty)
                                                else -> result.stdout.trim()
                                            }
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (_: Exception) {
                                            context.getString(R.string.app_linux_bridge_error)
                                        }
                                    }
                                    try {
                                        val result = app.cliSessions.runPrompt(
                                            cliId = "gemini", prompt = text, timeoutMs = 120_000L,
                                            model = model.takeUnless { it == "gemini-cli-auto" },
                                        )
                                        val reply = when {
                                            result.exitCode == 124 -> context.getString(R.string.app_gemini_timeout)
                                            result.exitCode != 0 -> {
                                                val base = context.getString(R.string.app_gemini_failed, result.exitCode)
                                                val detail = result.stderr.trim().take(280)
                                                if (detail.isBlank()) base else "$base\n$detail"
                                            }
                                            result.stdout.isBlank() -> context.getString(R.string.app_gemini_empty)
                                            else -> result.stdout.trim()
                                        }
                                        if (result.rotatedFromAccountId == null) reply
                                        else reply + "\n\n" + context.getString(R.string.app_gemini_rotated)
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        context.getString(R.string.app_gemini_unavailable)
                                    }
                                },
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
                            createRequestNonce = automationCreateNonce,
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
            }
        }
    }
}

@Composable
private fun FloatingCircleActionButton(
    icon: ImageVector,
    contentDescription: String,
    darkTheme: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = CircleShape,
        color = DawnPalette.floatingPillBg(),
        border = if (darkTheme) androidx.compose.foundation.BorderStroke(0.5.dp, Color.White.copy(alpha = 0.06f)) else null,
        tonalElevation = 0.dp,
        modifier = Modifier
            .size(40.dp)
            .shadow(
                elevation = if (darkTheme) 0.dp else 6.dp,
                shape = CircleShape,
                ambientColor = Color.Black.copy(alpha = 0.055f),
                spotColor = Color.Black.copy(alpha = 0.07f),
            )
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = DawnPalette.textPrimary(),
                modifier = Modifier.size(20.dp),
            )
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
    val drawerWidth = (LocalConfiguration.current.screenWidthDp * 0.82f).dp
    val pillShape = RoundedCornerShape(DawnCorners.pill)

    ModalDrawerSheet(
        drawerContainerColor = DawnPalette.bgCanvas(),
        drawerTonalElevation = 0.dp,
        modifier = Modifier
            .width(drawerWidth)
            .fillMaxHeight(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 18.dp, vertical = 14.dp),
        ) {
            // Bare top project switcher (`项目 ⌄`)
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(DawnCorners.chip))
                    .clickable(role = Role.Button, onClick = onOpenProjects)
                    .padding(horizontal = 2.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = activeProjectLabel,
                    style = DawnTextStyles.pageTitle.copy(fontWeight = FontWeight.SemiBold),
                    color = DawnPalette.textPrimary(),
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    imageVector = DawnRoundedIcons.ChevronDown,
                    contentDescription = null,
                    tint = DawnPalette.textSecondary(),
                    modifier = Modifier.size(18.dp),
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Full-width white floating pill `新建对话`
            Surface(
                shape = pillShape,
                color = DawnPalette.bgSurface(),
                border = if (darkTheme) androidx.compose.foundation.BorderStroke(0.5.dp, Color.White.copy(alpha = 0.06f)) else null,
                tonalElevation = 0.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .shadow(
                        elevation = if (darkTheme) 0.dp else 4.dp,
                        shape = pillShape,
                        ambientColor = Color.Black.copy(alpha = 0.04f),
                        spotColor = Color.Black.copy(alpha = 0.05f),
                    )
                    .clip(pillShape)
                    .clickable(role = Role.Button, onClick = onNewChat),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = DawnRoundedIcons.Plus,
                        contentDescription = null,
                        tint = DawnPalette.textPrimary(),
                        modifier = Modifier.size(19.dp),
                    )
                    Text(
                        text = stringResource(R.string.app_drawer_new_chat),
                        style = DawnTextStyles.rowTitle.copy(fontWeight = FontWeight.Medium),
                        color = DawnPalette.textPrimary(),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Bare navigation entry for subagents (no icon box, no divider)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(DawnCorners.control))
                    .clickable(role = Role.Button, onClick = onOpenWorkers)
                    .padding(horizontal = 4.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Hub,
                    contentDescription = null,
                    tint = DawnPalette.textPrimary().copy(alpha = 0.85f),
                    modifier = Modifier.size(19.dp),
                )
                Text(
                    text = stringResource(R.string.app_drawer_agents),
                    style = DawnTextStyles.rowTitle,
                    color = DawnPalette.textPrimary(),
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Spacer(modifier = Modifier.height(18.dp))

            // Bare `最近 ⌄` + plain text history rows (zero icons, zero cards, zero dividers)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier.padding(horizontal = 4.dp),
                ) {
                    Text(
                        text = stringResource(R.string.app_drawer_history_today),
                        style = DawnTextStyles.sectionHeader,
                        color = DawnPalette.textSecondary(),
                        maxLines = 1,
                        softWrap = false,
                    )
                    Icon(
                        imageVector = DawnRoundedIcons.ChevronDown,
                        contentDescription = null,
                        tint = DawnPalette.textMuted(),
                        modifier = Modifier.size(16.dp),
                    )
                }
                Text(
                    text = stringResource(R.string.app_drawer_history_empty),
                    style = DawnTextStyles.body,
                    color = DawnPalette.textMuted(),
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                )
            }

            // Clean dividerless footer
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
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
                        .clickable(role = Role.Button, onClick = onToggleTheme),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (darkTheme) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
                        contentDescription = stringResource(R.string.app_action_theme),
                        tint = DawnPalette.textPrimary(),
                        modifier = Modifier.size(19.dp),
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
