package dev.oscar.hermes

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** A skill opened in [SkillDetailPage]: [row] is its Installed row, or the Hub search result when [installed] is false. */
class SkillTarget(val name: String, val row: JSONObject, val installed: Boolean)

// ---------------------------------------------------------------- skills: installed filter + hub

/** Installed skills (the dashboard list) with a client-side filter on name and description. */
@Composable
internal fun SkillsInstalled(installed: JSONArray, onOpen: (SkillTarget) -> Unit) {
    var q by rememberSaveable { mutableStateOf("") }
    val shown = remember(installed, q) {
        val needle = q.trim().lowercase()
        JSONArray().also { out ->
            for (i in 0 until installed.length()) {
                val o = installed.optJSONObject(i) ?: continue
                if (needle.isEmpty() || o.text("name").lowercase().contains(needle) ||
                    o.text("description").lowercase().contains(needle)) out.put(o)
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        OutlinedTextField(value = q, onValueChange = { q = it }, singleLine = true,
            label = { Text(stringResource(R.string.skl_search)) },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp))
        Box(Modifier.weight(1f).fillMaxWidth()) {
            SkillsList(shown) { onOpen(SkillTarget(it.text("name"), it, true)) }
        }
    }
}

/** Hub tab: query box, search through /admin/skills/search, results with source and trust level. */
@Composable
internal fun SkillsHub(vm: ChatViewModel, prof: String, onOpen: (SkillTarget) -> Unit) {
    val ctl = vm.c.skp
    val hid = vm.c.activeHostId()
    val scope = rememberCoroutineScope()
    var q by rememberSaveable { mutableStateOf("") }
    val hits = ctl.hubSkills
    val busy = ctl.hubSkillsBusy
    val err = ctl.hubSkillsError
    var sort by rememberSaveable { mutableStateOf(HubSort.Relevance.name) }
    val sortMode = HubSort.valueOf(sort)
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(value = q, onValueChange = { q = it }, singleLine = true,
                label = { Text(stringResource(R.string.skl_hub_query)) }, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(8.dp))
            Button(enabled = q.isNotBlank() && !busy,
                onClick = { scope.launch { ctl.searchSkills(hid, q.trim(), prof) } }) {
                Text(stringResource(R.string.skl_hub_search))
            }
        }
        if (!hits.isNullOrEmpty()) Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(HubSort.Relevance to R.string.skl_sort_relevance, HubSort.Downloads to R.string.skl_sort_downloads,
                HubSort.Name to R.string.skl_sort_name).forEach { (m, label) ->
                FilterChip(selected = sortMode == m, onClick = { sort = m.name }, label = { Text(stringResource(label)) })
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                busy -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                err != null -> Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.admin_error, err), style = MaterialTheme.typography.bodyMedium)
                }
                hits == null -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.skl_hub_hint), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                hits.isEmpty() -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.skl_hub_none), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(sortHubSkills(hits, sortMode), key = { "hub:" + it.text("identifier") + it.text("name") }) { h ->
                        HubSkillRow(h) { onOpen(SkillTarget(h.text("name"), h, false)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun HubSkillRow(h: JSONObject, onClick: () -> Unit) {
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(h.text("name"), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            h.text("description").takeIf { it.isNotBlank() }?.let { Muted(it, 2) }
            Text(stringResource(R.string.skl_source_trust, h.text("source"), h.text("trust_level")) +
                (h.hubInstalls()?.let { " · " + stringResource(R.string.skl_installs, formatInstalls(it)) } ?: ""),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Skills section: Installed (dashboard list with filter, opens detail) and Hub (registry search). */
@Composable
internal fun SkillsManage(vm: ChatViewModel, f: AdminFeature, prof: String) {
    var tab by rememberSaveable { mutableStateOf("installed") }
    var open by remember { mutableStateOf<SkillTarget?>(null) }
    // Single-profile calls (hub search, a not-installed skill) use the host's first profile while the ALL view is on.
    val one = if (prof == ADMIN_ALL_PROFILES) f.profilesOf(vm.c.activeHostId()).firstOrNull() ?: "default" else prof
    open?.let { t ->
        SkillDetailPage(vm, f, one, t) { open = null }
        return
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(selected = tab == "installed", onClick = { tab = "installed" },
                label = { Text(stringResource(R.string.skl_tab_installed)) })
            FilterChip(selected = tab == "hub", onClick = { tab = "hub" },
                label = { Text(stringResource(R.string.skl_tab_hub)) })
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (tab == "installed") Loaded(f, dashPath("skills"), prof) { r -> SkillsInstalled(r.arr()) { open = it } }
            else SkillsHub(vm, one) { open = it }
        }
    }
}

// ---------------------------------------------------------------- skill detail

/**
 * One skill: rendered SKILL.md, file list with a file viewer, and install / update / uninstall (confirm first,
 * optional all-profiles scope). Installed skills also open the per-profile switches (the existing toggle).
 */
@Composable
internal fun SkillDetailPage(vm: ChatViewModel, f: AdminFeature, shownProf: String, target: SkillTarget, onBack: () -> Unit) {
    val ctl = vm.c.skp
    val hid = vm.c.activeHostId()
    val scope = rememberCoroutineScope()
    // An installed row carries its own profile (ALL view): every action below acts on that profile.
    val prof = target.row.text("profile").ifBlank { shownProf }
    var installed by remember { mutableStateOf(target.installed) }
    var dialog by remember { mutableStateOf<String?>(null) }
    var switches by remember { mutableStateOf(false) }
    val provenance = target.row.text("provenance")
    val managed = provenance != "bundled"
    LaunchedEffect(target.name, prof, installed) { if (installed) ctl.loadSkillDetail(hid, target.name, prof) }
    val detail = ctl.skillDetail?.takeIf { it.optString("name") == target.name }
    val file = ctl.skillFile
    val err = ctl.error
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack, modifier = Modifier.size(40.dp)) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
            }
            Column(Modifier.weight(1f)) {
                Text(target.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (installed) provenance else stringResource(R.string.skl_not_installed_tag),
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            InfoIcon(stringResource(R.string.skl_detail_info_title), stringResource(R.string.skl_detail_info_text))
            if (installed) OutlinedButton(onClick = { switches = true }) { Text(stringResource(R.string.skl_switches)) }
        }
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!installed) {
                target.row.text("description").takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                Text(stringResource(R.string.skl_source_trust, target.row.text("source"), target.row.text("trust_level")),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Muted(stringResource(R.string.skl_not_installed), 3)
            } else if (file != null) {
                OutlinedButton(onClick = { ctl.closeSkillFile() }) { Text(stringResource(R.string.skl_back_md)) }
                Text(file.path, style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace)
                when {
                    file.error.isNotBlank() -> Muted(stringResource(R.string.admin_error, file.error), 3)
                    file.path.endsWith(".md", ignoreCase = true) -> Markdown(file.text)
                    else -> CodeBlock(file.path.substringAfterLast('.', ""), file.text)
                }
            } else if (detail == null) {
                if (ctl.skillDetailError != null) {
                    Muted(stringResource(R.string.admin_error, ctl.skillDetailError ?: ""), 3)
                    Button(onClick = { scope.launch { ctl.loadSkillDetail(hid, target.name, prof) } }) { Text(stringResource(R.string.admin_retry)) }
                } else Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            } else {
                Markdown(detail.optString("markdown"))
                SectionTitle(stringResource(R.string.skl_files))
                val files = detail.optJSONArray("files")
                (0 until (files?.length() ?: 0)).forEach { i ->
                    val p = files?.optString(i).orEmpty()
                    if (p.isNotBlank()) Text(p, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                        modifier = Modifier.fillMaxWidth().clickable {
                            scope.launch { ctl.loadSkillFile(hid, target.name, p, prof) }
                        }.padding(vertical = 6.dp))
                }
            }
        }
        // Actions: disabled while a write is in flight; the relay can take up to two minutes per profile.
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (ctl.busy) Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Muted(stringResource(R.string.skl_busy), 2)
            }
            if (!installed) {
                Button(enabled = !ctl.busy, onClick = { dialog = "install" }) { Text(stringResource(R.string.skl_install)) }
            } else if (managed) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(enabled = !ctl.busy, onClick = { dialog = "update" }) { Text(stringResource(R.string.skl_update)) }
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(enabled = !ctl.busy, onClick = { dialog = "uninstall" }) { Text(stringResource(R.string.skl_uninstall)) }
                }
            }
            if (!ctl.busy && err != null) Muted(stringResource(R.string.admin_error, err), 3)
            if (!ctl.busy && err == null && ctl.lastTotal > 0) {
                Muted(stringResource(R.string.skl_done, ctl.lastOk, ctl.lastTotal), 1)
            }
        }
    }
    if (switches && installed) {
        ToggleDialog(f, hid, ToggleTarget(true, target.row), f.profilesOf(hid)) { switches = false }
    }
    dialog?.let { kind ->
        var all by remember { mutableStateOf(false) }
        val source = target.row.text("source")
        val trust = target.row.text("trust_level")
        val into = if (all) stringResource(R.string.admin_all_profiles) else prof
        AlertDialog(
            onDismissRequest = { if (!ctl.busy) dialog = null },
            title = { Text(stringResource(when (kind) {
                "install" -> R.string.skl_install_title
                "update" -> R.string.skl_update_title
                else -> R.string.skl_uninstall_title
            })) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(when (kind) {
                        "install" -> stringResource(R.string.skl_install_body, target.name, source, trust, into)
                        "update" -> stringResource(R.string.skl_update_body, target.name, into)
                        else -> stringResource(R.string.skl_uninstall_body, target.name, into)
                    })
                    CheckRow(all, stringResource(if (kind == "install") R.string.skl_all_profiles_install else R.string.skl_all_profiles)) { all = it }
                }
            },
            confirmButton = {
                TextButton(enabled = !ctl.busy, onClick = {
                    dialog = null
                    when (kind) {
                        "install" -> ctl.installSkill(hid, target.row.text("identifier").ifBlank { target.name }, all, prof) {
                            installed = true; f.refresh()
                        }
                        "update" -> ctl.updateSkill(hid, target.name, all, prof) {
                            f.refresh(); scope.launch { ctl.loadSkillDetail(hid, target.name, prof) }
                        }
                        else -> ctl.uninstallSkill(hid, target.name, all, prof) { f.refresh(); onBack() }
                    }
                }) { Text(stringResource(when (kind) {
                    "install" -> R.string.skl_install
                    "update" -> R.string.skl_update
                    else -> R.string.skl_uninstall
                })) }
            },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text(stringResource(R.string.cancel)) } })
    }
}

