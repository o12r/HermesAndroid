package dev.oscar.hermes

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** One dialog of the connection page (only one is open at a time). */
sealed class HostDlg {
    data class Rename(val hostId: String) : HostDlg()
    data class Key(val hostId: String) : HostDlg()
    data class AddAddress(val hostId: String) : HostDlg()
    data class Note(val hostId: String, val url: String) : HostDlg()
    data class Merge(val hostId: String) : HostDlg()
    data class Split(val hostId: String, val url: String) : HostDlg()
    data class Delete(val hostId: String) : HostDlg()
    object NewHost : HostDlg()
    data class Adopt(val candidate: ConnectionController.Candidate) : HostDlg()
}

/** After a registry change: sync the connections, close the host's gateways so they reconnect through its new list. */
fun applyHostChange(vm: ChatViewModel, hostId: String) {
    vm.c.conn.syncHosts()
    vm.c.conn.connection(hostId)?.closeGateways()
    vm.c.conn.reconnect()
}

private fun dotColor(s: HostStatus, cs: ColorScheme): Color = when (s) {
    HostStatus.ONLINE -> Color(0xFF2EBE50)
    HostStatus.CONNECTING -> cs.tertiary
    HostStatus.OFFLINE -> cs.outline
}

private fun statusLabel(s: HostStatus): Int = when (s) {
    HostStatus.ONLINE -> R.string.host_online
    HostStatus.CONNECTING -> R.string.host_connecting
    HostStatus.OFFLINE -> R.string.host_offline
}

/** Sessions page: the host's row (parent of its profiles). Tapping it expands or collapses the host. */
@Composable
fun HostHeaderRow(host: Host, status: HostStatus, active: Boolean, open: Boolean, name: String = host.displayName(), onToggle: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val offline = status == HostStatus.OFFLINE
    Row(Modifier.fillMaxWidth().height(40.dp)
        .background(if (active) cs.primaryContainer.copy(alpha = 0.45f) else cs.surfaceContainerHigh)
        .clickable(onClick = onToggle).padding(start = 10.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(10.dp).background(dotColor(status, cs), CircleShape))
        Spacer(Modifier.width(8.dp))
        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold, color = if (offline) cs.outline else cs.onSurface,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (offline) Text(stringResource(R.string.host_offline), Modifier.padding(end = 6.dp),
            style = MaterialTheme.typography.labelSmall, color = cs.outline)
        Icon(if (open) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null, Modifier.size(20.dp))
    }
    HorizontalDivider()
}

/** Connection page: compact "current host" selector (sets the active host for the per-host screens). */
@Composable
fun HostChipRow(vm: ChatViewModel) {
    val hosts = vm.c.conn.registry.hosts()
    if (hosts.isEmpty()) return
    val active = vm.c.conn.registry.activeHostId
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.host_current), style = MaterialTheme.typography.labelSmall)
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            hosts.forEach { h ->
                FilterChip(selected = h.id == active,
                    onClick = { if (h.id != active) { vm.c.conn.registry.selectHost(h.id); vm.c.conn.reconnect() } },
                    label = { Text(vm.c.conn.registry.displayName(h), maxLines = 1) })
            }
        }
    }
}

/** Connection page: one card per host (name, status, its one key, its ordered addresses). */
@Composable
fun HostCard(vm: ChatViewModel, host: Host, onDlg: (HostDlg) -> Unit) {
    val cs = MaterialTheme.colorScheme
    val hid = host.id
    val status = vm.c.conn.connection(hid)?.status ?: HostStatus.OFFLINE
    val active = hid == vm.c.conn.registry.activeHostId
    var menu by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp).background(dotColor(status, cs), CircleShape))
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(vm.c.conn.registry.displayName(host), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text((if (host.revoked) stringResource(R.string.host_revoked) else stringResource(statusLabel(status))) + (if (active) " · " + stringResource(R.string.host_active) else ""),
                        style = MaterialTheme.typography.labelSmall, color = cs.outline)
                }
                IconButton(onClick = { onDlg(HostDlg.Rename(hid)) }, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Default.Edit, stringResource(R.string.host_rename), Modifier.size(18.dp)) }
                Box {
                    IconButton(onClick = { menu = true }, modifier = Modifier.size(36.dp)) { Icon(Icons.Default.MoreVert, null, Modifier.size(18.dp)) }
                    DropdownMenu(menu, { menu = false }) {
                        if (!active) DropdownMenuItem(text = { Text(stringResource(R.string.host_use)) },
                            onClick = { menu = false; vm.c.conn.registry.selectHost(hid); vm.c.conn.reconnect() })
                        DropdownMenuItem(text = { Text(stringResource(R.string.host_merge)) }, onClick = { menu = false; onDlg(HostDlg.Merge(hid)) })
                        DropdownMenuItem(text = { Text(stringResource(R.string.host_delete), color = cs.error) }, onClick = { menu = false; onDlg(HostDlg.Delete(hid)) })
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Lock, null, Modifier.size(14.dp), tint = cs.outline)
                Spacer(Modifier.width(6.dp))
                Text(if (host.apiKey.isNotBlank()) "••••••••  " + stringResource(R.string.host_key_saved) else stringResource(R.string.host_key_none),
                    Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
                TextButton(onClick = { onDlg(HostDlg.Key(hid)) }) { Text(stringResource(R.string.host_edit_key)) }
            }
            HorizontalDivider()
            host.addresses.forEachIndexed { i, a -> AddressRow(vm, host, i, a.url, a.note, onDlg) }
            TextButton(onClick = { onDlg(HostDlg.AddAddress(hid)) }) {
                Icon(Icons.Default.Add, null, Modifier.size(16.dp)); Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.host_add_addr))
            }
        }
    }
}

