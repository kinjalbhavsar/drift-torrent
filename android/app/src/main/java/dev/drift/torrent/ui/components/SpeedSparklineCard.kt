package dev.drift.torrent.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import dev.drift.torrent.platform.StorageHelper
import kotlin.math.max

@Composable
fun SpeedSparklineCard(
    downloadSpeedBps: Long,
    uploadSpeedBps: Long,
    downloadHistory: List<Long>,
    uploadHistory: List<Long>,
    vpnActive: Boolean,
    vpnOnlyMode: Boolean,
    vpnBlocked: Boolean,
    onVpnPillClick: () -> Unit,
    onPauseAll: () -> Unit,
    onResumeAll: () -> Unit,
    modifier: Modifier = Modifier
) {
    val dlColor = MaterialTheme.colorScheme.primary
    val ulColor = MaterialTheme.colorScheme.secondary
    val vpnColor = when {
        vpnBlocked -> MaterialTheme.colorScheme.error
        vpnActive -> Color(0xFF4ADE80)
        vpnOnlyMode -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val vpnLabel = when {
        vpnBlocked -> "VPN Blocked"
        vpnActive -> "VPN Protected"
        vpnOnlyMode -> "Waiting VPN"
        else -> "Direct"
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 1.dp
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = vpnColor.copy(alpha = 0.14f),
                    modifier = Modifier.clickable(onClick = onVpnPillClick)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (vpnBlocked) Icons.Rounded.WarningAmber else Icons.Rounded.Shield,
                            contentDescription = null,
                            tint = vpnColor,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(Modifier.width(5.dp))
                        Text(
                            text = vpnLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = vpnColor
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilledTonalIconButton(
                        onClick = onResumeAll,
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = "Resume all", modifier = Modifier.size(18.dp))
                    }
                    FilledTonalIconButton(
                        onClick = onPauseAll,
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(Icons.Rounded.Pause, contentDescription = "Pause all", modifier = Modifier.size(18.dp))
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(20.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.ArrowDownward, contentDescription = null, tint = dlColor, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Download", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(
                        text = StorageHelper.formatSpeed(downloadSpeedBps),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.ArrowUpward, contentDescription = null, tint = ulColor, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Upload", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(
                        text = StorageHelper.formatSpeed(uploadSpeedBps),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            DualSparklineCanvas(
                downloadHistory = downloadHistory,
                uploadHistory = uploadHistory,
                dlColor = dlColor,
                ulColor = ulColor,
                gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp)
            )
        }
    }
}

@Composable
fun DualSparklineCanvas(
    downloadHistory: List<Long>,
    uploadHistory: List<Long>,
    dlColor: Color,
    ulColor: Color,
    gridColor: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas

        // Subtle baseline & midpoint guides.
        drawLine(gridColor, Offset(0f, h * 0.5f), Offset(w, h * 0.5f), strokeWidth = 1f)
        drawLine(gridColor, Offset(0f, h - 1f), Offset(w, h - 1f), strokeWidth = 1f)

        val maxVal = max(
            1024L,
            max(downloadHistory.maxOrNull() ?: 0L, uploadHistory.maxOrNull() ?: 0L)
        ).toFloat()

        fun drawSeries(data: List<Long>, color: Color, fill: Boolean) {
            if (data.size < 2) return
            val step = w / (data.size - 1).coerceAtLeast(1)
            val strokePath = Path()
            val fillPath = Path()
            data.forEachIndexed { i, v ->
                val x = i * step
                val y = h - 3f - ((v.toFloat() / maxVal).coerceIn(0f, 1f) * (h - 8f))
                if (i == 0) {
                    strokePath.moveTo(x, y)
                    fillPath.moveTo(x, h)
                    fillPath.lineTo(x, y)
                } else {
                    val prevX = (i - 1) * step
                    val prevY = h - 3f - ((data[i - 1].toFloat() / maxVal).coerceIn(0f, 1f) * (h - 8f))
                    val midX = (prevX + x) * 0.5f
                    strokePath.cubicTo(midX, prevY, midX, y, x, y)
                    fillPath.cubicTo(midX, prevY, midX, y, x, y)
                }
            }
            if (fill) {
                fillPath.lineTo(w, h)
                fillPath.close()
                drawPath(
                    fillPath,
                    brush = Brush.verticalGradient(listOf(color.copy(alpha = 0.25f), Color.Transparent))
                )
            }
            drawPath(
                strokePath,
                color = color,
                style = Stroke(width = 3.5f, cap = StrokeCap.Round, join = StrokeJoin.Round)
            )
        }

        drawSeries(uploadHistory, ulColor.copy(alpha = 0.85f), fill = false)
        drawSeries(downloadHistory, dlColor, fill = true)
    }
}
