package com.huayu.agent.feature.automations

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.huayu.agent.bridge.contracts.AuthzPlane
import com.huayu.agent.bridge.contracts.CoreRpcClient
import com.huayu.agent.bridge.contracts.CoreRpcRequest
import com.huayu.agent.design.DawnActionButton
import com.huayu.agent.design.DawnBadgeTone
import com.huayu.agent.design.DawnBottomSheet
import com.huayu.agent.design.DawnButtonState
import com.huayu.agent.design.DawnCorners
import com.huayu.agent.design.DawnEmptyState
import com.huayu.agent.design.DawnInlineErrorBanner
import com.huayu.agent.design.DawnListRow
import com.huayu.agent.design.DawnMotion
import com.huayu.agent.design.DawnPalette
import com.huayu.agent.design.DawnProcessToggleRow
import com.huayu.agent.design.DawnScrollableChipRow
import com.huayu.agent.design.DawnSectionGroup
import com.huayu.agent.design.DawnSegmentedControl
import com.huayu.agent.design.DawnSpacing
import com.huayu.agent.design.DawnStatusBadge
import com.huayu.agent.design.DawnSwitchRow
import com.huayu.agent.design.DawnTextField
import com.huayu.agent.design.DawnTextStyles
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class AutomationTriggerKind {
    Cron,
    Once,
    Event,
}

enum class AutomationActionMode {
    NotifyModel,
    RunScript,
    ScriptThenNotify,
}

@Immutable
data class AutomationRuleModel(
    val id: String,
    val name: String,
    val triggerKind: AutomationTriggerKind,
    val expression: String,
    val actionMode: AutomationActionMode,
    val payload: String,
    val nextWakeupPreview: String,
    val enabled: Boolean = true,
    val lastRunLabel: String? = null,
)

@Immutable
private data class SchedulePreset(
    val expression: String,
    val labelRes: Int,
)

private val CronPresets = listOf(
    SchedulePreset("0 9 * * *", R.string.auto_preset_daily_9),
    SchedulePreset("0 9 * * 1-5", R.string.auto_preset_weekday_9),
    SchedulePreset("0 * * * *", R.string.auto_preset_hourly),
    SchedulePreset("*/30 * * * *", R.string.auto_preset_30m),
)

private val OncePresets = listOf(
    SchedulePreset("5", R.string.auto_preset_once_5),
    SchedulePreset("15", R.string.auto_preset_once_15),
    SchedulePreset("30", R.string.auto_preset_once_30),
    SchedulePreset("60", R.string.auto_preset_once_60),
)

private val EventPresets = listOf(
    SchedulePreset("worker.completed", R.string.auto_preset_event_task),
    SchedulePreset("repo.updated", R.string.auto_preset_event_repo),
)

private val HourMinuteFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)

