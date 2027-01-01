package com.huayu.agent.design

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Soft, genuinely rounded linear & filled vector icons aligned with WorkBuddy mobile.
 * Every stroke uses [StrokeCap.Round] and [StrokeJoin.Round] with generous corner radii
 * to avoid boxy sharp-edged Material Outlined glyphs.
 */
object DawnRoundedIcons {
    private val Ink = SolidColor(Color(0xFF000000))
    private const val STROKE = 1.85f
    private const val STROKE_THIN = 1.75f

    val NavChat: ImageVector by lazy {
        ImageVector.Builder("DawnNavChat", 24.dp, 24.dp, 24f, 24f).apply {
            path(
                fill = null,
                stroke = Ink,
                strokeLineWidth = STROKE,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(12f, 3.8f)
                curveTo(17.1f, 3.8f, 20.4f, 6.85f, 20.4f, 11.2f)
                curveTo(20.4f, 15.55f, 17.1f, 18.6f, 12f, 18.6f)
                curveTo(10.65f, 18.6f, 9.45f, 18.4f, 8.38f, 18.02f)
                lineTo(5.15f, 19.6f)
                curveTo(4.52f, 19.9f, 3.88f, 19.3f, 4.18f, 18.68f)
                lineTo(5.28f, 16.4f)
                curveTo(4.15f, 15.0f, 3.6f, 13.2f, 3.6f, 11.2f)
                curveTo(3.6f, 6.85f, 6.9f, 3.8f, 12f, 3.8f)
                close()
            }
            path(fill = Ink) {
                moveTo(8.5f, 11.2f)
                moveToRelative(-1.05f, 0f)
                arcToRelative(1.05f, 1.05f, 0f, true, true, 2.1f, 0f)
                arcToRelative(1.05f, 1.05f, 0f, true, true, -2.1f, 0f)
                moveTo(12f, 11.2f)
                moveToRelative(-1.05f, 0f)
                arcToRelative(1.05f, 1.05f, 0f, true, true, 2.1f, 0f)
                arcToRelative(1.05f, 1.05f, 0f, true, true, -2.1f, 0f)
                moveTo(15.5f, 11.2f)
                moveToRelative(-1.05f, 0f)
                arcToRelative(1.05f, 1.05f, 0f, true, true, 2.1f, 0f)
                arcToRelative(1.05f, 1.05f, 0f, true, true, -2.1f, 0f)
            }
        }.build()
    }

    val NavChatFilled: ImageVector by lazy {
        ImageVector.Builder("DawnNavChatFilled", 24.dp, 24.dp, 24f, 24f).apply {
            path(
                fill = Ink,
                pathFillType = PathFillType.EvenOdd,
            ) {
                moveTo(12f, 3.1f)
                curveTo(17.5f, 3.1f, 21.1f, 6.45f, 21.1f, 11.15f)
                curveTo(21.1f, 15.85f, 17.5f, 19.2f, 12f, 19.2f)
                curveTo(10.55f, 19.2f, 9.25f, 18.96f, 8.1f, 18.55f)
                lineTo(4.75f, 20.18f)
                curveTo(3.98f, 20.55f, 3.2f, 19.8f, 3.58f, 19.04f)
                lineTo(4.78f, 16.58f)
                curveTo(3.55f, 15.05f, 2.9f, 13.2f, 2.9f, 11.15f)
                curveTo(2.9f, 6.45f, 6.5f, 3.1f, 12f, 3.1f)
                close()
                // Cutout dots
                moveTo(8.5f, 11.15f)
                moveToRelative(-1.15f, 0f)
                arcToRelative(1.15f, 1.15f, 0f, true, true, 2.3f, 0f)
                arcToRelative(1.15f, 1.15f, 0f, true, true, -2.3f, 0f)
                moveTo(12f, 11.15f)
                moveToRelative(-1.15f, 0f)
                arcToRelative(1.15f, 1.15f, 0f, true, true, 2.3f, 0f)
                arcToRelative(1.15f, 1.15f, 0f, true, true, -2.3f, 0f)
                moveTo(15.5f, 11.15f)
                moveToRelative(-1.15f, 0f)
                arcToRelative(1.15f, 1.15f, 0f, true, true, 2.3f, 0f)
                arcToRelative(1.15f, 1.15f, 0f, true, true, -2.3f, 0f)
            }
        }.build()
    }

