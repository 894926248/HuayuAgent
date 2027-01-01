package com.huayu.agent.feature.items

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Architecture
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.CheckBox
import androidx.compose.material.icons.outlined.CheckBoxOutlineBlank
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.FactCheck
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.HelpOutline
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.TaskAlt
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.huayu.agent.bridge.contracts.CoreRpcClient
import com.huayu.agent.design.DawnActionButton
import com.huayu.agent.design.DawnBadgeTone
import com.huayu.agent.design.DawnButtonState
import com.huayu.agent.design.DawnCorners
import com.huayu.agent.design.DawnEmptyState
import com.huayu.agent.design.DawnGhostButton
import com.huayu.agent.design.DawnGroupDivider
import com.huayu.agent.design.DawnInlineErrorBanner
import com.huayu.agent.design.DawnListRow
import com.huayu.agent.design.DawnPalette
import com.huayu.agent.design.DawnScrollableChipRow
import com.huayu.agent.design.DawnSectionGroup
import com.huayu.agent.design.DawnSpacing
import com.huayu.agent.design.DawnStatusBadge
import com.huayu.agent.design.DawnTextField
import com.huayu.agent.design.DawnTextStyles
import com.huayu.agent.design.DawnUnderlineTabs
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.launch

/**
 * Local Projects workspace screen hosting Projects, Collaboration Templates (2-column grid),
 * Task Checklists, and Pending Decisions. Uses borderless DawnUI surface layering and keeps
 * resource IDs in state so runtime locale switches refresh every label cleanly.
 */
