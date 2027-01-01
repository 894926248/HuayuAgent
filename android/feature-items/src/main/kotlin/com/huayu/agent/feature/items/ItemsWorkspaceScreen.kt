package com.huayu.agent.feature.items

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.CheckBox
import androidx.compose.material.icons.outlined.CheckBoxOutlineBlank
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.HelpOutline
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.huayu.agent.bridge.contracts.CoreRpcClient
import com.huayu.agent.design.DawnActionButton
import com.huayu.agent.design.DawnButtonState
import com.huayu.agent.design.DawnChipRow
import com.huayu.agent.design.DawnCorners
import com.huayu.agent.design.DawnDialog
import com.huayu.agent.design.DawnGhostButton
import com.huayu.agent.design.DawnIconBadge
import com.huayu.agent.design.DawnInlineErrorBanner
import com.huayu.agent.design.DawnPalette
import com.huayu.agent.design.DawnSegmentedControl
import com.huayu.agent.design.DawnTextField
import com.huayu.agent.design.DawnTextStyles
import java.util.UUID
import kotlinx.coroutines.launch

/**
 * WorkBuddy-aligned `Projects` workspace screen replacing the legacy "Cloud Computer" entry,
 * bundled with `BotTemplate` (Harness²), `Item` task cards + bilingual Todo, and `Needs you`.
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

    val sampleProjectName = stringResource(R.string.items_sample_project_name)
    val sampleProjectRules = stringResource(R.string.items_sample_project_rules)
    val todo1En = stringResource(R.string.items_sample_todo_1_en)
    val todo1Zh = stringResource(R.string.items_sample_todo_1_zh)
    val todo2En = stringResource(R.string.items_sample_todo_2_en)
    val todo2Zh = stringResource(R.string.items_sample_todo_2_zh)
    val decTitle = stringResource(R.string.items_sample_decision_title)
    val decQ1 = stringResource(R.string.items_sample_decision_q1)
    val decOptShell = stringResource(R.string.items_sample_decision_opt_shell)
    val decOptWasm = stringResource(R.string.items_sample_decision_opt_wasm)
    val decOptVm = stringResource(R.string.items_sample_decision_opt_vm)
    val decQ2 = stringResource(R.string.items_sample_decision_q2)
    val decCapGit = stringResource(R.string.items_sample_decision_cap_git)
    val decCapBuild = stringResource(R.string.items_sample_decision_cap_build)
    val decCapNet = stringResource(R.string.items_sample_decision_cap_net)

    var selectedTab by remember { mutableStateOf(ItemsTab.Projects) }
    var projects by remember {
        mutableStateOf(
            listOf(
                LocalProjectRecord(
                    id = "proj_huayu",
                    name = sampleProjectName,
                    workspacePath = "/storage/emulated/0/Projects/HuayuAgent",
                    rulesSummary = sampleProjectRules,
                ),
            ),
        )
    }
    var currentProjectId by remember(activeProjectId) { mutableStateOf(activeProjectId ?: "proj_huayu") }
    var showCreateProjectDialog by remember { mutableStateOf(false) }

    var templateSlots by remember {
        mutableStateOf(
            listOf(
                BotTemplateSlot("planner", "Planner / H0", "gpt-4.1", null, null, null),
                BotTemplateSlot("coder", "Coder / Worker", "claude-sonnet-4", null, null, null),
                BotTemplateSlot("reviewer", "Reviewer / Cold", "gemini-2.5-pro", null, null, null),
            ),
        )
    }
    var autoFillNotice by remember { mutableStateOf<String?>(null) }

    var tasks by remember {
        mutableStateOf(
            listOf(
                ItemTaskCardModel(
                    id = "item_w3c",
                    title = sampleProjectName,
                    state = ItemTaskState.Running,
                    todos = listOf(
                        BilingualTodoItem("todo_1", todo1Zh, todo1En, done = true),
                        BilingualTodoItem("todo_2", todo2Zh, todo2En, done = false),
                    ),
                ),
            ),
        )
    }

    var decisions by remember {
        mutableStateOf(
            listOf(
                DecisionCardModel(
                    id = "dec_backend",
                    title = decTitle,
                    questions = listOf(
                        DecisionQuestion(
                            id = "q_tier",
                            prompt = decQ1,
                            multiSelect = false,
                            options = listOf(
                                DecisionOption("opt_shell", decOptShell, recommended = true),
                                DecisionOption("opt_wasm", decOptWasm),
                                DecisionOption("opt_vm", decOptVm),
                            ),
                        ),
                        DecisionQuestion(
                            id = "q_caps",
                            prompt = decQ2,
                            multiSelect = true,
                            options = listOf(
                                DecisionOption("cap_git", decCapGit, recommended = true),
                                DecisionOption("cap_build", decCapBuild, recommended = true),
                                DecisionOption("cap_net", decCapNet),
                            ),
                        ),
                    ),
                ),
            ),
        )
    }

    val tabProjects = stringResource(R.string.items_tab_projects)
    val tabTemplates = stringResource(R.string.items_tab_templates)
    val tabTasks = stringResource(R.string.items_tab_tasks)
    val tabDecisions = stringResource(R.string.items_tab_decisions)
    val autoFillDoneText = stringResource(R.string.items_template_autofill_done)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(DawnPalette.current().surfaceLayer1)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column {
            Text(
                text = stringResource(R.string.items_title),
                style = DawnTextStyles.appBarTitle,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(R.string.items_subtitle),
                style = DawnTextStyles.caption,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        DawnSegmentedControl(
            options = ItemsTab.entries,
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
        )

        when (selectedTab) {
            ItemsTab.Projects -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.items_projects_header),
                        style = DawnTextStyles.dialogTitle,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    DawnActionButton(
                        text = stringResource(R.string.items_projects_create),
                        icon = Icons.Outlined.Add,
                        onClick = { showCreateProjectDialog = true },
                    )
                }
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(vertical = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(projects, key = { it.id }) { proj ->
                        val isActive = proj.id == currentProjectId
                        Surface(
                            color = DawnPalette.cardBg(),
                            shape = RoundedCornerShape(DawnCorners.card),
                            border = BorderStroke(
                                if (isActive) 1.25.dp else 0.75.dp,
                                if (isActive) DawnPalette.accent() else DawnPalette.hairline(),
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    DawnIconBadge(
                                        icon = Icons.Outlined.FolderOpen,
                                        tint = if (isActive) DawnPalette.accent() else MaterialTheme.colorScheme.onSurfaceVariant,
                                        containerColor = if (isActive) DawnPalette.accentSoft() else DawnPalette.trackBg(),
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = proj.name,
                                            style = DawnTextStyles.controlLabel,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = proj.workspacePath,
                                            style = DawnTextStyles.mono,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (isActive) {
                                        Text(
                                            text = stringResource(R.string.items_projects_active),
                                            style = DawnTextStyles.fieldLabel,
                                            color = DawnPalette.accent(),
                                        )
                                    } else {
                                        DawnGhostButton(
                                            text = stringResource(R.string.items_projects_switch),
                                            onClick = {
                                                currentProjectId = proj.id
                                                onSelectProject(proj.id)
                                            },
                                        )
                                    }
                                }
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = proj.rulesSummary,
                                        style = DawnTextStyles.caption,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (proj.gitEnabled) {
                                        SmallTag(stringResource(R.string.items_projects_git_badge))
                                    }
                                    if (proj.buildEnabled) {
                                        SmallTag(stringResource(R.string.items_projects_build_badge))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            ItemsTab.Templates -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.items_template_title),
                            style = DawnTextStyles.dialogTitle,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = stringResource(R.string.items_template_subtitle),
                            style = DawnTextStyles.caption,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DawnActionButton(
                        text = stringResource(R.string.items_template_autofill),
                        icon = Icons.Outlined.AutoAwesome,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            templateSlots = applyCatalogAutoFill(templateSlots)
                            autoFillNotice = autoFillDoneText
                        },
                    )
                    DawnGhostButton(
                        text = stringResource(R.string.items_template_reset),
                        icon = Icons.Outlined.RestartAlt,
                        onClick = {
                            templateSlots = templateSlots.map {
                                it.copy(
                                    contextWindow = null,
                                    maxOutput = null,
                                    refPrice = null,
                                    userOverridden = false,
                                    revision = it.revision + 1,
                                )
                            }
                            autoFillNotice = null
                        },
                    )
                }
                if (!autoFillNotice.isNullOrBlank()) {
                    Surface(
                        color = DawnPalette.successSoft(),
                        shape = RoundedCornerShape(DawnCorners.banner),
                        border = BorderStroke(0.75.dp, DawnPalette.success().copy(alpha = 0.35f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = autoFillNotice.orEmpty(),
                            style = DawnTextStyles.inlineBanner,
                            color = DawnPalette.success(),
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(templateSlots, key = { it.slotId }) { slot ->
                        Surface(
                            color = DawnPalette.cardBg(),
                            shape = RoundedCornerShape(DawnCorners.card),
                            border = BorderStroke(0.75.dp, DawnPalette.hairline()),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    DawnIconBadge(icon = Icons.Outlined.SmartToy)
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = slot.roleLabel,
                                            style = DawnTextStyles.controlLabel,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                        Text(
                                            text = stringResource(R.string.items_template_revision, slot.revision),
                                            style = DawnTextStyles.fieldLabel,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    if (slot.endpointUnverified) {
                                        Surface(
                                            color = DawnPalette.warningSoft(),
                                            shape = RoundedCornerShape(DawnCorners.chip),
                                        ) {
                                            Text(
                                                text = stringResource(R.string.items_template_unverified),
                                                style = DawnTextStyles.fieldLabel,
                                                color = DawnPalette.warning(),
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                            )
                                        }
                                    }
                                }
                                DawnChipRow(
                                    options = listOf("gpt-4.1", "claude-sonnet-4", "gemini-2.5-pro"),
                                    selected = slot.modelId,
                                    labelOf = { it },
                                    onSelect = { modelId ->
                                        templateSlots = templateSlots.map {
                                            if (it.slotId == slot.slotId) {
                                                it.copy(modelId = modelId, revision = it.revision + 1)
                                            } else {
                                                it
                                            }
                                        }
                                    },
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = stringResource(R.string.items_template_ctx_window, slot.contextWindow ?: "-"),
                                        style = DawnTextStyles.caption,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = stringResource(R.string.items_template_max_out, slot.maxOutput ?: "-"),
                                        style = DawnTextStyles.caption,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = stringResource(R.string.items_template_price, slot.refPrice ?: "-"),
                                        style = DawnTextStyles.caption,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            ItemsTab.Tasks -> {
                var newTodoText by remember { mutableStateOf("") }
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(tasks, key = { it.id }) { task ->
                        Surface(
                            color = DawnPalette.cardBg(),
                            shape = RoundedCornerShape(DawnCorners.card),
                            border = BorderStroke(0.75.dp, DawnPalette.hairline()),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = task.title,
                                        style = DawnTextStyles.controlLabel,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    SmallTag(taskStateLabel(task.state))
                                }
                                Text(
                                    text = stringResource(R.string.items_task_todo_header),
                                    style = DawnTextStyles.fieldLabel,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                task.todos.forEach { todo ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(DawnCorners.chip))
                                            .clickable(role = Role.Checkbox) {
                                                tasks = tasks.map { card ->
                                                    if (card.id != task.id) return@map card
                                                    val updated = card.todos.map {
                                                        if (it.id == todo.id) it.copy(done = !it.done) else it
                                                    }
                                                    val nextState = if (updated.all { it.done }) ItemTaskState.Done else ItemTaskState.Running
                                                    scope.launch { gateway.transitionItem(card.id, nextState) }
                                                    card.copy(todos = updated, state = nextState)
                                                }
                                            }
                                            .padding(vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Icon(
                                            imageVector = if (todo.done) Icons.Outlined.CheckBox else Icons.Outlined.CheckBoxOutlineBlank,
                                            contentDescription = null,
                                            tint = if (todo.done) DawnPalette.success() else MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = todo.zhText,
                                                style = DawnTextStyles.body.copy(
                                                    textDecoration = if (todo.done) TextDecoration.LineThrough else TextDecoration.None,
                                                ),
                                                color = MaterialTheme.colorScheme.onSurface,
                                            )
                                            Text(
                                                text = todo.enText,
                                                style = DawnTextStyles.caption,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.Bottom,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    DawnTextField(
                                        value = newTodoText,
                                        onValueChange = { newTodoText = it },
                                        label = stringResource(R.string.items_task_add_todo_label),
                                        placeholder = stringResource(R.string.items_task_add_todo_placeholder),
                                        modifier = Modifier.weight(1f),
                                    )
                                    DawnActionButton(
                                        text = stringResource(R.string.items_task_add_todo_action),
                                        onClick = {
                                            val text = newTodoText.trim()
                                            if (text.isEmpty()) return@DawnActionButton
                                            val entry = BilingualTodoItem(
                                                id = "todo_${UUID.randomUUID()}",
                                                zhText = text,
                                                enText = text,
                                                done = false,
                                            )
                                            tasks = tasks.map {
                                                if (it.id == task.id) it.copy(todos = it.todos + entry, state = ItemTaskState.Running) else it
                                            }
                                            newTodoText = ""
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            ItemsTab.Decisions -> {
                val pending = decisions.filterNot { it.answered }
                if (pending.isEmpty()) {
                    Box(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.items_empty_decisions),
                            style = DawnTextStyles.body,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(pending, key = { it.id }) { card ->
                            NeedsYouDecisionCard(
                                card = card,
                                onSubmit = { chosen, custom ->
                                    scope.launch { gateway.answerDecision(card.id, chosen, custom) }
                                    decisions = decisions.map {
                                        if (it.id == card.id) it.copy(answered = true) else it
                                    }
                                },
                                onDismiss = {
                                    decisions = decisions.map {
                                        if (it.id == card.id) it.copy(answered = true) else it
                                    }
                                },
                            )
                        }
                    }
                }
            }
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
                    rulesSummary = rules.ifBlank { "AGENTS.md" },
                )
                projects = projects + created
                currentProjectId = created.id
                onSelectProject(created.id)
                showCreateProjectDialog = false
            },
        )
    }
}

@Composable
private fun CreateProjectDialog(
    onDismiss: () -> Unit,
    onCreate: (String, String, String) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var path by remember { mutableStateOf("/storage/emulated/0/Projects/") }
    var rules by remember { mutableStateOf("AGENTS.md") }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    val invalidMsg = stringResource(R.string.items_projects_path_invalid)

    DawnDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.items_projects_create),
        confirmLabel = stringResource(R.string.items_projects_create_confirm),
        icon = Icons.Outlined.Code,
        errorMessage = errorMsg,
        onConfirm = {
            if (name.trim().isEmpty() || !isSafeWorkspacePath(path)) {
                errorMsg = invalidMsg
                return@DawnDialog
            }
            onCreate(name.trim(), path.trim(), rules.trim())
        },
    ) {
        DawnTextField(
            value = name,
            onValueChange = { name = it; errorMsg = null },
            label = stringResource(R.string.items_projects_name_label),
            placeholder = stringResource(R.string.items_projects_name_placeholder),
            modifier = Modifier.fillMaxWidth(),
        )
        DawnTextField(
            value = path,
            onValueChange = { path = it; errorMsg = null },
            label = stringResource(R.string.items_projects_path_label),
            placeholder = stringResource(R.string.items_projects_path_placeholder),
            modifier = Modifier.fillMaxWidth(),
        )
        DawnTextField(
            value = rules,
            onValueChange = { rules = it },
            label = stringResource(R.string.items_projects_rules_label),
            modifier = Modifier.fillMaxWidth(),
        )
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

    Surface(
        color = DawnPalette.cardBg(),
        shape = RoundedCornerShape(DawnCorners.card),
        border = BorderStroke(0.75.dp, DawnPalette.warning().copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DawnIconBadge(
                    icon = Icons.Outlined.HelpOutline,
                    tint = DawnPalette.warning(),
                    containerColor = DawnPalette.warningSoft(),
                )
                Text(
                    text = card.title,
                    style = DawnTextStyles.dialogTitle,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            card.questions.forEach { q ->
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = q.prompt,
                        style = DawnTextStyles.controlLabelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = stringResource(
                            if (q.multiSelect) R.string.items_decision_multi_hint else R.string.items_decision_single_hint,
                        ),
                        style = DawnTextStyles.caption,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    q.options.forEach { opt ->
                        val checked = selectedMap[opt.id] == true
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(DawnCorners.control))
                                .background(if (checked) DawnPalette.accentSoft() else DawnPalette.fieldBg())
                                .border(
                                    0.75.dp,
                                    if (checked) DawnPalette.accent() else DawnPalette.hairline(),
                                    RoundedCornerShape(DawnCorners.control),
                                )
                                .clickable {
                                    errorMsg = null
                                    if (q.multiSelect) {
                                        selectedMap[opt.id] = !checked
                                    } else {
                                        q.options.forEach { other -> selectedMap[other.id] = false }
                                        selectedMap[opt.id] = true
                                    }
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = opt.label,
                                style = DawnTextStyles.body,
                                color = if (checked) DawnPalette.accent() else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            if (opt.recommended) {
                                SmallTag(stringResource(R.string.items_decision_recommended))
                            }
                        }
                    }
                }
            }
            DawnTextField(
                value = customText,
                onValueChange = { customText = it; errorMsg = null },
                label = stringResource(R.string.items_decision_custom_label),
                placeholder = stringResource(R.string.items_decision_custom_placeholder),
                modifier = Modifier.fillMaxWidth(),
            )
            DawnInlineErrorBanner(message = errorMsg, onDismiss = { errorMsg = null })
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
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
private fun SmallTag(label: String) {
    Surface(
        color = DawnPalette.accentSoft(),
        shape = RoundedCornerShape(DawnCorners.chip),
    ) {
        Text(
            text = label,
            style = DawnTextStyles.fieldLabel,
            color = DawnPalette.accent(),
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
        )
    }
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
