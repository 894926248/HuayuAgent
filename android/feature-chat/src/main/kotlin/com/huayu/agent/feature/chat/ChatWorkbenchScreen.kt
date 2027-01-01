package com.huayu.agent.feature.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.StopCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.huayu.agent.bridge.contracts.CoreRpcClient
import com.huayu.agent.design.DawnActionButton
import com.huayu.agent.design.DawnChipRow
import com.huayu.agent.design.DawnCorners
import com.huayu.agent.design.DawnGhostButton
import com.huayu.agent.design.DawnInlineErrorBanner
import com.huayu.agent.design.DawnMotion
import com.huayu.agent.design.DawnPalette
import com.huayu.agent.design.DawnTextStyles
import com.huayu.agent.design.DawnTopBarActionPill
import com.huayu.agent.design.DawnTopBarIconSlot
import java.util.UUID
import kotlinx.coroutines.launch

/**
 * WorkBuddy-inspired clean chat workbench styled exclusively with `DawnUI`.
 * Centers the focused composer on an empty session and transitions smoothly into
 * streaming conversation with collapsible reasoning blocks and Tool Loop cards.
 */
@Composable
fun ChatWorkbenchScreen(
    rpcClient: CoreRpcClient? = null,
    modifier: Modifier = Modifier,
) {
    val gateway = remember(rpcClient) { ChatRpcGateway(rpcClient) }
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf(ChatUiState()) }

    val emptyPromptErr = stringResource(R.string.chat_error_empty_prompt)
    val offlineReply = stringResource(R.string.chat_offline_response)
    val sampleAttachment = stringResource(R.string.chat_attachment_sample)
    val deterministicErrTemplate = stringResource(R.string.chat_error_deterministic_4xx)
    val quickPlan = stringResource(R.string.chat_quick_prompt_plan)
    val quickReview = stringResource(R.string.chat_quick_prompt_review)
    val quickStatus = stringResource(R.string.chat_quick_prompt_status)

    fun submitPrompt(rawText: String) {
        val text = rawText.trim()
        if (text.isEmpty()) {
            state = state.copy(errorMessage = emptyPromptErr)
            return
        }
        val userMsg = ChatMessageItem(id = "msg_${UUID.randomUUID()}", isUser = true, content = text)
        val assistantId = "msg_${UUID.randomUUID()}"
        val placeholder = ChatMessageItem(
            id = assistantId,
            isUser = false,
            content = "",
            reasoning = null,
            isStreaming = true,
            toolCalls = listOf(
                ToolLoopCardModel(
                    callId = "tc_${UUID.randomUUID()}",
                    toolName = "core-rpc:chat.send",
                    summary = "${state.activeChannel}/${state.activeModel}",
                    state = ToolLoopState.Dispatching,
                ),
            ),
        )
        state = state.copy(
            messages = state.messages + userMsg + placeholder,
            composerText = "",
            isStreaming = true,
            errorMessage = null,
        )
        scope.launch {
            val result = gateway.sendMessage(
                prompt = text,
                channel = state.activeChannel,
                model = state.activeModel,
                compactionEnabled = state.policy.sweetSpotCompactionEnabled,
                offlineFallback = offlineReply,
            )
            result.fold(
                onSuccess = { reply ->
                    state = state.copy(
                        isStreaming = false,
                        messages = state.messages.map { item ->
                            if (item.id == assistantId) {
                                item.copy(
                                    content = reply,
                                    reasoning = "${state.activeChannel} -> ${state.activeModel}",
                                    isStreaming = false,
                                    toolCalls = item.toolCalls.map {
                                        it.copy(state = ToolLoopState.Succeeded, durationMs = 42L)
                                    },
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
                        errorMessage = String.format(deterministicErrTemplate, code),
                        messages = state.messages.map { item ->
                            if (item.id == assistantId) {
                                item.copy(
                                    isStreaming = false,
                                    toolCalls = item.toolCalls.map { it.copy(state = ToolLoopState.Failed) },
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

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(DawnPalette.current().surfaceLayer1)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Header row with channel selector & key pool trigger.
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.chat_title),
                    style = DawnTextStyles.appBarTitle,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.chat_subtitle),
                    style = DawnTextStyles.caption,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (state.policy.sweetSpotCompactionEnabled) {
                Surface(
                    color = DawnPalette.warningSoft(),
                    shape = RoundedCornerShape(DawnCorners.chip),
                    border = BorderStroke(0.75.dp, DawnPalette.warning().copy(alpha = 0.4f)),
                ) {
                    Text(
                        text = stringResource(R.string.chat_compaction_badge),
                        style = DawnTextStyles.fieldLabel,
                        color = DawnPalette.warning(),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }
            DawnTopBarActionPill {
                DawnTopBarIconSlot(
                    icon = Icons.Outlined.Key,
                    contentDescription = stringResource(R.string.chat_action_key_pool),
                    onClick = { state = state.copy(showKeyPoolSheet = true) },
                )
            }
        }

        DawnChipRow(
            options = listOf("openai", "anthropic", "gemini"),
            selected = state.activeChannel,
            labelOf = { it },
            onSelect = { channel ->
                val defaultModel = when (channel) {
                    "anthropic" -> "claude-sonnet-4"
                    "gemini" -> "gemini-2.5-pro"
                    else -> "gpt-4.1"
                }
                state = state.copy(activeChannel = channel, activeModel = defaultModel)
            },
        )

        DawnInlineErrorBanner(
            message = state.errorMessage,
            onDismiss = { state = state.copy(errorMessage = null) },
        )

        if (state.messages.isEmpty()) {
            // Centered WorkBuddy welcome & focused composer layout.
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = stringResource(R.string.chat_welcome_heading),
                    style = DawnTextStyles.sectionTitle,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.chat_welcome_body),
                    style = DawnTextStyles.body,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(16.dp))
                FocusedComposerCard(
                    value = state.composerText,
                    onValueChange = { state = state.copy(composerText = it, errorMessage = null) },
                    attachedFiles = state.attachedFiles,
                    isStreaming = state.isStreaming,
                    onAttach = {
                        state = state.copy(
                            attachedFiles = (state.attachedFiles + sampleAttachment).distinct(),
                        )
                    },
                    onSend = { submitPrompt(state.composerText) },
                    onStop = {
                        state = state.copy(isStreaming = false)
                        scope.launch { gateway.cancelRun("active") }
                    },
                )
                Spacer(modifier = Modifier.height(12.dp))
                DawnChipRow(
                    options = listOf(quickPlan, quickReview, quickStatus),
                    selected = "",
                    labelOf = { it },
                    onSelect = { prompt -> submitPrompt(prompt) },
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(state.messages, key = { it.id }) { msg ->
                    ChatMessageCard(item = msg)
                }
            }
            FocusedComposerCard(
                value = state.composerText,
                onValueChange = { state = state.copy(composerText = it, errorMessage = null) },
                attachedFiles = state.attachedFiles,
                isStreaming = state.isStreaming,
                onAttach = {
                    state = state.copy(
                        attachedFiles = (state.attachedFiles + sampleAttachment).distinct(),
                    )
                },
                onSend = { submitPrompt(state.composerText) },
                onStop = {
                    state = state.copy(isStreaming = false)
                    scope.launch { gateway.cancelRun("active") }
                },
            )
        }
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
private fun FocusedComposerCard(
    value: String,
    onValueChange: (String) -> Unit,
    attachedFiles: List<String>,
    isStreaming: Boolean,
    onAttach: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val borderColor by animateColorAsState(
        targetValue = if (focused) DawnPalette.accent() else DawnPalette.hairline(),
        animationSpec = tween(DawnMotion.COLOR_TRANSITION_MS),
        label = "composer_border",
    )
    val bgColor by animateColorAsState(
        targetValue = if (focused) DawnPalette.fieldBgFocused() else DawnPalette.cardBg(),
        animationSpec = tween(DawnMotion.COLOR_TRANSITION_MS),
        label = "composer_bg",
    )

    Surface(
        color = bgColor,
        shape = RoundedCornerShape(DawnCorners.card),
        border = BorderStroke(if (focused) 1.25.dp else 0.75.dp, borderColor),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(modifier = Modifier.fillMaxWidth()) {
                if (value.isEmpty()) {
                    Text(
                        text = stringResource(R.string.chat_composer_placeholder),
                        style = DawnTextStyles.fieldText,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    interactionSource = interactionSource,
                    textStyle = DawnTextStyles.fieldText.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(DawnPalette.accent()),
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (attachedFiles.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.chat_attachment_added, attachedFiles.joinToString(", ")),
                    style = DawnTextStyles.caption,
                    color = DawnPalette.accent(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                DawnGhostButton(
                    text = stringResource(R.string.chat_action_attach),
                    icon = Icons.Outlined.AttachFile,
                    onClick = onAttach,
                )
                if (isStreaming) {
                    DawnGhostButton(
                        text = stringResource(R.string.chat_action_stop),
                        icon = Icons.Outlined.StopCircle,
                        onClick = onStop,
                    )
                } else {
                    DawnActionButton(
                        text = stringResource(R.string.chat_action_send),
                        icon = Icons.AutoMirrored.Outlined.Send,
                        onClick = onSend,
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatMessageCard(item: ChatMessageItem) {
    var reasoningExpanded by remember(item.id) { mutableStateOf(false) }

    Surface(
        color = if (item.isUser) DawnPalette.accentSoft() else DawnPalette.cardBg(),
        shape = RoundedCornerShape(DawnCorners.card),
        border = BorderStroke(
            0.75.dp,
            if (item.isUser) DawnPalette.accent().copy(alpha = 0.25f) else DawnPalette.hairline(),
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(if (item.isUser) R.string.chat_role_user else R.string.chat_role_assistant),
                    style = DawnTextStyles.fieldLabel,
                    color = if (item.isUser) DawnPalette.accent() else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (item.isStreaming) {
                    Text(
                        text = stringResource(R.string.chat_streaming_badge),
                        style = DawnTextStyles.fieldLabel,
                        color = DawnPalette.accent(),
                    )
                }
            }

            if (!item.reasoning.isNullOrBlank()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(DawnCorners.control))
                        .background(DawnPalette.trackBg())
                        .border(0.75.dp, DawnPalette.hairline(), RoundedCornerShape(DawnCorners.control))
                        .clickable(role = Role.Button) { reasoningExpanded = !reasoningExpanded }
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Psychology,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(15.dp),
                            )
                            Text(
                                text = stringResource(R.string.chat_reasoning_title),
                                style = DawnTextStyles.compactLabel,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Icon(
                            imageVector = if (reasoningExpanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                            contentDescription = stringResource(
                                if (reasoningExpanded) R.string.chat_reasoning_collapse else R.string.chat_reasoning_expand,
                            ),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    AnimatedVisibility(
                        visible = reasoningExpanded,
                        enter = expandVertically(tween(DawnMotion.BANNER_ENTER_MS)) + fadeIn(),
                        exit = shrinkVertically(tween(DawnMotion.BANNER_EXIT_MS)) + fadeOut(),
                    ) {
                        Text(
                            text = item.reasoning,
                            style = DawnTextStyles.mono,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }
            }

            if (item.content.isNotBlank()) {
                Text(
                    text = item.content,
                    style = DawnTextStyles.body,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            item.toolCalls.forEach { call ->
                ToolLoopCard(call = call)
            }
        }
    }
}

@Composable
private fun ToolLoopCard(call: ToolLoopCardModel) {
    val stateLabel = when (call.state) {
        ToolLoopState.Requested -> stringResource(R.string.chat_tool_state_requested)
        ToolLoopState.Dispatching -> stringResource(R.string.chat_tool_state_dispatching)
        ToolLoopState.Succeeded -> stringResource(R.string.chat_tool_state_succeeded)
        ToolLoopState.Failed -> stringResource(R.string.chat_tool_state_failed)
        ToolLoopState.TimedOut -> stringResource(R.string.chat_tool_state_timed_out)
        ToolLoopState.Cancelled -> stringResource(R.string.chat_tool_state_cancelled)
    }
    val stateColor = when (call.state) {
        ToolLoopState.Succeeded -> DawnPalette.success()
        ToolLoopState.Failed, ToolLoopState.TimedOut -> DawnPalette.errorFg()
        ToolLoopState.Cancelled -> MaterialTheme.colorScheme.onSurfaceVariant
        ToolLoopState.Requested, ToolLoopState.Dispatching -> DawnPalette.accent()
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(DawnCorners.control))
            .background(DawnPalette.fieldBg())
            .border(0.75.dp, DawnPalette.hairline(), RoundedCornerShape(DawnCorners.control))
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Icons.Outlined.Build,
            contentDescription = null,
            tint = stateColor,
            modifier = Modifier.size(15.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = call.toolName,
                style = DawnTextStyles.mono,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = call.summary,
                style = DawnTextStyles.caption,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = if (call.durationMs != null) "$stateLabel · ${call.durationMs}ms" else stateLabel,
            style = DawnTextStyles.fieldLabel,
            color = stateColor,
            maxLines = 1,
        )
    }
}
