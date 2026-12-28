package dev.drift.torrent.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.drift.torrent.platform.StorageHelper
import dev.drift.torrent.ui.theme.LocalDriftSemanticColors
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
    val semantic = LocalDriftSemanticColors.current
    val vpnColor = when {
        vpnBlocked -> MaterialTheme.colorScheme.error
        vpnActive -> semantic.success
        vpnOnlyMode -> semantic.warning
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val vpnLabel = when {
        vpnBlocked -> "VPN Blocked"
        vpnActive -> "VPN interface active"
        vpnOnlyMode -> "Waiting VPN"
        else -> "Direct"
    }
    val peakBps = remember(downloadHistory, uploadHistory, downloadSpeedBps, uploadSpeedBps) {
        max(
            max(downloadSpeedBps, uploadSpeedBps),
            max(downloadHistory.maxOrNull() ?: 0L, uploadHistory.maxOrNull() ?: 0L)
        )
    }
    val hasTraffic = peakBps > 0L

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
                    onClick = onVpnPillClick,
                    shape = RoundedCornerShape(50),
                    color = vpnColor.copy(alpha = 0.14f),
                    modifier = Modifier.semantics {
                        contentDescription = "Network protection status: $vpnLabel. Tap for settings."
                    }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (vpnBlocked) Icons.Rounded.WarningAmber else Icons.Rounded.Shield,
                            contentDescription = null,
                            tint = vpnColor,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = vpnLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = vpnColor
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    FilledTonalIconButton(onClick = onResumeAll) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = "Resume all")
                    }
                    FilledTonalIconButton(onClick = onPauseAll) {
                        Icon(Icons.Rounded.Pause, contentDescription = "Pause all")
                    }
                }
            }

            Spacer(Modifier.height(8.dp))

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

            AnimatedVisibility(
                visible = hasTraffic,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut()
            ) {
                Column {
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        Text(
                            text = "Peak ${StorageHelper.formatSpeed(peakBps)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    DualSparklineCanvas(
                        downloadHistory = downloadHistory,
                        uploadHistory = uploadHistory,
                        dlColor = dlColor,
                        ulColor = ulColor,
                        gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(64.dp)
                            .semantics {
                                contentDescription = "Speed history chart. Current download ${StorageHelper.formatSpeed(downloadSpeedBps)}, upload ${StorageHelper.formatSpeed(uploadSpeedBps)}, peak ${StorageHelper.formatSpeed(peakBps)}."
                            }
                    )
                }
            }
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
    val density = LocalDensity.current
    val strokeW = with(density) { 2.dp.toPx() }
    val strokePath = remember { Path() }
    val fillPath = remember { Path() }
    val lineStroke = remember(strokeW) {
        Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round)
    }
    val dlFillBrush = remember(dlColor) {
        Brush.verticalGradient(listOf(dlColor.copy(alpha = 0.25f), Color.Transparent))
    }
    val rawMax = max(
        1024L,
        max(downloadHistory.maxOrNull() ?: 0L, uploadHistory.maxOrNull() ?: 0L)
    ).toFloat()
    val animatedMax by animateFloatAsState(
        targetValue = rawMax,
        animationSpec = tween(durationMillis = 400),
        label = "sparkline_max"
    )

    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        val maxVal = animatedMax.coerceAtLeast(1024f)

        drawLine(gridColor, Offset(0f, h * 0.5f), Offset(w, h * 0.5f), strokeWidth = 1f)
        drawLine(gridColor, Offset(0f, h - 1f), Offset(w, h - 1f), strokeWidth = 1f)

        fun drawSeries(data: List<Long>, color: Color, fill: Boolean) {
            if (data.size < 2) return
            val step = w / (data.size - 1).coerceAtLeast(1)
            strokePath.reset()
            fillPath.reset()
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
                drawPath(fillPath, brush = dlFillBrush)
            }
            drawPath(strokePath, color = color, style = lineStroke)
        }

        drawSeries(uploadHistory, ulColor.copy(alpha = 0.85f), fill = false)
        drawSeries(downloadHistory, dlColor, fill = true)
    }
}