// ---------------------------------------------------------------- plugins

/**
 * Installed plugins with an enable switch per row and a catalog-backed install dialog.
 * ALL view: the plugins of every profile, each row carries its profile and toggles / opens / removes on it.
 */
@Composable
internal fun PluginsSection(vm: ChatViewModel, f: AdminFeature, prof: String, profiles: List<String>) {
    val ctl = vm.c.skp
    val hid = vm.c.activeHostId()
    val all = prof == ADMIN_ALL_PROFILES
    val one = if (all) profiles.first() else prof
    var reload by remember { mutableStateOf(0) }
    var open by remember { mutableStateOf<Pair<String, String>?>(null) }
    var installing by remember { mutableStateOf(false) }
    LaunchedEffect(prof, reload, hid, profiles) { if (all) f.loadPluginsAll(hid, profiles) else ctl.loadPlugins(hid, prof) }
    open?.let { (p, name) ->
        PluginDetailPage(vm, p, name, onBack = { open = null; reload++ })
        return
    }
    val list = if (all) f.pluginsAll(hid, profiles) else ctl.plugins
    val busy = if (all) f.pluginsAllBusy else ctl.pluginsBusy
    val err = if (all) f.pluginsErrors.entries.joinToString("; ") { "${it.key}: ${it.value}" }.ifBlank { null } else ctl.pluginsError
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            InfoIcon(stringResource(R.string.plg_info_title), stringResource(R.string.plg_info_text))
            Spacer(Modifier.weight(1f))
            Button(enabled = !ctl.busy, onClick = { installing = true }) { Text(stringResource(R.string.plg_install)) }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                list == null && busy -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                list == null -> Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.admin_error, err ?: ""), style = MaterialTheme.typography.bodyMedium)
                    Button(onClick = { reload++ }) { Text(stringResource(R.string.admin_retry)) }
                }
                list.isEmpty() -> EmptyBox()
                else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(list, key = { "plg:" + it.text("profile") + ":" + it.text("name") }) { p ->
                        val own = p.text("profile").ifBlank { one }
                        PluginRow(p, ctl.busy, onToggle = { on ->
                            ctl.setPluginEnabled(hid, p.text("name"), on, false, own) { reload++ }
                        }, onOpen = { open = own to p.text("name") })
                    }
                }
            }
        }
        if (ctl.busy) Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(8.dp))
            Muted(stringResource(R.string.skl_busy), 2)
        } else if (ctl.error != null) {
            Muted(stringResource(R.string.admin_error, ctl.error ?: ""), 3)
        }
    }
    if (installing) PluginInstallDialog(vm, one, startAll = all, onDismiss = { installing = false }) { installing = false; reload++ }
}

