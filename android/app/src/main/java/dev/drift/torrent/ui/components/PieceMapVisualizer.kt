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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.drift.torrent.engine.PieceStates
import kotlin.math.ceil
import kotlin.math.min

/**
 * High-performance O(1)-bounded piece map visualizer with cached buckets and overflow-safe row sizing.
 * State codes: 0 = missing, 1 = downloading, 2 = verified, 3 = skipped.
 */
@Composable
fun PieceMapVisualizer(
    pieceStates: PieceStates,
    modifier: Modifier = Modifier,
    height: Dp = 64.dp,
    showLegend: Boolean = true
) {
    val verifiedColor = MaterialTheme.colorScheme.primary
    val downloadingColor = MaterialTheme.colorScheme.tertiary
    val missingColor = MaterialTheme.colorScheme.surfaceVariant
    val skippedColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f)

    val (buckets, summaryText) = remember(pieceStates) {
        if (pieceStates.isEmpty()) {
            IntArray(0) to "No piece data available"
        } else {
            val maxCells = 250
            val cellCount = min(pieceStates.size, maxCells)
            val arr = IntArray(cellCount)
            var verifiedTotal = 0
            var activeTotal = 0
            var missingTotal = 0
            var skippedTotal = 0
            for (b in pieceStates.bytes) {
                when (b.toInt()) {
                    2 -> verifiedTotal++
                    1 -> activeTotal++
                    3 -> skippedTotal++
                    else -> missingTotal++
                }
            }
            for (i in 0 until cellCount) {
                val srcStart = (i.toLong() * pieceStates.size / cellCount).toInt()
                val srcEnd = (((i + 1).toLong() * pieceStates.size / cellCount).toInt())
                    .coerceAtLeast(srcStart + 1)
                    .coerceAtMost(pieceStates.size)
                var hasDownloading = false
                var hasMissing = false
                var hasVerified = false
                var allVerified = true
                var allSkipped = true
                for (j in srcStart until srcEnd) {
                    when (pieceStates[j].toInt()) {
                        2 -> { hasVerified = true; allSkipped = false }
                        1 -> { hasDownloading = true; allVerified = false; allSkipped = false }
                        3 -> { allVerified = false }
                        else -> { hasMissing = true; allVerified = false; allSkipped = false }
                    }
                }
                arr[i] = when {
                    allSkipped -> 3
                    allVerified -> 2
                    hasDownloading -> 1
                    hasMissing -> 0
                    hasVerified -> 2
                    else -> 3
                }
            }
            val desc = "Piece map: $verifiedTotal verified, $activeTotal active, $missingTotal missing, $skippedTotal skipped out of ${pieceStates.size} pieces."
            arr to desc
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(height)
                .clipToBounds()
                .semantics { contentDescription = summaryText }
        ) {
            if (buckets.isEmpty()) {
                drawRoundRect(
                    color = missingColor,
                    cornerRadius = CornerRadius(8.dp.toPx(), 8.dp.toPx())
                )
                return@Canvas
            }
            val cols = 25
            val rows = ceil(buckets.size.toFloat() / cols).toInt().coerceAtLeast(1)
            val gap = 1.5.dp.toPx()
            val cellW = ((size.width - gap * (cols - 1)) / cols).coerceAtLeast(1f)
            val cellH = ((size.height - gap * (rows - 1)) / rows).coerceAtLeast(1f)
            val rPx = 1.5.dp.toPx()
            val radius = CornerRadius(rPx, rPx)
            val cellSize = Size(cellW, cellH)

            for (i in buckets.indices) {
                val color = when (buckets[i]) {
                    2 -> verifiedColor
                    1 -> downloadingColor
                    3 -> skippedColor
                    else -> missingColor
                }
                val r = i / cols
                val c = i % cols
                drawRoundRect(
                    color = color,
                    topLeft = Offset(c * (cellW + gap), r * (cellH + gap)),
                    size = cellSize,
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
