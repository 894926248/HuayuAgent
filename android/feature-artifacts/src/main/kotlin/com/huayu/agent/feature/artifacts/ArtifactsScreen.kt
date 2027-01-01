package com.huayu.agent.feature.artifacts

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.huayu.agent.bridge.contracts.AuthzPlane
import com.huayu.agent.bridge.contracts.CoreRpcClient
import com.huayu.agent.bridge.contracts.CoreRpcRequest
import com.huayu.agent.design.DawnActionButton
import com.huayu.agent.design.DawnBottomSheet
import com.huayu.agent.design.DawnCorners
import com.huayu.agent.design.DawnDialog
import com.huayu.agent.design.DawnDropdownDivider
import com.huayu.agent.design.DawnDropdownMenu
import com.huayu.agent.design.DawnDropdownMenuItem
import com.huayu.agent.design.DawnEmptyState
import com.huayu.agent.design.DawnFileBadgeIcon
import com.huayu.agent.design.DawnFileKind
import com.huayu.agent.design.DawnGhostButton
import com.huayu.agent.design.DawnGroupDivider
import com.huayu.agent.design.DawnInlineErrorBanner
import com.huayu.agent.design.DawnPalette
import com.huayu.agent.design.DawnSearchPill
import com.huayu.agent.design.DawnSectionGroup
import com.huayu.agent.design.DawnSpacing
import com.huayu.agent.design.DawnTextStyles
import com.huayu.agent.design.DawnUnderlineTabs
import java.util.UUID
import kotlinx.coroutines.launch

enum class ArtifactKind {
    Markdown,
    Code,
    Diff,
    Image,
}

private enum class ArtifactFilter {
    All,
    Markdown,
    Code,
    Diff,
    Image,
}

@Immutable
data class ArtifactIndexItem(
    val id: String,
    val name: String,
    val relPath: String,
    val kind: ArtifactKind,
    val sizeLabel: String,
    val sha256Short: String,
    val previewBody: String,
)

private fun isNormalizedRelPath(raw: String): Boolean {
    if (raw.isBlank() || raw.startsWith('/') || raw.startsWith('\\') || raw.contains('\u0000')) return false
    return raw.replace('\\', '/').split('/').none { it == ".." || it.isEmpty() }
}

private fun escapeJson(raw: String): String =
    raw.replace("\\", "\\\\").replace("\"", "\\\"")

private fun ArtifactKind.toDawnFileKind(): DawnFileKind = when (this) {
    ArtifactKind.Markdown -> DawnFileKind.MD
    ArtifactKind.Code -> DawnFileKind.CODE
    ArtifactKind.Diff -> DawnFileKind.DIFF
    ArtifactKind.Image -> DawnFileKind.IMG
}

private fun defaultArtifacts(): List<ArtifactIndexItem> = listOf(
    ArtifactIndexItem(
        id = "art_md",
        name = "W3-C-summary.md",
        relPath = "w3c/W3-C-summary.md",
        kind = ArtifactKind.Markdown,
        sizeLabel = "2.1 KB",
        sha256Short = "9f1c2e4a",
        previewBody = "# Wave 3 UI Summary\n- WorkBuddy layout assembled\n- 100% DawnUI controls\n- zh-CN / en-US resources wired",
    ),
    ArtifactIndexItem(
        id = "art_code",
        name = "DawnMotion.kt",
        relPath = "design-dawn/DawnMotion.kt",
        kind = ArtifactKind.Code,
        sizeLabel = "1.4 KB",
        sha256Short = "4b7d8a10",
        previewBody = "object DawnMotion {\n    val SpringOvershoot = CubicBezierEasing(0.34f, 1.56f, 0.64f, 1.0f)\n}",
    ),
    ArtifactIndexItem(
        id = "art_diff",
        name = "settings.gradle.kts.diff",
        relPath = "android/settings.gradle.kts.diff",
        kind = ArtifactKind.Diff,
        sizeLabel = "0.4 KB",
        sha256Short = "c31a5590",
        previewBody = "@@ -24,3 +24,9 @@\n     \":platform-browser\",\n+    \":app\",\n+    \":feature-chat\",\n+    \":feature-items\",\n )",
    ),
    ArtifactIndexItem(
        id = "art_img",
        name = "workbench-preview.png",
        relPath = "captures/workbench-preview.png",
        kind = ArtifactKind.Image,
        sizeLabel = "148 KB",
        sha256Short = "77de01bb",
        previewBody = "1080x2400 · PNG · sRGB",
    ),
)

