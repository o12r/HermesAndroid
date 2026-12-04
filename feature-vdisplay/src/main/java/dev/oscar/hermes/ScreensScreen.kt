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
import androidx.compose.material.icons.outlined.Info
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


@Composable
fun screenLabel(sc: PcScreen): String {
    val base = if (sc.role == "main") stringResource(R.string.screen_main) else stringResource(R.string.screen_secondary, maxOf(1, sc.index))
    return when (sc.kind) {
        "screen-off" -> stringResource(R.string.screen_off_for, base)
        "agent" -> sc.title ?: sc.session ?: "?"
        else -> base
    }
}

/** One titled row of the PC page: [title] on the left with an (i) that opens [info]; [actions] on the right. */
@Composable
private fun PcCard(title: String, info: String, actions: @Composable RowScope.() -> Unit) {
    var show by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        IconButton(onClick = { show = true }, modifier = Modifier.size(28.dp)) {
            Icon(Icons.Outlined.Info, stringResource(R.string.pc_info), Modifier.size(18.dp), tint = MaterialTheme.colorScheme.outline) }
        Spacer(Modifier.weight(1f))
        actions()
    }
    if (show) AlertDialog(onDismissRequest = { show = false }, title = { Text(title) }, text = { Text(info) },
        confirmButton = { TextButton(onClick = { show = false }) { Text(stringResource(R.string.admin_close)) } })
}