@Composable
private fun PluginRow(p: JSONObject, busy: Boolean, onToggle: (Boolean) -> Unit, onOpen: () -> Unit) {
    val enabled = p.optBoolean("enabled")
    Card(Modifier.fillMaxWidth().clickable(onClick = onOpen)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(p.text("name") + profileTag(p), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Switch(checked = enabled, enabled = !busy, onCheckedChange = onToggle)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.admin_version, p.text("version")), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(10.dp))
                Text(stringResource(R.string.plg_source, p.text("source")), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            p.text("description").takeIf { it.isNotBlank() }?.let { Muted(it, 2) }
            p.text("error").takeIf { it.isNotBlank() }?.let { Muted(stringResource(R.string.admin_error, it), 2) }
        }
    }
}

/** Plugin detail: manifest, README, registered items, files; remove with confirm and all-profiles scope. */
@Composable
internal fun PluginDetailPage(vm: ChatViewModel, prof: String, name: String, onBack: () -> Unit) {
    val ctl = vm.c.skp
    val hid = vm.c.activeHostId()
    val scope = rememberCoroutineScope()
    var confirmRemove by remember { mutableStateOf(false) }
    LaunchedEffect(name, prof) { ctl.loadPluginDetail(hid, name, prof) }
    val d = ctl.pluginDetail?.takeIf { it.optString("name") == name }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack, modifier = Modifier.size(40.dp)) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
            }
            Text(name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            InfoIcon(stringResource(R.string.plg_detail_info_title), stringResource(R.string.plg_detail_info_text))
        }
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when {
                d == null && ctl.pluginDetailError != null -> {
                    Muted(stringResource(R.string.admin_error, ctl.pluginDetailError ?: ""), 3)
                    Button(onClick = { scope.launch { ctl.loadPluginDetail(hid, name, prof) } }) { Text(stringResource(R.string.admin_retry)) }
                }
                d == null -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                else -> {
                    if (d.optBoolean("dashboard")) Muted(stringResource(R.string.plg_dashboard), 1)
                    SectionTitle(stringResource(R.string.plg_manifest))
                    CodeBlock("yaml", d.text("manifest"))
                    SectionTitle(stringResource(R.string.plg_registers))
                    val regs = d.optJSONArray("registers")
                    if (regs == null || regs.length() == 0) Muted(stringResource(R.string.plg_no_registers), 2)
                    else (0 until regs.length()).forEach { i ->
                        val r = regs.optJSONObject(i) ?: return@forEach
                        Text(r.text("kind") + "  ·  " + r.text("file"), style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace)
                    }
                    SectionTitle(stringResource(R.string.plg_readme))
                    val readme = d.text("readme")
                    if (readme.isBlank()) Muted(stringResource(R.string.plg_no_readme), 1) else Markdown(readme)
                    SectionTitle(stringResource(R.string.plg_files))
                    val files = d.optJSONArray("files")
                    (0 until (files?.length() ?: 0)).forEach { i ->
                        Text(files?.optString(i).orEmpty(), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    }
                }
            }
        }
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (ctl.busy) Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Muted(stringResource(R.string.skl_busy), 2)
            }
            if (!ctl.busy && ctl.error != null) Muted(stringResource(R.string.admin_error, ctl.error ?: ""), 3)
            Button(enabled = !ctl.busy, onClick = { confirmRemove = true }) { Text(stringResource(R.string.plg_remove)) }
        }
    }
    if (confirmRemove) {
        var all by remember { mutableStateOf(false) }
        val into = if (all) stringResource(R.string.admin_all_profiles) else prof
        AlertDialog(
            onDismissRequest = { if (!ctl.busy) confirmRemove = false },
            title = { Text(stringResource(R.string.plg_remove_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.plg_remove_body, name, into))
                    CheckRow(all, stringResource(R.string.plg_all_profiles)) { all = it }
                }
            },
            confirmButton = {
                TextButton(enabled = !ctl.busy, onClick = {
                    confirmRemove = false
                    ctl.removePlugin(hid, name, all, prof) { onBack() }
                }) { Text(stringResource(R.string.plg_remove)) }
            },
            dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text(stringResource(R.string.cancel)) } })
    }
}

