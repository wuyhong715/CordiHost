package io.github.cordihost.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val Ink = Color(0xFF101416)
internal val Console = Color(0xFF0C1114)
internal val Surface = Color(0xFF1A2023)
internal val Line = Color(0xFF30393D)
internal val TextMain = Color(0xFFF1F5F5)
internal val Muted = Color(0xFFA2B1B6)
internal val Mint = Color(0xFF8BEBCA)
internal val Warm = Color(0xFFFFC68A)
internal val Alert = Color(0xFFFF9F94)
internal val Palette = darkColorScheme(
    primary = Mint, onPrimary = Color(0xFF0E3328), background = Ink, onBackground = TextMain,
    surface = Surface, onSurface = TextMain, onSurfaceVariant = Muted, error = Alert,
    surfaceContainer = Color(0xFF1B2427), secondaryContainer = Color(0xFF29453D)
)

internal enum class Glyph(val paths: String) {
    Power("M13.5 2L4 14H11L10.5 22L20 10H13Z"),
    Apps("M3 3H10V10H3ZM14 3H21V10H14ZM3 14H10V21H3ZM14 14H21V21H14Z"),
    Windows("M3 7H17V20H3ZM7 7V3H21V16H17M3 11H17"),
    Minimize("M5 16H19"),
    Enlarge("M4 4H20V20H4ZM4 8H20"),
    Restore("M4 8H16V20H4ZM8 8V4H20V16H16"),
    Image("M3 3H21V21H3ZM3 18L10 11L15 16L18 13L21 16M17 8A1.4 1.4 0 1 0 14.2 8A1.4 1.4 0 1 0 17 8"),
    Edit("M4 16L16.5 3.5Q18 2 19.5 3.5L21 5Q22 6 20.5 7.5L8 20L3 21ZM14 6L18 10M13 21H21"),
    Software("M4 7H20L21 21H3ZM8 9V6A4 4 0 0 1 16 6V9M9 14H15M12 11V17"),
    Archive("M3 4H21V8H3ZM4 8V20H20V8M10 12H14"),
    Calculator("M5 2H19V22H5ZM8 6H16V10H8ZM8 14H8.1M12 14H12.1M16 14H16.1M8 18H8.1M12 18H12.1M16 18H16.1"),
    Pad("M2 5H22V19H2ZM2 14H22M12 14V19M8 11L10 9L8 7"),
    More("M5 12A1 1 0 1 1 3 12A1 1 0 1 1 5 12M13 12A1 1 0 1 1 11 12A1 1 0 1 1 13 12M21 12A1 1 0 1 1 19 12A1 1 0 1 1 21 12"),
    Maximize("M4 3H20Q22 3 22 5V19Q22 21 20 21H4Q2 21 2 19V5Q2 3 4 3ZM7 12V8H11M13 16H17V12"),
    Link("M10 14a5 5 0 0 0 7 0l3-3a5 5 0 0 0-7-7l-2 2M14 10a5 5 0 0 0-7 0l-3 3a5 5 0 0 0 7 7l2-2"),
    Back("M20 12H4M11 5L4 12L11 19"),
    Gear("M9 3L10 1.8H14L15 5L17 6L20 5L22 9L19.6 11V13L22 15L20 19L17 18L15 19L14 22H10L9 19L7 18L4 19L2 15L4.4 13V11L2 9L4 5L7 6L9 5Z M15.5 12A3.5 3.5 0 1 0 8.5 12A3.5 3.5 0 1 0 15.5 12"),
    Keyboard("M2 5H22V19H2Z M5 9H5.1M8.5 9H8.6M12 9H12.1M15.5 9H15.6M19 9H19.1 M5 12H5.1M8.5 12H8.6M12 12H12.1M15.5 12H15.6M19 12H19.1M8 15.5H16"),
    Terminal("M3 6L9 12L3 18M12 18H21"),
    Folder("M3 5Q3 4 4 4H10L12.5 7H20Q21 7 21 8V18Q21 20 19 20H5Q3 20 3 18ZM3 10H21"),
    Download("M12 3V15M7 10L12 15L17 10M4 16V20H20V16"),
    Desktop("M4 3H20Q22 3 22 5V15Q22 17 20 17H4Q2 17 2 15V5Q2 3 4 3ZM8 21H16M12 17V21"),
    Cpu("M5 5H19V19H5ZM9 9H15V15H9ZM9 2V5M15 2V5M9 19V22M15 19V22M2 9H5M2 15H5M19 9H22M19 15H22"),
    Key("M13 13L5 21H2V17L10 9M10 9A6 6 0 1 1 13 13M16 7H16.3M6 13L8 15"),
    Next("M9 5L16 12L9 19"),
    Refresh("M20 5V10H15M4 19V14H9M19.5 10A8 8 0 0 0 5 8M4.5 14A8 8 0 0 0 19 16"),
    Arrow("M4 12H20M13 5L20 12L13 19"),
    External("M14 4H20V10M20 4L10 14M9 5H4V20H19V15"),
    Trash("M3 6H21M9 6V3H15V6M6 6L7 21H17L18 6M10 10V17M14 10V17"),
    Stop("M5 5H19V19H5Z"),
    Info("M21 12A9 9 0 1 0 3 12A9 9 0 1 0 21 12M12 11V16M12 7.5V7.7"),
    Paste("M8 5H4V21H20V5H16M8 3H16V7H8ZM8 11H16M8 15H14"),
    Check("M4 13L10 19L21 5"),
    Expand("M3 9V3H9M15 3H21V9M21 15V21H15M9 21H3V15")
}

