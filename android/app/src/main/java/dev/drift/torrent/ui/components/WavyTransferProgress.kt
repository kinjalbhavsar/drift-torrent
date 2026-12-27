package dev.drift.torrent.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.sin

/**
 * Constant-height animated wavy progress indicator for transfers.
 * Smoothly animates progress and wave amplitude and pauses the infinite transition when idle.
 */
@Composable
fun WavyTransferProgress(
    progress: Float,
    isActive: Boolean,
    isError: Boolean = false,
    isMoving: Boolean = isActive,
    modifier: Modifier = Modifier
) {
    val targetProgress = progress.coerceIn(0f, 1f)
    val animatedProgress by animateFloatAsState(
        targetValue = targetProgress,
        animationSpec = tween(durationMillis = 320),
        label = "transfer_progress"
    )
    val shouldWave = isActive && isMoving && targetProgress < 0.9999f && !isError
    val waveFactor by animateFloatAsState(
        targetValue = if (shouldWave) 1f else 0f,
        animationSpec = tween(durationMillis = 280),
        label = "wave_amplitude"
    )

    val phaseState = if (waveFactor > 0.01f) {
        val transition = rememberInfiniteTransition(label = "wavy_progress")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = (2.0 * PI).toFloat(),
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1200, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "phase"
        )
    } else {
        null
    }

    val trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
    val color = when {
        isError -> MaterialTheme.colorScheme.error
        targetProgress >= 0.9999f -> MaterialTheme.colorScheme.secondary
        else -> MaterialTheme.colorScheme.primary
    }
    val density = LocalDensity.current
    val strokeW = with(density) { 4.dp.toPx() }
    val stroke = remember(strokeW) { Stroke(width = strokeW, cap = StrokeCap.Round) }
    val path = remember { Path() }

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(10.dp)
            .semantics {
                progressBarRangeInfo = ProgressBarRangeInfo(targetProgress, 0f..1f)
            }
    ) {
        val phase = phaseState?.value ?: 0f
        val midY = size.height / 2f
        val amp = 2.6.dp.toPx() * waveFactor
        val wavelength = 28.dp.toPx()
        val fillEndX = size.width * animatedProgress

        if (fillEndX < size.width) {
            val trackStart = if (fillEndX > 0f) {
                (fillEndX + 4.dp.toPx()).coerceAtMost(size.width)
            } else {
                0f
            }
            drawLine(
                color = trackColor,
                start = Offset(trackStart, midY),
                end = Offset(size.width, midY),
                strokeWidth = strokeW,
                cap = StrokeCap.Round
            )
        }

        if (fillEndX > 0f) {
            if (amp <= 0.05f) {
                drawLine(
                    color = color,
                    start = Offset(0f, midY),
                    end = Offset(fillEndX, midY),
                    strokeWidth = strokeW,
                    cap = StrokeCap.Round
                )
            } else {
                path.reset()
                val step = 3.dp.toPx()
                val k = (2.0 * PI).toFloat() / wavelength
                var x = 0f
                var first = true
                while (x <= fillEndX) {
                    val y = midY + sin(x * k - phase) * amp
                    if (first) {
                        path.moveTo(x, y)
                        first = false
                    } else {
                        path.lineTo(x, y)
                    }
                    x += step
                }
                path.lineTo(fillEndX, midY + sin(fillEndX * k - phase) * amp)
                drawPath(path = path, color = color, style = stroke)
            }
        }
    }
}
