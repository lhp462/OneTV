package com.onetv.ui.common

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Lightweight 24dp Material vector icons for the ~26 icons previously imported from
 * `material-icons-extended` (which dragged thousands of unused icon classes into build/DEX).
 * Core icons (`Add`, `Check`, `CheckCircle`, `Delete`, `Favorite`, `FavoriteBorder`,
 * `KeyboardArrowDown`, `Person`, `PlayArrow`, `Refresh`, `Star`) continue using `material-icons-core`.
 */
object AppIcons {

    private fun icon(name: String, block: PathBuilder.() -> Unit): ImageVector {
        return ImageVector.Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f
        ).apply {
            path(fill = SolidColor(Color.White), pathBuilder = block)
        }.build()
    }

    val ArrowUpward: ImageVector by lazy {
        icon("ArrowUpward") {
            moveTo(4f, 12f); lineToRelative(1.41f, 1.41f); lineTo(11f, 7.83f); verticalLineTo(20f)
            horizontalLineToRelative(2f); verticalLineTo(7.83f); lineToRelative(5.58f, 5.59f)
            lineTo(20f, 12f); lineToRelative(-8f, -8f); lineToRelative(-8f, 8f); close()
        }
    }

    val ArrowDownward: ImageVector by lazy {
        icon("ArrowDownward") {
            moveTo(20f, 12f); lineToRelative(-1.41f, -1.41f); lineTo(13f, 16.17f); verticalLineTo(4f)
            horizontalLineToRelative(-2f); verticalLineToRelative(12.17f); lineToRelative(-5.58f, -5.59f)
            lineTo(4f, 12f); lineToRelative(8f, 8f); lineToRelative(8f, -8f); close()
        }
    }

    val Backspace: ImageVector by lazy {
        icon("Backspace") {
            moveTo(22f, 3f); horizontalLineTo(7f); curveToRelative(-0.69f, 0f, -1.23f, 0.35f, -1.59f, 0.88f)
            lineTo(0f, 12f); lineToRelative(5.41f, 8.11f); curveToRelative(0.36f, 0.53f, 0.9f, 0.89f, 1.59f, 0.89f)
            horizontalLineToRelative(15f); curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f); verticalLineTo(5f)
            curveToRelative(0f, -1.1f, -0.9f, -2f, -2f, -2f); close()
            moveTo(19f, 15.59f); lineTo(17.59f, 17f); lineTo(14f, 13.41f); lineTo(10.41f, 17f)
            lineTo(9f, 15.59f); lineTo(12.59f, 12f); lineTo(9f, 8.41f); lineTo(10.41f, 7f)
            lineTo(14f, 10.59f); lineTo(17.59f, 7f); lineTo(19f, 8.41f); lineTo(15.41f, 12f)
            lineTo(19f, 15.59f); close()
        }
    }

    val BugReport: ImageVector by lazy {
        icon("BugReport") {
            moveTo(20f, 8f); horizontalLineToRelative(-2.81f); curveToRelative(-0.45f, -0.78f, -1.07f, -1.45f, -1.82f, -1.96f)
            lineTo(17f, 4.41f); lineTo(15.59f, 3f); lineToRelative(-2.17f, 2.17f)
            curveTo(12.96f, 5.06f, 12.49f, 5f, 12f, 5f); reflectiveCurveToRelative(-0.96f, 0.06f, -1.41f, 0.17f)
            lineTo(8.41f, 3f); lineTo(7f, 4.41f); lineToRelative(1.62f, 1.63f)
            curveTo(7.88f, 6.55f, 7.26f, 7.22f, 6.81f, 8f); horizontalLineTo(4f); verticalLineToRelative(2f)
            horizontalLineToRelative(2.09f); curveToRelative(-0.05f, 0.33f, -0.09f, 0.66f, -0.09f, 1f); verticalLineToRelative(1f)
            horizontalLineTo(4f); verticalLineToRelative(2f); horizontalLineToRelative(2f); verticalLineToRelative(1f)
            curveToRelative(0f, 0.34f, 0.04f, 0.67f, 0.09f, 1f); horizontalLineTo(4f); verticalLineToRelative(2f)
            horizontalLineToRelative(2.81f); curveToRelative(1.04f, 1.79f, 2.97f, 3f, 5.19f, 3f)
            reflectiveCurveToRelative(4.15f, -1.21f, 5.19f, -3f); horizontalLineTo(20f); verticalLineToRelative(-2f)
            horizontalLineToRelative(-2.09f); curveToRelative(0.05f, -0.33f, 0.09f, -0.66f, 0.09f, -1f); verticalLineToRelative(-1f)
            horizontalLineToRelative(2f); verticalLineToRelative(-2f); horizontalLineToRelative(-2f); verticalLineToRelative(-1f)
            curveToRelative(0f, -0.34f, -0.04f, -0.67f, -0.09f, -1f); horizontalLineTo(20f); verticalLineTo(8f); close()
            moveTo(14f, 16f); horizontalLineToRelative(-4f); verticalLineToRelative(-2f); horizontalLineToRelative(4f); verticalLineToRelative(2f); close()
            moveTo(14f, 12f); horizontalLineToRelative(-4f); verticalLineToRelative(-2f); horizontalLineToRelative(4f); verticalLineToRelative(2f); close()
        }
    }

    val ChevronLeft: ImageVector by lazy {
        icon("ChevronLeft") {
            moveTo(15.41f, 7.41f); lineTo(14f, 6f); lineToRelative(-6f, 6f); lineToRelative(6f, 6f)
            lineToRelative(1.41f, -1.41f); lineTo(10.83f, 12f); close()
        }
    }

    val ChevronRight: ImageVector by lazy {
        icon("ChevronRight") {
            moveTo(10f, 6f); lineTo(8.59f, 7.41f); lineTo(13.17f, 12f); lineToRelative(-4.58f, 4.59f)
            lineTo(10f, 18f); lineToRelative(6f, -6f); close()
        }
    }

    val ClosedCaption: ImageVector by lazy {
        icon("ClosedCaption") {
            moveTo(19f, 4f); horizontalLineTo(5f); curveToRelative(-1.11f, 0f, -2f, 0.9f, -2f, 2f); verticalLineToRelative(12f)
            curveToRelative(0f, 1.1f, 0.89f, 2f, 2f, 2f); horizontalLineToRelative(14f); curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
            verticalLineTo(6f); curveToRelative(0f, -1.1f, -0.9f, -2f, -2f, -2f); close()
            moveTo(11f, 11f); horizontalLineTo(9.5f); verticalLineToRelative(-0.5f); horizontalLineToRelative(-2f); verticalLineToRelative(3f)
            horizontalLineToRelative(2f); verticalLineTo(13f); horizontalLineTo(11f); verticalLineToRelative(1f)
            curveToRelative(0f, 0.55f, -0.45f, 1f, -1f, 1f); horizontalLineTo(7f); curveToRelative(-0.55f, 0f, -1f, -0.45f, -1f, -1f)
            verticalLineToRelative(-4f); curveToRelative(0f, -0.55f, 0.45f, -1f, 1f, -1f); horizontalLineToRelative(3f)
            curveToRelative(0.55f, 0f, 1f, 0.45f, 1f, 1f); verticalLineToRelative(1f); close()
            moveTo(18f, 11f); horizontalLineToRelative(-1.5f); verticalLineToRelative(-0.5f); horizontalLineToRelative(-2f); verticalLineToRelative(3f)
            horizontalLineToRelative(2f); verticalLineTo(13f); horizontalLineTo(18f); verticalLineToRelative(1f)
            curveToRelative(0f, 0.55f, -0.45f, 1f, -1f, 1f); horizontalLineToRelative(-3f); curveToRelative(-0.55f, 0f, -1f, -0.45f, -1f, -1f)
            verticalLineToRelative(-4f); curveToRelative(0f, -0.55f, 0.45f, -1f, 1f, -1f); horizontalLineToRelative(3f)
            curveToRelative(0.55f, 0f, 1f, 0.45f, 1f, 1f); verticalLineToRelative(1f); close()
        }
    }

    val ColorLens: ImageVector by lazy {
        icon("ColorLens") {
            moveTo(12f, 3f); curveToRelative(-4.97f, 0f, -9f, 4.03f, -9f, 9f); reflectiveCurveToRelative(4.03f, 9f, 9f, 9f)
            curveToRelative(0.83f, 0f, 1.5f, -0.67f, 1.5f, -1.5f); curveToRelative(0f, -0.39f, -0.15f, -0.74f, -0.39f, -1.01f)
            curveToRelative(-0.23f, -0.26f, -0.38f, -0.61f, -0.38f, -0.99f); curveToRelative(0f, -0.83f, 0.67f, -1.5f, 1.5f, -1.5f)
            horizontalLineTo(16f); curveToRelative(2.76f, 0f, 5f, -2.24f, 5f, -5f); curveToRelative(0f, -4.42f, -4.03f, -8f, -9f, -8f); close()
            moveTo(6.5f, 12f); curveToRelative(-0.83f, 0f, -1.5f, -0.67f, -1.5f, -1.5f); reflectiveCurveTo(5.67f, 9f, 6.5f, 9f)
            reflectiveCurveTo(8f, 9.67f, 8f, 10.5f); reflectiveCurveTo(7.33f, 12f, 6.5f, 12f); close()
            moveTo(9.5f, 8f); curveTo(8.67f, 8f, 8f, 7.33f, 8f, 6.5f); reflectiveCurveTo(8.67f, 5f, 9.5f, 5f)
            reflectiveCurveTo(11f, 5.67f, 11f, 6.5f); reflectiveCurveTo(10.33f, 8f, 9.5f, 8f); close()
            moveTo(14.5f, 8f); curveToRelative(-0.83f, 0f, -1.5f, -0.67f, -1.5f, -1.5f); reflectiveCurveTo(13.67f, 5f, 14.5f, 5f)
            reflectiveCurveTo(16f, 5.67f, 16f, 6.5f); reflectiveCurveTo(15.33f, 8f, 14.5f, 8f); close()
            moveTo(17.5f, 12f); curveToRelative(-0.83f, 0f, -1.5f, -0.67f, -1.5f, -1.5f); reflectiveCurveTo(16.67f, 9f, 17.5f, 9f)
            reflectiveCurveTo(19f, 9.67f, 19f, 10.5f); reflectiveCurveTo(18.33f, 12f, 17.5f, 12f); close()
        }
    }

    val DeleteSweep: ImageVector by lazy {
        icon("DeleteSweep") {
            moveTo(15f, 16f); horizontalLineToRelative(4f); verticalLineToRelative(2f); horizontalLineToRelative(-4f); close()
            moveTo(15f, 8f); horizontalLineToRelative(7f); verticalLineToRelative(2f); horizontalLineToRelative(-7f); close()
            moveTo(15f, 12f); horizontalLineToRelative(6f); verticalLineToRelative(2f); horizontalLineToRelative(-6f); close()
            moveTo(3f, 18f); curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f); horizontalLineToRelative(6f)
            curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f); verticalLineTo(8f); horizontalLineTo(3f); verticalLineToRelative(10f); close()
            moveTo(14f, 5f); horizontalLineToRelative(-3f); lineToRelative(-1f, -1f); horizontalLineTo(6f)
            lineTo(5f, 5f); horizontalLineTo(2f); verticalLineToRelative(2f); horizontalLineToRelative(12f); close()
        }
    }

    val Dns: ImageVector by lazy {
        icon("Dns") {
            moveTo(20f, 13f); horizontalLineTo(4f); curveToRelative(-0.55f, 0f, -1f, 0.45f, -1f, 1f); verticalLineToRelative(6f)
            curveToRelative(0f, 0.55f, 0.45f, 1f, 1f, 1f); horizontalLineToRelative(16f); curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
            verticalLineToRelative(-6f); curveToRelative(0f, -0.55f, -0.45f, -1f, -1f, -1f); close()
            moveTo(7f, 19f); curveToRelative(-1.1f, 0f, -2f, -0.9f, -2f, -2f); reflectiveCurveToRelative(0.9f, -2f, 2f, -2f)
            reflectiveCurveToRelative(2f, 0.9f, 2f, 2f); reflectiveCurveToRelative(-0.9f, 2f, -2f, 2f); close()
            moveTo(20f, 3f); horizontalLineTo(4f); curveToRelative(-0.55f, 0f, -1f, 0.45f, -1f, 1f); verticalLineToRelative(6f)
            curveToRelative(0f, 0.55f, 0.45f, 1f, 1f, 1f); horizontalLineToRelative(16f); curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
            verticalLineTo(4f); curveToRelative(0f, -0.55f, -0.45f, -1f, -1f, -1f); close()
            moveTo(7f, 9f); curveToRelative(-1.1f, 0f, -2f, -0.9f, -2f, -2f); reflectiveCurveToRelative(0.9f, -2f, 2f, -2f)
            reflectiveCurveToRelative(2f, 0.9f, 2f, 2f); reflectiveCurveToRelative(-0.9f, 2f, -2f, 2f); close()
        }
    }

    val FastForward: ImageVector by lazy {
        icon("FastForward") {
            moveTo(4f, 18f); lineToRelative(8.5f, -6f); lineTo(4f, 6f); verticalLineToRelative(12f); close()
            moveTo(13f, 6f); verticalLineToRelative(12f); lineToRelative(8.5f, -6f); lineTo(13f, 6f); close()
        }
    }

    val FastRewind: ImageVector by lazy {
        icon("FastRewind") {
            moveTo(11f, 18f); verticalLineTo(6f); lineToRelative(-8.5f, 6f); lineToRelative(8.5f, 6f); close()
            moveTo(11.5f, 12f); lineToRelative(8.5f, 6f); verticalLineTo(6f); lineToRelative(-8.5f, 6f); close()
        }
    }

    val Folder: ImageVector by lazy {
        icon("Folder") {
            moveTo(10f, 4f); horizontalLineTo(4f); curveToRelative(-1.1f, 0f, -1.99f, 0.9f, -1.99f, 2f)
            lineTo(2f, 18f); curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f); horizontalLineToRelative(16f)
            curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f); verticalLineTo(8f); curveToRelative(0f, -1.1f, -0.9f, -2f, -2f, -2f)
            horizontalLineToRelative(-8f); lineToRelative(-2f, -2f); close()
        }
    }

    val GraphicEq: ImageVector by lazy {
        icon("GraphicEq") {
            moveTo(7f, 18f); horizontalLineToRelative(2f); verticalLineTo(6f); horizontalLineTo(7f); verticalLineToRelative(12f); close()
            moveTo(11f, 22f); horizontalLineToRelative(2f); verticalLineTo(2f); horizontalLineToRelative(-2f); verticalLineToRelative(20f); close()
            moveTo(3f, 14f); horizontalLineToRelative(2f); verticalLineToRelative(-4f); horizontalLineTo(3f); verticalLineToRelative(4f); close()
            moveTo(15f, 18f); horizontalLineToRelative(2f); verticalLineTo(6f); horizontalLineToRelative(-2f); verticalLineToRelative(12f); close()
            moveTo(19f, 10f); verticalLineToRelative(4f); horizontalLineToRelative(2f); verticalLineToRelative(-4f); horizontalLineToRelative(-2f); close()
        }
    }

    val History: ImageVector by lazy {
        icon("History") {
            moveTo(13f, 3f); curveToRelative(-4.97f, 0f, -9f, 4.03f, -9f, 9f); horizontalLineTo(1f)
            lineToRelative(3.89f, 3.89f); lineToRelative(0.07f, 0.14f); lineTo(9f, 12f); horizontalLineTo(6f)
            curveToRelative(0f, -3.87f, 3.13f, -7f, 7f, -7f); reflectiveCurveToRelative(7f, 3.13f, 7f, 7f)
            reflectiveCurveToRelative(-3.13f, 7f, -7f, 7f); curveToRelative(-1.93f, 0f, -3.68f, -0.79f, -4.94f, -2.06f)
            lineToRelative(-1.42f, 1.42f); curveTo(8.27f, 19.99f, 10.51f, 21f, 13f, 21f)
            curveToRelative(4.97f, 0f, 9f, -4.03f, 9f, -9f); reflectiveCurveToRelative(-4.03f, -9f, -9f, -9f); close()
            moveTo(12f, 8f); verticalLineToRelative(5f); lineToRelative(4.28f, 2.54f); lineToRelative(0.72f, -1.21f)
            lineToRelative(-3.5f, -2.08f); verticalLineTo(8f); horizontalLineTo(12f); close()
        }
    }

    val Keyboard: ImageVector by lazy {
        icon("Keyboard") {
            moveTo(20f, 5f); horizontalLineTo(4f); curveToRelative(-1.1f, 0f, -1.99f, 0.9f, -1.99f, 2f)
            lineTo(2f, 17f); curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f); horizontalLineToRelative(16f)
            curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f); verticalLineTo(7f); curveToRelative(0f, -1.1f, -0.9f, -2f, -2f, -2f); close()
            moveTo(11f, 8f); horizontalLineToRelative(2f); verticalLineToRelative(2f); horizontalLineToRelative(-2f); verticalLineTo(8f); close()
            moveTo(11f, 11f); horizontalLineToRelative(2f); verticalLineToRelative(2f); horizontalLineToRelative(-2f); verticalLineToRelative(-2f); close()
            moveTo(8f, 8f); horizontalLineToRelative(2f); verticalLineToRelative(2f); horizontalLineTo(8f); verticalLineTo(8f); close()
            moveTo(8f, 11f); horizontalLineToRelative(2f); verticalLineToRelative(2f); horizontalLineTo(8f); verticalLineToRelative(-2f); close()
            moveTo(7f, 13f); horizontalLineTo(5f); verticalLineToRelative(-2f); horizontalLineToRelative(2f); verticalLineToRelative(2f); close()
            moveTo(7f, 10f); horizontalLineTo(5f); verticalLineTo(8f); horizontalLineToRelative(2f); verticalLineToRelative(2f); close()
            moveTo(16f, 17f); horizontalLineTo(8f); verticalLineToRelative(-2f); horizontalLineToRelative(8f); verticalLineToRelative(2f); close()
            moveTo(16f, 13f); horizontalLineToRelative(-2f); verticalLineToRelative(-2f); horizontalLineToRelative(2f); verticalLineToRelative(2f); close()
            moveTo(16f, 10f); horizontalLineToRelative(-2f); verticalLineTo(8f); horizontalLineToRelative(2f); verticalLineToRelative(2f); close()
            moveTo(19f, 13f); horizontalLineToRelative(-2f); verticalLineToRelative(-2f); horizontalLineToRelative(2f); verticalLineToRelative(2f); close()
            moveTo(19f, 10f); horizontalLineToRelative(-2f); verticalLineTo(8f); horizontalLineToRelative(2f); verticalLineToRelative(2f); close()
        }
    }

    val Movie: ImageVector by lazy {
        icon("Movie") {
            moveTo(18f, 4f); lineToRelative(2f, 4f); horizontalLineToRelative(-3f); lineToRelative(-2f, -4f); horizontalLineToRelative(-2f)
            lineToRelative(2f, 4f); horizontalLineToRelative(-3f); lineToRelative(-2f, -4f); horizontalLineTo(8f)
            lineToRelative(2f, 4f); horizontalLineTo(7f); lineTo(5f, 4f); horizontalLineTo(4f)
            curveToRelative(-1.1f, 0f, -1.99f, 0.9f, -1.99f, 2f); lineTo(2f, 18f); curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
            horizontalLineToRelative(16f); curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f); verticalLineTo(4f); horizontalLineToRelative(-4f); close()
        }
    }

    val MyLocation: ImageVector by lazy {
        icon("MyLocation") {
            moveTo(12f, 8f); curveToRelative(-2.21f, 0f, -4f, 1.79f, -4f, 4f); reflectiveCurveToRelative(1.79f, 4f, 4f, 4f)
            reflectiveCurveToRelative(4f, -1.79f, 4f, -4f); reflectiveCurveToRelative(-1.79f, -4f, -4f, -4f); close()
            moveTo(20.94f, 11f); curveToRelative(-0.46f, -4.17f, -3.77f, -7.48f, -7.94f, -7.94f); verticalLineTo(1f)
            horizontalLineToRelative(-2f); verticalLineToRelative(2.06f); curveTo(6.83f, 3.52f, 3.52f, 6.83f, 3.06f, 11f)
            horizontalLineTo(1f); verticalLineToRelative(2f); horizontalLineToRelative(2.06f)
            curveToRelative(0.46f, 4.17f, 3.77f, 7.48f, 7.94f, 7.94f); verticalLineTo(23f); horizontalLineToRelative(2f)
            verticalLineToRelative(-2.06f); curveToRelative(4.17f, -0.46f, 7.48f, -3.77f, 7.94f, -7.94f)
            horizontalLineTo(23f); verticalLineToRelative(-2f); horizontalLineToRelative(-2.06f); close()
            moveTo(12f, 19f); curveToRelative(-3.87f, 0f, -7f, -3.13f, -7f, -7f); reflectiveCurveToRelative(3.13f, -7f, 7f, -7f)
            reflectiveCurveToRelative(7f, 3.13f, 7f, 7f); reflectiveCurveToRelative(-3.13f, 7f, -7f, 7f); close()
        }
    }

    val Pause: ImageVector by lazy {
        icon("Pause") {
            moveTo(6f, 19f); horizontalLineToRelative(4f); verticalLineTo(5f); horizontalLineTo(6f); verticalLineToRelative(14f); close()
            moveTo(14f, 5f); verticalLineToRelative(14f); horizontalLineToRelative(4f); verticalLineTo(5f); horizontalLineToRelative(-4f); close()
        }
    }

    val QrCode2: ImageVector by lazy {
        icon("QrCode2") {
            moveTo(15f, 21f); horizontalLineToRelative(-2f); verticalLineToRelative(-2f); horizontalLineToRelative(2f); verticalLineTo(21f); close()
            moveTo(13f, 14f); horizontalLineToRelative(-2f); verticalLineToRelative(5f); horizontalLineToRelative(2f); verticalLineTo(14f); close()
            moveTo(21f, 12f); horizontalLineToRelative(-2f); verticalLineToRelative(4f); horizontalLineToRelative(2f); verticalLineTo(12f); close()
            moveTo(19f, 10f); horizontalLineToRelative(-2f); verticalLineToRelative(2f); horizontalLineToRelative(2f); verticalLineTo(10f); close()
            moveTo(7f, 12f); horizontalLineTo(5f); verticalLineToRelative(2f); horizontalLineToRelative(2f); verticalLineTo(12f); close()
            moveTo(5f, 10f); horizontalLineTo(3f); verticalLineToRelative(2f); horizontalLineToRelative(2f); verticalLineTo(10f); close()
            moveTo(12f, 5f); horizontalLineToRelative(2f); verticalLineTo(3f); horizontalLineToRelative(-2f); verticalLineTo(5f); close()
            moveTo(4.5f, 4.5f); verticalLineToRelative(3f); horizontalLineToRelative(3f); verticalLineToRelative(-3f); horizontalLineTo(4.5f); close()
            moveTo(9f, 9f); horizontalLineTo(3f); verticalLineTo(3f); horizontalLineToRelative(6f); verticalLineTo(9f); close()
            moveTo(4.5f, 16.5f); verticalLineToRelative(3f); horizontalLineToRelative(3f); verticalLineToRelative(-3f); horizontalLineTo(4.5f); close()
            moveTo(9f, 21f); horizontalLineTo(3f); verticalLineToRelative(-6f); horizontalLineToRelative(6f); verticalLineTo(21f); close()
            moveTo(16.5f, 4.5f); verticalLineToRelative(3f); horizontalLineToRelative(3f); verticalLineToRelative(-3f); horizontalLineTo(16.5f); close()
            moveTo(21f, 9f); horizontalLineToRelative(-6f); verticalLineTo(3f); horizontalLineToRelative(6f); verticalLineTo(9f); close()
            moveTo(19f, 19f); verticalLineToRelative(-3f); horizontalLineToRelative(-4f); verticalLineToRelative(2f); horizontalLineToRelative(2f)
            verticalLineToRelative(3f); horizontalLineToRelative(4f); verticalLineToRelative(-2f); horizontalLineTo(19f); close()
            moveTo(17f, 12f); horizontalLineToRelative(-4f); verticalLineToRelative(2f); horizontalLineToRelative(4f); verticalLineTo(12f); close()
            moveTo(13f, 10f); horizontalLineTo(7f); verticalLineToRelative(2f); horizontalLineToRelative(2f); verticalLineToRelative(2f)
            horizontalLineToRelative(2f); verticalLineToRelative(-2f); horizontalLineToRelative(2f); verticalLineTo(10f); close()
            moveTo(14f, 9f); verticalLineTo(7f); horizontalLineToRelative(-2f); verticalLineTo(5f); horizontalLineToRelative(-2f)
            verticalLineToRelative(4f); horizontalLineTo(14f); close()
        }
    }

    val Replay: ImageVector by lazy {
        icon("Replay") {
            moveTo(12f, 5f); verticalLineTo(1f); lineTo(7f, 6f); lineToRelative(5f, 5f); verticalLineTo(7f)
            curveToRelative(3.31f, 0f, 6f, 2.69f, 6f, 6f); reflectiveCurveToRelative(-2.69f, 6f, -6f, 6f)
            reflectiveCurveToRelative(-6f, -2.69f, -6f, -6f); horizontalLineTo(4f)
            curveToRelative(0f, 4.42f, 3.58f, 8f, 8f, 8f); reflectiveCurveToRelative(8f, -3.58f, 8f, -8f)
            reflectiveCurveToRelative(-3.58f, -8f, -8f, -8f); close()
        }
    }

    val SkipNext: ImageVector by lazy {
        icon("SkipNext") {
            moveTo(6f, 18f); lineToRelative(8.5f, -6f); lineTo(6f, 6f); verticalLineToRelative(12f); close()
            moveTo(16f, 6f); verticalLineToRelative(12f); horizontalLineToRelative(2f); verticalLineTo(6f); horizontalLineToRelative(-2f); close()
        }
    }

    val SkipPrevious: ImageVector by lazy {
        icon("SkipPrevious") {
            moveTo(6f, 6f); horizontalLineToRelative(2f); verticalLineToRelative(12f); horizontalLineTo(6f); close()
            moveTo(9.5f, 12f); lineToRelative(8.5f, 6f); verticalLineTo(6f); close()
        }
    }

    val SpaceBar: ImageVector by lazy {
        icon("SpaceBar") {
            moveTo(18f, 9f); verticalLineToRelative(4f); horizontalLineTo(6f); verticalLineTo(9f)
            horizontalLineTo(4f); verticalLineToRelative(6f); horizontalLineToRelative(16f); verticalLineTo(9f); close()
        }
    }

    val Speed: ImageVector by lazy {
        icon("Speed") {
            moveTo(20.38f, 8.57f); lineToRelative(-1.23f, 1.85f); curveToRelative(0.34f, 1.01f, 0.52f, 2.1f, 0.52f, 3.24f)
            curveToRelative(0f, 1.54f, -0.35f, 2.99f, -0.97f, 4.3f); horizontalLineTo(5.3f)
            curveToRelative(-0.62f, -1.31f, -0.97f, -2.76f, -0.97f, -4.3f); curveToRelative(0f, -4.24f, 3.43f, -7.67f, 7.67f, -7.67f)
            curveToRelative(1.46f, 0f, 2.83f, 0.41f, 4f, 1.12f); lineToRelative(1.72f, -1.24f)
            curveTo(16.12f, 4.68f, 14.15f, 4f, 12f, 4f); curveTo(6.48f, 4f, 2f, 8.48f, 2f, 14f)
            curveToRelative(0f, 2.24f, 0.74f, 4.31f, 2f, 5.97f); horizontalLineToRelative(16f)
            curveToRelative(1.26f, -1.66f, 2f, -3.73f, 2f, -5.97f); curveToRelative(0f, -1.97f, -0.58f, -3.81f, -1.62f, -5.43f); close()
            moveTo(10.59f, 15.41f); curveToRelative(0.78f, 0.78f, 2.05f, 0.78f, 2.83f, 0f)
            lineToRelative(5.66f, -8.49f); lineToRelative(-8.49f, 5.66f)
            curveToRelative(-0.78f, 0.78f, -0.78f, 2.05f, 0f, 2.83f); close()
        }
    }

    val SystemUpdate: ImageVector by lazy {
        icon("SystemUpdate") {
            moveTo(17f, 1.01f); lineTo(7f, 1f); curveToRelative(-1.1f, 0f, -2f, 0.9f, -2f, 2f); verticalLineToRelative(18f)
            curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f); horizontalLineToRelative(10f); curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
            verticalLineTo(3f); curveToRelative(0f, -1.1f, -0.9f, -1.99f, -2f, -1.99f); close()
            moveTo(17f, 19f); horizontalLineTo(7f); verticalLineTo(5f); horizontalLineToRelative(10f); verticalLineToRelative(14f); close()
            moveTo(16f, 13f); horizontalLineToRelative(-3f); verticalLineTo(8f); horizontalLineToRelative(-2f); verticalLineToRelative(5f)
            horizontalLineTo(8f); lineToRelative(4f, 4f); lineToRelative(4f, -4f); close()
        }
    }
}