/**
 * WorkBuddy-mobile-aligned artifact library screen with search pill, underline tabs,
 * borderless file rows, overflow menu, and detail preview bottom sheet.
 * The top bar is rendered uniformly by the host shell (`DawnPageTopBar`).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ArtifactsScreen(
    rpcClient: CoreRpcClient? = null,
    onExportArtifact: (ArtifactIndexItem) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(ArtifactFilter.All) }
    var items by remember { mutableStateOf(defaultArtifacts()) }
    var previewing by remember { mutableStateOf<ArtifactIndexItem?>(null) }
    var pendingDelete by remember { mutableStateOf<ArtifactIndexItem?>(null) }
    var bannerMsg by remember { mutableStateOf<String?>(null) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    val unsafePathMsg = stringResource(R.string.artifacts_unsafe_path)
    val exportNoticeTemplate = stringResource(R.string.artifacts_exported_notice)

    val labelAll = stringResource(R.string.artifacts_filter_all)
    val labelMd = stringResource(R.string.artifacts_filter_markdown)
    val labelCode = stringResource(R.string.artifacts_filter_code)
    val labelDiff = stringResource(R.string.artifacts_filter_diff)
    val labelImg = stringResource(R.string.artifacts_filter_image)

    val kindLabelMd = stringResource(R.string.artifacts_kind_markdown)
    val kindLabelCode = stringResource(R.string.artifacts_kind_code)
    val kindLabelDiff = stringResource(R.string.artifacts_kind_diff)
    val kindLabelImg = stringResource(R.string.artifacts_kind_image)

    fun kindLabelOf(kind: ArtifactKind): String = when (kind) {
        ArtifactKind.Markdown -> kindLabelMd
        ArtifactKind.Code -> kindLabelCode
        ArtifactKind.Diff -> kindLabelDiff
        ArtifactKind.Image -> kindLabelImg
    }

    fun openPreview(art: ArtifactIndexItem) {
        if (!isNormalizedRelPath(art.relPath)) {
            errorMsg = unsafePathMsg
        } else {
            errorMsg = null
            previewing = art
        }
    }

    fun triggerExport(art: ArtifactIndexItem) {
        if (!isNormalizedRelPath(art.relPath)) {
            errorMsg = unsafePathMsg
            return
        }
        errorMsg = null
        onExportArtifact(art)
        bannerMsg = String.format(exportNoticeTemplate, art.name)
        scope.launch {
            rpcClient?.call(
                CoreRpcRequest(
                    requestId = "exp_${UUID.randomUUID()}",
                    plane = AuthzPlane.Data,
                    method = "artifact.export",
                    idempotencyKey = "idem-exp-${art.id}-${System.currentTimeMillis()}",
                    paramsJson = """{"artifactId":"${escapeJson(art.id)}","relPath":"${escapeJson(art.relPath)}"}""",
                ),
            )
        }
    }

    val normalizedQuery = query.trim()
    val filtered = remember(items, filter, normalizedQuery) {
        items.filter { item ->
            val matchesFilter = when (filter) {
                ArtifactFilter.All -> true
                ArtifactFilter.Markdown -> item.kind == ArtifactKind.Markdown
                ArtifactFilter.Code -> item.kind == ArtifactKind.Code
                ArtifactFilter.Diff -> item.kind == ArtifactKind.Diff
                ArtifactFilter.Image -> item.kind == ArtifactKind.Image
            }
            val matchesQuery = normalizedQuery.isEmpty() ||
                item.name.contains(normalizedQuery, ignoreCase = true) ||
                item.relPath.contains(normalizedQuery, ignoreCase = true)
            matchesFilter && matchesQuery
        }
    }
    val hasActiveFilter = filter != ArtifactFilter.All || normalizedQuery.isNotEmpty()

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(DawnPalette.bgCanvas()),
    ) {
        DawnSearchPill(
            value = query,
            onValueChange = { query = it },
            placeholder = stringResource(R.string.artifacts_search_placeholder),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            modifier = Modifier.padding(
                start = DawnSpacing.screenH,
                end = DawnSpacing.screenH,
                top = DawnSpacing.sm,
                bottom = DawnSpacing.xs,
            ),
        )

        DawnUnderlineTabs(
            tabs = ArtifactFilter.entries,
            selected = filter,
            labelOf = { tab ->
                when (tab) {
                    ArtifactFilter.All -> labelAll
                    ArtifactFilter.Markdown -> labelMd
                    ArtifactFilter.Code -> labelCode
                    ArtifactFilter.Diff -> labelDiff
                    ArtifactFilter.Image -> labelImg
                }
            },
            onSelect = { filter = it },
        )

        HorizontalDivider(
            thickness = 0.5.dp,
            color = DawnPalette.subtleDivider(),
        )

        if (!errorMsg.isNullOrBlank()) {
            DawnInlineErrorBanner(
                message = errorMsg,
                onDismiss = { errorMsg = null },
                modifier = Modifier.padding(
                    start = DawnSpacing.screenH,
                    end = DawnSpacing.screenH,
                    top = DawnSpacing.sm,
                ),
            )
        }

        if (!bannerMsg.isNullOrBlank()) {
            Surface(
                color = DawnPalette.bgSurface(),
                shape = RoundedCornerShape(DawnCorners.banner),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = DawnSpacing.screenH,
                        end = DawnSpacing.screenH,
                        top = DawnSpacing.sm,
                    ),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(DawnPalette.textPrimary().copy(alpha = 0.85f)),
                    )
                    Text(
                        text = bannerMsg.orEmpty(),
                        style = DawnTextStyles.inlineBanner,
                        color = DawnPalette.textSecondary(),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .clickable(role = Role.Button) { bannerMsg = null },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Close,
                            contentDescription = stringResource(R.string.artifacts_action_dismiss),
                            tint = DawnPalette.textMuted(),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }

        if (filtered.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                DawnEmptyState(
                    icon = Icons.Outlined.FolderOpen,
                    title = stringResource(
                        if (hasActiveFilter) {
                            R.string.artifacts_empty_filtered_title
                        } else {
                            R.string.artifacts_empty_title
                        },
                    ),
                    subtitle = stringResource(
                        if (hasActiveFilter) {
                            R.string.artifacts_empty_filtered_subtitle
                        } else {
                            R.string.artifacts_empty_subtitle
                        },
                    ),
                    content = if (hasActiveFilter) {
                        {
                            DawnGhostButton(
                                text = stringResource(R.string.artifacts_action_clear_filters),
                                onClick = {
                                    query = ""
                                    filter = ArtifactFilter.All
                                },
                            )
                        }
                    } else {
                        null
                    },
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(
                    horizontal = DawnSpacing.screenH,
                    vertical = DawnSpacing.md,
                ),
            ) {
                item(key = "artifacts_group") {
                    DawnSectionGroup {
                        filtered.forEach { art ->
                            ArtifactLibraryRow(
                                item = art,
                                metaText = stringResource(
                                    R.string.artifacts_type_size,
                                    kindLabelOf(art.kind),
                                    art.sizeLabel,
                                ),
                                onClick = { openPreview(art) },
                                onPreview = { openPreview(art) },
                                onExport = { triggerExport(art) },
                                onDelete = { pendingDelete = art },
                            )
                        }
                    }
                }
            }
        }
    }

    previewing?.let { art ->
        ArtifactPreviewSheet(
            item = art,
            kindLabel = kindLabelOf(art.kind),
            onDismiss = { previewing = null },
            onExport = {
                triggerExport(art)
                previewing = null
            },
        )
    }

    pendingDelete?.let { target ->
        DawnDialog(
            onDismissRequest = { pendingDelete = null },
            title = stringResource(R.string.artifacts_delete_title),
            confirmLabel = stringResource(R.string.artifacts_delete_confirm),
            destructive = true,
            onConfirm = {
                items = items.filterNot { it.id == target.id }
                if (previewing?.id == target.id) {
                    previewing = null
                }
                scope.launch {
                    rpcClient?.call(
                        CoreRpcRequest(
                            requestId = "del_${UUID.randomUUID()}",
                            plane = AuthzPlane.Data,
                            method = "artifact.delete",
                            idempotencyKey = "idem-del-${target.id}",
                            paramsJson = """{"artifactId":"${escapeJson(target.id)}"}""",
                        ),
                    )
                }
                pendingDelete = null
            },
        ) {
            Text(
                text = stringResource(R.string.artifacts_delete_body, target.name),
                style = DawnTextStyles.body,
                color = DawnPalette.textSecondary(),
            )
        }
    }
}

@Composable
private fun ArtifactLibraryRow(
    item: ArtifactIndexItem,
    metaText: String,
    onClick: () -> Unit,
    onPreview: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = DawnSpacing.screenH, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        DawnFileBadgeIcon(
            kind = item.kind.toDawnFileKind(),
            size = 22.dp,
        )

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = item.name,
                style = DawnTextStyles.rowTitle,
                color = DawnPalette.textPrimary(),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = metaText,
                style = DawnTextStyles.captionText,
                color = DawnPalette.textMuted(),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Box {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button) { menuExpanded = true },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Outlined.MoreHoriz,
                    contentDescription = stringResource(R.string.artifacts_action_more),
                    tint = DawnPalette.textMuted(),
                    modifier = Modifier.size(20.dp),
                )
            }

            DawnDropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
            ) {
                DawnDropdownMenuItem(
                    text = stringResource(R.string.artifacts_action_preview),
                    icon = Icons.Outlined.Visibility,
                    onClick = {
                        menuExpanded = false
                        onPreview()
                    },
                )
                DawnDropdownMenuItem(
                    text = stringResource(R.string.artifacts_action_export),
                    icon = Icons.Outlined.FileDownload,
                    onClick = {
                        menuExpanded = false
                        onExport()
                    },
                )
                DawnDropdownDivider()
                DawnDropdownMenuItem(
                    text = stringResource(R.string.artifacts_action_delete),
                    icon = Icons.Outlined.DeleteOutline,
                    destructive = true,
                    onClick = {
                        menuExpanded = false
                        onDelete()
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ArtifactPreviewSheet(
    item: ArtifactIndexItem,
    kindLabel: String,
    onDismiss: () -> Unit,
    onExport: () -> Unit,
) {
    DawnBottomSheet(
        onDismissRequest = onDismiss,
        title = item.name,
        subtitle = stringResource(R.string.artifacts_type_size, kindLabel, item.sizeLabel),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = DawnSpacing.screenH, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            when (item.kind) {
                ArtifactKind.Markdown -> {
                    Surface(
                        color = DawnPalette.bgSurface(),
                        shape = RoundedCornerShape(DawnCorners.tile),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = item.previewBody,
                            style = DawnTextStyles.bodyText,
                            color = DawnPalette.textPrimary(),
                            modifier = Modifier.padding(14.dp),
                        )
                    }
                }

                ArtifactKind.Code -> {
                    Surface(
                        color = DawnPalette.bgSurfaceSubtle(),
                        shape = RoundedCornerShape(DawnCorners.tile),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = item.previewBody,
                            style = DawnTextStyles.mono,
                            color = DawnPalette.textPrimary(),
                            modifier = Modifier.padding(14.dp),
                        )
                    }
                }

                ArtifactKind.Diff -> {
                    Surface(
                        color = DawnPalette.bgSurfaceSubtle(),
                        shape = RoundedCornerShape(DawnCorners.tile),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            item.previewBody.lines().forEach { line ->
                                val lineColor = when {
                                    line.startsWith("+") -> DawnPalette.success()
                                    line.startsWith("-") -> DawnPalette.errorFg()
                                    line.startsWith("@@") -> DawnPalette.textMuted()
                                    else -> DawnPalette.textSecondary()
                                }
                                Text(
                                    text = line,
                                    style = DawnTextStyles.mono,
                                    color = lineColor,
                                )
                            }
                        }
                    }
                }

                ArtifactKind.Image -> {
                    Surface(
                        color = DawnPalette.bgSurfaceSubtle(),
                        shape = RoundedCornerShape(DawnCorners.card),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(168.dp),
                    ) {
                        Column(
                            modifier = Modifier.fillMaxSize(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Image,
                                contentDescription = null,
                                tint = DawnPalette.textSecondary(),
                                modifier = Modifier.size(36.dp),
                            )
                            Text(
                                text = stringResource(R.string.artifacts_image_meta, item.previewBody),
                                style = DawnTextStyles.captionText,
                                color = DawnPalette.textSecondary(),
                            )
                        }
                    }
                }
            }

            DawnSectionGroup(
                header = stringResource(R.string.artifacts_details_header),
            ) {
                SelectionContainer {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        ArtifactMetaRow(
                            label = stringResource(R.string.artifacts_meta_path),
                            value = item.relPath,
                        )
                        DawnGroupDivider()
                        ArtifactMetaRow(
                            label = stringResource(R.string.artifacts_meta_sha),
                            value = item.sha256Short,
                        )
                    }
                }
            }

            DawnActionButton(
                text = stringResource(R.string.artifacts_action_export),
                icon = Icons.Outlined.FileDownload,
                modifier = Modifier.fillMaxWidth(),
                onClick = onExport,
            )

            Spacer(modifier = Modifier.height(2.dp))
        }
    }
}

@Composable
private fun ArtifactMetaRow(
    label: String,
    value: String,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = DawnSpacing.lg, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = label,
            style = DawnTextStyles.fieldLabel,
            color = DawnPalette.textMuted(),
        )
        Text(
            text = value,
            style = DawnTextStyles.mono,
            color = DawnPalette.textPrimary(),
        )
    }
}
