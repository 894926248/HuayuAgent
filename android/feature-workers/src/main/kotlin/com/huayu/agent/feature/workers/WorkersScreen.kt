package com.huayu.agent.feature.workers

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.huayu.agent.bridge.contracts.AuthzPlane
import com.huayu.agent.bridge.contracts.CoreRpcClient
import com.huayu.agent.bridge.contracts.CoreRpcRequest
import com.huayu.agent.design.DawnBadgeTone
import com.huayu.agent.design.DawnBottomSheet
import com.huayu.agent.design.DawnCorners
import com.huayu.agent.design.DawnDestructiveButton
import com.huayu.agent.design.DawnDialog
import com.huayu.agent.design.DawnGroupDivider
import com.huayu.agent.design.DawnIconBadge
import com.huayu.agent.design.DawnListRow
import com.huayu.agent.design.DawnPalette
import com.huayu.agent.design.DawnProcessToggleRow
import com.huayu.agent.design.DawnSectionGroup
import com.huayu.agent.design.DawnSpacing
import com.huayu.agent.design.DawnStatusBadge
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
 * Minimalist borderless subagent view aligned with WorkBuddy mobile:
 * collapsible process toggle bar (collapsed by default), grouped worker list rows,
 * detail bottom sheet, and vertical-line update timeline.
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
    val w1Context = stringResource(R.string.workers_sample_1_context)
    val w2Name = stringResource(R.string.workers_sample_2_name)
    val w2Role = stringResource(R.string.workers_sample_2_role)
    val w2Summary = stringResource(R.string.workers_sample_2_summary)
    val w2Context = stringResource(R.string.workers_sample_2_context)
    val recipientMain = stringResource(R.string.workers_recipient_main)
    val msg1 = stringResource(R.string.workers_sample_msg_1)
    val msg2 = stringResource(R.string.workers_sample_msg_2)

    var barExpanded by remember { mutableStateOf(false) }
    var workerStates by remember {
        mutableStateOf(
            mapOf(
                "wk_ui" to WorkerRunState.Running,
                "wk_ci" to WorkerRunState.WaitingParent,
            ),
        )
    }

    val workers = remember(
        w1Name,
        w1Role,
        w1Summary,
        w1Context,
        w2Name,
        w2Role,
        w2Summary,
        w2Context,
        workerStates,
    ) {
        listOf(
            WorkerCardModel(
                id = "wk_ui",
                name = w1Name,
                role = w1Role,
                state = workerStates["wk_ui"] ?: WorkerRunState.Running,
                summary = w1Summary,
                contextTrace = w1Context,
            ),
            WorkerCardModel(
                id = "wk_ci",
                name = w2Name,
                role = w2Role,
                state = workerStates["wk_ci"] ?: WorkerRunState.WaitingParent,
                summary = w2Summary,
                contextTrace = w2Context,
            ),
        )
    }

    val timeline = remember(w1Name, w2Name, recipientMain, msg1, msg2) {
        listOf(
            BotTimelineMessage("m1", w1Name, recipientMain, "01:28", msg1),
            BotTimelineMessage("m2", w2Name, recipientMain, "01:29", msg2),
        )
    }

    var inspectedWorkerId by remember { mutableStateOf<String?>(null) }
    var pendingCancelWorkerId by remember { mutableStateOf<String?>(null) }
    val inspectedWorker = inspectedWorkerId?.let { id -> workers.firstOrNull { it.id == id } }
    val pendingCancelWorker = pendingCancelWorkerId?.let { id -> workers.firstOrNull { it.id == id } }
    val activeCount = workers.count { it.isActive }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(DawnPalette.bgCanvas()),
        contentPadding = PaddingValues(
            start = DawnSpacing.screenH,
            end = DawnSpacing.screenH,
            top = DawnSpacing.md,
            bottom = DawnSpacing.xl,
        ),
    ) {
        item(key = "process_toggle") {
            DawnProcessToggleRow(
                label = if (activeCount > 0) {
                    stringResource(R.string.workers_bar_running)
                } else {
                    stringResource(R.string.workers_bar_idle)
                },
                count = if (activeCount > 0) activeCount else null,
                isActive = activeCount > 0,
                dotColor = if (activeCount > 0) DawnPalette.accent() else DawnPalette.success(),
                expanded = barExpanded,
                onToggle = { barExpanded = !barExpanded },
            ) {
                DawnSectionGroup(modifier = Modifier.padding(top = DawnSpacing.xs)) {
                    workers.forEachIndexed { index, worker ->
                        DawnListRow(
                            title = worker.name,
                            subtitle = "${worker.role} · ${worker.compactSummary}",
                            leading = {
                                DawnIconBadge(
                                    icon = Icons.Outlined.Hub,
                                    tint = if (worker.isActive) {
                                        DawnPalette.accent()
                                    } else {
                                        DawnPalette.textSecondary()
                                    },
                                    containerColor = if (worker.isActive) {
                                        DawnPalette.accentSoft()
                                    } else {
                                        DawnPalette.bgSurfaceSubtle()
                                    },
                                    cornerRadius = DawnCorners.control,
                                )
                            },
                            trailing = {
                                WorkerStateBadge(worker.state)
                            },
                            showChevron = true,
                            showDivider = index < workers.lastIndex,
                            dividerStartIndent = 62.dp,
                            onClick = { inspectedWorkerId = worker.id },
                        )
                    }
                }
            }
        }

        item(key = "timeline_header") {
            Text(
                text = stringResource(R.string.workers_timeline_title),
                style = DawnTextStyles.sectionHeader,
                color = DawnPalette.textSecondary(),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(
                    start = DawnSpacing.xs,
                    end = DawnSpacing.xs,
                    top = DawnSpacing.lg,
                    bottom = DawnSpacing.md,
                ),
            )
        }

        itemsIndexed(timeline, key = { _, msg -> msg.id }) { index, msg ->
            TimelineRow(
                message = msg,
                isFirst = index == 0,
                isLast = index == timeline.lastIndex,
            )
        }
    }

    inspectedWorker?.let { worker ->
        DawnBottomSheet(
            onDismissRequest = { inspectedWorkerId = null },
            title = worker.name,
            subtitle = worker.role,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = DawnSpacing.screenH, vertical = DawnSpacing.md),
                verticalArrangement = Arrangement.spacedBy(DawnSpacing.md),
            ) {
                DawnSectionGroup {
                    DawnListRow(
                        title = stringResource(R.string.workers_detail_status_label),
                        trailing = { WorkerStateBadge(worker.state) },
                        showDivider = true,
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = DawnSpacing.lg, vertical = DawnSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.workers_detail_summary_label),
                            style = DawnTextStyles.captionText,
                            color = DawnPalette.textSecondary(),
                        )
                        Text(
                            text = worker.compactSummary,
                            style = DawnTextStyles.bodyText,
                            color = DawnPalette.textPrimary(),
                        )
                    }
                    if (worker.contextTrace.isNotBlank()) {
                        DawnGroupDivider()
                        DawnListRow(
                            title = stringResource(R.string.workers_detail_context_label),
                            subtitle = worker.contextTrace,
                        )
                    }
                }
                if (worker.isActive) {
                    DawnDestructiveButton(
                        text = stringResource(R.string.workers_action_cancel),
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { pendingCancelWorkerId = worker.id },
                    )
                }
            }
        }
    }

    pendingCancelWorker?.let { target ->
        DawnDialog(
            onDismissRequest = { pendingCancelWorkerId = null },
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
                workerStates = workerStates + (target.id to WorkerRunState.Cancelled)
                inspectedWorkerId = null
                pendingCancelWorkerId = null
            },
        ) {
            Text(
                text = stringResource(R.string.workers_cancel_dialog_body),
                style = DawnTextStyles.bodyText,
                color = DawnPalette.textSecondary(),
            )
        }
    }
}

