package com.nextfile.manager.ui

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.nextfile.manager.R
import com.nextfile.manager.data.AlbumListStore
import com.nextfile.manager.data.ConfigBackup
import com.nextfile.manager.data.FileIndexDb
import com.nextfile.manager.data.IndexService
import com.nextfile.manager.data.IndexState
import com.nextfile.manager.data.Preferences
import com.nextfile.manager.data.TextHit
import com.nextfile.manager.data.TextIndexDb
import com.nextfile.manager.data.TextIndexer
import com.nextfile.manager.data.TextSearchMode
import com.nextfile.manager.net.AlbumIdentity
import com.nextfile.manager.net.LanDevice
import com.nextfile.manager.net.LanScanner
import com.nextfile.manager.net.NetClient
import com.nextfile.manager.net.NetEntry
import com.nextfile.manager.net.NetFavorite
import com.nextfile.manager.net.NetShare
import com.nextfile.manager.net.NetStream
import com.nextfile.manager.net.ShareType
import com.nextfile.manager.player.PlayerActivity
import com.nextfile.manager.util.CrashLog
import com.nextfile.manager.util.FileCategory
import com.nextfile.manager.util.FileItem
import com.nextfile.manager.util.FileType
import com.nextfile.manager.util.FileUtils
import com.nextfile.manager.util.Formats
import com.nextfile.manager.util.MimeUtils
import com.nextfile.manager.util.RecycleBin
import com.nextfile.manager.util.SortBy
import com.nextfile.manager.util.StorageUtils
import com.nextfile.manager.util.TextExtract
import com.nextfile.manager.util.ThemeMode
import com.nextfile.manager.util.TransferNotifier
import com.nextfile.manager.util.ViewMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

enum class PaneKey { LEFT, RIGHT }

data class PaneState(
    val path: String = "",
    val items: List<FileItem> = emptyList(),
    val selected: Set<String> = emptySet(),
    val loading: Boolean = true,
    /**
     * The folder exists but [java.io.File.listFiles] returned null — no read
     * permission, or a handle that the sandbox refuses. Without this flag an
     * unreadable folder is indistinguishable from a genuinely empty one, which
     * is why a scoped-storage device looked like it simply had no files.
     */
    val unreadable: Boolean = false,
)

data class Clipboard(
    val paths: List<String>,
    val isCut: Boolean,
    val overwrite: Boolean = false,
    /** true when the sources live on a remote share (paths are server-relative). */
    val net: Boolean = false,
    /** Source share when [net] is true. */
    val share: NetShare? = null,
)

data class TransferState(
    val title: String,
    val current: String,
    val done: Long,
    val total: Long,
)

/** Active remote (network storage) browsing session. */
data class NetSession(val share: NetShare, val path: String)

/** An app that can open the current file (self-drawn "open as" chooser). */
data class OpenWithApp(
    val label: String,
    val packageName: String,
    val activityName: String,
    val icon: Drawable?,
)

/** Single source of truth for both panes, settings and long-running transfers. */
class MainViewModel(app: Application) : AndroidViewModel(app) {

    // ---- Panes ----
    var left by mutableStateOf(PaneState())
        private set
    var right by mutableStateOf(PaneState())
        private set
    var dualPane by mutableStateOf(Preferences.dualPane(app))
        private set
    var dualPaneAllowed by mutableStateOf(Preferences.dualPaneAllowed(app))
        private set
    var activePane by mutableStateOf(PaneKey.LEFT)
        private set

    /**
     * Declared before init{}: the polling coroutine started there writes this
     * state immediately, and Kotlin initialises properties in declaration
     * order. The `:index` worker publishes [IndexState] to a file because its
     * own TextIndexer singleton is a different object in a different process.
     */
    private var indexState by mutableStateOf(IndexState.State())

    /** Guards local pane loads against stale coroutines overwriting newer
     *  navigations (same race as net/category: fast folder switches must not
     *  show the previous folder's listing). Declared before init{}: the
     *  constructor calls refresh() which reads this map — a field declared
     *  later would still be null there (Kotlin initializes in declaration
     *  order) and crash with NPE on startup. */
    private val paneLoadSeq = mutableMapOf(PaneKey.LEFT to 0, PaneKey.RIGHT to 0)

    // ---- Settings state (reactive, persisted) ----
    private val _showHidden = mutableStateOf(Preferences.showHidden(app))
    var showHidden: Boolean
        get() = _showHidden.value
        set(value) {
            _showHidden.value = value
            Preferences.setShowHidden(getApplication(), value)
            refreshBoth()
        }

    var sortBy by mutableStateOf(SortBy.fromKey(Preferences.sortBy(app)))
        private set

    private val _sortAsc = mutableStateOf(Preferences.sortAsc(app))
    var sortAsc: Boolean
        get() = _sortAsc.value
        set(value) {
            if (_sortAsc.value == value) return
            _sortAsc.value = value
            Preferences.setSortAsc(getApplication(), value)
            refreshBoth()
            // Remote listings share this preference, so flipping the direction
            // has to re-sort them too — otherwise the toggle did nothing until
            // the folder was reopened, which read as "the sort is broken".
            netSession?.let { refreshNet(it.share, it.path) }
        }

    private val _viewMode = mutableStateOf(ViewMode.fromKey(Preferences.viewMode(app)))
    var viewMode: ViewMode
        get() = _viewMode.value
        set(value) {
            _viewMode.value = value
            Preferences.setViewMode(getApplication(), value.key)
        }

    private val _themeColor = mutableStateOf(Preferences.themeColor(app))
    var themeColor: String
        get() = _themeColor.value
        set(value) {
            _themeColor.value = value
            Preferences.setThemeColor(getApplication(), value)
        }

    private val _themeMode = mutableStateOf(ThemeMode.fromKey(Preferences.themeMode(app)))
    var themeMode: ThemeMode
        get() = _themeMode.value
        set(value) {
            _themeMode.value = value
            Preferences.setThemeMode(getApplication(), value.key)
        }
    var favorites by mutableStateOf(Preferences.favorites(app))
        private set
    var favoriteTags by mutableStateOf(Preferences.favoriteTags(app))
        private set

    // ---- Network storage ----
    var netShares by mutableStateOf(Preferences.netShares(app))
        private set
    var netSession by mutableStateOf<NetSession?>(null)
        private set
    var netEntries by mutableStateOf(listOf<NetEntry>())
        private set
    var netLoading by mutableStateOf(false)
        private set
    var netError by mutableStateOf<String?>(null)
        private set
    var netScanning by mutableStateOf(false)
        private set
    var netDevices by mutableStateOf(listOf<LanDevice>())
        private set
    var netAddOpen by mutableStateOf(false)
    var netEditing by mutableStateOf<NetShare?>(null)
    var netDeleteTarget by mutableStateOf<NetShare?>(null)

    // ---- Network favorites (share snapshot + remote path) ----
    var netFavorites by mutableStateOf(Preferences.netFavorites(app))
        private set
    /** Network favorite whose target turned out unreachable; drives the expired dialog. */
    var netFavExpired by mutableStateOf<NetFavorite?>(null)
        private set

    // ---- Remote folder selection / actions ----
    var netSelected by mutableStateOf(setOf<String>())
        private set
    var netMenuTarget by mutableStateOf<NetEntry?>(null)
    /** File the user tapped that needs a "download?" confirmation. */
    var netDownloadAsk by mutableStateOf<NetEntry?>(null)
        private set
    var netRenameTarget by mutableStateOf<NetEntry?>(null)
        private set
    /** Remote paths awaiting a delete confirmation. */
    var netDeleteAsk by mutableStateOf<List<String>>(emptyList())
        private set

    // ---- File categories ----
    /**
     * Row cap for one category listing.
     *
     * It was 600, which is fewer photos than a normal phone takes in a month and
     * silently truncated every other category too. 2000 keeps the list bounded
     * without the tail simply disappearing; when even that is not enough the
     * screen says so (see [categoryTruncated]).
     */
    private val CATEGORY_LIMIT = 2000

    /**
     * Row cap for one folder inside a category (album contents).
     *
     * Deliberately far above [CATEGORY_LIMIT]: this bounds a single folder, not
     * the whole device, and a camera roll with a few thousand pictures is
     * ordinary. The grid is lazy, so the cost is the list itself, not views.
     */
    private val FOLDER_FILE_LIMIT = 3000
    var currentCategory by mutableStateOf<FileCategory?>(null)
        private set
    var categoryResults by mutableStateOf(listOf<FileItem>())
        private set
    var categoryLoading by mutableStateOf(false)
        private set
    /** Per-folder totals from SQL, so the folder grid is not a slice of a cap. */
    var categoryFolderAgg by mutableStateOf<List<FileIndexDb.FolderAgg>>(emptyList())
        private set
    /** True when [categoryResults] hit [CATEGORY_LIMIT] and the tail is missing. */
    var categoryTruncated by mutableStateOf(false)
        private set

    // ---- Clipboard & transfers ----
    var clipboard by mutableStateOf<Clipboard?>(null)
        private set
    var transfer by mutableStateOf<TransferState?>(null)
        private set

    // ---- Dialog requests ----
    /**
     * Which pane opened 新建文件夹; null = dialog closed.
     *
     * It used to be a bare boolean and the dialog created the folder in
     * `activePane`, so tapping ⋮ in the lower pane while the upper pane was
     * active created the folder one pane up — invisible from where the user was
     * looking.
     */
    var newFolderKey by mutableStateOf<PaneKey?>(null)
    var renameTarget by mutableStateOf<FileItem?>(null)
    var deleteOpen by mutableStateOf(false)
    var deleteTarget by mutableStateOf<FileItem?>(null)
    var propertiesTarget by mutableStateOf<FileItem?>(null)

    private val cancelTransfer = AtomicBoolean(false)

    private val _rememberLastPath = mutableStateOf(Preferences.rememberLastPath(app))
    var rememberLastPath: Boolean
        get() = _rememberLastPath.value
        set(value) {
            _rememberLastPath.value = value
            Preferences.setRememberLastPath(getApplication(), value)
        }

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val messages: SharedFlow<String> = _messages

    init {
        val app = getApplication<Application>()
        // The build runs in :index, a different process: TextIndexer's
        // in-memory state is a private copy there. Poll the tiny state file
        // the worker publishes, and refresh the counters when a pass ends.
        viewModelScope.launch {
            var was = false
            while (true) {
                // 1.39.19: boot-validated read. A pre-reboot "running" record
                // is normalised to idle here, so the UI and the auto-update
                // gate cannot stay frozen on a worker that no longer exists.
                val s = IndexState.readLive(app)
                // Only publish a new Compose state when something changed:
                // otherwise an idle app would recompose every 700 ms forever.
                if (s != indexState) indexState = s
                if (was && !s.running) {
                    ftIndexedAt = Preferences.fullTextIndexTime(app)
                    // Close the loop on the durable auto-build clock: a pass
                    // that reduced no PENDING row starts a backoff, so visiting
                    // the search page can never spawn build after build.
                    val (left, terminal) = kotlinx.coroutines.withContext(
                        kotlinx.coroutines.Dispatchers.IO
                    ) {
                        TextIndexDb.stateCounts(app)
                    }
                    Preferences.noteAutoIndexResult(app, left, terminal)
                    refreshFullTextStatus()
                }
                was = s.running
                kotlinx.coroutines.delay(700)
            }
        }
        val root = defaultRoot()
        // Open the last used folder for each pane when the option is enabled.
        fun restoredPath(side: String, fallback: String): String {
            if (!Preferences.rememberLastPath(app)) return fallback
            val last = Preferences.lastPath(app, side)
            // isBrowsable, not isDirectory: an older build could store "/" or
            // /storage/emulated as the last folder, and those are directories
            // that never list anything, so the app reopened straight onto the
            // "can't read storage" screen every time.
            return if (last != null && isBrowsable(last)) last else fallback
        }
        left = left.copy(path = restoredPath("left", root))
        right = right.copy(path = restoredPath("right", alternateRoot(root)))
        refresh(PaneKey.LEFT)
        refresh(PaneKey.RIGHT)
        // Recycle-bin items older than 90 days are auto-purged on launch.
        if (RecycleBin.enabled(app)) {
            viewModelScope.launch(Dispatchers.IO) { RecycleBin.purgeExpired() }
        }
    }

    private fun defaultRoot(): String {
        val roots = StorageUtils.getRoots()
        // Prefer the primary emulated storage. On some Huawei multi-SD models
        // the first enumerated root is the (empty) external SD card, which made
        // the default local folder appear empty.
        val primary = roots.firstOrNull {
            it.absolutePath == "/storage/emulated/0" ||
                it.absolutePath == Environment.getExternalStorageDirectory().absolutePath
        }
        val chosen = primary ?: roots.firstOrNull()
        return chosen?.absolutePath
            ?: Environment.getExternalStorageDirectory().absolutePath
    }

    private fun alternateRoot(root: String): String {
        val roots = StorageUtils.getRoots()
        return roots.firstOrNull { it.absolutePath != root }?.absolutePath ?: root
    }

    fun stateOf(key: PaneKey): PaneState = if (key == PaneKey.LEFT) left else right

    fun otherPane(key: PaneKey): PaneKey = if (key == PaneKey.LEFT) PaneKey.RIGHT else PaneKey.LEFT

    /**
     * True while a selection exists in either pane.
     *
     * A selection belongs to exactly one pane at a time (see [claimSelection]),
     * so this is normally the same as "the active pane is non-empty". The
     * either-pane form is deliberate: it is also the tap interceptor. The tap
     * that moves the selection to the other pane starts with the active pane
     * empty, so a plain "active pane non-empty" test would open the file
     * instead of selecting it.
     */
    fun isSelecting(): Boolean =
        left.selected.isNotEmpty() || right.selected.isNotEmpty()

    /** Selected rows in the active pane — the only pane the bar acts on. */
    fun selectionCount(): Int = stateOf(activePane).selected.size

    /**
     * Selected paths of the active pane.
     *
     * Dual-pane on a phone is two stacked panes: a selection left behind in the
     * other pane can be off screen while the bar still offers 删除, so only one
     * pane is ever allowed to hold a selection. Cross-pane work goes through
     * 复制到另一栏 / 移动到另一栏 instead.
     */
    fun selectedPaths(): List<String> = stateOf(activePane).selected.toList()

    /** The selected rows as [FileItem]s, resolved against the active pane. */
    fun selectedItems(): List<FileItem> {
        val pane = stateOf(activePane)
        return pane.items.filter { it.path in pane.selected }
    }

    /**
     * Makes [key] the pane that owns the selection, dropping the other one's.
     *
     * Without this, tapping a row in the lower pane while the upper pane had
     * rows selected added to that same set — one bar then deleted files that
     * were scrolled out of sight. Taking ownership makes the switch explicit
     * and visible: the bar count changes as soon as the tap lands.
     */
    private fun claimSelection(key: PaneKey) {
        setActive(key)
        clearSelection(otherPane(key))
    }

    private fun update(key: PaneKey, transform: (PaneState) -> PaneState) {
        if (key == PaneKey.LEFT) left = transform(left) else right = transform(right)
    }

    private fun refreshBoth() {
        refresh(PaneKey.LEFT)
        if (dualPane) refresh(PaneKey.RIGHT)
    }

    fun setActive(key: PaneKey) {
        activePane = key
    }

    // Pane used when collapsing to single-pane mode (user preference).
    var singlePaneSide by mutableStateOf(Preferences.singlePaneSide(getApplication()))
        private set

    fun updateSinglePaneSide(side: String) {
        singlePaneSide = side
        Preferences.setSinglePaneSide(getApplication(), side)
        // In single-pane mode the preference takes effect immediately.
        if (!dualPane) activePane = if (side == "right") PaneKey.RIGHT else PaneKey.LEFT
    }

    // Pane used when a folder is opened from favorites / search in dual mode.
    var openDirSide by mutableStateOf(Preferences.openDirSide(getApplication()))
        private set

    fun updateOpenDirSide(side: String) {
        openDirSide = side
        Preferences.setOpenDirSide(getApplication(), side)
    }

    /** Open a folder coming from another tab (favorites/search/categories).
     *  In dual mode the configured pane is used; in single mode the visible pane. */
    fun openDirFromTab(path: String) {
        val key = if (dualPane) {
            if (openDirSide == "right") PaneKey.RIGHT else PaneKey.LEFT
        } else activePane
        navigate(key, path)
    }

    fun toggleDualPane() {
        if (!dualPaneAllowed) return
        dualPane = !dualPane
        Preferences.setDualPane(getApplication(), dualPane)
        if (dualPane) refresh(PaneKey.RIGHT)
        else {
            setActive(if (singlePaneSide == "right") PaneKey.RIGHT else PaneKey.LEFT)
            dropHiddenSelection()
        }
    }

    /**
     * A single pane cannot show the other pane's selection, but the selection
     * itself is one set shared by both panes — leaving rows selected in the
     * hidden pane would make delete/cut silently touch files the user cannot
     * see. Collapsing therefore clears the hidden side.
     */
    private fun dropHiddenSelection() {
        if (!dualPane) clearSelection(otherPane(activePane))
    }

    /** Settings switch: off locks single-pane, on re-enables the dual-pane layout. */
    fun toggleDualPaneAllowed() {
        dualPaneAllowed = !dualPaneAllowed
        Preferences.setDualPaneAllowed(getApplication(), dualPaneAllowed)
        dualPane = dualPaneAllowed
        Preferences.setDualPane(getApplication(), dualPane)
        if (dualPane) refresh(PaneKey.RIGHT)
        else {
            setActive(if (singlePaneSide == "right") PaneKey.RIGHT else PaneKey.LEFT)
            dropHiddenSelection()
        }
    }

    /**
     * Builds the send-screen intent for a batch.
     *
     * The caller launches it for result and reports back through
     * [finishBatchAction] only when the transfer completed. Launching it from
     * here cleared the selection immediately, so backing out of the send
     * screen — or failing to reach a device — lost the rows the user picked.
     * No FLAG_ACTIVITY_NEW_TASK on purpose: an intent started for result must
     * stay in the caller's task, otherwise Android answers RESULT_CANCELED at
     * once and the selection would be dropped on every launch.
     */
    fun localSendIntent(paths: Collection<String>): Intent? {
        if (paths.isEmpty()) return null
        return try {
            com.nextfile.manager.localsend.LocalSendSendActivity.intentForResult(
                getApplication(), paths.toTypedArray(),
            )
        } catch (e: Exception) {
            emitMsg(R.string.msg_no_app)
            null
        }
    }

    /**
     * Drops every selection a batch action was started from.
     *
     * Called when the action really completed — a written archive, a picked
     * share target, a finished transfer — and never when the user backed out,
     * so an abandoned action keeps its rows ticked.
     */
    fun finishBatchAction() {
        clearAllSelections()
        categorySelected = emptySet()
        clearSearchSelection()
        clearFtSelection()
    }

    fun navigate(key: PaneKey, path: String) {
        // claimSelection, not setActive: walking into a folder in the other
        // pane has to release the first pane's selection too. Otherwise the bar
        // stayed on screen with "0 selected" (count reads the active pane, the
        // bar reads both) and every action on it silently did nothing.
        claimSelection(key)
        update(key) { it.copy(path = path, selected = emptySet(), loading = true) }
        // Remember the last opened folder for this pane (local paths only).
        if (rememberLastPath && isBrowsable(path)) {
            Preferences.saveLastPath(
                getApplication(), if (key == PaneKey.LEFT) "left" else "right", path
            )
        }
        refresh(key)
    }

    /** Refreshes the pane without toggling the loading spinner (silent auto-refresh). */
    fun refreshSilent(key: PaneKey) {
        val seq = (paneLoadSeq[key] ?: 0) + 1
        paneLoadSeq[key] = seq
        val path = stateOf(key).path
        val sBy = sortBy
        val sAsc = sortAsc
        val hidden = showHidden
        viewModelScope.launch {
            var unreadable = false
            val items = withContext(Dispatchers.IO) {
                val dir = File(path)
                if (dir.isDirectory) {
                    val listing = dir.listFiles()
                    unreadable = listing == null
                    FileUtils.sort(
                        listing?.map { FileItem.from(it) } ?: emptyList(),
                        sBy, sAsc, hidden,
                    )
                } else {
                    emptyList()
                }
            }
            // Drop stale results: a newer navigation/refresh superseded this one.
            if (seq != paneLoadSeq[key]) return@launch
            update(key) {
                // Prune paths that are no longer listed: a selection pointing at
                // vanished rows kept the bar counting files the user cannot see
                // (and compress/share resolved fewer items than the count said).
                val alive = items.mapTo(HashSet()) { i -> i.path }
                val kept = if (it.selected.isEmpty()) it.selected
                else it.selected.filterTo(HashSet()) { p -> p in alive }
                it.copy(items = items, loading = false, unreadable = unreadable, selected = kept)
            }
        }
    }

    /** Lightweight check: returns true when the on-disk listing differs from the pane items. */
    private fun listingChanged(key: PaneKey): Boolean {
        val st = stateOf(key)
        val dir = File(st.path)
        if (!dir.isDirectory) return false
        val onDisk = dir.listFiles() ?: return false
        // Apply the same hide rule as the listing. Comparing raw names against a
        // hide-filtered list made every folder containing a dot-file look
        // "changed" on every tick, so the whole list was rebuilt every 4 s.
        val visible: List<File> =
            if (showHidden) onDisk.toList() else onDisk.filter { !it.name.startsWith(".") }
        if (visible.size != st.items.size) return true
        val shown = st.items.associateBy { it.name }
        for (f in visible) {
            val item = shown[f.name] ?: return true
            // Same name does not mean same content: an editor save or another
            // app overwriting a file only changes size and mtime, and the row
            // kept showing the old values forever.
            if (item.size != f.length() || item.lastModified != f.lastModified()) return true
        }
        return false
    }

    // Guards against overlapping ticks when a big directory takes longer than
    // the auto-refresh interval to scan.
    private val autoRefreshBusy = java.util.concurrent.ConcurrentHashMap<PaneKey, Boolean>()

    /**
     * Called periodically (and on tab focus / app resume) to keep the folder
     * view in sync with changes made outside the app without a manual refresh.
     */
    fun autoRefresh(key: PaneKey) {
        // The scan touches the filesystem, so it must not run on the UI thread.
        if (autoRefreshBusy.putIfAbsent(key, true) != null) return
        viewModelScope.launch {
            try {
                val changed = withContext(Dispatchers.IO) { listingChanged(key) }
                if (changed) refreshSilent(key)
            } finally {
                autoRefreshBusy.remove(key)
            }
        }
    }

    fun autoRefreshBoth() {
        autoRefresh(PaneKey.LEFT)
        if (dualPane) autoRefresh(PaneKey.RIGHT)
    }

    /**
     * True for a local path the browser can actually open.
     *
     * `/`, `/storage` and `/storage/emulated` all exist as directories yet list
     * nothing at all — they are the system levels between the storage roots.
     * Storing one of them as "last folder" reopened the app on the "can't read
     * storage" screen, because restoring it looked like a valid directory.
     */
    fun isBrowsable(path: String): Boolean {
        val p = path.trimEnd('/')
        if (p.isEmpty()) return false
        if (p == "/") return false
        if (p == "/storage" || p == "/storage/emulated" || p == "/storage/self") return false
        return File(p).isDirectory
    }

    /**
     * Escape hatch for the "can't read this folder" screen.
     *
     * Once all-files access is granted, an unreadable folder is a property of
     * the *location* — another app's Android/data, or a system path above the
     * storage root — and there is nothing left to grant. Step up when that is
     * possible, otherwise return to the default root, so the pane can never be
     * parked on a path whose only offered action is to re-read it.
     */
    fun recoverBlocked(key: PaneKey) {
        if (canGoUp(key)) {
            goUp(key)
            return
        }
        val home = defaultRoot()
        if (stateOf(key).path.trimEnd('/') == home.trimEnd('/')) refresh(key) else navigate(key, home)
    }

    fun goUp(key: PaneKey) {
        // Same guard as the back key. Without it the up button in the
        // breadcrumb walked straight out of the storage root: one tap landed
        // on /storage/emulated, the next on /storage and the next on "/", and
        // none of the three can be listed — the pane then showed "can't read
        // storage" with nothing but a refresh button that re-read the same
        // unreadable path forever.
        if (!canGoUp(key)) return
        val cur = stateOf(key).path
        val parent = File(cur).parentFile ?: return
        if (parent.absolutePath == cur) return
        navigate(key, parent.absolutePath)
    }

    /**
     * True when "up" from [key] stays somewhere readable.
     *
     * The back key uses this to decide between "go up" and "leave the app".
     * Above a storage root there is nothing but `/storage/emulated` and `/`,
     * which the app cannot list, so that has to count as the top even though a
     * parent directory technically exists.
     */
    fun canGoUp(key: PaneKey = activePane): Boolean {
        val cur = stateOf(key).path.trimEnd('/')
        val parent = File(cur).parentFile?.absolutePath?.trimEnd('/') ?: return false
        if (parent == cur) return false
        // Compare the *parent* against the system levels one at a time. The
        // old test only rejected "/" and "/storage", so /storage/emulated/0
        // counted as "can go up" — the parent it leads to is
        // /storage/emulated, which no app can list. Any storage root, internal
        // or a card, has /storage as its parent, so covering the three system
        // levels covers every root.
        if (parent == "/" || parent == "/storage" || parent == "/storage/emulated") return false
        return true
    }

    /** Drops checked search hits the current type filter no longer shows. */
    fun pruneSearchSelection(visible: Set<String>) {
        if (searchSelected.isEmpty()) return
        val kept = searchSelected.filter { it in visible }.toSet()
        if (kept.size != searchSelected.size) searchSelected = kept
    }

    fun refresh(key: PaneKey) {
        val seq = (paneLoadSeq[key] ?: 0) + 1
        paneLoadSeq[key] = seq
        // Clear the previous folder's listing right away: navigating to a new
        // folder must never keep showing the old folder's files while loading.
        update(key) { it.copy(loading = true, items = emptyList()) }
        val path = stateOf(key).path
        val sBy = sortBy
        val sAsc = sortAsc
        val hidden = showHidden
        viewModelScope.launch {
            var unreadable = false
            val items = withContext(Dispatchers.IO) {
                val dir = File(path)
                if (dir.isDirectory) {
                    // null = the directory handle was refused (permission or
                    // sandbox); that is not the same as "this folder is empty".
                    val listing = dir.listFiles()
                    unreadable = listing == null
                    FileUtils.sort(
                        listing?.map { FileItem.from(it) } ?: emptyList(),
                        sBy, sAsc, hidden,
                    )
                } else {
                    emptyList()
                }
            }
            // Drop stale results: a newer navigation/refresh superseded this one.
            if (seq != paneLoadSeq[key]) return@launch
            update(key) {
                // Prune paths that are no longer listed: a selection pointing at
                // vanished rows kept the bar counting files the user cannot see
                // (and compress/share resolved fewer items than the count said).
                val alive = items.mapTo(HashSet()) { i -> i.path }
                val kept = if (it.selected.isEmpty()) it.selected
                else it.selected.filterTo(HashSet()) { p -> p in alive }
                it.copy(items = items, loading = false, unreadable = unreadable, selected = kept)
            }
        }
    }

    // ---- Settings setters ----

    fun setSort(by: SortBy) {
        sortBy = by
        Preferences.setSortBy(getApplication(), by.key)
        refreshBoth()
        // Remote listings share the local sort preference ("align with local").
        val s = netSession ?: return
        refreshNet(s.share, s.path)
    }

    // ---- Selection ----

    fun toggleSelect(key: PaneKey, path: String) {
        // Selection follows the pane you touch: the other pane's rows are
        // released first, so the bar never counts files that may be off screen.
        claimSelection(key)
        update(key) {
            val sel = it.selected.toMutableSet()
            if (!sel.add(path)) sel.remove(path)
            it.copy(selected = sel)
        }
    }

    fun clearSelection(key: PaneKey) = update(key) { it.copy(selected = emptySet()) }

    fun selectAll(key: PaneKey) {
        claimSelection(key)
        update(key) { it.copy(selected = it.items.map { i -> i.path }.toSet()) }
    }

    fun selectInverse(key: PaneKey) {
        claimSelection(key)
        update(key) {
            val all = it.items.map { i -> i.path }.toSet()
            it.copy(selected = all.filter { p -> p !in it.selected }.toSet())
        }
    }

    fun clearAllSelections() {
        clearSelection(PaneKey.LEFT)
        clearSelection(PaneKey.RIGHT)
    }

    // ---- Favorites ----

    fun toggleFavorite(path: String) {
        val app = getApplication<Application>()
        if (!Preferences.toggleFavorite(app, path)) {
            // Un-favoriting drops the side data too: a leftover tag would
            // silently re-file the file under it the next time it gets added,
            // and a leftover open count would put it straight back into 常用.
            Preferences.setFavoriteTag(app, path, null)
            favoriteTags = Preferences.favoriteTags(app)
            favoriteOpens = Preferences.forgetFavoriteOpen(app, path)
        }
        favorites = Preferences.favorites(app)
    }

    /** True when [paths] is non-empty and every entry already is a favorite. */
    fun allFavorite(paths: Collection<String>): Boolean =
        paths.isNotEmpty() && paths.all { it in favorites }

    /** Same test for the pane selection — drives the 加入/取消收藏 menu label. */
    fun selectionAllFavorite(): Boolean = allFavorite(selectedPaths())

    fun removeFavorite(path: String) {
        Preferences.removeFavorite(getApplication(), path)
        favorites = Preferences.favorites(getApplication())
        Preferences.setFavoriteTag(getApplication(), path, null)
        favoriteTags = Preferences.favoriteTags(getApplication())
        favoriteOpens = Preferences.forgetFavoriteOpen(getApplication(), path)
    }

    fun setFavoriteTag(path: String, tag: String?) {
        Preferences.setFavoriteTag(getApplication(), path, tag)
        favoriteTags = Preferences.favoriteTags(getApplication())
    }

    // ---- Frequent favorites (the fixed 常用 group) ----
    //
    // Purely derived: a favorite enters 常用 when it has been opened at least
    // FREQUENT_MIN_OPENS times. Nothing is moved or rewritten, so the item keeps
    // belonging to whatever tag group the user gave it — 常用 is an extra view,
    // not a second tag.

    var favoriteOpens by mutableStateOf(Preferences.favoriteOpens(app))
        private set

    /** Counts one open of a favorite (local path or network favorite key). */
    fun noteFavoriteOpen(key: String) {
        favoriteOpens = Preferences.noteFavoriteOpen(getApplication(), key)
    }

    /** Keys that currently belong to 常用, most-opened first. */
    val frequentFavoriteKeys: Set<String> by derivedStateOf {
        favoriteOpens.entries
            .filter { it.value >= FREQUENT_MIN_OPENS }
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .take(FREQUENT_LIMIT)
            .mapTo(HashSet()) { it.key }
    }

