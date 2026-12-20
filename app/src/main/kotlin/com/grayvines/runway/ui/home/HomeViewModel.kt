package com.grayvines.runway.ui.home

import android.util.Log
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.grayvines.runway.AppGraph
import com.grayvines.runway.data.AppRef
import com.grayvines.runway.data.Container
import com.grayvines.runway.data.Dropped
import com.grayvines.runway.data.FolderContent
import com.grayvines.runway.data.ItemKind
import com.grayvines.runway.data.WorkspaceRepository
import com.grayvines.runway.data.addToDrawerFolder
import com.grayvines.runway.data.foldInto
import com.grayvines.runway.data.folderIdentity
import com.grayvines.runway.data.moveOutOf
import com.grayvines.runway.data.observeBadgeMutes
import com.grayvines.runway.data.observeHiddenApps
import com.grayvines.runway.data.placeFolder
import com.grayvines.runway.data.pruneEmptyFolders
import com.grayvines.runway.data.removeFromFolder
import com.grayvines.runway.data.renameFolder
import com.grayvines.runway.data.reorderFolder
import com.grayvines.runway.data.settings.Settings
import com.grayvines.runway.data.settings.SwipeAction
import com.grayvines.runway.data.unfold
import com.grayvines.runway.model.Footprint
import com.grayvines.runway.model.GridSize
import com.grayvines.runway.model.Placed
import com.grayvines.runway.system.apps.AppEntry
import com.grayvines.runway.system.search.SearchTarget
import com.grayvines.runway.ui.attempt
import com.grayvines.runway.ui.drag.Bounds
import com.grayvines.runway.ui.drag.DragCoordinator
import com.grayvines.runway.ui.drag.DragSource
import com.grayvines.runway.ui.drag.DragWorkspace
import com.grayvines.runway.ui.drag.PendingMove
import com.grayvines.runway.ui.drag.Point
import com.grayvines.runway.ui.drag.WorkspaceLookup
import com.grayvines.runway.ui.drawer.matching
import com.grayvines.runway.ui.folder.FolderActions
import com.grayvines.runway.ui.menu.HomeMenuHost
import com.grayvines.runway.ui.menu.ItemMenuHost
import com.grayvines.runway.ui.menu.ItemMenuState
import com.grayvines.runway.ui.widgets.REFLECT_TIMEOUT_MS
import com.grayvines.runway.ui.widgets.WidgetPickerHost
import com.grayvines.runway.ui.widgets.WidgetResizeHost
import com.grayvines.runway.ui.writing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Every placed item on every page, home and dock. */
fun HomeState.allItems(): List<HomeItem> =
    (homePages + dockPages).flatMap { it.items } + drawerFolders

/**
 * The folder whose sheet is up, opened out of [from]; [leaving] once something was dragged out of
 * it, when the sheet slides away under the finger before it goes.
 */
data class OpenFolder(val itemId: Long, val from: Bounds, val leaving: Boolean = false)

/** One thing drawn in a cell. */
data class HomeItem(
    val id: Long,
    val kind: ItemKind,
    val x: Int,
    val y: Int,
    val spanX: Int,
    val spanY: Int,
    val label: String,
    val app: AppEntry?,
    /** For a folder: the apps in it that are available, in order. */
    val folder: List<AppEntry> = emptyList(),
    val folderId: Long? = null,
    /**
     * A drawer folder, wherever this placement of it is: its apps stay out of the drawer's grid,
     * and are copied, not moved, when dragged out of it.
     */
    val inDrawer: Boolean = false,
    /** For a widget: the host's id for it, and the provider it is (or was) bound to. */
    val appWidgetId: Int? = null,
    val provider: String? = null,
) {
    val footprint: Footprint
        get() = Footprint(x, y, spanX, spanY)

    /** What this is a placement of; see [com.grayvines.runway.model.Placed.identity]. */
    val identity: String?
        get() = app?.ref?.identity ?: folderId?.let(::folderIdentity)
}

/**
 * One page: [items] are drawn; [occupied] is every cell taken, including by items that are not
 * drawn right now (their app is unavailable), which the drag planner must respect.
 */
