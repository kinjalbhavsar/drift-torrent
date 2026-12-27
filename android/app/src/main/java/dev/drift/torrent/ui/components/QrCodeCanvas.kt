package dev.drift.torrent.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/**
 * Zero-Bitmap pure Compose Canvas QR code renderer with cached Path drawing.
 */
@Composable
fun QrCodeCanvas(
    content: String,
    size: Dp = 200.dp,
    modifier: Modifier = Modifier
) {
    val matrix = remember(content) {
        if (content.isBlank()) null
        else runCatching {
            QRCodeWriter().encode(
                content,
                BarcodeFormat.QR_CODE,
                1,
                1,
                mapOf(EncodeHintType.MARGIN to 1)
            )
        }.getOrNull()
    }

    Box(
        modifier = modifier
            .background(Color.White, RoundedCornerShape(16.dp))
            .padding(12.dp)
            .semantics {
                contentDescription = if (content.isBlank()) "Empty QR code" else "QR code for $content"
            }
    ) {
        Box(
            modifier = Modifier
                .size(size)
                .drawWithCache {
                    val m = matrix
                    val path = Path()
                    if (m != null) {
                        val cols = m.width
                        val rows = m.height
                        val cellW = this.size.width / cols
                        val cellH = this.size.height / rows
                        for (y in 0 until rows) {
                            for (x in 0 until cols) {
                                if (m[x, y]) {
                                    path.addRect(
                                        Rect(
                                            left = x * cellW,
                                            top = y * cellH,
                                            right = (x + 1) * cellW + 0.5f,
                                            bottom = (y + 1) * cellH + 0.5f
                                        )
                                    )
                                }
                            }
                        }
                    }
                    onDrawBehind {
                        if (m != null) {
                            drawPath(path, color = Color(0xFF0A0D12))
                        }
                    }
                }
        )
    }
}
