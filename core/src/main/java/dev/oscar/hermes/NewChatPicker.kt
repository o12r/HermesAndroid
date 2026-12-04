package dev.oscar.hermes

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Host-wide settings are written to one profile on the PC: the host's first profile. */
fun hostProfile(vm: ChatViewModel, hostId: String): String =
    (vm.c.conn.connection(hostId)?.orderedProfiles?.firstOrNull()?.first?.ifBlank { null }
        ?: vm.c.store.profileCache(hostId).firstOrNull()?.first?.ifBlank { null }) ?: "default"

/**
 * Text of the FAB: where a new chat goes. Known target: "New chat · <project> · <host> · <profile>".
 * Unknown, or several targets to choose from: plain "New chat" (the tap opens the picker).
 */
@Composable
fun newChatLabel(vm: ChatViewModel, target: Triple<String, String, String?>?): String {
    if (target == null || vm.c.needsNewChatPicker) return stringResource(R.string.new_chat)
    val (hid, prof, pid) = target
    val reg = vm.c.conn.registry
    val host = reg.host(hid)?.let { reg.displayName(it) } ?: hid
    val proj = pid?.let { id -> vm.c.projectsOf(hid, prof).find { it.id == id } }
    val projName = proj?.takeUnless { it.isHome }?.name ?: stringResource(R.string.home)
    return stringResource(R.string.new_chat_target, projName, host, prof)
}

/**
 * Host -> profile -> project tree; a tap creates the chat on that exact (host, profile, project).
 * Project null = Home (no project). Offline hosts are not offered.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewChatPicker(vm: ChatViewModel, onDismiss: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Text(stringResource(R.string.new_chat_pick_title), style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
        val none = vm.c.newChatTargets().isEmpty() || vm.c.hostGroups.none { !it.offline }
        if (none) Text(stringResource(R.string.new_chat_none), style = MaterialTheme.typography.bodyMedium,
            color = cs.onSurfaceVariant, modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp))
        LazyColumn(Modifier.fillMaxWidth()) {
            vm.c.hostGroups.filter { !it.offline }.forEach { hg ->
                val hid = hg.host.id
                item(key = "host:$hid", contentType = "host") {
                    Text(vm.c.conn.registry.displayName(hg.host), style = MaterialTheme.typography.titleSmall,
                        color = cs.primary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 4.dp))
                }
                hg.profiles.forEach { pg ->
                    val prof = pg.profile
                    item(key = "prof:$hid|$prof", contentType = "prof") {
                        Text(prof, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold,
                            color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(start = 28.dp, end = 20.dp, top = 6.dp))
                    }
                    val targets: List<Project?> = listOf<Project?>(null) + pg.projects.filter { !it.isHome && !it.archived }
                    targets.forEach { p ->
                        item(key = "target:$hid|$prof|${p?.id ?: "__home"}", contentType = "target") {
                            Row(Modifier.fillMaxWidth().clickable { onDismiss(); vm.panes.inOther { vm.c.newChatAt(hid, prof, p?.id) } }
                                .height(44.dp).padding(start = 40.dp, end = 20.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Folder, null, Modifier.size(18.dp), tint = cs.secondary)
                                Spacer(Modifier.width(10.dp))
                                Text(p?.name ?: stringResource(R.string.home), Modifier.weight(1f), maxLines = 1,
                                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}