@Composable
private fun AddressRow(vm: ChatViewModel, host: Host, index: Int, url: String, note: String?, onDlg: (HostDlg) -> Unit) {
    val cs = MaterialTheme.colorScheme
    val hid = host.id
    val hc = vm.c.conn.connection(hid)
    val ok = hc?.pathOk?.get(url)
    val dot = when (ok) { true -> Color(0xFF2EBE50); false -> cs.error; null -> cs.outline }
    val inUse = hc?.activeAddress == url
    val ms = hc?.probes?.firstOrNull { it.url == url && it.ok }?.ms
    var menu by remember { mutableStateOf(false) }
    fun move(dir: Int) {
        val o = host.addresses.map { it.url }.toMutableList()
        val j = index + dir
        if (j !in o.indices) return
        o[index] = o[j].also { o[j] = o[index] }
        vm.c.conn.moveAddress(hid, o)
        applyHostChange(vm, hid)
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(10.dp).background(dot, CircleShape))
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(vm.c.conn.pathLabel(url) + (if (inUse) " · " + stringResource(R.string.in_use) else "") + (ms?.let { " · $it ms" } ?: ""),
                style = MaterialTheme.typography.labelSmall, color = cs.outline)
            note?.let { Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            Text(url, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        IconButton(onClick = { move(-1) }, enabled = index > 0, modifier = Modifier.size(32.dp)) {
            Icon(Icons.Default.KeyboardArrowUp, stringResource(R.string.host_addr_up), Modifier.size(18.dp)) }
        IconButton(onClick = { move(1) }, enabled = index < host.addresses.lastIndex, modifier = Modifier.size(32.dp)) {
            Icon(Icons.Default.KeyboardArrowDown, stringResource(R.string.host_addr_down), Modifier.size(18.dp)) }
        Box {
            IconButton(onClick = { menu = true }, modifier = Modifier.size(32.dp)) { Icon(Icons.Default.MoreVert, null, Modifier.size(18.dp)) }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem(text = { Text(stringResource(R.string.srv_edit_note)) }, onClick = { menu = false; onDlg(HostDlg.Note(hid, url)) })
                if (host.addresses.size > 1) DropdownMenuItem(text = { Text(stringResource(R.string.host_split)) },
                    onClick = { menu = false; onDlg(HostDlg.Split(hid, url)) })
                DropdownMenuItem(text = { Text(stringResource(R.string.host_addr_remove)) },
                    onClick = { menu = false; vm.c.conn.removeAddress(hid, url); applyHostChange(vm, hid) })
            }
        }
    }
}

/** All host dialogs of the connection page. */
@Composable
fun HostDialogs(vm: ChatViewModel, dlg: HostDlg?, onClose: () -> Unit) {
    when (val d = dlg ?: return) {
        is HostDlg.Rename -> RenameDialog(vm, d.hostId, onClose)
        is HostDlg.Key -> KeyDialog(vm, d.hostId, onClose)
        is HostDlg.AddAddress -> AddAddressDialog(vm, d.hostId, onClose)
        is HostDlg.Note -> NoteDialog(vm, d.hostId, d.url, onClose)
        is HostDlg.Merge -> MergeDialog(vm, d.hostId, onClose)
        is HostDlg.Split -> SplitDialog(vm, d.hostId, d.url, onClose)
        is HostDlg.Delete -> DeleteDialog(vm, d.hostId, onClose)
        HostDlg.NewHost -> NewHostDialog(vm, onClose)
        is HostDlg.Adopt -> AdoptDialog(vm, d.candidate, onClose)
    }
}