@Composable
fun ItemsWorkspaceScreen(
    rpcClient: CoreRpcClient? = null,
    activeProjectId: String? = null,
    onSelectProject: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val gateway = remember(rpcClient) { ItemsRpcGateway(rpcClient) }
    val scope = rememberCoroutineScope()
    val configuration = LocalConfiguration.current
    val activeLocale = configuration.locales.get(0) ?: Locale.getDefault()
    val isZhLocale = activeLocale.language.startsWith("zh", ignoreCase = true)

    var selectedTab by remember { mutableStateOf(ItemsTab.Projects) }
    var selectedTemplateCategory by remember { mutableStateOf(TemplateCategory.All) }

    var projects by remember {
        mutableStateOf(
            listOf(
                LocalProjectRecord(
                    id = "proj_huayu",
                    name = "",
                    workspacePath = "/storage/emulated/0/Projects/HuayuAgent",
                    rulesSummary = "",
                    nameResId = R.string.items_sample_project_name,
                    rulesResId = R.string.items_rules_bound,
                ),
            ),
        )
    }
    var currentProjectId by remember(activeProjectId) { mutableStateOf(activeProjectId ?: "proj_huayu") }
    var showCreateProjectDialog by remember { mutableStateOf(false) }
    var detailProject by remember { mutableStateOf<LocalProjectRecord?>(null) }

    var templateSlots by remember {
        mutableStateOf(
            listOf(
                BotTemplateSlot(
                    slotId = "planner",
                    roleLabel = "",
                    modelId = "gpt-4.1",
                    contextWindow = null,
                    maxOutput = null,
                    refPrice = null,
                    category = TemplateCategory.Planning,
                    nameResId = R.string.items_template_role_planner_name,
                    descResId = R.string.items_template_role_planner_desc,
                ),
                BotTemplateSlot(
                    slotId = "coder",
                    roleLabel = "",
                    modelId = "claude-sonnet-4",
                    contextWindow = null,
                    maxOutput = null,
                    refPrice = null,
                    category = TemplateCategory.Coding,
                    nameResId = R.string.items_template_role_coder_name,
                    descResId = R.string.items_template_role_coder_desc,
                ),
                BotTemplateSlot(
                    slotId = "reviewer",
                    roleLabel = "",
                    modelId = "gemini-2.5-pro",
                    contextWindow = null,
                    maxOutput = null,
                    refPrice = null,
                    category = TemplateCategory.Quality,
                    nameResId = R.string.items_template_role_reviewer_name,
                    descResId = R.string.items_template_role_reviewer_desc,
                ),
                BotTemplateSlot(
                    slotId = "tester",
                    roleLabel = "",
                    modelId = "claude-sonnet-4",
                    contextWindow = null,
                    maxOutput = null,
                    refPrice = null,
                    category = TemplateCategory.Quality,
                    nameResId = R.string.items_template_role_tester_name,
                    descResId = R.string.items_template_role_tester_desc,
                ),
            ),
        )
    }
    var showAutoFillNotice by remember { mutableStateOf(false) }
    var editingSlotId by remember { mutableStateOf<String?>(null) }

    var tasks by remember {
        mutableStateOf(
            listOf(
                ItemTaskCardModel(
                    id = "item_w3c",
                    title = "",
                    state = ItemTaskState.Running,
                    titleResId = R.string.items_sample_project_name,
                    todos = listOf(
                        BilingualTodoItem(
                            id = "todo_1",
                            zhText = "",
                            enText = "",
                            done = true,
                            zhResId = R.string.items_sample_todo_1_zh,
                            enResId = R.string.items_sample_todo_1_en,
                        ),
                        BilingualTodoItem(
                            id = "todo_2",
                            zhText = "",
                            enText = "",
                            done = false,
                            zhResId = R.string.items_sample_todo_2_zh,
                            enResId = R.string.items_sample_todo_2_en,
                        ),
                    ),
                ),
            ),
        )
    }
    val newTodoDrafts = remember { mutableStateMapOf<String, String>() }
    var showBilingualTodos by remember { mutableStateOf(false) }

    var decisions by remember {
        mutableStateOf(
            listOf(
                DecisionCardModel(
                    id = "dec_backend",
                    title = "",
                    titleResId = R.string.items_sample_decision_title,
                    questions = listOf(
                        DecisionQuestion(
                            id = "q_tier",
                            prompt = "",
                            promptResId = R.string.items_sample_decision_q1,
                            multiSelect = false,
                            options = listOf(
                                DecisionOption("opt_shell", "", recommended = true, labelResId = R.string.items_sample_decision_opt_shell),
                                DecisionOption("opt_wasm", "", labelResId = R.string.items_sample_decision_opt_wasm),
                                DecisionOption("opt_vm", "", labelResId = R.string.items_sample_decision_opt_vm),
                            ),
                        ),
                        DecisionQuestion(
                            id = "q_caps",
                            prompt = "",
                            promptResId = R.string.items_sample_decision_q2,
                            multiSelect = true,
                            options = listOf(
                                DecisionOption("cap_git", "", recommended = true, labelResId = R.string.items_sample_decision_cap_git),
                                DecisionOption("cap_build", "", recommended = true, labelResId = R.string.items_sample_decision_cap_build),
                                DecisionOption("cap_net", "", labelResId = R.string.items_sample_decision_cap_net),
                            ),
                        ),
                    ),
                ),
            ),
        )
    }

    val pendingDecisions = decisions.filterNot { it.answered }
    val tabProjects = stringResource(R.string.items_tab_projects)
    val tabTemplates = stringResource(R.string.items_tab_templates)
    val tabTasks = stringResource(R.string.items_tab_tasks)
    val tabDecisions = if (pendingDecisions.isNotEmpty()) {
        stringResource(R.string.items_tab_decisions_count, pendingDecisions.size)
    } else {
        stringResource(R.string.items_tab_decisions)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(DawnPalette.bgCanvas()),
    ) {
        DawnUnderlineTabs(
            tabs = ItemsTab.entries,
            selected = selectedTab,
            labelOf = { tab ->
                when (tab) {
                    ItemsTab.Projects -> tabProjects
                    ItemsTab.Templates -> tabTemplates
                    ItemsTab.Tasks -> tabTasks
                    ItemsTab.Decisions -> tabDecisions
                }
            },
            onSelect = { selectedTab = it },
            modifier = Modifier.padding(top = DawnSpacing.xs),
        )
        HorizontalDivider(
            thickness = 0.5.dp,
            color = DawnPalette.subtleDivider(),
        )

        when (selectedTab) {
            ItemsTab.Projects -> ProjectsTabContent(
                projects = projects,
                currentProjectId = currentProjectId,
                onCreateClick = { showCreateProjectDialog = true },
                onProjectClick = { detailProject = it },
                modifier = Modifier.weight(1f),
            )

            ItemsTab.Templates -> TemplatesTabContent(
                slots = templateSlots,
                selectedCategory = selectedTemplateCategory,
                showAutoFillNotice = showAutoFillNotice,
                onSelectCategory = { selectedTemplateCategory = it },
                onAutoFill = {
                    templateSlots = applyCatalogAutoFill(templateSlots)
                    showAutoFillNotice = true
                },
                onReset = {
                    templateSlots = templateSlots.map {
                        it.copy(
                            contextWindow = null,
                            maxOutput = null,
                            refPrice = null,
                            userOverridden = false,
                            revision = it.revision + 1,
                        )
                    }
                    showAutoFillNotice = false
                },
                onOpenSlot = { editingSlotId = it.slotId },
                modifier = Modifier.weight(1f),
            )

            ItemsTab.Tasks -> TasksTabContent(
                tasks = tasks,
                isZhLocale = isZhLocale,
                showBilingual = showBilingualTodos,
                draftByTask = newTodoDrafts,
                onToggleBilingual = { showBilingualTodos = !showBilingualTodos },
                onToggleTodo = { taskId, todoId ->
                    tasks = tasks.map { card ->
                        if (card.id != taskId) return@map card
                        val updated = card.todos.map {
                            if (it.id == todoId) it.copy(done = !it.done) else it
                        }
                        val nextState = if (updated.isNotEmpty() && updated.all { it.done }) {
                            ItemTaskState.Done
                        } else {
                            ItemTaskState.Running
                        }
                        scope.launch { gateway.transitionItem(card.id, nextState) }
                        card.copy(todos = updated, state = nextState)
                    }
                },
                onDraftChange = { taskId, value -> newTodoDrafts[taskId] = value },
                onAddTodo = { taskId ->
                    val text = newTodoDrafts[taskId].orEmpty().trim()
                    if (text.isEmpty()) return@TasksTabContent
                    val entry = BilingualTodoItem(
                        id = "todo_${UUID.randomUUID()}",
                        zhText = text,
                        enText = text,
                        done = false,
                    )
                    tasks = tasks.map {
                        if (it.id == taskId) {
                            it.copy(todos = it.todos + entry, state = ItemTaskState.Running)
                        } else {
                            it
                        }
                    }
                    newTodoDrafts[taskId] = ""
                },
                modifier = Modifier.weight(1f),
            )

            ItemsTab.Decisions -> DecisionsTabContent(
                pending = pendingDecisions,
                onSubmit = { cardId, chosen, custom ->
                    scope.launch { gateway.answerDecision(cardId, chosen, custom) }
                    decisions = decisions.map {
                        if (it.id == cardId) it.copy(answered = true) else it
                    }
                },
                onDismiss = { cardId ->
                    decisions = decisions.map {
                        if (it.id == cardId) it.copy(answered = true) else it
                    }
                },
                modifier = Modifier.weight(1f),
            )
        }
    }

    if (showCreateProjectDialog) {
        CreateProjectDialog(
            onDismiss = { showCreateProjectDialog = false },
            onCreate = { name, path, rules ->
                val created = LocalProjectRecord(
                    id = "proj_${UUID.randomUUID()}",
                    name = name,
                    workspacePath = path,
                    rulesSummary = rules,
                    rulesResId = if (rules.isBlank()) R.string.items_rules_bound else null,
                )
                projects = projects + created
                currentProjectId = created.id
                onSelectProject(created.id)
                showCreateProjectDialog = false
            },
        )
    }

    detailProject?.let { proj ->
        ProjectDetailSheet(
            project = proj,
            isActive = proj.id == currentProjectId,
            onSetActive = {
                currentProjectId = proj.id
                onSelectProject(proj.id)
            },
            onDismiss = { detailProject = null },
        )
    }

    val editingSlot = editingSlotId?.let { id -> templateSlots.firstOrNull { it.slotId == id } }
    if (editingSlot != null) {
        val visual = templateVisual(editingSlot.slotId)
        TemplateSlotSheet(
            slot = editingSlot,
            icon = visual.icon,
            tint = visual.tint,
            containerColor = visual.containerColor,
            onSelectModel = { modelId ->
                templateSlots = templateSlots.map {
                    if (it.slotId == editingSlot.slotId) {
                        it.copy(modelId = modelId, revision = it.revision + 1)
                    } else {
                        it
                    }
                }
            },
            onToggleOverride = { locked ->
                templateSlots = templateSlots.map {
                    if (it.slotId == editingSlot.slotId) it.copy(userOverridden = locked) else it
                }
            },
            onAutoFill = {
                templateSlots = applyCatalogAutoFill(templateSlots)
                showAutoFillNotice = true
            },
            onReset = {
                templateSlots = templateSlots.map {
                    if (it.slotId == editingSlot.slotId) {
                        it.copy(
                            contextWindow = null,
                            maxOutput = null,
                            refPrice = null,
                            userOverridden = false,
                            revision = it.revision + 1,
                        )
                    } else {
                        it
                    }
                }
            },
            onDismiss = { editingSlotId = null },
        )
    }
}

