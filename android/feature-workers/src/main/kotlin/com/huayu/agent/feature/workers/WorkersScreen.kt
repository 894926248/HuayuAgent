package com.huayu.agent.feature.workers

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.huayu.agent.bridge.contracts.AuthzPlane
import com.huayu.agent.bridge.contracts.CoreRpcClient
import com.huayu.agent.bridge.contracts.CoreRpcRequest
import com.huayu.agent.design.DawnBottomSheet
import com.huayu.agent.design.DawnCorners
import com.huayu.agent.design.DawnDestructiveButton
import com.huayu.agent.design.DawnDialog
import com.huayu.agent.design.DawnIconBadge
import com.huayu.agent.design.DawnMotion
import com.huayu.agent.design.DawnPalette
import com.huayu.agent.design.DawnTextStyles
import java.util.UUID
import kotlinx.coroutines.launch

enum class WorkerRunState {
    Spawning,
    Running,
    WaitingParent,
    Stopping,
    Completed,
    Failed,
    Cancelled,
}

@Immutable
data class WorkerCardModel(
    val id: String,
    val name: String,
    val role: String,
    val state: WorkerRunState,
    val summary: String,
    val contextTrace: String,
) {
    val compactSummary: String
        get() = if (summary.length <= MAX_SUMMARY_CHARS) summary else summary.take(MAX_SUMMARY_CHARS)

    val isActive: Boolean
        get() = state == WorkerRunState.Spawning ||
            state == WorkerRunState.Running ||
            state == WorkerRunState.WaitingParent ||
            state == WorkerRunState.Stopping

    companion object {
        const val MAX_SUMMARY_CHARS: Int = 150
    }
}

@Immutable
data class BotTimelineMessage(
    val id: String,
    val sender: String,
    val recipient: String,
    val timeLabel: String,
    val body: String,
)