@Composable
private fun RenameDialog(vm: ChatViewModel, hid: String, onClose: () -> Unit) {
    val h = vm.c.conn.registry.host(hid) ?: return
    var name by remember(hid) { mutableStateOf(h.name) }
    AlertDialog(onDismissRequest = onClose, title = { Text(stringResource(R.string.host_rename)) },
        text = { OutlinedTextField(name, { name = it }, singleLine = true, label = { Text(stringResource(R.string.srv_name_label)) }) },
        confirmButton = { TextButton(onClick = { vm.c.conn.setHostName(hid, name.trim()); onClose() }) { Text(stringResource(R.string.srv_save)) } },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun KeyDialog(vm: ChatViewModel, hid: String, onClose: () -> Unit) {
    val h = vm.c.conn.registry.host(hid) ?: return
    var key by remember(hid) { mutableStateOf("") }
    AlertDialog(onDismissRequest = onClose, title = { Text(stringResource(R.string.api_key)) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(vm.c.conn.registry.displayName(h), style = MaterialTheme.typography.labelSmall)
            OutlinedTextField(key, { key = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                visualTransformation = PasswordVisualTransformation(),
                supportingText = { Text(stringResource(if (h.apiKey.isNotBlank()) R.string.key_saved else R.string.key_new)) })
        } },
        confirmButton = { TextButton(onClick = { vm.c.conn.registry.setHostKey(hid, key.trim()); applyHostChange(vm, hid); onClose() },
            enabled = key.isNotBlank()) { Text(stringResource(R.string.srv_save)) } },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.cancel)) } })
}

/** Adds "http://" when the scheme is missing, drops a trailing slash. */
private fun typedUrl(s: String): String {
    var u = s.trim().trimEnd('/')
    if (u.isNotEmpty() && !u.contains("://")) u = "http://$u"
    return u
}

