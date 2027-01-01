package com.huayu.agent.feature.artifacts

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Difference
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.Image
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.huayu.agent.bridge.contracts.AuthzPlane
import com.huayu.agent.bridge.contracts.CoreRpcClient
import com.huayu.agent.bridge.contracts.CoreRpcRequest
import com.huayu.agent.design.DawnActionButton
import com.huayu.agent.design.DawnBottomSheet
import com.huayu.agent.design.DawnCorners
import com.huayu.agent.design.DawnDialog
import com.huayu.agent.design.DawnIconBadge
import com.huayu.agent.design.DawnInlineErrorBanner
import com.huayu.agent.design.DawnPalette
import com.huayu.agent.design.DawnSegmentedControl
import com.huayu.agent.design.DawnTextStyles
import com.huayu.agent.design.DawnTopBarIconSlot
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
 * Artifact index screen supporting local Markdown / Code / Diff / Image previews and SAF export.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ArtifactsScreen(
    rpcClient: CoreRpcClient? = null,
    onExportArtifact: (ArtifactIndexItem) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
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

    val filtered = items.filter { item ->
        when (filter) {
            ArtifactFilter.All -> true
            ArtifactFilter.Markdown -> item.kind == ArtifactKind.Markdown
            ArtifactFilter.Code -> item.kind == ArtifactKind.Code
            ArtifactFilter.Diff -> item.kind == ArtifactKind.Diff
            ArtifactFilter.Image -> item.kind == ArtifactKind.Image
        }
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
                text = stringResource(R.string.artifacts_title),
                style = DawnTextStyles.appBarTitle,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(R.string.artifacts_subtitle),
                style = DawnTextStyles.caption,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        DawnSegmentedControl(
            options = ArtifactFilter.entries,
            selected = filter,
            labelOf = { f ->
                when (f) {
                    ArtifactFilter.All -> labelAll
                    ArtifactFilter.Markdown -> labelMd
                    ArtifactFilter.Code -> labelCode
                    ArtifactFilter.Diff -> labelDiff
                    ArtifactFilter.Image -> labelImg
                }
            },
            onSelect = { filter = it },
        )

        DawnInlineErrorBanner(message = errorMsg, onDismiss = { errorMsg = null })
        if (!bannerMsg.isNullOrBlank()) {
            Surface(
                color = DawnPalette.successSoft(),
                shape = RoundedCornerShape(DawnCorners.banner),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = bannerMsg.orEmpty(),
                    style = DawnTextStyles.inlineBanner,
                    color = DawnPalette.success(),
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }

        if (filtered.isEmpty()) {
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(R.string.artifacts_empty),
                    style = DawnTextStyles.body,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(vertical = 2.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(filtered, key = { it.id }) { art ->
                    Surface(
                        color = DawnPalette.cardBg(),
                        shape = RoundedCornerShape(DawnCorners.card),
                        border = BorderStroke(0.75.dp, DawnPalette.hairline()),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(DawnCorners.card))
                            .clickable {
                                if (!isNormalizedRelPath(art.relPath)) {
                                    errorMsg = unsafePathMsg
                                } else {
                                    errorMsg = null
                                    previewing = art
                                }
                            },
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            DawnIconBadge(
                                icon = when (art.kind) {
                                    ArtifactKind.Markdown -> Icons.Outlined.Description
                                    ArtifactKind.Code -> Icons.Outlined.Code
                                    ArtifactKind.Diff -> Icons.Outlined.Difference
                                    ArtifactKind.Image -> Icons.Outlined.Image
                                },
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = art.name,
                                    style = DawnTextStyles.controlLabel,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = art.relPath,
                                    style = DawnTextStyles.mono,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = stringResource(R.string.artifacts_size_sha, art.sizeLabel, art.sha256Short),
                                    style = DawnTextStyles.fieldLabel,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            DawnTopBarIconSlot(
                                icon = Icons.Outlined.FileDownload,
                                contentDescription = stringResource(R.string.artifacts_action_export),
                                onClick = {
                                    if (!isNormalizedRelPath(art.relPath)) {
                                        errorMsg = unsafePathMsg
                                        return@DawnTopBarIconSlot
                                    }
                                    onExportArtifact(art)
                                    bannerMsg = String.format(exportNoticeTemplate, art.name)
                                    scope.launch {
                                        rpcClient?.call(
                                            CoreRpcRequest(
                                                requestId = "exp_${UUID.randomUUID()}",
                                                plane = AuthzPlane.Data,
                                                method = "artifact.export",
                                                idempotencyKey = "idem-exp-${art.id}-${System.currentTimeMillis()}",
                                                paramsJson = """{"artifactId":"${art.id}","relPath":"${art.relPath}"}""",
                                            ),
                                        )
                                    }
                                },
                            )
                            DawnTopBarIconSlot(
                                icon = Icons.Outlined.DeleteOutline,
                                contentDescription = stringResource(R.string.artifacts_action_delete),
                                tint = DawnPalette.errorFg(),
                                onClick = { pendingDelete = art },
                            )
                        }
                    }
                }
            }
        }
    }

    previewing?.let { art ->
        DawnBottomSheet(
            onDismissRequest = { previewing = null },
            title = art.name,
            subtitle = art.relPath,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when (art.kind) {
                    ArtifactKind.Markdown -> {
                        Surface(
                            color = DawnPalette.cardBg(),
                            shape = RoundedCornerShape(DawnCorners.control),
                            border = BorderStroke(0.75.dp, DawnPalette.hairline()),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = art.previewBody,
                                style = DawnTextStyles.body,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                    }

                    ArtifactKind.Code -> {
                        Surface(
                            color = DawnPalette.trackBg(),
                            shape = RoundedCornerShape(DawnCorners.control),
                            border = BorderStroke(0.75.dp, DawnPalette.hairline()),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = art.previewBody,
                                style = DawnTextStyles.mono,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                    }

                    ArtifactKind.Diff -> {
                        Surface(
                            color = DawnPalette.trackBg(),
                            shape = RoundedCornerShape(DawnCorners.control),
                            border = BorderStroke(0.75.dp, DawnPalette.hairline()),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.padding(10.dp)) {
                                art.previewBody.lines().forEach { line ->
                                    val lineColor = when {
                                        line.startsWith("+") -> DawnPalette.success()
                                        line.startsWith("-") -> DawnPalette.errorFg()
                                        line.startsWith("@@") -> DawnPalette.accent()
                                        else -> MaterialTheme.colorScheme.onSurfaceVariant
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
                            color = DawnPalette.trackBg(),
                            shape = RoundedCornerShape(DawnCorners.card),
                            border = BorderStroke(0.75.dp, DawnPalette.hairline()),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(160.dp),
                        ) {
                            Column(
                                modifier = Modifier.fillMaxSize(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Image,
                                    contentDescription = null,
                                    tint = DawnPalette.accent(),
                                    modifier = Modifier.size(34.dp),
                                )
                                Text(
                                    text = stringResource(R.string.artifacts_image_meta, art.previewBody),
                                    style = DawnTextStyles.caption,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                DawnActionButton(
                    text = stringResource(R.string.artifacts_action_export),
                    icon = Icons.Outlined.FileDownload,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        onExportArtifact(art)
                        bannerMsg = String.format(exportNoticeTemplate, art.name)
                        previewing = null
                    },
                )
            }
        }
    }

    pendingDelete?.let { target ->
        DawnDialog(
            onDismissRequest = { pendingDelete = null },
            title = stringResource(R.string.artifacts_delete_title),
            confirmLabel = stringResource(R.string.artifacts_delete_confirm),
            destructive = true,
            onConfirm = {
                items = items.filterNot { it.id == target.id }
                scope.launch {
                    rpcClient?.call(
                        CoreRpcRequest(
                            requestId = "del_${UUID.randomUUID()}",
                            plane = AuthzPlane.Data,
                            method = "artifact.delete",
                            idempotencyKey = "idem-del-${target.id}",
                            paramsJson = """{"artifactId":"${target.id}"}""",
                        ),
                    )
                }
                pendingDelete = null
            },
        ) {
            Text(
                text = stringResource(R.string.artifacts_delete_body, target.name),
                style = DawnTextStyles.body,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
