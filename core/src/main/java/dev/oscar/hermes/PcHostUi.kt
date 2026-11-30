package dev.oscar.hermes

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Small line naming the host that the per-host screen below shows (its title area). */
@Composable
fun HostNameLine(vm: ChatViewModel) {
    val h = vm.c.conn.registry.activeHost() ?: return
    Text(h.displayName(), style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 2.dp))
}

/** Host switcher for the PC page: shown only when more than one host exists; reuses the connection-page chip row. */
@Composable
fun PcHostSwitcher(vm: ChatViewModel) {
    if (vm.c.conn.registry.hosts().size > 1) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) { HostChipRow(vm) }
    }
}
