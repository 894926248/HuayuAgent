package com.huayu.agent.feature.automations

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Alarm
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.huayu.agent.bridge.contracts.AuthzPlane
import com.huayu.agent.bridge.contracts.CoreRpcClient
import com.huayu.agent.bridge.contracts.CoreRpcRequest
import com.huayu.agent.design.DawnActionButton
import com.huayu.agent.design.DawnButtonState
import com.huayu.agent.design.DawnCorners
import com.huayu.agent.design.DawnGhostButton
import com.huayu.agent.design.DawnInlineErrorBanner
import com.huayu.agent.design.DawnPalette
import com.huayu.agent.design.DawnSegmentedControl
import com.huayu.agent.design.DawnSwitchRow
import com.huayu.agent.design.DawnTextField
import com.huayu.agent.design.DawnTextStyles
import java.util.UUID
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

/**
 * Automations editor & rule list supporting `Cron / --once / Event` triggers,
 * `NotifyModel / RunScript / ScriptThenNotify` actions, and next-wakeup preview.
 */
@Composable
fun AutomationsScreen(
    rpcClient: CoreRpcClient? = null,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val sampleName = stringResource(R.string.auto_sample_name)
    val samplePreview = stringResource(R.string.auto_sample_preview)
    val savedLabel = stringResource(R.string.auto_saved_done)
    val completedLabel = stringResource(R.string.auto_history_completed)
    val idleLabel = stringResource(R.string.auto_history_idle)
    val validationError = stringResource(R.string.auto_validation_error)

    val triggerCron = stringResource(R.string.auto_trigger_cron)
    val triggerOnce = stringResource(R.string.auto_trigger_once)
    val triggerEvent = stringResource(R.string.auto_trigger_event)

    val actionNotify = stringResource(R.string.auto_action_notify)
    val actionScript = stringResource(R.string.auto_action_script)
    val actionScriptNotify = stringResource(R.string.auto_action_script_notify)

    var rules by remember {
        mutableStateOf(
            listOf(
                AutomationRuleModel(
                    id = "auto_ci",
                    name = sampleName,
                    triggerKind = AutomationTriggerKind.Cron,
                    expression = "0 9 * * *",
                    actionMode = AutomationActionMode.ScriptThenNotify,
                    payload = "python -B scripts/ci/gate.py",
                    nextWakeupPreview = samplePreview,
                    enabled = true,
                ),
            ),
        )
    }

    var name by remember { mutableStateOf("") }
    var triggerKind by remember { mutableStateOf(AutomationTriggerKind.Cron) }
    var expression by remember { mutableStateOf("0 9 * * *") }
    var actionMode by remember { mutableStateOf(AutomationActionMode.NotifyModel) }
    var payload by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var saveState by remember { mutableStateOf<DawnButtonState>(DawnButtonState.Idle) }

    val previewText = when (triggerKind) {
        AutomationTriggerKind.Once -> stringResource(R.string.auto_preview_once, expression.ifBlank { "15" })
        AutomationTriggerKind.Event -> stringResource(R.string.auto_preview_event, expression.ifBlank { "item.done" })
        AutomationTriggerKind.Cron -> stringResource(R.string.auto_preview_cron, expression.ifBlank { "0 9 * * *" })
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(DawnPalette.current().surfaceLayer1)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column {
            Text(
                text = stringResource(R.string.auto_title),
                style = DawnTextStyles.appBarTitle,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(R.string.auto_subtitle),
                style = DawnTextStyles.caption,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // Editor card
        Surface(
            color = DawnPalette.cardBg(),
            shape = RoundedCornerShape(DawnCorners.card),
            border = BorderStroke(0.75.dp, DawnPalette.hairline()),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                DawnTextField(
                    value = name,
                    onValueChange = { name = it; errorMsg = null; saveState = DawnButtonState.Idle },
                    label = stringResource(R.string.auto_name_label),
                    placeholder = stringResource(R.string.auto_name_placeholder),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = stringResource(R.string.auto_trigger_label),
                    style = DawnTextStyles.fieldLabel,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                    onSelect = {
                        triggerKind = it
                        expression = when (it) {
                            AutomationTriggerKind.Cron -> "0 9 * * *"
                            AutomationTriggerKind.Once -> "15"
                            AutomationTriggerKind.Event -> "worker.completed"
                        }
                    },
                )
                DawnTextField(
                    value = expression,
                    onValueChange = { expression = it; errorMsg = null },
                    label = stringResource(
                        when (triggerKind) {
                            AutomationTriggerKind.Cron -> R.string.auto_expr_cron_label
                            AutomationTriggerKind.Once -> R.string.auto_expr_once_label
                            AutomationTriggerKind.Event -> R.string.auto_expr_event_label
                        },
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = stringResource(R.string.auto_action_label),
                    style = DawnTextStyles.fieldLabel,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                DawnTextField(
                    value = payload,
                    onValueChange = { payload = it },
                    label = stringResource(R.string.auto_payload_label),
                    placeholder = stringResource(R.string.auto_payload_placeholder),
                    modifier = Modifier.fillMaxWidth(),
                )
                Surface(
                    color = DawnPalette.accentSoft(),
                    shape = RoundedCornerShape(DawnCorners.banner),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.auto_preview_label, previewText),
                        style = DawnTextStyles.inlineBanner,
                        color = DawnPalette.accent(),
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    )
                }
                DawnInlineErrorBanner(message = errorMsg, onDismiss = { errorMsg = null })
                DawnActionButton(
                    text = stringResource(R.string.auto_save_action),
                    icon = Icons.Outlined.Schedule,
                    state = saveState,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        if (name.isBlank() || expression.isBlank()) {
                            errorMsg = validationError
                            saveState = DawnButtonState.Error()
                            return@DawnActionButton
                        }
                        val rule = AutomationRuleModel(
                            id = "auto_${UUID.randomUUID()}",
                            name = name.trim(),
                            triggerKind = triggerKind,
                            expression = expression.trim(),
                            actionMode = actionMode,
                            payload = payload.trim(),
                            nextWakeupPreview = previewText,
                        )
                        rules = listOf(rule) + rules
                        scope.launch {
                            rpcClient?.call(
                                CoreRpcRequest(
                                    requestId = "auto_${UUID.randomUUID()}",
                                    plane = AuthzPlane.Admin,
                                    method = "automation.upsert",
                                    idempotencyKey = "idem-${rule.id}",
                                    paramsJson = """{"id":"${rule.id}","trigger":"${rule.triggerKind.name}","actionMode":"${rule.actionMode.name}"}""",
                                ),
                            )
                        }
                        name = ""
                        payload = ""
                        saveState = DawnButtonState.Success(savedLabel)
                    },
                )
            }
        }

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(vertical = 2.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(rules, key = { it.id }) { rule ->
                Surface(
                    color = DawnPalette.cardBg(),
                    shape = RoundedCornerShape(DawnCorners.card),
                    border = BorderStroke(0.75.dp, DawnPalette.hairline()),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        DawnSwitchRow(
                            title = rule.name,
                            subtitle = "${rule.triggerKind.name} (${rule.expression}) · ${rule.actionMode.name}",
                            checked = rule.enabled,
                            leadingIcon = Icons.Outlined.Alarm,
                            onCheckedChange = { enabled ->
                                rules = rules.map { if (it.id == rule.id) it.copy(enabled = enabled) else it }
                                scope.launch {
                                    rpcClient?.call(
                                        CoreRpcRequest(
                                            requestId = "toggle_${UUID.randomUUID()}",
                                            plane = AuthzPlane.Admin,
                                            method = "automation.toggle",
                                            idempotencyKey = "idem-toggle-${rule.id}-$enabled",
                                            paramsJson = """{"id":"${rule.id}","enabled":$enabled}""",
                                        ),
                                    )
                                }
                            },
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.auto_preview_label, rule.nextWakeupPreview),
                                    style = DawnTextStyles.caption,
                                    color = DawnPalette.accent(),
                                )
                                Text(
                                    text = stringResource(R.string.auto_history_label, rule.lastRunLabel ?: idleLabel),
                                    style = DawnTextStyles.caption,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            DawnGhostButton(
                                text = stringResource(R.string.auto_run_once_action),
                                icon = Icons.Outlined.PlayArrow,
                                onClick = {
                                    scope.launch {
                                        rpcClient?.call(
                                            CoreRpcRequest(
                                                requestId = "once_${UUID.randomUUID()}",
                                                plane = AuthzPlane.Admin,
                                                method = "automation.trigger_once",
                                                idempotencyKey = "idem-once-${rule.id}-${System.currentTimeMillis()}",
                                                paramsJson = """{"id":"${rule.id}"}""",
                                            ),
                                        )
                                    }
                                    rules = rules.map {
                                        if (it.id == rule.id) {
                                            it.copy(
                                                lastRunLabel = completedLabel,
                                                enabled = if (it.triggerKind == AutomationTriggerKind.Once) false else it.enabled,
                                            )
                                        } else {
                                            it
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}