/** Resolution + refresh rate of this chat's agent screen: presets plus a custom W x H @ Hz entry (relay POST /vdisplay/mode). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AgentModeCard(vm: ChatViewModel) {
    val scr = vm.c.scr
    var w by remember { mutableStateOf("") }
    var h by remember { mutableStateOf("") }
    var hz by remember { mutableStateOf("") }
    val cur = scr.vdAgentMode
    val custom = AgentScreenMode.of(w.toIntOrNull(), h.toIntOrNull(), hz.toIntOrNull())
    val canApply = scr.vdAgent && !scr.vdBusy
    PcCard(stringResource(R.string.vd_mode_title), stringResource(R.string.vd_mode_hint)) {
        Text(cur?.toString() ?: "—", style = MaterialTheme.typography.labelLarge)
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        AgentScreenMode.PRESETS.forEach { p ->
            FilterChip(selected = cur == p, onClick = { scr.setAgentMode(p) }, enabled = canApply, label = { Text(p.toString()) })
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        val kb = KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number)
        OutlinedTextField(w, { w = it.filter(Char::isDigit).take(4) }, Modifier.weight(1f), label = { Text(stringResource(R.string.vd_mode_w)) }, singleLine = true, keyboardOptions = kb)
        Text("×")
        OutlinedTextField(h, { h = it.filter(Char::isDigit).take(4) }, Modifier.weight(1f), label = { Text(stringResource(R.string.vd_mode_h)) }, singleLine = true, keyboardOptions = kb)
        Text("@")
        OutlinedTextField(hz, { hz = it.filter(Char::isDigit).take(3) }, Modifier.weight(0.8f), label = { Text(stringResource(R.string.vd_mode_hz)) }, singleLine = true, keyboardOptions = kb)
        Button(onClick = { custom?.let { scr.setAgentMode(it) } }, enabled = canApply && custom != null) { Text(stringResource(R.string.vd_mode_apply)) }
    }
    if (!scr.vdAgent) Text(stringResource(R.string.vd_mode_need_agent), style = MaterialTheme.typography.bodySmall)
    else if ((w.isNotEmpty() || h.isNotEmpty() || hz.isNotEmpty()) && custom == null) Text(stringResource(R.string.vd_mode_range), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    scr.vdModeError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
}

/** PC screens: physical ones as main / secondary 1, 2...; agent screens by profile -> project, named after their session. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScreensScreen(vm: ChatViewModel) {
    var open by remember { mutableStateOf<Set<String>>(emptySet()) }
    fun toggle(sc: PcScreen) { open = if (sc.name in open) open - sc.name else open + sc.name }
    // Switching host resets the screen list and reloads it from the newly active host.
    val hid = vm.c.activeHostId()
    LaunchedEffect(hid) { vm.c.scr.resetForHost(); vm.c.scr.vdisplay("status", hostId = hid); vm.c.scr.loadScreens(hid) }
    Column(Modifier.fillMaxSize()) {
        HermesTopBar(vm, title = { Text(stringResource(R.string.pc), maxLines = 1, style = MaterialTheme.typography.titleMedium) },
            nav = { IconButton(onClick = { vm.c.leavePage() }, modifier = Modifier.size(40.dp)) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
            onRefresh = { vm.c.scr.loadScreens(hid) }, refreshEnabled = !vm.c.scr.screensBusy)
        ChatTabs(vm, onList = true)
        PcHostSwitcher(vm)
        HostNameLine(vm)
        vm.uiFeatures.forEach { it.Slot(vm, "pc.top") }
        if (vm.c.scr.screensBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
        val pc = vm.c.scr.pcScreens.filter { it.kind != "agent" }
        val agents = vm.c.scr.pcScreens.filter { it.kind == "agent" }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            item { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when (vm.c.scr.vdMode) {
                    null -> Text(stringResource(R.string.vd_unavailable), style = MaterialTheme.typography.bodySmall)
                    "none" -> Text(stringResource(R.string.vd_no_driver), style = MaterialTheme.typography.bodySmall)
                    else -> {}
                }
                if (vm.c.scr.vdBusy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                HorizontalDivider()
            } }
            if (vm.uiFeatures.any { it.hasPage("files") }) item { ListItem(leadingContent = { Icon(Icons.Default.Folder, null) }, headlineContent = { Text(stringResource(R.string.pf_title)) },
                supportingContent = { Text(stringResource(R.string.pf_hint)) }, modifier = Modifier.clickable { vm.c.openPage("files") }) }
            item { Text(stringResource(R.string.screens_pc), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary) }
            if (vm.c.scr.vdMode != null) item {
                // Two global switches, both for ALL physical screens (no per-screen target).
                // Virtual screen off: windows move to a virtual screen, physical screens go dark (screen-off/screen-on, no display arg).
                // Power only: monitors' power is cut, any PC input wakes them (dim/undim). Dim is not offered while screen-off is on.
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    PcCard(stringResource(R.string.vd_virt_off), stringResource(R.string.vd_virt_off_hint)) {
                        Switch(checked = vm.c.scr.vdScreenOff,
                            onCheckedChange = { vm.c.scr.vdisplay(if (it) "screen-off" else "screen-on") },
                            enabled = !vm.c.scr.vdBusy && vm.c.scr.vdScreenOffAvailable)
                    }
                    PcCard(stringResource(R.string.vd_dim), stringResource(R.string.vd_dim_hint) + "\n\n" +
                        stringResource(if (vm.c.scr.vdScreenOff) R.string.vd_dim_locked else R.string.vd_dim_free)) {
                        Switch(checked = vm.c.scr.vdDimmed && !vm.c.scr.vdScreenOff,
                            onCheckedChange = { vm.c.scr.vdisplay(if (it) "dim" else "undim") },
                            enabled = !vm.c.scr.vdBusy && !vm.c.scr.vdScreenOff)
                    }
                    if (!vm.c.scr.vdScreenOffAvailable) Text(stringResource(R.string.vd_screen_off_need_driver), style = MaterialTheme.typography.bodySmall)
                    AgentModeCard(vm)
                }
            }
            items(pc, key = { "pc:" + it.name }) { sc -> Column { ScreenRow(screenLabel(sc), sc, sc.on, screenActions(vm, sc)) { toggle(sc) }
                if (sc.name in open) ScreenInline(vm, sc) { open = open - sc.name } } }
            item { Spacer(Modifier.height(8.dp)); Text(stringResource(R.string.screens_agent), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary) }
            if (agents.isEmpty()) item { Text(stringResource(R.string.screens_no_agent), style = MaterialTheme.typography.bodySmall) }
            agents.groupBy { it.profile ?: "default" }.toSortedMap().forEach { (prof, byProf) ->
                item { Text("👤 $prof", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 6.dp)) }
                byProf.groupBy { it.project ?: it.cwd?.trimEnd('\\', '/')?.substringAfterLast('\\')?.substringAfterLast('/') ?: "—" }
                    .toSortedMap().forEach { (proj, l) ->
                        item { Text("📁 $proj", style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(start = 12.dp)) }
                        items(l, key = { "ag:" + it.name + (it.session ?: "") }) { sc -> Column(Modifier.padding(start = 12.dp)) { ScreenRow(screenLabel(sc), sc, true, screenActions(vm, sc)) { toggle(sc) }
                            if (sc.name in open) ScreenInline(vm, sc) { open = open - sc.name } } }
                    }
            }
        }
    }
}

@Composable
fun screenActions(vm: ChatViewModel, sc: PcScreen): List<Pair<String, () -> Unit>> = when {
    sc.kind == "physical" && sc.on -> listOf(stringResource(R.string.vd_screen_off_this) to { vm.c.scr.vdisplay("screen-off", sc.name) })
    sc.kind == "physical" -> listOf(stringResource(R.string.vd_screen_on_this) to { vm.c.scr.vdisplay("screen-on", sc.name) })
    sc.kind == "agent" && sc.session != null -> listOf(stringResource(R.string.vd_close) to { vm.c.scr.closeAgentScreen(sc.session!!) })
    else -> emptyList()
}

/** Physical = primary, screen-off stand-in = secondary, agent = tertiary. */
@Composable
fun screenColor(sc: PcScreen) = when (sc.kind) {
    "agent" -> MaterialTheme.colorScheme.tertiary
    "screen-off" -> MaterialTheme.colorScheme.secondary
    else -> MaterialTheme.colorScheme.primary
}