@Composable
private fun AddAddressDialog(vm: ChatViewModel, hid: String, onClose: () -> Unit) {
    if (vm.c.conn.registry.host(hid) == null) return
    var text by remember(hid) { mutableStateOf("") }
    val u = typedUrl(text)
    val other = if (u.isEmpty()) null else vm.c.conn.registry.hostOfAddress(u)
    val elsewhere = other != null && other.id != hid
    AlertDialog(onDismissRequest = onClose, title = { Text(stringResource(R.string.host_add_addr)) },
        text = { OutlinedTextField(text, { text = it }, singleLine = true, isError = elsewhere,
            label = { Text(stringResource(R.string.host_add_addr)) }, placeholder = { Text("http://192.168.1.20:8643") },
            supportingText = { if (elsewhere) Text(stringResource(R.string.host_addr_exists)) }) },
        confirmButton = { TextButton(enabled = u.isNotEmpty() && !elsewhere, onClick = {
            if (vm.c.conn.registry.addAddress(hid, u)) applyHostChange(vm, hid)
            onClose() }) { Text(stringResource(R.string.srv_save)) } },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun NoteDialog(vm: ChatViewModel, hid: String, url: String, onClose: () -> Unit) {
    val h = vm.c.conn.registry.host(hid) ?: return
    var text by remember(url) { mutableStateOf(h.addresses.firstOrNull { it.url == url }?.note.orEmpty()) }
    AlertDialog(onDismissRequest = onClose, title = { Text(stringResource(R.string.srv_edit_note)) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(url, style = MaterialTheme.typography.labelSmall)
            OutlinedTextField(text, { text = it }, singleLine = true, label = { Text(stringResource(R.string.srv_name_label)) })
            Text(stringResource(R.string.srv_note_help), style = MaterialTheme.typography.bodySmall)
        } },
        confirmButton = { TextButton(onClick = { vm.c.conn.setServerNote(url, text); onClose() }) { Text(stringResource(R.string.srv_save)) } },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun MergeDialog(vm: ChatViewModel, hid: String, onClose: () -> Unit) {
    val from = vm.c.conn.registry.host(hid) ?: return
    val others = vm.c.conn.registry.hosts().filter { it.id != hid }
    AlertDialog(onDismissRequest = onClose, title = { Text(stringResource(R.string.host_merge_title)) },
        text = { Column {
            Text(stringResource(R.string.host_merge_text, vm.c.conn.registry.displayName(from)), style = MaterialTheme.typography.bodySmall)
            if (others.isEmpty()) Text(stringResource(R.string.host_merge_none), style = MaterialTheme.typography.bodyMedium)
            others.forEach { o ->
                ListItem(headlineContent = { Text(vm.c.conn.registry.displayName(o)) },
                    supportingContent = { Text(o.addresses.size.toString()) },
                    modifier = Modifier.clickable { vm.c.conn.mergeHosts(hid, o.id); applyHostChange(vm, o.id); onClose() })
            }
        } },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun SplitDialog(vm: ChatViewModel, hid: String, url: String, onClose: () -> Unit) {
    val src = vm.c.conn.registry.host(hid) ?: return
    var name by remember(url) { mutableStateOf("") }
    AlertDialog(onDismissRequest = onClose, title = { Text(stringResource(R.string.host_split)) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.host_split_text))
            Text(url, style = MaterialTheme.typography.labelSmall)
            OutlinedTextField(name, { name = it }, singleLine = true, label = { Text(stringResource(R.string.srv_name_label)) })
        } },
        confirmButton = { TextButton(enabled = src.addresses.size > 1, onClick = {
            vm.c.conn.splitAddress(hid, url, name.trim(), null)
            applyHostChange(vm, hid); onClose() }) { Text(stringResource(R.string.srv_save)) } },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun DeleteDialog(vm: ChatViewModel, hid: String, onClose: () -> Unit) {
    val h = vm.c.conn.registry.host(hid) ?: return
    AlertDialog(onDismissRequest = onClose, title = { Text(stringResource(R.string.host_delete_q, vm.c.conn.registry.displayName(h))) },
        text = { Text(stringResource(R.string.host_delete_text)) },
        confirmButton = { TextButton(onClick = { vm.c.conn.registry.removeHost(hid); applyHostChange(vm, hid); onClose() }) {
            Text(stringResource(R.string.host_delete), color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun NewHostDialog(vm: ChatViewModel, onClose: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onClose, title = { Text(stringResource(R.string.host_new)) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(name, { name = it }, singleLine = true, label = { Text(stringResource(R.string.srv_name_label)) })
            OutlinedTextField(key, { key = it }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                label = { Text(stringResource(R.string.api_key)) }, supportingText = { Text(stringResource(R.string.key_new)) })
            OutlinedTextField(url, { url = it }, singleLine = true, label = { Text(stringResource(R.string.host_add_addr)) },
                placeholder = { Text("http://192.168.1.20:8643") })
        } },
        confirmButton = { TextButton(enabled = key.isNotBlank(), onClick = {
            val u = typedUrl(url)
            val h = vm.c.conn.registry.addHost(name.trim(), key.trim(), if (u.isEmpty()) emptyList() else listOf(Address(u)))
            if (vm.c.conn.registry.activeHostId == null) vm.c.conn.registry.selectHost(h.id)
            applyHostChange(vm, h.id); onClose() }) { Text(stringResource(R.string.srv_save)) } },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.cancel)) } })
}

/** A scanned relay: add it as a new host, or as another address of an existing host. Nothing is saved before this. */
@Composable
private fun AdoptDialog(vm: ChatViewModel, c: ConnectionController.Candidate, onClose: () -> Unit) {
    var target by remember(c.url) { mutableStateOf<String?>(null) }
    var name by remember(c.url) { mutableStateOf(c.host) }
    var note by remember(c.url) { mutableStateOf("") }
    var active by remember(c.url) { mutableStateOf(false) }
    val hosts = vm.c.conn.registry.hosts()
    AlertDialog(onDismissRequest = onClose, title = { Text(stringResource(R.string.srv_confirm_title)) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.srv_confirm_text, c.url))
            Text(stringResource(R.string.host_target), style = MaterialTheme.typography.labelSmall)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(selected = target == null, onClick = { target = null },
                    label = { Text(stringResource(R.string.host_target_new)) })
                hosts.forEach { h -> FilterChip(selected = target == h.id, onClick = { target = h.id },
                    label = { Text(vm.c.conn.registry.displayName(h), maxLines = 1) }) }
            }
            if (target == null) OutlinedTextField(name, { name = it }, singleLine = true,
                label = { Text(stringResource(R.string.srv_name_label)) })
            OutlinedTextField(note, { note = it }, singleLine = true, label = { Text(stringResource(R.string.host_addr_name)) })
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.srv_also_active), Modifier.weight(1f))
                Switch(active, { active = it })
            }
        } },
        confirmButton = { TextButton(onClick = {
            val t = target?.let { CandidateTarget.ExistingHost(it) } ?: CandidateTarget.NewHost(name.trim(), null)
            vm.c.conn.confirmCandidate(c, t, active, note.trim())
            onClose() }) { Text(stringResource(R.string.srv_confirm_add)) } },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.cancel)) } })
}
