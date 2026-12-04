package dev.oscar.hermes

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp

/** Pane index (0 = left) and the tab a pane shows; defaults mean "single pane" so portrait code paths are unchanged. */
val LocalPane = compositionLocalOf { 0 }
val LocalPaneTab = compositionLocalOf<Chat?> { null }
/** The chat a pane renders; message widgets use it instead of [ChatController.cur]. */
val LocalChat = compositionLocalOf<Chat?> { null }
/** False for the unfocused pane, so its BackHandlers stay off. */
val LocalPaneFocused = compositionLocalOf { true }

/**
 * Landscape split view. The controller only knows one shown tab (activePage ?: cur): that is always the FOCUSED pane,
 * so every existing action (menu, back, tab taps, openPage, leavePage) acts on it unchanged. The other pane's tab is
 * [parked]; focusing a pane swaps the two.
 */
class Panes(private val c: ChatController, private val secure: SecureStore) {
    /** Settings > Appearance: wanted pane count 1..3 (key split_panes). */
    var setting by mutableIntStateOf(secure.splitPanes)
        private set
    fun applySetting(v: Int) { setting = v.coerceIn(1, 3); secure.splitPanes = setting }
    /** Settings > Appearance: tab bar mode (key global_tabs). */
    var globalTabs by mutableStateOf(secure.globalTabs)
        private set
    fun applyGlobalTabs(v: Boolean) { globalTabs = v; secure.globalTabs = v }
    /** Settings > Appearance: "Recent" group on the Sessions page (keys show_recent, recent_count). */
    var showRecent by mutableStateOf(secure.showRecent)
        private set
    fun applyShowRecent(v: Boolean) { showRecent = v; secure.showRecent = v }
    /** Settings > Appearance: force landscape in the full-size image viewer (key force_landscape_images). */
    var forceLandscapeImages: Boolean
        get() = ZoomPrefs.forceLandscape
        private set(v) { ZoomPrefs.forceLandscape = v }
    init { ZoomPrefs.forceLandscape = secure.forceLandscapeImages }
    fun applyForceLandscapeImages(v: Boolean) { forceLandscapeImages = v; secure.forceLandscapeImages = v }
    var recentCount by mutableIntStateOf(secure.recentCount)
        private set
    fun applyRecentCount(v: Int) { recentCount = v; secure.recentCount = v }
    /** Set by the UI from the window size: how many panes fit (1..3). */
    var fit by mutableIntStateOf(1)
    /** Effective pane count. */
    val count: Int get() = minOf(setting, fit)
    val split: Boolean get() = count > 1
    var focus by mutableIntStateOf(0)
        private set
    /** Tab of each unfocused pane, indexed by pane (the focused pane's slot is null). */
    val parked = mutableStateListOf<Chat?>(null, null, null)

    fun tabOf(pane: Int): Chat? = if (pane == focus) (c.activePage ?: c.cur) else parked.getOrNull(pane)

    /** The sessions page tab, created without changing what is shown. */
    private fun sessionsTab(): Chat {
        c.tabs.firstOrNull { it.page == "sessions" }?.let { return it }
        val prev = c.activePage
        c.openPage("sessions", refresh = false)
        return c.activePage!!.also { c.activePage = prev }
    }

    /** Keeps [parked] valid for the current [count] and [ChatController.visible] = chats of the non-focused panes. */
    fun sync() {
        if (!split) {
            for (k in parked.indices) if (parked[k] != null) parked[k] = null
            focus = 0; c.visible.clear(); return
        }
        if (focus >= count) focus = count - 1
        for (k in parked.indices) {
            val want = if (k == focus || k >= count) null
                else parked[k]?.takeIf { t -> c.tabs.any { it === t } } ?: sessionsTab()
            if (parked[k] !== want) parked[k] = want
        }
        val others = parked.filterNotNull().filter { it.page == null && it !== c.cur }.distinct()
        if (c.visible.size != others.size || others.indices.any { c.visible[it] !== others[it] }) {
            c.visible.clear(); c.visible.addAll(others); others.forEach { it.unread = false }
        }
    }

    /** Make [pane] the focused one: the controller switches to its tab, the old focused tab stays in its pane. [load] = false when the caller replaces the tab right after. */
    fun focusOn(pane: Int, load: Boolean = true) {
        if (!split || pane == focus || pane !in 0 until count) return
        val target = parked[pane] ?: return
        parked[focus] = c.activePage ?: c.cur
        parked[pane] = null
        focus = pane
        if (load) c.switchTo(target)
        sync()
    }

    /** Run a navigation that opens a chat (open session, new chat). Target pane: the focused pane if it shows the
     *  Sessions page, else the leftmost pane showing Sessions (focused first), else the focused pane. Panes may show
     *  the same chat. Tab-bar taps do not go through here. */
    fun inOther(block: () -> Unit) {
        if (split && tabOf(focus)?.page != "sessions") {
            val target = (0 until count).firstOrNull { it != focus && tabOf(it)?.page == "sessions" }
            if (target != null) focusOn(target, load = false)
        }
        block()
    }

    /** Chats whose approval / clarify dialogs may show: every pane's chat. */
    fun shownChats(): List<Chat> = if (split) (listOf(c.cur) + parked.filterNotNull().filter { it.page == null }).distinct() else listOf(c.cur)
}

/** Up to three equal panes side by side; [content] draws one pane's tab. Tapping a pane focuses it (thin accent bar on top). */
@Composable
fun SplitPanes(vm: ChatViewModel, content: @Composable (tab: Chat?) -> Unit) {
    val p = vm.panes
    Row(Modifier.fillMaxSize()) {
        for (i in 0 until p.count) {
            val focused = p.focus == i
            val tab = p.tabOf(i)
            Box(Modifier.weight(1f).fillMaxHeight()
                // Initial pass: focus first and never consume, so the tapped control then acts on the now-focused pane.
                .pointerInput(i) { awaitPointerEventScope { while (true) { awaitPointerEvent(PointerEventPass.Initial).let { e ->
                    if (e.changes.any { it.pressed && !it.previousPressed }) p.focusOn(i) } } } }) {
                CompositionLocalProvider(LocalPane provides i, LocalPaneTab provides tab, LocalPaneFocused provides focused,
                    LocalChat provides tab?.takeIf { it.page == null }) {
                    Box(Modifier.fillMaxSize()) { content(tab) }
                }
                Box(Modifier.fillMaxWidth().height(2.dp).background(if (focused) MaterialTheme.colorScheme.primary else Color.Transparent))
            }
            if (i < p.count - 1) Box(Modifier.fillMaxHeight().width(1.dp).background(MaterialTheme.colorScheme.outlineVariant))
        }
    }
}