data class HomePage(
    val index: Int,
    val items: List<HomeItem>,
    val occupied: List<Placed> = items.map { Placed(it.id, it.footprint) },
)

data class HomeState(
    val settings: Settings = Settings(),
    val homePages: List<HomePage> = emptyList(),
    val dockPages: List<HomePage> = emptyList(),
    val searchTarget: SearchTarget? = null,
    /** Every launchable app, alphabetically, the hidden ones included. */
    val apps: List<AppEntry> = emptyList(),
    /** [apps] but the hidden ones: what the drawer's grid shows and its folders add. */
    val drawerApps: List<AppEntry> = emptyList(),
    /** The folders atop the drawer, by name. */
    val drawerFolders: List<HomeItem> = emptyList(),
    /** Every folder by id, with all its stored app refs, available or not. */
    val folders: Map<Long, FolderContent> = emptyMap(),
    val loaded: Boolean = false,
) {
    /**
     * What the drawer's search may find: [apps] when hidden ones are included, else [drawerApps].
     */
    val searchableApps: List<AppEntry>
        get() = if (settings.searchHiddenApps) apps else drawerApps
}

fun HomeState.pages(container: Container) =
    if (container == Container.DOCK) dockPages else homePages

class HomeViewModel(private val graph: AppGraph) : ViewModel() {
    private val _goHome = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /**
     * Fires when the HOME intent arrives while already showing and nothing is open over the pages.
     */
    val goHome: SharedFlow<Unit> = _goHome

    private val _drawerOpen = MutableStateFlow(false)
    val drawerOpen: StateFlow<Boolean> = _drawerOpen

    /** The folder open over the pages, and the cell (root px) it grew out of; null when none. */
    private val _openFolder = MutableStateFlow<OpenFolder?>(null)
    val openFolder: StateFlow<OpenFolder?> = _openFolder

    /**
     * What is typed in the drawer's search field; every open starts empty. Snapshot-backed text
     * state rather than a flow: the field must see each keystroke's result before the next arrives,
     * and a flow collected into composition lands a frame late, which under fast typing loses
     * characters.
     */
    val drawerQuery = TextFieldState()

