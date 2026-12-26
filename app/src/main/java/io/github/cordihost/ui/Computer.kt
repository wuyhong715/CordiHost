package io.github.cordihost.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale

/** A miniature of the bundled desktop, using the same palette as 青岚. */
@Composable
internal fun Computer(modifier: Modifier) {
    Canvas(modifier) {
        scale(size.width / 180f, size.height / 166f, Offset.Zero) {
            drawCircle(Brush.radialGradient(listOf(Mint.copy(alpha = .13f), Mint.copy(alpha = 0f)),
                Offset(90f, 82f), 82f), 82f, Offset(90f, 82f))
            drawOval(Ink.copy(alpha = .32f), Offset(35f, 129f), Size(112f, 10f))
            drawRoundRect(Color(0xff519787), Offset(80f, 105f), Size(20f, 26f))
            drawRoundRect(Color(0xff81d2ba), Offset(59f, 127f), Size(62f, 5f), CornerRadius(2.5f))
            drawRoundRect(Color(0xff0f2329), Offset(20f, 28f), Size(140f, 89f), CornerRadius(10f))
            drawRoundRect(Color(0xff59998e), Offset(20f, 28f), Size(140f, 89f), CornerRadius(10f), Stroke(1.7f))
            drawRoundRect(Brush.verticalGradient(listOf(Color(0xff265469), Color(0xff85cfc3)), 34f, 98f),
                Offset(26f, 34f), Size(128f, 72f), CornerRadius(5f))
            drawCircle(Color(0xffffefce), 8.5f, Offset(122f, 55f))
            drawLine(Color(0xffafd9cc), Offset(103f, 61f), Offset(133f, 61f), 1.1f)
            val ridge = Path().apply {
                moveTo(26f, 66f)
                lineTo(58f, 49f)
                lineTo(96f, 80f)
                lineTo(113f, 72f)
                lineTo(129f, 78f)
                lineTo(147f, 64f)
                lineTo(154f, 68f)
                lineTo(154f, 94f)
                lineTo(26f, 94f)
                close()
            }
            drawPath(ridge, Color(0xff357481))
            drawRoundRect(Color(0xff193f4a), Offset(26f, 88f), Size(128f, 18f), CornerRadius(3f))
            for (i in 0..3) drawLine(Color(0xff6fafa6), Offset(106f + i * 4f, 91f + i * 3f),
                Offset(136f - i * 3f, 91f + i * 3f), 1.2f)
            drawRoundRect(Color(0xff0e262e), Offset(36f, 43f), Size(62f, 50f), CornerRadius(5f))
            drawRoundRect(Color(0xff418382), Offset(36f, 43f), Size(62f, 50f), CornerRadius(5f), Stroke(1f))
            for (n in 0..2) drawCircle(if (n == 0) Mint else Muted, 1.5f, Offset(43f + n * 5.5f, 50f))
            drawLine(Mint, Offset(46f, 62f), Offset(52f, 68f), 2.5f, StrokeCap.Round)
            drawLine(Mint, Offset(52f, 68f), Offset(46f, 74f), 2.5f, StrokeCap.Round)
            drawLine(Mint, Offset(58f, 74f), Offset(68f, 74f), 2.5f, StrokeCap.Round)
            drawLine(Mint, Offset(86f, 111f), Offset(94f, 111f), 1.8f, StrokeCap.Round)
        }
    }
}