    val NavClock: ImageVector by lazy {
        ImageVector.Builder("DawnNavClock", 24.dp, 24.dp, 24f, 24f).apply {
            path(
                fill = null,
                stroke = Ink,
                strokeLineWidth = STROKE,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                // Main alarm body circle
                moveTo(12f, 5.75f)
                arcToRelative(7.25f, 7.25f, 0f, true, true, 0f, 14.5f)
                arcToRelative(7.25f, 7.25f, 0f, true, true, 0f, -14.5f)
                close()
                // Alarm bell ears
                moveTo(4.2f, 6.2f)
                lineTo(6.9f, 4.1f)
                moveTo(19.8f, 6.2f)
                lineTo(17.1f, 4.1f)
                // Small rounded feet
                moveTo(7.4f, 18.8f)
                lineTo(6.0f, 20.5f)
                moveTo(16.6f, 18.8f)
                lineTo(18.0f, 20.5f)
                // Hands
                moveTo(12f, 9.4f)
                lineTo(12f, 13.0f)
                lineTo(14.5f, 14.5f)
            }
        }.build()
    }

    val NavClockFilled: ImageVector by lazy {
        ImageVector.Builder("DawnNavClockFilled", 24.dp, 24.dp, 24f, 24f).apply {
            path(
                fill = null,
                stroke = Ink,
                strokeLineWidth = 2.1f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(4.2f, 6.2f)
                lineTo(6.9f, 4.1f)
                moveTo(19.8f, 6.2f)
                lineTo(17.1f, 4.1f)
                moveTo(7.4f, 18.8f)
                lineTo(6.0f, 20.5f)
                moveTo(16.6f, 18.8f)
                lineTo(18.0f, 20.5f)
            }
            path(
                fill = Ink,
                pathFillType = PathFillType.EvenOdd,
            ) {
                moveTo(12f, 5.2f)
                arcToRelative(7.8f, 7.8f, 0f, true, true, 0f, 15.6f)
                arcToRelative(7.8f, 7.8f, 0f, true, true, 0f, -15.6f)
                close()
                // Cutout hands (vertical + angled)
                moveTo(11.1f, 9.3f)
                curveTo(11.1f, 8.8f, 11.5f, 8.4f, 12f, 8.4f)
                curveTo(12.5f, 8.4f, 12.9f, 8.8f, 12.9f, 9.3f)
                lineTo(12.9f, 12.55f)
                lineTo(15.05f, 13.85f)
                curveTo(15.48f, 14.1f, 15.62f, 14.66f, 15.36f, 15.09f)
                curveTo(15.1f, 15.52f, 14.54f, 15.66f, 14.11f, 15.4f)
                lineTo(11.52f, 13.85f)
                curveTo(11.26f, 13.69f, 11.1f, 13.4f, 11.1f, 13.09f)
                close()
            }
        }.build()
    }

    val NavArtifacts: ImageVector by lazy {
        ImageVector.Builder("DawnNavArtifacts", 24.dp, 24.dp, 24f, 24f).apply {
            path(
                fill = null,
                stroke = Ink,
                strokeLineWidth = STROKE,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(3.8f, 8.6f)
                curveTo(3.8f, 6.6f, 5.4f, 5.0f, 7.4f, 5.0f)
                lineTo(9.1f, 5.0f)
                curveTo(9.95f, 5.0f, 10.72f, 5.42f, 11.18f, 6.12f)
                lineTo(11.62f, 6.82f)
                curveTo(12.0f, 7.4f, 12.64f, 7.75f, 13.32f, 7.75f)
                lineTo(16.6f, 7.75f)
                curveTo(18.6f, 7.75f, 20.2f, 9.35f, 20.2f, 11.35f)
                lineTo(20.2f, 15.6f)
                curveTo(20.2f, 17.6f, 18.6f, 19.2f, 16.6f, 19.2f)
                lineTo(7.4f, 19.2f)
                curveTo(5.4f, 19.2f, 3.8f, 17.6f, 3.8f, 15.6f)
                close()
                // Soft inner horizontal line
                moveTo(8.5f, 13.6f)
                lineTo(15.5f, 13.6f)
            }
        }.build()
    }