@Composable
private fun TimelineRow(
    message: BotTimelineMessage,
    isFirst: Boolean,
    isLast: Boolean,
) {
    val lineColor = DawnPalette.subtleDivider()
    val dotColor = if (isFirst) DawnPalette.accent() else DawnPalette.textMuted().copy(alpha = 0.55f)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .padding(horizontal = DawnSpacing.xs),
        horizontalArrangement = Arrangement.spacedBy(DawnSpacing.md),
    ) {
        Column(
            modifier = Modifier
                .width(12.dp)
                .fillMaxHeight(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier
                    .width(1.5.dp)
                    .height(6.dp)
                    .background(if (isFirst) Color.Transparent else lineColor),
            )
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Box(
                modifier = Modifier
                    .width(1.5.dp)
                    .weight(1f)
                    .background(if (isLast) Color.Transparent else lineColor),
            )
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .padding(bottom = if (isLast) DawnSpacing.sm else DawnSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(DawnSpacing.sm),
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = message.sender,
                        style = DawnTextStyles.compactLabel,
                        color = DawnPalette.textPrimary(),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Text(
                        text = "→",
                        style = DawnTextStyles.captionText,
                        color = DawnPalette.textMuted(),
                    )
                    Text(
                        text = message.recipient,
                        style = DawnTextStyles.captionText,
                        color = DawnPalette.textSecondary(),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = message.timeLabel,
                    style = DawnTextStyles.captionText,
                    color = DawnPalette.textMuted(),
                    maxLines = 1,
                    softWrap = false,
                )
            }
            Text(
                text = message.body,
                style = DawnTextStyles.bodyText,
                color = DawnPalette.textSecondary(),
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
    val tone = when (state) {
        WorkerRunState.Completed -> DawnBadgeTone.Success
        WorkerRunState.Failed -> DawnBadgeTone.Danger
        WorkerRunState.WaitingParent, WorkerRunState.Stopping -> DawnBadgeTone.Warning
        WorkerRunState.Cancelled -> DawnBadgeTone.Neutral
        WorkerRunState.Spawning, WorkerRunState.Running -> DawnBadgeTone.Info
    }
    DawnStatusBadge(text = label, tone = tone)
}
