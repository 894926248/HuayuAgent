package com.huayu.agent.feature.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.FactCheck
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.huayu.agent.bridge.contracts.CoreRpcClient
import com.huayu.agent.design.DawnAttachmentTile
import com.huayu.agent.design.DawnBottomSheet
import com.huayu.agent.design.DawnChecklistStatus
import com.huayu.agent.design.DawnComposerCapsule
import com.huayu.agent.design.DawnCorners
import com.huayu.agent.design.DawnEmptyState
import com.huayu.agent.design.DawnInlineErrorBanner
import com.huayu.agent.design.DawnListRow
import com.huayu.agent.design.DawnModelChip
import com.huayu.agent.design.DawnPalette
import com.huayu.agent.design.DawnProcessToggleRow
import com.huayu.agent.design.DawnSectionGroup
import com.huayu.agent.design.DawnSpacing
import com.huayu.agent.design.DawnSwitchRow
import com.huayu.agent.design.DawnTextStyles
import com.huayu.agent.design.DawnToolChecklistCard
import com.huayu.agent.design.DawnToolChecklistItem
import java.util.UUID
import kotlinx.coroutines.launch

/**
 * WorkBuddy-mobile-aligned chat workbench powered exclusively by DawnUI surface primitives.
 * Top bar is owned by `MainActivity` (`DawnFloatingTopBar`); this screen renders only the
 * airy conversation canvas, floating composer capsule, and `+` extension / model / key sheets.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ChatWorkbenchScreen(
    rpcClient: CoreRpcClient? = null,
    modifier: Modifier = Modifier,
) {
    val gateway = remember(rpcClient) { ChatRpcGateway(rpcClient) }
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf(ChatUiState()) }
    val listState = rememberLazyListState()

    val emptyPromptErr = stringResource(R.string.chat_error_empty_prompt)
    val offlineReply = stringResource(R.string.chat_offline_response)
    val deterministicErrTemplate = stringResource(R.string.chat_error_deterministic_4xx)
    val stepSendingLabel = stringResource(R.string.chat_step_sending)
    val stepFailedLabel = stringResource(R.string.chat_step_failed)
    val autoLabel = stringResource(R.string.chat_model_auto)

    val quickPrompts = listOf(
        Icons.Outlined.FactCheck to stringResource(R.string.chat_quick_prompt_plan),
        Icons.Outlined.Search to stringResource(R.string.chat_quick_prompt_review),
        Icons.Outlined.Schedule to stringResource(R.string.chat_quick_prompt_status),
        Icons.Outlined.Description to stringResource(R.string.chat_quick_prompt_docs),
    )

    val sampleCamera = stringResource(R.string.chat_attach_sample_camera)
    val samplePhoto = stringResource(R.string.chat_attach_sample_photo)
    val sampleFile = stringResource(R.string.chat_attach_sample_file)

    val activeModelChipLabel = if (state.autoRoute) {
        autoLabel
    } else {
        displayModelName(state.activeModel)
    }

    LaunchedEffect(state.messages.size) {
        if (state.messages.isNotEmpty()) {
            listState.animateScrollToItem(state.messages.lastIndex)
        }
    }

    fun submitPrompt(rawText: String) {
        val text = rawText.trim()
        if (text.isEmpty()) {
            state = state.copy(errorMessage = emptyPromptErr)
            return
        }
        val routedEntry = if (state.autoRoute) {
            state.keyPool.firstOrNull { it.healthy } ?: state.keyPool.firstOrNull()
        } else {
            state.keyPool.firstOrNull { it.channel == state.activeChannel && it.healthy }
                ?: state.keyPool.firstOrNull { it.channel == state.activeChannel }
        }
        val targetChannel = routedEntry?.channel ?: state.activeChannel
        val targetModel = if (state.autoRoute && routedEntry != null) {
            defaultModelForChannel(routedEntry.channel)
        } else {
            state.activeModel
        }

        val userMsg = ChatMessageItem(
            id = "msg_${UUID.randomUUID()}",
            isUser = true,
            content = text,
        )
        val assistantId = "msg_${UUID.randomUUID()}"
        val placeholder = ChatMessageItem(
            id = assistantId,
            isUser = false,
            content = "",
            reasoning = null,
            isStreaming = true,
            toolCalls = listOf(
                ToolLoopCardModel(
                    callId = "step_${UUID.randomUUID()}",
                    toolName = stepSendingLabel,
                    summary = stepSendingLabel,
                    state = ToolLoopState.Dispatching,
                ),
            ),
        )
        state = state.copy(
            messages = state.messages + userMsg + placeholder,
            composerText = "",
            attachedFiles = emptyList(),
            isStreaming = true,
            activeRunId = assistantId,
            errorMessage = null,
        )
        scope.launch {
            val result = gateway.sendMessage(
                prompt = text,
                channel = targetChannel,
                model = targetModel,
                compactionEnabled = state.policy.sweetSpotCompactionEnabled,
                offlineFallback = offlineReply,
            )
            result.fold(
                onSuccess = { reply ->
                    state = state.copy(
                        isStreaming = false,
                        activeRunId = null,
                        messages = state.messages.map { item ->
                            if (item.id == assistantId) {
                                item.copy(
                                    content = reply.text,
                                    reasoning = reply.reasoning,
                                    isStreaming = false,
                                    toolCalls = reply.toolCalls,
                                )
                            } else {
                                item
                            }
                        },
                    )
                },
                onFailure = { err ->
                    val code = (err as? ChatRpcFailure)?.code ?: "INTERNAL_ERROR"
                    state = state.copy(
                        isStreaming = false,
                        activeRunId = null,
                        errorMessage = String.format(deterministicErrTemplate, code),
                        messages = state.messages.map { item ->
                            if (item.id == assistantId) {
                                item.copy(
                                    isStreaming = false,
                                    toolCalls = listOf(
                                        ToolLoopCardModel(
                                            callId = "step_err_${UUID.randomUUID()}",
                                            toolName = stepFailedLabel,
                                            summary = stepFailedLabel,
                                            state = ToolLoopState.Failed,
                                        ),
                                    ),
                                )
                            } else {
                                item
                            }
                        },
                    )
                },
            )
        }
    }

    fun stopActiveRun() {
        val runId = state.activeRunId
        state = state.copy(
            isStreaming = false,
            activeRunId = null,
            messages = state.messages.map { item ->
                if (item.isStreaming) {
                    item.copy(
                        isStreaming = false,
                        toolCalls = item.toolCalls.map { step ->
                            if (step.state == ToolLoopState.Dispatching || step.state == ToolLoopState.Requested) {
                                step.copy(state = ToolLoopState.Cancelled)
                            } else {
                                step
                            }
                        },
                    )
                } else {
                    item
                }
            },
        )
        if (runId != null) {
            scope.launch { gateway.cancelRun(runId) }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(DawnPalette.bgCanvas())
            .imePadding(),
    ) {
        DawnInlineErrorBanner(
            message = state.errorMessage,
            onDismiss = { state = state.copy(errorMessage = null) },
            modifier = Modifier.padding(horizontal = DawnSpacing.screenH, vertical = DawnSpacing.xs),
        )

        if (state.messages.isEmpty()) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.Start,
            ) {
                Text(
                    text = stringResource(R.string.chat_welcome_heading),
                    style = DawnTextStyles.heroGreeting.copy(
                        fontSize = 28.sp,
                        lineHeight = 36.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.3).sp,
                    ),
                    color = DawnPalette.textPrimary(),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(20.dp))
                Column(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    horizontalAlignment = Alignment.Start,
                ) {
                    quickPrompts.forEach { (icon, prompt) ->
                        QuickPromptPill(
                            icon = icon,
                            text = prompt,
                            onClick = { submitPrompt(prompt) },
                        )
                    }
                }
                Spacer(modifier = Modifier.height(28.dp))
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(
                    horizontal = DawnSpacing.screenH,
                    vertical = DawnSpacing.md,
                ),
                verticalArrangement = Arrangement.spacedBy(DawnSpacing.lg),
            ) {
                items(state.messages, key = { it.id }) { msg ->
                    if (msg.isUser) {
                        UserMessageBubble(item = msg)
                    } else {
                        AssistantMessageBlock(item = msg)
                    }
                }
            }
        }

        DawnComposerCapsule(
            value = state.composerText,
            onValueChange = { state = state.copy(composerText = it, errorMessage = null) },
            placeholder = stringResource(
                if (state.isStreaming) {
                    R.string.chat_composer_streaming_placeholder
                } else {
                    R.string.chat_composer_placeholder
                },
            ),
            onSend = { submitPrompt(state.composerText) },
            isStreaming = state.isStreaming,
            onStop = { stopActiveRun() },
            onAttachClick = { state = state.copy(showAttachSheet = true) },
            topSlot = if (state.attachedFiles.isNotEmpty()) {
                {
                    AttachmentChipRow(
                        files = state.attachedFiles,
                        onRemove = { file ->
                            state = state.copy(attachedFiles = state.attachedFiles - file)
                        },
                    )
                }
            } else {
                null
            },
            leadingSlot = {
                DawnModelChip(
                    label = activeModelChipLabel,
                    leadingIcon = Icons.Outlined.Bolt,
                    onClick = { state = state.copy(showModelSheet = true) },
                )
            },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { submitPrompt(state.composerText) }),
            modifier = Modifier
                .padding(horizontal = DawnSpacing.screenH)
                .padding(top = DawnSpacing.xs, bottom = DawnSpacing.md),
        )
    }

    if (state.showAttachSheet) {
        ComposerExtensionSheet(
            modelLabel = activeModelChipLabel,
            compactionEnabled = state.policy.sweetSpotCompactionEnabled,
            onToggleCompaction = { enabled ->
                state = state.copy(
                    policy = state.policy.copy(sweetSpotCompactionEnabled = enabled),
                )
            },
            onPickCamera = {
                state = state.copy(
                    showAttachSheet = false,
                    attachedFiles = (state.attachedFiles + sampleCamera).distinct(),
                )
            },
            onPickPhoto = {
                state = state.copy(
                    showAttachSheet = false,
                    attachedFiles = (state.attachedFiles + samplePhoto).distinct(),
                )
            },
            onPickFile = {
                state = state.copy(
                    showAttachSheet = false,
                    attachedFiles = (state.attachedFiles + sampleFile).distinct(),
                )
            },
            onOpenModelPicker = {
                state = state.copy(showAttachSheet = false, showModelSheet = true)
            },
            onOpenKeyPool = {
                state = state.copy(showAttachSheet = false, showKeyPoolSheet = true)
            },
            onDismiss = { state = state.copy(showAttachSheet = false) },
        )
    }

    if (state.showModelSheet) {
        ModelPickerSheet(
            autoRoute = state.autoRoute,
            activeChannel = state.activeChannel,
            activeModel = state.activeModel,
            models = availableModelsForPool(state.keyPool),
            onSelectAuto = {
                state = state.copy(autoRoute = true, showModelSheet = false)
            },
            onSelectModel = { option ->
                state = state.copy(
                    autoRoute = false,
                    activeChannel = option.channel,
                    activeModel = option.modelId,
                    showModelSheet = false,
                )
            },
            onOpenKeyPool = {
                state = state.copy(showModelSheet = false, showKeyPoolSheet = true)
            },
            onDismiss = { state = state.copy(showModelSheet = false) },
        )
    }

    if (state.showKeyPoolSheet) {
        KeyPoolSettingsSheet(
            entries = state.keyPool,
            policy = state.policy,
            onPolicyChange = { state = state.copy(policy = it) },
            onAddEntry = { entry ->
                state = state.copy(keyPool = state.keyPool + entry)
                scope.launch { gateway.upsertKeyRef(entry) }
            },
            onProbeEntry = { entry ->
                scope.launch {
                    val ok = gateway.probeChannel(entry)
                    state = state.copy(
                        keyPool = state.keyPool.map {
                            if (it.id == entry.id) it.copy(healthy = ok) else it
                        },
                    )
                }
            },
            onRemoveEntry = { id ->
                state = state.copy(keyPool = state.keyPool.filterNot { it.id == id })
            },
            onDismiss = { state = state.copy(showKeyPoolSheet = false) },
        )
    }
}

@Composable
private fun UserMessageBubble(item: ChatMessageItem) {
    var expanded by remember(item.id) { mutableStateOf(false) }
    var canExpand by remember(item.id, item.content) { mutableStateOf(false) }

    BoxWithConstraints(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.CenterEnd,
    ) {
        val bubbleMaxWidth = maxWidth * 0.84f
        Column(
            modifier = Modifier
                .widthIn(min = 48.dp, max = bubbleMaxWidth)
                .clip(RoundedCornerShape(DawnCorners.bubble))
                .background(DawnPalette.userBubbleBg())
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = item.content,
                style = DawnTextStyles.bodyText,
                color = DawnPalette.textPrimary(),
                maxLines = if (expanded) Int.MAX_VALUE else 4,
                overflow = TextOverflow.Ellipsis,
                onTextLayout = { layoutResult ->
                    if (!expanded && layoutResult.hasVisualOverflow) {
                        canExpand = true
                    }
                },
            )
            if (canExpand) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(DawnCorners.chip))
                        .clickable(role = Role.Button) { expanded = !expanded }
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = stringResource(
                            if (expanded) R.string.chat_bubble_collapse else R.string.chat_bubble_expand,
                        ),
                        style = DawnTextStyles.compactLabel,
                        color = DawnPalette.textSecondary(),
                    )
                    Icon(
                        imageVector = if (expanded) {
                            Icons.Outlined.KeyboardArrowUp
                        } else {
                            Icons.Outlined.KeyboardArrowDown
                        },
                        contentDescription = null,
                        tint = DawnPalette.textSecondary(),
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun AssistantMessageBlock(item: ChatMessageItem) {
    var reasoningExpanded by remember(item.id) { mutableStateOf(false) }
    var processExpanded by remember(item.id) { mutableStateOf(item.isStreaming) }

    val hasActiveTool = item.toolCalls.any {
        it.state == ToolLoopState.Dispatching || it.state == ToolLoopState.Requested
    }
    val hasFailedTool = item.toolCalls.any {
        it.state == ToolLoopState.Failed || it.state == ToolLoopState.TimedOut
    }

    LaunchedEffect(item.isStreaming, hasActiveTool, hasFailedTool) {
        if (item.isStreaming || hasActiveTool || hasFailedTool) {
            processExpanded = true
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(DawnSpacing.sm),
    ) {
        if (!item.reasoning.isNullOrBlank()) {
            DawnProcessToggleRow(
                label = stringResource(R.string.chat_reasoning_title),
                expanded = reasoningExpanded,
                onToggle = { reasoningExpanded = !reasoningExpanded },
                leadingIcon = Icons.Outlined.Psychology,
                isActive = item.isStreaming,
            ) {
                Text(
                    text = item.reasoning,
                    style = DawnTextStyles.captionText.copy(fontSize = 13.sp, lineHeight = 20.sp),
                    color = DawnPalette.textSecondary(),
                    modifier = Modifier.padding(start = 21.dp, end = 4.dp),
                )
            }
        }

        if (item.content.isNotBlank()) {
            Text(
                text = item.content,
                style = DawnTextStyles.bodyText,
                color = DawnPalette.textPrimary(),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 2.dp),
            )
        }

        if (item.toolCalls.isNotEmpty()) {
            val checklistItems = item.toolCalls.map { call ->
                val stateLabel = when (call.state) {
                    ToolLoopState.Requested -> stringResource(R.string.chat_tool_state_requested)
                    ToolLoopState.Dispatching -> stringResource(R.string.chat_tool_state_dispatching)
                    ToolLoopState.Succeeded -> stringResource(R.string.chat_tool_state_succeeded)
                    ToolLoopState.Failed -> stringResource(R.string.chat_tool_state_failed)
                    ToolLoopState.TimedOut -> stringResource(R.string.chat_tool_state_timed_out)
                    ToolLoopState.Cancelled -> stringResource(R.string.chat_tool_state_cancelled)
                }
                val detail = call.durationMs?.let { "${it}ms" } ?: if (call.state == ToolLoopState.Succeeded) null else stateLabel
                DawnToolChecklistItem(
                    id = call.callId,
                    label = call.summary.ifBlank { call.toolName },
                    status = when (call.state) {
                        ToolLoopState.Succeeded -> DawnChecklistStatus.Completed
                        ToolLoopState.Dispatching -> DawnChecklistStatus.Running
                        ToolLoopState.Requested -> DawnChecklistStatus.Pending
                        ToolLoopState.Failed, ToolLoopState.TimedOut -> DawnChecklistStatus.Failed
                        ToolLoopState.Cancelled -> DawnChecklistStatus.Pending
                    },
                    detail = detail,
                )
            }

            if (item.isStreaming || hasActiveTool) {
                DawnProcessToggleRow(
                    label = stringResource(R.string.chat_process_active),
                    expanded = processExpanded,
                    onToggle = { processExpanded = !processExpanded },
                    leadingIcon = Icons.Outlined.Hub,
                    isActive = true,
                ) {
                    DawnToolChecklistCard(items = checklistItems)
                }
            } else {
                DawnProcessToggleRow(
                    label = stringResource(R.string.chat_process_count, item.toolCalls.size),
                    expanded = processExpanded,
                    onToggle = { processExpanded = !processExpanded },
                    leadingIcon = Icons.Outlined.Hub,
                    isActive = false,
                ) {
                    DawnToolChecklistCard(items = checklistItems)
                }
            }
        }
    }
}

@Composable
private fun AttachmentChipRow(
    files: List<String>,
    onRemove: (String) -> Unit,
) {
    val removeDesc = stringResource(R.string.chat_action_remove_attachment)
    LazyRow(
        horizontalArrangement = Arrangement.spacedBy(DawnSpacing.xs),
        modifier = Modifier.fillMaxWidth(),
    ) {
        items(files, key = { it }) { file ->
            Surface(
                shape = RoundedCornerShape(DawnCorners.chip),
                color = DawnPalette.bgSurfaceSubtle(),
                tonalElevation = 0.dp,
            ) {
                Row(
                    modifier = Modifier.padding(start = 8.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Description,
                        contentDescription = null,
                        tint = DawnPalette.textSecondary(),
                        modifier = Modifier.size(13.dp),
                    )
                    Text(
                        text = file,
                        style = DawnTextStyles.captionText,
                        color = DawnPalette.textPrimary(),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Box(
                        modifier = Modifier
                            .size(18.dp)
                            .clip(RoundedCornerShape(DawnCorners.pill))
                            .clickable(role = Role.Button) { onRemove(file) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Close,
                            contentDescription = removeDesc,
                            tint = DawnPalette.textMuted(),
                            modifier = Modifier.size(12.dp),
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ComposerExtensionSheet(
    modelLabel: String,
    compactionEnabled: Boolean,
    onToggleCompaction: (Boolean) -> Unit,
    onPickCamera: () -> Unit,
    onPickPhoto: () -> Unit,
    onPickFile: () -> Unit,
    onOpenModelPicker: () -> Unit,
    onOpenKeyPool: () -> Unit,
    onDismiss: () -> Unit,
) {
    DawnBottomSheet(
        onDismissRequest = onDismiss,
        showCloseButton = false,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp, bottom = DawnSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(DawnSpacing.sm),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = DawnSpacing.screenH, vertical = DawnSpacing.xs),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                DawnAttachmentTile(
                    icon = Icons.Outlined.PhotoCamera,
                    label = stringResource(R.string.chat_attach_camera),
                    onClick = onPickCamera,
                    modifier = Modifier.weight(1f),
                )
                DawnAttachmentTile(
                    icon = Icons.Outlined.Image,
                    label = stringResource(R.string.chat_attach_photo),
                    onClick = onPickPhoto,
                    modifier = Modifier.weight(1f),
                )
                DawnAttachmentTile(
                    icon = Icons.Outlined.AttachFile,
                    label = stringResource(R.string.chat_attach_file),
                    onClick = onPickFile,
                    modifier = Modifier.weight(1f),
                )
            }

            Spacer(modifier = Modifier.height(DawnSpacing.xs))

            DawnListRow(
                title = stringResource(R.string.chat_sheet_select_model),
                leading = {
                    Icon(
                        imageVector = Icons.Outlined.Tune,
                        contentDescription = null,
                        tint = DawnPalette.textPrimary(),
                        modifier = Modifier.size(20.dp),
                    )
                },
                trailing = {
                    Text(
                        text = modelLabel,
                        style = DawnTextStyles.captionText,
                        color = DawnPalette.textMuted(),
                        maxLines = 1,
                        softWrap = false,
                    )
                },
                showChevron = true,
                onClick = onOpenModelPicker,
            )

            DawnListRow(
                title = stringResource(R.string.chat_sheet_models_keys),
                subtitle = stringResource(R.string.chat_sheet_models_keys_desc),
                leading = {
                    Icon(
                        imageVector = Icons.Outlined.Key,
                        contentDescription = null,
                        tint = DawnPalette.textPrimary(),
                        modifier = Modifier.size(20.dp),
                    )
                },
                showChevron = true,
                onClick = onOpenKeyPool,
            )

            DawnSwitchRow(
                title = stringResource(R.string.chat_sheet_compaction_title),
                subtitle = stringResource(R.string.chat_sheet_compaction_desc),
                checked = compactionEnabled,
                onCheckedChange = onToggleCompaction,
                leadingIcon = Icons.Outlined.Layers,
                modifier = Modifier.padding(horizontal = DawnSpacing.lg, vertical = 6.dp),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelPickerSheet(
    autoRoute: Boolean,
    activeChannel: String,
    activeModel: String,
    models: List<ModelOption>,
    onSelectAuto: () -> Unit,
    onSelectModel: (ModelOption) -> Unit,
    onOpenKeyPool: () -> Unit,
    onDismiss: () -> Unit,
) {
    DawnBottomSheet(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.chat_model_picker_title),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = DawnSpacing.screenH, vertical = DawnSpacing.md),
            verticalArrangement = Arrangement.spacedBy(DawnSpacing.md),
        ) {
            DawnSectionGroup(
                header = stringResource(R.string.chat_model_section_routing),
            ) {
                DawnListRow(
                    title = stringResource(R.string.chat_model_auto),
                    subtitle = stringResource(R.string.chat_model_auto_desc),
                    leading = {
                        Icon(
                            imageVector = Icons.Outlined.AutoAwesome,
                            contentDescription = null,
                            tint = if (autoRoute) DawnPalette.textPrimary() else DawnPalette.textSecondary(),
                            modifier = Modifier.size(20.dp),
                        )
                    },
                    trailing = if (autoRoute) {
                        {
                            Icon(
                                imageVector = Icons.Outlined.Check,
                                contentDescription = null,
                                tint = DawnPalette.textPrimary(),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    } else {
                        null
                    },
                    onClick = onSelectAuto,
                )
            }

            if (models.isNotEmpty()) {
                DawnSectionGroup(
                    header = stringResource(R.string.chat_model_section_available),
                ) {
                    models.forEachIndexed { idx, option ->
                        val isSelected = !autoRoute &&
                            option.channel == activeChannel &&
                            option.modelId == activeModel
                        DawnListRow(
                            title = option.displayName,
                            subtitle = option.channel,
                            trailing = if (isSelected) {
                                {
                                    Icon(
                                        imageVector = Icons.Outlined.Check,
                                        contentDescription = null,
                                        tint = DawnPalette.textPrimary(),
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            } else {
                                null
                            },
                            showDivider = false,
                            onClick = { onSelectModel(option) },
                        )
                    }
                }
            }

            DawnSectionGroup {
                DawnListRow(
                    title = stringResource(R.string.chat_model_manage_keys),
                    leading = {
                        Icon(
                            imageVector = Icons.Outlined.Key,
                            contentDescription = null,
                            tint = DawnPalette.textPrimary(),
                            modifier = Modifier.size(19.dp),
                        )
                    },
                    showChevron = true,
                    onClick = onOpenKeyPool,
                )
            }
            Spacer(modifier = Modifier.height(DawnSpacing.xs))
        }
    }
}

@Composable
private fun QuickPromptPill(
    icon: ImageVector,
    text: String,
    onClick: () -> Unit,
) {
    val isDark = DawnPalette.isDark()
    val shape = RoundedCornerShape(DawnCorners.pill)
    val shadowModifier = if (isDark) {
        Modifier
    } else {
        Modifier.shadow(
            elevation = 4.dp,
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
        modifier = Modifier
            .wrapContentWidth()
            .height(42.dp)
            .then(shadowModifier)
            .clip(shape)
            .background(DawnPalette.floatingPillBg())
            .then(borderModifier)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = DawnPalette.textPrimary(),
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = text,
            style = DawnTextStyles.body.copy(
                fontSize = 14.sp,
                fontWeight = FontWeight.Normal,
            ),
            color = DawnPalette.textPrimary(),
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
