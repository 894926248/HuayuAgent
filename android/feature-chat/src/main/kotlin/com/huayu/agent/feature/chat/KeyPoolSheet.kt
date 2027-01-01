package com.huayu.agent.feature.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Route
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.huayu.agent.bridge.contracts.CredentialRef
import com.huayu.agent.design.DawnActionButton
import com.huayu.agent.design.DawnBottomSheet
import com.huayu.agent.design.DawnButtonState
import com.huayu.agent.design.DawnCorners
import com.huayu.agent.design.DawnGhostButton
import com.huayu.agent.design.DawnIconBadge
import com.huayu.agent.design.DawnInlineErrorBanner
import com.huayu.agent.design.DawnPalette
import com.huayu.agent.design.DawnSwitchRow
import com.huayu.agent.design.DawnTextField
import com.huayu.agent.design.DawnTextStyles
import com.huayu.agent.design.DawnTopBarIconSlot
import java.util.UUID

/**
 * Multi-channel named Key pool & compaction policy bottom sheet (`CredentialRef` only).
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
    var channel by remember { mutableStateOf("openai") }
    var alias by remember { mutableStateOf("") }
    var refKey by remember { mutableStateOf("") }
    var endpoint by remember { mutableStateOf("https://api.openai.com/v1") }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var saveState by remember { mutableStateOf<DawnButtonState>(DawnButtonState.Idle) }

    val invalidRefText = stringResource(R.string.chat_key_pool_invalid_ref)
    val savedText = stringResource(R.string.chat_key_pool_added)

    DawnBottomSheet(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.chat_key_pool_title),
        subtitle = stringResource(R.string.chat_key_pool_subtitle),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                color = DawnPalette.accentSoft(),
                shape = RoundedCornerShape(DawnCorners.banner),
                border = BorderStroke(0.75.dp, DawnPalette.accent().copy(alpha = 0.25f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = stringResource(R.string.chat_key_pool_endpoint_source),
                    style = DawnTextStyles.inlineBanner,
                    color = DawnPalette.accent(),
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                )
            }

            DawnSwitchRow(
                title = stringResource(R.string.chat_key_pool_auto_rotate),
                subtitle = stringResource(R.string.chat_key_pool_auto_rotate_desc),
                checked = policy.autoRotateOn429,
                onCheckedChange = { onPolicyChange(policy.copy(autoRotateOn429 = it)) },
                leadingIcon = Icons.Outlined.Sync,
            )

            DawnSwitchRow(
                title = stringResource(R.string.chat_key_pool_channel_fallback),
                subtitle = stringResource(R.string.chat_key_pool_channel_fallback_desc),
                checked = policy.enableChannelFallback,
                onCheckedChange = { onPolicyChange(policy.copy(enableChannelFallback = it)) },
                leadingIcon = Icons.Outlined.Route,
            )

            DawnSwitchRow(
                title = stringResource(R.string.chat_key_pool_compaction_title),
                subtitle = stringResource(R.string.chat_key_pool_compaction_desc),
                checked = policy.sweetSpotCompactionEnabled,
                onCheckedChange = { onPolicyChange(policy.copy(sweetSpotCompactionEnabled = it)) },
                leadingIcon = Icons.Outlined.Layers,
            )

            HorizontalDivider(thickness = 0.5.dp, color = DawnPalette.hairline())

            entries.forEach { entry ->
                Surface(
                    color = DawnPalette.cardBg(),
                    shape = RoundedCornerShape(DawnCorners.card),
                    border = BorderStroke(0.75.dp, DawnPalette.hairline()),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        DawnIconBadge(
                            icon = Icons.Outlined.Key,
                            tint = if (entry.healthy) DawnPalette.success() else DawnPalette.warning(),
                            containerColor = if (entry.healthy) DawnPalette.successSoft() else DawnPalette.warningSoft(),
                        )
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "${entry.channel} · ${entry.alias}",
                                style = DawnTextStyles.controlLabelMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = entry.credentialRef.toString(),
                                style = DawnTextStyles.mono,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (entry.healthy) {
                                    stringResource(R.string.chat_key_pool_status_healthy)
                                } else {
                                    stringResource(R.string.chat_key_pool_status_cooldown)
                                },
                                style = DawnTextStyles.fieldLabel,
                                color = if (entry.healthy) DawnPalette.success() else DawnPalette.warning(),
                            )
                        }
                        DawnGhostButton(
                            text = stringResource(R.string.chat_key_pool_probe),
                            onClick = { onProbeEntry(entry) },
                        )
                        DawnTopBarIconSlot(
                            icon = Icons.Outlined.DeleteOutline,
                            contentDescription = stringResource(R.string.chat_key_pool_delete),
                            tint = DawnPalette.errorFg(),
                            onClick = { onRemoveEntry(entry.id) },
                        )
                    }
                }
            }

            HorizontalDivider(thickness = 0.5.dp, color = DawnPalette.hairline())

            Text(
                text = stringResource(R.string.chat_key_pool_add_title),
                style = DawnTextStyles.dialogTitle,
                color = MaterialTheme.colorScheme.onSurface,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DawnTextField(
                    value = channel,
                    onValueChange = { channel = it; errorMsg = null; saveState = DawnButtonState.Idle },
                    label = stringResource(R.string.chat_key_pool_channel_label),
                    placeholder = stringResource(R.string.chat_key_pool_channel_placeholder),
                    modifier = Modifier.weight(1f),
                )
                DawnTextField(
                    value = alias,
                    onValueChange = { alias = it; errorMsg = null; saveState = DawnButtonState.Idle },
                    label = stringResource(R.string.chat_key_pool_name_label),
                    placeholder = stringResource(R.string.chat_key_pool_name_placeholder),
                    modifier = Modifier.weight(1f),
                )
            }

            DawnTextField(
                value = refKey,
                onValueChange = { refKey = it; errorMsg = null; saveState = DawnButtonState.Idle },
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
                icon = Icons.Outlined.Key,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    val safeChannel = channel.trim().ifBlank { "openai" }
                    val safeAlias = alias.trim()
                    val safeRef = refKey.trim()
                    val ref = runCatching { CredentialRef(safeRef) }.getOrNull()
                    if (safeAlias.isBlank() || ref == null) {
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
                            healthy = true,
                        ),
                    )
                    alias = ""
                    refKey = ""
                    errorMsg = null
                    saveState = DawnButtonState.Success(savedText)
                },
            )
            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}