@Composable
fun ScreenRow(label: String, sc: PcScreen, enabled: Boolean, actions: List<Pair<String, () -> Unit>> = emptyList(), onClick: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth().combinedClickable(enabled = enabled || actions.isNotEmpty(), onLongClick = { if (actions.isNotEmpty()) menu = true }) { if (enabled) onClick() }) {
        Row(Modifier.padding(start = 12.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(4.dp).height(36.dp).background(screenColor(sc)))
            Spacer(Modifier.width(8.dp))
            Icon(Icons.Default.Monitor, null, tint = screenColor(sc))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (sc.on) "${sc.w}×${sc.h} @${sc.hz}Hz" else stringResource(R.string.screen_is_off),
                    style = MaterialTheme.typography.bodySmall)
            }
            if (actions.isNotEmpty()) Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, null) }
                DropdownMenu(menu, { menu = false }) {
                    actions.forEach { (t, f) -> DropdownMenuItem(text = { Text(t) }, onClick = { menu = false; f() }) } }
            } else Spacer(Modifier.width(12.dp))
        }
    }
}

/** Expands under the row: screenshot (tap to zoom), refresh, then the row's menu actions as buttons. */
@Composable
fun ScreenInline(vm: ChatViewModel, sc: PcScreen, close: () -> Unit) {
    var bmp by remember(sc.name) { mutableStateOf<ImageBitmap?>(null) }
    var err by remember(sc.name) { mutableStateOf<String?>(null) }
    var busy by remember(sc.name) { mutableStateOf(false) }
    var n by remember(sc.name) { mutableStateOf(0) }
    LaunchedEffect(sc.name, n) {
        busy = true; err = null
        try { bmp = vm.screenShot(sc.name).asImageBitmap() } catch (e: Exception) { err = e.message }
        busy = false
    }
    val label = screenLabel(sc)
    Column(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 8.dp)) {
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        err?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        var zoom by remember { mutableStateOf(false) }
        bmp?.let { Image(it, label, Modifier.fillMaxWidth().clickable { zoom = true }, contentScale = ContentScale.FillWidth)
            if (zoom) ZoomImage(it, label, busy, { n++ }) { zoom = false } }
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = { n++ }, enabled = !busy) { Icon(Icons.Default.Refresh, null); Spacer(Modifier.width(4.dp)); Text(stringResource(R.string.screen_refresh)) }
            screenActions(vm, sc).forEach { (t, f) -> OutlinedButton(onClick = { f(); close() }, enabled = !vm.c.scr.vdBusy) { Text(t) } }
        }
        Text("${sc.name.removePrefix("\\\\.\\")} · ${sc.w}×${sc.h} @${sc.hz}Hz", style = MaterialTheme.typography.bodySmall)
        sc.cwd?.let { Text("📁 $it", style = MaterialTheme.typography.bodySmall) }
        sc.session?.let { Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
    }
}

/** JPEG of one PC screen, decoded. */
suspend fun ChatViewModel.screenShot(name: String): android.graphics.Bitmap = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
    val b = c.scr.screenShotBytes(name)
    android.graphics.BitmapFactory.decodeByteArray(b, 0, b.size) ?: throw ApiException("bad image")
}