    /**
     * Notification badge state, kept off [state] so incoming notifications do not rebuild pages,
     * folders, and the drawer list or recompose unaffected icons.
     */
    val badges: StateFlow<BadgeState> =
        combine(
                graph.settings.settings.map { it.badgeStyle }.distinctUntilChanged(),
                graph.badges.counts,
                graph.workspace.observeBadgeMutes(),
            ) { style, counts, muted ->
                BadgeState(style, counts, muted)
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), BadgeState())

    /** The long-press item menu. */
    // Neither menu opens over a live drag: a second finger's long press changes nothing.
    val itemMenu =
        ItemMenuHost(
            graph,
            viewModelScope,
            mayOpen = { dragging.drag.value == null },
            isBadgesMuted = { ref -> ref in badges.value.muted },
            onShortcutLaunched = {
                closeDrawer()
                closeFolder()
            },
        )

    val homeMenu =
        HomeMenuHost(
            graph,
            viewModelScope,
            awaitPages = { count ->
                withTimeoutOrNull(REFLECT_TIMEOUT_MS) { state.first { it.homePages.size >= count } }
            },
            mayOpen = { dragging.drag.value == null },
        )

    /** The frame around a widget: its handles and its Remove. */
    val widgetResize =
        WidgetResizeHost(
            graph,
            viewModelScope,
            mayShow = { dragging.drag.value == null },
            awaitReflected = { id, to ->
                withTimeoutOrNull(REFLECT_TIMEOUT_MS) {
                    state.first { it.item(id)?.footprint == to }
                }
            },
        )

    private val lookup =
        object : WorkspaceLookup {
            override val grid: GridSize
                get() = state.value.settings.let { GridSize(it.columns, it.pageRows) }

            override val dockSlots: Int
                get() = state.value.settings.dockSlots

            override fun homeItems(page: Int) = currentState().homePages.placed(page)

            override fun dockItems(page: Int) = currentState().dockPages.placed(page)

            private fun currentState() = state.value.applying(dragging.pending.value)

            private fun List<HomePage>.placed(page: Int) =
                firstOrNull { it.index == page }?.occupied ?: emptyList()
        }

    /** Persistence for drags; failures are logged and reported, never thrown. */
    private val dragWorkspace =
        object : DragWorkspace {
            override fun pageCount(container: Container) = state.value.pages(container).size

            override suspend fun move(move: PendingMove): Boolean {
                if (move.newWidget != null) return widgetPicker.place(move)
                if (move.removed) {
                    // A widget's host id goes with it, or the provider would go on thinking it is
                    // placed. Read from the deleted row so a concurrent remap cannot leak the id.
                    return attempt("remove the item; it stays where it was") {
                        graph.workspace
                            .removeItem(move.itemId)
                            ?.appWidgetId
                            ?.let(graph.widgets::deleteId)
                    }
                }
                val saved =
                    attempt("save the move; the item snaps back") {
                        check(graph.workspace.apply(move)) {
                            "the page, a neighbour, the target or the dropped app is gone since " +
                                "the plan was made; nothing saved"
                        }
                    }
                return saved
            }

            // The state the screen draws, not the database flow directly: the override must
            // outlive the write until what replaces it is on screen, or the icon shows in its old
            // cell for a frame between the two.
            override suspend fun awaitReflected(move: PendingMove) {
                // Bounded: a move the layout never shows (the item vanished meanwhile) must not
                // keep the override, and the dropped icon hidden, for good.
                withTimeoutOrNull(REFLECT_TIMEOUT_MS) { state.first { it.reflects(move) } }
                    ?: Log.w(TAG, "the layout never showed $move")
            }

            override suspend fun addPage(container: Container, index: Int): Boolean {
                var reflected = false
                attempt("add a page") {
                    graph.workspace.addPage(container, index)
                    reflected =
                        withTimeoutOrNull(REFLECT_TIMEOUT_MS) {
                            state.first { it.pages(container).size > index }
                        } != null
                }
                return reflected
            }

            override suspend fun pruneEmptyPages() {
                attempt("remove empty pages") { graph.workspace.pruneEmptyPages() }
            }
        }

    // Typed explicitly: the picker places widgets dropped by the coordinator, and the coordinator
    // asks the picker for the shown page, so inference would chase its own tail.
    val dragging: DragCoordinator = DragCoordinator(viewModelScope, lookup, dragWorkspace)

    /** The widget picker, adding to the page on screen. */
    val widgetPicker: WidgetPickerHost =
        WidgetPickerHost(
            graph.workspace,
            graph.widgets,
            viewModelScope,
            lookup,
            shownPage = { dragging.areas.areas.homePage },
            mayOpen = { dragging.drag.value == null },
            onPlaced = { id ->
                viewModelScope.launch {
                    withTimeoutOrNull(REFLECT_TIMEOUT_MS) { state.first { it.item(id) != null } }
                    widgetResize.show(id)
                }
            },
        )

    /**
     * Asking the package manager who handles a web search is slow: done only when the chosen
     * package or installed packages change, not on icon shape, density, or layout writes.
     */
    private val searchTarget =
        combine(
                graph.settings.settings.map { it.searchTarget }.distinctUntilChanged(),
                graph.appRepository.packageChanges,
            ) { chosen, _ ->
                graph.searchTargets.resolve(chosen)
            }
            .flowOn(Dispatchers.IO)
            .distinctUntilChanged()

    /** The latest x tapped in a sheet, which the sweep as the sheet closes must come after. */
    private var lastRemoval: Job? = null

    val state: StateFlow<HomeState> =
        combine(
                graph.settings.settings,
                graph.workspace.observeSnapshot(),
                graph.appRepository.apps,
                searchTarget,
                graph.workspace.observeHiddenApps(),
            ) { settings, snapshot, apps, target, hidden ->
                val byRef = apps.associateBy { it.ref }
                val byFolder = snapshot.folders.associateBy { it.id }
                HomeState(
                    settings = settings,
                    homePages =
                        snapshot.home.toHomePages(
                            byRef,
                            byFolder,
                            settings.columns,
                            settings.pageRows,
                        ),
                    dockPages =
                        snapshot.dock.toHomePages(byRef, byFolder, settings.dockSlots, rows = 1),
                    drawerFolders = snapshot.drawer.toDrawerFolders(byRef, byFolder),
                    folders = byFolder,
                    searchTarget = target,
                    apps = apps,
                    drawerApps = apps.filter { it.ref !in hidden },
                    // Not before the app list: with it empty every icon would be hidden and
                    // every cell would look free.
                    loaded = apps.isNotEmpty(),
                )
            }
            .flowOn(Dispatchers.Default)
            // A folder whose placement goes (uninstalled away, removed) is no longer open; nor is a
            // menu or resize frame whose item goes, which would otherwise keep offering actions on
            // nothing.
            .onEach { s ->
                val open = _openFolder.value
                if (open != null && s.loaded && s.item(open.itemId) == null) closeFolder()
                val menu = itemMenu.state.value
                if (menu != null && s.loaded && !s.stillHas(menu)) itemMenu.dismiss()
                val framed = widgetResize.shown
                if (framed != null && s.loaded && s.item(framed) == null) widgetResize.dismiss()
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), HomeState())

    /** What an open folder's sheet can do. Renaming applies to whichever folder is open. */
    val folderActions =
        FolderActions(
            launch = { app -> launch(app) },
            close = ::closeFolder,
            // By id, not "the open folder": a rename committed as the folder closes arrives
            // after it is no longer open, and must not be lost for that.
            rename = { folderId, name ->
                viewModelScope.writing("rename the folder") {
                    graph.workspace.renameFolder(folderId, name)
                }
            },
            add = { folderId, app ->
                viewModelScope.writing("add to the folder") {
                    graph.workspace.addToDrawerFolder(folderId, app.ref)
                }
            },
            remove = { folderId, app ->
                lastRemoval =
                    viewModelScope.writing("take the app out of the folder") {
                        graph.workspace.removeFromFolder(folderId, app.ref)
                    }
            },
            reorder = { folderId, apps ->
                viewModelScope.writing("put the folder's apps in order") {
                    graph.workspace.reorderFolder(folderId, apps.map { it.ref })
                }
            },
            hold = { folderId, app, cell -> itemMenu.holdInFolder(app, folderId, cell) },
            dismissMenu = itemMenu::dismiss,
        )

    init {
        viewModelScope.writing("set up the layout") {
            graph.workspace.ensureInitialised()
            // A folder emptied in a sheet that was open when the launcher last stopped.
            graph.workspace.pruneEmptyFolders()
        }
        // A placed widget's drag ends with the widget framed, wherever it came to rest: moved,
        // refused (nowhere to go) or put back by Back alike, each of which settles it into a cell.
        // One put in the bin has no cell to settle into, and nothing to frame. The frame waits for
        // the settle.
        viewModelScope.launch {
            dragging.settling.collect { settling ->
                val id = settling?.itemId
                if (id != null && state.value.item(id)?.kind == ItemKind.WIDGET) {
                    widgetResize.show(id)
                }
            }
        }
    }

    /**
     * A long press on a placed item: a widget on a page gets its resize frame, which has its
     * Remove; anything else gets the item menu.
     */
    val hold: (HomeItem, Container, Int, Bounds) -> Unit = { item, container, page, cell ->
        if (item.kind == ItemKind.WIDGET && container == Container.HOME) {
            widgetResize.show(item.id)
        } else {
            itemMenu.hold(item, container, page, cell)
        }
    }

    /** A swipe right on the first page runs what it is set to, if anything. */
    val swipedPastFirstPage: () -> Unit = {
        val s = state.value
        when (val action = s.settings.swipeRight) {
            null -> Unit
            is SwipeAction.OpenApp ->
                s.apps.firstOrNull { it.ref == action.app }?.let(graph.appRepository::launch)
        }
    }

    fun startDrag(item: HomeItem, container: Container, page: Int, pointer: Point, grab: Point) {
        itemMenu.dismiss()
        homeMenu.dismiss()
        widgetResize.dismiss()
        val source =
            DragSource(
                item.id,
                item.kind,
                container,
                page,
                item.x,
                item.y,
                item.spanX,
                item.spanY,
                identity = item.identity,
            )
        dragging.startDrag(source, pointer, grab)
    }

    /**
     * A drag of something with no cell yet: an app out of the drawer or an open folder, or a drawer
     * folder out of the drawer. Whatever was open closes under it, and the drop places it.
     */
    fun startNewDrag(source: DragSource, pointer: Point, grab: Point) {
        itemMenu.dismiss()
        homeMenu.dismiss()
        widgetResize.dismiss()
        widgetPicker.dismiss()
        closeDrawer()
        // The open folder's sheet slides away, as the drawer does under a drag; it closes after.
        _openFolder.value = _openFolder.value?.copy(leaving = true)
        dragging.startDrag(source, pointer, grab)
    }

    /** A tap on a placed item in [cell]: an app launches, a folder opens out of its cell. */
    fun launch(item: HomeItem, cell: Bounds) {
        when {
            item.app != null -> graph.appRepository.launch(item.app)
            item.kind == ItemKind.FOLDER -> _openFolder.value = OpenFolder(item.id, cell)
        }
    }

    /** Closes the open folder's sheet, if any; a folder emptied in it goes as it closes. */
    fun closeFolder() {
        if (_openFolder.value == null) return
        _openFolder.value = null
        val removal = lastRemoval
        viewModelScope.writing("delete the emptied folder") {
            removal?.join()
            graph.workspace.pruneEmptyFolders()
        }
    }

    /** The search bar was tapped: hand off to the target app. */
    fun search() {
        graph.searchTargets.search(state.value.searchTarget)
    }

    /** The search bar was held: open the target app's normal front page. */
    internal fun openSearchTarget() {
        graph.searchTargets.open(state.value.searchTarget)
    }

    /** Launches from the drawer or an open folder; whichever was open closes behind the app. */
    fun launch(app: AppEntry) {
        graph.appRepository.launch(app)
        closeDrawer()
        closeFolder()
    }

    fun openDrawer() {
        homeMenu.dismiss()
        drawerQuery.clearText()
        _drawerOpen.value = true
    }

    /**
     * The query stays until the next open resets it: emptying it now would reflow the rows
     * mid-close.
     */
    fun closeDrawer() {
        _drawerOpen.value = false
    }

    /**
     * Enter in the drawer's search field launches the best match, if there is one. Nothing typed
     * means nothing asked for: an empty query matches every app, and the first of those is not what
     * anyone meant.
     */
    fun launchDrawerMatch() {
        val query = drawerQuery.text.toString()
        if (query.isBlank()) return
        state.value.searchableApps.matching(query).firstOrNull()?.let(::launch)
    }

    /**
     * Back with nothing of its own to close: the drawer, folders and menus handle their own. A drag
     * is put back; the bare home screen stays as it is. Without this the activity would finish, as
     * any activity does on Back, and the system would start the launcher again from nothing.
     */
    fun onBack() {
        if (dragging.drag.value != null) dragging.cancelDrag()
    }

    /** HOME closes whatever is open over the pages; with nothing open it returns to page 1. */
    fun onHomeIntent() {
        when {
            // A drag is the most open thing there is: the icon goes back where it was, and the
            // pages stay put under the finger rather than sliding away beneath it.
            dragging.drag.value != null -> dragging.cancelDrag()
            itemMenu.isOpen -> itemMenu.dismiss()
            homeMenu.isOpen -> homeMenu.dismiss()
            widgetResize.isShown -> widgetResize.dismiss()
            widgetPicker.isOpen -> widgetPicker.dismiss()
            _openFolder.value != null -> closeFolder()
            _drawerOpen.value -> closeDrawer()
            else -> _goHome.tryEmit(Unit)
        }
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        const val TAG = "Runway"
    }
}

