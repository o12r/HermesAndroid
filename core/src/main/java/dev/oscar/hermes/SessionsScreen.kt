package dev.oscar.hermes

import org.json.JSONObject
import kotlinx.coroutines.launch
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.transformable
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.alpha
import android.content.Context
import android.os.Bundle
import android.text.method.LinkMovementMethod
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.zIndex
import kotlinx.coroutines.flow.drop
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusRequester
import androidx.compose.animation.animateContentSize
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import io.noties.markwon.Markwon
import io.noties.markwon.SoftBreakAddsNewLinePlugin
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin
import io.noties.markwon.ext.tables.TablePlugin
import java.util.Date

/** Sub-agent rows are never shown on the sessions page (same rule as desktop and the gateway's default listing). */
private val hiddenSources = setOf("subagent", "sub-agent", "sub_agent")
private fun visibleSession(s: Session): Boolean = s.source !in hiddenSources

/** Source of a copy: one session, one project (with its sessions) or a whole profile's content. */
private class AndCopySrc(val hid: String, val prof: String, val sess: Session? = null, val proj: Project? = null)

/** A profile's projects with their sessions, Home last: same grouping and ordering as before the host tree. */
private fun sessGroupsOf(vm: ChatViewModel, hid: String, pg: ProfileGroup, activeProject: String?, showArchived: Boolean): List<Pair<Project, List<SessionItem>>> {
    val visible = pg.sessions.filter { visibleSession(it.session) }
    val byId = visible.associateBy { it.session.id }
    val seen = mutableSetOf<String>()
    val list = pg.projects.filter { showArchived || !it.archived }.map { p -> p to p.sessionIds.mapNotNull { byId[it] }.also { l -> seen += l.map { it.session.id } } }
    // Not in a listed project: no project, or a hidden (archived) one. Such sessions fall to Home so none vanish.
    val rest = visible.filter { it.session.id !in seen }
    val home = list.find { it.first.isHome }
    // Projects not loaded yet: one open, header-less list instead of a collapsed "Home".
    val homeP = home?.first ?: Project(if (pg.projects.isEmpty()) "__all" else "__home", "Home", null, true, false, false, emptyList())
    val order = compareByDescending<SessionItem> { vm.c.isSessPinned(hid, pg.profile, it.session.id) }.thenByDescending { it.session.lastActive ?: 0.0 }
    val homeList = (home?.second.orEmpty() + rest).distinctBy { it.session.id }.sortedWith(order)
    return list.filter { !it.first.isHome }.map { (p, l) -> p to l.sortedWith(order) }
        .sortedWith(compareByDescending<Pair<Project, List<SessionItem>>> { it.first.id == activeProject }.thenByDescending { it.second.firstOrNull()?.session?.lastActive ?: 0.0 }) +
        listOf(homeP to homeList)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionsScreen(vm: ChatViewModel) {
    // Showing the page (tab switch) or resuming the app reloads every host's sessions; an in-flight reload of a host is reused.
    LaunchedEffect(Unit) { vm.c.refreshAll() }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.c.refreshAll() }
    val exportScope = rememberCoroutineScope(); val exportCtx = LocalContext.current
    var renaming by remember { mutableStateOf<Session?>(null) }
    var deleting by remember { mutableStateOf<Session?>(null) }
    var moving by remember { mutableStateOf<Session?>(null) }
    var creating by remember { mutableStateOf(false) }
    var profDlg by remember { mutableStateOf<Boolean?>(null) }   // null = closed, false = new, true = clone of dlgProf
    var deletingProject by remember { mutableStateOf<Project?>(null) }
    /** Host and profile of the row whose dialog is open (rename/delete/move/project dialogs act on them). */
    var dlgHost by remember { mutableStateOf("") }
    var dlgProf by remember { mutableStateOf("") }
    var changingFolder by remember { mutableStateOf<Project?>(null) }
    var showArchived by remember { mutableStateOf(false) }
    var reordering by remember { mutableStateOf(false) }
    var copySrc by remember { mutableStateOf<AndCopySrc?>(null) }
    var selMode by remember { mutableStateOf(false) }
    var sel by remember { mutableStateOf(setOf<String>()) }
    var deletingMany by remember { mutableStateOf(false) }
    var movingMany by remember { mutableStateOf(false) }
    fun selKey(hid: String, prof: String, id: String) = "$hid|$prof|$id"
    // Picked = selected rows of the dlgHost/dlgProf pair only; a host switch drops the selection.
    // Derived once per composition (ChatController memoises the tree). The pins are read here so the order follows pin changes.
    val hostGroupsNow = vm.c.hostGroups
    val pinsNow = vm.c.sessPins.toList()
    // Sort/group result per host+profile: rebuilt only when that profile's tree, its default project, the archive toggle or the pins change.
    val groupMemo = remember { HashMap<String, Pair<List<Any?>, List<Pair<Project, List<SessionItem>>>>>() }
    val picked: List<Session> = hostGroupsNow.firstOrNull { it.host.id == dlgHost }?.profiles?.firstOrNull { it.profile == dlgProf }
        ?.sessions?.map { it.session }?.filter { selKey(dlgHost, dlgProf, it.id) in sel } ?: emptyList()
    val activeHid = vm.c.activeHostId()
    LaunchedEffect(activeHid) { sel = emptySet(); selMode = false }
    // The FAB goes to the last opened chat's host+profile+project. Unknown, or several targets: the picker sheet asks.
    val fabTarget = vm.c.lastOpened()
    var pickingNewChat by remember { mutableStateOf(false) }
    var reorderHid by remember { mutableStateOf("") }
    fun toggleSel(hid: String, prof: String, id: String) {
        val key = selKey(hid, prof, id)
        if (hid != dlgHost || prof != dlgProf) { dlgHost = hid; dlgProf = prof; sel = emptySet() }
        sel = if (key in sel) sel - key else sel + key; if (sel.isEmpty()) selMode = false
    }
    androidx.activity.compose.BackHandler((selMode || reordering) && LocalPaneFocused.current) { selMode = false; sel = emptySet(); reordering = false }
    // Search (same as desktop): filters by title/preview/id across every host and profile; matching groups open.
    var query by rememberSaveable { mutableStateOf("") }
    val q = query.trim().lowercase()
    val searching = q.isNotEmpty()
    fun hit(si: SessionItem): Boolean = visibleSession(si.session) && (!searching ||
        listOfNotNull(si.session.title, si.session.preview, si.session.id).any { it.lowercase().contains(q) })
    // A project whose name or folder matches shows with all of its sessions.
    fun pHit(p: Project): Boolean = searching && p.id != "__all" && !p.isHome &&
        listOfNotNull(p.name, p.path).any { it.lowercase().contains(q) }
    val anyMatch = hostGroupsNow.any { hg -> hg.profiles.any { pg -> pg.sessions.any { hit(it) } || pg.projects.any { pHit(it) } } }
    androidx.activity.compose.BackHandler(searching && !selMode && !reordering && LocalPaneFocused.current) { query = "" }
    var recentOpen by rememberSaveable { mutableStateOf(true) }
    // Collapsed state per project; the active project (or Home) starts open.
    val open = remember { mutableStateMapOf<String, Boolean>() }
    if (pickingNewChat) NewChatPicker(vm) { pickingNewChat = false }
    Scaffold(
        topBar = { Column { HermesTopBar(vm,
            title = { Text(if (selMode) stringResource(R.string.n_selected, picked.size) else stringResource(R.string.app_name), maxLines = 1, softWrap = false, style = MaterialTheme.typography.titleMedium) },
            nav = if (selMode) ({ IconButton(onClick = { selMode = false; sel = emptySet() }, modifier = Modifier.size(40.dp)) { Icon(Icons.Default.Close, null) } }) else null,
            onRefresh = { vm.c.refreshAll(); vm.c.conn.refreshSessions() },
            actions = {
            if (reordering) TextButton(onClick = { reordering = false }) { Text(stringResource(R.string.reorder_done)) }
            else if (selMode) {
                IconButton(onClick = { movingMany = true }, enabled = picked.isNotEmpty()) { Icon(Icons.Default.Folder, stringResource(R.string.move_to_project)) }
                IconButton(onClick = { deletingMany = true }, enabled = picked.isNotEmpty()) { Icon(Icons.Default.Delete, stringResource(R.string.delete)) }
            } else {
            }
        })
            if (vm.c.loading) LinearProgressIndicator(Modifier.fillMaxWidth()) else Spacer(Modifier.height(4.dp))
            ChatTabs(vm, onList = true) } },
        floatingActionButton = { if (!selMode && !reordering) ExtendedFloatingActionButton(onClick = {
                if (fabTarget == null || vm.c.needsNewChatPicker) pickingNewChat = true
                else vm.panes.inOther { vm.c.newChatAt(fabTarget.first, fabTarget.second, fabTarget.third) }
            }, icon = { Icon(Icons.Default.Add, null) },
            text = { Text(newChatLabel(vm, fabTarget)) }) },
        contentWindowInsets = WindowInsets(0)
    ) { pad ->
        val cs = MaterialTheme.colorScheme
        // Compact rows (plain Row instead of ListItem: fewer slots/measure passes per row, fixed heights).
        if (reordering) ReorderProfiles(vm, reorderHid, Modifier.padding(pad).fillMaxSize()) else
        PullToRefreshBox(isRefreshing = vm.c.loading, onRefresh = { vm.c.refreshAll(); vm.c.conn.refreshSessions() },
            modifier = Modifier.padding(pad).fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize()) {
          copySrc?.let { src -> item(key = "copy-form", contentType = "copy") { AndCopyForm(vm, src) { copySrc = null } } }
          item(key = "search", contentType = "search") {
            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                placeholder = { Text(stringResource(R.string.search_sessions)) }, singleLine = true,
                leadingIcon = { Icon(Icons.Default.Search, null) },
                trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Default.Close, stringResource(R.string.cancel)) } },
                textStyle = MaterialTheme.typography.bodyMedium)
          }
          if (searching && hostGroupsNow.isNotEmpty() && !anyMatch) item(key = "nomatch") {
            Text(stringResource(R.string.sessions_no_match), Modifier.fillMaxWidth().padding(24.dp),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center, color = cs.onSurfaceVariant)
          }
          if (vm.panes.showRecent && !searching) {
            val recent = hostGroupsNow.flatMap { hg -> hg.profiles.flatMap { it.sessions } }
                .filter { visibleSession(it.session) }
                .sortedByDescending { it.session.lastActive ?: 0.0 }.take(vm.panes.recentCount)
            if (recent.isNotEmpty()) {
              item(key = "recent:h", contentType = "prof") {
                Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = 34.dp).height(androidx.compose.foundation.layout.IntrinsicSize.Min)
                    .background(cs.surface).clickable { recentOpen = !recentOpen }.padding(end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.width(4.dp).fillMaxHeight().background(cs.tertiary))
                    Icon(if (recentOpen) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null, Modifier.padding(start = 8.dp, end = 6.dp).size(18.dp))
                    Text(stringResource(R.string.recent_chats), style = MaterialTheme.typography.titleSmall,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, color = cs.tertiary)
                }
                HorizontalDivider()
              }
              if (recentOpen) items(recent, key = { "recent:" + it.hostId + "|" + it.profile + "|" + it.session.id }, contentType = { "sess" }) { si ->
                val s = si.session
                val time = remember(s.lastActive, vm.c.clock) { s.lastActive?.let { Formats.fmtTime((it * 1000).toLong()) } ?: "" }
                val hostName = vm.c.conn.registry.host(si.hostId)?.let { vm.c.conn.registry.displayName(it) } ?: si.hostId
                val busyR = s.id in vm.c.busyIds(si.hostId, si.profile)
                Row(Modifier.fillMaxWidth().heightIn(min = 40.dp)
                    .clickable { vm.panes.inOther { vm.c.openSession(si.hostId, si.profile, s.id, s.title) } }
                    .padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text((if (busyR) "⏳ " else "") + (s.title ?: s.preview ?: s.id), style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(si.profile + " · " + hostName, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant, maxLines = 1)
                    }
                    Text(time + " · " + s.count, Modifier.padding(start = 6.dp), style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant, maxLines = 1)
                }
              }
            }
          }
          // Host (parent) -> profile -> project -> session. Contract (chunk C): hostGroups, expandedHosts,
          // expandedProfiles keyed "hostId|profile", toggleHost, toggleProfile, openSession, busyIds, isSessPinned, setSessPinned.
          hostGroupsNow.forEach { hg ->
            if (searching && hg.profiles.none { pg -> pg.sessions.any { hit(it) } || pg.projects.any { pHit(it) } }) return@forEach
            val hid = hg.host.id
            val hOpen = searching || hid in vm.c.expandedHosts
            val dim = if (hg.offline) 0.55f else 1f
            val activeHost = hid == vm.c.conn.registry.activeHostId
            item(key = "host:$hid", contentType = "host") {
                HostHeaderRow(hg.host, hg.status, activeHost, hOpen, name = vm.c.conn.registry.displayName(hg.host)) { vm.c.toggleHost(hid) }
            }
            if (hOpen) hg.profiles.forEach { pg ->
              val prof = pg.profile
              val pKey = hid + "|" + prof
              val profOpen = searching || pKey in vm.c.expandedProfiles
              val projsOf = pg.projects
              // This host+profile's own default project (stored per pair); no profile is special.
              val activeOf = vm.c.proj.loadSnap(prof, hid)?.third
              val gKey = listOf<Any?>(pg, activeOf, showArchived, pinsNow)
              val groups = groupMemo[pKey]?.takeIf { it.first == gKey }?.second
                  ?: sessGroupsOf(vm, hid, pg, activeOf, showArchived).also { groupMemo[pKey] = gKey to it }
              val shown = if (!searching) groups else groups.map { (p, l) -> p to (if (pHit(p)) l else l.filter { hit(it) }) }.filter { it.second.isNotEmpty() || pHit(it.first) }
              if (searching && shown.isEmpty()) return@forEach
              val busy = vm.c.busyIds(hid, prof)
              val live: Set<String> = vm.c.conn.connection(hid)?.liveKeys?.get(prof) ?: emptySet()
              item(key = "prof:$pKey", contentType = "prof") {
                var menu by remember { mutableStateOf(false) }
                Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = 34.dp).height(androidx.compose.foundation.layout.IntrinsicSize.Min).alpha(dim)
                    .background(cs.surface)
                    .combinedClickable(onLongClick = { menu = true }) { vm.c.toggleProfile(hid, prof) }
                    .padding(end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.width(4.dp).fillMaxHeight().background(cs.primary))
                    Icon(if (profOpen) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null, Modifier.padding(start = 8.dp, end = 6.dp).size(18.dp))
                    Column {
                        Text(prof, style = MaterialTheme.typography.titleSmall, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, color = cs.primary)
                        if (profOpen) Text(stringResource(R.string.projects_count, projsOf.count { !it.isHome && !it.archived }),
                            style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                    }
                    Spacer(Modifier.weight(1f))
                    if (live.isNotEmpty()) Text("●", Modifier.padding(end = 4.dp), color = cs.tertiary, style = MaterialTheme.typography.labelMedium)
                    Box { IconButton(onClick = { menu = true }, Modifier.size(32.dp)) { Icon(Icons.Default.MoreVert, null, Modifier.size(18.dp)) }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem(text = { Text(stringResource(R.string.new_project)) }, leadingIcon = { Icon(Icons.Default.CreateNewFolder, null) },
                                onClick = { menu = false; dlgHost = hid; dlgProf = prof; creating = true })
                            DropdownMenuItem(text = { Text(stringResource(R.string.new_chat_here)) }, leadingIcon = { Icon(Icons.Default.Add, null) },
                                onClick = { menu = false; vm.c.proj.enterProfile(prof, hid); dlgHost = hid; dlgProf = prof; vm.panes.inOther { vm.c.proj.newChatIn(null, hid, prof) } })
                            DropdownMenuItem(text = { Text(stringResource(R.string.prof_new)) }, leadingIcon = { Icon(Icons.Default.PersonAdd, null) },
                                onClick = { menu = false; dlgHost = hid; dlgProf = prof; profDlg = false })
                            DropdownMenuItem(text = { Text(stringResource(R.string.prof_clone)) }, leadingIcon = { Icon(Icons.Default.ContentCopy, null) },
                                onClick = { menu = false; dlgHost = hid; dlgProf = prof; profDlg = true })
                            DropdownMenuItem(text = { Text(stringResource(R.string.copy_to)) },
                                onClick = { menu = false; copySrc = AndCopySrc(hid, prof) })
                            DropdownMenuItem(text = { Text(stringResource(R.string.reorder_profiles)) }, leadingIcon = { Icon(Icons.Default.DragHandle, null) },
                                onClick = { menu = false; selMode = false; sel = emptySet(); reorderHid = hid; reordering = true })
                        } }
                }
                HorizontalDivider()
                    if (profDlg != null && dlgHost == hid && dlgProf == prof) {
                        val clone = profDlg == true
                        var pname by remember(clone) { mutableStateOf("") }
                        var withSessions by remember(clone) { mutableStateOf(false) }
                        var withMemory by remember(clone) { mutableStateOf(false) }
                        var withProj by remember(clone) { mutableStateOf(false) }
                        val ctl = vm.c.skp
                        val valid = Regex("[a-z0-9][a-z0-9_-]{0,63}").matches(pname) && pname != "default"
                        Column(Modifier.fillMaxWidth().background(cs.surfaceVariant).padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(if (clone) stringResource(R.string.prof_clone) + ": " + prof else stringResource(R.string.prof_new), style = MaterialTheme.typography.labelLarge)
                            OutlinedTextField(pname, { pname = it.lowercase() }, label = { Text(stringResource(R.string.prof_name)) }, singleLine = true, enabled = !ctl.profileBusy,
                                modifier = Modifier.fillMaxWidth(), supportingText = { Text(stringResource(R.string.prof_name_help)) })
                            if (clone) {
                                Text(stringResource(R.string.prof_clone_help), style = MaterialTheme.typography.bodySmall)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(withSessions, { withSessions = it }, enabled = !ctl.profileBusy)
                                    Text(stringResource(R.string.prof_keep_sessions), Modifier.padding(end = 12.dp))
                                    Checkbox(withMemory, { withMemory = it }, enabled = !ctl.profileBusy)
                                    Text(stringResource(R.string.prof_keep_memory), Modifier.padding(end = 12.dp))
                                    Checkbox(withProj, { withProj = it }, enabled = !ctl.profileBusy)
                                    Text(stringResource(R.string.prof_keep_projects))
                                }
                            }
                            ctl.profileError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (ctl.profileBusy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.weight(1f))
                                TextButton(onClick = { profDlg = null }) { Text(stringResource(R.string.cancel)) }
                                TextButton(enabled = valid && !ctl.profileBusy, onClick = {
                                    ctl.createProfile(hid, pname, if (clone) prof else null, clone && withSessions, clone && withMemory) {
                                        if (clone && withProj) vm.c.clone.start(CloneSpec(hid, prof, hid, pname,
                                            projects = vm.c.projectsOf(hid, prof).filter { !it.isHome && !it.isAuto && !it.archived && it.path != null }))
                                        profDlg = null
                                    }
                                }) { Text(stringResource(if (clone) R.string.prof_do_clone else R.string.prof_do_create)) }
                            }
                        }
                    }
              }
              if (profOpen) shown.forEach { (p, list) ->
                val okey = pKey + ":" + p.id
                val isOpen = searching || p.id == "__all" || p.isHome || vm.c.projectOpen(hid, prof, p.id)
                if (p.id != "__all" && !p.isHome) item(key = "h:" + okey, contentType = "proj") {
                    var menu by remember { mutableStateOf(false) }
                    val active = p.id == activeOf
                    val fabPicked = fabTarget == Triple(hid, prof, p.id)
                    Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = 32.dp).height(androidx.compose.foundation.layout.IntrinsicSize.Min).alpha(dim)
                        .background(if (active || fabPicked) cs.primaryContainer else cs.surfaceContainerLow)
                        .combinedClickable(onLongClick = { menu = true }) { vm.c.toggleProject(hid, prof, p.id) }.padding(start = 20.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.width(3.dp).fillMaxHeight().background(cs.secondary))
                        Icon(if (isOpen) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null, Modifier.padding(start = 4.dp, end = 6.dp).size(16.dp))
                        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                            Text((if (p.isHome) stringResource(R.string.home) else p.name), Modifier.weight(1f, fill = false),
                                style = MaterialTheme.typography.bodySmall, color = cs.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(list.size.toString(), Modifier.padding(start = 6.dp), style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                        }
                        if (list.any { x -> x.session.id in live }) Text("●", Modifier.padding(end = 4.dp), color = cs.tertiary, style = MaterialTheme.typography.labelMedium)
                        Box { IconButton(onClick = { menu = true }, Modifier.size(32.dp)) { Icon(Icons.Default.MoreVert, null, Modifier.size(18.dp)) }
                            DropdownMenu(menu, { menu = false }) {
                                p.path?.let { DropdownMenuItem(text = { Text(it, style = MaterialTheme.typography.labelSmall) }, enabled = false, onClick = {}) }
                                DropdownMenuItem(text = { Text(stringResource(R.string.new_chat_here)) }, leadingIcon = { Icon(Icons.Default.Add, null) },
                                    onClick = { menu = false; vm.c.proj.enterProfile(prof, hid); dlgHost = hid; dlgProf = prof; vm.c.proj.newChatIn(p, hid, prof) })
                                if (!p.isHome && !p.isAuto) DropdownMenuItem(text = { Text(stringResource(if (active) R.string.unset_default else R.string.set_default)) },
                                    leadingIcon = { Icon(Icons.Default.Star, null) }, onClick = { menu = false; dlgHost = hid; dlgProf = prof; vm.c.proj.setActiveProject(if (active) null else p, hid, prof) })
                                if (!p.isHome && !p.isAuto) DropdownMenuItem(text = { Text(stringResource(if (p.archived) R.string.unarchive else R.string.archive)) },
                                    leadingIcon = { Icon(Icons.Default.Archive, null) }, onClick = { menu = false; dlgHost = hid; dlgProf = prof; vm.c.proj.archiveProject(p, restore = p.archived, hostId = hid, prof = prof) })
                                if (!p.isHome && !p.isAuto) DropdownMenuItem(text = { Text(stringResource(R.string.pf_change_folder)) },
                                    leadingIcon = { Icon(Icons.Default.FolderOpen, null) }, onClick = { menu = false; dlgHost = hid; dlgProf = prof; changingFolder = p })
                                if (!p.isHome && !p.isAuto) DropdownMenuItem(text = { Text(stringResource(R.string.copy_to)) },
                                    onClick = { menu = false; copySrc = AndCopySrc(hid, prof, proj = p) })
                                if (!p.isHome && !p.isAuto) DropdownMenuItem(text = { Text(stringResource(R.string.delete_project)) },
                                    leadingIcon = { Icon(Icons.Default.Delete, null) }, onClick = { menu = false; dlgHost = hid; dlgProf = prof; deletingProject = p })
                            } }
                    }
                }
                if (isOpen) items(list, key = { okey + ":" + it.session.id }, contentType = { "sess" }) { si -> val s = si.session
                    var menu by remember { mutableStateOf(false) }
                    val time = remember(s.lastActive, vm.c.clock) { s.lastActive?.let { Formats.fmtTime((it * 1000).toLong()) } ?: "" }
                    val ctxRow = vm.c.proj.sessionCtx[s.id]
                    val isSel = selKey(hid, prof, s.id) in sel
                    val pinnedS = vm.c.isSessPinned(hid, prof, s.id)
                    val isActiveSess = s.id in live
                    Row(Modifier.fillMaxWidth().heightIn(min = 36.dp).alpha(dim)
                        .then(if (isSel) Modifier.background(cs.primaryContainer) else Modifier)
                        .combinedClickable(onLongClick = { if (selMode) toggleSel(hid, prof, s.id) else menu = true },
                            onDoubleClick = { if (!selMode) { dlgHost = hid; dlgProf = prof; renaming = s } }) {
                            if (selMode) toggleSel(hid, prof, s.id)
                            else vm.panes.inOther { vm.c.openSession(hid, prof, s.id, s.title) } }
                        .padding(start = 4.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        // context used/max sits in the indent column (left of the title), under profile > project
                        Box(Modifier.width(if (p.isHome) 56.dp else 72.dp).padding(end = 6.dp), contentAlignment = Alignment.CenterEnd) {
                            if (ctxRow != null) Text(fmtTok(ctxRow.first) + "/" + fmtTok(ctxRow.second),
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp), maxLines = 1, softWrap = false,
                                color = if (ctxRow.second > 0 && ctxRow.first * 100 / ctxRow.second >= 80) cs.error else cs.onSurfaceVariant)
                        }
                        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                            if (pinnedS) Icon(Icons.Default.PushPin, null, Modifier.size(14.dp), tint = cs.primary); Text((if (s.id in busy) "⏳ " else "") + (s.title ?: s.preview ?: s.id), Modifier.weight(1f),
                                style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Text(time + " · " + s.count, Modifier.padding(start = 6.dp), style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant, maxLines = 1)
                        if (isActiveSess) Text("●", Modifier.padding(start = 4.dp), color = cs.tertiary, style = MaterialTheme.typography.labelMedium)
                        if (selMode) Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) { if (isSel) Icon(Icons.Default.Check, null, Modifier.size(18.dp)) }
                        else Box { IconButton(onClick = { menu = true }, Modifier.size(32.dp)) { Icon(Icons.Default.MoreVert, null, Modifier.size(18.dp)) }
                            DropdownMenu(menu, { menu = false }) {
                                DropdownMenuItem(text = { Text(stringResource(if (pinnedS) R.string.unpin_session else R.string.pin_session)) }, leadingIcon = { Icon(Icons.Default.PushPin, null) },
                                    onClick = { menu = false; vm.c.setSessPinned(hid, prof, s.id, !pinnedS) })
                                DropdownMenuItem(text = { Text(stringResource(R.string.export_md)) }, leadingIcon = { Icon(Icons.Default.Share, null) },
                                    onClick = { menu = false; exportSessionMarkdown(vm, exportCtx, exportScope, prof, s, hid) })
                                DropdownMenuItem(text = { Text(stringResource(R.string.select_multiple)) }, leadingIcon = { Icon(Icons.Default.Checklist, null) },
                                    onClick = { menu = false; dlgHost = hid; dlgProf = prof; sel = setOf(selKey(hid, prof, s.id)); selMode = true })
                                DropdownMenuItem(text = { Text(stringResource(R.string.move_to_project)) }, onClick = { menu = false; dlgHost = hid; dlgProf = prof; moving = s })
                                DropdownMenuItem(text = { Text(stringResource(R.string.copy_to)) }, onClick = { menu = false; copySrc = AndCopySrc(hid, prof, sess = s) })
                                DropdownMenuItem(text = { Text(stringResource(R.string.rename)) }, onClick = { menu = false; dlgHost = hid; dlgProf = prof; renaming = s })
                                DropdownMenuItem(text = { Text(stringResource(R.string.delete)) }, onClick = { menu = false; dlgHost = hid; dlgProf = prof; deleting = s })
                            } }
                    }
                }
              }
              if (profOpen) item(key = "archived-toggle:$pKey", contentType = "toggle") {
                if (projsOf.any { it.archived }) TextButton(onClick = { showArchived = !showArchived }, Modifier.padding(4.dp)) {
                    Text(stringResource(if (showArchived) R.string.hide_archived else R.string.show_archived)) }
              }
            }
          }
          item(key = "fab-space") { Spacer(Modifier.height(88.dp)) }
        }
        }
    }
    if (deletingMany) AlertDialog(onDismissRequest = { deletingMany = false }, title = { Text(stringResource(R.string.delete_n_sessions_q, picked.size)) },
        confirmButton = { TextButton(onClick = { vm.c.proj.deleteMany(picked, dlgHost, dlgProf); deletingMany = false; selMode = false; sel = emptySet() }) { Text(stringResource(R.string.delete)) } },
        dismissButton = { TextButton(onClick = { deletingMany = false }) { Text(stringResource(R.string.cancel)) } })
    if (movingMany || moving != null || creating) LaunchedEffect(dlgHost) { vm.c.pc.loadPcHome(dlgHost) }
    if (movingMany) AlertDialog(onDismissRequest = { movingMany = false }, title = { Text(stringResource(R.string.move_to_project)) },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            vm.c.proj.moveTargets(dlgHost, dlgProf).forEach { p ->
                val can = p.path != null || p.homeCwd != null
                ListItem(headlineContent = { Text(if (p.isHome) stringResource(R.string.home) else p.name) },
                    supportingContent = { Text(p.path ?: p.homeCwd ?: stringResource(R.string.move_no_folder), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    modifier = Modifier.clickable(enabled = can) { vm.c.proj.moveManyToProject(picked, p, dlgHost, dlgProf); movingMany = false; selMode = false; sel = emptySet() })
            }
        } },
        confirmButton = {}, dismissButton = { TextButton(onClick = { movingMany = false }) { Text(stringResource(R.string.cancel)) } })
    moving?.let { s ->
        val current = vm.c.proj.moveTargets(dlgHost, dlgProf).find { s.id in it.sessionIds }
        AlertDialog(onDismissRequest = { moving = null }, title = { Text(stringResource(R.string.move_to_project)) },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                vm.c.proj.moveTargets(dlgHost, dlgProf).forEach { p ->
                    val can = p.path != null || p.homeCwd != null
                    ListItem(headlineContent = { Text(if (p.isHome) stringResource(R.string.home) else p.name) },
                        supportingContent = { Text(p.path ?: p.homeCwd ?: stringResource(R.string.move_no_folder), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        trailingContent = { if (p == current) Icon(Icons.Default.Check, null) },
                        modifier = Modifier.clickable(enabled = can && p != current) { vm.c.proj.moveToProject(s, p, dlgHost, dlgProf); moving = null })
                }
            } },
            confirmButton = {}, dismissButton = { TextButton(onClick = { moving = null }) { Text(stringResource(R.string.cancel)) } })
    }
    if (creating) {
        var name by remember { mutableStateOf("") }
        var folder by remember { mutableStateOf("") }
        var browseNew by remember { mutableStateOf(true) }   // the folder picker opens straight away when a project is created
        if (browseNew) FolderPicker(vm, start = folder.ifBlank { vm.c.pc.pcHomeOf(dlgHost) }, onPick = { folder = it; if (name.isBlank()) name = it.trimEnd('\\').substringAfterLast('\\'); browseNew = false }, onClose = { browseNew = false }, hostId = dlgHost)
        if (!browseNew) AlertDialog(onDismissRequest = { creating = false }, title = { Text(stringResource(R.string.new_project)) },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text(stringResource(R.string.project_name)) }, singleLine = true)
                OutlinedTextField(folder, { folder = it }, label = { Text(stringResource(R.string.project_folder)) }, singleLine = true,
                    trailingIcon = { IconButton(onClick = { browseNew = true }) { Icon(Icons.Default.FolderOpen, stringResource(R.string.pf_browse)) } },
                    supportingText = { Text(stringResource(R.string.project_folder_help)) })
            } },
            confirmButton = { TextButton(onClick = { vm.c.proj.createProject(name, folder, hostId = dlgHost, prof = dlgProf); creating = false }, enabled = name.isNotBlank() && folder.isNotBlank()) {
                Text(stringResource(R.string.save)) } },
            dismissButton = { TextButton(onClick = { creating = false }) { Text(stringResource(R.string.cancel)) } })
    }
    vm.c.proj.missingFolder?.let { m -> val name = m.name; val path = m.path
        AlertDialog(onDismissRequest = { vm.c.proj.missingFolder = null }, title = { Text(stringResource(R.string.folder_missing_title)) },
            text = { Text(stringResource(R.string.folder_missing_text, path)) },
            confirmButton = { Button(onClick = { vm.c.proj.missingFolder = null; vm.c.proj.createProject(name, path, mkdir = true, hostId = m.hostId, prof = m.prof) }) { Text(stringResource(R.string.create_folder)) } },
            dismissButton = { TextButton(onClick = { vm.c.proj.missingFolder = null }) { Text(stringResource(R.string.cancel)) } })
    }
    changingFolder?.let { p -> FolderPicker(vm, start = p.path, onPick = { vm.c.proj.changeProjectFolder(p, it, dlgHost, dlgProf); changingFolder = null }, onClose = { changingFolder = null }, hostId = dlgHost) }
    deletingProject?.let { p ->
        var withFolder by remember(p.id) { mutableStateOf(false) }
        var withSessions by remember(p.id) { mutableStateOf(false) }
        AlertDialog(onDismissRequest = { deletingProject = null }, title = { Text(stringResource(R.string.delete_project_q, p.name)) },
            text = { Column {
                Text(stringResource(R.string.delete_project_note))
                if (p.sessionIds.isNotEmpty()) Row(Modifier.fillMaxWidth().clickable { withSessions = !withSessions }.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(withSessions, { withSessions = it })
                    Text(stringResource(R.string.delete_project_sessions, p.sessionIds.size), color = if (withSessions) MaterialTheme.colorScheme.error else androidx.compose.ui.graphics.Color.Unspecified)
                }
                if (p.path != null) Row(Modifier.fillMaxWidth().clickable { withFolder = !withFolder }.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(withFolder, { withFolder = it })
                    Column { Text(stringResource(R.string.delete_project_folder), color = if (withFolder) MaterialTheme.colorScheme.error else androidx.compose.ui.graphics.Color.Unspecified)
                        Text(p.path!!, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            } },
            confirmButton = { TextButton(onClick = { vm.c.proj.deleteProject(p, withFolder, withSessions, dlgHost, dlgProf); deletingProject = null }) { Text(stringResource(R.string.delete)) } },
            dismissButton = { TextButton(onClick = { deletingProject = null }) { Text(stringResource(R.string.cancel)) } })
    }
    renaming?.let { s ->
        var t by remember { mutableStateOf(s.title ?: "") }
        AlertDialog(onDismissRequest = { renaming = null }, title = { Text(stringResource(R.string.rename)) },
            text = { OutlinedTextField(t, { t = it }, singleLine = true) },
            confirmButton = { TextButton(onClick = { vm.c.msg.rename(s, t, dlgHost, dlgProf); renaming = null }) { Text(stringResource(R.string.save)) } },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text(stringResource(R.string.cancel)) } })
    }
    deleting?.let { s ->
        AlertDialog(onDismissRequest = { deleting = null }, title = { Text(stringResource(R.string.delete_session_q)) }, text = { Text(s.title ?: s.id) },
            confirmButton = { TextButton(onClick = { vm.c.msg.delete(s, dlgHost, dlgProf); deleting = null }) { Text(stringResource(R.string.delete)) } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.cancel)) } })
    }
}

