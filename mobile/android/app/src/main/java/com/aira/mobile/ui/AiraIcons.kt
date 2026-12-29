package com.aira.mobile.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Crisp custom 24x24 vector icons (0 KB external dependency, replaces material-icons-extended).
 */
object AiraIcons {
    private fun strokeIcon(
        name: String,
        strokeWidth: Float = 1.9f,
        build: PathBuilder.() -> Unit
    ): ImageVector = ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f
    ).apply {
        path(
            fill = null,
            stroke = SolidColor(Color.White),
            strokeLineWidth = strokeWidth,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) { build() }
    }.build()

    private fun fillIcon(
        name: String,
        build: PathBuilder.() -> Unit
    ): ImageVector = ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f
    ).apply {
        path(
            fill = SolidColor(Color.White),
            pathFillType = PathFillType.NonZero
        ) { build() }
    }.build()

    val Mic: ImageVector by lazy {
        strokeIcon("AiraMic") {
            // Capsule body
            moveTo(12f, 3f)
            curveTo(10.34f, 3f, 9f, 4.34f, 9f, 6f)
            verticalLineTo(11f)
            curveTo(9f, 12.66f, 10.34f, 14f, 12f, 14f)
            curveTo(13.66f, 14f, 15f, 12.66f, 15f, 11f)
            verticalLineTo(6f)
            curveTo(15f, 4.34f, 13.66f, 3f, 12f, 3f)
            close()
            // Cradle arc
            moveTo(5.5f, 11f)
            curveTo(5.5f, 14.59f, 8.41f, 17.5f, 12f, 17.5f)
            curveTo(15.59f, 17.5f, 18.5f, 14.59f, 18.5f, 11f)
            // Stem & base
            moveTo(12f, 17.5f)
            verticalLineTo(21f)
            moveTo(8.5f, 21f)
            horizontalLineTo(15.5f)
        }
    }

    val MicLive: ImageVector by lazy {
        strokeIcon("AiraMicLive") {
            moveTo(12f, 4f)
            curveTo(10.62f, 4f, 9.5f, 5.12f, 9.5f, 6.5f)
            verticalLineTo(10.5f)
            curveTo(9.5f, 11.88f, 10.62f, 13f, 12f, 13f)
            curveTo(13.38f, 13f, 14.5f, 11.88f, 14.5f, 10.5f)
            verticalLineTo(6.5f)
            curveTo(14.5f, 5.12f, 13.38f, 4f, 12f, 4f)
            close()
            moveTo(6.5f, 10.5f)
            curveTo(6.5f, 13.54f, 8.96f, 16f, 12f, 16f)
            curveTo(15.04f, 16f, 17.5f, 13.54f, 17.5f, 10.5f)
            moveTo(12f, 16f)
            verticalLineTo(20f)
            moveTo(3f, 8f)
            verticalLineTo(11f)
            moveTo(21f, 8f)
            verticalLineTo(11f)
        }
    }

    val Send: ImageVector by lazy {
        fillIcon("AiraSend") {
            moveTo(3.4f, 20.4f)
            lineTo(20.85f, 12.92f)
            curveTo(21.66f, 12.57f, 21.66f, 11.43f, 20.85f, 11.08f)
            lineTo(3.4f, 3.6f)
            curveTo(2.74f, 3.31f, 2.01f, 3.8f, 2.01f, 4.51f)
            lineTo(2f, 9.12f)
            curveTo(2f, 9.62f, 2.37f, 10.05f, 2.87f, 10.11f)
            lineTo(15.5f, 12f)
            lineTo(2.87f, 13.89f)
            curveTo(2.37f, 13.95f, 2f, 14.38f, 2f, 14.88f)
            lineTo(2.01f, 19.49f)
            curveTo(2.01f, 20.2f, 2.74f, 20.69f, 3.4f, 20.4f)
            close()
        }
    }

    val Waveform: ImageVector by lazy {
        strokeIcon("AiraWaveform", strokeWidth = 2.0f) {
            moveTo(4f, 10f); verticalLineTo(14f)
            moveTo(8f, 6.5f); verticalLineTo(17.5f)
            moveTo(12f, 3.5f); verticalLineTo(20.5f)
            moveTo(16f, 7f); verticalLineTo(17f)
            moveTo(20f, 10.5f); verticalLineTo(13.5f)
        }
    }

    val CpuBrain: ImageVector by lazy {
        strokeIcon("AiraCpuBrain") {
            // Core square
            moveTo(7f, 7f); horizontalLineTo(17f); verticalLineTo(17f); horizontalLineTo(7f); close()
            moveTo(10f, 10f); horizontalLineTo(14f); verticalLineTo(14f); horizontalLineTo(10f); close()
            // Top pins
            moveTo(9f, 4f); verticalLineTo(7f)
            moveTo(12f, 4f); verticalLineTo(7f)
            moveTo(15f, 4f); verticalLineTo(7f)
            // Bottom pins
            moveTo(9f, 17f); verticalLineTo(20f)
            moveTo(12f, 17f); verticalLineTo(20f)
            moveTo(15f, 17f); verticalLineTo(20f)
            // Left pins
            moveTo(4f, 9f); horizontalLineTo(7f)
            moveTo(4f, 12f); horizontalLineTo(7f)
            moveTo(4f, 15f); horizontalLineTo(7f)
            // Right pins
            moveTo(17f, 9f); horizontalLineTo(20f)
            moveTo(17f, 12f); horizontalLineTo(20f)
            moveTo(17f, 15f); horizontalLineTo(20f)
        }
    }

    val GridActions: ImageVector by lazy {
        strokeIcon("AiraGridActions") {
            moveTo(4f, 4f); horizontalLineTo(10f); verticalLineTo(10f); horizontalLineTo(4f); close()
            moveTo(14f, 4f); horizontalLineTo(20f); verticalLineTo(10f); horizontalLineTo(14f); close()
            moveTo(4f, 14f); horizontalLineTo(10f); verticalLineTo(20f); horizontalLineTo(4f); close()
            moveTo(14f, 14f); horizontalLineTo(20f); verticalLineTo(20f); horizontalLineTo(14f); close()
        }
    }

    val ShieldSystem: ImageVector by lazy {
        strokeIcon("AiraShieldSystem") {
            moveTo(12f, 3f)
            lineTo(5f, 6f)
            verticalLineTo(11.5f)
            curveTo(5f, 16.0f, 8.0f, 19.6f, 12f, 21f)
            curveTo(16.0f, 19.6f, 19f, 16.0f, 19f, 11.5f)
            verticalLineTo(6f)
            lineTo(12f, 3f)
            close()
            moveTo(9.2f, 12f)
            lineTo(11.2f, 14f)
            lineTo(15.2f, 9.8f)
        }
    }

    val SparkleEye: ImageVector by lazy {
        strokeIcon("AiraSparkleEye") {
            moveTo(2.5f, 12f)
            curveTo(5f, 7.5f, 8.5f, 5.5f, 12f, 5.5f)
            curveTo(15.5f, 5.5f, 19f, 7.5f, 21.5f, 12f)
            curveTo(19f, 16.5f, 15.5f, 18.5f, 12f, 18.5f)
            curveTo(8.5f, 18.5f, 5f, 16.5f, 2.5f, 12f)
            close()
            moveTo(15f, 12f)
            curveTo(15f, 13.66f, 13.66f, 15f, 12f, 15f)
            curveTo(10.34f, 15f, 9f, 13.66f, 9f, 12f)
            curveTo(9f, 10.34f, 10.34f, 9f, 12f, 9f)
            curveTo(13.66f, 9f, 15f, 10.34f, 15f, 12f)
            close()
        }
    }

    val BoltFlash: ImageVector by lazy {
        strokeIcon("AiraBoltFlash") {
            moveTo(13f, 2.5f)
            lineTo(5f, 13.5f)
            horizontalLineTo(11.5f)
            lineTo(10.5f, 21.5f)
            lineTo(19f, 10.5f)
            horizontalLineTo(12.5f)
            close()
        }
    }

    val PhoneCall: ImageVector by lazy {
        strokeIcon("AiraPhoneCall") {
            moveTo(6.6f, 3.8f)
            lineTo(9.4f, 3.8f)
            lineTo(10.9f, 8.2f)
            lineTo(8.8f, 9.8f)
            curveTo(9.9f, 12.1f, 11.9f, 14.1f, 14.2f, 15.2f)
            lineTo(15.8f, 13.1f)
            lineTo(20.2f, 14.6f)
            verticalLineTo(17.4f)
            curveTo(20.2f, 19.0f, 18.9f, 20.2f, 17.3f, 20.1f)
            curveTo(10.3f, 19.6f, 4.4f, 13.7f, 3.9f, 6.7f)
            curveTo(3.8f, 5.1f, 5.0f, 3.8f, 6.6f, 3.8f)
            close()
        }
    }

    val ChatBubble: ImageVector by lazy {
        strokeIcon("AiraChatBubble") {
            moveTo(4f, 5f)
            horizontalLineTo(20f)
            verticalLineTo(16f)
            horizontalLineTo(9f)
            lineTo(4f, 20f)
            close()
        }
    }

    val ClockTimer: ImageVector by lazy {
        strokeIcon("AiraClockTimer") {
            moveTo(12f, 4f)
            curveTo(7.58f, 4f, 4f, 7.58f, 4f, 12f)
            curveTo(4f, 16.42f, 7.58f, 20f, 12f, 20f)
            curveTo(16.42f, 20f, 20f, 16.42f, 20f, 12f)
            curveTo(20f, 7.58f, 16.42f, 4f, 12f, 4f)
            close()
            moveTo(12f, 7.5f)
            verticalLineTo(12f)
            lineTo(15f, 14f)
        }
    }

    val Sliders: ImageVector by lazy {
        strokeIcon("AiraSliders") {
            moveTo(4f, 7f); horizontalLineTo(10f)
            moveTo(14f, 7f); horizontalLineTo(20f)
            moveTo(12f, 5f); verticalLineTo(9f)
            moveTo(4f, 12f); horizontalLineTo(14f)
            moveTo(18f, 12f); horizontalLineTo(20f)
            moveTo(16f, 10f); verticalLineTo(14f)
            moveTo(4f, 17f); horizontalLineTo(7f)
            moveTo(11f, 17f); horizontalLineTo(20f)
            moveTo(9f, 15f); verticalLineTo(19f)
        }
    }

    val Download: ImageVector by lazy {
        strokeIcon("AiraDownload") {
            moveTo(12f, 4f); verticalLineTo(15f)
            moveTo(7.5f, 10.5f); lineTo(12f, 15f); lineTo(16.5f, 10.5f)
            moveTo(5f, 19.5f); horizontalLineTo(19f)
        }
    }

    val Trash: ImageVector by lazy {
        strokeIcon("AiraTrash") {
            moveTo(4.5f, 7f); horizontalLineTo(19.5f)
            moveTo(9f, 4.5f); horizontalLineTo(15f)
            moveTo(6.5f, 7f); lineTo(7.5f, 19.5f); horizontalLineTo(16.5f); lineTo(17.5f, 7f)
            moveTo(10.5f, 10.5f); verticalLineTo(16.5f)
            moveTo(13.5f, 10.5f); verticalLineTo(16.5f)
        }
    }

    val Check: ImageVector by lazy {
        strokeIcon("AiraCheck", strokeWidth = 2.2f) {
            moveTo(5f, 12.5f)
            lineTo(9.5f, 17f)
            lineTo(19f, 7.5f)
        }
    }

    val Close: ImageVector by lazy {
        strokeIcon("AiraClose", strokeWidth = 2.1f) {
            moveTo(6f, 6f); lineTo(18f, 18f)
            moveTo(18f, 6f); lineTo(6f, 18f)
        }
    }

    val LayersHud: ImageVector by lazy {
        strokeIcon("AiraLayersHud") {
            moveTo(12f, 4f); lineTo(3.5f, 8.5f); lineTo(12f, 13f); lineTo(20.5f, 8.5f); close()
            moveTo(3.5f, 12.5f); lineTo(12f, 17f); lineTo(20.5f, 12.5f)
            moveTo(3.5f, 16.5f); lineTo(12f, 21f); lineTo(20.5f, 16.5f)
        }
    }

    val PlayPause: ImageVector by lazy {
        strokeIcon("AiraPlayPause") {
            moveTo(5f, 6f); lineTo(12f, 12f); lineTo(5f, 18f); close()
            moveTo(15.5f, 6.5f); verticalLineTo(17.5f)
            moveTo(19f, 6.5f); verticalLineTo(17.5f)
        }
    }

    val SkipNext: ImageVector by lazy {
        strokeIcon("AiraSkipNext") {
            moveTo(5f, 6f); lineTo(14f, 12f); lineTo(5f, 18f); close()
            moveTo(17.5f, 6f); verticalLineTo(18f)
        }
    }

    val VolumeUp: ImageVector by lazy {
        strokeIcon("AiraVolumeUp") {
            moveTo(4f, 9.5f); horizontalLineTo(7.5f); lineTo(12f, 5.5f); verticalLineTo(18.5f); lineTo(7.5f, 14.5f); horizontalLineTo(4f); close()
            moveTo(15.5f, 9f); curveTo(17f, 10.5f, 17f, 13.5f, 15.5f, 15f)
            moveTo(18.2f, 6.5f); curveTo(21f, 9.3f, 21f, 14.7f, 18.2f, 17.5f)
        }
    }

    val HistoryLog: ImageVector by lazy {
        strokeIcon("AiraHistoryLog") {
            moveTo(6f, 4f); horizontalLineTo(18f); verticalLineTo(20f); horizontalLineTo(6f); close()
            moveTo(9f, 8.5f); horizontalLineTo(15f)
            moveTo(9f, 12f); horizontalLineTo(15f)
            moveTo(9f, 15.5f); horizontalLineTo(13f)
        }
    }

    val Keyboard: ImageVector by lazy {
        strokeIcon("AiraKeyboard") {
            moveTo(3f, 6.5f); horizontalLineTo(21f); verticalLineTo(17.5f); horizontalLineTo(3f); close()
            moveTo(6.5f, 10f); horizontalLineTo(7.5f)
            moveTo(10.5f, 10f); horizontalLineTo(11.5f)
            moveTo(14.5f, 10f); horizontalLineTo(15.5f)
            moveTo(17.5f, 10f); horizontalLineTo(18f)
            moveTo(8f, 14f); horizontalLineTo(16f)
        }
    }

    val GlobeSearch: ImageVector by lazy {
        strokeIcon("AiraGlobeSearch") {
            moveTo(12f, 4f)
            curveTo(7.58f, 4f, 4f, 7.58f, 4f, 12f)
            curveTo(4f, 16.42f, 7.58f, 20f, 12f, 20f)
            curveTo(16.42f, 20f, 20f, 16.42f, 20f, 12f)
            curveTo(20f, 7.58f, 16.42f, 4f, 12f, 4f)
            close()
            moveTo(4.5f, 12f); horizontalLineTo(19.5f)
            moveTo(12f, 4f); curveTo(14.5f, 7f, 14.5f, 17f, 12f, 20f)
            moveTo(12f, 4f); curveTo(9.5f, 7f, 9.5f, 17f, 12f, 20f)
        }
    }
}