/**
 * Install dialog: Git URL or owner/repo, enable-after-install, all-profiles scope, and a catalog search whose rows fill
 * the field. The dialog stays open with progress while the PC installs (up to two minutes); close is disabled then.
 */
@Composable
private fun PluginInstallDialog(vm: ChatViewModel, prof: String, startAll: Boolean, onDismiss: () -> Unit, onDone: () -> Unit) {
    val ctl = vm.c.skp
    val hid = vm.c.activeHostId()
    val scope = rememberCoroutineScope()
    var id by rememberSaveable { mutableStateOf("") }
    var enable by rememberSaveable { mutableStateOf(true) }
    var all by rememberSaveable { mutableStateOf(startAll) }
    var q by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { if (!ctl.busy) onDismiss() },
        title = { Text(stringResource(R.string.plg_install_title)) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = id, onValueChange = { id = it }, singleLine = true, enabled = !ctl.busy,
                    label = { Text(stringResource(R.string.plg_identifier)) }, modifier = Modifier.fillMaxWidth())
                CheckRow(enable, stringResource(R.string.plg_enable_after), enabled = !ctl.busy) { enable = it }
                CheckRow(all, stringResource(R.string.plg_all_profiles), enabled = !ctl.busy) { all = it }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(value = q, onValueChange = { q = it }, singleLine = true, enabled = !ctl.busy,
                        label = { Text(stringResource(R.string.plg_catalog_search)) }, modifier = Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(enabled = q.isNotBlank() && !ctl.catalogBusy && !ctl.busy,
                        onClick = { scope.launch { ctl.searchCatalog(hid, q.trim(), prof) } }) { Text(stringResource(R.string.skl_hub_search)) }
                }
                val hits = ctl.catalogPlugins
                when {
                    ctl.catalogBusy -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    ctl.catalogError != null -> Muted(stringResource(R.string.admin_error, ctl.catalogError ?: ""), 2)
                    hits != null && hits.isEmpty() -> Muted(stringResource(R.string.plg_catalog_none), 1)
                    hits != null -> hits.forEach { h ->
                        Card(Modifier.fillMaxWidth().clickable(enabled = !ctl.busy) {
                            id = h.text("repo").ifBlank { h.text("name") }
                        }) {
                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(h.text("name"), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                h.text("description").takeIf { it.isNotBlank() }?.let { Muted(it, 2) }
                                Text(h.text("repo"), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                if (ctl.busy) Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Muted(stringResource(R.string.skl_busy), 2)
                } else if (ctl.error != null) {
                    Muted(stringResource(R.string.admin_error, ctl.error ?: ""), 3)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = id.isNotBlank() && !ctl.busy, onClick = {
                ctl.installPlugin(hid, id.trim(), enable, all, prof) { onDone() }
            }) { Text(stringResource(R.string.plg_install)) }
        },
        dismissButton = { TextButton(enabled = !ctl.busy, onClick = onDismiss) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun CheckRow(checked: Boolean, label: String, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled) { onChange(!checked) }, verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(start = 6.dp))
    }
}