/**
 * Writes [move] as the drop it is: a drawer folder placed, a fold, an app out of a folder, an app
 * from the drawer, a placement moved out of a folder's stead, or a placement moved; each with the
 * neighbours it displaced moved aside first. False, and nothing changed, when the layout no longer
 * matches the plan.
 */
internal suspend fun WorkspaceRepository.apply(move: PendingMove): Boolean =
    with(move) {
        val app = newApp
        val into = foldInto
        val outOf = fromFolder
        val folder = newFolder
        when {
            folder != null -> placeFolder(folder, container, page, x, y, displaced)
            into != null ->
                foldInto(
                    into,
                    if (app != null) Dropped.App(app) else Dropped.Item(itemId),
                    outOf = outOf,
                )
            app != null && outOf != null -> unfold(outOf, app, container, page, x, y, displaced)
            app != null -> addApp(app, container, page, x, y, displaced)
            outOf != null -> moveOutOf(outOf, itemId, container, page, x, y, displaced)
            else -> moveItem(itemId, container, page, x, y, displaced)
        }
    }

/**
 * Whether what [menu] opened on is still there: the app in its folder, for one held in an open
 * folder; the app, for one held in the drawer's list, which is no placement; the placement itself
 * for anything else, drawer folder tiles included.
 */
internal fun HomeState.stillHas(menu: ItemMenuState): Boolean {
    val ref = menu.item.app?.ref
    return when {
        menu.folderId != null ->
            allItems().any { f -> f.folderId == menu.folderId && f.folder.any { it.ref == ref } }
        menu.container == Container.DRAWER && menu.item.folderId == null ->
            apps.any { it.ref == ref }
        else -> allItems().any { it.id == menu.item.id }
    }
}