    val NavArtifactsFilled: ImageVector by lazy {
        ImageVector.Builder("DawnNavArtifactsFilled", 24.dp, 24.dp, 24f, 24f).apply {
            path(
                fill = Ink,
                pathFillType = PathFillType.EvenOdd,
            ) {
                moveTo(3.2f, 8.4f)
                curveTo(3.2f, 6.2f, 4.95f, 4.5f, 7.15f, 4.5f)
                lineTo(9.0f, 4.5f)
                curveTo(9.95f, 4.5f, 10.82f, 4.98f, 11.32f, 5.76f)
                lineTo(11.78f, 6.48f)
                curveTo(12.16f, 7.06f, 12.8f, 7.42f, 13.5f, 7.42f)
                lineTo(16.85f, 7.42f)
                curveTo(19.05f, 7.42f, 20.8f, 9.15f, 20.8f, 11.35f)
                lineTo(20.8f, 15.8f)
                curveTo(20.8f, 18.0f, 19.05f, 19.7f, 16.85f, 19.7f)
                lineTo(7.15f, 19.7f)
                curveTo(4.95f, 19.7f, 3.2f, 18.0f, 3.2f, 15.8f)
                close()
                // Rounded cutout slot
                moveTo(8.8f, 12.7f)
                lineTo(15.2f, 12.7f)
                curveTo(15.72f, 12.7f, 16.12f, 13.1f, 16.12f, 13.6f)
                curveTo(16.12f, 14.1f, 15.72f, 14.5f, 15.2f, 14.5f)
                lineTo(8.8f, 14.5f)
                curveTo(8.28f, 14.5f, 7.88f, 14.1f, 7.88f, 13.6f)
                curveTo(7.88f, 13.1f, 8.28f, 12.7f, 8.8f, 12.7f)
                close()
            }
        }.build()
    }

    val NavPerson: ImageVector by lazy {
        ImageVector.Builder("DawnNavPerson", 24.dp, 24.dp, 24f, 24f).apply {
            path(
                fill = null,
                stroke = Ink,
                strokeLineWidth = STROKE,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                // Soft circular head
                moveTo(12f, 4.3f)
                arcToRelative(3.65f, 3.65f, 0f, true, true, 0f, 7.3f)
                arcToRelative(3.65f, 3.65f, 0f, true, true, 0f, -7.3f)
                close()
                // Soft rounded shoulders pill
                moveTo(5.15f, 18.4f)
                curveTo(5.65f, 15.45f, 8.35f, 13.9f, 12f, 13.9f)
                curveTo(15.65f, 13.9f, 18.35f, 15.45f, 18.85f, 18.4f)
                curveTo(19.0f, 19.25f, 18.32f, 20.0f, 17.45f, 20.0f)
                lineTo(6.55f, 20.0f)
                curveTo(5.68f, 20.0f, 5.0f, 19.25f, 5.15f, 18.4f)
                close()
            }
        }.build()
    }

    val NavPersonFilled: ImageVector by lazy {
        ImageVector.Builder("DawnNavPersonFilled", 24.dp, 24.dp, 24f, 24f).apply {
            path(fill = Ink) {
                moveTo(12f, 3.8f)
                arcToRelative(4.05f, 4.05f, 0f, true, true, 0f, 8.1f)
                arcToRelative(4.05f, 4.05f, 0f, true, true, 0f, -8.1f)
                close()
                moveTo(4.75f, 18.45f)
                curveTo(5.3f, 15.2f, 8.15f, 13.55f, 12f, 13.55f)
                curveTo(15.85f, 13.55f, 18.7f, 15.2f, 19.25f, 18.45f)
                curveTo(19.42f, 19.45f, 18.65f, 20.35f, 17.6f, 20.35f)
                lineTo(6.4f, 20.35f)
                curveTo(5.35f, 20.35f, 4.58f, 19.45f, 4.75f, 18.45f)
                close()
            }
        }.build()
    }

    val Folder: ImageVector by lazy {
        ImageVector.Builder("DawnFolder", 24.dp, 24.dp, 24f, 24f).apply {
            path(
                fill = null,
                stroke = Ink,
                strokeLineWidth = STROKE,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(3.8f, 8.6f)
                curveTo(3.8f, 6.6f, 5.4f, 5.0f, 7.4f, 5.0f)
                lineTo(9.1f, 5.0f)
                curveTo(9.95f, 5.0f, 10.72f, 5.42f, 11.18f, 6.12f)
                lineTo(11.62f, 6.82f)
                curveTo(12.0f, 7.4f, 12.64f, 7.75f, 13.32f, 7.75f)
                lineTo(16.6f, 7.75f)
                curveTo(18.6f, 7.75f, 20.2f, 9.35f, 20.2f, 11.35f)
                lineTo(20.2f, 15.6f)
                curveTo(20.2f, 17.6f, 18.6f, 19.2f, 16.6f, 19.2f)
                lineTo(7.4f, 19.2f)
                curveTo(5.4f, 19.2f, 3.8f, 17.6f, 3.8f, 15.6f)
                close()
            }
        }.build()
    }

