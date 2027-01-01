package com.huayu.agent.feature.items

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.RestartAlt
import com.huayu.agent.design.DawnRoundedIcons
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.huayu.agent.design.DawnActionButton
import com.huayu.agent.design.DawnBadgeTone
import com.huayu.agent.design.DawnBottomSheet
import com.huayu.agent.design.DawnDialog
import com.huayu.agent.design.DawnGhostButton
import com.huayu.agent.design.DawnGroupDivider
import com.huayu.agent.design.DawnInlineErrorBanner
import com.huayu.agent.design.DawnListRow
import com.huayu.agent.design.DawnPalette
import com.huayu.agent.design.DawnProcessToggleRow
import com.huayu.agent.design.DawnSectionGroup
import com.huayu.agent.design.DawnSpacing
import com.huayu.agent.design.DawnStatusBadge
import com.huayu.agent.design.DawnSwitchRow
import com.huayu.agent.design.DawnTextField
import com.huayu.agent.design.DawnTextStyles

@Composable
internal fun CreateProjectDialog(
    onDismiss: () -> Unit,
    onCreate: (String, String, String) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var path by remember { mutableStateOf("/storage/emulated/0/Projects/") }
    var rules by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    val invalidMsg = stringResource(R.string.items_projects_path_invalid)

    DawnDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.items_projects_create),
        confirmLabel = stringResource(R.string.items_projects_create_confirm),
        icon = DawnRoundedIcons.Folder,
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
            placeholder = stringResource(R.string.items_projects_rules_placeholder),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProjectDetailSheet(
    project: LocalProjectRecord,
    isActive: Boolean,
    onSetActive: () -> Unit,
    onDismiss: () -> Unit,
) {
    val resolvedName = project.nameResId?.let { stringResource(it) } ?: project.name
    val resolvedRules = project.rulesResId?.let { stringResource(it) }
        ?: project.rulesSummary.ifBlank { stringResource(R.string.items_rules_bound) }

    DawnBottomSheet(
        onDismissRequest = onDismiss,
        title = resolvedName,
        subtitle = shortWorkspacePath(project.workspacePath),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = DawnSpacing.screenH, vertical = DawnSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(DawnSpacing.md),
        ) {
            DawnSectionGroup {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = DawnSpacing.lg, vertical = DawnSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = stringResource(R.string.items_projects_path_label),
                        style = DawnTextStyles.captionText,
                        color = DawnPalette.textSecondary(),
                    )
                    Text(
                        text = project.workspacePath,
                        style = DawnTextStyles.mono,
                        color = DawnPalette.textPrimary(),
                    )
                }
                DawnGroupDivider()
                DawnListRow(
                    title = stringResource(R.string.items_rules_bound),
                    subtitle = resolvedRules,
                    showDivider = true,
                )
                DawnListRow(
                    title = stringResource(R.string.items_projects_capabilities_label),
                    trailing = {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (project.gitEnabled) {
                                DawnStatusBadge(
                                    text = stringResource(R.string.items_projects_git_badge),
                                    tone = DawnBadgeTone.Neutral,
                                )
                            }
                            if (project.buildEnabled) {
                                DawnStatusBadge(
                                    text = stringResource(R.string.items_projects_build_badge),
                                    tone = DawnBadgeTone.Neutral,
                                )
                            }
                        }
                    },
                )
            }

            if (isActive) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    DawnStatusBadge(
                        text = stringResource(R.string.items_projects_active),
                        tone = DawnBadgeTone.Success,
                    )
                }
            } else {
                DawnActionButton(
                    text = stringResource(R.string.items_projects_set_active),
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        onSetActive()
                        onDismiss()
                    },
                )
            }
            Spacer(modifier = Modifier.height(DawnSpacing.xs))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TemplateSlotSheet(
    slot: BotTemplateSlot,
    icon: ImageVector,
    tint: Color,
    containerColor: Color,
    onSelectModel: (String) -> Unit,
    onToggleOverride: (Boolean) -> Unit,
    onAutoFill: () -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit,
) {
    val slotName = slot.nameResId?.let { stringResource(it) } ?: slot.roleLabel
    val slotDesc = slot.descResId?.let { stringResource(it) }.orEmpty()
    val unassignedLabel = stringResource(R.string.items_template_model_unassigned)
    val catalogEmptyNotice = stringResource(R.string.items_template_catalog_empty)
    var showTechDetails by remember(slot.slotId) { mutableStateOf(false) }
    var sheetNotice by remember(slot.slotId) { mutableStateOf<String?>(null) }

    DawnBottomSheet(
        onDismissRequest = onDismiss,
        title = slotName,
        subtitle = slotDesc.ifBlank { null },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = DawnSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(DawnSpacing.lg),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = DawnSpacing.screenH),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(DawnSpacing.md),
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(containerColor),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = tint,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = slotName,
                        style = DawnTextStyles.rowTitle,
                        color = DawnPalette.textPrimary(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = slot.modelId.trim().ifEmpty { unassignedLabel },
                        style = DawnTextStyles.captionText,
                        color = DawnPalette.textSecondary(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val statusLabel = when {
                    slot.userOverridden -> stringResource(R.string.items_template_status_override)
                    slot.contextWindow != null -> stringResource(R.string.items_template_status_ready)
                    else -> stringResource(R.string.items_template_status_unverified)
                }
                val statusTone = when {
                    slot.userOverridden -> DawnBadgeTone.Info
                    slot.contextWindow != null -> DawnBadgeTone.Success
                    else -> DawnBadgeTone.Warning
                }
                DawnStatusBadge(text = statusLabel, tone = statusTone)
            }

            Column(verticalArrangement = Arrangement.spacedBy(DawnSpacing.sm)) {
                Text(
                    text = stringResource(R.string.items_template_sheet_model_empty),
                    style = DawnTextStyles.captionText,
                    color = DawnPalette.textMuted(),
                    modifier = Modifier.padding(horizontal = DawnSpacing.screenH),
                )
                DawnTextField(
                    value = slot.modelId,
                    onValueChange = {
                        sheetNotice = null
                        onSelectModel(it)
                    },
                    label = stringResource(R.string.items_template_sheet_model_label),
                    placeholder = stringResource(R.string.items_template_sheet_model_placeholder),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = DawnSpacing.screenH),
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = DawnSpacing.screenH),
                verticalArrangement = Arrangement.spacedBy(DawnSpacing.sm),
            ) {
                DawnSectionGroup {
                    Box(modifier = Modifier.padding(horizontal = DawnSpacing.md, vertical = DawnSpacing.xs)) {
                        DawnSwitchRow(
                            title = stringResource(R.string.items_template_sheet_override_label),
                            subtitle = stringResource(R.string.items_template_sheet_override_desc),
                            checked = slot.userOverridden,
                            onCheckedChange = onToggleOverride,
                        )
                    }
                }

                DawnProcessToggleRow(
                    label = stringResource(R.string.items_template_sheet_tech_toggle),
                    expanded = showTechDetails,
                    onToggle = { showTechDetails = !showTechDetails },
                ) {
                    DawnSectionGroup {
                        DawnListRow(
                            title = stringResource(R.string.items_template_tech_revision),
                            trailing = {
                                Text(
                                    text = stringResource(R.string.items_template_revision_value, slot.revision),
                                    style = DawnTextStyles.captionText,
                                    color = DawnPalette.textSecondary(),
                                )
                            },
                            showDivider = true,
                        )
                        DawnListRow(
                            title = stringResource(R.string.items_template_tech_ctx_window),
                            trailing = {
                                Text(
                                    text = slot.contextWindow ?: "—",
                                    style = DawnTextStyles.captionText,
                                    color = DawnPalette.textSecondary(),
                                )
                            },
                            showDivider = true,
                        )
                        DawnListRow(
                            title = stringResource(R.string.items_template_tech_max_out),
                            trailing = {
                                Text(
                                    text = slot.maxOutput ?: "—",
                                    style = DawnTextStyles.captionText,
                                    color = DawnPalette.textSecondary(),
                                )
                            },
                            showDivider = true,
                        )
                        DawnListRow(
                            title = stringResource(R.string.items_template_tech_price),
                            trailing = {
                                Text(
                                    text = slot.refPrice ?: "—",
                                    style = DawnTextStyles.captionText,
                                    color = DawnPalette.textSecondary(),
                                )
                            },
                            showDivider = true,
                        )
                        DawnListRow(
                            title = stringResource(R.string.items_template_tech_endpoint),
                            trailing = {
                                DawnStatusBadge(
                                    text = if (slot.endpointUnverified) {
                                        stringResource(R.string.items_template_status_unverified)
                                    } else {
                                        stringResource(R.string.items_template_status_ready)
                                    },
                                    tone = if (slot.endpointUnverified) DawnBadgeTone.Warning else DawnBadgeTone.Success,
                                )
                            },
                        )
                    }
                }
            }

            DawnInlineErrorBanner(
                message = sheetNotice,
                onDismiss = { sheetNotice = null },
                modifier = Modifier.padding(horizontal = DawnSpacing.screenH),
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = DawnSpacing.screenH),
                horizontalArrangement = Arrangement.spacedBy(DawnSpacing.sm),
            ) {
                DawnGhostButton(
                    text = stringResource(R.string.items_template_reset),
                    icon = Icons.Rounded.RestartAlt,
                    onClick = {
                        sheetNotice = null
                        onReset()
                    },
                )
                DawnActionButton(
                    text = stringResource(R.string.items_template_autofill),
                    icon = Icons.Rounded.AutoAwesome,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        sheetNotice = catalogEmptyNotice
                        onAutoFill()
                    },
                )
            }
            Spacer(modifier = Modifier.height(DawnSpacing.xs))
        }
    }
}
