package com.huayu.agent.feature.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Route
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.huayu.agent.bridge.contracts.CredentialRef
import com.huayu.agent.design.DawnActionButton
import com.huayu.agent.design.DawnBottomSheet
import com.huayu.agent.design.DawnButtonState
import com.huayu.agent.design.DawnGhostButton
import com.huayu.agent.design.DawnGroupDivider
import com.huayu.agent.design.DawnInlineErrorBanner
import com.huayu.agent.design.DawnListRow
import com.huayu.agent.design.DawnMotion
import com.huayu.agent.design.DawnPalette
import com.huayu.agent.design.DawnSectionGroup
import com.huayu.agent.design.DawnSpacing
import com.huayu.agent.design.DawnSwitchRow
import com.huayu.agent.design.DawnTextField
import com.huayu.agent.design.DawnTextStyles
import java.util.UUID

/**
 * Slim borderless model key & routing policy sheet using `DawnSectionGroup` + `DawnListRow`.
 * Keys are stored strictly as secure vault references; the add form stays collapsed until tapped.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KeyPoolSettingsSheet(
    entries: List<NamedKeyEntry>,
    policy: KeyPoolPolicy,
    onPolicyChange: (KeyPoolPolicy) -> Unit,
    onAddEntry: (NamedKeyEntry) -> Unit,
    onProbeEntry: (NamedKeyEntry) -> Unit,
    onRemoveEntry: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var addExpanded by remember { mutableStateOf(false) }
    var channel by remember { mutableStateOf("") }
    var alias by remember { mutableStateOf("") }
    var modelId by remember { mutableStateOf("") }
    var refKey by remember { mutableStateOf("") }
    var endpoint by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var saveState by remember { mutableStateOf<DawnButtonState>(DawnButtonState.Idle) }

    val invalidRefText = stringResource(R.string.chat_key_pool_invalid_ref)
    val savedText = stringResource(R.string.chat_key_pool_added)

    DawnBottomSheet(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.chat_key_pool_title),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = DawnSpacing.screenH, vertical = DawnSpacing.md),
            verticalArrangement = Arrangement.spacedBy(DawnSpacing.lg),
        ) {
            DawnSectionGroup(
                header = stringResource(R.string.chat_key_pool_section_policy),
            ) {
                DawnSwitchRow(
                    title = stringResource(R.string.chat_key_pool_auto_rotate),
                    subtitle = stringResource(R.string.chat_key_pool_auto_rotate_desc),
                    checked = policy.autoRotateOn429,
                    onCheckedChange = { onPolicyChange(policy.copy(autoRotateOn429 = it)) },
                    leadingIcon = Icons.Rounded.Sync,
                    modifier = Modifier.padding(horizontal = DawnSpacing.lg, vertical = 8.dp),
                )
                DawnGroupDivider()
                DawnSwitchRow(
                    title = stringResource(R.string.chat_key_pool_channel_fallback),
                    subtitle = stringResource(R.string.chat_key_pool_channel_fallback_desc),
                    checked = policy.enableChannelFallback,
                    onCheckedChange = { onPolicyChange(policy.copy(enableChannelFallback = it)) },
                    leadingIcon = Icons.Rounded.Route,
                    modifier = Modifier.padding(horizontal = DawnSpacing.lg, vertical = 8.dp),
                )
                DawnGroupDivider()
                DawnSwitchRow(
                    title = stringResource(R.string.chat_key_pool_compaction_title),
                    subtitle = stringResource(R.string.chat_key_pool_compaction_desc),
                    checked = policy.sweetSpotCompactionEnabled,
                    onCheckedChange = { onPolicyChange(policy.copy(sweetSpotCompactionEnabled = it)) },
                    leadingIcon = Icons.Rounded.Layers,
                    modifier = Modifier.padding(horizontal = DawnSpacing.lg, vertical = 8.dp),
                )
            }

            DawnSectionGroup(
                header = stringResource(R.string.chat_key_pool_section_keys),
            ) {
                if (entries.isEmpty()) {
                    Text(
                        text = stringResource(R.string.chat_key_pool_empty_hint),
                        style = DawnTextStyles.captionText,
                        color = DawnPalette.textMuted(),
                        modifier = Modifier.padding(horizontal = DawnSpacing.lg, vertical = DawnSpacing.md),
                    )
                } else {
                    entries.forEachIndexed { idx, entry ->
                        val statusText = stringResource(
                            if (entry.healthy) {
                                R.string.chat_key_pool_status_healthy
                            } else {
                                R.string.chat_key_pool_status_cooldown
                            },
                        )
                        val hostOrChannel = entry.endpointHost.ifBlank { entry.channel }
                        val subtitleText = if (entry.modelId.isNotBlank()) {
                            "$hostOrChannel · ${entry.modelId} · $statusText"
                        } else {
                            "$hostOrChannel · $statusText"
                        }
                        DawnListRow(
                            title = "${entry.channel} · ${entry.alias}",
                            subtitle = subtitleText,
                            leading = {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (entry.healthy) DawnPalette.success() else DawnPalette.warning(),
                                        ),
                                )
                            },
                            trailing = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    DawnGhostButton(
                                        text = stringResource(R.string.chat_key_pool_probe),
                                        onClick = { onProbeEntry(entry) },
                                    )
                                    Box(
                                        modifier = Modifier
                                            .size(32.dp)
                                            .clip(CircleShape)
                                            .clickable(role = Role.Button) { onRemoveEntry(entry.id) },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.DeleteOutline,
                                            contentDescription = stringResource(R.string.chat_key_pool_delete),
                                            tint = DawnPalette.errorFg(),
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                }
                            },
                            showDivider = idx < entries.lastIndex,
                        )
                    }
                }
            }

            DawnSectionGroup {
                DawnListRow(
                    title = stringResource(R.string.chat_key_pool_add_toggle),
                    leading = {
                        Icon(
                            imageVector = if (addExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.Add,
                            contentDescription = null,
                            tint = DawnPalette.accent(),
                            modifier = Modifier.size(20.dp),
                        )
                    },
                    onClick = { addExpanded = !addExpanded },
                )

                AnimatedVisibility(
                    visible = addExpanded,
                    enter = expandVertically(tween(DawnMotion.BANNER_ENTER_MS, easing = DawnMotion.CrispOut)) +
                        fadeIn(tween(DawnMotion.STATE_MORPH_MS)),
                    exit = shrinkVertically(tween(DawnMotion.BANNER_EXIT_MS)) +
                        fadeOut(tween(DawnMotion.EXIT_FADE_MS)),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = DawnSpacing.lg)
                            .padding(bottom = DawnSpacing.lg),
                        verticalArrangement = Arrangement.spacedBy(DawnSpacing.md),
                    ) {
                        DawnGroupDivider(startIndent = 0.dp)

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(DawnSpacing.sm),
                        ) {
                            DawnTextField(
                                value = channel,
                                onValueChange = {
                                    channel = it
                                    errorMsg = null
                                    saveState = DawnButtonState.Idle
                                },
                                label = stringResource(R.string.chat_key_pool_channel_label),
                                placeholder = stringResource(R.string.chat_key_pool_channel_placeholder),
                                modifier = Modifier.weight(1f),
                            )
                            DawnTextField(
                                value = alias,
                                onValueChange = {
                                    alias = it
                                    errorMsg = null
                                    saveState = DawnButtonState.Idle
                                },
                                label = stringResource(R.string.chat_key_pool_name_label),
                                placeholder = stringResource(R.string.chat_key_pool_name_placeholder),
                                modifier = Modifier.weight(1f),
                            )
                        }

                        DawnTextField(
                            value = modelId,
                            onValueChange = {
                                modelId = it
                                saveState = DawnButtonState.Idle
                            },
                            label = stringResource(R.string.chat_key_pool_model_label),
                            placeholder = stringResource(R.string.chat_key_pool_model_placeholder),
                            modifier = Modifier.fillMaxWidth(),
                        )

                        DawnTextField(
                            value = refKey,
                            onValueChange = {
                                refKey = it
                                errorMsg = null
                                saveState = DawnButtonState.Idle
                            },
                            label = stringResource(R.string.chat_key_pool_ref_label),
                            placeholder = stringResource(R.string.chat_key_pool_ref_placeholder),
                            isError = errorMsg != null,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        DawnTextField(
                            value = endpoint,
                            onValueChange = { endpoint = it },
                            label = stringResource(R.string.chat_key_pool_endpoint_label),
                            placeholder = stringResource(R.string.chat_key_pool_endpoint_placeholder),
                            modifier = Modifier.fillMaxWidth(),
                        )

                        DawnInlineErrorBanner(
                            message = errorMsg,
                            onDismiss = { errorMsg = null },
                        )

                        DawnActionButton(
                            text = stringResource(R.string.chat_key_pool_add_action),
                            state = saveState,
                            icon = Icons.Rounded.Key,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                val safeChannel = channel.trim()
                                val safeAlias = alias.trim()
                                val safeRef = refKey.trim()
                                val safeModelId = modelId.trim()
                                val ref = runCatching { CredentialRef(safeRef) }.getOrNull()
                                if (safeChannel.isBlank() || safeAlias.isBlank() || ref == null) {
                                    errorMsg = invalidRefText
                                    saveState = DawnButtonState.Error()
                                    return@DawnActionButton
                                }
                                onAddEntry(
                                    NamedKeyEntry(
                                        id = "key_${UUID.randomUUID()}",
                                        channel = safeChannel,
                                        alias = safeAlias,
                                        credentialRef = ref,
                                        endpointUrl = endpoint.trim(),
                                        modelId = safeModelId,
                                        healthy = true,
                                    ),
                                )
                                channel = ""
                                alias = ""
                                modelId = ""
                                refKey = ""
                                endpoint = ""
                                errorMsg = null
                                saveState = DawnButtonState.Success(savedText)
                            },
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(DawnSpacing.xs))
        }
    }
}
