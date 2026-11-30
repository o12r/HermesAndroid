package dev.oscar.hermes

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** Live PC resource usage: CPU / memory / GPU percentages; tap to expand into per-metric history graphs. */
@Composable
fun PcStatsBar(vm: ChatViewModel) {
    var expanded by remember { mutableStateOf(false) }
    val last = vm.c.pcs.pcStats.lastOrNull()
    // Poll only while this composable is on screen (it is composed only when the PC page is visible).
    // Restarts when the active host changes, so the chart always belongs to the host shown.
    LaunchedEffect(vm.c.conn.registry.activeHostId) {
        val hid = vm.c.activeHostId()
        var tick = 0
        while (true) {
            vm.c.pcs.fetchPcStats(hid)?.let { vm.c.pcs.addPcStat(it, hid) }
            // power history every 5 s (the relay keeps 5 minutes); a failed fetch keeps the previous chart
            if (tick++ % 5 == 0) vm.c.pcs.fetchPcPowerHistory(hid)?.let { vm.c.pcs.setPcPowerHistory(it, hid) }
            delay(1000)
        }
    }
    Surface(tonalElevation = 2.dp, modifier = Modifier.fillMaxWidth()) {
        Column {
            Row(Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.pc_stats), style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary)
                androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
                StatValue("CPU", last?.cpu)
                StatValue(stringResource(R.string.pc_mem), last?.mem)
                val gl = last?.gpus.orEmpty()
                if (gl.size > 1) gl.forEachIndexed { i, g -> StatValue(stringResource(R.string.pc_gpu) + i, g.second) }
                else StatValue(stringResource(R.string.pc_gpu), last?.gpu)
                Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, stringResource(R.string.pc_stats_expand),
                    Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            PcPowerRow(last?.power, vm.c.pcs.pcPowerHistory)
            if (expanded) {
                HorizontalDivider()
                Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    StatGraph("CPU", vm.c.pcs.pcStats.map { it.cpu }, MaterialTheme.colorScheme.primary)
                    StatGraph(stringResource(R.string.pc_mem), vm.c.pcs.pcStats.map { it.mem }, MaterialTheme.colorScheme.secondary)
                    val names = vm.c.pcs.pcStats.lastOrNull()?.gpus.orEmpty().map { it.first }
                    if (names.isEmpty()) StatGraph(stringResource(R.string.pc_gpu), vm.c.pcs.pcStats.mapNotNull { it.gpu }, MaterialTheme.colorScheme.tertiary)
                    else names.forEachIndexed { i, n ->
                        StatGraph(stringResource(R.string.pc_gpu) + i + " · " + n, vm.c.pcs.pcStats.mapNotNull { s -> s.gpus.getOrNull(i)?.second },
                            if (i % 2 == 0) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error) }
                }
            }
        }
    }
}

/** "42%" or "N/A" when the metric is absent (e.g. GPU on a machine without a GPU). */
@Composable
private fun StatValue(label: String, pct: Double?) {
    val v = pct?.let { it.toInt().toString() + "%" } ?: stringResource(R.string.pc_na)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label + " ", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(v, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** History graph of the last 60 samples on a fixed 0..100% axis: gridlines, filled area, thick line, current value. */
@Composable
private fun StatGraph(label: String, values: List<Double?>, color: Color) {
    Column {
        val pts = values.mapNotNull { it }.takeLast(60)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
            Text(pts.lastOrNull()?.let { it.toInt().toString() + "%" } ?: stringResource(R.string.pc_na), style = MaterialTheme.typography.labelMedium, color = color)
        }
        if (pts.isEmpty()) return
        val grid = MaterialTheme.colorScheme.outlineVariant
        Canvas(Modifier.fillMaxWidth().height(72.dp).padding(top = 2.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f), androidx.compose.foundation.shape.RoundedCornerShape(6.dp))
            .border(1.dp, MaterialTheme.colorScheme.outline, androidx.compose.foundation.shape.RoundedCornerShape(6.dp))) {
            val h = size.height
            listOf(0f, 0.5f, 1f).forEach { f -> drawLine(grid, androidx.compose.ui.geometry.Offset(0f, h * f), androidx.compose.ui.geometry.Offset(size.width, h * f), strokeWidth = 1f) }
            val step = size.width / maxOf(1, 59)
            val x0 = size.width - (pts.size - 1) * step   // newest sample sits at the right edge
            val line = Path(); val area = Path()
            pts.forEachIndexed { i, v ->
                val x = x0 + i * step
                val y = h * (1f - (v / 100.0).coerceIn(0.0, 1.0).toFloat())
                if (i == 0) { line.moveTo(x, y); area.moveTo(x, h); area.lineTo(x, y) } else { line.lineTo(x, y); area.lineTo(x, y) }
            }
            area.lineTo(size.width, h); area.close()
            drawPath(area, color.copy(alpha = 0.18f))
            drawPath(line, color, style = Stroke(width = 4f, cap = androidx.compose.ui.graphics.StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round))
        }
    }
}