    // ---- Network favorites ----

    /** Favorites the current remote entry from the open network session. */
    fun toggleNetFavorite(entry: NetEntry) {
        val s = netSession ?: return
        val fav = NetFavorite(s.share, entry.path, entry.name, entry.isDir)
        Preferences.toggleNetFavorite(getApplication(), fav)
        netFavorites = Preferences.netFavorites(getApplication())
    }

    fun isNetFav(entry: NetEntry): Boolean {
        val s = netSession ?: return false
        // Compare the stable key (server endpoint + path), not the share's
        // random id: re-adding the same server used to make every favorite of
        // it look un-favorited, and tapping again stored a duplicate.
        val fav = NetFavorite(s.share, entry.path, entry.name, entry.isDir)
        return netFavorites.any { it.key == fav.key }
    }

    fun removeNetFavorite(fav: NetFavorite) {
        Preferences.removeNetFavorite(getApplication(), fav)
        netFavorites = Preferences.netFavorites(getApplication())
        favoriteOpens = Preferences.forgetFavoriteOpen(getApplication(), fav.key)
    }

    fun setNetFavoriteTag(fav: NetFavorite, tag: String?) {
        Preferences.setNetFavoriteTag(getApplication(), fav, tag)
        netFavorites = Preferences.netFavorites(getApplication())
    }

    var newNetFolderOpen by mutableStateOf(false)

