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
import androidx.compose.ui.platform.LocalConfiguration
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
fun App(vm: ChatViewModel, recreate: () -> Unit) {
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.c.conn.reconnect(); vm.c.checkUpdates(manual = false) }
    BackHandler(vm.c.screen != Screen.Sessions && vm.c.store.paired) {
        if (vm.c.screen == Screen.Settings || vm.c.screen == Screen.Feature || vm.c.screen == Screen.Assets) vm.c.leavePage()
        else vm.c.openPage("sessions") }
    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
        HotfixBanner(vm)
        Banner(vm)
        BoxWithConstraints(Modifier.weight(1f)) {
            val landscape = LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
            SideEffect { vm.panes.fit = if (!landscape) 1 else (maxWidth / 240.dp).toInt().coerceIn(1, 3) }  // min 240dp per pane
            LaunchedEffect(vm.panes.count, vm.panes.parked.toList(), vm.c.cur, vm.c.activePage, vm.c.tabs.size) { vm.panes.sync() }
            if (vm.panes.split) Column(Modifier.fillMaxSize()) {
                ChatTabs(vm, global = true)
                Box(Modifier.weight(1f)) { SplitPanes(vm) { tab -> PaneContent(vm, tab, recreate) } }
            }
            else PaneContent(vm, vm.c.activePage ?: vm.c.cur, recreate)
        }
    }
    UpdateDialog(vm)
    vm.uiFeatures.forEach { it.Overlay(vm) }
    vm.c.proj.modelConfirm?.let { (msg, _, _) ->
        AlertDialog(onDismissRequest = { vm.c.proj.confirmModel(false) }, title = { Text(stringResource(R.string.confirm_model_title)) },
            text = { Text(msg) },
            confirmButton = { TextButton({ vm.c.proj.confirmModel(true) }) { Text(stringResource(R.string.switch_anyway)) } },
            dismissButton = { TextButton({ vm.c.proj.confirmModel(false) }) { Text(stringResource(android.R.string.cancel)) } })
    }
    vm.c.proj.compressAsk?.let { c ->
        AlertDialog(onDismissRequest = { vm.c.proj.answerCompress(false) }, title = { Text(stringResource(R.string.compress_ask_title)) },
            text = { Text(stringResource(R.string.compress_ask_msg, c.ctxUsed, c.ctxMax)) },
            confirmButton = { TextButton({ vm.c.proj.answerCompress(true) }) { Text(stringResource(R.string.compress_now)) } },
            dismissButton = { TextButton({ vm.c.proj.answerCompress(false) }) { Text(stringResource(android.R.string.cancel)) } })
    }
    // Approval / clarify of every chat on screen (one per pane in split view), each answered with its own chat.
    vm.panes.shownChats().forEach { chat -> key(chat) { ChatDialogs(vm, chat) } }
}

/** One pane's tab: a page (sessions / settings / assets / feature page) or a chat. */
@Composable
private fun PaneContent(vm: ChatViewModel, tab: Chat?, recreate: () -> Unit) {
    when (tab?.page) {
        null -> ChatScreen(vm, tab ?: vm.c.cur,
            onOpenContextSettings = { vm.c.openSettingsSection("chat") },
            onOpenModelSettings = { vm.c.openSettingsSection("model") })
        "sessions" -> SessionsScreen(vm)
        "settings" -> SettingsScreen(vm, recreate)
        "assets" -> AssetsScreen(vm)
        else -> { val k = tab?.page.orEmpty(); vm.uiFeatures.firstOrNull { it.hasPage(k) }?.Page(vm, k) }
    }
}

@Composable
private fun ChatDialogs(vm: ChatViewModel, chat: Chat) {
    val who = if (vm.panes.split) " · " + (chat.title ?: "") else ""
    chat.approval?.let { a ->
        AlertDialog(onDismissRequest = {}, title = { Text(stringResource(R.string.approve_q) + who) },
            text = { Column { if (a.description.isNotBlank()) Text(a.description); Spacer(Modifier.height(8.dp))
                Text(a.command, fontFamily = FontFamily.Monospace) } },
            confirmButton = { Row { a.choices.filter { it != "deny" }.forEach { c ->
                TextButton(onClick = { vm.c.msg.answerApproval(c, chat) }) { Text(when (c) {
                    "once" -> stringResource(R.string.approve_once); "session" -> stringResource(R.string.approve_session)
                    "always" -> stringResource(R.string.approve_always); else -> c }) } } } },
            dismissButton = { OutlinedButton(onClick = { vm.c.msg.answerApproval("deny", chat) }) { Text(stringResource(R.string.deny)) } })
    }
}