/**
 * True once the layout shows [move] applied, drawn or in [HomePage.occupied]: the item, or the new
 * app, is in its cell; for a fold, the app is in the folder there, or the placement it came from is
 * gone; for a removal, the placement is gone.
 */
internal fun HomeState.reflects(move: PendingMove): Boolean {
    val newApp = move.newApp
    if (move.removed || move.foldInto != null && newApp == null) {
        return allItems().none { it.id == move.itemId } &&
            (homePages + dockPages).none { p -> p.occupied.any { it.id == move.itemId } }
    }
    return pages(move.container).any { p ->
        p.index == move.page &&
            (p.items.any { it.x == move.x && it.y == move.y && it.isMoverOf(move, folders) } ||
                p.occupied.any {
                    it.footprint.x == move.x &&
                        it.footprint.y == move.y &&
                        it.isMoverOf(move, folders)
                })
    }
}

private fun HomeItem.isMoverOf(move: PendingMove, folders: Map<Long, FolderContent>): Boolean {
    val newApp = move.newApp
    val outOf = move.fromFolder
    return when {
        move.newFolder != null -> folderId == move.newFolder
        move.newWidget != null -> kind == ItemKind.WIDGET && provider == move.newWidget.providerName
        newApp != null && move.foldInto != null ->
            containsApp(newApp, folders) && (outOf == folderId || folders.hasLeft(outOf, newApp))
        newApp != null -> app?.ref == newApp && folders.hasLeft(outOf, newApp)
        else -> id == move.itemId && folders.hasLeft(outOf, app?.ref)
    }
}

private fun Placed.isMoverOf(move: PendingMove, folders: Map<Long, FolderContent>): Boolean {
    val newApp = move.newApp
    return when {
        move.newFolder != null -> identity == folderIdentity(move.newFolder)
        move.newWidget != null -> false
        newApp != null && move.foldInto != null -> false
        newApp != null -> identity == newApp.identity && folders.hasLeft(move.fromFolder, newApp)
        else -> id == move.itemId
    }
}

private fun HomeItem.containsApp(ref: AppRef, folders: Map<Long, FolderContent>): Boolean =
    folder.any { it.ref == ref } || folders[folderId]?.apps?.contains(ref) == true

private fun Map<Long, FolderContent>.hasLeft(folderId: Long?, app: AppRef?): Boolean =
    folderId == null || this[folderId]?.apps?.contains(app) != true