    /** Creates a remote folder under the current net session path (same
     *  validation as the local createFolder). */
    fun createNetFolder(name: String) {
        val s = netSession ?: return
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed.contains('/') || trimmed == "." || trimmed == "..") {
            emitMsg(R.string.msg_name_invalid)
            return
        }
        val target = s.path.trimEnd('/') + "/" + trimmed
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                try {
                    NetClient.mkdir(s.share, target)
                } catch (e: Exception) {
                    false
                }
            }
            if (ok) refreshNet(s.share, s.path)
            emitMsg(if (ok) R.string.msg_created else R.string.msg_create_failed)
        }
    }

    /**
     * Opens a network favorite: probes reachability first (one round-trip,
     * files and folders both handled by isDir), then either jumps into the
     * folder, directly opens the file (by mime), or marks the favorite as
     * expired for the dialog.
     */
    fun openNetFavorite(fav: NetFavorite) {
        viewModelScope.launch {
            val isDir = withContext(Dispatchers.IO) { NetClient.isDir(fav.share, fav.remotePath) }
            when (isDir) {
                null -> netFavExpired = fav
                true -> {
                    // Folder: session starts at the target path and lists it.
                    netSession = NetSession(fav.share, fav.remotePath)
                    netSelected = emptySet()
                    netMenuTarget = null
                    netError = null
                    refreshNet(fav.share, fav.remotePath)
                }
                false -> {
                    // File: land on the parent directory, then open the file.
                    val parent = fav.remotePath.substringBeforeLast('/', "/")
                    netSession = NetSession(fav.share, parent)
                    netSelected = emptySet()
                    netMenuTarget = null
                    netError = null
                    refreshNet(fav.share, parent)
                    // The favorite is only a snapshot: it stores neither the
                    // size nor the modification time. A zero size is not
                    // cosmetic — the stream proxy then answers without a
                    // Content-Length and refuses Range requests, so the player
                    // dies with ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE and a
                    // 00:00 duration. Ask the share for the real size first.
                    val size = withContext(Dispatchers.IO) {
                        runCatching { NetClient.size(fav.share, fav.remotePath) }.getOrNull()
                    } ?: 0L
                    openNetEntry(NetEntry(fav.name, fav.remotePath, false, size, 0L))
                }
            }
        }
    }

    /** User's choice on the expired dialog: true deletes the favorite. */
    fun resolveNetFavExpired(delete: Boolean) {
        val fav = netFavExpired ?: return
        netFavExpired = null
        if (delete) removeNetFavorite(fav)
    }

    // ---- Clipboard & transfers ----

    fun setClipboard(key: PaneKey, isCut: Boolean) {
        val sel = selectedPaths()
        if (sel.isEmpty()) return
        clipboard = Clipboard(sel, isCut)
        // Copy/cut is an explicit action: drop the selection so the multi-select
        // highlight and the bottom action bar disappear immediately.
        clearAllSelections()
    }

    fun setClipboardFromItem(key: PaneKey, item: FileItem, isCut: Boolean) {
        clipboard = Clipboard(listOf(item.path), isCut)
        clearSelection(key)
    }

    /** Clipboard from the search page (no pane selection to clear). */
    fun setSearchClipboard(item: FileItem, isCut: Boolean) {
        clipboard = Clipboard(listOf(item.path), isCut)
    }

    /** Clipboard from the category page's current selection (local files only). */
    fun setCategoryClipboard(isCut: Boolean) {
        val sel = categorySelected.toList()
        if (sel.isEmpty()) return
        clipboard = Clipboard(sel, isCut)
        categorySelected = emptySet()
    }

    fun paste(key: PaneKey) {
        val cb = clipboard ?: return
        android.util.Log.d("NextFileTX", "paste key=$key cb.net=${cb.net} paths=${cb.paths} isCut=${cb.isCut} share=${cb.share?.name}")
        setActive(key)
        if (cb.net) {
            // Remote sources -> local destination: download (and optionally cut remote).
            val s = cb.share ?: return
            val title = getApplication<Application>().getString(
                if (cb.isCut) R.string.transfer_moving else R.string.transfer_copying
            )
            runNetTransfer(title, cb, null, stateOf(key).path) { success ->
                if (success) clipboard = null
                refresh(key)
                if (success) clearSelection(key)
            }
            return
        }
        val isCut = cb.isCut
        val title = getApplication<Application>().getString(
            if (isCut) R.string.transfer_moving else R.string.transfer_copying
        )
        runTransfer(title, cb, stateOf(key).path) { success ->
            if (success) clipboard = null
            refresh(key)
            // A cut that spanned both panes removed rows from the other one too;
            // leaving it un-refreshed would keep showing files that are gone.
            if (dualPane) refresh(otherPane(key))
            if (success) clearAllSelections()
        }
    }

    fun copyToOtherPane(key: PaneKey) {
        val sel = selectedPaths()
        if (sel.isEmpty()) return
        val target = otherPane(key)
        // Same folder on both sides: every item would be skipped and the
        // transfer still reported success.
        if (stateOf(target).path == stateOf(key).path) {
            emitMsg(R.string.msg_same_folder)
            return
        }
        setActive(target)
        clearAllSelections()
        runTransfer(
            getApplication<Application>().getString(R.string.transfer_copying),
            Clipboard(sel, false),
            stateOf(target).path,
        ) { refresh(target) }
    }

    fun copyItemToOtherPane(key: PaneKey, item: FileItem) {
        val target = otherPane(key)
        if (stateOf(target).path == stateOf(key).path) {
            emitMsg(R.string.msg_same_folder)
            return
        }
        setActive(target)
        // Making the other pane active while this one still has rows checked
        // left the bar visible (it looks at both panes) but counting the new
        // active pane, so it read "0 selected" with every action disabled. The
        // batch version has always cleared here; the per-row one did not.
        clearAllSelections()
        runTransfer(
            getApplication<Application>().getString(R.string.transfer_copying),
            Clipboard(listOf(item.path), false),
            stateOf(target).path,
        ) { refresh(target) }
    }

    fun moveItemToOtherPane(key: PaneKey, item: FileItem) {
        val target = otherPane(key)
        if (stateOf(target).path == stateOf(key).path) {
            emitMsg(R.string.msg_same_folder)
            return
        }
        setActive(target)
        clearAllSelections()
        runTransfer(
            getApplication<Application>().getString(R.string.transfer_moving),
            Clipboard(listOf(item.path), true),
            stateOf(target).path,
        ) {
            refresh(key)
            refresh(target)
        }
    }

    fun moveToOtherPane(key: PaneKey) {
        val sel = selectedPaths()
        if (sel.isEmpty()) return
        val target = otherPane(key)
        if (stateOf(target).path == stateOf(key).path) {
            emitMsg(R.string.msg_same_folder)
            return
        }
        setActive(target)
        clearAllSelections()
        runTransfer(
            getApplication<Application>().getString(R.string.transfer_moving),
            Clipboard(sel, true),
            stateOf(target).path,
        ) {
            refresh(key)
            refresh(target)
        }
    }

    fun cancelTransfer() {
        cancelTransfer.set(true)
    }

    // ---- Compress to ZIP (local only) ----
    data class CompressRequest(
        val title: String,
        val targetZip: File,
        val sources: List<File>,
        val exists: Boolean,
        val key: PaneKey,
    )

    var compressRequest by mutableStateOf<CompressRequest?>(null)
    var compressing by mutableStateOf(false)
    var compressPct by mutableStateOf(0)
    var compressDone by mutableStateOf(0L)
    var compressTotal by mutableStateOf(0L)
    var compressCurrent by mutableStateOf("")
    private val compressCancel = AtomicBoolean(false)

    /** True when both paths point at the same file (symlinks resolved). */
    private fun samePath(a: File, b: File): Boolean {
        if (a.absolutePath == b.absolutePath) return true
        return try {
            a.canonicalPath == b.canonicalPath
        } catch (e: Exception) {
            false
        }
    }

    /** Single-item menu entry. */
    fun requestCompress(key: PaneKey, item: FileItem) {
        requestCompress(key, listOf(item))
    }

    /** Builds the confirm request: target = first source's parent dir; zip
     *  name = item name (extension dropped for files) for a single selection,
     *  archive name for multiple. A single selected folder is flattened so its
     *  contents sit at the zip root instead of being wrapped in a folder. */
    fun requestCompress(key: PaneKey, items: List<FileItem>) {
        if (items.isEmpty()) return
        val first = File(items.first().path)
        val parent = first.parentFile ?: return
        val zipName = if (items.size == 1) {
            val raw = first.name
            val noExt = if (first.isFile && raw.lastIndexOf('.') > 0) {
                raw.substring(0, raw.lastIndexOf('.'))
            } else raw
            noExt + ".zip"
        } else {
            getApplication<Application>().getString(R.string.zip_archive_name) + ".zip"
        }
        val target = File(parent, zipName)
        val sources = if (items.size == 1 && first.isDirectory) {
            val kids = first.listFiles()?.toList()
            // listFiles() == null means "cannot read" (permission/removed). It
            // used to be flattened into an empty source list, which produced a
            // 22-byte archive and a cheerful "compression complete".
            if (kids == null) {
                emitMsg(R.string.msg_operation_failed)
                return
            }
            // Empty folder: keep the folder entry itself instead of writing an
            // archive with no entries at all.
            kids.ifEmpty { listOf(first) }
        } else {
            items.map { File(it.path) }
        }
        // A single "a.zip" selection derives the name "a.zip" again: target and
        // source became the same file, and confirming deleted the source before
        // reading it. Never let the archive overwrite one of its own inputs.
        val safeTarget = if (sources.any { samePath(it, target) }) {
            File(parent, FileUtils.uniqueName(parent, zipName))
        } else target
        compressRequest = CompressRequest(
            title = getApplication<Application>().getString(R.string.action_compress),
            targetZip = safeTarget,
            sources = sources,
            exists = safeTarget.exists(),
            key = key,
        )
        // The selection is dropped by [confirmCompress] once the archive is
        // really written, not here: cancelling the confirm dialog has to leave
        // the rows ticked so the user can pick a different name or retry.
    }

    fun dismissCompressRequest() {
        compressRequest = null
    }

    fun confirmCompress() {
        val req = compressRequest ?: return
        compressRequest = null
        // Second guard, independent of how the request was built: the archive
        // must never be one of the inputs, or deleting the existing target
        // removes the very file that is about to be read.
        if (req.sources.any { samePath(it, req.targetZip) }) {
            emitMsg(R.string.msg_operation_failed)
            return
        }
        // The archive is built under a temporary name and only swapped in once
        // it is complete. Deleting the existing one up front (as this used to)
        // meant that cancelling or failing a re-compress destroyed the old
        // archive as well, leaving the user with neither.
        val tmpZip = run {
            val dir = req.targetZip.parentFile
            // Dot-prefixed, so a half-written archive does not show up in the
            // folder listing while it is still being built.
            val name = "." + req.targetZip.name + ".nftmp"
            when {
                dir == null -> File(req.targetZip.absolutePath + ".nftmp")
                !File(dir, name).exists() -> File(dir, name)
                else -> File(dir, FileUtils.uniqueName(dir, name))
            }
        }
        compressing = true
        compressPct = 0
        compressDone = 0L
        // Left at 0 on purpose: zipTo reports the real total with its first
        // progress tick. Pre-summing the tree here walked every file on the
        // main thread (seconds of freeze on a large folder, before any dialog).
        compressTotal = 0L
        compressCurrent = ""
        compressCancel.set(false)
        viewModelScope.launch(Dispatchers.IO) {
            val ok = try {
                zipTo(tmpZip, req.sources, { compressCancel.get() }) { done, curName, total ->
                    compressDone = done
                    compressCurrent = curName
                    compressTotal = total
                    compressPct = if (total <= 0) 0
                    else (done * 100 / total).toInt().coerceIn(0, 100)
                }
                !compressCancel.get()
            } catch (e: Exception) {
                false
            }
            // Swap only on success; a failed or cancelled run leaves the old
            // archive exactly as it was.
            val replaced = ok && try {
                (!req.targetZip.exists() || req.targetZip.delete()) && tmpZip.renameTo(req.targetZip)
            } catch (e: Exception) {
                false
            }
            compressing = false
            when {
                compressCancel.get() -> {
                    tmpZip.delete()
                    emitMsg(R.string.compress_cancelled)
                }
                replaced -> {
                    // The archive is a new file on disk; without a row it only
                    // shows up after the next full scan, i.e. it was absent from
                    // the archive category and from search right after creation.
                    FileIndexDb.putTree(getApplication(), req.targetZip)
                    emitMsg(R.string.compress_done)
                    // Only a finished archive releases the selection; a cancel
                    // or a failure keeps it so the batch can be retried.
                    finishBatchAction()
                }
                else -> {
                    tmpZip.delete()
                    emitMsg(R.string.compress_failed)
                }
            }
            refresh(req.key)
        }
    }

    fun cancelCompress() {
        compressCancel.set(true)
    }

    /** Recursively writes [sources] into [target] as a zip archive.
     *  Cancellation stops further entries and returns false; the caller deletes
     *  the partial archive. Progress is reported in source bytes read. */
    private fun zipTo(
        target: File,
        sources: List<File>,
        isCancelled: () -> Boolean,
        onProgress: (done: Long, current: String, total: Long) -> Unit,
    ): Boolean {
        val total = sources.sumOf { FileUtils.totalBytes(it) }.coerceAtLeast(1)
        var done = 0L
        java.io.FileOutputStream(target).use { fos ->
            java.util.zip.ZipOutputStream(java.io.BufferedOutputStream(fos)).use { zos ->
                fun add(f: File, base: String): Boolean {
                    if (isCancelled()) return false
                    val entryName = if (base.isEmpty()) f.name else "$base/${f.name}"
                    if (f.isDirectory) {
                        zos.putNextEntry(java.util.zip.ZipEntry(entryName + "/"))
                        zos.closeEntry()
                        return f.listFiles()?.all { add(it, entryName) } ?: true
                    }
                    val entry = java.util.zip.ZipEntry(entryName)
                    entry.time = f.lastModified()
                    zos.putNextEntry(entry)
                    try {
                        f.inputStream().use { ins ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                if (isCancelled()) return false
                                val n = ins.read(buf)
                                if (n < 0) break
                                zos.write(buf, 0, n)
                                done += n
                                onProgress(done, f.name, total)
                            }
                        }
                    } finally {
                        zos.closeEntry()
                    }
                    return true
                }
                if (!sources.all { add(it, "") }) return false
            }
        }
        return true
    }

    /**
     * A name free both on disk and among the names this transfer already took.
     *
     * [FileUtils.uniqueName] only looks at the disk, which is not enough inside
     * one batch: `copyRecursive` writes to a temporary and renames at the end,
     * so the next item can still see the old, empty name and pick it again.
     */
    private fun freeName(dir: File, name: String, claimed: MutableSet<String>): String {
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (true) {
            val candidate = "$base ($i)$ext"
            if (!File(dir, candidate).exists() && claimed.add(File(dir, candidate).absolutePath)) {
                return candidate
            }
            i++
        }
    }

    private fun runTransfer(
        title: String,
        cb: Clipboard,
        dest: String,
        skip: Boolean = false,
        onDone: (Boolean) -> Unit,
    ) {
        // Ask before overwriting any existing same-name target, unless we are
        // already in "skip" mode coming from a previous Skip answer.
        val dstDir = File(dest)
        val conflicts = cb.paths.any { File(dstDir, File(it).name).exists() }
        if (conflicts && !cb.overwrite && !skip) {
            transferConflict = TransferConflict(title, cb, dest, onDone)
            return
        }
        doTransfer(title, cb, dest, skip, onDone)
    }

    data class TransferConflict(
        val title: String,
        val cb: Clipboard,
        val dest: String,
        val onDone: (Boolean) -> Unit,
        val destShare: NetShare? = null,
    )

    var transferConflict by mutableStateOf<TransferConflict?>(null)

    fun proceedTransferOverwrite() {
        val c = transferConflict ?: return
        transferConflict = null
        if (c.destShare == null) {
            doTransfer(c.title, c.cb.copy(overwrite = true), c.dest, onDone = c.onDone)
        } else {
            runNetTransfer(c.title, c.cb.copy(overwrite = true), c.destShare, c.dest, onDone = c.onDone)
        }
    }

    fun cancelTransferConflict() {
        val c = transferConflict ?: return
        transferConflict = null
        // "Skip": proceed with the transfer but never touch same-name targets.
        if (c.destShare == null) {
            runTransfer(c.title, c.cb, c.dest, skip = true, onDone = c.onDone)
        } else {
            runNetTransfer(c.title, c.cb, c.destShare, c.dest, skip = true, onDone = c.onDone)
        }
    }

    private fun doTransfer(
        title: String,
        cb: Clipboard,
        dest: String,
        skip: Boolean = false,
        onDone: (Boolean) -> Unit,
    ) {
        // Shared cancellation flag set by the dialog's Cancel button.
        cancelTransfer.set(false)
        transfer = TransferState(title, "", 0, 0)
        var skipped = 0
        var doneItems = 0
        val failed = ArrayList<String>()
        // What still has to be copied if the run stops early: the failed item
        // plus everything after it. Handed back to the clipboard so a retry does
        // not re-send the files that already moved.
        var remaining = emptyList<String>()
        // The names the copies really got (see runNetTransfer).
        val idxTargets = ArrayList<File>()
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                var allOk = true
                val totalAll = cb.paths.sumOf { FileUtils.totalBytes(File(it)) }.coerceAtLeast(1)
                var doneAll = 0L
                // Targets this run created, so a cancel can remove the whole
                // batch (see the rollback at the end of this block).
                val createdLocal = ArrayList<File>()
                val dstDir = File(dest)
                // Names already claimed by this batch. Overwrite mode used to
                // take `src.name` for every item, so two same-named files
                // picked from different folders (the search page allows that)
                // landed on one target: the second overwrote the first and both
                // sources were then deleted, losing a file outright.
                val claimed = HashSet<String>()
                for ((index, p) in cb.paths.withIndex()) {
                    if (cancelTransfer.get()) {
                        remaining = cb.paths.drop(index)
                        allOk = false
                        break
                    }
                    val src = File(p)
                    // Skip mode: a same-name target that already exists is left
                    // untouched (no overwrite, no auto-rename, source kept).
                    if (skip && File(dstDir, src.name).exists()) {
                        skipped++
                        continue
                    }
                    var targetName = if (cb.overwrite) src.name
                    else FileUtils.uniqueName(dstDir, src.name)
                    if (!claimed.add(File(dstDir, targetName).absolutePath)) {
                        // The batch already claimed this name. uniqueName alone
                        // cannot see that: the first copy has not taken its real
                        // name on disk yet (it writes to a temporary), so this
                        // has to consult `claimed` too.
                        targetName = freeName(dstDir, src.name, claimed)
                    }
                    val target = File(dstDir, targetName)
                    // Copying a file onto itself (same directory, same name) must
                    // be a no-op: the old overwrite path deleted the target first,
                    // which was the source itself and destroyed the file.
                    if (target.absolutePath == src.absolutePath) continue
                    // Cleanup safety: remember whether the target already existed
                    // before this transfer, so a failed copy removes the freshly
                    // created tree instead of leaving it behind, while an
                    // overwrite keeps the pre-existing target untouched.
                    val targetExistedBefore = target.exists()
                    var prev = 0L
                    var itemOk = FileUtils.copyRecursive(
                        src, dstDir, targetName,
                        isCancelled = { cancelTransfer.get() },
                    ) { done, _, cur ->
                        doneAll += done - prev
                        prev = done
                        transfer = TransferState(title, cur, doneAll, totalAll)
                    }
                    if (!itemOk && !targetExistedBefore) {
                        // A folder copy that broke off leaves its top directory
                        // behind (the bytes themselves never take the real name).
                        FileUtils.deleteRecursive(target)
                    }
                    if (itemOk) {
                        idxTargets.add(target)
                        if (!targetExistedBefore) {
                            // Remember what this run created: a cancel takes the
                            // whole batch back, not just the file in flight.
                            createdLocal.add(target)
                        }
                        // Cut: only delete the source after a verified copy. A
                        // source that cannot be removed fails *this* item; the
                        // earlier ones stay moved.
                        if (cb.isCut && !cancelTransfer.get()) {
                            if (!FileUtils.deleteRecursive(src)) itemOk = false
                        }
                    }
                    if (!itemOk) {
                        // Stop here instead of carrying on. The old single flag
                        // was shared by every item, so one failure made the
                        // cleanup delete the files that copied fine (and, for a
                        // cut, kept the sources of everything after it).
                        allOk = false
                        failed.add(src.name)
                        remaining = cb.paths.drop(index)
                        break
                    }
                    doneItems++
                }
                if (!allOk && cancelTransfer.get() && !cb.isCut) {
                    // Copy cancelled halfway: the files that already finished are
                    // removed too, so the destination does not keep a partial
                    // batch. A *move* never rolls back — its sources are already
                    // gone for the files that completed — and a plain failure
                    // keeps whatever arrived, because nothing was cancelled.
                    for (f in createdLocal.asReversed()) FileUtils.deleteRecursive(f)
                }
                allOk && !cancelTransfer.get()
            }
            transfer = null
            // Keep the local index in sync with the transfer. Runs even when the
            // run failed or was cancelled: a move that stopped halfway already
            // deleted the sources it finished.
            var purged = false
            val ctx = getApplication<Application>()
            withContext(Dispatchers.IO) {
                // Index the copies under the names they actually got. The old
                // code wrote [dest]/源文件名 here, so a copy that had to be
                // renamed ("名字 (1).ext") was never searchable — and once the
                // original was cut away, that copy showed in the folder but in
                // no category and in no search result.
                for (t in idxTargets) if (t.exists()) FileIndexDb.putTree(ctx, t)
                if (cb.isCut) purged = reconcileAfterCut(ctx, cb.paths)
            }
            // A copy adds rows, so the category usage is stale either way.
            if (purged) forgetPaths(cb.paths)
            invalidateCategoryUsage()
            onDone(result)
            if (!result && remaining.isNotEmpty() && remaining.size < cb.paths.size) {
                // Keep only what is left: re-pasting should retry the failure,
                // not re-send files that are already at the destination.
                clipboard = cb.copy(paths = remaining)
            }
            val doneCount = doneItems
            val msg = when {
                failed.isNotEmpty() ->
                    getApplication<Application>().getString(
                        R.string.transfer_failed_partial, doneCount, failed.size,
                        failed.take(3).joinToString(", "),
                    )
                !result && cancelTransfer.get() ->
                    getApplication<Application>().getString(R.string.transfer_cancelled)
                !result -> getApplication<Application>().getString(R.string.msg_operation_failed)
                skipped > 0 && doneCount == 0 ->
                    getApplication<Application>().getString(R.string.transfer_skipped_all, skipped)
                skipped > 0 -> getApplication<Application>().getString(
                    R.string.transfer_skipped_partial, doneCount, skipped,
                )
                cb.isCut -> getApplication<Application>().getString(R.string.msg_move_success)
                else -> getApplication<Application>().getString(R.string.msg_copy_success)
            }
            _messages.emit(msg)
        }
    }

    // ---- File operations ----

    fun deleteSelected(key: PaneKey) {
        val sel = selectedPaths()
        val paths = if (sel.isNotEmpty()) sel
        else deleteTarget?.let { listOf(it.path) } ?: return
        if (RecycleBin.enabled(getApplication())) {
            deleteAsk = DeleteAsk(paths, key)
            return
        }
        permanentDelete(paths, key)
    }

    /** Pending "move to recycle bin vs permanent delete" choice. */
    data class DeleteAsk(val paths: List<String>, val key: PaneKey?)

    var deleteAsk by mutableStateOf<DeleteAsk?>(null)

    fun dismissDeleteAsk() {
        deleteAsk = null
    }

    fun recycleDelete(paths: List<String>, key: PaneKey?) {
        viewModelScope.launch {
            // Per-item result, not "moved == paths.size": one item that was
            // already gone or locked turned the whole batch into a failure,
            // which skipped the index cleanup for the files that did move.
            val done = withContext(Dispatchers.IO) { RecycleBin.moveToRecycleDetailed(paths) }
            val ctx = getApplication<Application>()
            if (done.isNotEmpty()) {
                withContext(Dispatchers.IO) { purgeIndexed(ctx, done) }
                invalidateCategoryUsage()
            }
            deleteAsk = null
            // forgetPaths also prunes categorySelected and both panes' sets.
            forgetPaths(done)
            if (key != null) {
                // Re-list the other pane too: this delete removed its rows as
                // well when the selection was taken over there.
                refresh(key)
                if (dualPane) refresh(otherPane(key))
            }
            _messages.emit(
                getApplication<Application>().getString(
                    if (done.size == paths.size) R.string.msg_recycle_ok
                    else R.string.msg_delete_failed
                )
            )
        }
    }

    fun permanentDelete(paths: List<String>, key: PaneKey?) {
        viewModelScope.launch {
            // filter, not all{}: `all` short-circuits, so the first failure left
            // every later file on disk while the lists below dropped them all.
            val done = withContext(Dispatchers.IO) {
                paths.filter { FileUtils.deleteRecursive(File(it)) }
            }
            val ctx = getApplication<Application>()
            if (done.isNotEmpty()) {
                withContext(Dispatchers.IO) { purgeIndexed(ctx, done) }
                invalidateCategoryUsage()
            }
            deleteAsk = null
            // forgetPaths also prunes categorySelected and both panes' sets.
            forgetPaths(done)
            if (key != null) {
                // forgetPaths already pruned the deleted paths out of both
                // panes' selections; what still has to happen is re-listing the
                // *other* pane, whose rows were removed by this delete too.
                refresh(key)
                if (dualPane) refresh(otherPane(key))
            }
            _messages.emit(
                getApplication<Application>().getString(
                    if (done.size == paths.size) R.string.msg_delete_success
                    else R.string.msg_delete_failed
                )
            )
        }
    }

    /**
     * Drops [paths] (and any subtree below them) from both indexes.
     *
     * They are two databases, and every delete path used to clean only the file
     * index. The text index kept its rows, so a deleted document stayed a
     * full-text hit pointing at a file that no longer existed. Call this from a
     * background thread: it opens two databases.
     */
    private fun purgeIndexed(ctx: Context, paths: Collection<String>) {
        for (p in paths) {
            FileIndexDb.remove(ctx, p)
            TextIndexDb.deleteUnder(ctx, p)
        }
    }

    /**
     * Brings the index back in line with a cut whose sources are gone.
     *
     * A source that disappeared is purged as a whole. A source still on disk
     * (skipped, or the delete failed) keeps its rows — hiding a file that
     * exists is the opposite of the fix — but any child that did vanish is
     * dropped: deleting a folder is not all-or-nothing, and the half that went
     * away used to stay searchable and open onto nothing.
     */
    private fun reconcileAfterCut(ctx: Context, sources: Collection<String>): Boolean {
        var purged = false
        for (p in sources) {
            if (!File(p).exists()) {
                purgeIndexed(ctx, listOf(p))
                purged = true
                continue
            }
            if (File(p).isDirectory) {
                val stale = FileIndexDb.missingUnder(ctx, p)
                if (stale.isNotEmpty()) {
                    purgeIndexed(ctx, stale)
                    purged = true
                }
            }
        }
        return purged
    }

    /**
     * Removes deleted paths from the two search pages. They are not panes, so
     * nothing refreshed them: a hit for a file just deleted kept sitting there
     * and reopened onto a missing file.
     */
    private fun forgetPaths(paths: List<String>) {
        val gone = paths.toHashSet()
        if (searchResults.any { it.path in gone }) {
            searchResults = searchResults.filterNot { it.path in gone }
        }
        if (ftResults.any { it.path in gone }) {
            ftResults = ftResults.filterNot { it.path in gone }
        }
        // The unfolded rows and their cached match lists are keyed by path too:
        // a deleted file that stayed expanded kept a list nobody could see and
        // re-opened onto a missing file the moment it came back into view.
        if (ftExpanded.any { it in gone }) {
            ftExpanded = ftExpanded - gone
        }
        if (ftHitsIn.keys.any { it in gone }) {
            ftHitsIn = ftHitsIn - gone
        }
        // The category page keeps its own list; a file that just left the disk
        // must leave that one too, or the dead row stays until it is reopened.
        if (categoryResults.any { it.path in gone }) {
            categoryResults = categoryResults.filterNot { it.path in gone }
        }
        // The photo timeline is a separate, day-paged list; without this the
        // deleted photo stayed in its day and kept inflating that day's count.
        if (photoItems.any { it.path in gone }) {
            photoItems = photoItems.filterNot { it.path in gone }
        }
        // The album drill-down is a list of its own, loaded per folder.
        if (folderFiles.any { it.path in gone }) {
            folderFiles = folderFiles.filterNot { it.path in gone }
        }
        searchSelected = searchSelected - gone
        ftSelected = ftSelected - gone
        // The category page has its own selection too. It was the one set this
        // sweep forgot, so a deleted photo stayed "checked" in the bottom bar
        // (the timeline rows are not in categoryResults, so the old guard there
        // never fired) and could still be copied into the clipboard.
        categorySelected = categorySelected - gone
        dropFromPaneSelection(gone)
        forgetFavorites(gone)
    }

    /**
     * Drops favorites that point at [gone].
     *
     * A favorite is a path, nothing more: once the file or folder behind it is
     * deleted (or moved to the recycle bin) the row keeps pointing at something
     * that no longer exists — it stayed listed in Favorites and did nothing when
     * tapped, which reads as a broken app rather than a stale entry. Deleting a
     * folder also takes the favorites *inside* it, so the prefix check is part
     * of the match.
     *
     * Only the delete paths reach here: a move goes through [rebasePaths],
     * which rewrites favorites instead of dropping them.
     */
    private fun forgetFavorites(gone: Set<String>) {
        if (gone.isEmpty() || favorites.isEmpty()) return
        val dead = favorites.filter { p -> gone.any { g -> p == g || p.startsWith("$g/") } }
        if (dead.isEmpty()) return
        val deadSet = dead.toHashSet()
        favorites = favorites.filterNot { it in deadSet }
        Preferences.setFavorites(getApplication(), favorites)
        if (favoriteTags.keys.any { it in deadSet }) {
            favoriteTags = favoriteTags.filterKeys { it !in deadSet }
            Preferences.setFavoriteTags(getApplication(), favoriteTags)
        }
    }

    /**
     * Drops [gone] paths from the per-pane selection sets.
     *
     * Both panes' selections are shown as one set, but they are stored per side
     * and were never pruned: deleting a cross-pane selection emptied only the
     * active pane, so the other pane kept the dead paths selected and the bar
     * went on counting them ("3 selected" over files that no longer existed).
     * A folder delete also has to drop the children that were selected one by
     * one, hence the prefix check.
     */
    private fun dropFromPaneSelection(gone: Set<String>) {
        if (gone.isEmpty()) return
        for (k in listOf(PaneKey.LEFT, PaneKey.RIGHT)) {
            update(k) { st ->
                if (st.selected.isEmpty()) st
                else {
                    val keep = st.selected.filterNot { p ->
                        p in gone || gone.any { g -> p.startsWith("$g/") }
                    }
                    if (keep.size == st.selected.size) st else st.copy(selected = keep.toSet())
                }
            }
        }
    }

    fun rename(item: FileItem, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty() || trimmed.contains('/') || trimmed == "." || trimmed == "..") {
            emitMsg(R.string.msg_name_invalid)
            return
        }
        val src = File(item.path)
        val parent = src.parentFile ?: return
        val target = File(parent, trimmed)
        if (target.absolutePath == src.absolutePath) return
        // A case-only rename (photo.jpg -> Photo.jpg) is a real request, but on
        // the case-insensitive external storage `target.exists()` is true —
        // it is the source itself. Rejecting it as "name already exists" made
        // that rename impossible. It has to go through a temporary name,
        // otherwise the system sees a rename onto itself and does nothing.
        val caseOnly = target.absolutePath.equals(src.absolutePath, ignoreCase = true)
        if (target.exists() && !caseOnly) {
            emitMsg(R.string.msg_target_exists)
            return
        }
        val ok = try {
            if (caseOnly) {
                val name = src.name + ".nfcase"
                val tmp = if (!File(parent, name).exists()) File(parent, name)
                else File(parent, FileUtils.uniqueName(parent, name))
                src.renameTo(tmp) && tmp.renameTo(target)
            } else {
                src.renameTo(target)
            }
        } catch (e: Exception) {
            false
        }
        if (ok) {
            val ctx = getApplication<Application>()
            val oldPath = src.absolutePath
            // Every list and selection stores the absolute path, so they all
            // had to be rewritten: the search page kept the old row, the photo
            // timeline kept the old entry, and a checked row stayed checked
            // under a path that no longer existed.
            rebasePaths(oldPath, FileItem.from(target))
            viewModelScope.launch {
                withContext(Dispatchers.IO) {
                    // Both indexes are keyed by path. The content index moves
                    // with the rename (there is no single-file indexer, so
                    // dropping the rows would make the document unfindable
                    // until a full rescan); the file index is rebuilt under the
                    // new name with putTree — a renamed folder used to be
                    // re-inserted with `put` only, so its children disappeared
                    // from every category.
                    FileIndexDb.remove(ctx, oldPath)
                    FileIndexDb.putTree(ctx, target)
                    TextIndexDb.renameUnder(ctx, oldPath, target.absolutePath)
                }
            }
            refreshBoth()
            invalidateCategoryUsage()
        } else emitMsg(R.string.msg_rename_failed)
    }

    /**
     * Rewrites a renamed path in every list/selection that stores paths.
     *
     * All of them are plain path strings, so a rename used to leave stale copies
     * behind in the search results, the content hits, the day-paged photo
     * timeline and the selections.
     */
    private fun rebasePaths(oldPath: String, newItem: FileItem) {
        val newPath = newItem.path
        if (searchResults.any { it.path == oldPath }) {
            searchResults = searchResults.map { if (it.path == oldPath) newItem else it }
        }
        if (ftResults.any { it.path == oldPath }) {
            ftResults = ftResults.map {
                if (it.path == oldPath) it.copy(path = newPath, name = newItem.name) else it
            }
        }
        // The expanded state is keyed by the old path as well: left alone, a
        // renamed file closed itself (the row no longer matched) while the old
        // key stayed behind and could open the list of a file that is gone.
        if (oldPath in ftExpanded) {
            ftExpanded = ftExpanded - oldPath + newPath
        }
        if (oldPath in ftHitsIn) {
            ftHitsIn = ftHitsIn - oldPath + (
                newPath to ftHitsIn.getValue(oldPath).map { it.copy(path = newPath, name = newItem.name) }
                )
        }
        if (photoItems.any { it.path == oldPath }) {
            photoItems = photoItems.map { if (it.path == oldPath) newItem else it }
        }
        if (categoryResults.any { it.path == oldPath }) {
            categoryResults = categoryResults.map { if (it.path == oldPath) newItem else it }
        }
        // The album drill-down holds its own list of the same paths.
        if (folderFiles.any { it.path == oldPath }) {
            folderFiles = folderFiles.map { if (it.path == oldPath) newItem else it }
        }
        if (oldPath in categorySelected) {
            categorySelected = categorySelected - oldPath + newPath
        }
        if (oldPath in searchSelected) {
            searchSelected = searchSelected - oldPath + newPath
        }
        if (oldPath in ftSelected) {
            ftSelected = ftSelected - oldPath + newPath
        }
        // Favourites are paths too. Leaving them alone greyed out the row (the
        // old file is gone) and did not add the new name, so a renamed
        // favourite was effectively lost — the tag and the open counter with it.
        if (oldPath in favorites) {
            val ctx = getApplication<Application>()
            favorites = favorites.map { if (it == oldPath) newPath else it }.distinct()
            Preferences.setFavorites(ctx, favorites)
            if (oldPath in favoriteTags) {
                favoriteTags = favoriteTags - oldPath + (newPath to favoriteTags.getValue(oldPath))
                Preferences.setFavoriteTags(ctx, favoriteTags)
            }
            if (oldPath in favoriteOpens) {
                favoriteOpens = favoriteOpens - oldPath + (newPath to favoriteOpens.getValue(oldPath))
                Preferences.setFavoriteOpens(ctx, favoriteOpens)
            }
        }
        for (k in listOf(PaneKey.LEFT, PaneKey.RIGHT)) {
            update(k) { st ->
                if (oldPath !in st.selected) st
                else st.copy(selected = st.selected - oldPath + newPath)
            }
        }
    }

    fun createFolder(key: PaneKey, name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed.contains('/') || trimmed == "." || trimmed == "..") {
            emitMsg(R.string.msg_name_invalid)
            return
        }
        val dir = File(stateOf(key).path, trimmed)
        val ok = try {
            dir.mkdirs()
        } catch (e: Exception) {
            false
        }
        if (ok) FileIndexDb.put(getApplication(), dir)
        refresh(key)
        // The new entry is already in the listing; only a failure needs words.
        if (!ok) emitMsg(R.string.msg_create_failed)
    }

    /** Opens the item from the pane where the tap happened. */
    fun open(key: PaneKey, item: FileItem) {
        if (item.isDir) {
            navigate(key, item.path)
            return
        }
        if (goneFromDisk(item)) return
        when (item.type) {
            FileType.VIDEO, FileType.AUDIO -> openInPlayer(key, item)
            FileType.IMAGE -> openImage(item, stateOf(key).items)
            FileType.TEXT -> openText(item)
            FileType.CODE -> openText(item)
            FileType.APK -> openApk(item)
            FileType.ARCHIVE -> {
                if (item.name.lowercase().endsWith(".zip")) openZip(item)
                else openWithSystem(item)
            }
            else -> openWithSystem(item)
        }
    }

    /**
     * True when [item] is a file the disk no longer has — in which case its
     * stale index row is dropped and the user is told, instead of the path
     * being handed to a player or editor that then fails.
     *
     * A row can outlive its file: a cut to a network share deletes the local
     * copy, another app deletes it, or it sat on a card that was removed. The
     * index used to keep such a row forever, so the file stayed in its category
     * and in the name search and every tap on it errored.
     */
    private fun goneFromDisk(item: FileItem): Boolean {
        if (item.isDir) return false
        val path = item.path
        val f = File(path)
        if (f.exists()) return false
        emitMsg(R.string.msg_file_missing)
        // The row may only be dropped when the folder itself is still there: a
        // path on an unmounted card or an offline share fails exists() too, and
        // deleting its row would lose a record of a file that is merely out of
        // reach this moment.
        val parent = f.parentFile
        if (parent == null || !parent.exists()) return true
        viewModelScope.launch {
            val ctx = getApplication<Application>()
            withContext(Dispatchers.IO) { purgeIndexed(ctx, listOf(path)) }
            forgetPaths(listOf(path))
            invalidateCategoryUsage()
        }
        return true
    }

    /** Opens a local zip archive with the built-in zip manager. */
    fun openZip(item: FileItem) {
        try {
            getApplication<Application>().startActivity(
                Intent(getApplication(), com.nextfile.manager.zip.ZipViewerActivity::class.java)
                    .putExtra("zip_path", item.path)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            emitMsg(R.string.msg_open_failed)
        }
    }

    /** Installs a local APK via the system package installer. */
    fun openApk(item: FileItem) {
        openInstaller(getApplication(), File(item.path))
    }

    /** Opens the system installer for an APK file. When the system demands the
     *  "install unknown apps" permission (Android 8+ / vendor ROMs), guide the
     *  user to the permission page first instead of failing silently. */
    private fun openInstaller(context: Context, f: File) {
        if (Build.VERSION.SDK_INT >= 26 && !context.packageManager.canRequestPackageInstalls()) {
            try {
                context.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}"),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (e: Exception) {
                // Some ROMs remove this settings screen; fall back to app details.
                try {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:${context.packageName}"),
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } catch (_: Exception) {}
            }
            emitMsg(R.string.install_permission_hint)
            return
        }
        try {
            val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", f)
            context.startActivity(
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        } catch (e: Exception) {
            emitMsg(R.string.msg_no_app)
        }
    }

    /** Open a media file from a bare path (favorites, view intents). */
    fun openPath(path: String) {
        val f = File(path)
        if (!f.exists()) {
            // Favourites and shared links can also point at a file that is gone;
            // drop the row so the next search does not offer it again.
            emitMsg(R.string.msg_file_missing)
            viewModelScope.launch {
                val ctx = getApplication<Application>()
                withContext(Dispatchers.IO) { purgeIndexed(ctx, listOf(path)) }
                forgetPaths(listOf(path))
            }
            return
        }
        val item = FileItem.from(f)
        if (item.isDir) {
            // Respect 单栏显示侧 / 双栏打开侧 instead of always the left pane.
            openDirFromTab(path)
            return
        }
        when (item.type) {
            FileType.VIDEO, FileType.AUDIO ->
                // Favorites / recycle bin / shared links: play just this file
                // (single-item playlist), never the pane folder's list.
                openInPlayer(PaneKey.LEFT, item, listOf(item.path))
            FileType.IMAGE -> openImage(item)
            // Text and code go to the built-in editor, exactly as they do from
            // the file pane. Sending them through the system chooser instead
            // made the user pick an app, and picking this app's own editor
            // landed in the ACTION_VIEW path, which is read-only by design.
            FileType.TEXT, FileType.CODE -> openText(item)
            FileType.APK -> openApk(item)
            FileType.ARCHIVE -> {
                if (item.name.lowercase().endsWith(".zip")) openZip(item)
                else openWithSystem(item)
            }
            else -> openWithSystem(item)
        }
    }

    private fun openInPlayer(
        key: PaneKey,
        item: FileItem,
        playlistOverride: List<String>? = null,
    ) {
        // Playlist comes from the caller: when opening from a category the
        // whole category's media list is used; otherwise the pane folder.
        // Without this, category items that are not in the current pane
        // folder would open the WRONG file (index falls back to 0) or an
        // empty playlist.
        val playlist = playlistOverride
            ?: stateOf(key).items
                .filter { it.type == FileType.VIDEO || it.type == FileType.AUDIO }
                .map { it.path }
        val index = playlist.indexOf(item.path).coerceAtLeast(0)
        val context = getApplication<Application>()
        try {
            context.startActivity(
                PlayerActivity.intent(context, item.path, null, playlist, index)
            )
        } catch (e: Exception) {
            emitMsg(R.string.msg_no_app)
        }
    }

    // ---- "Open as" chooser (self-drawn, no system chooser) ----
    var openWithOpen by mutableStateOf(false)
        private set
    var openWithApps by mutableStateOf(listOf<OpenWithApp>())
        private set
    private var openWithUri: Uri? = null
    private var openWithMime: String = "application/octet-stream"
    /** Guards the async "open as" app-query against a newer request overwriting
     *  an older one (local and net share the same counter). */
    private var openWithSeq = 0

    fun dismissOpenWith() {
        openWithOpen = false
    }

    fun openWithSystem(item: FileItem) {
        val context = getApplication<Application>()
        try {
            val uri = FileProvider.getUriForFile(
                context, context.packageName + ".fileprovider", File(item.path)
            )
            context.startActivity(
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, item.mime)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        } catch (e: Exception) {
            emitMsg(R.string.msg_no_app)
        }
    }

    /** Show an "Open as" chooser for any file (self-drawn list, no system chooser). */
    fun openWith(item: FileItem) {
        val seq = ++openWithSeq
        val context = getApplication<Application>()
        try {
            val uri = FileProvider.getUriForFile(
                context, context.packageName + ".fileprovider", File(item.path)
            )
            openWithUri = uri
            openWithMime = item.mime
            // Query the app list off the main thread; show the dialog even when
            // no matching app exists (an empty state is rendered inside it).
            viewModelScope.launch {
                val apps = withContext(Dispatchers.IO) {
                    queryOpenWithApps(context, uri, item.mime)
                }
                // A newer "open as" request superseded this one.
                if (seq != openWithSeq) return@launch
                openWithApps = apps
                openWithOpen = true
                if (apps.isEmpty()) {
                    android.util.Log.w("NextFileOpenWith", "no apps for mime=${item.mime} path=${item.path}")
                }
            }
        } catch (e: Exception) {
            emitMsg(R.string.msg_no_app)
        }
    }

    /** "Open as" for a remote file: downloads it to a cache dir first, then shows the chooser. */
    fun openWithNet(entry: com.nextfile.manager.net.NetEntry) {
        val s = netSession ?: return
        if (entry.isDir) return
        val seq = ++openWithSeq
        viewModelScope.launch {
            val context = getApplication<Application>()
            _messages.emit(context.getString(R.string.net_downloading))
            val file = withContext(Dispatchers.IO) {
                val dir = File(context.cacheDir, "openwith").apply { mkdirs() }
                val dest = File(dir, FileUtils.uniqueName(dir, entry.name))
                if (!NetClient.download(s.share, entry.path, dest)) return@withContext null
                val rs = NetClient.size(s.share, entry.path)
                if (rs != null && rs != dest.length()) {
                    dest.delete()
                    return@withContext null
                }
                dest
            }
            // A newer "open as" request superseded this one.
            if (seq != openWithSeq) return@launch
            val f = file ?: run {
                _messages.emit(context.getString(R.string.net_download_fail))
                return@launch
            }
            try {
                val uri = FileProvider.getUriForFile(
                    context, context.packageName + ".fileprovider", f
                )
                openWithUri = uri
                openWithMime = entry.mime
                val apps = withContext(Dispatchers.IO) {
                    queryOpenWithApps(context, uri, entry.mime)
                }
                if (seq != openWithSeq) return@launch
                openWithApps = apps
                openWithOpen = true
                if (apps.isEmpty()) {
                    android.util.Log.w("NextFileOpenWith", "no apps for mime=${entry.mime} path=${entry.path}")
                }
            } catch (e: Exception) {
                _messages.emit(context.getString(R.string.msg_no_app))
            }
        }
    }

    fun openWithLaunch(app: OpenWithApp) {
        val uri = openWithUri ?: return
        openWithOpen = false
        val context = getApplication<Application>()
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, openWithMime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                setClassName(app.packageName, app.activityName)
            }
            context.startActivity(intent)
        } catch (e: Exception) {
            emitMsg(R.string.msg_no_app)
        }
    }

    /** Queries apps able to open [uri] as [mime]; excludes this app itself. */
    private fun queryOpenWithApps(context: Context, uri: Uri, mime: String): List<OpenWithApp> {
        val pm = context.packageManager
        return try {
            val intent = Intent(Intent.ACTION_VIEW).apply { setDataAndType(uri, mime) }
            val res = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
            val list = res
                .filter { it.activityInfo.packageName != context.packageName }
                .map { ri ->
                    OpenWithApp(
                        label = ri.loadLabel(pm).toString(),
                        packageName = ri.activityInfo.packageName,
                        activityName = ri.activityInfo.name,
                        icon = ri.loadIcon(pm),
                    )
                }
                .distinctBy { it.packageName to it.activityName }
                .sortedBy { it.label }
            android.util.Log.i("NextFileOpenWith", "mime=$mime raw=${res.size} kept=${list.size} -> ${list.map { it.packageName + "/" + it.activityName }}")
            list
        } catch (e: Exception) {
            android.util.Log.e("NextFileOpenWith", "query failed mime=$mime", e)
            emptyList()
        }
    }

    fun shareSelected(key: PaneKey) {
        beginShare(stateOf(key).selected.toList())
    }

    /** @return true when a chooser was launched. */
    fun share(paths: List<String>): Boolean {
        val context = getApplication<Application>()
        // FileProvider only serves plain files: one selected folder made
        // getUriForFile throw and the whole share entry looked broken. Share
        // what can be shared and say so when nothing can.
        val files = paths.filter { File(it).isFile }
        if (files.isEmpty()) {
            emitMsg(R.string.msg_operation_failed)
            return false
        }
        return try {
            context.startActivity(
                Intent.createChooser(sendIntentFor(files), null)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        } catch (e: Exception) {
            emitMsg(R.string.msg_operation_failed)
            false
        }
    }

    /**
     * Batch share that keeps the selection until a target is really picked.
     *
     * The chooser is started with an [android.content.IntentSender]: the system
     * answers it with [Intent.EXTRA_CHOSEN_COMPONENT] once the user chooses an
     * app, and sends nothing when the chooser is dismissed. Opening the chooser
     * used to clear the selection immediately, so backing out with the back key
     * lost the rows the user had just ticked.
     */
    fun beginShare(paths: Collection<String>): Boolean {
        val context = getApplication<Application>()
        val files = paths.filter { File(it).isFile }
        if (files.isEmpty()) {
            emitMsg(R.string.msg_operation_failed)
            return false
        }
        return try {
            armShareResult()
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
            val sender = PendingIntent.getBroadcast(
                context,
                SHARE_REQUEST,
                Intent(SHARE_RESULT_ACTION).setPackage(context.packageName),
                flags,
            ).intentSender
            context.startActivity(
                Intent.createChooser(sendIntentFor(files), null, sender)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        } catch (e: Exception) {
            disarmShareResult()
            emitMsg(R.string.msg_operation_failed)
            false
        }
    }

    /** The ACTION_SEND payload for the given plain files. */
    private fun sendIntentFor(files: List<String>): Intent {
        val context = getApplication<Application>()
        val uris = files.map {
            FileProvider.getUriForFile(context, context.packageName + ".fileprovider", File(it))
        }
        return if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = MimeUtils.guess(File(files[0]).extension.lowercase())
                putExtra(Intent.EXTRA_STREAM, uris[0])
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    private var shareReceiver: BroadcastReceiver? = null
    private val shareGuard = android.os.Handler(android.os.Looper.getMainLooper())

    private fun armShareResult() {
        disarmShareResult()
        val app = getApplication<Application>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                val picked = intent?.hasExtra(Intent.EXTRA_CHOSEN_COMPONENT) == true
                disarmShareResult()
                if (picked) finishBatchAction()
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.registerReceiver(
                    receiver,
                    IntentFilter(SHARE_RESULT_ACTION),
                    Context.RECEIVER_NOT_EXPORTED,
                )
            } else {
                app.registerReceiver(receiver, IntentFilter(SHARE_RESULT_ACTION))
            }
        } catch (e: Exception) {
            return
        }
        shareReceiver = receiver
        // A ROM that never answers the chooser would leave the receiver
        // registered for the life of the process.
        shareGuard.postDelayed({ disarmShareResult() }, 120_000L)
    }

    private fun disarmShareResult() {
        shareGuard.removeCallbacksAndMessages(null)
        shareReceiver?.let {
            try {
                getApplication<Application>().unregisterReceiver(it)
            } catch (e: Exception) {
                // Already unregistered.
            }
        }
        shareReceiver = null
    }

    fun folderItemCount(item: FileItem): Long =
        if (item.isDir) FileUtils.countFiles(File(item.path)) else item.size

    // ---- File categories ----

    private var categoryLoadSeq = 0

    /** Folder drill-down inside media categories (images/audio/video):
     *  null shows the folder list, a path shows that folder's files. */
    var categoryFolder by mutableStateOf<String?>(null)
        private set

    enum class CategorySortField { NAME, COUNT, DATE }

    /** Sort state for the media-category folder/album list.
     *  Default: newest modified first (DATE descending). */
    var categorySortField by mutableStateOf(CategorySortField.DATE)
    var categorySortDesc by mutableStateOf(true)

    enum class CategoryFileSortField { NAME, DATE, SIZE }

    /** Sort state for the image album's file grid (inside an album folder).
     *  Default DATE descending = newest modified first. */
    var categoryAlbumSortField by mutableStateOf(CategoryFileSortField.DATE)
    var categoryAlbumSortDesc by mutableStateOf(true)

    data class CategoryFolderInfo(
        val path: String,
        val count: Int,
        val lastModified: Long,
        /** Total bytes inside, from the SQL aggregate; 0 when unknown. */
        val totalSize: Long = 0L,
    )

    /**
     * Image category: one flat date-grouped timeline, the local folder album
     * grid, or the cloud albums (folders on a share).
     *
     * The three live in the same category header as one segmented switch, so
     * switching between local and remote pictures costs a tap and never a
     * navigation step — a separate page for the cloud albums meant a back
     * arrow on top of the local/remote distinction.
     */
    enum class ImageMode { PHOTOS, ALBUMS, CLOUD }

    var imageMode by mutableStateOf(
        when (Preferences.imageMode(getApplication())) {
            "albums" -> ImageMode.ALBUMS
            "cloud" -> ImageMode.CLOUD
            else -> ImageMode.PHOTOS
        }
    )
        private set

    fun updateImageMode(mode: ImageMode) {
        if (imageMode == mode) return
        imageMode = mode
        // The three segments show different rows (timeline / album grid / a
        // remote share that has no selection at all). Keeping the selection
        // across them left the bar offering 删除 for local files that were no
        // longer on screen — including inside 云相册.
        categorySelected = emptySet()
        Preferences.setImageMode(
            getApplication(),
            when (mode) {
                ImageMode.ALBUMS -> "albums"
                ImageMode.CLOUD -> "cloud"
                else -> "photos"
            },
        )
        // Switching the view keeps each mode's own position: the three segments
        // are three ways of looking at the same pictures, not exits. Sending
        // the user back to the album list (or the album root) on every switch
        // cost a re-entry plus a fresh directory listing on the most common
        // path there is — comparing a local album with the same album on the
        // NAS. Leaving the category and turning the switch off are the only
        // things that reset; those are real exits.
        if (mode == ImageMode.CLOUD) {
            val album = photoAlbumOpen
            if (album != null && photoAlbums.any { it.key == album.key }) {
                // Refresh quietly: a long stay in another mode must not show a
                // folder as it looked five minutes ago. keepVisible leaves the
                // listing on screen while the request runs.
                val hasContent = photoAlbumEntries.isNotEmpty() || photoAlbumDirs.isNotEmpty()
                photoAlbumError = false
                if (!hasContent) photoAlbumLoading = true
                loadPhotoAlbum(album, keepVisible = hasContent)
            } else if (album != null) {
                // Removed from the list while we were away — nothing to return
                // to, so fall back to the album grid instead of an orphan.
                closePhotoAlbum()
            }
            loadPhotoAlbumCovers()
        }
    }

    // ---- Photo category settings ----
    //
    // Two different notions, deliberately:
    //  * hidden  — the folder still exists everywhere, it is only kept out of
    //              the Image category (albums grid + photo timeline);
    //  * excluded — the folder is not indexed at all, so its files disappear
    //              from search and every category as well.

    var photoHiddenDirs by mutableStateOf(Preferences.photoHiddenDirs(getApplication()))
        private set

    var photoExcludedDirs by mutableStateOf(Preferences.photoExcludedDirs(getApplication()))
        private set

    var photoAlbumEnabled by mutableStateOf(Preferences.photoAlbumEnabled(getApplication()))
        private set

    var photoAlbums by mutableStateOf(loadPhotoAlbums())
        private set

    /**
     * Folder currently shown inside the open album. It uses the same
     * coordinates as [NetEntry.path] (relative to the share base for
     * WebDAV/FTP, server-relative for SMB), so a listed sub-folder can be
     * passed straight back to [NetClient.list].
     */
    var photoAlbumPath by mutableStateOf("/")
        private set

    /** Sub-folders of [photoAlbumPath]; images live in [photoAlbumEntries]. */
    var photoAlbumDirs by mutableStateOf(listOf<NetEntry>())
        private set

    /** Folders walked into below the album root, for the breadcrumb trail. */
    val photoAlbumSubPath: String
        get() {
            val album = photoAlbumOpen ?: return ""
            val root = album.remotePath
            if (photoAlbumPath == root) return ""
            return if (root == "/") photoAlbumPath
            else photoAlbumPath.removePrefix(root).ifEmpty { "" }
        }

    private fun loadPhotoAlbums(): List<NetFavorite> {
        val ctx = getApplication<Application>()
        val stored = Preferences.photoAlbums(ctx)
        // 1.34.21 stored the album folder in remotePath *and* left it in
        // share.path. WebDAV/FTP fold share.path into their request base, so
        // listing then asked for "/dav/dav" and answered 404 — "connect works,
        // album does not open". The folder has always been share.path itself,
        // so fold it back; new albums store browseRoot() from the start.
        val fixed = stored.map { a ->
            val root = a.share.browseRoot()
            if (a.remotePath == root) a else a.copy(remotePath = root)
        }
        if (fixed != stored) Preferences.savePhotoAlbums(ctx, fixed)
        return fixed
    }

    fun updatePhotoAlbumEnabled(v: Boolean) {
        photoAlbumEnabled = v
        Preferences.setPhotoAlbumEnabled(getApplication(), v)
        // With the switch off there is no cloud segment to go back to, so a
        // pane that was sitting on it would be stranded.
        if (!v) {
            closePhotoAlbum()
            if (imageMode == ImageMode.CLOUD) updateImageMode(ImageMode.ALBUMS)
        } else {
            loadPhotoAlbumCovers()
        }
    }

    fun addPhotoHiddenDir(path: String) {
        val p = path.trim().trimEnd('/')
        if (p.isEmpty()) return
        if (photoHiddenDirs.any { p == it || p.startsWith("$it/") }) return
        photoHiddenDirs = photoHiddenDirs + p
        Preferences.setPhotoHiddenDirs(getApplication(), photoHiddenDirs)
        reloadCurrentImageCategory()
    }

    fun removePhotoHiddenDir(path: String) {
        if (photoHiddenDirs.none { it == path }) return
        photoHiddenDirs = photoHiddenDirs - path
        Preferences.setPhotoHiddenDirs(getApplication(), photoHiddenDirs)
        reloadCurrentImageCategory()
    }

    fun addPhotoExcludedDir(path: String) {
        val p = path.trim().trimEnd('/')
        if (p.isEmpty()) return
        if (photoExcludedDirs.any { p == it || p.startsWith("$it/") }) return
        photoExcludedDirs = photoExcludedDirs + p
        Preferences.setPhotoExcludedDirs(getApplication(), photoExcludedDirs)
        val ctx = getApplication<Application>()
        // Purge what is already indexed under it: without this the folder keeps
        // showing up until the next full scan — "I excluded it but it is still
        // there" is the failure mode this function exists to prevent.
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                FileIndexDb.remove(ctx, p)
                TextIndexDb.deleteUnder(ctx, p)
            }
            reloadCurrentImageCategory()
            invalidateCategoryUsage()
        }
    }

    fun removePhotoExcludedDir(path: String) {
        if (photoExcludedDirs.none { it == path }) return
        photoExcludedDirs = photoExcludedDirs - path
        Preferences.setPhotoExcludedDirs(getApplication(), photoExcludedDirs)
        // Its rows were deleted when it was excluded, so the folder only comes
        // back after a rescan — the settings page offers that button.
        reloadCurrentImageCategory()
    }

    /** Re-runs the Image query after a hidden/excluded change, if it is open. */
    private fun reloadCurrentImageCategory() {
        if (currentCategory != FileCategory.IMAGE) return
        val seq = ++categoryLoadSeq
        categoryLoading = true
        val hidden = photoHiddenDirs
        reloadPhotoTimeline()
        // Inside an album the grid reads its own list, so it has to be redone
        // too — otherwise the picture from the folder just hidden stayed on
        // screen until the user walked out and back in.
        categoryFolder?.let { loadFolderFiles(it) }
        viewModelScope.launch {
            val items = withContext(Dispatchers.IO) {
                applyHiddenFilter(queryCategory(FileCategory.IMAGE), hidden)
            }
            if (seq != categoryLoadSeq) return@launch
            categoryLoading = false
            categoryResults = items
            categorySelected = emptySet()
        }
    }

    /** Drops the files that live in a hidden folder (Image category only). */
    private fun applyHiddenFilter(items: List<FileItem>, hidden: List<String>): List<FileItem> {
        if (hidden.isEmpty()) return items
        return items.filter { item ->
            hidden.none { h -> item.path == h || item.path.startsWith("$h/") }
        }
    }

    // ---- Network albums (own pages: list = tab 12, album = tab 13) ----

    var photoAlbumOpen by mutableStateOf<NetFavorite?>(null)
        private set

    var photoAlbumEntries by mutableStateOf(listOf<NetEntry>())
        private set

    /** True only when there is nothing to show yet; a cached list paints at once. */
    var photoAlbumLoading by mutableStateOf(false)
        private set

    /** Background refresh of a list that is already on screen. */
    var photoAlbumRefreshing by mutableStateOf(false)
        private set

    var photoAlbumError by mutableStateOf(false)
        private set

    /** The cached list is shown but the refresh failed (offline, auth...). */
    var photoAlbumStaleError by mutableStateOf(false)
        private set

    /**
     * Last listed contents per album (memory first, then disk). Re-opening an
     * album paints from here immediately and refreshes behind it; the
     * thumbnails themselves come from the on-disk Coil cache (see
     * RemoteAlbumThumbs).
     */
    private val albumLists = HashMap<String, List<NetEntry>>()

    /** Memory cache, falling back to the listing saved on disk. */
    private fun cachedAlbumList(key: String): List<NetEntry>? {
        albumLists[key]?.let { return it }
        val stored = AlbumListStore.load(getApplication(), key)
        if (stored.isEmpty()) return null
        albumLists[key] = stored
        return stored
    }

    // ---- Cloud album covers ----

    /**
     * One cover image per album, keyed by album.
     *
     * The grid used to show the protocol icon instead, on the theory that a
     * cover costs a full-size original over SMB. It does not: the cover is a
     * 256 dp thumbnail fetched through the same proxy and cached in the same
     * 200 MB disk cache as the album grid, so the first visit costs one
     * listing plus one range request, and every visit after that is free.
     */
    var photoAlbumCovers by mutableStateOf<Map<String, NetEntry>>(emptyMap())
        private set

    /**
     * Image count of the folder the cover came from, so the album card can
     * read like a local one ("1,284 个文件") instead of printing a URL. The
     * count falls out of the listing that already had to be made for the cover
     * — no extra request.
     */
    var photoAlbumCounts by mutableStateOf<Map<String, Int>>(emptyMap())
        private set

    var photoAlbumCoversLoading by mutableStateOf(false)
        private set

    /** Albums whose folder held no image; not retried without a refresh. */
    private val coverMisses = HashSet<String>()

    private var coverJob: Job? = null

    /** At most this many album folders are probed for a cover. */
    private val coverDirBudget = 3

    /**
     * Resolves missing covers in the background, three albums at a time.
     *
     * Called when the cloud pane appears and after the album list changes.
     * Albums that already have a cover, or that were found empty, are skipped
     * unless [force] — the cloud pane's refresh button passes true.
     */
    fun loadPhotoAlbumCovers(force: Boolean = false) {
        val albums = photoAlbums
        if (albums.isEmpty()) {
            photoAlbumCovers = emptyMap()
            photoAlbumCounts = emptyMap()
            return
        }
        if (coverJob?.isActive == true) return
        val pending = albums.filter { a ->
            force || (photoAlbumCovers[a.key] == null && a.key !in coverMisses)
        }
        if (pending.isEmpty()) return
        photoAlbumCoversLoading = true
        coverJob = viewModelScope.launch {
            // Listings already in memory are read on the main thread: the map
            // behind them is not a concurrent one.
            val cachedByKey = pending.associate { a ->
                a.key to albumLists[listKey(a.key, a.remotePath)]
            }
            val sem = Semaphore(3)
            val found = coroutineScope {
                pending.map { album ->
                    async {
                        sem.withPermit {
                            val pick = withContext(Dispatchers.IO) {
                                runCatching { findAlbumCover(album, cachedByKey[album.key]) }
                                    .getOrNull()
                            }
                            album.key to (pick ?: CoverPick(null, 0))
                        }
                    }
                }.awaitAll()
            }
            val merged = HashMap(photoAlbumCovers)
            val counts = HashMap(photoAlbumCounts)
            for ((key, pick) in found) {
                if (pick.entry != null) {
                    merged[key] = pick.entry
                    counts[key] = pick.count
                    coverMisses.remove(key)
                } else {
                    coverMisses.add(key)
                }
            }
            photoAlbumCovers = merged
            photoAlbumCounts = counts
            photoAlbumCoversLoading = false
        }
    }

    /** Cover plus the number of images in the folder that cover came from. */
    private class CoverPick(val entry: NetEntry?, val count: Int)

    /**
     * First image of an album: its own folder if it holds pictures, else the
     * first image of one of its first few sub-folders (a photo root is usually
     * year/month folders rather than loose files). Never deeper than that.
     */
    private fun findAlbumCover(album: NetFavorite, cached: List<NetEntry>?): CoverPick {
        val root = album.remotePath
        val imagesOf: (List<NetEntry>) -> List<NetEntry> = { list ->
            list.filter { !it.isDir && it.mime.startsWith("image") }
        }
        cached?.let { list ->
            val images = imagesOf(list)
            if (images.isNotEmpty()) {
                return CoverPick(images.minByOrNull { it.name.lowercase() }, images.size)
            }
        }
        val rootList = runCatching { NetClient.list(album.share, root) }.getOrNull()
            ?: return CoverPick(null, 0)
        val rootImages = imagesOf(rootList)
        if (rootImages.isNotEmpty()) {
            return CoverPick(rootImages.minByOrNull { it.name.lowercase() }, rootImages.size)
        }
        val dirs = rootList.filter { it.isDir }
            .sortedBy { it.name.lowercase() }
            .take(coverDirBudget)
        for (dir in dirs) {
            val sub = runCatching { NetClient.list(album.share, dir.path) }.getOrNull() ?: continue
            val images = imagesOf(sub)
            if (images.isNotEmpty()) {
                return CoverPick(images.minByOrNull { it.name.lowercase() }, images.size)
            }
        }
        return CoverPick(null, 0)
    }

    fun addPhotoAlbum(share: NetShare, name: String) {
        // The album *is* the share's own folder: path is already folded into
        // the client base (see NetShare.browseRoot), so remotePath stays "/"
        // and there is no second copy of the path to get wrong.
        val album = NetFavorite(
            share = share.copy(id = AlbumIdentity.of(share)),
            remotePath = share.browseRoot(),
            name = name.trim().ifEmpty { share.path.substringAfterLast('/').ifEmpty { share.name } },
            isDir = true,
        )
        // Adding the same server+folder twice would show two identical cards.
        photoAlbums = (photoAlbums.filterNot { it.key == album.key } + album)
            .sortedBy { it.name.lowercase() }
        Preferences.savePhotoAlbums(getApplication(), photoAlbums)
    }

    /** Replaces one album in place (edit: server, folder or name). */
    fun updatePhotoAlbum(album: NetFavorite, edited: NetFavorite) {
        val idx = photoAlbums.indexOfFirst { it.key == album.key }
        if (idx < 0) return
        val next = photoAlbums.toMutableList()
        next[idx] = edited
        photoAlbums = next.distinctBy { it.key }.sortedBy { it.name.lowercase() }
        Preferences.savePhotoAlbums(getApplication(), photoAlbums)
        // A different server/folder means the old listing no longer applies.
        if (album.key != edited.key) {
            albumLists.remove(album.key)
            AlbumListStore.remove(getApplication(), album.key)
            // The cover belongs to the old folder too.
            photoAlbumCovers = photoAlbumCovers - album.key
            photoAlbumCounts = photoAlbumCounts - album.key
            coverMisses.remove(album.key)
        }
        if (photoAlbumOpen?.key == album.key) {
            photoAlbumOpen = edited
            photoAlbumPath = edited.remotePath
            photoAlbumEntries = cachedAlbumList(edited.key) ?: emptyList()
            retryPhotoAlbum()
        }
    }

    fun removePhotoAlbum(album: NetFavorite) {
        if (photoAlbums.none { it.key == album.key }) return
        photoAlbums = photoAlbums.filterNot { it.key == album.key }
        Preferences.savePhotoAlbums(getApplication(), photoAlbums)
        albumLists.remove(album.key)
        AlbumListStore.remove(getApplication(), album.key)
        photoAlbumCovers = photoAlbumCovers - album.key
        photoAlbumCounts = photoAlbumCounts - album.key
        coverMisses.remove(album.key)
        if (photoAlbumOpen?.key == album.key) closePhotoAlbum()
    }

    /** Opens an album inside the cloud pane; it renders in place, no new page. */
    fun openPhotoAlbum(album: NetFavorite) {
        if (photoAlbumOpen?.key != album.key) {
            photoAlbumEntries = emptyList()
            photoAlbumDirs = emptyList()
            photoAlbumError = false
            photoAlbumStaleError = false
        }
        photoAlbumOpen = album
        // Always start at the album's own folder, never at a sub-folder left
        // over from the previous visit to a different album.
        photoAlbumPath = album.remotePath
        val cached = cachedAlbumList(listKey(album.key, photoAlbumPath))
        if (cached != null) photoAlbumEntries = cached
        photoAlbumLoading = cached == null
        photoAlbumRefreshing = cached != null
        loadPhotoAlbum(album, cached != null)
    }

    /** Descends into a sub-folder shown on the album page. */
    fun openPhotoAlbumDir(dir: NetEntry) {
        if (!dir.isDir) return
        photoAlbumGoTo(dir.path)
    }

    /**
     * Jumps to any folder of the open album — a crumb tap, a folder tile, or
     * one level up. An empty path means "leave the album" and go back to the
     * album list, which is what the first crumb does.
     */
    fun photoAlbumGoTo(path: String) {
        val album = photoAlbumOpen ?: return
        if (path.isEmpty()) {
            closePhotoAlbum()
            return
        }
        if (path == photoAlbumPath) return
        photoAlbumPath = path
        val cached = cachedAlbumList(listKey(album.key, path))
        photoAlbumEntries = cached ?: emptyList()
        photoAlbumDirs = emptyList()
        photoAlbumError = false
        photoAlbumStaleError = false
        photoAlbumLoading = cached == null
        photoAlbumRefreshing = false
        loadPhotoAlbum(album, cached != null)
    }

    /** Goes one folder up; at the album's own folder this does nothing. */
    fun photoAlbumUp() {
        val album = photoAlbumOpen ?: return
        val root = album.remotePath
        if (photoAlbumPath == root) return
        val parent = photoAlbumPath.trimEnd('/').substringBeforeLast('/', "/")
        // Never climb above the album: the folder above it is a different
        // place, not part of this album.
        photoAlbumGoTo(if (parent.length < root.length) root else parent)
    }

    /**
     * Trail shown above the album contents: cloud albums › album › sub-folder
     * … The first entry carries an empty path (back to the album list) and the
     * second one the album's own folder, so every level is one tap away and
     * there is no back arrow to hunt for.
     */
    val photoAlbumCrumbs: List<Pair<String, String>>
        get() {
            val album = photoAlbumOpen ?: return emptyList()
            val root = album.remotePath
            val out = ArrayList<Pair<String, String>>()
            out.add("" to "")
            out.add((album.name.ifEmpty { album.share.path }) to root)
            val sub = photoAlbumSubPath.trim('/')
            if (sub.isNotEmpty()) {
                var acc = root
                for (seg in sub.split('/')) {
                    acc = if (acc == "/") "/$seg" else "$acc/$seg"
                    out.add(seg to acc)
                }
            }
            return out
        }

    /** Listing cache key: an album is browsed folder by folder, not as one list. */
    private fun listKey(albumKey: String, path: String): String = "$albumKey|$path"

    /**
     * Lists one folder of an album. [keepVisible] means the cached listing is
     * already on screen, so a failure must not replace it with an error page.
     */
    private fun loadPhotoAlbum(album: NetFavorite, keepVisible: Boolean) {
        val path = photoAlbumPath
        val key = listKey(album.key, path)
        viewModelScope.launch {
            val list = withContext(Dispatchers.IO) {
                runCatching { NetClient.list(album.share, path) }.getOrNull()
            }
            // The user may have closed the album, opened another one, or walked
            // into a sub-folder while this request was in flight.
            if (photoAlbumOpen?.key != album.key || photoAlbumPath != path) return@launch
            photoAlbumLoading = false
            photoAlbumRefreshing = false
            if (list == null) {
                if (keepVisible) photoAlbumStaleError = true else photoAlbumError = true
                return@launch
            }
            val images = list
                .filter { !it.isDir && it.mime.startsWith("image") }
                .sortedBy { it.name.lowercase() }
            // Folders are not cached: they are one listing away and keeping
            // them would make an offline page claim folders that may be gone.
            photoAlbumDirs = list.filter { it.isDir }
                .sortedBy { it.name.lowercase() }
            albumLists[key] = images
            // Persisted so the page still opens (from the thumbnail cache)
            // when the share is offline or very slow.
            withContext(Dispatchers.IO) {
                AlbumListStore.save(getApplication(), key, images)
            }
            photoAlbumError = false
            photoAlbumStaleError = false
            photoAlbumEntries = images
        }
    }

    fun retryPhotoAlbum() {
        val album = photoAlbumOpen ?: return
        photoAlbumError = false
        photoAlbumStaleError = false
        photoAlbumRefreshing = true
        photoAlbumLoading = photoAlbumEntries.isEmpty() && photoAlbumDirs.isEmpty()
        loadPhotoAlbum(album, photoAlbumEntries.isNotEmpty() || photoAlbumDirs.isNotEmpty())
    }

    fun closePhotoAlbum() {
        photoAlbumOpen = null
        photoAlbumEntries = emptyList()
        photoAlbumDirs = emptyList()
        photoAlbumPath = "/"
        photoAlbumLoading = false
        photoAlbumRefreshing = false
        photoAlbumError = false
        photoAlbumStaleError = false
    }

    /** Opens one album image in the full-screen viewer, swiping through the album. */
    fun viewPhotoAlbumImage(entry: NetEntry) {
        val album = photoAlbumOpen ?: return
        val context = getApplication<Application>()
        val images = photoAlbumEntries
        val pos = images.indexOfFirst { it.path == entry.path }.coerceAtLeast(0)
        if (images.isEmpty()) return
        var minted: List<String> = emptyList()
        try {
            minted = images.map { NetStream.playUrl(album.share, it.path, it.mime, it.size) }
            context.startActivity(
                com.nextfile.manager.image.ImageViewerActivity.intent(
                    context,
                    minted,
                    pos,
                    images.map { it.name },
                    sizes = images.map { it.size }.toLongArray(),
                    modifieds = images.map { it.lastModified }.toLongArray(),
                )
            )
            // Handed over: the viewer releases them when it closes.
            minted = emptyList()
        } catch (e: Exception) {
            // The launch failed, so no viewer will release this album's tokens.
            minted.forEach { NetStream.releasePlayUrl(it) }
            emitMsg(R.string.msg_no_app)
        }
    }

    /** Rebuilds the file index on demand (needed after un-excluding a folder). */
    fun rebuildFileIndex() {
        if (indexRebuilding) return
        indexRebuilding = true
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                runCatching { FileIndexDb.rebuild(ctx) }
            }
            indexRebuilding = false
            invalidateCategoryUsage()
            reloadCurrentImageCategory()
            emitMsg(R.string.photo_rescan_done)
        }
    }

    var indexRebuilding by mutableStateOf(false)
        private set

    /** One day of photos: [dayStart] is local midnight, files newest first. */
    data class PhotoGroupInfo(val dayStart: Long, val files: List<FileItem>)

    // ---- Photo timeline: loaded by whole calendar days ----
    //
    // The timeline used to be regrouped from categoryResults, which the index
    // query caps at 600 rows (queryCategory). Two things went wrong past that
    // cap: every older day was missing from the scroll, and the *last* visible
    // day was cut in half, so its "N 张" reported a number smaller than the
    // folder really holds. Loading day by day fixes the count by construction —
    // a day is either fully loaded or not loaded at all — and keeps memory
    // bounded for libraries of tens of thousands of photos.
    private var photoDays: List<Long> = emptyList()
    private var photoDaysLoaded = 0
    private var photoSeq = 0

    var photoItems by mutableStateOf<List<FileItem>>(emptyList())
        private set
    var photoHasMore by mutableStateOf(false)
        private set
    var photoLoadingMore by mutableStateOf(false)
        private set

    /** Loaded images, grouped by calendar day (newest first). */
    val photoGroups: List<PhotoGroupInfo> by derivedStateOf {
        // Hidden folders are filtered here rather than at load time so hiding
        // or unhiding one updates the timeline (and its counts) immediately,
        // without another pass over the index.
        val source = if (photoFallback) categoryResults else photoItems
        groupPhotos(applyHiddenFilter(source, photoHiddenDirs))
    }

    /** True while the index has no rows yet, so the timeline falls back to
     *  whatever the category query returned (MediaStore / filesystem scan). */
    private var photoFallback by mutableStateOf(false)

    /** Flattened timeline used as the swipe list of the image viewer. */
    val photoFiles: List<FileItem> by derivedStateOf { photoGroups.flatMap { it.files } }

    /** (Re)loads the first page of the timeline: the newest [PHOTO_DAYS_PAGE] days. */
    fun reloadPhotoTimeline() {
        val seq = ++photoSeq
        photoDays = emptyList()
        photoDaysLoaded = 0
        photoItems = emptyList()
        photoFallback = false
        photoHasMore = false
        photoLoadingMore = true
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            val (ready, days) = withContext(Dispatchers.IO) {
                FileIndexDb.ensureReady(ctx)
                // Cold start rebuilds the index in the background; waiting a few
                // seconds beats showing an empty timeline until the tab is
                // reopened (same patience as loadCategoryUsage).
                var waited = 0
                while (!FileIndexDb.built && waited < 6000) {
                    Thread.sleep(300)
                    waited += 300
                }
                val ok = FileIndexDb.built && FileIndexDb.entryCount > 0
                ok to if (ok) {
                    // A photo taken since the last full scan has no row yet, so
                    // the timeline would open without it — the one complaint
                    // that re-querying the index can never fix on its own.
                    topUpFileIndex(ctx)
                    FileIndexDb.dayBuckets(ctx, listOf(FileType.IMAGE), PHOTO_DAYS_MAX)
                } else {
                    emptyList()
                }
            }
            if (seq != photoSeq) return@launch
            if (!ready) {
                // No index yet (first run, permission just granted): keep the
                // old behaviour — group whatever the category query found.
                photoFallback = true
                photoLoadingMore = false
                return@launch
            }
            photoDays = days
            val page = days.take(PHOTO_DAYS_PAGE)
            val items = withContext(Dispatchers.IO) { loadPhotoDays(ctx, page) }
            if (seq != photoSeq) return@launch
            photoDaysLoaded = page.size
            photoItems = items
            photoHasMore = days.size > page.size
            photoLoadingMore = false
        }
    }

    /** Appends the next page of days; called when the grid scrolls near the end. */
    fun loadMorePhotos() {
        if (photoLoadingMore || !photoHasMore) return
        val page = photoDays.drop(photoDaysLoaded).take(PHOTO_DAYS_PAGE)
        if (page.isEmpty()) {
            photoHasMore = false
            return
        }
        val seq = photoSeq
        photoLoadingMore = true
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            val items = withContext(Dispatchers.IO) { loadPhotoDays(ctx, page) }
            if (seq != photoSeq) return@launch
            photoDaysLoaded += page.size
            photoItems = photoItems + items
            photoHasMore = photoDaysLoaded < photoDays.size
            photoLoadingMore = false
        }
    }

    private fun loadPhotoDays(ctx: Application, days: List<Long>): List<FileItem> {
        if (days.isEmpty()) return emptyList()
        val out = ArrayList<FileItem>()
        val stale = ArrayList<String>()
        for (day in days) {
            val next = startOfLocalDay(day, plusDays = 1)
            // Index rows outlive the files. Another app can delete a photo and
            // the row stays until the next full rebuild (up to 12 h), so the
            // timeline kept a cell for a picture that is gone and painted an
            // empty placeholder in it. [splitMissing] prunes them and honours
            // the "folder is gone too" case, where the whole volume is merely
            // out of reach.
            val (alive, gone) = splitMissing(
                FileIndexDb.between(ctx, listOf(FileType.IMAGE), day, next)
            )
            out.addAll(alive)
            stale.addAll(gone)
        }
        if (stale.isNotEmpty()) purgeIndexed(ctx, stale)
        return out
    }

    private fun startOfLocalDay(ms: Long, plusDays: Int = 0): Long {
        val cal = java.util.Calendar.getInstance()
        cal.timeInMillis = ms
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
        cal.set(java.util.Calendar.MINUTE, 0)
        cal.set(java.util.Calendar.SECOND, 0)
        cal.set(java.util.Calendar.MILLISECOND, 0)
        if (plusDays != 0) cal.add(java.util.Calendar.DAY_OF_MONTH, plusDays)
        return cal.timeInMillis
    }

    private fun groupPhotos(items: List<FileItem>): List<PhotoGroupInfo> {
        val buckets = LinkedHashMap<Long, MutableList<FileItem>>()
        for (item in items) {
            if (item.isDir || item.type != FileType.IMAGE) continue
            buckets.getOrPut(startOfLocalDay(item.lastModified)) { ArrayList() }.add(item)
        }
        return buckets.entries
            .sortedByDescending { it.key }
            .map { e -> PhotoGroupInfo(e.key, e.value.sortedByDescending { it.lastModified }) }
    }

    /** Folders of the current category: (path, file count, newest file time).
     *  Sorted by the user's chosen field/direction.
     *
     *  Cached with derivedStateOf: this used to be a plain `get()` that regrouped
     *  and re-sorted up to 600 entries (with a File() allocation per entry) on
     *  *every* read — and the category screen reads it several times per
     *  recomposition, including once per list item. That recomputation was the
     *  main reason the category tab felt slow to open. */
    val categoryFolders: List<CategoryFolderInfo> by derivedStateOf {
        val infos = if (categoryFolderAgg.isNotEmpty()) {
            // Totals straight from SQL. Deriving them from `categoryResults`
            // meant an album with no file among the newest N simply did not
            // appear, and the counts shown were counts of that sample.
            categoryFolderAgg.map {
                CategoryFolderInfo(it.parent, it.count, it.lastModified, it.totalSize)
            }
        } else {
            // No index yet: group whatever the fallback query returned.
            val byParent = HashMap<String, MutableList<FileItem>>()
            for (item in categoryResults) {
                if (item.isDir) continue
                byParent.getOrPut(parentOfPath(item.path)) { ArrayList() }.add(item)
            }
            byParent.map { (p, list) ->
                CategoryFolderInfo(p, list.size, list.maxOf { it.lastModified })
            }
        }
        val sorted = when (categorySortField) {
            CategorySortField.NAME -> infos.sortedWith(
                compareBy({ p -> p.path.substringAfterLast('/').lowercase() }, { it.path })
            )
            CategorySortField.COUNT -> infos.sortedBy { it.count }
            CategorySortField.DATE -> infos.sortedBy { it.lastModified }
        }
        if (categorySortDesc) sorted.asReversed() else sorted
    }

    /** Album cover per folder (first entry wins), computed once per result set. */
    private val coversByFolder: Map<String, String> by derivedStateOf {
        val map = HashMap<String, String>()
        for (item in categoryResults) {
            if (item.isDir) continue
            map.putIfAbsent(parentOfPath(item.path), item.path)
        }
        map
    }

    /** Newest file per folder, straight from the folder aggregate. */
    private val aggCovers: Map<String, String> by derivedStateOf {
        val m = HashMap<String, String>()
        for (a in categoryFolderAgg) if (a.cover.isNotEmpty()) m[a.parent] = a.cover
        m
    }

    /** First image inside the album folder, used as the album cover. */
    fun albumCover(path: String): String? = aggCovers[path] ?: coversByFolder[path]

    // ---- Category formats (ebooks & code) ----
    //
    // Two categories group by format instead of by folder:
    //
    //  * ebooks — an EPUB library and a PDF library are different things, and
    //    the folder tree of a real library is usually one flat download dir;
    //  * code — a source tree is far easier to read as "how many .kt, how many
    //    .java" than as a flat list of 600 files across 70 extensions.
    //
    // Both use the same state and the same UI; only the order list differs.

    /** Formats shown in the ebook list, in this order; anything else goes last. */
    private val ebookExtOrder = listOf("epub", "pdf", "mobi", "azw3", "azw", "fb2", "djvu")

    /**
     * Display order for the code list: common formats first, then the long tail
     * alphabetically. Only formats that actually have files are shown, so this
     * mostly decides the top of a short list — and, being fixed, it cannot
     * reshuffle itself when a single file is added.
     */
    private val codeExtOrder = listOf(
        "kt", "kts", "java", "gradle", "xml", "json", "py", "js", "mjs", "jsx",
        "tsx", "vue", "svelte", "html", "htm", "css", "scss", "less", "c", "h",
        "cpp", "hpp", "cc", "cs", "go", "rs", "swift", "dart", "lua", "sh",
        "bash", "bat", "ps1", "sql", "php", "rb", "yml", "yaml", "toml", "ini",
        "cfg", "conf", "properties", "proto", "graphql", "mk", "cmake", "tex",
        "ipynb",
    )

    data class CategoryFormatInfo(val ext: String, val count: Int, val size: Long, val newest: Long)

    /** Selected format inside the current category (null = show the format list). */
    var categoryFormat by mutableStateOf<String?>(null)
        private set

    /** True for the categories whose first level is a format list. */
    fun groupsByFormat(cat: FileCategory?): Boolean =
        cat == FileCategory.EBOOK || cat == FileCategory.CODE

    /** Fixed display order for [currentCategory]; empty = sort by count then ext. */
    private val formatOrder: List<String>
        get() = when (currentCategory) {
            FileCategory.EBOOK -> ebookExtOrder
            FileCategory.CODE -> codeExtOrder
            else -> emptyList()
        }

    /** Distinct formats of the current category results, in [formatOrder]. */
    val categoryFormats: List<CategoryFormatInfo> by derivedStateOf {
        val counts = HashMap<String, Int>()
        val sizes = HashMap<String, Long>()
        val newest = HashMap<String, Long>()
        for (item in categoryResults) {
            if (item.isDir) continue
            val ext = item.ext.ifEmpty { "other" }
            counts[ext] = (counts[ext] ?: 0) + 1
            sizes[ext] = (sizes[ext] ?: 0L) + item.size
            if (item.lastModified > (newest[ext] ?: 0L)) newest[ext] = item.lastModified
        }
        val order = formatOrder
        counts.map { (ext, n) ->
            CategoryFormatInfo(ext, n, sizes[ext] ?: 0L, newest[ext] ?: 0L)
        }.sortedWith(
            // Fixed order (EPUB, PDF, MOBI ... / KT, JAVA, PY ...) rather than the
            // newest-first folder sort: a format list is a small, stable set, and
            // rows that jump around when a file is added read as a glitch.
            compareBy(
                {
                    val i = order.indexOf(it.ext)
                    if (i < 0) Int.MAX_VALUE else i
                },
                { -it.count },
                { it.ext },
            )
        )
    }

    fun openCategoryFormat(ext: String) {
        categoryFormat = ext
        categorySelected = emptySet()
    }

    fun closeCategoryFormat() {
        categoryFormat = null
        categorySelected = emptySet()
    }

    // ---- Category sizes ----

    /** Total bytes per category, shown at the end of each category row. */
    var categoryUsage by mutableStateOf<Map<FileCategory, Long>>(emptyMap())
        private set

    private var usageLoading = false
    private var usageRefreshQueued = false

    /**
     * Fills [categoryUsage] from the file index.
     *
     * Runs off the UI thread and is idempotent: the grid calls it on entry, and
     * a second call while data is already there is a no-op. When the index is
     * still being built it waits for it (bounded), otherwise the first screen
     * after a cold start would show 0 B everywhere.
     */
    fun loadCategoryUsage() {
        if (usageLoading || categoryUsage.isNotEmpty()) return
        usageLoading = true
        viewModelScope.launch {
            val map = withContext(Dispatchers.IO) {
                val ctx = getApplication<Application>()
                FileIndexDb.ensureReady(ctx)
                // A cold start rebuilds the index in the background; give it a
                // few seconds before reporting zeros.
                var waited = 0
                while (!FileIndexDb.built && waited < 6000) {
                    Thread.sleep(300)
                    waited += 300
                }
                val byType = FileIndexDb.usageByType(ctx)
                buildMap {
                    // No RECENT entry on purpose: it is a cross-category list of
                    // recent files, not a slice of the disk, so it has no size.
                    put(FileCategory.IMAGE, byType["image"] ?: 0L)
                    put(FileCategory.AUDIO, byType["audio"] ?: 0L)
                    put(FileCategory.VIDEO, byType["video"] ?: 0L)
                    // The document category lists DOCUMENT + TEXT, so it counts both.
                    put(
                        FileCategory.DOCUMENT,
                        (byType["document"] ?: 0L) + (byType["text"] ?: 0L),
                    )
                    put(FileCategory.EBOOK, FileIndexDb.usageForExts(ctx, ebookExtOrder.toSet()))
                    put(FileCategory.CODE, byType["code"] ?: 0L)
                    put(FileCategory.ARCHIVE, byType["archive"] ?: 0L)
                    put(FileCategory.APK, byType["apk"] ?: 0L)
                }
            }
            categoryUsage = map
            usageLoading = false
            // After the 1.33.2 type change the first pass can run while the
            // background re-scan is still rewriting `type` column values, which
            // would leave the new 代码 row reading 0 B until the next launch.
            // One follow-up pass when the scan lands fixes it without polling
            // forever.
            if (FileIndexDb.building && !usageRefreshQueued) {
                usageRefreshQueued = true
                launch {
                    withContext(Dispatchers.IO) {
                        var waited = 0
                        while (FileIndexDb.building && waited < 20_000) {
                            Thread.sleep(500)
                            waited += 500
                        }
                    }
                    usageRefreshQueued = false
                    if (!FileIndexDb.building) invalidateCategoryUsage()
                }
            }
        }
    }

    /** Recomputes the category sizes after files were deleted or moved. */
    fun invalidateCategoryUsage() {
        categoryUsage = emptyMap()
        usageLoading = false
        loadCategoryUsage()
        // The folder grid has its own totals now, so it does not come along with
        // `categoryResults`. Without this a deleted or renamed file left its
        // album count — and the cover, which points at the file that is gone —
        // exactly as they were.
        refreshCategoryFolders()
    }

    /** Recomputes per-folder totals for the category currently open, if any. */
    private fun refreshCategoryFolders() {
        val cat = currentCategory ?: return
        val hidden = photoHiddenDirs
        val seq = categoryLoadSeq
        viewModelScope.launch {
            val folders = withContext(Dispatchers.IO) {
                queryFoldersFor(cat).filter { f ->
                    cat != FileCategory.IMAGE ||
                        hidden.none { h -> f.parent == h || f.parent.startsWith("$h/") }
                }
            }
            if (seq != categoryLoadSeq || cat != currentCategory) return@launch
            categoryFolderAgg = folders
        }
    }

    /** Folders of the current category's files: (parent path, file count), sorted by path. */
    fun openCategoryFolder(path: String) {
        categoryFolder = path
        categorySelected = emptySet()
        loadFolderFiles(path)
    }

    fun closeCategoryFolder() {
        categoryFolder = null
        categorySelected = emptySet()
        resetFolderFiles()
    }

    fun openCategory(cat: FileCategory) {
        currentCategory = cat
        categoryResults = emptyList()
        categoryFolderAgg = emptyList()
        categoryTruncated = false
        categoryFolder = null
        categoryFormat = null
        categorySelected = emptySet()
        resetFolderFiles()
        // The photo timeline is paged separately (whole days, see
        // reloadPhotoTimeline); open it together with the category so the
        // timeline is already populated when the tab renders.
        if (cat == FileCategory.IMAGE) reloadPhotoTimeline()
        loadCategoryList(cat, loading = true)
    }

    /**
     * Re-reads the open category from the index.
     *
     * The category tab is rebuilt from scratch on every visit but the data it
     * reads lives in the ViewModel, so coming back to it showed the library as
     * it was when the category was first opened — a photo taken in between was
     * simply not there. Called when the tab is entered again.
     */
    fun refreshCurrentCategory() {
        val cat = currentCategory ?: return
        loadCategoryList(cat, loading = false)
        // The drill-down has its own query, so it needs its own refresh; a
        // folder list rebuilt underneath the user must not throw them out.
        categoryFolder?.let { loadFolderFiles(it) }
    }

    /**
     * Loads the flat list of [cat] plus its per-folder totals.
     *
     * Both come from the index, and the index is brought up to date first: a
     * file written after the last full scan has no row, so re-querying alone
     * could never surface it.
     */
    private fun loadCategoryList(cat: FileCategory, loading: Boolean) {
        val seq = ++categoryLoadSeq
        if (loading) categoryLoading = true
        val hidden = photoHiddenDirs
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            var truncated = false
            val (items, folders, added) = withContext(Dispatchers.IO) {
                val added = topUpFileIndex(ctx)
                val all = queryCategory(cat)
                // Hidden folders only concern the Image category; exclusion is
                // handled by the index itself (see FileIndexDb.scanAll).
                val shown = if (cat == FileCategory.IMAGE) applyHiddenFilter(all, hidden) else all
                truncated = shown.size >= CATEGORY_LIMIT
                // Index rows outlive their files: another app deletes a photo
                // and the row stays until the next rebuild (up to 12 h). The
                // grid painted an empty cell for every such row, and the folder
                // aggregate picked a dead path as the album cover — which is why
                // both the pictures and the album cards came out blank.
                //
                // Dropping the rows has to happen *before* the aggregate is
                // queried: its cover and count are read straight from the index,
                // so purging afterwards would leave both wrong for this pass.
                val (alive, stale) = splitMissing(shown)
                if (stale.isNotEmpty()) purgeIndexed(ctx, stale)
                // Folder totals get their own GROUP BY query, filtered by the
                // same hidden list so an album the user hid does not reappear in
                // the grid as a folder card.
                val agg = queryFoldersFor(cat).filter { f ->
                    cat != FileCategory.IMAGE ||
                        hidden.none { h -> f.parent == h || f.parent.startsWith("$h/") }
                }
                Triple(alive, agg, added)
            }
            // A newer category opened meanwhile: drop the stale result so the
            // category page never shows the previous category's files.
            if (seq != categoryLoadSeq) return@launch
            categoryLoading = false
            categoryResults = items
            categoryFolderAgg = folders
            categoryTruncated = truncated
            // Only when the sync actually found something: the timeline is
            // paged, and reloading it unconditionally would reset the scroll
            // position on every tab switch.
            if (added > 0 && !loading && cat == FileCategory.IMAGE) reloadPhotoTimeline()
        }
    }

    // ---- Files inside one category folder (album / folder drill-down) ----
    //
    // This used to be a filter over [categoryResults], which is capped at
    // [CATEGORY_LIMIT] rows device-wide: one large album could only show the
    // part of itself that fell inside that cap, so an 881-photo camera roll
    // ended silently a few hundred pictures in. One query per folder has its
    // own, much larger cap and is cheaper than scanning the category list.
    var folderFiles by mutableStateOf(listOf<FileItem>())
        private set
    var folderLoading by mutableStateOf(false)
        private set
    /** True when [folderFiles] hit [FOLDER_FILE_LIMIT]. */
    var folderTruncated by mutableStateOf(false)
        private set
    private var folderSeq = 0

    private fun resetFolderFiles() {
        folderSeq++
        folderFiles = emptyList()
        folderLoading = false
        folderTruncated = false
    }

    private fun loadFolderFiles(path: String) {
        val cat = currentCategory ?: return
        val seq = ++folderSeq
        folderLoading = true
        val hidden = photoHiddenDirs
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            var truncated = false
            val items = withContext(Dispatchers.IO) {
                // Same top-up as the category list, for two reasons. Opening a
                // folder goes straight to this query without the list being
                // reloaded, and when both *are* reloaded (`refreshCurrentCategory`)
                // they run concurrently — the list would do the MediaStore pass
                // while this query ran beside it and missed the rows it was
                // about to write. The gate inside is 20 s, so a folder opened
                // shortly after a refresh costs nothing, and the lock makes it
                // wait for an in-flight pass instead of reading past it.
                topUpFileIndex(ctx)
                val raw = queryFolderFiles(cat, path)
                truncated = raw.size >= FOLDER_FILE_LIMIT
                val shown = if (cat == FileCategory.IMAGE) applyHiddenFilter(raw, hidden) else raw
                val (alive, stale) = splitMissing(shown)
                if (stale.isNotEmpty()) purgeIndexed(ctx, stale)
                alive
            }
            if (seq != folderSeq || categoryFolder != path) return@launch
            folderLoading = false
            folderFiles = items
            folderTruncated = truncated
        }
    }

    /** Files directly inside one folder of [cat], from the index. */
    private fun queryFolderFiles(cat: FileCategory, parent: String): List<FileItem> {
        val ctx = getApplication<Application>()
        if (!FileIndexDb.built || FileIndexDb.entryCount == 0) {
            // No index yet: the category list is all there is.
            return categoryResults.filter { !it.isDir && parentOfPath(it.path) == parent }
        }
        return when (cat) {
            FileCategory.RECENT -> categoryResults
                .filter { !it.isDir && parentOfPath(it.path) == parent }
            FileCategory.IMAGE ->
                FileIndexDb.queryParent(ctx, parent, listOf(FileType.IMAGE), max = FOLDER_FILE_LIMIT)
            FileCategory.AUDIO ->
                FileIndexDb.queryParent(ctx, parent, listOf(FileType.AUDIO), max = FOLDER_FILE_LIMIT)
            FileCategory.VIDEO ->
                FileIndexDb.queryParent(ctx, parent, listOf(FileType.VIDEO), max = FOLDER_FILE_LIMIT)
            FileCategory.DOCUMENT -> FileIndexDb.queryParent(
                ctx, parent, listOf(FileType.DOCUMENT, FileType.TEXT), max = FOLDER_FILE_LIMIT,
            )
            FileCategory.CODE ->
                FileIndexDb.queryParent(ctx, parent, listOf(FileType.CODE), max = FOLDER_FILE_LIMIT)
            FileCategory.EBOOK -> FileIndexDb.queryParent(
                ctx, parent, exts = ebookExtOrder.toSet(), max = FOLDER_FILE_LIMIT,
            )
            FileCategory.ARCHIVE ->
                FileIndexDb.queryParent(ctx, parent, listOf(FileType.ARCHIVE), max = FOLDER_FILE_LIMIT)
            FileCategory.APK ->
                FileIndexDb.queryParent(ctx, parent, listOf(FileType.APK), max = FOLDER_FILE_LIMIT)
        }
    }

    /**
     * Splits [items] into the ones still on disk and the paths whose index row
     * outlived them.
     *
     * A row is only declared stale while its *folder* still exists: an ejected
     * card or an unmounted volume makes every path under it report missing, and
     * dropping a whole category there would be far worse than showing empty
     * cells until the volume comes back.
     *
     * One directory listing per folder (not one stat per row), on a worker
     * thread, next to decoding a thumbnail.
     */
    private fun splitMissing(items: List<FileItem>): Pair<List<FileItem>, List<String>> {
        if (items.isEmpty()) return items to emptyList()
        val alive = ArrayList<FileItem>(items.size)
        val stale = ArrayList<String>()
        // One directory listing per folder instead of one stat per file. A
        // category capped at 2000 rows usually lives in a few dozen folders, and
        // listFiles() answers both "does the file exist" and "is the folder
        // still there" (null = gone/unreadable) — the old per-file File.exists()
        // walked the same directories 2000 times and was most of the wait on
        // opening the tab.
        val listed = HashMap<String, Set<String>?>(16)
        for (item in items) {
            if (item.isDir) {
                alive.add(item)
                continue
            }
            val parent = parentOfPath(item.path)
            // containsKey, not getOrPut: an unreadable folder caches as null and
            // getOrPut treats a null value as "absent", so it would list the same
            // dead folder again for every file in it.
            val names = if (listed.containsKey(parent)) {
                listed[parent]
            } else {
                val v = try {
                    File(parent).list()?.toHashSet()
                } catch (_: Exception) {
                    null
                }
                listed[parent] = v
                v
            }
            when {
                // Unreadable/absent folder: keep the row, exactly as before. An
                // ejected card must not erase a whole category from the index.
                names == null -> alive.add(item)
                item.name in names -> alive.add(item)
                else -> stale.add(item.path)
            }
        }
        return alive to stale
    }

    fun closeCategory() {
        currentCategory = null
        categoryResults = emptyList()
        categoryFolderAgg = emptyList()
        categoryTruncated = false
        categorySelected = emptySet()
        categoryFolder = null
        categoryFormat = null
        resetFolderFiles()
        // Drop the paged timeline too: keeping it would show the previous
        // category's days (and their counts) the next time images are opened
        // before the first query returns.
        photoSeq++
        photoItems = emptyList()
        photoDays = emptyList()
        photoDaysLoaded = 0
        photoFallback = false
        photoHasMore = false
        photoLoadingMore = false
        // Leaving the category also leaves any cloud album it was showing, so
        // re-entering starts at the album list instead of resuming a folder
        // the user believed they had walked out of.
        if (photoAlbumOpen != null) closePhotoAlbum()
    }

    // ---- Category selection (multi-select + actions) ----
    var categorySelected by mutableStateOf(setOf<String>())
        private set
    var categoryDeleteConfirm by mutableStateOf(false)

    // ---- Recycle bin switch ----
    var recycleBinEnabled by mutableStateOf(Preferences.recycleBinEnabled(getApplication()))
        private set

    fun updateRecycleBinEnabled(v: Boolean) {
        recycleBinEnabled = v
        Preferences.setRecycleBinEnabled(getApplication(), v)
    }

    // ---- Security (fingerprint lock) ----
    //
    // The switch is the only writer: the lock screen reads the preference
    // directly, so a value changed by an imported backup still applies on the
    // next launch without a ViewModel round-trip.

    var fingerprintLock by mutableStateOf(Preferences.fingerprintLock(getApplication()))
        private set

    fun updateFingerprintLock(v: Boolean) {
        fingerprintLock = v
        Preferences.setFingerprintLock(getApplication(), v)
        if (v) com.nextfile.manager.security.AppLock.onEnabled()
        else com.nextfile.manager.security.AppLock.onDisabled()
    }

    // ---- Settings backup (export / import) ----
    //
    // The export/import itself runs on an IO thread; the composable only drives
    // the two dialogs (passphrase for export, passphrase for an encrypted
    // backup) and the SAF file picker.

    var configBusy by mutableStateOf(false)
        private set

    /** Set when an import is blocked on a passphrase (backup has sealed passwords). */
    var importPassOpen by mutableStateOf(false)
        private set

    private var pendingImportUri: Uri? = null

    /** Stored so the passphrase dialog can show what is being imported. */
    var pendingImportPeek by mutableStateOf<ConfigBackup.Peek?>(null)
        private set

    fun exportConfig(uri: Uri, passphrase: String) {
        if (configBusy) return
        configBusy = true
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) {
                ConfigBackup.export(getApplication(), uri, passphrase)
            }
            configBusy = false
            val ctx = getApplication<Application>()
            _messages.emit(
                when {
                    res == null -> ctx.getString(R.string.backup_export_fail)
                    res.passwords > 0 -> ctx.getString(
                        R.string.backup_export_ok, res.prefCount, res.passwords,
                    )
                    res.plainPasswords > 0 -> ctx.getString(
                        R.string.backup_export_ok_plain, res.prefCount, res.plainPasswords,
                    )
                    else -> ctx.getString(R.string.backup_export_ok_nopass, res.prefCount)
                }
            )
        }
    }

    /** First step of an import: read the header, then ask for a passphrase only if needed. */
    fun beginImport(uri: Uri) {
        if (configBusy) return
        configBusy = true
        viewModelScope.launch {
            val peek = withContext(Dispatchers.IO) {
                runCatching { ConfigBackup.peek(getApplication(), uri) }.getOrNull()
            }
            configBusy = false
            val ctx = getApplication<Application>()
            if (peek == null) {
                _messages.emit(ctx.getString(R.string.backup_invalid))
                return@launch
            }
            if (peek.sealedPasswords > 0) {
                pendingImportUri = uri
                pendingImportPeek = peek
                importPassOpen = true
            } else {
                applyImport(uri, "")
            }
        }
    }

    fun dismissImportPass() {
        importPassOpen = false
        pendingImportUri = null
        pendingImportPeek = null
    }

    fun confirmImport(passphrase: String) {
        val uri = pendingImportUri
        val peek = pendingImportPeek
        importPassOpen = false
        pendingImportUri = null
        pendingImportPeek = null
        if (uri != null) applyImport(uri, passphrase, peek)
    }

    /** Result of one import attempt, kept separate from a generic failure. */
    private sealed interface ImportOutcome {
        data class Ok(val summary: ConfigBackup.Summary) : ImportOutcome
        data object WrongPass : ImportOutcome
        data object Failed : ImportOutcome
    }

    private fun applyImport(uri: Uri, passphrase: String, peek: ConfigBackup.Peek? = null) {
        if (configBusy) return
        configBusy = true
        viewModelScope.launch {
            val ctx = getApplication<Application>()
            val outcome = withContext(Dispatchers.IO) {
                try {
                    ImportOutcome.Ok(ConfigBackup.import(ctx, uri, passphrase))
                } catch (e: ConfigBackup.WrongPassphraseException) {
                    ImportOutcome.WrongPass
                } catch (e: Throwable) {
                    ImportOutcome.Failed
                }
            }
            configBusy = false
            when (outcome) {
                is ImportOutcome.WrongPass -> {
                    // Nothing was written. Keep the chosen file so the user can
                    // retype the passphrase instead of picking it again.
                    pendingImportUri = uri
                    pendingImportPeek = peek
                    importPassOpen = true
                    _messages.emit(ctx.getString(R.string.backup_pass_wrong))
                }
                is ImportOutcome.Failed ->
                    _messages.emit(ctx.getString(R.string.backup_import_fail))
                is ImportOutcome.Ok -> {
                    val res = outcome.summary
                    val oldLang = Preferences.language(ctx)
                    reloadFromPreferences()
                    // A restored backup may switch the app language. Applying it
                    // recreates the activities, so do it after the message is shown
                    // rather than leaving the UI in the old locale until restart.
                    if (Preferences.language(ctx) != oldLang) {
                        com.nextfile.manager.util.LocaleManager.applyAppLocale(
                            ctx, Preferences.language(ctx)
                        )
                    }
                    _messages.emit(
                        ctx.getString(
                            R.string.backup_import_ok,
                            res.prefCount,
                            res.shareCount,
                            res.passwords,
                        )
                    )
                }
            }
        }
    }

    /** Re-reads every setting that is mirrored in ViewModel state after a restore. */
    private fun reloadFromPreferences() {
        val ctx = getApplication<Application>()
        themeColor = Preferences.themeColor(ctx)
        themeMode = ThemeMode.fromKey(Preferences.themeMode(ctx))
        dualPane = Preferences.dualPane(ctx)
        dualPaneAllowed = Preferences.dualPaneAllowed(ctx)
        singlePaneSide = Preferences.singlePaneSide(ctx)
        openDirSide = Preferences.openDirSide(ctx)
        rememberLastPath = Preferences.rememberLastPath(ctx)
        recycleBinEnabled = Preferences.recycleBinEnabled(ctx)
        // An imported backup may flip the lock; keep the switch and the
        // process-wide gate in agreement instead of waiting for a restart.
        val lockNow = Preferences.fingerprintLock(ctx)
        fingerprintLock = lockNow
        if (lockNow) com.nextfile.manager.security.AppLock.onEnabled()
        else com.nextfile.manager.security.AppLock.onDisabled()
        showHidden = Preferences.showHidden(ctx)
        sortAsc = Preferences.sortAsc(ctx)
        viewMode = if (Preferences.viewMode(ctx) == "grid") ViewMode.GRID else ViewMode.LIST
        SortBy.entries.firstOrNull { it.key == Preferences.sortBy(ctx) }?.let { sortBy = it }
        netShares = Preferences.netShares(ctx)
        netFavorites = Preferences.netFavorites(ctx)
        favorites = Preferences.favorites(ctx)
        favoriteTags = Preferences.favoriteTags(ctx)
        searchHistory = Preferences.searchHistory(ctx)
        photoAlbumEnabled = Preferences.photoAlbumEnabled(ctx)
        photoHiddenDirs = Preferences.photoHiddenDirs(ctx)
        photoExcludedDirs = Preferences.photoExcludedDirs(ctx)
        imageMode = when (Preferences.imageMode(ctx)) {
            "albums" -> ImageMode.ALBUMS
            "cloud" -> ImageMode.CLOUD
            else -> ImageMode.PHOTOS
        }
        // A restored backup can leave "cloud" selected with the switch off,
        // which has no segment in the header to come back from.
        if (imageMode == ImageMode.CLOUD && !photoAlbumEnabled) imageMode = ImageMode.ALBUMS
        photoAlbums = loadPhotoAlbums()
        photoAlbumCovers = emptyMap()
        photoAlbumCounts = emptyMap()
        coverMisses.clear()
    }

    // ---- Clear app cache ----
    var cacheConfirm by mutableStateOf(false)
    var cacheClearing by mutableStateOf(false)
    fun clearCache() {
        cacheConfirm = false
        cacheClearing = true
        viewModelScope.launch {
            val freed = withContext(Dispatchers.IO) { doClearCache() }
            cacheClearing = false
            _messages.emit(
                getApplication<Application>().getString(R.string.cache_cleared, Formats.size(freed))
            )
        }
    }

    /** Deletes everything under cacheDir (Coil thumbs, player temp, etc.),
     *  keeping the cache root directory itself: deleting it would break
     *  Coil's disk-cache parent (no auto re-creation) and would make the
     *  next clear report 0 B. */
    private fun doClearCache(): Long {
        val cacheRoot = getApplication<Application>().cacheDir
        var freed = 0L
        fun walk(f: File) {
            if (f.isDirectory) f.listFiles()?.forEach { walk(it) } else freed += f.length()
        }
        fun del(f: File) {
            if (f.isDirectory) f.listFiles()?.forEach { del(it) }
            try { f.delete() } catch (_: Exception) {}
        }
        try {
            walk(cacheRoot)
            cacheRoot.listFiles()?.forEach { del(it) }
            cacheRoot.mkdirs()
        } catch (_: Exception) {}
        return freed
    }

    fun toggleCategorySelect(path: String) {
        categorySelected = if (path in categorySelected) categorySelected - path
        else categorySelected + path
    }

    fun clearCategorySelection() {
        categorySelected = emptySet()
    }

    /** [visible] = the rows the category page is showing right now. */
    fun selectAllCategory(visible: Collection<String>) {
        categorySelected = visible.toSet()
    }

    /** Inverts within the visible rows only — never reaches off-screen files. */
    fun selectInverseCategory(visible: Collection<String>) {
        val all = visible.toSet()
        categorySelected = all - categorySelected
    }

    /**
     * Delete from the category page: exactly one confirmation.
     *
     * It used to ask twice — first its own "delete N items?", then the recycle
     * bin dialog that offers "move to bin / delete permanently". The second is
     * the real decision, so the first only cost a tap and made it easy to lose
     * track of what was about to be deleted.
     */
    fun askCategoryDelete() {
        val paths = categorySelected.toList()
        if (paths.isEmpty()) return
        if (RecycleBin.enabled(getApplication())) {
            deleteAsk = DeleteAsk(paths, null)
        } else {
            // No bin: permanent, so it still needs one yes.
            categoryDeleteConfirm = true
        }
    }

    /** Executes the delete the confirmation dialog accepted (bin switched off). */
    fun deleteSelectedCategory() {
        val paths = categorySelected.toList()
        if (paths.isEmpty()) return
        categoryDeleteConfirm = false
        viewModelScope.launch {
            // Per-item: `all{}` stopped at the first failure, leaving the rest
            // on disk while the code below still removed every row from the
            // category list — the files "came back" on the next category open.
            val done = withContext(Dispatchers.IO) {
                paths.filter { FileUtils.deleteRecursive(File(it)) }
            }
            val ctx = getApplication<Application>()
            val gone = done.toHashSet()
            if (done.isNotEmpty()) {
                // This path never touched the index at all: the rows survived,
                // so the files came back the next time the category was opened.
                withContext(Dispatchers.IO) { purgeIndexed(ctx, done) }
                categoryResults = categoryResults.filterNot { it.path in gone }
                invalidateCategoryUsage()
            }
            // Only the paths that really went away leave the selection; a failed
            // item stays checked so it can be retried.
            categorySelected = categorySelected - gone
            forgetPaths(done)
            _messages.emit(
                getApplication<Application>().getString(
                    if (done.size == paths.size) R.string.msg_delete_success
                    else R.string.msg_delete_failed
                )
            )
        }
    }

    // ---- Recycle bin ----

    var recycleItems by mutableStateOf(listOf<RecycleBin.Item>())
        private set
    var recycleLoading by mutableStateOf(false)
        private set
    var recycleConfirmEmpty by mutableStateOf(false)
    var recycleConfirmPurge by mutableStateOf<String?>(null)
    /** Bin file names currently ticked in multi-select mode. */
    var recycleSelected by mutableStateOf(emptySet<String>())
        private set

    /** True while the checkboxes are shown; the toolbar switches to batch actions. */
    var recycleSelectMode by mutableStateOf(false)
        private set

    /** Names waiting for the "restore these?" confirmation (null = no dialog). */
    var recycleConfirmRestore by mutableStateOf<List<String>?>(null)

    fun enterRecycleSelect() {
        recycleSelectMode = true
    }

    fun exitRecycleSelect() {
        recycleSelectMode = false
        recycleSelected = emptySet()
    }

    fun toggleRecycleSelect(name: String) {
        recycleSelected =
            if (name in recycleSelected) recycleSelected - name else recycleSelected + name
    }

    /**
     * The select-all button is a toggle: one tap ticks every row in the bin, the
     * next clears the ticks again.
     *
     * It used to only ever select — the button then greyed itself out because
     * "selected < total" was false — so after ticking everything there was no
     * way back except leaving multi-select mode.
     */
    fun toggleSelectAllRecycle() {
        val all = recycleItems.mapTo(HashSet()) { it.name }
        recycleSelected = if (all.isNotEmpty() && recycleSelected.size >= all.size) {
            emptySet()
        } else {
            all
        }
    }

    private var recycleSeq = 0

    fun loadRecycleBin() {
        val seq = ++recycleSeq
        recycleLoading = true
        viewModelScope.launch {
            val items = withContext(Dispatchers.IO) {
                RecycleBin.purgeExpired()
                RecycleBin.list()
            }
            // Drop stale results if the bin was reopened meanwhile.
            if (seq != recycleSeq) return@launch
            recycleLoading = false
            recycleItems = items
            // Rows can vanish between two loads (expired, purged, restored);
            // a tick left on a gone row would ask to restore nothing.
            val alive = items.mapTo(HashSet()) { it.name }
            recycleSelected = recycleSelected.filterTo(HashSet()) { it in alive }
            if (recycleSelectMode && recycleSelected.isEmpty()) recycleSelectMode = false
        }
    }

    /**
     * Asks before restoring. One row, a multi-selection and the whole bin all
     * funnel through here, so no restore ever happens on a stray tap — and the
     * dialog can say how many items are at stake.
     */
    fun askRestoreRecycle(names: List<String>) {
        if (names.isEmpty()) return
        recycleConfirmRestore = names
    }

    /**
     * Restores the entries the user confirmed.
     *
     * The entry may come back under a different name (its original one taken
     * again), so the index is fed the path actually used, not the remembered
     * original. A restored file would otherwise sit in its folder but in no
     * category until the next full scan (up to 12 h).
     */
    fun restoreRecycleAll(names: List<String>) {
        if (names.isEmpty()) return
        recycleConfirmRestore = null
        viewModelScope.launch {
            val landed = ArrayList<String>(names.size)
            val done = ArrayList<String>(names.size)
            withContext(Dispatchers.IO) {
                for (n in names) {
                    val p = RecycleBin.restore(n) ?: continue
                    done.add(n)
                    landed.add(p)
                    val f = File(p)
                    if (f.exists()) FileIndexDb.putTree(getApplication(), f)
                }
            }
            if (landed.isNotEmpty()) invalidateCategoryUsage()
            // Only what actually left the bin drops out of the selection: a
            // failed row stays ticked, so retrying does not mean picking again.
            recycleSelected = recycleSelected - done.toSet()
            if (recycleSelected.isEmpty()) recycleSelectMode = false
            loadRecycleBin()
            val ctx = getApplication<Application>()
            _messages.emit(
                when {
                    done.isEmpty() -> ctx.getString(R.string.msg_restore_failed)
                    done.size == names.size -> ctx.getString(R.string.msg_restore_ok)
                    else -> ctx.getString(
                        R.string.msg_restore_partial,
                        done.size,
                        names.size - done.size,
                    )
                }
            )
        }
    }

    fun purgeRecycle(name: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { RecycleBin.purge(name) }
            recycleConfirmPurge = null
            loadRecycleBin()
        }
    }

    fun emptyRecycle() {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { RecycleBin.empty() }
            recycleConfirmEmpty = false
            loadRecycleBin()
            _messages.emit(
                getApplication<Application>().getString(
                    if (ok) R.string.msg_recycle_emptied else R.string.msg_operation_failed
                )
            )
        }
    }

    // ---- Local file search (file/folder name keyword, fast) ----
    var searchQuery by mutableStateOf("")
        private set
    var searchResults by mutableStateOf(listOf<FileItem>())
        private set
    var searchLoading by mutableStateOf(false)
        private set
    var searchDone by mutableStateOf(false)
        private set
    var searchHistory by mutableStateOf(Preferences.searchHistory(getApplication()))
        private set
    private var searchSeq = 0

    fun updateSearchQuery(q: String) {
        searchQuery = q
        if (q.isBlank()) {
            searchResults = emptyList()
            searchDone = false
            // Drop the in-flight search: its results are for the text that was
            // just cleared.
            searchSeq++
            searchLoading = false
            // The rows are gone from the screen, so their selection has to go
            // too — the bottom bar was still able to delete files nobody could
            // see any more.
            searchSelected = emptySet()
        }
    }

    /** The ✕ inside the name/search box: clears the text and the results. */
    fun clearSearchQuery() = updateSearchQuery("")

    /**
     * Type filter of the name search (see [SearchFilter]); 0 means "all".
     *
     * Kept here rather than in the screen because it is a query condition: the
     * index has to answer for the narrowed type, not the page be filtered after
     * it was cut at 400 rows.
     */
    var searchFilter by mutableStateOf(0)
        private set

    fun applySearchFilter(filter: Int) {
        if (searchFilter == filter) return
        searchFilter = filter
        if (searchQuery.isNotBlank()) {
            searchFiles()
        } else {
            clearSearchSelection()
        }
    }

    fun searchFiles() {
        val q = searchQuery.trim()
        if (q.isEmpty()) {
            searchResults = emptyList()
            searchDone = false
            return
        }
        val app = getApplication<Application>()
        Preferences.addSearchHistory(app, q)
        searchHistory = Preferences.searchHistory(app)
        val seq = ++searchSeq
        searchLoading = true
        // A new keyword invalidates the previous selection: those rows are
        // about to disappear, and acting on them (delete/send) would hit files
        // the user can no longer see.
        searchSelected = emptySet()
        searchResults = emptyList()
        searchDone = false
        viewModelScope.launch {
            val items = withContext(Dispatchers.IO) { doSearch(q) }
            // Drop stale results: a newer keyword superseded this search, so
            // the slow full-disk scan must not overwrite the newer hits.
            if (seq != searchSeq) return@launch
            searchLoading = false
            searchResults = items
            searchDone = true
        }
    }

    fun clearSearchHistory() {
        Preferences.clearSearchHistory(getApplication())
        searchHistory = emptyList()
    }

    // ---- Multi-select inside the search results ----
    //
    // The file page keeps its selection in PaneState. Search results are not a
    // pane — they have no folder, no history and no navigation — so they carry
    // their own sets, one per page, and the actions below are the same ones the
    // file page's selection bar offers.

    var searchSelected by mutableStateOf<Set<String>>(emptySet())
        private set
    var ftSelected by mutableStateOf<Set<String>>(emptySet())
        private set

    fun toggleSearchSelect(path: String) {
        searchSelected =
            if (path in searchSelected) searchSelected - path else searchSelected + path
    }

    fun clearSearchSelection() {
        searchSelected = emptySet()
    }

    fun selectAllSearch(paths: Collection<String>) {
        searchSelected = paths.toSet()
    }

    fun selectInverseSearch(paths: Collection<String>) {
        searchSelected = paths.toSet() - searchSelected
    }

    fun toggleFtSelect(path: String) {
        ftSelected = if (path in ftSelected) ftSelected - path else ftSelected + path
    }

    /**
     * Opens or closes the matching lines under one file.
     *
     * The list is read on first open and cached. A file whose list came back
     * with a single entry is not expandable at all (see [ftHitsIn]): there is
     * nothing to unfold, and the row would toggle into emptiness.
     */
    fun toggleFtExpand(path: String) {
        if (path in ftExpanded) {
            ftExpanded = ftExpanded - path
            return
        }
        val known = ftHitsIn[path]
        if (known != null && known.size <= 1) return
        ftExpanded = ftExpanded + path
        if (known == null) loadFtHits(path)
    }

    private fun loadFtHits(path: String) {
        val q = ftResultQuery
        if (q.isEmpty()) return
        val mode = ftMode
        val seq = ftSearchSeq
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            val list = try {
                withContext(Dispatchers.IO) { TextIndexDb.matchesIn(ctx, path, q, mode) }
            } catch (e: Exception) {
                emptyList()
            }
            // The query may have been replaced while this was reading: the list
            // belongs to the old one and must not land on the new results.
            if (seq != ftSearchSeq) return@launch
            // The row may be gone (deleted, renamed, filtered out) or closed.
            if (ftResults.none { it.path == path }) return@launch
            if (path !in ftExpanded) return@launch
            // 1.39.11: an empty read is not proof that the file has no
            // matches. A rebuild closing the DB, or a transient I/O error,
            // returns the same emptyList(). Caching it used to collapse the
            // row and hide its chevron for good; leaving the key absent keeps
            // the row retryable on the next tap.
            if (list.isEmpty()) return@launch
            ftHitsIn = ftHitsIn + (path to list)
            // One match is not worth an expanded row: collapse it now, before
            // the empty space is ever painted.
            if (list.size <= 1) ftExpanded = ftExpanded - path
        }
    }

    /** Forgets every unfolded row; called whenever the result set is replaced. */
    private fun clearFtExpand() {
        if (ftExpanded.isNotEmpty()) ftExpanded = emptySet()
        if (ftHitsIn.isNotEmpty()) ftHitsIn = emptyMap()
        // The unfolded-line reads belong to the result set that was just
        // replaced; no row may still be opened against its old query.
        ftResultQuery = ""
    }

    fun clearFtSelection() {
        ftSelected = emptySet()
    }

    fun selectAllFt(paths: Collection<String>) {
        ftSelected = paths.toSet()
    }

    fun selectInverseFt(paths: Collection<String>) {
        ftSelected = paths.toSet() - ftSelected
    }

    /** Selection bar action: copy or cut, then leave selection mode. */
    fun selectClipboard(paths: Collection<String>, cut: Boolean) {
        if (paths.isEmpty()) return
        clipboard = Clipboard(paths.toList(), cut)
        clearSearchSelection()
        clearFtSelection()
    }

    fun selectShare(paths: Collection<String>) {
        if (paths.isEmpty()) return
        // The search/category bars are cleared by [finishBatchAction] once a
        // share target was actually chosen; cancelling keeps them.
        beginShare(paths)
    }

    fun selectDelete(paths: Collection<String>) {
        if (paths.isEmpty()) return
        // Always confirm. With the recycle bin off this used to call
        // permanentDelete straight away: one tap irreversibly wiped the whole
        // selection, while the files tab asked first for the same action.
        deleteAsk = DeleteAsk(paths.toList(), null)
        clearSearchSelection()
        clearFtSelection()
    }

    /**
     * Batch compress for lists that have no pane of their own.
     *
     * Currently unused by design: 类别页 / 搜索页 deliberately do not offer
     * 压缩 (their rows come from anywhere on the device, so the archive would
     * land in the file pane's folder instead of next to the sources). Kept so
     * the files tab's [requestCompress] stays the only ZIP entry point that
     * needs a pane, and so re-enabling it later does not mean rewriting the
     * off-main-thread stat pass below.
     */
    fun selectCompress(paths: Collection<String>) {
        if (paths.isEmpty()) return
        clearSearchSelection()
        clearFtSelection()
        categorySelected = emptySet()
        viewModelScope.launch {
            // exists() + FileItem.from() is a stat and a type probe per path;
            // hundreds of them on the click froze the list for a second.
            val items = withContext(Dispatchers.IO) {
                paths.mapNotNull { p -> File(p).takeIf { it.exists() }?.let { FileItem.from(it) } }
            }
            if (items.isEmpty()) {
                emitMsg(R.string.msg_operation_failed)
                return@launch
            }
            requestCompress(activePane, items)
        }
    }

    fun selectFavorite(paths: Collection<String>) {
        if (paths.isEmpty()) return
        val app = getApplication<Application>()
        // All-favorite means "remove", otherwise only add the missing ones —
        // a per-path toggle would strip the files that already were.
        val removeAll = allFavorite(paths)
        val cur = Preferences.favorites(app).toMutableList()
        val tags = Preferences.favoriteTags(app).toMutableMap()
        val opens = Preferences.favoriteOpens(app).toMutableMap()
        for (p in paths) {
            val has = cur.contains(p)
            if (removeAll) {
                if (!has) continue
                cur.remove(p)
                // Side data follows the favorite; a leftover tag would re-file
                // it next time and a leftover count would put it back in 常用.
                tags.remove(p)
                opens.remove(p)
            } else if (!has) {
                cur.add(0, p)
            }
        }
        // One write per store for the whole batch: doing this per path meant a
        // hundred full JSON parse+serialise cycles on the main thread.
        Preferences.setFavorites(app, cur)
        Preferences.setFavoriteTags(app, tags)
        Preferences.setFavoriteOpens(app, opens)
        favorites = cur
        favoriteTags = tags
        favoriteOpens = opens
        // Every selection that could have started this batch goes away: the
        // file page's bar only clears through clearAllSelections, and it used
        // to stay on screen with the old count after the label was toggled.
        clearAllSelections()
        clearSearchSelection()
        clearFtSelection()
        categorySelected = emptySet()
    }

    // 局域网发送 is launched by the caller (see [localSendIntent]) so the result
    // can be observed; the selection is released by [finishBatchAction] only
    // after the transfer succeeded.

    // ---- Full-text search (content index) ----
    //
    // Kept separate from the name search above: that one answers from the file
    // index in milliseconds, this one reads the body of every indexed file and
    // is therefore bounded — text/code ≤2 MB each, pdf/docx/epub ≤24 MB, and a
    // budget on the extracted characters (see TextIndexer) — and cancellable.

    /** 1.39.13: at most one automatic top-up build per minute, across threads. */
    private val lastTopUpKick = java.util.concurrent.atomic.AtomicLong(0L)

    var ftQuery by mutableStateOf("")
        private set

    /** Exact / regex; persisted so the choice survives a restart. */
    var ftMode by mutableStateOf(TextSearchMode.fromKey(Preferences.fullTextMode(app)))
        private set
    var ftResults by mutableStateOf(listOf<TextHit>())
        private set

    /**
     * 1.39.19 (2.4): how many files really matched before the top-200 cut.
     * When this exceeds [ftResults].size the count line says the list is a
     * partial view instead of passing 200 off as the true hit total.
     */
    var ftHitTotal by mutableStateOf(0)
        private set

    /**
     * 1.39.12: order of the *displayed* content results. Kept independent of
     * the file listing's [sortBy] — a folder view preference must not silently
     * reorder a content search the user is reading.
     *
     * The scan has always returned newest-first, so "date, descending" is the
     * default and an upgrade changes nothing about the list.
     */
    var ftSortBy by mutableStateOf(
        SortBy.fromKey(Preferences.ftSort(app)).let {
            // Only SIZE / DATE / NAME are offered. A stray TYPE in preferences
            // (or a future default) must not leave the menu without a selection.
            if (it == SortBy.TYPE) SortBy.DATE else it
        }
    )
        private set
    var ftSortAsc by mutableStateOf(Preferences.ftSortAsc(app))
        private set

    /** Only these three keys are offered; TYPE and relevance are not. */
    val ftSortKeys = listOf(SortBy.SIZE, SortBy.DATE, SortBy.NAME)

    /**
     * Re-orders a copy for the list only. [ftResults] itself stays untouched:
     * replacing it would trip the search page's LaunchedEffect(ftResults) and
     * throw away the preview the user is reading just because they changed the
     * sort. Selection, expansion and unfolded lines are keyed by path, so none
     * of them need rebasing.
     *
     * sortedWith is stable, so equal keys keep the scan's own order: for the
     * default (date, descending) this is exactly the list 1.39.11 returned.
     */
    fun sortedFtResults(): List<TextHit> {
        val list = ftResults
        if (list.size < 2) return list
        val asc = ftSortAsc
        val byKey = ftSortBy
        val cmp = Comparator<TextHit> { a, b ->
            val primary = when (byKey) {
                SortBy.NAME -> a.name.compareTo(b.name, ignoreCase = true)
                SortBy.SIZE -> a.size.compareTo(b.size)
                else -> a.mtime.compareTo(b.mtime)
            }
            if (asc) primary else -primary
        }
        return list.sortedWith(cmp)
    }

    /** Tapping the active key flips direction; a new key gets its natural one. */
    fun setFtSort(by: SortBy) {
        if (by !in ftSortKeys) return
        if (ftSortBy == by) {
            ftSortAsc = !ftSortAsc
        } else {
            ftSortBy = by
            // Names read A→Z; sizes and dates read biggest / newest first.
            ftSortAsc = by == SortBy.NAME
        }
        Preferences.setFtSort(getApplication(), ftSortBy.key)
        Preferences.setFtSortAsc(getApplication(), ftSortAsc)
    }

    /**
     * Files whose matching lines are unfolded in the content results.
     *
     * Only the *view* is expanded: [ftResults] still holds one entry per file,
     * so selection, batch actions and the "files matched" count keep meaning
     * what they say. A match row is not selectable for exactly that reason.
     */
    var ftExpanded by mutableStateOf<Set<String>>(emptySet())
        private set

    /**
     * path -> every match in that file, read the first time its row is opened.
     *
     * Absent means "not read yet". Lazy on purpose: counting the matches during
     * the search would mean reading every chunk of every matched file instead
     * of stopping at the first hit — a multiple of the search time, for a number
     * nobody has asked for until a row is actually opened.
     */
    var ftHitsIn by mutableStateOf<Map<String, List<TextHit>>>(emptyMap())
        private set

    /**
     * The exact, trimmed query that produced [ftResults].
     *
     * 1.39.11: [loadFtHits] used to read [ftQuery] live. A query with leading
     * or trailing spaces — or text edited after the search — then went to
     * matchesIn as a different string than the one that built the results,
     * found nothing, and cached an empty list that made the row permanently
     * unexpandable. Keep the query of the result set, not of the text box.
     */
    private var ftResultQuery = ""
    var ftSearching by mutableStateOf(false)
        private set
    var ftSearched by mutableStateOf(false)
        private set

    /** The last query failed to compile as a regular expression. */
    var ftRegexError by mutableStateOf(false)
        private set

    /** The scan itself failed (I/O, database); not a user mistake. */
    var ftSearchError by mutableStateOf(false)
        private set
    var ftIndexCount by mutableStateOf(0)
        private set
    /**
     * Stored body chunks; -1 until the first read finishes.
     *
     * Shown next to the document count because the two can disagree: an index
     * that lists files but holds no text answers every search with nothing,
     * and before this there was no way to tell that apart from "no matches".
     * The sentinel keeps the "nothing stored" warning from flashing on every
     * page open before the real number has been read.
     */
    var ftBodyRows by mutableStateOf(-1)
        private set
    var ftIndexBytes by mutableStateOf(0L)
        private set
    var ftIndexedAt by mutableStateOf(Preferences.fullTextIndexTime(app))
        private set

    /**
     * Content-search history, kept apart from the name-search one.
     *
     * It used to be the same list, so the history opened from this page showed
     * whatever had been typed on the name page — files names the body index can
     * never match.
     */
    var ftHistory by mutableStateOf(Preferences.ftSearchHistory(app))
        private set
    /** Mirrors the worker's published state, not this process's TextIndexer. */
    val ftIndexing: Boolean get() = indexState.running
    val ftProgressDone: Int get() = indexState.done
    val ftProgressTotal: Int get() = indexState.total
    val ftPhase: TextIndexer.Phase get() = indexState.phaseEnum()
    val ftCapacityHit: Boolean get() = indexState.capacityHit
    val ftCapacitySkipped: Int get() = indexState.capacitySkipped
    /** Files this pass had to give up on (unreadable / rejected by the DB). */
    val ftErrorSkipped: Int get() = indexState.errorSkipped
    val ftErrorName: String get() = indexState.errorName
    /** Documents with no text layer at all (scanned PDFs, picture-only docs). */
    val ftNoText: Int get() = indexState.noText

    /**
     * Documents the heap refused this pass (see [TextIndexer.memorySkipped]).
     *
     * Not a failure of the file: it simply was too large for the memory the
     * app had left while the search page and the file list were also holding
     * theirs. The next pass picks them up again.
     */
    val ftMemorySkipped: Int get() = indexState.memorySkipped

    /**
     * The last crash that happened inside the index build, if any.
     *
     * Read from disk on refresh and shown on the settings page: without it a
     * "闪退 during indexing" report has nothing to go on — the process is gone
     * and only the file name and the exception type make a diagnosis possible.
     */
    var ftCrashFile by mutableStateOf("")
        private set
    var ftCrashType by mutableStateOf("")
        private set
    /** The build gave up because the storage scan was not ready. */
    val ftNotReady: Boolean get() = indexState.notReady
    /** The build read files but the database accepted none of them. */
    val ftWriteFailed: Boolean get() = indexState.writeFailed

    /**
     * How large the index may grow before the build stops, in bytes.
     *
     * Computed from the free space on the data partition with the *current*
     * ceiling, cached once per process: StatFs is too costly to call on every
     * recomposition, and the persisted worker snapshot can still hold the
     * budget an older build wrote (e.g. the old 4 GB cap). A rebuild is then
     * not required just for the page to print the right limit.
     */
    val ftBudgetBytes: Long by lazy { TextIndexer.currentBudget(getApplication()) }
    val ftCurrent: String get() = indexState.current

    /**
     * Chunks scanned / chunks total for the query in flight.
     *
     * A content search walks the whole body table, so on a large library it
     * takes long enough that an unqualified spinner reads as "the search is
     * broken". These two numbers turn that wait into something the user can
     * see moving.
     */
    var ftScanDone by mutableStateOf(0)
        private set
    var ftScanTotal by mutableStateOf(0)
        private set

    /** The one-off pass that fingerprints an index built by an older version. */
    var ftSigBuilding by mutableStateOf(false)
        private set
    var ftSigDone by mutableStateOf(0)
        private set
    var ftSigTotal by mutableStateOf(0)
        private set

    /** The fingerprint pass was decided for this process (see [ensureSignatures]). */
    private var sigEnsured = false

    /**
     * How many files are currently on the "do not retry" list.
     *
     * [TextIndexer.errorSkipped] only counts the pass that ran in this process,
     * so after a restart the page showed no skipped files at all — and, once
     * the retry button hangs off that count, no way to retry them either. The
     * list itself is persisted, so its size is the honest number.
     */
    var ftBadCount by mutableStateOf(0)
        private set

    var ftAutoUpdate by mutableStateOf(Preferences.fullTextAutoUpdate(app))
        private set

    /** Settings switch: off removes the 名称/全文 toggle and stops indexing. */
    var ftEnabled by mutableStateOf(Preferences.fullTextEnabled(app))
        private set

    fun updateFtEnabled(v: Boolean) {
        if (v == ftEnabled) return
        ftEnabled = v
        Preferences.setFullTextEnabled(getApplication(), v)
        // Turning the feature back on has to reconsider the fingerprints: the
        // pass never ran while it was off.
        if (v) sigEnsured = false
        if (!v) {
            // Everything the content page owns is dropped: a stale result list
            // must not reappear when the switch is turned back on.
            // 1.39.10: release the page's own state before the cross-process
            // intent, so a wedged worker cannot keep it showing "indexing".
            IndexState.markStopped(getApplication<Application>())
            IndexService.command(getApplication(), IndexService.ACTION_CANCEL)
            cancelFtSearch()
            // 1.39.11: a scan already running must not publish its old hits
            // after the feature has been switched off.
            ftSearchSeq++
            ftSearching = false
            ftRegexError = false
            ftSearchError = false
            clearFtExpand()
            ftResults = emptyList()
            ftSearched = false
            ftSelected = emptySet()
        }
    }

    private var ftSearchSeq = 0

    /**
     * Set to `true` to make the running content scan stop early.
     *
     * Bumping [ftSearchSeq] only hides the *result* of superseded query; the
     * scan itself keeps reading. That was tolerable when a scan was one thread,
     * but it now runs on several, so a few fast keystrokes could leave a dozen
     * workers reading the same index at once and make the app feel stuck.
     */
    private var ftSearchCancelled: AtomicBoolean? = null

    private fun cancelFtSearch() {
        ftSearchCancelled?.set(true)
        ftSearchCancelled = null
    }

    fun updateFtQuery(q: String) {
        ftQuery = q
        if (q.isEmpty()) {
            ftResults = emptyList()
            ftSearched = false
            ftRegexError = false
            ftSearchError = false
            // Cancel an in-flight scan: its hits belong to the old text.
            cancelFtSearch()
            ftSearchSeq++
            ftSearching = false
            // Same reason as the name search: an empty result list must not
            // leave a live selection behind the bottom bar.
            ftSelected = emptySet()
            clearFtExpand()
        } else if (ftSearching) {
            // 1.39.11: a scan launched for the previous text must not publish
            // its hits while the box already shows a different query. Results
            // already on screen stay until the next search — emptying them on
            // every keystroke would blank the list mid-typing.
            cancelFtSearch()
            ftSearchSeq++
            ftSearching = false
            ftRegexError = false
        }
    }

    /** The ✕ inside the content/search box: clears the text and the results. */
    fun clearFtQuery() = updateFtQuery("")

    fun updateFtMode(mode: TextSearchMode) {
        if (mode == ftMode) return
        ftMode = mode
        Preferences.setFullTextMode(getApplication(), mode)
        // Re-run so the result set matches the mode the user just picked.
        if (ftQuery.isNotBlank()) searchFullText()
    }

    fun updateFtAutoUpdate(v: Boolean) {
        ftAutoUpdate = v
        Preferences.setFullTextAutoUpdate(getApplication(), v)
    }

    fun refreshFullTextStatus() {
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            val n = withContext(Dispatchers.IO) { TextIndexDb.count(ctx) }
            val b = withContext(Dispatchers.IO) { TextIndexDb.totalBytes(ctx) }
            val rows = withContext(Dispatchers.IO) { TextIndexDb.bodyRows(ctx) }
            val bad = withContext(Dispatchers.IO) { Preferences.ftBadFiles(ctx).size }
            val crash = withContext(Dispatchers.IO) { CrashLog.last(ctx) }
            ftIndexCount = n
            ftIndexBytes = b
            ftBodyRows = rows
            ftBadCount = bad
            // Only a crash that happened *inside* the build is shown here: a
            // failure of the player or of a network page has its own context
            // and would read as a false alarm next to the index counters.
            val during = crash?.takeIf { it.duringIndex }
            ftCrashFile = during?.file ?: ""
            ftCrashType = during?.type?.substringAfterLast('.') ?: ""
        }
        ensureSignatures()
    }

    /**
     * Covers an index built before chunk fingerprints existed.
     *
     * New chunks get their fingerprint as they are written, so this only ever
     * runs once per index — after an update, or after a restore from a backup
     * made by an older version. It reads the stored bodies, never the source
     * files: no PDF is parsed again, so minutes of work become a single pass
     * over text that is already in the database.
     *
     * Without it a search still works, it just takes the linear path — which is
     * why the pass runs in the background and the search page says so instead
     * of blocking.
     */
    fun ensureSignatures() {
        if (sigEnsured || !ftEnabled) return
        // A running build writes its own fingerprints, and reading the table it
        // is appending to would only cover the part that already exists.
        if (ftIndexing) return
        sigEnsured = true
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            val need = withContext(Dispatchers.IO) { TextIndexDb.needsSignatures(ctx) }
            if (!need) return@launch
            if (ftIndexing) {
                // It started while we were looking; the next refresh retries.
                sigEnsured = false
                return@launch
            }
            ftSigBuilding = true
            ftSigDone = 0
            ftSigTotal = ftBodyRows.coerceAtLeast(0)
            val ok = try {
                withContext(Dispatchers.IO) {
                    TextIndexDb.backfillSignatures(
                        ctx,
                        onProgress = { done, total ->
                            ftSigDone = done
                            ftSigTotal = total
                        },
                    )
                }
            } catch (_: Exception) {
                false
            }
            ftSigBuilding = false
            // A failure is retried on the next visit rather than latched: the
            // usual cause is a busy database, not a permanent one.
            if (!ok) sigEnsured = false
        }
    }

    /** Called when the full-text page appears: refreshes the counters and, if
     *  an index already exists and the user left auto-update on, tops it up.
     *  A first build is never started here — see below. */
    fun autoUpdateFullTextIndex() {
        refreshFullTextStatus()
        if (!ftEnabled || !ftAutoUpdate || ftIndexing) return
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            val n = withContext(Dispatchers.IO) { TextIndexDb.count(ctx) }
            if (ftIndexing || !ftAutoUpdate) return@launch
            val age = if (ftIndexedAt == 0L) Long.MAX_VALUE
            else System.currentTimeMillis() - ftIndexedAt
            // A new format was added (pdf/docx/epub): top the index up now
            // rather than after the daily refresh, or those files would stay
            // invisible for up to 24 hours.
            val newScope = Preferences.fullTextScope(ctx) != TextIndexer.FT_SCOPE_VERSION
            // Completeness is answered by the durable state table, not by a
            // worker that happened to reach the end of its list. PENDING rows
            // are picked up here (and by the manual button); IndexWatchdog
            // only performs a bounded recovery for a worker that died mid-pass.
            // No per-device crash-path list can suppress this any more.
            val state = withContext(Dispatchers.IO) { TextIndexDb.stateSummary(ctx) }
            // 1.39.7: a PENDING row is a DEBT, not a reason to start over.
            // The old `fullTextPending` flag is deliberately NOT a trigger:
            // left behind by a process that was killed, it made every visit
            // launch another build — and with `rebuild = n == 0` that build
            // wiped the body table first ("一直在索引" / "从头开始").
            // Automatic attempts now share one durable clock (also used by
            // IndexWatchdog): real progress allows an immediate next pass,
            // a pass with none waits 10 minutes, and three stalled passes
            // stop pending-driven attempts until the user acts.
            val due = Preferences.autoIndexDue(ctx, state.pending)
            // 1.39.16 B: the stall clock is a backoff for RETRYING documents
            // the device already failed three times. It must not hide a file
            // that arrived afterwards and has never been opened (attempts=0);
            // otherwise one bad batch would freeze content search forever.
            val stalledNow = Preferences.autoIndexStalled(ctx)
            val fresh = stalledNow && withContext(Dispatchers.IO) {
                TextIndexDb.hasFreshPending(ctx)
            }
            val stalled = stalledNow && !fresh
            val resume = state.pending > 0 && due && !stalled
            // A first-ever build still waits for the user's tap: indexing a
            // whole phone is minutes of work behind a foreground service.
            // Three passes that moved no row at all (disk full, repeated
            // cancel) still stop the daily refresh until the user acts.
            val routine = n > 0 && (age > FT_REFRESH_MS || newScope) && due && !stalled
            if (!resume && !routine) return@launch
            Preferences.noteAutoIndex(ctx, state.pending, state.terminal)
            // An automatic path NEVER rebuilds. `TextIndexDb.reset()` deletes
            // bodies, signatures AND doc_state; a device that interrupts one
            // pass would otherwise lose everything and parse the whole phone
            // again on the next visit. A rebuild is only ever the user's tap.
            buildFullTextIndex(rebuild = false, fromUser = false)
        }
    }

    fun cancelFullTextIndex() {
        // 1.39.10: idle the page on this very frame (the polling coroutine
        // picks it up within 700 ms) instead of waiting for :index to answer.
        // The worker may be stuck in a parse with a long-stale heartbeat.
        IndexState.markStopped(getApplication<Application>())
        IndexService.command(getApplication(), IndexService.ACTION_CANCEL)
        // Whatever was written before the cancel is still valid; show the real
        // counters instead of the ones from before the pass started.
        refreshFullTextStatus()
    }

    /**
     * Stops the build immediately, without waiting for the worker's next
     * checkpoint (the cancel button pressed a second time).
     */
    fun forceStopFullTextIndex() {
        IndexState.markStopped(getApplication<Application>())
        IndexService.command(getApplication(), IndexService.ACTION_FORCE_STOP)
        refreshFullTextStatus()
    }

    /**
     * Starts the index build.
     *
     * [rebuild] wipes the table first; otherwise files are compared by
     * (mtime, size) and only new or changed ones are re-read, which is what the
     * "更新索引" button and the automatic refresh do.
     *
     * The work itself runs in [IndexService] (foreground service + wake lock),
     * so it survives the screen turning off and this Activity being recreated.
     */
    fun buildFullTextIndex(rebuild: Boolean, fromUser: Boolean = true) {
        // A user action is an explicit answer to "stop retrying automatically":
        // give the durable backoff clock a clean slate, whatever it decided.
        if (fromUser) Preferences.resetAutoIndex(getApplication())
        // The switch is authoritative: an automatic top-up must not start the
        // service (and its wake lock) after the user turned content search off.
        if (!ftEnabled) return
        if (IndexState.isRunning(getApplication())) return
        if (rebuild) {
            // A rebuild deletes the table before it writes anything, so the
            // counters from the previous index describe rows that no longer
            // exist. They used to stay on screen for the whole pass, which made
            // the page look like the rebuild had not started at all.
            ftIndexCount = 0
            ftIndexBytes = 0L
            ftIndexedAt = 0L
            // Unknown again until the new pass reports, rather than "0", so the
            // "no text stored" warning does not fire while a rebuild is queued.
            ftBodyRows = -1
        }
        IndexService.start(getApplication(), rebuild)
    }

    /**
     * 1.39.11: a content hit is a snapshot of the index, not of the disk.
     * Another app (or a PC over MTP) can delete the file while the result list
     * is on screen. Tell the user instead of opening a preview of text that is
     * no longer there. The row itself is deliberately left alone: a path on an
     * unmounted card fails exists() too, and dropping its entry would lose a
     * record of a file that is merely out of reach at the moment.
     */
    fun ftHitAvailable(path: String): Boolean {
        if (File(path).exists()) return true
        emitMsg(R.string.msg_file_missing)
        return false
    }

    fun searchFullText() {
        if (!ftEnabled) return
        val q = ftQuery.trim()
        val ctx = getApplication<Application>()
        if (q.isEmpty()) {
            // 1.39.11: this branch also has to invalidate an in-flight scan.
            // A box full of spaces is not empty to updateFtQuery, so the old
            // query's hits could land right after the list was cleared.
            cancelFtSearch()
            ftSearchSeq++
            ftSearching = false
            ftResults = emptyList()
            ftSearched = false
            ftRegexError = false
            ftSearchError = false
            ftSelected = emptySet()
            clearFtExpand()
            return
        }
        if (ftMode == TextSearchMode.REGEX) {
            // Check the pattern here, not by catching whatever the scan threw:
            // any I/O failure used to be reported as "正则表达式有误".
            val bad = try {
                Regex(q)
                false
            } catch (e: Exception) {
                true
            }
            if (bad) {
                // Same invalidation as the empty-query branch: otherwise the
                // previous pattern's hits land on top of the error state.
                cancelFtSearch()
                ftSearchSeq++
                ftResults = emptyList()
                ftSearching = false
                ftSearched = false
                ftRegexError = true
                ftSearchError = false
                clearFtExpand()
                return
            }
        }
        cancelFtSearch()
        val seq = ++ftSearchSeq
        val stopFlag = AtomicBoolean(false)
        ftSearchCancelled = stopFlag
        ftSearching = true
        ftSearched = false
        ftRegexError = false
        ftSearchError = false
        // Content searches get their own history: a name typed on the other
        // page would never match a body, and mixing the two made the list here
        // look like the name-search history.
        Preferences.addFtSearchHistory(ctx, q)
        ftHistory = Preferences.ftSearchHistory(ctx)
        // Same reason as the name search: the old selection refers to hits that
        // this query is about to replace.
        ftSelected = emptySet()
        ftResults = emptyList()
        ftHitTotal = 0
        clearFtExpand()
        // Bind unfolded-line reads to the query that produced these rows, not
        // to whatever the text box says later (1.39.11).
        ftResultQuery = q
        ftScanDone = 0
        ftScanTotal = 0
        viewModelScope.launch {
            // 1.39.13: a document downloaded today is not a full-text
            // candidate until file_index has a row for it. The shared top-up
            // also kicks ONE incremental pass (never a rebuild) to store its
            // body; that body may need one more search to show up.
            withContext(Dispatchers.IO) { topUpFileIndex(ctx) }
            if (seq != ftSearchSeq) return@launch
            val res = try {
                withContext(Dispatchers.IO) {
                    TextIndexDb.search(
                        ctx, q, ftMode,
                        stop = { stopFlag.get() },
                        onTotal = { total ->
                            // 1.39.19 (2.4): true match count, guarded by the
                            // same sequence as the progress callback.
                            if (seq == ftSearchSeq) ftHitTotal = total
                        },
                        onProgress = { d, t ->
                            // The callback runs on the scanning thread; Compose
                            // state is thread safe but the numbers must not land
                            // after a newer query replaced this one.
                            if (seq == ftSearchSeq) {
                                ftScanDone = d
                                ftScanTotal = t
                            }
                        },
                    )
                }
            } catch (e: Exception) {
                null
            }
            if (seq != ftSearchSeq) return@launch
            ftSearchCancelled = null
            ftSearching = false
            ftSearched = true
            if (res == null) {
                ftSearchError = true
                ftResults = emptyList()
                clearFtExpand()
            } else {
                ftResults = res
            }
        }
    }

    /**
     * Retries the files a previous pass gave up on.
     *
     * A parse that timed out is remembered by (path, mtime, size) so the build
     * does not pay the same wait every time — but the list outlived everything
     * short of a full rebuild, which left a real document permanently
     * unsearchable. Clearing the list and running an incremental pass is enough
     * to bring it back, and an incremental pass also means the files that are
     * already indexed are not read again.
     */
    fun retrySkippedFiles() {
        if (IndexState.isRunning(getApplication())) return
        // Clearing the lists is a local preference/file operation, not a
        // parse, so it is safe to do here rather than in the worker.
        TextIndexer.resetSkipped(getApplication())
        buildFullTextIndex(rebuild = false)
    }

    fun clearFtHistory() {
        val ctx = getApplication<Application>()
        Preferences.clearFtSearchHistory(ctx)
        ftHistory = emptyList()
    }

    /**
     * Directories whose contents are never worth indexing: caches, other apps'
     * private data, version control and node_modules. They are usually the
     * largest single source of tiny, irrelevant text files.
     */
    private fun indexablePath(path: String): Boolean {
        val p = path
        return !(p.contains("/Android/data/") || p.contains("/Android/obb/") ||
            p.contains("/.git/") || p.contains("/node_modules/") ||
            p.contains("/NextFile/RecycleBin/"))
    }

    /** Bounds of the text index and of the 常用 favorites group. */
    private companion object {
        const val FT_REFRESH_MS = 24L * 60 * 60 * 1000

        /** Opens needed before a favorite shows up in 常用. */
        const val FREQUENT_MIN_OPENS = 2
        const val FREQUENT_LIMIT = 10

        /** Days of photos loaded per page of the image timeline. */
        const val PHOTO_DAYS_PAGE = 24

        /** Upper bound on the day headers kept in memory (≈ 8 years of photos). */
        const val PHOTO_DAYS_MAX = 3000

        /** Sub-folder of Download that the network tab's 下载 writes into. */
        const val NET_DOWNLOAD_DIR = "Network"
    }

    /**
     * 1.39.13: one entry point for every index-backed view (recent category,
     * name search, full-text search, photo timeline, folder drill-down).
     *
     * A file written since the last full walk has no `file_index` row, so it is
     * absent from the recent category, from name search AND from the full-text
     * candidate set. The last one is the subtle part: `syncStates` never
     * creates a `doc_state` row for a file that is not a candidate, so no
     * number of background passes can ever index its body.
     *
     * Call from a background thread — it walks a few bounded folders. Real
     * additions kick at most one incremental build per minute, recorded on the
     * durable auto clock (1.39.7) so the next visit does not start another pass
     * for the same work. A rebuild is never used: it would wipe `doc_state`.
     */
    private fun topUpFileIndex(ctx: android.content.Context): Int {
        val added = try {
            FileIndexDb.syncNewFiles(ctx, Preferences.indexTime(ctx))
        } catch (_: Exception) {
            0
        }
        if (added <= 0 || !ftEnabled) return added
        val t = System.currentTimeMillis()
        val prev = lastTopUpKick.get()
        if (t - prev <= 60_000L || !lastTopUpKick.compareAndSet(prev, t)) return added
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val (p, term) = TextIndexDb.stateCounts(ctx)
                Preferences.noteAutoIndex(ctx, p, term)
            }
            buildFullTextIndex(rebuild = false, fromUser = false)
        }
        return added
    }

    private fun doSearch(q: String): List<FileItem> {
        val ctx = getApplication<Application>()
        // The index answers in milliseconds. Once it has rows it is also the
        // authoritative answer: returning an empty hit list here (instead of
        // falling through) avoids a pointless 5-10 s filesystem walk on every
        // keyword that genuinely has no match.
        val filter = searchFilter
        val types = SearchFilter.types(filter)
        val suffixes = SearchFilter.suffixes(filter)
        val keep: (FileItem) -> Boolean = { SearchFilter.matches(it, filter) }
        FileIndexDb.ensureReady(ctx)
        // 1.39.13: the name search never refreshed the index. A file written
        // since the last full walk had no row at all, so the authoritative SQL
        // answer was "no match" without ever looking at the disk. The pass is
        // rate-limited to 20 s and only writes genuinely new/changed rows.
        topUpFileIndex(ctx)
        val indexed: List<FileItem> = if (FileIndexDb.built && FileIndexDb.entryCount > 0) {
            FileIndexDb.queryName(ctx, q, 400, types, suffixes)
        } else {
            val max = 400
            val roots = StorageUtils.getRoots().map { File(it.absolutePath) }
            val excluded = Preferences.photoExcludedDirs(ctx)
            val pool = java.util.concurrent.Executors.newFixedThreadPool(roots.size.coerceIn(1, 4))
            val futures = roots.map { root ->
                pool.submit<List<FileItem>> {
                    searchRoot(root, q, max, excluded) { keep(it) }
                }
            }
            pool.shutdown()
            val results = mutableListOf<FileItem>()
            for (f in futures) {
                try {
                    results.addAll(f.get())
                } catch (e: Exception) {
                    // per-root failure tolerated
                }
            }
            results
        }
        // 1.39.14: the answer above is a capped snapshot. `queryName` orders
        // directory-first and stops at 400 rows, and the fallback walk stops
        // at 400 matches too — so a document downloaded today could still be
        // invisible here after 1.39.13 had already put a row in the index.
        // A bounded read of the same folders the top-up pass covers closes
        // that hole without touching the SQL, its order, or the other search
        // screens. Merge by path: existing rows keep their order and identity.
        val direct = try {
            FileIndexDb.diskNameHits(ctx, q, 200, keep)
        } catch (_: Exception) {
            emptyList<FileItem>()
        }
        if (direct.isEmpty()) return indexed
        val merged = LinkedHashMap<String, FileItem>(indexed.size + direct.size)
        for (item in indexed) merged[item.path] = item
        var added = 0
        for (item in direct) {
            if (merged.containsKey(item.path)) continue
            merged[item.path] = item
            added++
        }
        if (added == 0) return indexed
        // Stable sort: the 400 indexed rows keep their relative order, the
        // direct-only rows are inserted by the very same directory-first /
        // name rule. Nothing is cut here — that cut was the bug.
        return merged.values.sortedWith(
            compareByDescending<FileItem> { it.isDir }.thenBy { it.name.lowercase() }
        )
    }

    /** Unified open: media → built-in player, image → built-in viewer, text → built-in editor, folder → navigate. */
    fun openFile(item: FileItem, all: List<FileItem>? = null) {
        // Categories and both search pages open through here, which is where the
        // "row outlived the file" complaint actually showed up.
        if (item.type != FileType.FOLDER && goneFromDisk(item)) return
        // Category lists pass themselves as the playlist so media plays in
        // category order (and never falls back to the pane folder's first file).
        val playlist = all
            ?.filter { it.type == FileType.VIDEO || it.type == FileType.AUDIO }
            ?.map { it.path }
        when (item.type) {
            FileType.FOLDER -> navigate(PaneKey.LEFT, item.path)
            FileType.AUDIO -> openInPlayer(PaneKey.LEFT, item, playlist)
            FileType.VIDEO -> {
                // `.ts` means both "MPEG transport stream" and "TypeScript", and
                // the type is decided from the extension alone — so a source
                // file was handed to the video player and could not be read at
                // all. One sniff on open settles it; everything else stays on
                // the fast path with no I/O.
                if (item.ext == "ts" && FileUtils.looksLikeText(File(item.path))) {
                    openText(item)
                } else {
                    openInPlayer(PaneKey.LEFT, item, playlist)
                }
            }
            FileType.IMAGE -> openImage(item, all)
            FileType.TEXT -> openText(item)
            FileType.CODE -> openText(item)
            FileType.APK -> openApk(item)
            FileType.ARCHIVE -> {
                if (item.name.lowercase().endsWith(".zip")) openZip(item)
                else openWithSystem(item)
            }
            else -> openWithSystem(item)
        }
    }

    /**
     * Opens a text file in the built-in editor.
     *
     * [preview] = null lets the activity decide, and it now always opens on the
     * source for txt / md / html: tapping a file means "edit it", preview is the
     * explicit second step (toolbar toggle or the row menu's preview item).
     */
    fun openText(item: FileItem, preview: Boolean? = null, find: String? = null, line: Int = 0) {
        val context = getApplication<Application>()
        try {
            context.startActivity(
                com.nextfile.manager.text.TextEditorActivity.intent(
                    context, item.path, preview, find, line,
                )
            )
        } catch (e: Exception) {
            emitMsg(R.string.msg_no_app)
        }
    }

    fun openImage(item: FileItem, all: List<FileItem>? = null) {
        val context = getApplication<Application>()
        val images: List<FileItem>
        val position: Int
        if (all != null) {
            val filtered = all.filter { it.type == FileType.IMAGE }
            // Safety net: even if the passed list contains no image-typed
            // entries, still open this item alone — never "no app to open".
            images = if (filtered.isEmpty()) listOf(item) else filtered
            position = images.indexOfFirst { it.path == item.path }.coerceAtLeast(0)
        } else {
            images = listOf(item)
            position = 0
        }
        try {
            context.startActivity(
                com.nextfile.manager.image.ImageViewerActivity.intent(
                    context,
                    images.map { it.path },
                    position,
                )
            )
        } catch (e1: Exception) {
            // First failure: retry once with a minimal single-item intent.
            // This rules out any issue with the (possibly large) paths list.
            try {
                context.startActivity(
                    com.nextfile.manager.image.ImageViewerActivity.intent(
                        context,
                        listOf(item.path),
                        0,
                    )
                )
            } catch (e2: Exception) {
                // Surface the concrete exception so it can be reported and
                // fixed; "no app" alone hides the real cause.
                viewModelScope.launch {
                    _messages.emit(
                        getApplication<Application>().getString(R.string.msg_no_app) +
                            " (" + e2.javaClass.simpleName + ": " + (e2.message ?: "") + ")"
                    )
                }
            }
        }
    }

    /** Per-folder totals for [cat], from the index; empty when there is none. */
    private fun queryFoldersFor(cat: FileCategory): List<FileIndexDb.FolderAgg> {
        val ctx = getApplication<Application>()
        if (!FileIndexDb.built || FileIndexDb.entryCount == 0) return emptyList()
        return when (cat) {
            FileCategory.IMAGE -> FileIndexDb.queryFolders(ctx, listOf(FileType.IMAGE))
            FileCategory.AUDIO -> FileIndexDb.queryFolders(ctx, listOf(FileType.AUDIO))
            FileCategory.VIDEO -> FileIndexDb.queryFolders(ctx, listOf(FileType.VIDEO))
            FileCategory.DOCUMENT ->
                FileIndexDb.queryFolders(ctx, listOf(FileType.DOCUMENT, FileType.TEXT))
            FileCategory.CODE -> FileIndexDb.queryFolders(ctx, listOf(FileType.CODE))
            FileCategory.EBOOK ->
                FileIndexDb.queryFolders(ctx, exts = ebookExtOrder.toSet())
            FileCategory.ARCHIVE -> FileIndexDb.queryFolders(ctx, listOf(FileType.ARCHIVE))
            FileCategory.APK -> FileIndexDb.queryFolders(ctx, listOf(FileType.APK))
            FileCategory.RECENT -> emptyList()
        }
    }

    private fun queryCategory(cat: FileCategory): List<FileItem> {
        val ctx = getApplication<Application>()
        FileIndexDb.ensureReady(ctx)
        if (FileIndexDb.built && FileIndexDb.entryCount > 0) {
            val indexed = when (cat) {
                FileCategory.RECENT -> FileIndexDb.queryRecent(ctx, 300)
                FileCategory.IMAGE -> FileIndexDb.queryType(ctx, listOf(FileType.IMAGE), CATEGORY_LIMIT)
                FileCategory.AUDIO -> FileIndexDb.queryType(ctx, listOf(FileType.AUDIO), CATEGORY_LIMIT)
                FileCategory.VIDEO -> FileIndexDb.queryType(ctx, listOf(FileType.VIDEO), CATEGORY_LIMIT)
                FileCategory.DOCUMENT ->
                    FileIndexDb.queryType(ctx, listOf(FileType.DOCUMENT, FileType.TEXT), CATEGORY_LIMIT)
                FileCategory.CODE -> FileIndexDb.queryType(ctx, listOf(FileType.CODE), CATEGORY_LIMIT)
                FileCategory.EBOOK -> FileIndexDb.queryExt(
                    ctx,
                    setOf("pdf", "epub", "mobi", "azw3", "azw", "djvu", "fb2"),
                    CATEGORY_LIMIT,
                )
                FileCategory.ARCHIVE -> FileIndexDb.queryType(ctx, listOf(FileType.ARCHIVE), CATEGORY_LIMIT)
                FileCategory.APK -> FileIndexDb.queryType(ctx, listOf(FileType.APK), CATEGORY_LIMIT)
            }
            // Trust the index once it has rows. The MediaStore / filesystem
            // fallbacks below cost 1-2 s, and an empty category is a valid
            // answer — retrying them on every miss is what made this screen
            // feel slow.
            return indexed
        }
        val cr = ctx.contentResolver
        val items = ArrayList<FileItem>()
        val seen = HashSet<String>()
        fun add(f: File) {
            val p = f.absolutePath
            if (seen.add(p) && f.isFile) items.add(FileItem.from(f))
        }
        when (cat) {
            FileCategory.RECENT -> {
                val uri = MediaStore.Files.getContentUri("external")
                try {
                    cr.query(
                        uri,
                        arrayOf(MediaStore.MediaColumns.DATA, MediaStore.MediaColumns.DATE_ADDED),
                        null, null,
                        MediaStore.MediaColumns.DATE_ADDED + " DESC",
                    )?.use { c ->
                        val colData = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
                        var n = 0
                        while (c.moveToNext() && n < 300) {
                            c.getString(colData)?.let { p ->
                                val f = File(p)
                                if (f.isFile) { items.add(FileItem.from(f)); n++ }
                            }
                        }
                    }
                } catch (_: Exception) {
                    // MediaStore query can throw (e.g. missing READ_MEDIA_* on
                    // Android 13+); fall through to the file-system scan below.
                }
                if (items.isEmpty()) {
                    StorageUtils.getRoots().forEach { root ->
                        scanRecent(File(root.absolutePath), items, 0)
                    }
                }
            }
            FileCategory.IMAGE -> {
                try {
                    queryStore(cr, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, items)
                } catch (_: Exception) {}
                if (items.isEmpty()) {
                    StorageUtils.getRoots().forEach { root ->
                        scanExt(File(root.absolutePath), FileUtils.imageExt, items, 0)
                    }
                }
            }
            FileCategory.AUDIO -> {
                try {
                    queryStore(cr, MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, items)
                } catch (_: Exception) {}
                if (items.isEmpty()) {
                    StorageUtils.getRoots().forEach { root ->
                        scanExt(File(root.absolutePath), FileUtils.audioExt, items, 0)
                    }
                }
            }
            FileCategory.VIDEO -> {
                try {
                    queryStore(cr, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, items)
                } catch (_: Exception) {}
                if (items.isEmpty()) {
                    StorageUtils.getRoots().forEach { root ->
                        scanExt(File(root.absolutePath), FileUtils.videoExt, items, 0)
                    }
                }
            }
            FileCategory.DOCUMENT -> {
                val uri = MediaStore.Files.getContentUri("external")
                val docMimes = arrayOf(
                    "application/pdf",
                    "application/msword",
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                    "application/vnd.ms-excel",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    "application/vnd.ms-powerpoint",
                    "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                    "text/plain",
                    "text/markdown",
                )
                val sel = docMimes.joinToString(" OR ") { "mime_type = ?" }
                try {
                    cr.query(
                        uri,
                        arrayOf(MediaStore.MediaColumns.DATA),
                        sel, docMimes,
                        MediaStore.MediaColumns.DATE_ADDED + " DESC",
                    )?.use { c ->
                        val colData = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
                        while (c.moveToNext()) {
                            c.getString(colData)?.let { add(File(it)) }
                        }
                    }
                } catch (_: Exception) {
                    // MediaStore may throw (permissions); fall back to scan below.
                }
                if (items.isEmpty()) {
                    val docExts = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md")
                    StorageUtils.getRoots().forEach { root ->
                        scanExt(File(root.absolutePath), docExts, items, 0)
                    }
                }
            }
            FileCategory.CODE -> {
                StorageUtils.getRoots().forEach { root ->
                    scanExt(File(root.absolutePath), FileUtils.codeExt, items, 0)
                }
            }
            FileCategory.EBOOK -> {
                val ebookExts = setOf("pdf", "epub", "mobi", "azw3", "azw", "djvu", "fb2")
                StorageUtils.getRoots().forEach { root ->
                    scanExt(File(root.absolutePath), ebookExts, items, 0)
                }
            }
            FileCategory.ARCHIVE -> {
                val archiveExts = setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz", "jar", "iso")
                StorageUtils.getRoots().forEach { root ->
                    scanExt(File(root.absolutePath), archiveExts, items, 0)
                }
            }
            FileCategory.APK -> {
                val uri = MediaStore.Files.getContentUri("external")
                val sel = "mime_type = ?"
                try {
                    cr.query(
                        uri,
                        arrayOf(MediaStore.MediaColumns.DATA),
                        sel, arrayOf("application/vnd.android.package-archive"),
                        MediaStore.MediaColumns.DATE_ADDED + " DESC",
                    )?.use { c ->
                        val colData = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
                        while (c.moveToNext()) {
                            c.getString(colData)?.let { add(File(it)) }
                        }
                    }
                } catch (_: Exception) {
                    // MediaStore may throw (permissions); fall back to scan below.
                }
                if (items.isEmpty()) {
                    StorageUtils.getRoots().forEach { root ->
                        scanExt(File(root.absolutePath), setOf("apk"), items, 0)
                    }
                }
            }
        }
        items.sortByDescending { it.lastModified }
        return items
    }

    private fun queryStore(
        cr: ContentResolver,
        uri: Uri,
        items: MutableList<FileItem>,
    ) {
        try {
            cr.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DATA, MediaStore.MediaColumns.DATE_ADDED),
                null, null,
                MediaStore.MediaColumns.DATE_ADDED + " DESC",
            )?.use { c ->
                val colData = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
                while (c.moveToNext()) {
                    c.getString(colData)?.let { p ->
                        val f = File(p)
                        if (f.isFile) items.add(FileItem.from(f))
                    }
                }
            }
        } catch (_: Exception) {
            // Never crash the category load: a MediaStore query may throw on
            // Android 13+ when READ_MEDIA_* is missing (some ROMs throw
            // SecurityException instead of returning null).
        }
    }

    private fun scanRecent(dir: File, items: MutableList<FileItem>, depth: Int) {
        if (depth > 4 || items.size > 300) return
        val children = dir.listFiles() ?: return
        for (f in children) {
            if (f.isDirectory) scanRecent(f, items, depth + 1)
            else if (f.isFile) items.add(FileItem.from(f))
        }
    }

    private fun scanExt(
        dir: File,
        exts: Set<String>,
        items: MutableList<FileItem>,
        depth: Int,
    ) {
        if (depth > 5 || items.size > 500) return
        val children = dir.listFiles() ?: return
        for (f in children) {
            if (f.isDirectory) scanExt(f, exts, items, depth + 1)
            else if (f.isFile && f.extension.lowercase() in exts) items.add(FileItem.from(f))
        }
    }

    // ---- Network storage ----

    fun openNetShare(share: NetShare) {
        // WebDAV and FTP fold NetShare.path into their request base, so the
        // initial navigation path must be "/" (passing share.path again would
        // double it, e.g. /dav/dav -> HTTP 404). SMB uses path as the share
        // name itself and needs it passed through. Same rule as albums.
        val initial = share.browseRoot()
        netSession = NetSession(share, initial)
        netSelected = emptySet()
        netMenuTarget = null
        refreshNet(share, initial)
    }

    fun closeNet() {
        netSession = null
        netEntries = emptyList()
        netError = null
        netSelected = emptySet()
        netMenuTarget = null
        // Remote dialogs are rendered globally: leaving one open behind the
        // files tab let "delete" be confirmed with no session, which answered
        // "failed" for a file the user had already navigated away from.
        netDeleteAsk = emptyList()
        netRenameTarget = null
        netDownloadAsk = null
    }

    fun navigateNet(path: String) {
        val s = netSession ?: return
        netSession = s.copy(path = path)
        netSelected = emptySet()
        netMenuTarget = null
        refreshNet(s.share, path)
    }

    fun netUp() {
        val s = netSession ?: return
        val parent = parentRemote(s.path)
        if (parent == s.path) return
        navigateNet(parent)
    }

    fun refreshNet() {
        val s = netSession ?: return
        refreshNet(s.share, s.path)
    }

    private var netLoadSeq = 0

    private fun refreshNet(share: NetShare, path: String) {
        val seq = ++netLoadSeq
        netLoading = true
        netError = null
        // Clear the previous folder's listing immediately. Keeping the old
        // entries while the new folder loads shows stale content from the
        // previous path (the folder-switch race the user reported).
        netEntries = emptyList()
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    Result.success(NetClient.list(share, path))
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            // A newer navigation started meanwhile: drop the stale result so
            // the pane never shows the previous folder's contents.
            if (seq != netLoadSeq) return@launch
            netLoading = false
            result.onSuccess { entries ->
                // Apply the shared local sort preference to remote listings too.
                netEntries = FileUtils.sortNet(entries, sortBy, sortAsc)
                // Drop selected paths that are no longer listed (deleted from
                // another device, or a refresh after a rename): keeping them
                // made the bar lie about the count and made the batch delete
                // fail on a path that no longer exists.
                if (netSelected.isNotEmpty()) {
                    val alive = netEntries.mapTo(HashSet()) { it.path }
                    netSelected = netSelected.filterTo(HashSet()) { it in alive }
                }
            }
                .onFailure {
                    netError = it.message ?: "error"
                    netEntries = emptyList()
                }
        }
    }

    fun addNetShare(share: NetShare) {
        val cur = netShares.toMutableList()
        val idx = cur.indexOfFirst { it.id == share.id }
        if (idx >= 0) cur[idx] = share else cur.add(0, share)
        netShares = cur
        Preferences.saveNetShares(getApplication(), cur)
        netAddOpen = false
        netEditing = null
    }

    fun removeNetShare(id: String) {
        netShares = netShares.filterNot { it.id == id }
        Preferences.saveNetShares(getApplication(), netShares)
        netDeleteTarget = null
        if (netSession?.share?.id == id) closeNet()
    }

    fun scanLan() {
        if (netScanning) return
        netScanning = true
        netDevices = emptyList()
        viewModelScope.launch {
            val devices = withContext(Dispatchers.IO) { LanScanner.scan() }
            netScanning = false
            // No toast: the list is the result, and "found 0 devices" is noise
            // on every scan in a network that has none.
            netDevices = devices
        }
    }

    fun testNetShare(share: NetShare) {
        viewModelScope.launch {
            val msg = withContext(Dispatchers.IO) { NetClient.test(share) }
            _messages.emit(
                if (msg == null) {
                    getApplication<Application>().getString(R.string.net_connect_ok)
                } else {
                    getApplication<Application>().getString(R.string.net_connect_fail, msg)
                }
            )
        }
    }

    /** Opens a remote entry: folder → navigate, media → stream-play, image → cached viewer, APK → install, else ask to download. */
    fun openNetEntry(entry: NetEntry) {
        val s = netSession ?: return
        if (entry.isDir) {
            navigateNet(entry.path)
            return
        }
        val mime = entry.mime
        when {
            mime.startsWith("video") || mime.startsWith("audio") -> playNet(entry)
            mime.startsWith("image") -> viewNetImage(entry)
            mime == "application/vnd.android.package-archive" -> installNetApk(entry)
            else -> askNetDownload(entry)
        }
    }

    /** Downloads a remote APK into the cache, then opens the system package installer. */
    fun installNetApk(entry: NetEntry) {
        val s = netSession ?: return
        viewModelScope.launch {
            val context = getApplication<Application>()
            cancelTransfer.set(false)
            val total = entry.size.coerceAtLeast(1)
            val title = context.getString(R.string.net_downloading)
            transfer = TransferState(title, entry.name, 0, total)
            // Mirror the transfer in the notification shade: switching away
            // used to hide all feedback until the file was already done.
            TransferNotifier.start(context, title, entry.name, total)
            val dest = withContext(Dispatchers.IO) {
                val dir = File(context.cacheDir, "apk").apply { mkdirs() }
                val d = File(dir, FileUtils.uniqueName(dir, entry.name))
                if (!NetClient.download(
                        s.share, entry.path, d,
                        isCancelled = { cancelTransfer.get() },
                        onProgress = progress@{ done ->
                            TransferNotifier.progress(context, title, entry.name, done, total)
                            val t = transfer ?: return@progress
                            transfer = TransferState(t.title, t.current, done, total)
                        },
                    )
                ) {
                    return@withContext null
                }
                if (cancelTransfer.get()) {
                    d.delete()
                    return@withContext null
                }
                // Integrity check: remote size (when known) must match the cache copy.
                val rs = NetClient.size(s.share, entry.path)
                if (rs != null && rs != d.length()) {
                    d.delete()
                    return@withContext null
                }
                d
            }
            TransferNotifier.finish(context)
            transfer = null
            if (cancelTransfer.get()) {
                _messages.emit(context.getString(R.string.transfer_cancelled))
                return@launch
            }
            val f = dest ?: run {
                _messages.emit(context.getString(R.string.net_download_fail))
                return@launch
            }
            openInstaller(context, f)
        }
    }

    // ---- Remote selection & actions ----

    fun toggleNetSelect(path: String) {
        val sel = netSelected.toMutableSet()
        if (!sel.add(path)) sel.remove(path)
        netSelected = sel
    }

    fun clearNetSelect() {
        netSelected = emptySet()
    }

    fun selectAllNet() {
        netSelected = netEntries.map { it.path }.toSet()
    }

    fun selectInverseNet() {
        val all = netEntries.map { it.path }.toSet()
        netSelected = all.filter { it !in netSelected }.toSet()
    }

    /**
     * Copies or cuts exactly [paths] to the clipboard.
     *
     * The paths are explicit because the caller knows which one the user aimed
     * at: this used to prefer `netSelected` over the row-menu target, so tapping
     * ⋮ → 删除 on file B while A was selected deleted A instead.
     */
    fun setNetClipboard(paths: Collection<String>, isCut: Boolean) {
        val s = netSession ?: return
        if (paths.isEmpty()) return
        clipboard = Clipboard(paths.toList(), isCut, net = true, share = s.share)
        clearNetSelect()
        android.util.Log.d("NextFileTX", "setNetClipboard isCut=$isCut paths=$paths share=${s.share.name}")
    }

    fun askNetDownload(entry: NetEntry) {
        netDownloadAsk = entry
    }

    fun confirmNetDownload() {
        val e = netDownloadAsk ?: return
        netDownloadAsk = null
        downloadNet(e)
    }

    fun cancelNetDownload() {
        netDownloadAsk = null
    }

    /** Confirmation for exactly these remote paths (bar = selection, menu = one row). */
    fun requestDeleteNet(paths: Collection<String>) {
        if (paths.isEmpty()) return
        netDeleteAsk = paths.toList()
    }

    fun confirmNetDelete() {
        val paths = netDeleteAsk
        netDeleteAsk = emptyList()
        if (paths.isEmpty()) return
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                val s = netSession?.share ?: return@withContext false
                var all = true
                for (p in paths) {
                    if (!NetClient.delete(s, p)) all = false
                }
                all
            }
            netSelected = emptySet()
            netMenuTarget = null
            refreshNet()
            _messages.emit(
                getApplication<Application>().getString(
                    if (ok) R.string.msg_delete_success else R.string.msg_delete_failed
                )
            )
        }
    }

    fun cancelNetDelete() {
        netDeleteAsk = emptyList()
    }

    fun requestNetRename(entry: NetEntry) {
        netRenameTarget = entry
    }

    fun confirmNetRename(newName: String) {
        val entry = netRenameTarget ?: return
        val s = netSession ?: return
        netRenameTarget = null
        if (newName.isBlank() || newName == entry.name) return
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                NetClient.rename(s.share, entry.path, newName.trim())
            }
            refreshNet()
            _messages.emit(
                getApplication<Application>().getString(
                    if (ok) R.string.msg_created else R.string.msg_rename_failed
                )
            )
        }
    }

    fun cancelNetRename() {
        netRenameTarget = null
    }

    /** Pastes the clipboard into the current remote folder (local sources upload, remote sources re-upload). */
    fun pasteNet() {
        val s = netSession ?: return
        val cb = clipboard ?: return
        android.util.Log.e("NextFileTX", "pasteNet share=${s.share.name} path=${s.path} net=${cb.net} cut=${cb.isCut} paths=${cb.paths}")
        val title = getApplication<Application>().getString(
            if (cb.isCut) R.string.transfer_moving else R.string.transfer_copying
        )
        runNetTransfer(title, cb, s.share, s.path) { success ->
            if (success) clipboard = null
            refreshNet()
            if (success) clearNetSelect()
        }
    }

    /**
     * Hybrid transfer for every combination of local/remote source and target.
     * [destShare] == null means [dest] is a local directory; otherwise [dest] is
     * a server-relative path on that share.
     */
    private fun runNetTransfer(
        title: String,
        cb: Clipboard,
        destShare: NetShare?,
        dest: String,
        skip: Boolean = false,
        onDone: (Boolean) -> Unit,
    ) {
        android.util.Log.d("NextFileTX", "runNetTransfer destShare=${destShare?.name} dest=$dest cb.net=${cb.net} paths=${cb.paths} skip=$skip")
        cancelTransfer.set(false)
        // transfer must NOT be set here: the conflict check below may branch to
        // the dialog, and a stale progress box used to stay on screen after Skip
        // with a dead coroutine (nothing to cancel -> stuck forever).
        viewModelScope.launch {
            val app = getApplication<Application>()
            val cacheDir = File(app.cacheDir, "nettx").apply { mkdirs() }
            /** Where item [p] lands on the destination share. */
            fun remoteTargetFor(p: String): String =
                (if (dest.endsWith("/")) dest else "$dest/") +
                    (p.trimEnd('/').substringAfterLast('/').takeIf { it.isNotEmpty() } ?: "download")
            /** Where item [p] lands locally. */
            fun localTargetFor(p: String): File =
                File(dest, p.trimEnd('/').substringAfterLast('/').takeIf { it.isNotEmpty() } ?: "download")
            // Conflict check must run off the main thread: the probe issues
            // network PROPFINDs and the main thread blocks them, which silently
            // skipped the overwrite prompt for local->remote transfers.
            //
            // An unanswered probe counts as a conflict. It used to be read as
            // "nothing there", which skipped the confirmation and then let the
            // failure cleanup delete a remote file that had been fine.
            val hasConflict = withContext(Dispatchers.IO) {
                when {
                    cb.net && destShare == null -> cb.paths.any { localTargetFor(it).exists() }
                    destShare == null -> false
                    else -> cb.paths.any { netProbe(destShare, remoteTargetFor(it)) != false }
                }
            }
            if (hasConflict && !cb.overwrite && !skip) {
                android.util.Log.e("NextFileTX", "CONFLICT destShare=${destShare?.name} dest=$dest")
                transferConflict = TransferConflict(title, cb, dest, onDone, destShare)
                return@launch
            }
            android.util.Log.e("NextFileTX", "NO-CONFLICT destShare=${destShare?.name} dest=$dest overwrite=${cb.overwrite}")
            transfer = TransferState(title, "", 0, 0)
            var skipped = 0
            var doneItems = 0
            val failed = ArrayList<String>()
            // Items still to be transferred when the run stops early: the failed
            // one plus everything after it. Put back into the clipboard so a retry
            // covers exactly what is left, instead of re-sending what already moved.
            var remaining = emptyList<String>()
            // Local paths this run created, with the name the file really got.
            // Indexing [dest]/源文件名 is wrong the moment a name collision
            // renames the target to "名字 (1).ext": the row then points at the
            // source (or nowhere), and the copy stays invisible to the
            // categories and the name search until the next full scan — which is
            // exactly "副本还在文件夹里，却搜不到".
            val idxTargets = ArrayList<File>()
            val result = withContext(Dispatchers.IO) {
                var allOk = true
                if (cancelTransfer.get()) {
                    remaining = cb.paths
                    return@withContext false
                }
                // Total work: bytes (recursive for remote sources).
                //
                // The recursive walk is what made cancelling a large transfer
                // look broken: it visits every directory over the network
                // before the first byte is copied, and it never looked at the
                // cancel flag, so with thousands of files the press did nothing
                // for minutes. It now stops on the flag (and the pass returns
                // immediately below if the walk was stopped).
                val totalAll = if (cb.net) {
                    cb.paths.sumOf { netTotalBytes(cb.share!!, it) { cancelTransfer.get() } }
                        .coerceAtLeast(1)
                } else {
                    cb.paths.sumOf { FileUtils.totalBytes(File(it)) }.coerceAtLeast(1)
                }
                if (cancelTransfer.get()) {
                    remaining = cb.paths
                    return@withContext false
                }
                // Everything this run created, so a cancel can take back the
                // whole batch instead of leaving the first few files behind.
                // Overwritten targets are deliberately not listed: they existed
                // before and their previous content is already gone.
                val createdLocal = ArrayList<File>()
                val createdRemote = ArrayList<Pair<NetShare, String>>()
                var doneAll = 0L
                val isCancelled = { cancelTransfer.get() }
                for ((index, p) in cb.paths.withIndex()) {
                    if (cancelTransfer.get()) {
                        allOk = false
                        remaining = cb.paths.drop(index)
                        break
                    }
                    val name = p.trimEnd('/').substringAfterLast('/').takeIf { it.isNotEmpty() } ?: "download"
                    // Per item, not per batch. The old code shared one flag: the
                    // first failure made the cleanup of every later item run —
                    // deleting the files that had just copied successfully — and
                    // made a cut skip deleting their sources. That is how a
                    // failed transfer ended up losing data at both ends.
                    var itemOk = false
                    if (cb.net && destShare == null) {
                        // Remote -> local
                        val target = localTargetFor(p)
                        val targetBefore = target.exists()
                        if (skip && targetBefore) {
                            skipped++
                            continue
                        }
                        itemOk = downloadRemoteTree(cb.share!!, p, File(dest), cacheDir, isCancelled,
                            onFile = { cur, bytes ->
                                doneAll += bytes
                                transfer = TransferState(title, cur, doneAll, totalAll)
                                TransferNotifier.progress(app, title, cur, doneAll, totalAll)
                            },
                            onBytes = { cur, done ->
                                transfer = TransferState(title, cur, doneAll + done, totalAll)
                                TransferNotifier.progress(app, title, cur, doneAll + done, totalAll)
                            },
                        )
                        if (!itemOk && !targetBefore) {
                            // The files themselves are written under a temp name,
                            // but a tree copy creates its folders as it goes.
                            FileUtils.deleteRecursive(target)
                        }
                        if (itemOk) {
                            idxTargets.add(target)
                            if (!targetBefore) createdLocal.add(target)
                        }
                    } else if (cb.net) {
                        // Remote -> remote (via local cache)
                        val share = destShare!!
                        val remoteTarget = remoteTargetFor(p)
                        val probe = netProbe(share, remoteTarget)
                        if (skip && probe == true) {
                            skipped++
                            continue
                        }
                        itemOk = copyRemoteTree(cb.share!!, p, share, remoteTarget, cacheDir, isCancelled) { cur, bytes ->
                            doneAll += bytes
                            transfer = TransferState(title, cur, doneAll, totalAll)
                            TransferNotifier.progress(app, title, cur, doneAll, totalAll)
                        }
                        // Only a target the probe *knows* did not exist may be
                        // removed: an unanswered probe is not permission to delete.
                        if (!itemOk && probe == false) NetClient.delete(share, remoteTarget)
                        if (itemOk && probe != true) createdRemote.add(share to remoteTarget)
                    } else if (destShare == null) {
                        // Local -> local (the same path `paste()` uses)
                        val src = File(p)
                        val dstDir = File(dest)
                        val targetName = if (cb.overwrite) src.name
                        else FileUtils.uniqueName(dstDir, src.name)
                        val targetFile = File(dstDir, targetName)
                        if (targetFile.absolutePath == src.absolutePath) continue
                        val existedBefore = targetFile.exists()
                        if (skip && existedBefore) {
                            skipped++
                            continue
                        }
                        var prev = 0L
                        itemOk = FileUtils.copyRecursive(
                            src, dstDir, targetName,
                            isCancelled = isCancelled,
                        ) { done, _, cur ->
                            doneAll += done - prev
                            prev = done
                            transfer = TransferState(title, cur, doneAll, totalAll)
                        }
                        if (!itemOk && !existedBefore) FileUtils.deleteRecursive(targetFile)
                        if (itemOk) {
                            idxTargets.add(targetFile)
                            if (!existedBefore) createdLocal.add(targetFile)
                        }
                    } else {
                        // Local -> remote
                        val share = destShare!!
                        val src = File(p)
                        val remoteTarget = remoteTargetFor(p)
                        val probe = netProbe(share, remoteTarget)
                        if (skip && probe == true) {
                            skipped++
                            continue
                        }
                        itemOk = uploadLocalTree(src, share, remoteTarget, isCancelled,
                            onFile = { cur, bytes ->
                                doneAll += bytes
                                transfer = TransferState(title, cur, doneAll, totalAll)
                                TransferNotifier.progress(app, title, cur, doneAll, totalAll)
                            },
                            onBytes = { cur, done ->
                                transfer = TransferState(title, cur, doneAll + done, totalAll)
                                TransferNotifier.progress(app, title, cur, doneAll + done, totalAll)
                            },
                        )
                        if (!itemOk && probe == false) NetClient.delete(share, remoteTarget)
                        if (itemOk && probe != true) createdRemote.add(share to remoteTarget)
                    }
                    // Cut: drop the source only after a verified copy of this
                    // item, never because an *earlier* item succeeded or failed.
                    if (itemOk && cb.isCut && !cancelTransfer.get()) {
                        val removed = if (cb.net) NetClient.delete(cb.share!!, p)
                        else FileUtils.deleteRecursive(File(p))
                        if (!removed) itemOk = false
                    }
                    if (!itemOk) {
                        allOk = false
                        failed.add(name)
                        remaining = cb.paths.drop(index)
                        break
                    }
                    doneItems++
                }
                if (!allOk && cancelTransfer.get() && !cb.isCut) {
                    // A cancelled *copy* takes back everything it created.
                    // Before, only the file in flight was removed, so cancelling
                    // a ten-file copy left the first seven behind — a
                    // half-finished folder is not "partly done", it is a mess
                    // the user has to clean up by hand.
                    //
                    // Two deliberate exclusions: a *move* (its sources for the
                    // completed files are already gone, so deleting the copies
                    // would destroy data) and a genuine failure (nothing was
                    // cancelled, so what did arrive is kept).
                    val sources = cb.paths.toHashSet()
                    for (f in createdLocal.asReversed()) {
                        if (f.absolutePath in sources) continue
                        FileUtils.deleteRecursive(f)
                    }
                    for ((share, path) in createdRemote.asReversed()) {
                        NetClient.delete(share, path)
                    }
                    android.util.Log.e(
                        "NextFileTX",
                        "rollback local=${createdLocal.size} remote=${createdRemote.size}",
                    )
                }
                allOk && !cancelTransfer.get()
            }
            transfer = null
            // Only removes the card; a transfer that never moved bytes (all
            // skipped, or entirely local) never posted one.
            TransferNotifier.finish(app)
            // Keep the local index in step with the disk. This runs for a failed
            // or cancelled run too: a *move* has no rollback, so the items it
            // finished are already gone, and their rows would otherwise stay in
            // the categories and in the name search for good.
            var purged = false
            withContext(Dispatchers.IO) {
                // Index what actually landed: the file (or the whole copied
                // folder), under the name it really got. Without this a copy
                // whose name collided was never searchable.
                for (t in idxTargets) if (t.exists()) FileIndexDb.putTree(app, t)
                // A remote source has no local row to drop; only a local cut can
                // leave one behind.
                if (!cb.net && cb.isCut) purged = reconcileAfterCut(app, cb.paths)
            }
            if (purged) forgetPaths(cb.paths)
            // A download or a copy adds rows, so the counts are stale too.
            invalidateCategoryUsage()
            onDone(result)
            if (!result && remaining.isNotEmpty() && remaining.size < cb.paths.size) {
                // Retry should cover what is left, not re-send what already moved.
                clipboard = cb.copy(paths = remaining)
            }
            val doneCount = doneItems
            val msg = when {
                failed.isNotEmpty() ->
                    getApplication<Application>().getString(
                        R.string.transfer_failed_partial, doneCount, failed.size,
                        failed.take(3).joinToString(", "),
                    )
                !result && cancelTransfer.get() ->
                    getApplication<Application>().getString(R.string.transfer_cancelled)
                !result ->
                    getApplication<Application>().getString(R.string.msg_operation_failed)
                skipped > 0 && doneCount == 0 ->
                    getApplication<Application>().getString(R.string.transfer_skipped_all, skipped)
                skipped > 0 ->
                    getApplication<Application>().getString(R.string.transfer_skipped_partial, doneCount, skipped)
                cb.isCut ->
                    getApplication<Application>().getString(R.string.msg_move_success)
                else ->
                    getApplication<Application>().getString(R.string.msg_copy_success)
            }
            _messages.emit(msg)
        }
    }

    /**
     * Does [path] exist on [share]? null means "the server did not answer".
     *
     * Three states, not two. Reporting a failed probe as "does not exist" made
     * the overwrite prompt disappear (silent replacement) and let the failure
     * cleanup delete a remote file that was still there.
     */
    private fun netProbe(share: NetShare, path: String): Boolean? {
        val r = try { NetClient.exists(share, path) } catch (e: Exception) { null }
        android.util.Log.e("NextFileTX", "netProbe ${share.name} path=$path => $r")
        return r
    }

    /** Recursively counts remote bytes under [path] (files' sizes; dirs count 0). */
    private fun netTotalBytes(
        share: NetShare,
        path: String,
        cancelled: () -> Boolean = { false },
    ): Long {
        // A plain file may not be listable (WebDAV returns an empty PROPFIND for
        // single files), so probe the type first and use its size directly.
        // Without this the total collapsed to 1 and the dialog showed 100% / 1 B.
        if (cancelled()) return 0
        val isDir = try { NetClient.isDir(share, path) } catch (e: Exception) { null }
        if (isDir == false) {
            val s = try { NetClient.size(share, path) } catch (e: Exception) { null }
            return (s ?: 1L).coerceAtLeast(1)
        }
        var n = 0L
        try {
            for (e in NetClient.list(share, path)) {
                // The walk visits every directory over the network before the
                // first byte is copied. On a large tree that is minutes, and it
                // used to ignore the cancel button completely — which is why
                // cancelling a many-file transfer appeared to do nothing.
                if (cancelled()) break
                n += if (e.isDir) netTotalBytes(share, e.path, cancelled) else e.size
            }
        } catch (e: Exception) {
            // ignore; a single unit remains
        }
        return n.coerceAtLeast(1)
    }

    /** Downloads a remote file/dir tree into the local [destDir]; verifies sizes. */
    private fun downloadRemoteTree(
        share: NetShare,
        remotePath: String,
        destDir: File,
        cacheDir: File,
        cancelled: () -> Boolean,
        onFile: (String, Long) -> Unit,
        onBytes: (String, Long) -> Unit = { _, _ -> },
    ): Boolean {
        if (cancelled()) {
            android.util.Log.e("NextFileTX", "dRTree cancelled entry remote=$remotePath")
            return false
        }
        // Single file: a PROPFIND listing of a plain file is empty on WebDAV and
        // non-enumerable on SMB/FTP, so probe the type first and fetch directly.
        val isDir = try { NetClient.isDir(share, remotePath) } catch (e: Exception) { null }
        val name = remotePath.trimEnd('/').substringAfterLast('/').takeIf { it.isNotEmpty() } ?: "download"
        if (isDir == false) {
            // destDir is the target directory; the file name is appended here once,
            // so a copy never creates an extra same-named folder around the file.
            val local = File(destDir, name)
            local.parentFile?.mkdirs()
            // The expected length is fetched *before* the transfer so it can be
            // checked before the file takes its real name: verifying afterwards
            // and deleting on a mismatch is what destroyed an existing target.
            val expect = NetClient.size(share, remotePath)
            var lastReport = 0L
            if (!NetClient.download(
                    share, remotePath, local,
                    isCancelled = cancelled,
                    onProgress = { done ->
                        if (done - lastReport >= 1_048_576) {
                            lastReport = done
                            onBytes(name, done)
                        }
                    },
                    expectedSize = expect,
                )
            ) {
                android.util.Log.e("NextFileTX", "dRTree single download failed remote=$remotePath cancelled=${cancelled()}")
                return false
            }
            onFile(name, local.length())
            return true
        }
        val entries = try {
            NetClient.list(share, remotePath)
        } catch (e: Exception) {
            return false
        }
        // The directory itself becomes a sub-folder under destDir.
        val topDir = File(destDir, name)
        topDir.mkdirs()
        return downloadRemoteDir(share, remotePath, topDir, cacheDir, cancelled, onFile, onBytes)
    }

    /** Downloads the children of remote [remotePath] directly into [destContainer]. */
    private fun downloadRemoteDir(
        share: NetShare,
        remotePath: String,
        destContainer: File,
        cacheDir: File,
        cancelled: () -> Boolean,
        onFile: (String, Long) -> Unit,
        onBytes: (String, Long) -> Unit = { _, _ -> },
    ): Boolean {
        val entries = try {
            NetClient.list(share, remotePath)
        } catch (e: Exception) {
            return false
        }
        if (entries.isEmpty()) return true
        for (e in entries) {
            if (cancelled()) {
                android.util.Log.e("NextFileTX", "dRDir cancelled at $remotePath/${e.name}")
                return false
            }
            val local = File(destContainer, e.name)
            if (e.isDir) {
                local.mkdirs()
                if (!downloadRemoteDir(share, e.path, local, cacheDir, cancelled, onFile, onBytes)) return false
            } else {
                local.parentFile?.mkdirs()
                val expect = NetClient.size(share, e.path)
                var lastReport = 0L
                if (!NetClient.download(
                        share, e.path, local,
                        isCancelled = cancelled,
                        onProgress = { done ->
                            if (done - lastReport >= 1_048_576) {
                                lastReport = done
                                onBytes(e.name, done)
                            }
                        },
                        expectedSize = expect,
                    )
                ) return false
                onFile(e.name, local.length())
            }
        }
        return true
    }

    /** Uploads a local file/dir tree to a remote share; verifies sizes. */
    private fun uploadLocalTree(
        src: File,
        destShare: NetShare,
        destRemote: String,
        cancelled: () -> Boolean,
        onFile: (String, Long) -> Unit,
        onBytes: (String, Long) -> Unit = { _, _ -> },
    ): Boolean {
        if (cancelled()) return false
        if (src.isDirectory) {
            // Tolerate "already there" (an overwrite) but fail loudly when the
            // folder really cannot be created — otherwise every file below it
            // fails one by one with a confusing error.
            if (!ensureRemoteDir(destShare, destRemote)) return false
            val children = src.listFiles() ?: return false
            for (c in children) {
                val childRemote = (if (destRemote.endsWith("/")) destRemote else "$destRemote/") + c.name
                if (!uploadLocalTree(c, destShare, childRemote, cancelled, onFile, onBytes)) return false
            }
            return true
        }
        var lastReport = 0L
        // Atomic on the server side: the body goes to a temp entry, its size is
        // verified, and only then is it renamed onto [destRemote]. A failed or
        // cancelled upload therefore leaves whatever was there untouched —
        // deleting [destRemote] on failure (as this used to) removed the user's
        // existing file whenever an overwrite did not complete.
        if (!NetClient.upload(
                destShare, destRemote, src,
                isCancelled = cancelled,
                onProgress = { done ->
                    if (done - lastReport >= 1_048_576) {
                        lastReport = done
                        onBytes(src.name, done)
                    }
                },
                expectedSize = src.length(),
            )
        ) return false
        onFile(src.name, src.length())
        return true
    }

    /** Creates [path] on [share]; "already exists" counts as success. */
    private fun ensureRemoteDir(share: NetShare, path: String): Boolean {
        if (NetClient.mkdir(share, path)) return true
        return try {
            NetClient.isDir(share, path) == true
        } catch (e: Exception) {
            false
        }
    }

    /** Copies a remote file/dir tree to another remote path via the local cache. */
    private fun copyRemoteTree(
        srcShare: NetShare,
        srcPath: String,
        destShare: NetShare,
        destRemote: String,
        cacheDir: File,
        cancelled: () -> Boolean,
        onFile: (String, Long) -> Unit,
    ): Boolean {
        if (cancelled()) return false
        val isDir = try { NetClient.isDir(srcShare, srcPath) } catch (e: Exception) { null }
        if (isDir == false) {
            // Single remote file -> cache and upload. destRemote already includes the file name.
            val name = srcPath.trimEnd('/').substringAfterLast('/').takeIf { it.isNotEmpty() } ?: "download"
            val tmp = File(cacheDir, "nettx_" + UUID.randomUUID().toString().replace("-", ""))
            return try {
                val expect = NetClient.size(srcShare, srcPath)
                if (!NetClient.download(srcShare, srcPath, tmp, cancelled, expectedSize = expect)) {
                    return false
                }
                if (!NetClient.upload(destShare, destRemote, tmp, cancelled, expectedSize = tmp.length())) {
                    return false
                }
                onFile(name, tmp.length())
                true
            } finally {
                tmp.delete()
            }
        }
        val entries = try {
            NetClient.list(srcShare, srcPath)
        } catch (e: Exception) {
            return false
        }
        // The target folder has to exist before anything is written under it.
        // This used to be created only when the source turned out to be empty,
        // so copying a non-empty folder to WebDAV or FTP always failed: MKCOL
        // does not create parents, and every child upload below 409'd.
        if (!ensureRemoteDir(destShare, destRemote)) return false
        for (e in entries) {
            if (cancelled()) return false
            val childDest = (if (destRemote.endsWith("/")) destRemote else "$destRemote/") + e.name
            if (e.isDir) {
                // The removal of the mkdir result check is what let a whole tree
                // "succeed" while every file inside it failed.
                if (!ensureRemoteDir(destShare, childDest)) return false
                if (!copyRemoteTree(srcShare, e.path, destShare, childDest, cacheDir, cancelled, onFile)) return false
            } else {
                val tmp = File(cacheDir, "nettx_" + UUID.randomUUID().toString().replace("-", ""))
                try {
                    val expect = NetClient.size(srcShare, e.path)
                    if (!NetClient.download(srcShare, e.path, tmp, cancelled, expectedSize = expect)) return false
                    if (!NetClient.upload(destShare, childDest, tmp, cancelled, expectedSize = tmp.length())) return false
                    onFile(e.name, tmp.length())
                } finally {
                    tmp.delete()
                }
            }
        }
        return true
    }

    /** Stream-plays a remote audio/video file through the local proxy (no download first). */
    fun playNet(entry: NetEntry) {
        val s = netSession ?: return
        val context = getApplication<Application>()
        viewModelScope.launch {
            // A listing that omits the length (some WebDAV servers) leaves
            // `size` at 0. The proxy derives Content-Length and Range support
            // from it, and a length-less MP4 response makes the player fail
            // with READ_POSITION_OUT_OF_RANGE, so the size is resolved on the
            // spot before the stream URL is handed out.
            val size = if (entry.size > 0) {
                entry.size
            } else {
                withContext(Dispatchers.IO) {
                    runCatching { NetClient.size(s.share, entry.path) }.getOrNull()
                } ?: 0L
            }
            var mintedUrl: String? = null
            try {
                val url = NetStream.playUrl(s.share, entry.path, entry.mime, size)
                    .also { mintedUrl = it }
                // Pick the MP4 parser before the player is built, exactly like
                // the local player does. Without this the remote file could
                // only be recognised as "stuck" by waiting for it, and that
                // wait is what surfaced as a compatibility toast. The probe
                // reads a few hundred KB around the box headers; when the
                // share is slow it gives up and the player falls back to its
                // stall watchdog. A file that already needed the tolerant
                // parser is remembered, so its next opens skip the probe too.
                if (size > 0 && isMp4Family(entry.name) &&
                    !com.nextfile.manager.player.EditListMemory.isTrap(
                        context,
                        NetStream.stableKey(url),
                    )
                ) {
                    val trapped = withContext(Dispatchers.IO) {
                        runCatching {
                            com.nextfile.manager.player.Mp4EditList.stallsOnStream(url, size)
                        }.getOrDefault(false)
                    }
                    if (trapped) {
                        com.nextfile.manager.player.EditListMemory.remember(
                            context,
                            NetStream.stableKey(url),
                        )
                    }
                }
                context.startActivity(
                    com.nextfile.manager.player.PlayerActivity.intentForUrl(
                        context, url, entry.name, entry.mime,
                        fileSize = size,
                        fileModified = entry.lastModified,
                    )
                )
            } catch (e: Exception) {
                // No player was started, so nothing will release the token.
                mintedUrl?.let { NetStream.releasePlayUrl(it) }
                emitMsg(R.string.msg_no_app)
            }
        }
    }

    /** Containers that carry an `elst` box at all; nothing else can hit the trap. */
    private fun isMp4Family(name: String): Boolean =
        when (name.substringAfterLast('.', "").lowercase()) {
            "mp4", "m4v", "mov", "3gp" -> true
            else -> false
        }

    /**
     * Shows remote images by streaming them through the local proxy (no download
     * first). Sibling images of the same folder are passed along so the viewer
     * can swipe prev/next instead of showing a lonely "1 / 1".
     */
    fun viewNetImage(entry: NetEntry) {
        val s = netSession ?: return
        val context = getApplication<Application>()
        var minted: List<String> = emptyList()
        try {
            val images = netEntries
                .filter { !it.isDir && it.mime.startsWith("image") }
                .toMutableList()
            if (images.none { it.path == entry.path }) images.add(entry)
            minted = images.map { NetStream.playUrl(s.share, it.path, it.mime, it.size) }
            val paths = minted
            val titles = images.map { it.name }
            val pos = images.indexOfFirst { it.path == entry.path }.coerceAtLeast(0)
            context.startActivity(
                com.nextfile.manager.image.ImageViewerActivity.intent(
                    context, paths, pos, titles,
                    sizes = images.map { it.size }.toLongArray(),
                    modifieds = images.map { it.lastModified }.toLongArray(),
                )
            )
            // The viewer owns these tokens now and releases them on close.
            minted = emptyList()
        } catch (e: Exception) {
            // Nobody will ever open these URLs: without this the viewer never
            // sees them, so nothing releases them and every failed launch parks
            // one job per sibling image.
            minted.forEach { NetStream.releasePlayUrl(it) }
            emitMsg(R.string.msg_no_app)
        }
    }

    /** Downloads a remote file to Downloads/ and opens it (media plays in the built-in player). */
    /**
     * Where a remote file lands when the user picks 下载 in the network tab.
     *
     * Everything used to be dropped straight into the root of Download, mixed
     * with whatever every other app saved there. Network downloads now get one
     * folder of their own. Copy/move to a local folder is untouched: there the
     * user picked the destination explicitly, so that destination wins.
     */
    fun networkDownloadDir(): File {
        val root = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val dir = File(root, NET_DOWNLOAD_DIR)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun downloadNet(entry: NetEntry) {
        if (entry.isDir) {
            // A folder is entered, not downloaded: "download" on a directory
            // row would otherwise have to mean "fetch the whole tree", which is
            // the multi-select action, not this one.
            navigateNet(entry.path)
            return
        }
        viewModelScope.launch {
            val dest = downloadToDownloadDir(entry) ?: return@launch
            // The file opens right after this, which is better proof than a
            // toast that would cover it.
            val item = FileItem.from(dest)
            when (item.type) {
                FileType.VIDEO, FileType.AUDIO -> openInPlayer(PaneKey.LEFT, item, listOf(item.path))
                FileType.IMAGE -> openImage(item)
                else -> openWithSystem(item)
            }
        }
    }

    /**
     * Shares one remote file: download first, then hand the local copy over.
     *
     * A share needs a real local file (FileProvider refuses a remote path), so
     * this cannot avoid the download. It does avoid *repeating* it: a copy in
     * Download/Network whose size still matches the remote file is reused,
     * because otherwise sharing the same file three times would leave
     * `name.ext`, `name (1).ext`, `name (2).ext` behind.
     *
     * A stale copy (remote file changed) is deliberately not reused.
     */
    fun shareNet(entry: NetEntry) {
        if (entry.isDir) return
        viewModelScope.launch {
            val cached = withContext(Dispatchers.IO) {
                val f = File(networkDownloadDir(), entry.name)
                if (!f.isFile) return@withContext null
                // A listing does not always carry the size (FTP/FTP-over-TLS
                // often omits it). Ask the server instead of assuming, because
                // a stale local copy must never be shared as if it were the
                // current file.
                val remoteSize = if (entry.size > 0) entry.size else {
                    try {
                        netSession?.let { NetClient.size(it.share, entry.path) } ?: 0L
                    } catch (e: Exception) {
                        0L
                    }
                }
                if (remoteSize > 0 && f.length() == remoteSize) f else null
            }
            val file = cached ?: downloadToDownloadDir(entry) ?: return@launch
            share(listOf(file.absolutePath))
        }
    }

    /**
     * Downloads [entry] into Download/Network and returns the landed file.
     *
     * Returns null on failure or cancellation; the message is emitted here so
     * every caller (下载 / 分享) reports the same way. Does **not** open the
     * file — that is `downloadNet`'s extra step.
     */
    private suspend fun downloadToDownloadDir(entry: NetEntry): File? {
        val s = netSession ?: return null
        val context = getApplication<Application>()
        // Same transfer dialog as copy/move: percentage, file name,
        // progress bar, and a Cancel button that cleans the partial file.
        cancelTransfer.set(false)
        val total = entry.size.coerceAtLeast(1)
        val title = context.getString(R.string.net_downloading)
        transfer = TransferState(title, entry.name, 0, total)
        TransferNotifier.start(context, title, entry.name, total)
        val result = withContext(Dispatchers.IO) {
            val dir = networkDownloadDir()
            val dest = File(dir, FileUtils.uniqueName(dir, entry.name))
            if (!NetClient.download(
                    s.share, entry.path, dest,
                    isCancelled = { cancelTransfer.get() },
                    onProgress = progress@{ done ->
                        TransferNotifier.progress(context, title, entry.name, done, total)
                        val t = transfer ?: return@progress
                        transfer = TransferState(t.title, t.current, done, total)
                    },
                )
            ) {
                return@withContext false to dest
            }
            if (cancelTransfer.get()) {
                // Cancelled: remove the partial download, nothing lingers.
                dest.delete()
                return@withContext false to dest
            }
            // Integrity check: remote size (when known) must match the local copy.
            val rs = NetClient.size(s.share, entry.path)
            if (rs != null && rs != dest.length()) {
                dest.delete()
                return@withContext false to dest
            }
            true to dest
        }
        TransferNotifier.finish(context)
        transfer = null
        val (ok, dest) = result
        if (!ok) {
            // Cancelled and real failures share the false return; tell them apart.
            if (cancelTransfer.get()) {
                _messages.emit(context.getString(R.string.transfer_cancelled))
            } else {
                _messages.emit(context.getString(R.string.net_download_fail))
            }
            return null
        }
        // A download is a new local file like any other: give it a row, or it
        // stays invisible to the categories and to search until the next scan.
        withContext(Dispatchers.IO) { FileIndexDb.putTree(context, dest) }
        // Say where it went: the download no longer lands in the root of
        // Download, so "I don't see it" would otherwise be a fair question.
        _messages.emit(
            context.getString(R.string.net_download_saved, "Download/$NET_DOWNLOAD_DIR")
        )
        return dest
    }

    fun addDeviceAsShare(device: LanDevice, type: ShareType) {
        netEditing = NetShare(
            id = UUID.randomUUID().toString(),
            type = type,
            name = device.name,
            host = device.host,
        )
        netAddOpen = true
    }

    private fun parentRemote(path: String): String {
        val t = path.trimEnd('/')
        if (t.isEmpty()) return "/"
        val schemeEnd = t.indexOf("://").takeIf { it >= 0 }?.plus(3) ?: 0
        val idx = t.lastIndexOf('/')
        if (idx < 0) return "/"
        val p = t.substring(0, idx).ifEmpty { "/" }
        return if (schemeEnd > 0 && p.length <= schemeEnd) t else p
    }

    private fun emitMsg(resId: Int) {
        viewModelScope.launch {
            _messages.emit(getApplication<Application>().getString(resId))
        }
    }

    @Suppress("unused")
    fun formatSize(bytes: Long): String = Formats.size(bytes)
}

