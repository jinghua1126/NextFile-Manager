package com.nextfile.manager.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.Category
import androidx.compose.material.icons.outlined.CheckBox
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Deselect
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Sort
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.ViewAgenda
import androidx.compose.material.icons.outlined.ViewColumn
import androidx.compose.material.icons.outlined.ViewList
import androidx.compose.material.icons.outlined.ViewModule
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.activity.compose.BackHandler
import android.widget.Toast
import com.nextfile.manager.R
import com.nextfile.manager.StoragePermission
import com.nextfile.manager.util.SortBy
import com.nextfile.manager.util.ThemeManager
import com.nextfile.manager.util.ThemeMode
import com.nextfile.manager.util.ViewMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** App root: theme + permission gate + drawer + tabs + dialogs. */
@Composable
fun NextFileAppRoot() {
    val vm: MainViewModel = viewModel()
    com.nextfile.manager.util.StartupTrace.mark("vm-ready")
    androidx.compose.runtime.LaunchedEffect(Unit) {
        com.nextfile.manager.util.StartupTrace.mark("root-ready")
        com.nextfile.manager.util.StartupTrace.flush()
    }
    NextFileTheme(accentId = vm.themeColor, modeKey = vm.themeMode.key) {
        AppRootContent(vm)
    }
}

@Composable
private fun AppRootContent(vm: MainViewModel) {
    val context = LocalContext.current
    var tab by rememberSaveable { mutableStateOf(0) }
    var granted by rememberSaveable { mutableStateOf(StoragePermission.isGranted(context)) }
    val drawerState = rememberDrawerState(androidx.compose.material3.DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    // Process-wide lock state (see AppLock): read as a Compose state so the
    // overlay appears/disappears without recreating the Activity.
    val locked = com.nextfile.manager.security.AppLock.locked

    // A drawer left open behind the lock screen would be reachable by an edge
    // swipe; close it as soon as the lock engages.
    LaunchedEffect(locked) {
        if (locked) drawerState.close()
    }

    // Back key: press twice within 2s to exit the app.
    var lastBackPress by remember { mutableStateOf(0L) }
    BackHandler {
        // Back leaves selection mode before it does anything else: with rows
        // highlighted it used to arm the "press back again to exit" timer, which
        // reads as a dead button. One press, one visible change.
        when {
            vm.isSelecting() -> {
                vm.clearAllSelections()
                return@BackHandler
            }
            vm.categorySelected.isNotEmpty() -> {
                vm.clearCategorySelection()
                return@BackHandler
            }
            vm.netSelected.isNotEmpty() -> {
                vm.clearNetSelect()
                return@BackHandler
            }
            vm.searchSelected.isNotEmpty() || vm.ftSelected.isNotEmpty() -> {
                vm.clearSearchSelection()
                vm.clearFtSelection()
                return@BackHandler
            }
        }
        // Inside a cloud album, back leaves the category entirely: walking up
        // the remote folder tree is the breadcrumb's job, so one press must
        // not land on a screen the user did not ask for.
        if (tab == 2 && vm.imageMode == MainViewModel.ImageMode.CLOUD && vm.photoAlbumOpen != null) {
            vm.closeCategory()
            return@BackHandler
        }
        // Sub-pages opened from a tab return to it instead of arming the
        // "press back again to exit" timer.
        val parent = when (tab) {
            9 -> 8
            10 -> 3
            11 -> 2
            else -> -1
        }
        if (parent >= 0) {
            tab = parent
            return@BackHandler
        }
        // Inside a folder, back means "up" — the way every file manager on the
        // platform behaves. Without this the handler went straight to "press
        // again to exit", so leaving a deep folder with the back key closed the
        // app instead.
        if (tab == 0 && vm.canGoUp()) {
            vm.goUp(vm.activePane)
            return@BackHandler
        }
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastBackPress < 2000) {
            (context as? android.app.Activity)?.finish()
        } else {
            lastBackPress = now
            Toast.makeText(context, R.string.press_back_again, Toast.LENGTH_SHORT).show()
        }
    }

    LaunchedEffect(Unit) {
        vm.messages.collect { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
    }

    // Switching back to Files re-syncs the folder listing automatically.
    LaunchedEffect(tab) {
        if (tab == 0) vm.autoRefreshBoth()
    }

    // Returning to the app (resume) re-syncs the listing and re-checks the lock.
    // The lock check lives here, not in the Activity, so it also runs when the
    // user comes back from the editor/player (no new Activity is created).
    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                vm.autoRefreshBoth()
                com.nextfile.manager.security.AppLock.refresh(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(granted) {
        while (!granted) {
            if (StoragePermission.isGranted(context)) granted = true
            delay(1500)
        }
    }

    if (!granted) {
        PermissionScreen(onLater = { granted = true })
        return
    }

    // Window background.
    //
    // Gradient themes used to paint the *whole window* with the raw accent
    // gradient, which meant the transparent app bar picked up the first
    // (saturated) stop while the list below sat on a 90%-white tint — the bar
    // looked like a different app. The window now always uses the first pane
    // colour; gradient themes express themselves through the app bar and the
    // bottom bar, which are painted explicitly.
    val accent = ThemeManager.accent(vm.themeColor)
    val sysDark = isSystemInDarkTheme()
    val dark = when (vm.themeMode) {
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
        ThemeMode.SYSTEM -> sysDark
    }
    // Gradient themes are painted *inside each pane* (so both panes keep their
    // own depth step), and the window carries the same wash for the pages that
    // have no pane of their own (categories, settings, network, search).
    val scheme = MaterialTheme.colorScheme
    val grad: Pair<Color, Color>? =
        if (accent.isGradient) (accent.gradFrom!! to accent.gradTo!!) else null
    val backgroundModifier = Modifier.background(
        PanePalette.brush(scheme, 0, grad?.first, grad?.second)
    )

    // The activity is not edge-to-edge, so the status bar strip is painted by the
    // window, not by Compose: without this it stayed plain white above a themed
    // app bar (or black above a light one). Match it to the app bar.
    val barColor = PanePalette.top(scheme, 0, grad?.first)
    val view = androidx.compose.ui.platform.LocalView.current
    androidx.compose.runtime.SideEffect {
        val window = (view.context as? android.app.Activity)?.window ?: return@SideEffect
        @Suppress("DEPRECATION")
        run { window.statusBarColor = barColor.toArgb() }
    }

    CompositionLocalProvider(LocalPaneGradient provides grad) {
    Box(
        Modifier
            .fillMaxSize()
            .then(backgroundModifier)
    ) {
        ModalNavigationDrawer(
            drawerState = drawerState,
            gesturesEnabled = !locked,
            drawerContent = {
                StorageDrawer(
                    vm,
                    onOpenTab = { tab = it },
                    onClose = { scope.launch { drawerState.close() } },
                )
            },
        ) {
            Scaffold(
                containerColor = Color.Transparent,
                topBar = {
                AppBarSurface(accent, dark) {
                    when (tab) {
                        0 -> FilesTopBar(vm) { scope.launch { drawerState.open() } }
                        1 -> SimpleTopBar(stringResource(R.string.nav_network))
                        2 -> SimpleTopBar(stringResource(R.string.nav_categories))
                        3 -> SimpleTopBar(stringResource(R.string.nav_search))
                        4 -> SimpleTopBar(stringResource(R.string.nav_favorites))
                        5 -> SimpleTopBar(stringResource(R.string.nav_system))
                        6 -> RecycleTopBar(vm) { tab = 0 }
                        8 -> SimpleTopBar(stringResource(R.string.nav_localsend))
                        9 -> BackTopBar(stringResource(R.string.ls_settings_title)) { tab = 8 }
                        10 -> BackTopBar(stringResource(R.string.ft_settings_title)) { tab = 3 }
                        11 -> BackTopBar(stringResource(R.string.photo_settings_title)) { tab = 2 }
                        else -> SimpleTopBar(stringResource(R.string.nav_settings))
                    }
                }
            },
            bottomBar = {
                val showNav = !(tab == 0 && hasSelection(vm))
                if (showNav) {
                    // Light mode: the bottom bar is a *deep* version of the accent
                    // (solid) or of the two gradient stops, so white icons read at
                    // 4.6:1 instead of the ~1.9:1 the raw pastel gave. Dark mode
                    // keeps the uniform dark bar with themed icons.
                    val navFrom = if (dark) null else ThemeManager.fillBehind(
                        accent.gradFrom ?: accent.light, Color.White, 4.6f
                    )
                    val navTo = if (dark) null else ThemeManager.fillBehind(
                        accent.gradTo ?: accent.light, Color.White, 4.6f
                    )
                    val navBrush = if (accent.isGradient && !dark && navFrom != null && navTo != null) {
                        Brush.horizontalGradient(listOf(navFrom, navTo))
                    } else null
                    val navColors = if (!dark) NavigationBarItemDefaults.colors(
                        selectedIconColor = Color.White,
                        selectedTextColor = Color.White,
                        indicatorColor = Color.White.copy(alpha = 0.20f),
                        unselectedIconColor = Color.White.copy(alpha = 0.80f),
                        unselectedTextColor = Color.White.copy(alpha = 0.80f),
                    ) else NavigationBarItemDefaults.colors()
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .then(if (navBrush != null) Modifier.background(navBrush) else Modifier)
                    ) {
                    NavigationBar(
                        // Dark mode steps one level below the content pane
                        // instead of using the scheme's pure black surface, so
                        // the bar keeps the same colour family as the lists.
                        containerColor = when {
                            navBrush != null -> Color.Transparent
                            !dark -> navFrom ?: accent.light
                            else -> paneSurface(1)
                        },
                    ) {
                        NavigationBarItem(
                            selected = tab == 0,
                            onClick = { tab = 0 },
                            icon = { Icon(Icons.Outlined.Folder, null, Modifier.size(24.dp)) },
                            label = { Text(stringResource(R.string.nav_files), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
                            colors = navColors,
                        )
                        NavigationBarItem(
                            selected = tab == 1,
                            onClick = { tab = 1 },
                            icon = { Icon(Icons.Outlined.Cloud, null, Modifier.size(24.dp)) },
                            label = { Text(stringResource(R.string.nav_network), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
                            colors = navColors,
                        )
                        NavigationBarItem(
                            selected = tab == 2,
                            onClick = { tab = 2 },
                            icon = { Icon(Icons.Outlined.Category, null, Modifier.size(24.dp)) },
                            label = { Text(stringResource(R.string.nav_categories), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
                            colors = navColors,
                        )
                        NavigationBarItem(
                            selected = tab == 4,
                            onClick = { tab = 4 },
                            icon = { Icon(Icons.Outlined.Star, null, Modifier.size(24.dp)) },
                            label = { Text(stringResource(R.string.nav_favorites), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
                            colors = navColors,
                        )
                        NavigationBarItem(
                            selected = tab == 3,
                            onClick = { tab = 3 },
                            icon = { Icon(Icons.Outlined.Search, null, Modifier.size(24.dp)) },
                            label = { Text(stringResource(R.string.nav_search), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
                            colors = navColors,
                        )
                    }
                    }
                }
            },
        ) { padding ->
            // Keep each tab's composable state (list scroll positions, open
            // menus...) alive across tab switches, so returning to Files shows
            // the same scroll position the user left it at.
            val tabStateHolder = rememberSaveableStateHolder()
            Box(
                Modifier
                    .padding(padding)
                    .fillMaxSize(),
            ) {
                tabStateHolder.SaveableStateProvider(tab) {
                    when (tab) {
                        0 -> FilesContent(vm)
                        1 -> if (vm.netSession != null) NetworkBrowserScreen(vm) else NetworkScreen(vm)
                        2 -> CategoriesScreen(
                            vm,
                            onOpenDir = { path ->
                                vm.openDirFromTab(path)
                                tab = 0
                            },
                            onOpenPhotoSettings = { tab = 11 },
                        )
                        3 -> SearchScreen(
                            vm,
                            onOpenDir = { path ->
                                vm.openDirFromTab(path)
                                tab = 0
                            },
                            onOpenFtSettings = { tab = 10 },
                        )
                        4 -> FavoritesScreen(
                            vm,
                            onOpenDir = { path ->
                                vm.openDirFromTab(path)
                                tab = 0
                            },
                            onOpenNet = { fav ->
                                vm.openNetFavorite(fav)
                                tab = 1
                            },
                        )
                        5 -> SystemInfoScreen()
                        6 -> RecycleBinScreen(vm)
                        8 -> LocalSendScreen(vm, onOpenSettings = { tab = 9 })
                        9 -> LocalSendSettingsScreen()
                        10 -> FullTextSettingsScreen(vm)
                        11 -> PhotoSettingsScreen(vm)
                        else -> SettingsScreen(vm)
                    }
                }
            }
        }
        // Dialogs are separate windows and would float *above* the lock overlay,
        // so they are simply not composed while locked. Their state lives in the
        // ViewModel and comes back untouched after unlocking.
        if (!locked) DialogsHost(vm)
        if (locked) {
            LockOverlay(onUnlocked = { })
        }
        }
    }
    }
}

private fun hasSelection(vm: MainViewModel): Boolean =
    // One logical selection over both panes; collapsing to a single pane clears
    // the hidden side (MainViewModel.dropHiddenSelection), so this cannot be a
    // stale, invisible selection.
    vm.isSelecting()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FilesTopBar(vm: MainViewModel, onMenu: () -> Unit) {
    // Sort / grid / paste / more now live on every pane's own toolbar
    // (see FileBrowserPane.PaneToolbar); this bar only keeps the drawer
    // entry and the dual-pane toggle.
    TopAppBar(
        title = {},
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = Color.Transparent,
            scrolledContainerColor = Color.Transparent,
        ),
        navigationIcon = {
            IconButton(onClick = onMenu) {
                Icon(Icons.Outlined.Menu, contentDescription = stringResource(R.string.action_menu))
            }
        },
        actions = {
            // Dual/single pane toggle: only shown when the dual-pane mode is
            // allowed in Settings; off = locked to a single pane.
            if (vm.dualPaneAllowed) {
                TextButton(onClick = { vm.toggleDualPane() }) {
                    Icon(
                        if (vm.dualPane) Icons.Outlined.ViewColumn else Icons.Outlined.ViewAgenda,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        stringResource(
                            if (vm.dualPane) R.string.action_dual_pane else R.string.action_single_pane
                        ),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        },
    )
}

@Composable
private fun PathCrumbs(path: String, onNavigate: (String) -> Unit) {
    val crumbs = remember(path) { buildCrumbs(path) }
    LazyRow(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        itemsIndexed(crumbs) { i, crumb ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable { onNavigate(crumb.path) }
                    .padding(horizontal = 4.dp, vertical = 6.dp),
            ) {
                if (i > 0) {
                    Icon(
                        Icons.Outlined.ChevronRight, null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    crumb.label,
                    maxLines = 1,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (i == crumbs.lastIndex) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
    }
}

private data class Crumb(val label: String, val path: String)

private fun buildCrumbs(path: String): List<Crumb> {
    val parts = path.split('/').filter { it.isNotEmpty() }
    val crumbs = ArrayList<Crumb>()
    if (path.startsWith("/")) crumbs.add(Crumb("/", "/"))
    var acc = ""
    parts.forEach { p ->
        acc += "/$p"
        crumbs.add(Crumb(p, acc))
    }
    if (crumbs.isEmpty()) crumbs.add(Crumb("/", "/"))
    return crumbs
}

/** Top bar with a back arrow, used by the pages nested one level deep. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BackTopBar(title: String, onBack: () -> Unit) {
    TopAppBar(
        title = { Text(title) },
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = stringResource(R.string.action_up))
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = Color.Transparent,
            scrolledContainerColor = Color.Transparent,
        ),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SimpleTopBar(title: String) {
    TopAppBar(
        title = { Text(title) },
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = Color.Transparent,
            scrolledContainerColor = Color.Transparent,
        ),
    )
}

/**
 * Recycle bin header: back, the count in the title, then the three actions.
 *
 * The screen used to draw its own header row directly under this app bar, so
 * "Recycle bin" appeared twice and the actions sat in a second, unstyled row.
 * Everything lives in the app bar now — one title, one row of actions, in the
 * order they are used: select several, restore everything, wipe the bin.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RecycleTopBar(vm: MainViewModel, onBack: () -> Unit) {
    val selecting = vm.recycleSelectMode
    TopAppBar(
        title = {
            Text(
                stringResource(
                    if (selecting) R.string.recycle_selected else R.string.recycle_placeholder,
                    if (selecting) vm.recycleSelected.size else vm.recycleItems.size,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        navigationIcon = {
            if (selecting) {
                IconButton(onClick = { vm.exitRecycleSelect() }) {
                    Icon(
                        Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.btn_cancel),
                    )
                }
            } else {
                IconButton(onClick = onBack) {
                    Icon(
                        Icons.AutoMirrored.Outlined.ArrowBack,
                        contentDescription = stringResource(R.string.action_up),
                    )
                }
            }
        },
        actions = {
            if (selecting) {
                // One button for both directions: ticking every row used to
                // disable it ("selected < total" false), leaving no way to clear
                // the ticks short of leaving multi-select mode.
                val allSelected = vm.recycleItems.isNotEmpty() &&
                    vm.recycleSelected.size >= vm.recycleItems.size
                IconButton(
                    onClick = { vm.toggleSelectAllRecycle() },
                    enabled = vm.recycleItems.isNotEmpty(),
                ) {
                    Icon(
                        if (allSelected) Icons.Outlined.Deselect else Icons.Outlined.SelectAll,
                        contentDescription = stringResource(
                            if (allSelected) R.string.action_clear_selection
                            else R.string.action_select_all
                        ),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
                IconButton(
                    onClick = {
                        // Ordered by the list, not by the tapping order: what
                        // gets restored first is the same on every attempt.
                        vm.askRestoreRecycle(
                            vm.recycleItems.filter { it.name in vm.recycleSelected }.map { it.name }
                        )
                    },
                    enabled = vm.recycleSelected.isNotEmpty(),
                ) {
                    Icon(
                        Icons.AutoMirrored.Outlined.Undo,
                        contentDescription = stringResource(R.string.recycle_restore),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            } else if (vm.recycleItems.isNotEmpty()) {
                IconButton(onClick = { vm.enterRecycleSelect() }) {
                    Icon(
                        Icons.Outlined.CheckBox,
                        contentDescription = stringResource(R.string.recycle_select),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = { vm.askRestoreRecycle(vm.recycleItems.map { it.name }) }) {
                    Icon(
                        Icons.AutoMirrored.Outlined.Undo,
                        contentDescription = stringResource(R.string.recycle_restore_all),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
                IconButton(onClick = { vm.recycleConfirmEmpty = true }) {
                    Icon(
                        Icons.Outlined.DeleteOutline,
                        contentDescription = stringResource(R.string.recycle_empty),
                        tint = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = Color.Transparent,
            scrolledContainerColor = Color.Transparent,
        ),
    )
}

/**
 * Background of every top bar.
 *
 * Solid themes: the first pane colour with a whisper of the accent, closed by a
 * hairline — the bar belongs to the list underneath instead of floating on a
 * saturated stripe. Gradient themes: the same two stops as the bottom bar, but
 * pulled ~80 % toward the pane colour, so the header is a *tint* of the theme
 * and the dark title/icons keep their contrast.
 */
@Composable
private fun AppBarSurface(
    accent: com.nextfile.manager.util.Accent,
    dark: Boolean,
    content: @Composable () -> Unit,
) {
    // The bar is the *exact* top colour of the pane wash below it, so scrolling
    // content never shows a seam under it. A gradient bar would have to restart
    // the gradient at the bar's height and fight the one in the list.
    Column(Modifier.fillMaxWidth().background(paneBar(0))) {
        content()
        HorizontalDivider(thickness = 1.dp, color = paneHairline(0))
    }
}

@Composable
private fun PermissionScreen(onLater: () -> Unit) {
    val context = LocalContext.current
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                Icons.Outlined.Storage, null,
                modifier = Modifier.size(72.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(16.dp))
            Text(stringResource(R.string.storage_permission_title), style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.storage_permission_message),
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(24.dp))
            Button(onClick = { StoragePermission.request(context) }) {
                Text(stringResource(R.string.btn_grant))
            }
            TextButton(onClick = onLater) {
                Text(stringResource(R.string.btn_later))
            }
        }
    }
}