/**
 * Orca-style minimal subagent view: collapsible `Running ^` bar, status badges,
 * `<=150`-char summary cards, detail drawer, and multi-bot message timeline.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkersScreen(
    rpcClient: CoreRpcClient? = null,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val w1Name = stringResource(R.string.workers_sample_1_name)
    val w1Role = stringResource(R.string.workers_sample_1_role)
    val w1Summary = stringResource(R.string.workers_sample_1_summary)
    val w2Name = stringResource(R.string.workers_sample_2_name)
    val w2Role = stringResource(R.string.workers_sample_2_role)
    val w2Summary = stringResource(R.string.workers_sample_2_summary)
    val msg1 = stringResource(R.string.workers_sample_msg_1)
    val msg2 = stringResource(R.string.workers_sample_msg_2)

    var barExpanded by remember { mutableStateOf(true) }
    var workers by remember {
        mutableStateOf(
            listOf(
                WorkerCardModel(
                    id = "wk_ui",
                    name = w1Name,
                    role = w1Role,
                    state = WorkerRunState.Running,
                    summary = w1Summary,
                    contextTrace = "scope=chat_main · budget=150chars · DawnUI",
                ),
                WorkerCardModel(
                    id = "wk_ci",
                    name = w2Name,
                    role = w2Role,
                    state = WorkerRunState.WaitingParent,
                    summary = w2Summary,
                    contextTrace = "scope=ci_gate · gates=4/4",
                ),
            ),
        )
    }
    val timeline = remember {
        listOf(
            BotTimelineMessage("m1", w1Name, "coordinator", "01:28", msg1),
            BotTimelineMessage("m2", w2Name, "coordinator", "01:29", msg2),
        )
    }

    var inspectedWorker by remember { mutableStateOf<WorkerCardModel?>(null) }
    var pendingCancelWorker by remember { mutableStateOf<WorkerCardModel?>(null) }
    val activeCount = workers.count { it.isActive }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(DawnPalette.current().surfaceLayer1)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column {
            Text(
                text = stringResource(R.string.workers_title),
                style = DawnTextStyles.appBarTitle,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(R.string.workers_subtitle),
                style = DawnTextStyles.caption,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // Orca-style minimal collapsible Running ^ bar
        Surface(
            color = DawnPalette.cardBg(),
            shape = RoundedCornerShape(DawnCorners.card),
            border = BorderStroke(0.75.dp, DawnPalette.hairline()),
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(DawnCorners.card))
                .clickable(role = Role.Button) { barExpanded = !barExpanded },
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (activeCount > 0) DawnPalette.accent() else DawnPalette.success()),
                )
                Text(
                    text = if (activeCount > 0) {
                        stringResource(R.string.workers_bar_running, activeCount)
                    } else {
                        stringResource(R.string.workers_bar_idle)
                    },
                    style = DawnTextStyles.controlLabel,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = if (barExpanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = stringResource(
                        if (barExpanded) R.string.workers_bar_collapse else R.string.workers_bar_expand,
                    ),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        AnimatedVisibility(
            visible = barExpanded,
            enter = expandVertically(tween(DawnMotion.BANNER_ENTER_MS)) + fadeIn(),
            exit = shrinkVertically(tween(DawnMotion.BANNER_EXIT_MS)) + fadeOut(),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                workers.forEach { worker ->
                    Surface(
                        color = DawnPalette.cardBg(),
                        shape = RoundedCornerShape(DawnCorners.card),
                        border = BorderStroke(0.75.dp, DawnPalette.hairline()),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(DawnCorners.card))
                            .clickable { inspectedWorker = worker },
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                DawnIconBadge(icon = Icons.Outlined.Hub)
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = worker.name,
                                        style = DawnTextStyles.controlLabel,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = worker.role,
                                        style = DawnTextStyles.caption,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                WorkerStateBadge(worker.state)
                            }
                            Text(
                                text = worker.compactSummary,
                                style = DawnTextStyles.body,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(2.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Forum,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = stringResource(R.string.workers_timeline_title),
                style = DawnTextStyles.dialogTitle,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(vertical = 2.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(timeline, key = { it.id }) { msg ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(DawnCorners.card))
                        .background(DawnPalette.cardBg())
                        .border(0.75.dp, DawnPalette.hairline(), RoundedCornerShape(DawnCorners.card))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = msg.timeLabel,
                        style = DawnTextStyles.mono,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "${msg.sender} -> ${msg.recipient}",
                            style = DawnTextStyles.fieldLabel,
                            color = DawnPalette.accent(),
                        )
                        Text(
                            text = msg.body,
                            style = DawnTextStyles.body,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
    }

    inspectedWorker?.let { worker ->
        DawnBottomSheet(
            onDismissRequest = { inspectedWorker = null },
            title = stringResource(R.string.workers_detail_title),
            subtitle = worker.name,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.workers_detail_role, worker.role),
                        style = DawnTextStyles.controlLabelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    WorkerStateBadge(worker.state)
                }
                Text(
                    text = stringResource(R.string.workers_detail_summary_label),
                    style = DawnTextStyles.fieldLabel,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = worker.compactSummary,
                    style = DawnTextStyles.body,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Surface(
                    color = DawnPalette.trackBg(),
                    shape = RoundedCornerShape(DawnCorners.control),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = worker.contextTrace,
                        style = DawnTextStyles.mono,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(10.dp),
                    )
                }
                if (worker.isActive) {
                    DawnDestructiveButton(
                        text = stringResource(R.string.workers_action_cancel),
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { pendingCancelWorker = worker },
                    )
                }
            }
        }
    }

    pendingCancelWorker?.let { target ->
        DawnDialog(
            onDismissRequest = { pendingCancelWorker = null },
            title = stringResource(R.string.workers_cancel_dialog_title),
            confirmLabel = stringResource(R.string.workers_cancel_confirm),
            destructive = true,
            onConfirm = {
                scope.launch {
                    rpcClient?.call(
                        CoreRpcRequest(
                            requestId = "wk_cancel_${UUID.randomUUID()}",
                            plane = AuthzPlane.Data,
                            method = "worker.cancel",
                            paramsJson = """{"workerId":"${target.id}"}""",
                        ),
                    )
                }
                workers = workers.map {
                    if (it.id == target.id) it.copy(state = WorkerRunState.Cancelled) else it
                }
                inspectedWorker = null
                pendingCancelWorker = null
            },
        ) {
            Text(
                text = stringResource(R.string.workers_cancel_dialog_body),
                style = DawnTextStyles.body,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun WorkerStateBadge(state: WorkerRunState) {
    val label = when (state) {
        WorkerRunState.Spawning -> stringResource(R.string.workers_state_spawning)
        WorkerRunState.Running -> stringResource(R.string.workers_state_running)
        WorkerRunState.WaitingParent -> stringResource(R.string.workers_state_waiting)
        WorkerRunState.Stopping -> stringResource(R.string.workers_state_stopping)
        WorkerRunState.Completed -> stringResource(R.string.workers_state_completed)
        WorkerRunState.Failed -> stringResource(R.string.workers_state_failed)
        WorkerRunState.Cancelled -> stringResource(R.string.workers_state_cancelled)
    }
    val fg = when (state) {
        WorkerRunState.Completed -> DawnPalette.success()
        WorkerRunState.Failed -> DawnPalette.errorFg()
        WorkerRunState.WaitingParent, WorkerRunState.Stopping -> DawnPalette.warning()
        WorkerRunState.Cancelled -> MaterialTheme.colorScheme.onSurfaceVariant
        WorkerRunState.Spawning, WorkerRunState.Running -> DawnPalette.accent()
    }
    val bg = when (state) {
        WorkerRunState.Completed -> DawnPalette.successSoft()
        WorkerRunState.Failed -> DawnPalette.errorBg()
        WorkerRunState.WaitingParent, WorkerRunState.Stopping -> DawnPalette.warningSoft()
        WorkerRunState.Cancelled -> DawnPalette.trackBg()
        WorkerRunState.Spawning, WorkerRunState.Running -> DawnPalette.accentSoft()
    }
    Surface(
        color = bg,
        shape = RoundedCornerShape(DawnCorners.chip),
    ) {
        Text(
            text = label,
            style = DawnTextStyles.fieldLabel,
            color = fg,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}