@Composable
private fun ProjectsTabContent(
    projects: List<LocalProjectRecord>,
    currentProjectId: String,
    onCreateClick: () -> Unit,
    onProjectClick: (LocalProjectRecord) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = DawnSpacing.screenH, vertical = DawnSpacing.lg),
        verticalArrangement = Arrangement.spacedBy(DawnSpacing.md),
    ) {
        item(key = "projects_header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.items_projects_header),
                    style = DawnTextStyles.sectionHeader,
                    color = DawnPalette.textSecondary(),
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(start = 4.dp),
                )
                SoftActionPill(
                    text = stringResource(R.string.items_projects_create),
                    icon = Icons.Outlined.Add,
                    onClick = onCreateClick,
                )
            }
        }

        if (projects.isEmpty()) {
            item(key = "projects_empty") {
                DawnEmptyState(
                    icon = Icons.Outlined.FolderOpen,
                    title = stringResource(R.string.items_projects_empty_title),
                    subtitle = stringResource(R.string.items_projects_empty_subtitle),
                ) {
                    DawnActionButton(
                        text = stringResource(R.string.items_projects_create),
                        icon = Icons.Outlined.Add,
                        onClick = onCreateClick,
                    )
                }
            }
        } else {
            item(key = "projects_group") {
                DawnSectionGroup {
                    projects.forEachIndexed { index, proj ->
                        val isActive = proj.id == currentProjectId
                        val resolvedName = proj.nameResId?.let { stringResource(it) } ?: proj.name
                        DawnListRow(
                            title = resolvedName,
                            subtitle = shortWorkspacePath(proj.workspacePath),
                            leading = {
                                Icon(
                                    imageVector = Icons.Outlined.FolderOpen,
                                    contentDescription = null,
                                    tint = DawnPalette.textPrimary().copy(alpha = 0.85f),
                                    modifier = Modifier.size(20.dp),
                                )
                            },
                            trailing = if (isActive) {
                                {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(6.dp)
                                                .clip(CircleShape)
                                                .background(DawnPalette.textPrimary().copy(alpha = 0.85f)),
                                        )
                                        Text(
                                            text = stringResource(R.string.items_projects_active),
                                            style = DawnTextStyles.captionText,
                                            color = DawnPalette.textSecondary(),
                                            maxLines = 1,
                                            softWrap = false,
                                        )
                                    }
                                }
                            } else {
                                null
                            },
                            showChevron = true,
                            showDivider = false,
                            onClick = { onProjectClick(proj) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TemplatesTabContent(
    slots: List<BotTemplateSlot>,
    selectedCategory: TemplateCategory,
    showAutoFillNotice: Boolean,
    onSelectCategory: (TemplateCategory) -> Unit,
    onAutoFill: () -> Unit,
    onReset: () -> Unit,
    onOpenSlot: (BotTemplateSlot) -> Unit,
    modifier: Modifier = Modifier,
) {
    val catAll = stringResource(R.string.items_template_cat_all)
    val catPlanning = stringResource(R.string.items_template_cat_planning)
    val catCoding = stringResource(R.string.items_template_cat_coding)
    val catQuality = stringResource(R.string.items_template_cat_quality)

    val filtered = if (selectedCategory == TemplateCategory.All) {
        slots
    } else {
        slots.filter { it.category == selectedCategory }
    }
    val rows = filtered.chunked(2)

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(vertical = DawnSpacing.md),
        verticalArrangement = Arrangement.spacedBy(DawnSpacing.md),
    ) {
        item(key = "template_filter_row") {
            DawnScrollableChipRow(
                options = TemplateCategory.entries,
                selected = selectedCategory,
                labelOf = { cat ->
                    when (cat) {
                        TemplateCategory.All -> catAll
                        TemplateCategory.Planning -> catPlanning
                        TemplateCategory.Coding -> catCoding
                        TemplateCategory.Quality -> catQuality
                    }
                },
                onSelect = onSelectCategory,
                contentPadding = PaddingValues(horizontal = DawnSpacing.screenH),
            )
        }

        item(key = "template_toolbar") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = DawnSpacing.screenH),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(DawnSpacing.sm),
            ) {
                Text(
                    text = stringResource(R.string.items_template_title),
                    style = DawnTextStyles.sectionHeader,
                    color = DawnPalette.textSecondary(),
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 4.dp),
                )
                SoftActionPill(
                    text = stringResource(R.string.items_template_reset),
                    icon = Icons.Outlined.RestartAlt,
                    onClick = onReset,
                )
                SoftActionPill(
                    text = stringResource(R.string.items_template_autofill),
                    icon = Icons.Outlined.AutoAwesome,
                    onClick = onAutoFill,
                )
            }
        }

        item(key = "template_autofill_notice") {
            AnimatedVisibility(
                visible = showAutoFillNotice,
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                val noticeShape = RoundedCornerShape(DawnCorners.tile)
                val isDark = DawnPalette.isDark()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = DawnSpacing.screenH)
                        .then(
                            if (isDark) {
                                Modifier.border(0.5.dp, Color.White.copy(alpha = 0.06f), noticeShape)
                            } else {
                                Modifier.shadow(
                                    elevation = 3.dp,
                                    shape = noticeShape,
                                    ambientColor = Color.Black.copy(alpha = 0.03f),
                                    spotColor = Color.Black.copy(alpha = 0.04f),
                                )
                            },
                        )
                        .clip(noticeShape)
                        .background(DawnPalette.bgSurface())
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(DawnPalette.textPrimary().copy(alpha = 0.85f)),
                    )
                    Text(
                        text = stringResource(R.string.items_template_autofill_done),
                        style = DawnTextStyles.captionText,
                        color = DawnPalette.textSecondary(),
                    )
                }
            }
        }

        if (filtered.isEmpty()) {
            item(key = "template_empty") {
                DawnEmptyState(
                    icon = Icons.Outlined.AutoAwesome,
                    title = stringResource(R.string.items_template_empty_title),
                )
            }
        } else {
            items(rows.size, key = { idx -> "row_${rows[idx].joinToString("_") { it.slotId }}" }) { rowIndex ->
                val pair = rows[rowIndex]
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = DawnSpacing.screenH),
                    horizontalArrangement = Arrangement.spacedBy(DawnSpacing.md),
                ) {
                    pair.forEach { slot ->
                        TemplateGridCard(
                            slot = slot,
                            onClick = { onOpenSlot(slot) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (pair.size == 1) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun TemplateGridCard(
    slot: BotTemplateSlot,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val visual = templateVisual(slot.slotId)
    val isDark = DawnPalette.isDark()
    val name = slot.nameResId?.let { stringResource(it) } ?: slot.roleLabel
    val desc = slot.descResId?.let { stringResource(it) }.orEmpty()
    val statusTag = when {
        slot.userOverridden -> stringResource(R.string.items_template_status_override)
        slot.contextWindow != null -> stringResource(R.string.items_template_status_ready)
        else -> stringResource(R.string.items_template_status_unverified)
    }

    val cardShape = RoundedCornerShape(DawnCorners.card)
    val shadowModifier = if (isDark) {
        Modifier
    } else {
        Modifier.shadow(
            elevation = 3.dp,
            shape = cardShape,
            ambientColor = Color.Black.copy(alpha = 0.035f),
            spotColor = Color.Black.copy(alpha = 0.045f),
        )
    }

    Surface(
        shape = cardShape,
        color = DawnPalette.bgSurface(),
        border = if (isDark) BorderStroke(0.5.dp, Color.White.copy(alpha = 0.06f)) else null,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        modifier = modifier
            .then(shadowModifier)
            .clip(cardShape)
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 13.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Icon(
                    imageVector = visual.icon,
                    contentDescription = null,
                    tint = DawnPalette.textPrimary().copy(alpha = 0.85f),
                    modifier = Modifier.size(21.dp),
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    Text(
                        text = name,
                        style = DawnTextStyles.controlLabel,
                        color = DawnPalette.textPrimary(),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = shortModelLabel(slot.modelId),
                        style = DawnTextStyles.microLabel,
                        color = DawnPalette.textMuted(),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (desc.isNotBlank()) {
                Text(
                    text = desc,
                    style = DawnTextStyles.captionText.copy(
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        letterSpacing = (-0.1).sp,
                    ),
                    color = DawnPalette.textSecondary(),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.heightIn(min = 32.dp),
                )
            }

            Text(
                text = "$statusTag · ${slot.contextWindow ?: categoryShortLabel(slot.category)}",
                style = DawnTextStyles.microLabel.copy(fontSize = 11.sp),
                color = DawnPalette.textMuted(),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun TasksTabContent(
    tasks: List<ItemTaskCardModel>,
    isZhLocale: Boolean,
    showBilingual: Boolean,
    draftByTask: Map<String, String>,
    onToggleBilingual: () -> Unit,
    onToggleTodo: (String, String) -> Unit,
    onDraftChange: (String, String) -> Unit,
    onAddTodo: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = DawnSpacing.screenH, vertical = DawnSpacing.lg),
        verticalArrangement = Arrangement.spacedBy(DawnSpacing.md),
    ) {
        item(key = "tasks_toolbar") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.items_task_todo_header),
                    style = DawnTextStyles.sectionHeader,
                    color = DawnPalette.textSecondary(),
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(start = 4.dp),
                )
                SoftActionPill(
                    text = stringResource(
                        if (showBilingual) R.string.items_task_show_bilingual else R.string.items_task_single_language,
                    ),
                    icon = Icons.Outlined.Translate,
                    onClick = onToggleBilingual,
                )
            }
        }

        if (tasks.isEmpty()) {
            item(key = "tasks_empty") {
                DawnEmptyState(
                    icon = Icons.Outlined.TaskAlt,
                    title = stringResource(R.string.items_task_empty_title),
                )
            }
        } else {
            items(tasks, key = { it.id }) { task ->
                val resolvedTitle = task.titleResId?.let { stringResource(it) } ?: task.title
                val doneCount = task.todos.count { it.done }
                val draftText = draftByTask[task.id].orEmpty()

                DawnSectionGroup {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = DawnSpacing.lg, vertical = DawnSpacing.md),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(DawnSpacing.sm),
                    ) {
                        Text(
                            text = resolvedTitle,
                            style = DawnTextStyles.rowTitle,
                            color = DawnPalette.textPrimary(),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = stringResource(R.string.items_task_progress, doneCount, task.todos.size),
                            style = DawnTextStyles.captionText,
                            color = DawnPalette.textMuted(),
                            maxLines = 1,
                            softWrap = false,
                        )
                        DawnStatusBadge(
                            text = taskStateLabel(task.state),
                            tone = taskStateTone(task.state),
                        )
                    }
                    DawnGroupDivider(startIndent = 0.dp)

                    task.todos.forEachIndexed { index, todo ->
                        val zh = todo.zhResId?.let { stringResource(it) } ?: todo.zhText
                        val en = todo.enResId?.let { stringResource(it) } ?: todo.enText
                        val primaryText = if (isZhLocale) zh else en
                        val secondaryText = if (isZhLocale) en else zh

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(role = Role.Checkbox) { onToggleTodo(task.id, todo.id) }
                                .padding(horizontal = DawnSpacing.lg, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(DawnSpacing.md),
                        ) {
                            Icon(
                                imageVector = if (todo.done) {
                                    Icons.Outlined.CheckBox
                                } else {
                                    Icons.Outlined.CheckBoxOutlineBlank
                                },
                                contentDescription = null,
                                tint = if (todo.done) DawnPalette.textPrimary().copy(alpha = 0.85f) else DawnPalette.textMuted(),
                                modifier = Modifier.size(19.dp),
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = primaryText,
                                    style = DawnTextStyles.body.copy(
                                        textDecoration = if (todo.done) TextDecoration.LineThrough else TextDecoration.None,
                                    ),
                                    color = if (todo.done) DawnPalette.textMuted() else DawnPalette.textPrimary(),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (showBilingual && secondaryText != primaryText) {
                                    Text(
                                        text = secondaryText,
                                        style = DawnTextStyles.captionText,
                                        color = DawnPalette.textSecondary(),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                        if (index < task.todos.lastIndex) {
                            Spacer(modifier = Modifier.height(2.dp))
                        }
                    }

                    DawnGroupDivider(startIndent = 0.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = DawnSpacing.md, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(DawnSpacing.sm),
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(36.dp)
                                .clip(RoundedCornerShape(DawnCorners.pill))
                                .background(DawnPalette.bgSurfaceSubtle())
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            if (draftText.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.items_task_add_todo_placeholder),
                                    style = DawnTextStyles.body,
                                    color = DawnPalette.textMuted(),
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            BasicTextField(
                                value = draftText,
                                onValueChange = { onDraftChange(task.id, it) },
                                singleLine = true,
                                textStyle = DawnTextStyles.body.copy(color = DawnPalette.textPrimary()),
                                cursorBrush = SolidColor(DawnPalette.accent()),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        DawnActionButton(
                            text = stringResource(R.string.items_task_add_todo_action),
                            enabled = draftText.isNotBlank(),
                            onClick = { onAddTodo(task.id) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DecisionsTabContent(
    pending: List<DecisionCardModel>,
    onSubmit: (String, List<String>, String) -> Unit,
    onDismiss: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (pending.isEmpty()) {
        Box(
            modifier = modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            DawnEmptyState(
                icon = Icons.Outlined.CheckCircle,
                title = stringResource(R.string.items_empty_decisions_title),
                subtitle = stringResource(R.string.items_empty_decisions_subtitle),
            )
        }
        return
    }

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = DawnSpacing.screenH, vertical = DawnSpacing.lg),
        verticalArrangement = Arrangement.spacedBy(DawnSpacing.lg),
    ) {
        items(pending, key = { it.id }) { card ->
            NeedsYouDecisionCard(
                card = card,
                onSubmit = { chosen, custom -> onSubmit(card.id, chosen, custom) },
                onDismiss = { onDismiss(card.id) },
            )
        }
    }
}

@Composable
private fun NeedsYouDecisionCard(
    card: DecisionCardModel,
    onSubmit: (List<String>, String) -> Unit,
    onDismiss: () -> Unit,
) {
    val selectedMap = remember(card.id) { mutableStateMapOf<String, Boolean>() }
    var customText by remember(card.id) { mutableStateOf("") }
    var errorMsg by remember(card.id) { mutableStateOf<String?>(null) }
    var submitState by remember(card.id) { mutableStateOf<DawnButtonState>(DawnButtonState.Idle) }
    val selectRequiredMsg = stringResource(R.string.items_decision_select_required)
    val submittedLabel = stringResource(R.string.items_decision_submitted)
    val cardTitle = card.titleResId?.let { stringResource(it) } ?: card.title

    DawnSectionGroup {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = DawnSpacing.lg, vertical = DawnSpacing.md),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(DawnSpacing.sm),
        ) {
            Icon(
                imageVector = Icons.Outlined.HelpOutline,
                contentDescription = null,
                tint = DawnPalette.textSecondary(),
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = cardTitle,
                style = DawnTextStyles.rowTitle.copy(fontWeight = FontWeight.SemiBold),
                color = DawnPalette.textPrimary(),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            DawnStatusBadge(
                text = stringResource(R.string.items_decision_badge),
                tone = DawnBadgeTone.Warning,
            )
        }

        card.questions.forEachIndexed { qIndex, q ->
            DawnGroupDivider(startIndent = 0.dp)
            val promptText = q.promptResId?.let { stringResource(it) } ?: q.prompt

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = DawnSpacing.sm),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = DawnSpacing.lg, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = promptText,
                        style = DawnTextStyles.controlLabelMedium,
                        color = DawnPalette.textPrimary(),
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = stringResource(
                            if (q.multiSelect) R.string.items_decision_multi_hint else R.string.items_decision_single_hint,
                        ),
                        style = DawnTextStyles.microLabel,
                        color = DawnPalette.textMuted(),
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }

                q.options.forEachIndexed { optIndex, opt ->
                    val checked = selectedMap[opt.id] == true
                    val optLabel = opt.labelResId?.let { stringResource(it) } ?: opt.label
                    val icon = when {
                        q.multiSelect && checked -> Icons.Outlined.CheckBox
                        q.multiSelect -> Icons.Outlined.CheckBoxOutlineBlank
                        checked -> Icons.Outlined.CheckCircle
                        else -> Icons.Outlined.RadioButtonUnchecked
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 2.dp)
                            .clip(RoundedCornerShape(DawnCorners.control))
                            .background(if (checked) DawnPalette.bgSurfaceSubtle().copy(alpha = 0.7f) else Color.Transparent)
                            .clickable(
                                role = if (q.multiSelect) Role.Checkbox else Role.RadioButton,
                            ) {
                                errorMsg = null
                                submitState = DawnButtonState.Idle
                                if (q.multiSelect) {
                                    selectedMap[opt.id] = !checked
                                } else {
                                    q.options.forEach { other -> selectedMap[other.id] = false }
                                    selectedMap[opt.id] = true
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = if (checked) DawnPalette.textPrimary() else DawnPalette.textMuted(),
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = optLabel,
                            style = DawnTextStyles.body.copy(
                                fontWeight = if (checked) FontWeight.Medium else FontWeight.Normal,
                            ),
                            color = DawnPalette.textPrimary(),
                            modifier = Modifier.weight(1f),
                        )
                        if (opt.recommended) {
                            DawnStatusBadge(
                                text = stringResource(R.string.items_decision_recommended),
                                tone = DawnBadgeTone.Neutral,
                            )
                        }
                    }
                    if (!checked && optIndex < q.options.lastIndex) {
                        Spacer(modifier = Modifier.height(2.dp))
                    }
                }
            }
            if (qIndex == card.questions.lastIndex) {
                DawnGroupDivider(startIndent = 0.dp)
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = DawnSpacing.lg, vertical = DawnSpacing.md),
            verticalArrangement = Arrangement.spacedBy(DawnSpacing.sm),
        ) {
            DawnTextField(
                value = customText,
                onValueChange = {
                    customText = it
                    errorMsg = null
                    submitState = DawnButtonState.Idle
                },
                label = stringResource(R.string.items_decision_custom_label),
                placeholder = stringResource(R.string.items_decision_custom_placeholder),
                modifier = Modifier.fillMaxWidth(),
            )
            DawnInlineErrorBanner(message = errorMsg, onDismiss = { errorMsg = null })
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(DawnSpacing.sm, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DawnGhostButton(
                    text = stringResource(R.string.items_decision_cancel),
                    onClick = onDismiss,
                )
                DawnActionButton(
                    text = stringResource(R.string.items_decision_submit),
                    state = submitState,
                    onClick = {
                        val chosen = selectedMap.filterValues { it }.keys.toList()
                        if (chosen.isEmpty() && customText.isBlank()) {
                            errorMsg = selectRequiredMsg
                            submitState = DawnButtonState.Error()
                            return@DawnActionButton
                        }
                        submitState = DawnButtonState.Success(submittedLabel)
                        onSubmit(chosen, customText.trim())
                    },
                )
            }
        }
    }
}

@Composable
private fun SoftActionPill(
    text: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDark = DawnPalette.isDark()
    val shape = RoundedCornerShape(DawnCorners.pill)
    val shadowModifier = if (isDark) {
        Modifier
    } else {
        Modifier.shadow(
            elevation = 3.dp,
            shape = shape,
            ambientColor = Color.Black.copy(alpha = 0.04f),
            spotColor = Color.Black.copy(alpha = 0.055f),
        )
    }
    val borderModifier = if (isDark) {
        Modifier.border(0.5.dp, Color.White.copy(alpha = 0.06f), shape)
    } else {
        Modifier
    }

    Row(
        modifier = modifier
            .height(34.dp)
            .then(shadowModifier)
            .clip(shape)
            .background(DawnPalette.floatingPillBg())
            .then(borderModifier)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = DawnPalette.textPrimary(),
            modifier = Modifier.size(15.dp),
        )
        Text(
            text = text,
            style = DawnTextStyles.compactLabel,
            color = DawnPalette.textPrimary(),
            maxLines = 1,
            softWrap = false,
        )
    }
}

private data class TemplateVisual(
    val icon: ImageVector,
    val tint: Color,
    val containerColor: Color,
)

@Composable
private fun templateVisual(slotId: String): TemplateVisual {
    val neutralTint = DawnPalette.textPrimary().copy(alpha = 0.85f)
    val neutralContainer = Color.Transparent
    val icon = when (slotId) {
        "planner" -> Icons.Outlined.Architecture
        "coder" -> Icons.Outlined.Code
        "reviewer" -> Icons.Outlined.FactCheck
        else -> Icons.Outlined.BugReport
    }
    return TemplateVisual(
        icon = icon,
        tint = neutralTint,
        containerColor = neutralContainer,
    )
}

private fun shortModelLabel(modelId: String): String = when (modelId) {
    "gpt-4.1" -> "GPT-4.1"
    "claude-sonnet-4" -> "Sonnet 4"
    "gemini-2.5-pro" -> "Gemini 2.5"
    else -> modelId
}

@Composable
private fun categoryShortLabel(category: TemplateCategory): String = when (category) {
    TemplateCategory.All -> stringResource(R.string.items_template_cat_all)
    TemplateCategory.Planning -> stringResource(R.string.items_template_cat_planning)
    TemplateCategory.Coding -> stringResource(R.string.items_template_cat_coding)
    TemplateCategory.Quality -> stringResource(R.string.items_template_cat_quality)
}

@Composable
private fun taskStateLabel(state: ItemTaskState): String = when (state) {
    ItemTaskState.Draft -> stringResource(R.string.items_task_state_draft)
    ItemTaskState.Queued -> stringResource(R.string.items_task_state_queued)
    ItemTaskState.Running -> stringResource(R.string.items_task_state_running)
    ItemTaskState.Blocked -> stringResource(R.string.items_task_state_blocked)
    ItemTaskState.AwaitingDecision -> stringResource(R.string.items_task_state_awaiting)
    ItemTaskState.Done -> stringResource(R.string.items_task_state_done)
    ItemTaskState.Failed -> stringResource(R.string.items_task_state_failed)
    ItemTaskState.Cancelled -> stringResource(R.string.items_task_state_cancelled)
}

private fun taskStateTone(state: ItemTaskState): DawnBadgeTone = when (state) {
    ItemTaskState.Running -> DawnBadgeTone.Info
    ItemTaskState.Done -> DawnBadgeTone.Success
    ItemTaskState.Blocked, ItemTaskState.AwaitingDecision -> DawnBadgeTone.Warning
    ItemTaskState.Failed -> DawnBadgeTone.Danger
    ItemTaskState.Draft, ItemTaskState.Queued, ItemTaskState.Cancelled -> DawnBadgeTone.Neutral
}