/** Inline (non-modal) "Copy to..." panel: pick any host + profile (+ project for a session); the client carries the data. */
@Composable
private fun AndCopyForm(vm: ChatViewModel, src: AndCopySrc, onDismiss: () -> Unit) {
    val hub = vm.c
    val ctl = hub.clone
    val cs = MaterialTheme.colorScheme
    val hosts = hub.conn.registry.hosts()
    var dstHost by remember(src) { mutableStateOf(src.hid) }
    var dstProf by remember(src) { mutableStateOf(src.prof) }
    var dstProj by remember(src) { mutableStateOf<Project?>(null) }
    var withConfig by remember(src) { mutableStateOf(false) }
    var withProjects by remember(src) { mutableStateOf(true) }
    var withSessions by remember(src) { mutableStateOf(true) }
    var withProjSessions by remember(src) { mutableStateOf(false) }
    val profiles = hub.profilesOf(dstHost)
    val targetProjects = hub.projectsOf(dstHost, dstProf).filter { !it.isHome && !it.isAuto && !it.archived && it.path != null }
    val srcProfSessions = hub.hostSessions["${src.hid}|${src.prof}"].orEmpty().filter { visibleSession(it) }
    val srcProjects = hub.projectsOf(src.hid, src.prof).filter { !it.isHome && !it.isAuto && !it.archived && it.path != null }
    val title = when {
        src.sess != null -> src.sess.title ?: src.sess.preview ?: src.sess.id
        src.proj != null -> src.proj.name
        else -> src.prof
    }
    val keepFolder = stringResource(R.string.copy_keep_folder)
    @Composable
    fun Pick(label: String, value: String, options: List<Pair<String, () -> Unit>>) {
        var open by remember { mutableStateOf(false) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.width(72.dp), style = MaterialTheme.typography.bodySmall)
            Box {
                OutlinedButton(onClick = { open = true }, enabled = !ctl.busy) { Text(value, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    for ((t, f) in options) DropdownMenuItem(text = { Text(t) }, onClick = { open = false; f() })
                }
            }
        }
    }
    Column(Modifier.fillMaxWidth().background(cs.surfaceVariant).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.copy_to) + ": " + title, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Pick(stringResource(R.string.copy_host), hosts.firstOrNull { it.id == dstHost }?.let { hub.conn.registry.displayName(it) } ?: dstHost,
            hosts.map { h -> hub.conn.registry.displayName(h) to { dstHost = h.id; dstProf = hub.profilesOf(h.id).firstOrNull() ?: "default"; dstProj = null } })
        Pick(stringResource(R.string.copy_profile), dstProf, profiles.map { p -> p to { dstProf = p; dstProj = null } })
        if (src.sess != null) Pick(stringResource(R.string.copy_project), dstProj?.name ?: keepFolder,
            listOf(keepFolder to { dstProj = null }) + targetProjects.map { p -> p.name to { dstProj = p } })
        if (src.proj != null) Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(withProjSessions, { withProjSessions = it }, enabled = !ctl.busy)
            Text(stringResource(R.string.copy_sessions) + " (${src.proj.sessionIds.size})", style = MaterialTheme.typography.bodySmall)
        }
        if (src.sess == null && src.proj == null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(withConfig, { withConfig = it }, enabled = !ctl.busy)
                Text(stringResource(R.string.copy_config), Modifier.padding(end = 12.dp), style = MaterialTheme.typography.bodySmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(withProjects, { withProjects = it }, enabled = !ctl.busy)
                Text(stringResource(R.string.copy_projects) + " (${srcProjects.size})", Modifier.padding(end = 12.dp), style = MaterialTheme.typography.bodySmall)
                Checkbox(withSessions, { withSessions = it }, enabled = !ctl.busy)
                Text(stringResource(R.string.copy_sessions) + " (${srcProfSessions.size})", style = MaterialTheme.typography.bodySmall)
            }
        }
        ctl.info?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        ctl.error?.let { Text(it, color = cs.error, style = MaterialTheme.typography.bodySmall) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (ctl.busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { ctl.clear(); onDismiss() }) { Text(stringResource(R.string.cancel)) }
            TextButton(enabled = !ctl.busy, onClick = {
                val spec = when {
                    src.sess != null -> CloneSpec(src.hid, src.prof, dstHost, dstProf, listOf(src.sess.id), dstProj?.path)
                    src.proj != null -> CloneSpec(src.hid, src.prof, dstHost, dstProf, if (withProjSessions) src.proj.sessionIds else emptyList(), null, listOf(src.proj))
                    else -> CloneSpec(src.hid, src.prof, dstHost, dstProf,
                        if (withSessions) srcProfSessions.map { it.id } else emptyList(), null,
                        if (withProjects) srcProjects else emptyList(), withConfig)
                }
                ctl.start(spec)
            }) { Text(stringResource(R.string.copy_do)) }
        }
    }
}