@Composable
internal fun Mark(glyph: Glyph, modifier: Modifier = Modifier, tint: Color = LocalContentColor.current) {
    val path = remember(glyph) { PathParser().parsePathString(glyph.paths).toPath() }
    Canvas(modifier.size(21.dp)) {
        scale(size.minDimension / 24, pivot = Offset.Zero) {
            drawPath(path, tint, style = Stroke(1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

@Composable
internal fun IconAction(
    glyph: Glyph, label: String, onClick: () -> Unit, modifier: Modifier = Modifier, tint: Color = TextMain
) {
    IconButton(onClick, modifier.semantics { contentDescription = label }) { Mark(glyph, tint = tint) }
}

@Composable
internal fun Indicator(text: String, color: Color, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Canvas(Modifier.size(7.dp)) { drawCircle(color) }
        Text(text, fontSize = 13.sp, color = color, fontWeight = FontWeight.Medium)
    }
}

@Composable
internal fun Section(title: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(title, color = Muted, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        Column(
            Modifier.fillMaxWidth().background(Surface, RoundedCornerShape(20.dp))
                .border(1.dp, Line.copy(alpha = .58f), RoundedCornerShape(20.dp)).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp), content = content
        )
    }
}

@Composable
internal fun <T> Choice(
    choices: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit,
    modifier: Modifier = Modifier, enabled: Boolean = true
) {
    Row(
        modifier.fillMaxWidth().background(Surface, RoundedCornerShape(16.dp)).padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        choices.forEach { option ->
            val chosen = option == selected
            val color = if (chosen) Color(0xFF2B4841) else Color.Transparent
            val text = if (chosen) Mint else Muted
            TextButton(
                onClick = { onSelect(option) }, modifier = Modifier.weight(1f).semantics { this.selected = chosen }, enabled = enabled,
                colors = ButtonDefaults.textButtonColors(
                    containerColor = color, contentColor = text,
                    disabledContainerColor = color, disabledContentColor = text.copy(alpha = .7f)
                ), contentPadding = PaddingValues(horizontal = 2.dp, vertical = 10.dp),
                shape = RoundedCornerShape(12.dp)
            ) { Text(label(option), fontSize = 14.sp, fontWeight = FontWeight.Medium) }
        }
    }
}

/** A small isometric illustration of the three layers of the host. */
@Composable
internal fun Layers(modifier: Modifier = Modifier) {
    Canvas(modifier) {
        scale(size.width / 180f, size.height / 166f, Offset.Zero) {
            fun path(a: Offset, b: Offset, c: Offset, d: Offset) = Path().apply {
                moveTo(a.x, a.y)
                lineTo(b.x, b.y)
                lineTo(c.x, c.y)
                lineTo(d.x, d.y)
                close()
            }
            for (i in -5..5) {
                val x = i * 24f
                val grid = Mint.copy(alpha = .07f)
                drawLine(grid, Offset(x - 20f, 54f), Offset(x + 160f, 146f), 1f)
                drawLine(grid, Offset(x - 20f, 146f), Offset(x + 160f, 54f), 1f)
            }
            for (layer in 2 downTo 0) {
                val y = 54f + layer * 24f
                val height = 13f
                val a = Offset(20f, y)
                val b = Offset(90f, y - 36f)
                val c = Offset(160f, y)
                val d = Offset(90f, y + 36f)
                val down = Offset(0f, height)
                val face = path(a, b, c, d)
                val highlight = listOf(Mint, Color(0xFF64B09D), Color(0xFF437A74))[layer]
                drawPath(path(a, d, d + down, a + down), Color(0xFF1B4743))
                drawPath(path(d, c, c + down, d + down), Color(0xFF153636))
                for (p in listOf(path(a, d, d + down, a + down), path(d, c, c + down, d + down))) {
                    drawPath(p, highlight.copy(alpha = .55f), style = Stroke(1f))
                }
                drawPath(face, Brush.linearGradient(
                    listOf(highlight.copy(alpha = .8f), Color(0xFF2F7367)), b, d
                ))
                drawPath(face, highlight, style = Stroke(1.3f))
                for (i in 0..2) drawCircle(highlight, 1.4f, Offset(30 + i * 6f, y + 11 + i * 3f))
                if (layer == 0) {
                    val icon = Path().apply {
                        moveTo(65f, y + 1f)
                        lineTo(86f, y + 1f)
                        lineTo(86f, y - 10f)
                        moveTo(93f, y + 6f)
                        lineTo(113f, y - 4f)
                    }
                    drawPath(icon, Color(0xFF103C35), style = Stroke(4f, cap = StrokeCap.Round, join = StrokeJoin.Round))
                }
            }
        }
    }
}