    val FolderFiles: ImageVector by lazy {
        ImageVector.Builder("DawnFolderFiles", 24.dp, 24.dp, 24f, 24f).apply {
            path(
                fill = null,
                stroke = Ink,
                strokeLineWidth = STROKE_THIN,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                // Rounded back corner arc
                moveTo(7.2f, 4.6f)
                lineTo(15.6f, 4.6f)
                curveTo(17.9f, 4.6f, 19.7f, 6.4f, 19.7f, 8.7f)
                lineTo(19.7f, 14.3f)
                // Soft rounded front folder
                moveTo(3.7f, 10.5f)
                curveTo(3.7f, 8.6f, 5.2f, 7.1f, 7.1f, 7.1f)
                lineTo(8.5f, 7.1f)
                curveTo(9.2f, 7.1f, 9.85f, 7.45f, 10.22f, 8.05f)
                lineTo(10.58f, 8.62f)
                curveTo(10.9f, 9.1f, 11.42f, 9.4f, 12.0f, 9.4f)
                lineTo(14.1f, 9.4f)
                curveTo(16.0f, 9.4f, 17.5f, 10.9f, 17.5f, 12.8f)
                lineTo(17.5f, 16.0f)
                curveTo(17.5f, 17.9f, 16.0f, 19.4f, 14.1f, 19.4f)
                lineTo(7.1f, 19.4f)
                curveTo(5.2f, 19.4f, 3.7f, 17.9f, 3.7f, 16.0f)
                close()
            }
        }.build()
    }

    val Plan: ImageVector by lazy {
        ImageVector.Builder("DawnPlan", 24.dp, 24.dp, 24f, 24f).apply {
            path(
                fill = null,
                stroke = Ink,
                strokeLineWidth = STROKE,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                // Soft rounded squircle container
                moveTo(8.2f, 3.8f)
                lineTo(15.8f, 3.8f)
                curveTo(18.3f, 3.8f, 20.2f, 5.7f, 20.2f, 8.2f)
                lineTo(20.2f, 15.8f)
                curveTo(20.2f, 18.3f, 18.3f, 20.2f, 15.8f, 20.2f)
                lineTo(8.2f, 20.2f)
                curveTo(5.7f, 20.2f, 3.8f, 18.3f, 3.8f, 15.8f)
                lineTo(3.8f, 8.2f)
                curveTo(3.8f, 5.7f, 5.7f, 3.8f, 8.2f, 3.8f)
                close()
                // Two rounded checklist lines
                moveTo(7.8f, 9.6f)
                lineTo(9.0f, 10.8f)
                lineTo(11.1f, 8.6f)
                moveTo(13.3f, 9.7f)
                lineTo(16.2f, 9.7f)
                moveTo(8.0f, 14.8f)
                lineTo(16.2f, 14.8f)
            }
        }.build()
    }

    val Search: ImageVector by lazy {
        ImageVector.Builder("DawnSearch", 24.dp, 24.dp, 24f, 24f).apply {
            path(
                fill = null,
                stroke = Ink,
                strokeLineWidth = STROKE,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(10.8f, 4.2f)
                arcToRelative(6.6f, 6.6f, 0f, true, true, 0f, 13.2f)
                arcToRelative(6.6f, 6.6f, 0f, true, true, 0f, -13.2f)
                close()
                moveTo(15.8f, 15.8f)
                lineTo(19.6f, 19.6f)
            }
        }.build()
    }

    val Tasks: ImageVector by lazy {
        ImageVector.Builder("DawnTasks", 24.dp, 24.dp, 24f, 24f).apply {
            path(
                fill = null,
                stroke = Ink,
                strokeLineWidth = STROKE,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(12f, 4.0f)
                arcToRelative(8.0f, 8.0f, 0f, true, true, 0f, 16.0f)
                arcToRelative(8.0f, 8.0f, 0f, true, true, 0f, -16.0f)
                close()
                moveTo(12f, 8.0f)
                lineTo(12f, 12.2f)
                lineTo(15.0f, 14.0f)
            }
        }.build()
    }

