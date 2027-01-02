package com.huayu.agent.feature.chat

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Tune
import com.huayu.agent.design.DawnRoundedIcons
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.huayu.agent.bridge.contracts.CoreRpcClient
import com.huayu.agent.design.DawnActionButton
import com.huayu.agent.design.DawnAttachmentTile
import com.huayu.agent.design.DawnBottomSheet
import com.huayu.agent.design.DawnChecklistStatus
import com.huayu.agent.design.DawnComposerCapsule
import com.huayu.agent.design.DawnCorners
import com.huayu.agent.design.DawnEmptyState
import com.huayu.agent.design.DawnGroupDivider
import com.huayu.agent.design.DawnInlineErrorBanner
import com.huayu.agent.design.DawnListRow
import com.huayu.agent.design.DawnModelChip
import com.huayu.agent.design.DawnMotion
import com.huayu.agent.design.DawnPalette
import com.huayu.agent.design.DawnProcessToggleRow
import com.huayu.agent.design.DawnSectionGroup
import com.huayu.agent.design.DawnSpacing
import com.huayu.agent.design.DawnSwitchRow
import com.huayu.agent.design.DawnTextStyles
import com.huayu.agent.design.DawnToolChecklistCard
import com.huayu.agent.design.DawnToolChecklistItem
import java.util.UUID
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.Job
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
    cliChannel: String,
    cliModels: List<ModelOption>,
    sendCliPrompt: suspend (model: String, prompt: String) -> String,
    modifier: Modifier = Modifier,
) {
    val gateway = remember(rpcClient) { ChatRpcGateway(rpcClient) }
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf(ChatUiState()) }
    val listState = rememberLazyListState()
    val imeInsets = WindowInsets.ime
    val navBarInsets = WindowInsets.navigationBars
    val density = LocalDensity.current
    val focusManager = LocalFocusManager.current
    val bottomNavReservedPx = remember(density) { with(density) { 58.dp.roundToPx() } }
    val latestComposerText by rememberUpdatedState(state.composerText)

    // Evaluated strictly inside graphicsLayer { } so IME animation is 100% GPU-only with zero relayout.
    val imeShiftPx: Density.() -> Float = remember(imeInsets, navBarInsets, bottomNavReservedPx) {
        {
            val imeBottom = imeInsets.getBottom(this)
            val navBottom = navBarInsets.getBottom(this)
            val reservedBottom = bottomNavReservedPx + navBottom
            (imeBottom - reservedBottom).coerceAtLeast(0).toFloat()
        }
    }

    var wasImeVisible by remember { mutableStateOf(false) }
    LaunchedEffect(imeInsets, density) {
        snapshotFlow { imeInsets.getBottom(density) > 0 }
            .distinctUntilChanged()
            .collect { visible ->
                if (wasImeVisible && !visible && latestComposerText.isEmpty()) {
                    focusManager.clearFocus()
                }
                wasImeVisible = visible
            }
    }

    val emptyPromptErr = stringResource(R.string.chat_error_empty_prompt)
    val noModelErr = stringResource(R.string.chat_error_no_model)
    val offlineReply = stringResource(R.string.chat_offline_response)
    val deterministicErrTemplate = stringResource(R.string.chat_error_deterministic_4xx)
    val stepSendingLabel = stringResource(R.string.chat_step_sending)
    val stepFailedLabel = stringResource(R.string.chat_step_failed)
    val unconfiguredModelLabel = stringResource(R.string.chat_model_unconfigured)

    val quickPrompts = listOf(
        DawnRoundedIcons.Plan to stringResource(R.string.chat_quick_prompt_plan),
        DawnRoundedIcons.Search to stringResource(R.string.chat_quick_prompt_review),
        DawnRoundedIcons.Tasks to stringResource(R.string.chat_quick_prompt_status),
        DawnRoundedIcons.Docs to stringResource(R.string.chat_quick_prompt_docs),
    )

    val sampleCamera = stringResource(R.string.chat_attach_sample_camera)
    val samplePhoto = stringResource(R.string.chat_attach_sample_photo)
    val sampleFile = stringResource(R.string.chat_attach_sample_file)

    var cliJob by remember { mutableStateOf<Job?>(null) }
    val cliSelected = state.activeChannel == cliChannel
    val cliModel = cliModels.firstOrNull { cliSelected && it.modelId == state.activeModel }
    LaunchedEffect(cliModels) {
        if (state.activeModel == null || (cliSelected && cliModel == null)) {
            val automatic = cliModels.firstOrNull()
            state = state.copy(activeChannel = automatic?.channel, activeModel = automatic?.modelId)
        }
    }
    val activeModelChipLabel = if (cliSelected) cliModel?.displayName ?: unconfiguredModelLabel
        else state.activeModel?.takeIf { it.isNotBlank() } ?: unconfiguredModelLabel
    val contextSnapshot = remember(
        state.messages,
        state.attachedFiles,
        state.serverReportedTokens,
        state.contextWindowTokens,
    ) {
        computeContextSnapshot(state)
    }

    LaunchedEffect(state.activeModel, state.activeChannel, rpcClient) {
        val modelId = state.activeModel?.trim().orEmpty()
        if (cliSelected || modelId.isEmpty()) {
            state = state.copy(contextWindowTokens = null)
        } else {
            val fetched = gateway.fetchContextWindowTokens(modelId)
            if (state.activeModel?.trim() == modelId) {
                state = state.copy(contextWindowTokens = fetched)
            }
        }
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
        val targetChannel = state.activeChannel?.trim().orEmpty()
        val targetModel = state.activeModel?.trim().orEmpty()
        if (state.isStreaming) return
        if (targetChannel.isEmpty() || targetModel.isEmpty() || (cliSelected && cliModel == null)) {
            state = state.copy(errorMessage = noModelErr)
            return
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
        val job = scope.launch {
            val result = if (cliSelected) {
                Result.success(ChatReplyPayload(text = sendCliPrompt(targetModel, text)))
            } else gateway.sendMessage(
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
                        serverReportedTokens = reply.reportedTokens,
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
        if (cliSelected) cliJob = job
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
        if (cliJob?.isActive == true) {
            cliJob?.cancel()
        } else if (runId != null) {
            scope.launch { gateway.cancelRun(runId) }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(DawnPalette.bgCanvas()),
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
                    .clipToBounds()
                    .graphicsLayer {
                        val shift = imeShiftPx()
                        translationY = -(shift * 0.42f).coerceAtMost(96.dp.toPx())
                    }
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
                    .fillMaxWidth()
                    .clipToBounds()
                    .graphicsLayer {
                        val fullShift = imeShiftPx()
                        if (fullShift <= 0f) {
                            translationY = 0f
                        } else {
                            val info = listState.layoutInfo
                            val lastItem = info.visibleItemsInfo.lastOrNull()
                            val freeSpaceBelow = if (lastItem == null || lastItem.index < info.totalItemsCount - 1) {
                                0f
                            } else {
                                val contentBottom = (lastItem.offset + lastItem.size + info.afterContentPadding).toFloat()
                                (info.viewportEndOffset - contentBottom).coerceAtLeast(0f)
                            }
                            translationY = -(fullShift - freeSpaceBelow).coerceAtLeast(0f)
                        }
                    },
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

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer { translationY = -imeShiftPx() }
                .background(DawnPalette.bgCanvas()),
        ) {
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
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        DawnModelChip(
                            label = activeModelChipLabel,
                            leadingIcon = DawnRoundedIcons.Bolt,
                            onClick = { state = state.copy(showModelSheet = true) },
                        )
                        ContextUsageRing(
                            snapshot = contextSnapshot,
                            onClick = { state = state.copy(showContextSheet = true) },
                        )
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { submitPrompt(state.composerText) }),
                modifier = Modifier
                    .padding(horizontal = DawnSpacing.screenH)
                    .padding(top = DawnSpacing.xs, bottom = DawnSpacing.md),
            )
        }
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
            activeChannel = state.activeChannel,
            activeModel = state.activeModel,
            models = availableModelsForPool(state.keyPool) + cliModels,
            onSelectModel = { option ->
                val changed = option.modelId != state.activeModel || option.channel != state.activeChannel
                state = state.copy(
                    activeChannel = option.channel,
                    activeModel = option.modelId,
                    contextWindowTokens = if (changed) null else state.contextWindowTokens,
                    errorMessage = null,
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
                val updatedPool = state.keyPool + entry
                val entryModel = entry.modelId.trim()
                val shouldSelect = state.activeModel.isNullOrBlank() && entryModel.isNotEmpty()
                state = state.copy(
                    keyPool = updatedPool,
                    activeChannel = if (shouldSelect) entry.channel.trim() else state.activeChannel,
                    activeModel = if (shouldSelect) entryModel else state.activeModel,
                    contextWindowTokens = if (shouldSelect) null else state.contextWindowTokens,
                    errorMessage = if (shouldSelect) null else state.errorMessage,
                )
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
                val updatedPool = state.keyPool.filterNot { it.id == id }
                val remaining = availableModelsForPool(updatedPool) + cliModels
                val stillValid = remaining.any {
                    it.channel == state.activeChannel && it.modelId == state.activeModel
                }
                state = state.copy(
                    keyPool = updatedPool,
                    activeChannel = if (stillValid) state.activeChannel else null,
                    activeModel = if (stillValid) state.activeModel else null,
                    contextWindowTokens = if (stillValid) state.contextWindowTokens else null,
                )
            },
            onDismiss = { state = state.copy(showKeyPoolSheet = false) },
        )
    }

    if (state.showContextSheet) {
        CurrentContextSheet(
            snapshot = contextSnapshot,
            messages = state.messages,
            modelLabel = activeModelChipLabel,
            compactionEnabled = state.policy.sweetSpotCompactionEnabled,
            onToggleCompaction = { enabled ->
                state = state.copy(
                    policy = state.policy.copy(sweetSpotCompactionEnabled = enabled),
                )
            },
            onDismiss = { state = state.copy(showContextSheet = false) },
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
                            Icons.Rounded.KeyboardArrowUp
                        } else {
                            DawnRoundedIcons.ChevronDown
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
                leadingIcon = Icons.Rounded.Psychology,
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
                    leadingIcon = Icons.Rounded.Hub,
                    isActive = true,
                ) {
                    DawnToolChecklistCard(items = checklistItems)
                }
            } else {
                DawnProcessToggleRow(
                    label = stringResource(R.string.chat_process_count, item.toolCalls.size),
                    expanded = processExpanded,
                    onToggle = { processExpanded = !processExpanded },
                    leadingIcon = Icons.Rounded.Hub,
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
                        imageVector = DawnRoundedIcons.Docs,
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
                            imageVector = Icons.Rounded.Close,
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
                    icon = Icons.Rounded.PhotoCamera,
                    label = stringResource(R.string.chat_attach_camera),
                    onClick = onPickCamera,
                    modifier = Modifier.weight(1f),
                )
                DawnAttachmentTile(
                    icon = Icons.Rounded.Image,
                    label = stringResource(R.string.chat_attach_photo),
                    onClick = onPickPhoto,
                    modifier = Modifier.weight(1f),
                )
                DawnAttachmentTile(
                    icon = Icons.Rounded.AttachFile,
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
                        imageVector = Icons.Rounded.Tune,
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
                        imageVector = Icons.Rounded.Key,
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
                leadingIcon = Icons.Rounded.Layers,
                modifier = Modifier.padding(horizontal = DawnSpacing.lg, vertical = 6.dp),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelPickerSheet(
    activeChannel: String?,
    activeModel: String?,
    models: List<ModelOption>,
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
            if (models.isEmpty()) {
                DawnEmptyState(
                    icon = Icons.Rounded.Key,
                    title = stringResource(R.string.chat_model_unconfigured),
                    subtitle = stringResource(R.string.chat_model_empty_hint),
                ) {
                    DawnActionButton(
                        text = stringResource(R.string.chat_model_add_channel),
                        icon = Icons.Rounded.Key,
                        onClick = onOpenKeyPool,
                    )
                }
            } else {
                DawnSectionGroup(
                    header = stringResource(R.string.chat_model_section_available),
                ) {
                    models.forEachIndexed { idx, option ->
                        val isSelected = option.channel == activeChannel &&
                            option.modelId == activeModel
                        DawnListRow(
                            title = option.displayName,
                            subtitle = option.channel,
                            trailing = if (isSelected) {
                                {
                                    Icon(
                                        imageVector = Icons.Rounded.Check,
                                        contentDescription = null,
                                        tint = DawnPalette.textPrimary(),
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            } else {
                                null
                            },
                            showDivider = idx < models.lastIndex,
                            onClick = { onSelectModel(option) },
                        )
                    }
                }

                DawnSectionGroup {
                    DawnListRow(
                        title = stringResource(R.string.chat_model_manage_keys),
                        leading = {
                            Icon(
                                imageVector = Icons.Rounded.Key,
                                contentDescription = null,
                                tint = DawnPalette.textPrimary(),
                                modifier = Modifier.size(19.dp),
                            )
                        },
                        showChevron = true,
                        onClick = onOpenKeyPool,
                    )
                }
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

@Composable
private fun ContextUsageRing(
    snapshot: ContextSnapshot,
    onClick: () -> Unit,
) {
    val ringDesc = stringResource(R.string.chat_context_ring_desc)
    val usedRatio = snapshot.usedRatio
    val animatedSweep by animateFloatAsState(
        targetValue = if (usedRatio != null) 360f * usedRatio else 0f,
        animationSpec = tween(durationMillis = 360, easing = DawnMotion.CrispOut),
        label = "composerContextRingSweep",
    )
    val trackColor = when {
        usedRatio == null && snapshot.totalMessages > 0 -> DawnPalette.textSecondary().copy(alpha = 0.42f)
        else -> DawnPalette.textMuted().copy(alpha = 0.24f)
    }
    val progressColor = if (usedRatio != null && usedRatio >= 0.85f) {
        DawnPalette.warning()
    } else {
        DawnPalette.textPrimary()
    }

    Box(
        modifier = Modifier
            .size(width = 28.dp, height = 32.dp)
            .clip(CircleShape)
            .semantics { contentDescription = ringDesc }
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(19.dp)) {
            val strokePx = 2.2.dp.toPx()
            val inset = strokePx / 2f
            val arcSize = androidx.compose.ui.geometry.Size(
                width = size.width - strokePx,
                height = size.height - strokePx,
            )
            val topLeft = androidx.compose.ui.geometry.Offset(inset, inset)
            drawArc(
                color = trackColor,
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round),
            )
            if (usedRatio != null && animatedSweep > 0f) {
                drawArc(
                    color = progressColor,
                    startAngle = -90f,
                    sweepAngle = animatedSweep,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CurrentContextSheet(
    snapshot: ContextSnapshot,
    messages: List<ChatMessageItem>,
    modelLabel: String,
    compactionEnabled: Boolean,
    onToggleCompaction: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val usedRatio = snapshot.usedRatio
    val animatedSweep by animateFloatAsState(
        targetValue = if (usedRatio != null) 360f * usedRatio else 0f,
        animationSpec = tween(durationMillis = 420, easing = DawnMotion.CrispOut),
        label = "sheetContextRingSweep",
    )
    val trackColor = DawnPalette.textMuted().copy(alpha = 0.22f)
    val progressColor = if (usedRatio != null && usedRatio >= 0.85f) {
        DawnPalette.warning()
    } else {
        DawnPalette.textPrimary()
    }
    val ringCenterText = if (usedRatio != null) {
        "${(usedRatio * 100f).toInt()}%"
    } else {
        "—"
    }

    DawnBottomSheet(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.chat_context_sheet_title),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = DawnSpacing.screenH, vertical = DawnSpacing.md),
            verticalArrangement = Arrangement.spacedBy(DawnSpacing.lg),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = DawnSpacing.xs),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(DawnSpacing.sm),
            ) {
                Box(
                    modifier = Modifier.size(64.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val strokePx = 4.5.dp.toPx()
                        val inset = strokePx / 2f
                        val arcSize = androidx.compose.ui.geometry.Size(
                            width = size.width - strokePx,
                            height = size.height - strokePx,
                        )
                        val topLeft = androidx.compose.ui.geometry.Offset(inset, inset)
                        drawArc(
                            color = trackColor,
                            startAngle = 0f,
                            sweepAngle = 360f,
                            useCenter = false,
                            topLeft = topLeft,
                            size = arcSize,
                            style = Stroke(width = strokePx, cap = StrokeCap.Round),
                        )
                        if (usedRatio != null && animatedSweep > 0f) {
                            drawArc(
                                color = progressColor,
                                startAngle = -90f,
                                sweepAngle = animatedSweep,
                                useCenter = false,
                                topLeft = topLeft,
                                size = arcSize,
                                style = Stroke(width = strokePx, cap = StrokeCap.Round),
                            )
                        }
                    }
                    Text(
                        text = ringCenterText,
                        style = DawnTextStyles.rowTitle.copy(fontWeight = FontWeight.SemiBold),
                        color = DawnPalette.textPrimary(),
                        maxLines = 1,
                        softWrap = false,
                    )
                }

                if (
                    usedRatio != null &&
                    snapshot.serverReportedTokens != null &&
                    snapshot.contextWindowTokens != null
                ) {
                    Text(
                        text = stringResource(
                            R.string.chat_context_tokens_pair,
                            formatTokenCount(snapshot.serverReportedTokens),
                            formatTokenCount(snapshot.contextWindowTokens),
                        ),
                        style = DawnTextStyles.captionText,
                        color = DawnPalette.textSecondary(),
                        maxLines = 1,
                        softWrap = false,
                    )
                } else {
                    Text(
                        text = stringResource(
                            R.string.chat_context_local_summary,
                            formatUtf8Bytes(snapshot.totalBytes),
                            snapshot.totalMessages,
                        ),
                        style = DawnTextStyles.body,
                        color = DawnPalette.textPrimary(),
                        maxLines = 1,
                        softWrap = false,
                    )
                    Text(
                        text = stringResource(R.string.chat_context_no_window_hint),
                        style = DawnTextStyles.captionText,
                        color = DawnPalette.textMuted(),
                    )
                }
            }

            DawnSectionGroup {
                DawnListRow(
                    title = stringResource(R.string.chat_context_row_messages),
                    trailing = {
                        Text(
                            text = stringResource(
                                R.string.chat_context_messages_value,
                                snapshot.totalMessages,
                                snapshot.userMessages,
                                snapshot.assistantMessages,
                            ),
                            style = DawnTextStyles.captionText,
                            color = DawnPalette.textSecondary(),
                            maxLines = 1,
                            softWrap = false,
                        )
                    },
                    showDivider = false,
                )
                DawnListRow(
                    title = stringResource(R.string.chat_context_row_bytes),
                    trailing = {
                        Text(
                            text = formatUtf8Bytes(snapshot.totalBytes),
                            style = DawnTextStyles.captionText,
                            color = DawnPalette.textSecondary(),
                            maxLines = 1,
                            softWrap = false,
                        )
                    },
                    showDivider = false,
                )
                DawnListRow(
                    title = stringResource(R.string.chat_context_row_attachments),
                    trailing = {
                        Text(
                            text = stringResource(
                                R.string.chat_context_attachments_value,
                                snapshot.attachmentCount,
                            ),
                            style = DawnTextStyles.captionText,
                            color = DawnPalette.textSecondary(),
                            maxLines = 1,
                            softWrap = false,
                        )
                    },
                    showDivider = false,
                )
                DawnListRow(
                    title = stringResource(R.string.chat_context_row_model),
                    trailing = {
                        Text(
                            text = modelLabel,
                            style = DawnTextStyles.captionText,
                            color = DawnPalette.textSecondary(),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    showDivider = false,
                )
                DawnSwitchRow(
                    title = stringResource(R.string.chat_sheet_compaction_title),
                    subtitle = stringResource(R.string.chat_sheet_compaction_desc),
                    checked = compactionEnabled,
                    onCheckedChange = onToggleCompaction,
                    leadingIcon = Icons.Rounded.Layers,
                    modifier = Modifier.padding(horizontal = DawnSpacing.lg, vertical = 8.dp),
                )
            }

            DawnSectionGroup(
                header = stringResource(R.string.chat_context_section_messages),
            ) {
                if (messages.isEmpty()) {
                    Text(
                        text = stringResource(R.string.chat_context_empty_messages),
                        style = DawnTextStyles.captionText,
                        color = DawnPalette.textMuted(),
                        modifier = Modifier.padding(horizontal = DawnSpacing.lg, vertical = DawnSpacing.md),
                    )
                } else {
                    messages.forEachIndexed { idx, msg ->
                        ContextMessageEntryRow(
                            index = idx,
                            item = msg,
                            showDivider = idx < messages.lastIndex,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(DawnSpacing.xs))
        }
    }
}

@Composable
private fun ContextMessageEntryRow(
    index: Int,
    item: ChatMessageItem,
    showDivider: Boolean,
) {
    var expanded by remember(item.id) { mutableStateOf(false) }
    val roleLabel = stringResource(
        if (item.isUser) R.string.chat_context_role_user else R.string.chat_context_role_assistant,
    )
    val bytesText = formatUtf8Bytes(messageUtf8Bytes(item))
    val bodyText = item.content.ifBlank { item.reasoning.orEmpty() }
        .ifBlank { stringResource(R.string.chat_context_empty_body) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button) { expanded = !expanded }
            .padding(horizontal = DawnSpacing.lg, vertical = DawnSpacing.md),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = roleLabel,
                style = DawnTextStyles.compactLabel.copy(fontWeight = FontWeight.Medium),
                color = DawnPalette.textPrimary(),
                maxLines = 1,
                softWrap = false,
            )
            Text(
                text = "#${index + 1}",
                style = DawnTextStyles.microLabel,
                color = DawnPalette.textMuted(),
                maxLines = 1,
                softWrap = false,
            )
            Spacer(modifier = Modifier.weight(1f))
            if (item.toolCalls.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.chat_context_tool_count, item.toolCalls.size),
                    style = DawnTextStyles.microLabel,
                    color = DawnPalette.textSecondary(),
                    maxLines = 1,
                    softWrap = false,
                )
            }
            Text(
                text = bytesText,
                style = DawnTextStyles.microLabel,
                color = DawnPalette.textMuted(),
                maxLines = 1,
                softWrap = false,
            )
        }
        Text(
            text = bodyText,
            style = DawnTextStyles.captionText,
            color = DawnPalette.textSecondary(),
            maxLines = if (expanded) Int.MAX_VALUE else 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (showDivider) {
        DawnGroupDivider()
    }
}
