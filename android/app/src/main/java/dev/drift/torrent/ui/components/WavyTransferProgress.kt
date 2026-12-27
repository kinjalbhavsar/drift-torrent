package dev.drift.torrent.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.sin

/**
 * Animated wavy progress indicator for active transfers (Material 3 Expressive visual style
 * implemented with public Compose Canvas APIs for full compatibility with M3 1.4.0);
 * renders a crisp rounded flat bar when paused, queued, or completed.
 */
@Composable
fun WavyTransferProgress(
    progress: Float,
    isActive: Boolean,
    isError: Boolean = false,
    modifier: Modifier = Modifier
) {
    val clamped = progress.coerceIn(0f, 1f)
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
    val color = when {
        isError -> MaterialTheme.colorScheme.error
        clamped >= 0.9999f -> MaterialTheme.colorScheme.secondary
        else -> MaterialTheme.colorScheme.primary
    }

    if (isActive && clamped < 0.9999f && !isError) {
        val transition = rememberInfiniteTransition(label = "wavy_progress")
        val phase by transition.animateFloat(
            initialValue = 0f,
            targetValue = (2.0 * PI).toFloat(),
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1200, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "phase"
        )
        Canvas(
            modifier = modifier
                .fillMaxWidth()
                .height(10.dp)
        ) {
            val midY = size.height / 2f
            val strokeW = 3.5.dp.toPx()
            val amp = 2.6.dp.toPx()
            val wavelength = 28.dp.toPx()
            val fillEndX = size.width * clamped

            // Remaining track
            if (fillEndX < size.width) {
                val trackStart = (fillEndX + 4.dp.toPx()).coerceAtMost(size.width)
                drawLine(
                    color = trackColor,
                    start = Offset(trackStart, midY),
                    end = Offset(size.width, midY),
                    strokeWidth = strokeW,
                    cap = StrokeCap.Round
                )
            }

            // Active wavy stroke
            if (fillEndX > 0f) {
                val path = Path()
                val step = 3.dp.toPx()
                var x = 0f
                var first = true
                while (x <= fillEndX) {
                    val y = midY + sin((x / wavelength) * (2.0 * PI).toFloat() - phase) * amp
                    if (first) {
                        path.moveTo(x, y)
                        first = false
                    } else {
                        path.lineTo(x, y)
                    }
                    x += step
                }
                if (fillEndX > 0f) {
                    val endY = midY + sin((fillEndX / wavelength) * (2.0 * PI).toFloat() - phase) * amp
                    path.lineTo(fillEndX, endY)
                }
                drawPath(
                    path = path,
                    color = color,
                    style = Stroke(width = strokeW, cap = StrokeCap.Round)
                )
            }
        }
    } else {
        LinearProgressIndicator(
            progress = { clamped },
            modifier = modifier
                .fillMaxWidth()
                .height(6.dp),
            color = color,
            trackColor = trackColor,
            strokeCap = StrokeCap.Round
        )
    }
}
