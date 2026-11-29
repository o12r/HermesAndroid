package dev.oscar.hermes

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.ceil

/** Chart window: the relay keeps 5 minutes of samples. */
private const val WINDOW_MS = 300_000L

/**
 * PC power row in the stats bar: watts labelled as an estimate, or "not available" with an (i) dialog.
 * Tapping a shown value expands the per-part watts and the last-5-minutes line chart.
 */
@Composable
fun PcPowerRow(power: PcPower?, history: List<PcPowerPoint>) {
    var expanded by remember { mutableStateOf(false) }
    val shown: Double? = if (power != null && power.available) power.watts else null
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).let { m -> if (shown != null) m.clickable { expanded = !expanded } else m },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(stringResource(R.string.pwr_label), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (shown != null) {
                    Text(" " + String.format(Locale.ROOT, "%.1f W", shown), style = MaterialTheme.typography.labelLarge, maxLines = 1)
                    Text(" " + stringResource(R.string.pwr_estimate), style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.weight(1f))
                    Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, stringResource(R.string.pwr_expand),
                        Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    Text(" " + stringResource(R.string.pwr_na), style = MaterialTheme.typography.labelLarge, maxLines = 1)
                }
            }
            PowerInfo(power)
        }
        if (shown != null && expanded) {
            Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                power?.parts.orEmpty().forEach { p ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(p.name, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f))
                        Text(String.format(Locale.ROOT, "%.1f W", p.watts), style = MaterialTheme.typography.labelMedium)
                    }
                    Text(p.source, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                PowerGraph(history)
            }
        }
    }
}

/** (i) dialog: the explanation (estimate, sources, what is excluded) plus the sources this PC could not read. */
@Composable
private fun PowerInfo(power: PcPower?) {
    val intro = stringResource(R.string.pwr_info_text)
    val head = stringResource(R.string.pwr_missing_head)
    val missing = power?.missing.orEmpty()
    val text = if (missing.isEmpty()) intro else intro + "\n\n" + head + missing.joinToString("") { "\n• " + it }
    InfoIcon(stringResource(R.string.pwr_info_title), text)
}

/** Line chart on a fixed 5-minute window (newest sample at the right edge) and a 0..top W scale, drawn with Canvas. */
@Composable
private fun PowerGraph(points: List<PcPowerPoint>) {
    if (points.isEmpty()) {
        Text(stringResource(R.string.pwr_chart_wait), style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    val start = points.last().t - WINDOW_MS
    val top = niceTop(points.maxOf { it.watts })
    val grid = MaterialTheme.colorScheme.outlineVariant
    val color = MaterialTheme.colorScheme.primary
    Column {
        Text(stringResource(R.string.pwr_chart_caption, top.toInt()), style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Canvas(Modifier.fillMaxWidth().height(72.dp).padding(top = 2.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f), RoundedCornerShape(6.dp))
            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(6.dp))) {
            val h = size.height
            val w = size.width
            listOf(0f, 0.5f, 1f).forEach { f -> drawLine(grid, Offset(0f, h * f), Offset(w, h * f), strokeWidth = 1f) }
            val line = Path()
            val area = Path()
            var lastX = 0f
            points.forEachIndexed { i, p ->
                val x = (p.t - start).toFloat() / WINDOW_MS * w
                val y = h * (1f - (p.watts / top).coerceIn(0.0, 1.0).toFloat())
                if (i == 0) { line.moveTo(x, y); area.moveTo(x, h); area.lineTo(x, y) } else { line.lineTo(x, y); area.lineTo(x, y) }
                lastX = x
            }
            area.lineTo(lastX, h)
            area.close()
            drawPath(area, color.copy(alpha = 0.18f))
            drawPath(line, color, style = Stroke(width = 4f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

/** Scale top: the highest sample rounded up to 10 W, at least 10 W. */
private fun niceTop(max: Double): Double = if (max <= 0.0) 10.0 else (ceil(max / 10.0) * 10.0).coerceAtLeast(10.0)
