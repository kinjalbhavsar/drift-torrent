package dev.drift.torrent.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.ceil
import kotlin.math.min

/**
 * High-performance O(1)-bounded piece map visualizer.
 * State codes: 0 = missing, 1 = downloading, 2 = verified, 3 = skipped.
 */
@Composable
fun PieceMapVisualizer(
    pieceStates: List<Byte>,
    modifier: Modifier = Modifier,
    height: Dp = 64.dp,
    showLegend: Boolean = true
) {
    val verifiedColor = MaterialTheme.colorScheme.primary
    val downloadingColor = MaterialTheme.colorScheme.tertiary
    val missingColor = MaterialTheme.colorScheme.surfaceContainerHighest
    val skippedColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)

    Column(modifier = modifier.fillMaxWidth()) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(height)
        ) {
            if (pieceStates.isEmpty()) {
                drawRoundRect(
                    color = missingColor,
                    cornerRadius = CornerRadius(8.dp.toPx(), 8.dp.toPx())
                )
                return@Canvas
            }
            val maxCells = 400
            val cellCount = min(pieceStates.size, maxCells)
            val cols = 25
            val rows = ceil(cellCount.toFloat() / cols).toInt().coerceAtLeast(1)
            val gap = 2.dp.toPx()
            val cellW = ((size.width - gap * (cols - 1)) / cols).coerceAtLeast(2f)
            val cellH = ((size.height - gap * (rows - 1)) / rows).coerceAtLeast(2f)
            val radius = CornerRadius(2.dp.toPx(), 2.dp.toPx())

            for (i in 0 until cellCount) {
                val srcStart = (i.toLong() * pieceStates.size / cellCount).toInt()
                val srcEnd = (((i + 1).toLong() * pieceStates.size / cellCount).toInt())
                    .coerceAtLeast(srcStart + 1)
                    .coerceAtMost(pieceStates.size)
                var hasDownloading = false
                var hasMissing = false
                var allVerified = true
                var allSkipped = true
                for (j in srcStart until srcEnd) {
                    when (pieceStates[j].toInt()) {
                        2 -> { allSkipped = false }
                        1 -> { hasDownloading = true; allVerified = false; allSkipped = false }
                        3 -> { allVerified = false }
                        else -> { hasMissing = true; allVerified = false; allSkipped = false }
                    }
                }
                val color = when {
                    allSkipped -> skippedColor
                    allVerified -> verifiedColor
                    hasDownloading -> downloadingColor
                    hasMissing -> missingColor
                    else -> skippedColor
                }
                val r = i / cols
                val c = i % cols
                drawRoundRect(
                    color = color,
                    topLeft = Offset(c * (cellW + gap), r * (cellH + gap)),
                    size = Size(cellW, cellH),
                    cornerRadius = radius
                )
            }
        }
        if (showLegend) {
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                LegendDot("Verified", verifiedColor)
                LegendDot("Active", downloadingColor)
                LegendDot("Missing", missingColor)
                LegendDot("Skipped", skippedColor)
            }
        }
    }
}

@Composable
private fun LegendDot(label: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .background(color, CircleShape)
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
