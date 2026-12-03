package dev.oscar.hermes

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Connection page: the hosts (one card each, see [HostCard]), the current-host selector, scan candidates and the
 * host dialogs. Everything here acts on the registry through [ConnectionController].
 */
@Composable
fun ServerList(vm: ChatViewModel) {
    var dlg by remember { mutableStateOf<HostDlg?>(null) }
    LaunchedEffect(Unit) { if (vm.c.conn.registry.hosts().any { it.apiKey.isNotBlank() }) vm.c.conn.testConnections() }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.host_title), style = MaterialTheme.typography.titleSmall)
        InfoIcon(stringResource(R.string.host_title), stringResource(R.string.host_hint))
    }
    HostChipRow(vm)
    val hosts = vm.c.conn.registry.hosts()
    if (hosts.isEmpty()) Text(stringResource(R.string.srv_none), style = MaterialTheme.typography.bodyMedium)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        hosts.forEach { h -> key(h.id) { HostCard(vm, h) { dlg = it } } }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = { dlg = HostDlg.NewHost }, modifier = Modifier.weight(1f)) {
            Icon(Icons.Default.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text(stringResource(R.string.host_new)) }
        OutlinedButton(onClick = { vm.c.conn.scanNow() }, enabled = !vm.c.conn.scanning) { Text(stringResource(R.string.srv_scan)) }
    }
    if (vm.c.conn.scanning) Text(stringResource(R.string.srv_scanning), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
    if (vm.c.conn.candidates.isNotEmpty()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.srv_found_title), style = MaterialTheme.typography.titleSmall)
            InfoIcon(stringResource(R.string.srv_found_title), stringResource(R.string.srv_found_hint))
        }
        vm.c.conn.candidates.forEach { c ->
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(start = 12.dp, top = 4.dp, bottom = 4.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        if (c.host.isNotBlank()) Text(c.host, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(c.url, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    TextButton(onClick = { dlg = HostDlg.Adopt(c) }) { Text(stringResource(R.string.srv_add)) }
                    IconButton(onClick = { vm.c.conn.dismissCandidate(c.url) }, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Default.Close, stringResource(R.string.srv_dismiss), Modifier.size(18.dp)) }
                }
            }
        }
    }
    HostDialogs(vm, dlg) { dlg = null }
}

/** A hermes://pair link while this app already has another PC or key: the user chooses (new host, replace the target host's key, or cancel). */
@Composable
fun PairConfirm(vm: ChatViewModel) {
    val p = vm.c.conn.pendingPair ?: return
    val target = p.target?.let { vm.c.conn.registry.host(it) }
    AlertDialog(onDismissRequest = { vm.c.conn.cancelPair() },
        title = { Text(stringResource(R.string.srv_pair_title)) },
        text = { Text(stringResource(R.string.srv_pair_text, p.name.ifBlank { p.addresses.first() })) },
        confirmButton = { TextButton(onClick = { vm.c.conn.resolvePair(replace = false) }) { Text(stringResource(R.string.host_pair_add)) } },
        dismissButton = { Row {
            if (target != null) TextButton(onClick = { vm.c.conn.resolvePair(replace = true) }) {
                Text(stringResource(R.string.host_pair_replace, target.displayName())) }
            TextButton(onClick = { vm.c.conn.cancelPair() }) { Text(stringResource(R.string.cancel)) }
        } })
}