/**
 * List-first automations screen aligned with WorkBuddy mobile.
 * Renders borderless rule groups on the main canvas and houses rule creation
 * inside a modal bottom sheet opened by the bottom-right floating action button.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AutomationsScreen(
    rpcClient: CoreRpcClient? = null,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val sampleName = stringResource(R.string.auto_sample_name)
    val sampleScheduleExpr = "0 9 * * *"
    val sampleNextRun = formatNextRunLabel(AutomationTriggerKind.Cron, sampleScheduleExpr)
    val completedLabel = stringResource(R.string.auto_history_completed)
    val runDoneLabel = stringResource(R.string.auto_run_once_done)

    var rules by remember {
        mutableStateOf(
            listOf(
                AutomationRuleModel(
                    id = "auto_ci",
                    name = sampleName,
                    triggerKind = AutomationTriggerKind.Cron,
                    expression = sampleScheduleExpr,
                    actionMode = AutomationActionMode.ScriptThenNotify,
                    payload = "python -B scripts/ci/gate.py",
                    nextWakeupPreview = sampleNextRun,
                    enabled = true,
                ),
            ),
        )
    }

    var showCreateSheet by remember { mutableStateOf(false) }
    var selectedRuleId by remember { mutableStateOf<String?>(null) }
    var runState by remember { mutableStateOf<DawnButtonState>(DawnButtonState.Idle) }

    val activeRules = remember(rules) { rules.filter { it.enabled } }
    val pausedRules = remember(rules) { rules.filterNot { it.enabled } }
    val selectedRule = remember(rules, selectedRuleId) { rules.find { it.id == selectedRuleId } }

    fun toggleRule(rule: AutomationRuleModel, enabled: Boolean) {
        rules = rules.map { if (it.id == rule.id) it.copy(enabled = enabled) else it }
        scope.launch {
            rpcClient?.call(
                CoreRpcRequest(
                    requestId = "toggle_${UUID.randomUUID()}",
                    plane = AuthzPlane.Admin,
                    method = "automation.toggle",
                    idempotencyKey = "idem-toggle-${rule.id}-$enabled",
                    paramsJson = """{"id":"${escapeJson(rule.id)}","enabled":$enabled}""",
                ),
            )
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(DawnPalette.bgCanvas()),
    ) {
        if (rules.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                DawnEmptyState(
                    icon = Icons.Outlined.Schedule,
                    title = stringResource(R.string.auto_empty_title),
                    subtitle = stringResource(R.string.auto_empty_subtitle),
                ) {
                    DawnActionButton(
                        text = stringResource(R.string.auto_empty_cta),
                        icon = Icons.Rounded.Add,
                        onClick = { showCreateSheet = true },
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = DawnSpacing.screenH,
                    end = DawnSpacing.screenH,
                    top = DawnSpacing.md,
                    bottom = 96.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(DawnSpacing.lg),
            ) {
                if (activeRules.isNotEmpty()) {
                    item(key = "section_active") {
                        DawnSectionGroup(header = stringResource(R.string.auto_section_active)) {
                            activeRules.forEachIndexed { index, rule ->
                                AutomationRuleRow(
                                    rule = rule,
                                    showDivider = index < activeRules.lastIndex,
                                    onToggle = { enabled -> toggleRule(rule, enabled) },
                                    onClick = {
                                        runState = DawnButtonState.Idle
                                        selectedRuleId = rule.id
                                    },
                                )
                            }
                        }
                    }
                }
                if (pausedRules.isNotEmpty()) {
                    item(key = "section_paused") {
                        DawnSectionGroup(header = stringResource(R.string.auto_section_paused)) {
                            pausedRules.forEachIndexed { index, rule ->
                                AutomationRuleRow(
                                    rule = rule,
                                    showDivider = index < pausedRules.lastIndex,
                                    onToggle = { enabled -> toggleRule(rule, enabled) },
                                    onClick = {
                                        runState = DawnButtonState.Idle
                                        selectedRuleId = rule.id
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        DawnFloatingAddButton(
            contentDescription = stringResource(R.string.auto_fab_desc),
            onClick = { showCreateSheet = true },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 20.dp, bottom = 20.dp),
        )
    }

    if (showCreateSheet) {
        CreateAutomationSheet(
            onDismiss = { showCreateSheet = false },
            onSave = { newRule ->
                rules = listOf(newRule) + rules
                scope.launch {
                    rpcClient?.call(
                        CoreRpcRequest(
                            requestId = "auto_${UUID.randomUUID()}",
                            plane = AuthzPlane.Admin,
                            method = "automation.upsert",
                            idempotencyKey = "idem-${newRule.id}",
                            paramsJson = """{"id":"${escapeJson(newRule.id)}","trigger":"${newRule.triggerKind.name}","actionMode":"${newRule.actionMode.name}"}""",
                        ),
                    )
                }
            },
        )
    }

    if (selectedRule != null) {
        AutomationDetailSheet(
            rule = selectedRule,
            runState = runState,
            onDismiss = {
                selectedRuleId = null
                runState = DawnButtonState.Idle
            },
            onToggle = { enabled -> toggleRule(selectedRule, enabled) },
            onRunNow = {
                runState = DawnButtonState.Loading()
                scope.launch {
                    rpcClient?.call(
                        CoreRpcRequest(
                            requestId = "once_${UUID.randomUUID()}",
                            plane = AuthzPlane.Admin,
                            method = "automation.trigger_once",
                            idempotencyKey = "idem-once-${selectedRule.id}-${System.currentTimeMillis()}",
                            paramsJson = """{"id":"${escapeJson(selectedRule.id)}"}""",
                        ),
                    )
                    rules = rules.map {
                        if (it.id == selectedRule.id) {
                            it.copy(
                                lastRunLabel = completedLabel,
                                enabled = if (it.triggerKind == AutomationTriggerKind.Once) false else it.enabled,
                            )
                        } else {
                            it
                        }
                    }
                    runState = DawnButtonState.Success(runDoneLabel)
                }
            },
        )
    }
}

@Composable
private fun AutomationRuleRow(
    rule: AutomationRuleModel,
    showDivider: Boolean,
    onToggle: (Boolean) -> Unit,
    onClick: () -> Unit,
) {
    val actionLabel = actionModeLabel(rule.actionMode)
    val nextRun = formatNextRunLabel(rule.triggerKind, rule.expression)
    val scheduleSummary = formatScheduleSummary(rule.triggerKind, rule.expression)
    val subtitle = if (rule.enabled) {
        stringResource(R.string.auto_row_subtitle, nextRun, actionLabel)
    } else {
        stringResource(R.string.auto_next_paused, scheduleSummary)
    }

    DawnListRow(
        title = rule.name,
        subtitle = subtitle,
        showDivider = showDivider,
        dividerStartIndent = 48.dp,
        onClick = onClick,
        leading = {
            Icon(
                imageVector = triggerIcon(rule.triggerKind),
                contentDescription = null,
                tint = if (rule.enabled) DawnPalette.textSecondary() else DawnPalette.textMuted(),
                modifier = Modifier.size(20.dp),
            )
        },
        trailing = {
            DawnPillSwitch(
                checked = rule.enabled,
                contentDescription = rule.name,
                onCheckedChange = onToggle,
            )
        },
    )
}

@Composable
private fun DawnFloatingAddButton(
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDark = DawnPalette.isDark()
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) DawnMotion.PRESS_SCALE_PRIMARY else 1f,
        animationSpec = DawnMotion.pressScaleSpec(),
        label = "auto_fab_scale",
    )

    val shadowModifier = if (isDark) {
        Modifier
    } else {
        Modifier.shadow(
            elevation = 6.dp,
            shape = CircleShape,
            ambientColor = Color.Black.copy(alpha = 0.14f),
            spotColor = Color.Black.copy(alpha = 0.20f),
        )
    }

    Surface(
        shape = CircleShape,
        color = DawnPalette.actionCircleBg(),
        border = null,
        tonalElevation = 0.dp,
        modifier = modifier
            .size(56.dp)
            .scale(scale)
            .then(shadowModifier)
            .clip(CircleShape)
            .semantics { this.contentDescription = contentDescription }
            .clickable(
                role = Role.Button,
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            ),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = Icons.Rounded.Add,
                contentDescription = null,
                tint = DawnPalette.actionCircleFg(),
                modifier = Modifier.size(26.dp),
            )
        }
    }
}

@Composable
private fun DawnPillSwitch(
    checked: Boolean,
    contentDescription: String,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val activeTrack = DawnPalette.actionCircleBg()
    val activeThumb = DawnPalette.actionCircleFg()
    val trackColor by animateColorAsState(
        targetValue = if (checked) activeTrack else DawnPalette.switchTrackOff(),
        animationSpec = tween(DawnMotion.BANNER_ENTER_MS, easing = DawnMotion.CrispOut),
        label = "auto_sw_track",
    )
    val thumbColor by animateColorAsState(
        targetValue = if (checked) activeThumb else Color.White,
        animationSpec = tween(DawnMotion.BANNER_ENTER_MS, easing = DawnMotion.CrispOut),
        label = "auto_sw_thumb_color",
    )
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) 20.dp else 2.dp,
        animationSpec = DawnMotion.switchThumbSpec(),
        label = "auto_sw_thumb",
    )

    Box(
        modifier = modifier
            .size(width = 44.dp, height = 26.dp)
            .clip(CircleShape)
            .background(trackColor.copy(alpha = if (enabled) 1f else 0.5f))
            .semantics { this.contentDescription = contentDescription }
            .clickable(enabled = enabled, role = Role.Switch) { onCheckedChange(!checked) },
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            modifier = Modifier
                .offset(x = thumbOffset)
                .size(22.dp)
                .clip(CircleShape)
                .background(thumbColor),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CreateAutomationSheet(
    onDismiss: () -> Unit,
    onSave: (AutomationRuleModel) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val triggerCron = stringResource(R.string.auto_trigger_cron)
    val triggerOnce = stringResource(R.string.auto_trigger_once)
    val triggerEvent = stringResource(R.string.auto_trigger_event)
    val actionNotify = stringResource(R.string.auto_action_notify)
    val actionScript = stringResource(R.string.auto_action_script)
    val actionScriptNotify = stringResource(R.string.auto_action_script_notify)
    val savedLabel = stringResource(R.string.auto_saved_done)
    val validationError = stringResource(R.string.auto_validation_error)
    val validationMinutesError = stringResource(R.string.auto_validation_minutes_error)

    var name by remember { mutableStateOf("") }
    var triggerKind by remember { mutableStateOf(AutomationTriggerKind.Cron) }
    var expression by remember { mutableStateOf("0 9 * * *") }
    var showCustomSchedule by remember { mutableStateOf(false) }
    var actionMode by remember { mutableStateOf(AutomationActionMode.NotifyModel) }
    var payload by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var saveState by remember { mutableStateOf<DawnButtonState>(DawnButtonState.Idle) }

    val previewNextRun = formatNextRunLabel(triggerKind, expression)

    DawnBottomSheet(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.auto_sheet_create_title),
        subtitle = stringResource(R.string.auto_sheet_create_subtitle),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = DawnSpacing.screenH, vertical = DawnSpacing.md),
            verticalArrangement = Arrangement.spacedBy(DawnSpacing.md),
        ) {
            DawnTextField(
                value = name,
                onValueChange = {
                    name = it
                    errorMsg = null
                    saveState = DawnButtonState.Idle
                },
                label = stringResource(R.string.auto_name_label),
                placeholder = stringResource(R.string.auto_name_placeholder),
                modifier = Modifier.fillMaxWidth(),
            )

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.auto_trigger_label),
                    style = DawnTextStyles.fieldLabel,
                    color = DawnPalette.textSecondary(),
                )
                DawnSegmentedControl(
                    options = AutomationTriggerKind.entries,
                    selected = triggerKind,
                    labelOf = { kind ->
                        when (kind) {
                            AutomationTriggerKind.Cron -> triggerCron
                            AutomationTriggerKind.Once -> triggerOnce
                            AutomationTriggerKind.Event -> triggerEvent
                        }
                    },
                    onSelect = { next ->
                        triggerKind = next
                        errorMsg = null
                        saveState = DawnButtonState.Idle
                        expression = when (next) {
                            AutomationTriggerKind.Cron -> "0 9 * * *"
                            AutomationTriggerKind.Once -> "15"
                            AutomationTriggerKind.Event -> "worker.completed"
                        }
                    },
                )
            }

            val presets = when (triggerKind) {
                AutomationTriggerKind.Cron -> CronPresets
                AutomationTriggerKind.Once -> OncePresets
                AutomationTriggerKind.Event -> EventPresets
            }
            val presetLabels = presets.map { it.expression to stringResource(it.labelRes) }
            DawnScrollableChipRow(
                options = presetLabels,
                selected = presetLabels.find { it.first == expression.trim() },
                labelOf = { it.second },
                onSelect = { choice ->
                    expression = choice.first
                    errorMsg = null
                    saveState = DawnButtonState.Idle
                },
                useAccentSelection = true,
                contentPadding = PaddingValues(0.dp),
            )

            when (triggerKind) {
                AutomationTriggerKind.Cron -> {
                    DawnProcessToggleRow(
                        label = stringResource(R.string.auto_custom_schedule_toggle),
                        expanded = showCustomSchedule,
                        onToggle = { showCustomSchedule = !showCustomSchedule },
                        leadingIcon = Icons.Outlined.Tune,
                    ) {
                        DawnTextField(
                            value = expression,
                            onValueChange = {
                                expression = it
                                errorMsg = null
                                saveState = DawnButtonState.Idle
                            },
                            label = stringResource(R.string.auto_expr_cron_label),
                            supportingText = formatScheduleSummary(AutomationTriggerKind.Cron, expression),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                AutomationTriggerKind.Once -> {
                    DawnTextField(
                        value = expression,
                        onValueChange = { next ->
                            expression = next.filter { it.isDigit() }
                            errorMsg = null
                            saveState = DawnButtonState.Idle
                        },
                        label = stringResource(R.string.auto_expr_once_label),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                AutomationTriggerKind.Event -> {
                    DawnTextField(
                        value = expression,
                        onValueChange = {
                            expression = it
                            errorMsg = null
                            saveState = DawnButtonState.Idle
                        },
                        label = stringResource(R.string.auto_expr_event_label),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.auto_action_label),
                    style = DawnTextStyles.fieldLabel,
                    color = DawnPalette.textSecondary(),
                )
                DawnSegmentedControl(
                    options = AutomationActionMode.entries,
                    selected = actionMode,
                    labelOf = { mode ->
                        when (mode) {
                            AutomationActionMode.NotifyModel -> actionNotify
                            AutomationActionMode.RunScript -> actionScript
                            AutomationActionMode.ScriptThenNotify -> actionScriptNotify
                        }
                    },
                    onSelect = { actionMode = it },
                )
            }

            DawnTextField(
                value = payload,
                onValueChange = { payload = it },
                label = stringResource(R.string.auto_payload_label),
                placeholder = stringResource(R.string.auto_payload_placeholder),
                modifier = Modifier.fillMaxWidth(),
            )

            Surface(
                color = DawnPalette.bgSurfaceSubtle(),
                shape = RoundedCornerShape(DawnCorners.banner),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = stringResource(R.string.auto_preview_label, previewNextRun),
                    style = DawnTextStyles.inlineBanner,
                    color = DawnPalette.textSecondary(),
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                )
            }

            DawnInlineErrorBanner(message = errorMsg, onDismiss = { errorMsg = null })

            DawnActionButton(
                text = stringResource(R.string.auto_save_action),
                icon = Icons.Outlined.Schedule,
                state = saveState,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    val trimmedName = name.trim()
                    val trimmedExpr = expression.trim()
                    if (trimmedName.isEmpty() || trimmedExpr.isEmpty()) {
                        errorMsg = validationError
                        saveState = DawnButtonState.Error()
                        return@DawnActionButton
                    }
                    if (triggerKind == AutomationTriggerKind.Once) {
                        val minutes = trimmedExpr.toIntOrNull()
                        if (minutes == null || minutes <= 0) {
                            errorMsg = validationMinutesError
                            saveState = DawnButtonState.Error()
                            return@DawnActionButton
                        }
                    }
                    val newRule = AutomationRuleModel(
                        id = "auto_${UUID.randomUUID()}",
                        name = trimmedName,
                        triggerKind = triggerKind,
                        expression = trimmedExpr,
                        actionMode = actionMode,
                        payload = payload.trim(),
                        nextWakeupPreview = previewNextRun,
                    )
                    onSave(newRule)
                    saveState = DawnButtonState.Success(savedLabel)
                    scope.launch {
                        delay(280)
                        onDismiss()
                    }
                },
            )

            Spacer(modifier = Modifier.height(DawnSpacing.xs))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AutomationDetailSheet(
    rule: AutomationRuleModel,
    runState: DawnButtonState,
    onDismiss: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onRunNow: () -> Unit,
) {
    val idleLabel = stringResource(R.string.auto_history_idle)
    val scheduleSummary = formatScheduleSummary(rule.triggerKind, rule.expression)
    val nextRunLabel = if (rule.enabled) {
        formatNextRunLabel(rule.triggerKind, rule.expression)
    } else {
        stringResource(R.string.auto_status_paused)
    }

    DawnBottomSheet(
        onDismissRequest = onDismiss,
        title = rule.name,
        subtitle = stringResource(R.string.auto_sheet_detail_title),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = DawnSpacing.screenH, vertical = DawnSpacing.md),
            verticalArrangement = Arrangement.spacedBy(DawnSpacing.md),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(DawnSpacing.sm),
            ) {
                DawnStatusBadge(
                    text = stringResource(
                        if (rule.enabled) R.string.auto_status_active else R.string.auto_status_paused,
                    ),
                    tone = if (rule.enabled) DawnBadgeTone.Success else DawnBadgeTone.Neutral,
                )
                DawnStatusBadge(
                    text = actionModeLabel(rule.actionMode),
                    tone = DawnBadgeTone.Neutral,
                )
            }

            DawnSectionGroup {
                DawnListRow(
                    title = stringResource(R.string.auto_schedule_label),
                    subtitle = scheduleSummary,
                    showDivider = true,
                )
                DawnListRow(
                    title = stringResource(R.string.auto_next_run_label),
                    subtitle = nextRunLabel,
                    showDivider = true,
                )
                DawnListRow(
                    title = stringResource(R.string.auto_history_label),
                    subtitle = rule.lastRunLabel ?: idleLabel,
                    showDivider = rule.payload.isNotBlank(),
                )
                if (rule.payload.isNotBlank()) {
                    DawnListRow(
                        title = stringResource(R.string.auto_payload_label),
                        subtitle = rule.payload,
                        showDivider = false,
                    )
                }
            }

            DawnSectionGroup {
                Box(modifier = Modifier.padding(horizontal = DawnSpacing.lg, vertical = DawnSpacing.sm)) {
                    DawnSwitchRow(
                        title = stringResource(R.string.auto_toggle_label),
                        checked = rule.enabled,
                        onCheckedChange = onToggle,
                    )
                }
            }

            DawnActionButton(
                text = stringResource(R.string.auto_run_once_action),
                icon = Icons.Outlined.PlayArrow,
                state = runState,
                modifier = Modifier.fillMaxWidth(),
                onClick = onRunNow,
            )

            Spacer(modifier = Modifier.height(DawnSpacing.xs))
        }
    }
}

private fun triggerIcon(kind: AutomationTriggerKind): ImageVector = when (kind) {
    AutomationTriggerKind.Cron -> Icons.Outlined.Schedule
    AutomationTriggerKind.Once -> Icons.Outlined.Timer
    AutomationTriggerKind.Event -> Icons.Outlined.Bolt
}

@Composable
private fun actionModeLabel(mode: AutomationActionMode): String = stringResource(
    when (mode) {
        AutomationActionMode.NotifyModel -> R.string.auto_action_notify
        AutomationActionMode.RunScript -> R.string.auto_action_script
        AutomationActionMode.ScriptThenNotify -> R.string.auto_action_script_notify
    },
)

@Composable
private fun weekdayLabel(dayOfWeek: DayOfWeek): String = stringResource(
    when (dayOfWeek) {
        DayOfWeek.MONDAY -> R.string.auto_weekday_1
        DayOfWeek.TUESDAY -> R.string.auto_weekday_2
        DayOfWeek.WEDNESDAY -> R.string.auto_weekday_3
        DayOfWeek.THURSDAY -> R.string.auto_weekday_4
        DayOfWeek.FRIDAY -> R.string.auto_weekday_5
        DayOfWeek.SATURDAY -> R.string.auto_weekday_6
        DayOfWeek.SUNDAY -> R.string.auto_weekday_7
    },
)

@Composable
private fun eventTopicLabel(topic: String): String = when (topic.trim()) {
    "worker.completed", "item.done" -> stringResource(R.string.auto_preset_event_task)
    "repo.updated" -> stringResource(R.string.auto_preset_event_repo)
    else -> topic.trim()
}

@Composable
private fun eventDescription(topic: String): String {
    val clause = when (topic.trim()) {
        "worker.completed", "item.done" -> stringResource(R.string.auto_fmt_event_task)
        "repo.updated" -> stringResource(R.string.auto_fmt_event_repo)
        else -> stringResource(R.string.auto_fmt_event_custom, topic.trim().ifEmpty { "event" })
    }
    return stringResource(R.string.auto_fmt_event, clause)
}

@Composable
private fun formatScheduleSummary(
    triggerKind: AutomationTriggerKind,
    expression: String,
): String {
    val trimmed = expression.trim()
    return when (triggerKind) {
        AutomationTriggerKind.Once -> {
            val minutes = trimmed.toIntOrNull()?.coerceAtLeast(1) ?: 15
            stringResource(R.string.auto_fmt_in_min, minutes)
        }

        AutomationTriggerKind.Event -> eventDescription(trimmed)

        AutomationTriggerKind.Cron -> {
            when (val parsed = parseSimpleCron(trimmed)) {
                is SimpleCron.EveryMinutes -> stringResource(R.string.auto_fmt_every_min, parsed.interval)
                is SimpleCron.EveryHours -> stringResource(R.string.auto_fmt_every_n_hours, parsed.interval)
                is SimpleCron.Hourly -> {
                    if (parsed.minute == 0) {
                        stringResource(R.string.auto_fmt_every_hour)
                    } else {
                        stringResource(R.string.auto_fmt_every_hour_at, parsed.minute.toString().padStart(2, '0'))
                    }
                }

                is SimpleCron.Daily -> stringResource(R.string.auto_fmt_daily, parsed.time.format(HourMinuteFormatter))
                is SimpleCron.Weekdays -> stringResource(R.string.auto_fmt_weekdays, parsed.time.format(HourMinuteFormatter))
                is SimpleCron.Weekends -> stringResource(R.string.auto_fmt_weekends, parsed.time.format(HourMinuteFormatter))
                is SimpleCron.Weekly -> stringResource(
                    R.string.auto_fmt_weekly,
                    weekdayLabel(parsed.dayOfWeek),
                    parsed.time.format(HourMinuteFormatter),
                )

                SimpleCron.Custom -> stringResource(R.string.auto_fmt_custom_schedule)
            }
        }
    }
}

@Composable
private fun formatNextRunLabel(
    triggerKind: AutomationTriggerKind,
    expression: String,
): String {
    val trimmed = expression.trim()
    val now = remember { LocalDateTime.now() }
    return when (triggerKind) {
        AutomationTriggerKind.Once -> {
            val minutes = trimmed.toIntOrNull()?.coerceAtLeast(1) ?: 15
            val target = now.plusMinutes(minutes.toLong())
            val timeStr = target.toLocalTime().format(HourMinuteFormatter)
            stringResource(R.string.auto_fmt_in_min_at, timeStr, minutes)
        }

        AutomationTriggerKind.Event -> eventTopicLabel(trimmed).ifBlank {
            stringResource(R.string.auto_fmt_custom_schedule)
        }

        AutomationTriggerKind.Cron -> {
            when (val parsed = parseSimpleCron(trimmed)) {
                is SimpleCron.EveryMinutes -> stringResource(R.string.auto_fmt_in_min, parsed.interval)
                is SimpleCron.EveryHours -> stringResource(R.string.auto_fmt_in_hours, parsed.interval)
                is SimpleCron.Hourly -> {
                    val candidate = now.withMinute(parsed.minute).withSecond(0).withNano(0)
                    val next = if (candidate.isAfter(now)) candidate else candidate.plusHours(1)
                    formatRelativeDateTime(now, next)
                }

                is SimpleCron.Daily -> {
                    val candidate = LocalDateTime.of(now.toLocalDate(), parsed.time)
                    val next = if (candidate.isAfter(now)) candidate else candidate.plusDays(1)
                    formatRelativeDateTime(now, next)
                }

                is SimpleCron.Weekdays -> {
                    val next = nextMatchingDay(now, parsed.time) {
                        it != DayOfWeek.SATURDAY && it != DayOfWeek.SUNDAY
                    }
                    formatRelativeDateTime(now, next)
                }

                is SimpleCron.Weekends -> {
                    val next = nextMatchingDay(now, parsed.time) {
                        it == DayOfWeek.SATURDAY || it == DayOfWeek.SUNDAY
                    }
                    formatRelativeDateTime(now, next)
                }

                is SimpleCron.Weekly -> {
                    val next = nextMatchingDay(now, parsed.time) { it == parsed.dayOfWeek }
                    formatRelativeDateTime(now, next)
                }

                SimpleCron.Custom -> stringResource(R.string.auto_fmt_custom_schedule)
            }
        }
    }
}

@Composable
private fun formatRelativeDateTime(now: LocalDateTime, target: LocalDateTime): String {
    val timeText = target.toLocalTime().format(HourMinuteFormatter)
    return when (target.toLocalDate()) {
        now.toLocalDate() -> stringResource(R.string.auto_time_today, timeText)
        now.toLocalDate().plusDays(1) -> stringResource(R.string.auto_time_tomorrow, timeText)
        else -> stringResource(R.string.auto_time_weekday, weekdayLabel(target.dayOfWeek), timeText)
    }
}

private fun nextMatchingDay(
    now: LocalDateTime,
    time: LocalTime,
    predicate: (DayOfWeek) -> Boolean,
): LocalDateTime {
    var date = now.toLocalDate()
    repeat(8) { offset ->
        val candidate = LocalDateTime.of(date, time)
        if (predicate(date.dayOfWeek) && (offset > 0 || candidate.isAfter(now))) {
            return candidate
        }
        date = date.plusDays(1)
    }
    return LocalDateTime.of(now.toLocalDate().plusDays(1), time)
}

private sealed interface SimpleCron {
    data class EveryMinutes(val interval: Int) : SimpleCron
    data class EveryHours(val interval: Int) : SimpleCron
    data class Hourly(val minute: Int) : SimpleCron
    data class Daily(val time: LocalTime) : SimpleCron
    data class Weekdays(val time: LocalTime) : SimpleCron
    data class Weekends(val time: LocalTime) : SimpleCron
    data class Weekly(val dayOfWeek: DayOfWeek, val time: LocalTime) : SimpleCron
    data object Custom : SimpleCron
}

private fun parseSimpleCron(expr: String): SimpleCron {
    val parts = expr.trim().split(Regex("\\s+"))
    if (parts.size != 5) return SimpleCron.Custom
    val (minField, hourField, domField, monthField, dowField) = parts

    if (minField.startsWith("*/") && hourField == "*" && domField == "*" && monthField == "*" && dowField == "*") {
        val interval = minField.removePrefix("*/").toIntOrNull()
        if (interval != null && interval in 1..59) return SimpleCron.EveryMinutes(interval)
    }

    val minute = minField.toIntOrNull() ?: return SimpleCron.Custom
    if (minute !in 0..59) return SimpleCron.Custom

    if (hourField.startsWith("*/") && domField == "*" && monthField == "*" && dowField == "*") {
        val interval = hourField.removePrefix("*/").toIntOrNull()
        if (interval != null && interval in 1..23) return SimpleCron.EveryHours(interval)
    }

    if (hourField == "*" && domField == "*" && monthField == "*" && dowField == "*") {
        return SimpleCron.Hourly(minute)
    }

    val hour = hourField.toIntOrNull() ?: return SimpleCron.Custom
    if (hour !in 0..23 || domField != "*" || monthField != "*") return SimpleCron.Custom
    val time = LocalTime.of(hour, minute)

    return when (dowField) {
        "*" -> SimpleCron.Daily(time)
        "1-5" -> SimpleCron.Weekdays(time)
        "0,6", "6,0", "6,7", "7,6" -> SimpleCron.Weekends(time)
        else -> {
            val day = parseDayOfWeek(dowField)
            if (day != null) SimpleCron.Weekly(day, time) else SimpleCron.Custom
        }
    }
}

private fun parseDayOfWeek(field: String): DayOfWeek? = when (field) {
    "0", "7" -> DayOfWeek.SUNDAY
    "1" -> DayOfWeek.MONDAY
    "2" -> DayOfWeek.TUESDAY
    "3" -> DayOfWeek.WEDNESDAY
    "4" -> DayOfWeek.THURSDAY
    "5" -> DayOfWeek.FRIDAY
    "6" -> DayOfWeek.SATURDAY
    else -> null
}

private fun escapeJson(raw: String): String = buildString(raw.length) {
    for (ch in raw) {
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(ch)
        }
    }
}