    val Docs: ImageVector by lazy {
        ImageVector.Builder("DawnDocs", 24.dp, 24.dp, 24f, 24f).apply {
            path(
                fill = null,
                stroke = Ink,
                strokeLineWidth = STROKE,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                // Soft rounded page silhouette
                moveTo(8.5f, 3.8f)
                lineTo(15.5f, 3.8f)
                curveTo(17.9f, 3.8f, 19.5f, 5.4f, 19.5f, 7.8f)
                lineTo(19.5f, 16.2f)
                curveTo(19.5f, 18.6f, 17.9f, 20.2f, 15.5f, 20.2f)
                lineTo(8.5f, 20.2f)
                curveTo(6.1f, 20.2f, 4.5f, 18.6f, 4.5f, 16.2f)
                lineTo(4.5f, 7.8f)
                curveTo(4.5f, 5.4f, 6.1f, 3.8f, 8.5f, 3.8f)
                close()
                // Three soft lines
                moveTo(8.6f, 9.2f)
                lineTo(15.4f, 9.2f)
                moveTo(8.6f, 12.7f)
                lineTo(15.4f, 12.7f)
                moveTo(8.6f, 16.2f)
                lineTo(12.8f, 16.2f)
            }
        }.build()
    }

    val Terminal: ImageVector by lazy {
        ImageVector.Builder("DawnTerminal", 24.dp, 24.dp, 24f, 24f).apply {
            path(
                fill = null,
                stroke = Ink,
                strokeLineWidth = STROKE,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                // Soft rounded pill-box frame
                moveTo(7.8f, 4.5f)
                lineTo(16.2f, 4.5f)
                curveTo(18.7f, 4.5f, 20.5f, 6.3f, 20.5f, 8.8f)
                lineTo(20.5f, 15.2f)
                curveTo(20.5f, 17.7f, 18.7f, 19.5f, 16.2f, 19.5f)
                lineTo(7.8f, 19.5f)
                curveTo(5.3f, 19.5f, 3.5f, 17.7f, 3.5f, 15.2f)
                lineTo(3.5f, 8.8f)
                curveTo(3.5f, 6.3f, 5.3f, 4.5f, 7.8f, 4.5f)
                close()
                // Rounded chevron prompt + underscore
                moveTo(7.9f, 9.4f)
                lineTo(10.8f, 12.0f)
                lineTo(7.9f, 14.6f)
                moveTo(12.4f, 14.6f)
                lineTo(16.0f, 14.6f)
            }
        }.build()
    }

    val Bolt: ImageVector by lazy {
        ImageVector.Builder("DawnBolt", 24.dp, 24.dp, 24f, 24f).apply {
            path(
                fill = null,
                stroke = Ink,
                strokeLineWidth = STROKE,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(13.4f, 3.2f)
                lineTo(5.8f, 13.0f)
                lineTo(11.6f, 13.0f)
                lineTo(10.6f, 20.8f)
                lineTo(18.2f, 11.0f)
                lineTo(12.4f, 11.0f)
                close()
            }
        }.build()
    }

    val Plus: ImageVector by lazy {
        ImageVector.Builder("DawnPlus", 24.dp, 24.dp, 24f, 24f).apply {
            path(
                fill = null,
                stroke = Ink,
                strokeLineWidth = 2.0f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(12f, 5.2f)
                lineTo(12f, 18.8f)
                moveTo(5.2f, 12f)
                lineTo(18.8f, 12f)
            }
        }.build()
    }

    val ChevronRight: ImageVector by lazy {
        ImageVector.Builder("DawnChevronRight", 24.dp, 24.dp, 24f, 24f).apply {
            path(
                fill = null,
                stroke = Ink,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(9.5f, 6.2f)
                lineTo(15.2f, 12.0f)
                lineTo(9.5f, 17.8f)
            }
        }.build()
    }

    val ChevronDown: ImageVector by lazy {
        ImageVector.Builder("DawnChevronDown", 24.dp, 24.dp, 24f, 24f).apply {
            path(
                fill = null,
                stroke = Ink,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(6.2f, 9.5f)
                lineTo(12.0f, 15.2f)
                lineTo(17.8f, 9.5f)
            }
        }.build()
    }
}