/** Directory part of [path], without allocating a [File] (hot in list code). */
internal fun parentOfPath(path: String): String {
    val i = path.lastIndexOf('/')
    return if (i <= 0) "/" else path.substring(0, i)
}

/** Recursively collects up to [max] entries under [dir] whose name contains [q]. */
private fun searchRoot(
    dir: File,
    q: String,
    max: Int,
    excluded: List<String>,
    keep: (FileItem) -> Boolean = { true },
): List<FileItem> {
    val results = mutableListOf<FileItem>()
    fun walk(d: File, depth: Int) {
        if (results.size >= max || depth > 16) return
        val base = d.absolutePath
        if (FileIndexDb.skipTree(base) || FileIndexDb.isExcluded(base, excluded)) return
        val children = try {
            d.listFiles() ?: return
        } catch (e: Exception) {
            return
        }
        val dirs = ArrayList<File>(8)
        for (f in children) {
            val name = f.name
            if (name.startsWith(".")) continue
            val isDir = f.isDirectory
            if (name.contains(q, ignoreCase = true)) {
                // The type filter is applied while walking, not to the finished
                // list: `max` is a cap on *matches*, and re-filtering the cap
                // would turn "code only" into "the code files that happen to be
                // in the first 400 hits of everything".
                val item = FileItem.from(f)
                if (keep(item)) {
                    results.add(item)
                    if (results.size >= max) return
                }
            }
            if (isDir) dirs.add(f)
        }
        for (f in dirs) walk(f, depth + 1)
    }
    walk(dir, 0)
    return results
}

/**
 * Result broadcast of the share chooser.
 *
 * [MainViewModel.beginShare] hands the system an [android.app.PendingIntent]
 * sender; when the user picks a target the system sends this action back with
 * [Intent.EXTRA_CHOSEN_COMPONENT]. Dismissing the chooser sends nothing, which
 * is exactly the signal needed to keep the selection on a cancelled share.
 */
private const val SHARE_RESULT_ACTION = "com.nextfile.manager.SHARE_RESULT"
private const val SHARE_REQUEST = 0x5A1E
