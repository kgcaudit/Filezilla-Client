package org.filezilla.android.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.runtime.produceState
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.filezilla.android.files.Checksums
import org.filezilla.android.files.FilePath
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.filezilla.android.R
import org.filezilla.android.data.SiteEntity
import org.filezilla.android.ui.theme.status
import org.filezilla.ftp.listing.DirectoryEntry

/** What a row can have done to it, gathered so the two layouts share one set. */
class EntryActions(
    val onOpen: (DirectoryEntry) -> Unit,
    val onDownload: (DirectoryEntry) -> Unit,
    val onDelete: (DirectoryEntry) -> Unit,
    /** Both halves: the row being renamed, and what to call it. */
    val onRename: (DirectoryEntry, String) -> Unit,
    val onProperties: (DirectoryEntry) -> Unit,
    val onToggleSelected: (DirectoryEntry) -> Unit,
    /**
     * Opens a file on the phone with an app chosen now.
     *
     * Not the same act as tapping it: a tap honours whatever "always open
     * .srt this way" was ticked, and this deliberately ignores it. Without
     * it, a choice made once could only be undone by finding the default
     * apps list, clearing the entry, and coming back -- which is a long way
     * round for "not that one, the other one".
     */
    val onOpenWith: (DirectoryEntry) -> Unit = {},
    /**
     * Looks at a file: opens it on the phone, fetches and opens it on a
     * server. What the download button does not do.
     */
    val onOpenFile: (DirectoryEntry) -> Unit = {},
    /**
     * Changes a row's permissions, which only a server has.
     *
     * The phone's files are reached through the storage framework, which
     * hands out documents rather than a filesystem: there are no bits to
     * set, so the item is absent rather than present and refused.
     */
    val onChangeMode: (DirectoryEntry) -> Unit = {},
    /**
     * Sums a file on the phone, to check it against a published hash or a copy.
     *
     * The phone's files only: a server file would have to be fetched whole
     * first, which is a download the user should ask for outright, not one a
     * menu item quietly starts.
     */
    val onChecksum: (DirectoryEntry) -> Unit = {},
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowseScreen(
    state: BrowseState,
    rows: List<DirectoryEntry>,
    options: BrowseOptions,
    onRefresh: () -> Unit,
    onOpenLog: () -> Unit,
    onFilterChange: (String) -> Unit,
    onCloseFilter: () -> Unit,
    actions: EntryActions,
    /** Walks below this folder for the filter's text. Asked for, never automatic. */
    onSearchDeeper: () -> Unit,
    onStopWalking: () -> Unit,
    onCloseSearch: () -> Unit,
    onOpenHit: (SearchHit) -> Unit,
    /**
     * Told that the spotlight entry has been scrolled to and flashed, so the
     * pane can forget it. Without this the same row would flash again on the
     * next recomposition, since the name stays in the state until cleared.
     */
    onSpotlightShown: () -> Unit = {},
    modifier: Modifier = Modifier,
    /**
     * Fetches thumbnails for pictures and songs on a server, or null where
     * there are none to fetch (the phone, or a caller that does not offer
     * them). A local pane never uses it -- its files thumbnail from disk.
     */
    thumbs: ServerThumbnails? = null,
) {
    // On the source, not on the site: a pane showing the phone has no site
    // and is not "not connected" -- it is exactly where it should be. Keyed
    // on the site, every local pane claimed to need a server.
    if (state.source is PaneSource.Empty) {
        EmptyState(
            title = stringResource(R.string.browse_not_connected_title),
            detail = stringResource(R.string.browse_not_connected_detail),
            icon = R.drawable.ic_tile_server,
            modifier = modifier,
        )
        return
    }

    var renaming by remember { mutableStateOf<DirectoryEntry?>(null) }
    var deleting by remember { mutableStateOf<DirectoryEntry?>(null) }

    Column(modifier = modifier) {
        if (state.filterOpen) {
            FilterBar(state.filter, onFilterChange, onCloseFilter)
        }

        state.error?.let { failure ->
            ErrorPanel(failure = failure, onRetry = onRefresh, onOpenLog = onOpenLog)
        }

        HorizontalDivider()

        // Results stand in for the listing rather than joining it. They come
        // from other folders, and a selection spanning several folders has
        // no single place to paste into -- so this is a way *to* somewhere,
        // and every ordinary action waits until you are there.
        state.search?.let { search ->
            SearchResults(
                search = search,
                onOpen = onOpenHit,
                onStopWalking = onStopWalking,
                onClose = onCloseSearch,
            )
            return@Column
        }

        // Counted rather than flagged: see [refreshIndicatorShown]. The
        // indicator's whole lifecycle hangs off this going up.
        var pulls by remember { mutableLongStateOf(0L) }

        // Where the list and the grid are scrolled, hoisted so the spotlight
        // can move them. Whichever one the current view mode draws is the one
        // that gets scrolled; the other sits unused.
        val listState = rememberLazyListState()
        val gridState = rememberLazyGridState()

        // The row that just landed -- a file copied in, a folder made, an
        // upload that finished here -- scrolled into view and lit for a
        // moment, so the result of an action is where the eye already is
        // rather than somewhere the user has to go looking. Set by the model
        // as [BrowseState.spotlight]; held here through the brief flash, since
        // the model forgets it the instant we have shown it.
        var flashing by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(state.spotlight, rows) {
            val name = state.spotlight ?: return@LaunchedEffect
            val index = rows.indexOfFirst { it.name == name }
            if (index < 0) return@LaunchedEffect
            // Forget it on the model's side at once: the scroll and the flash
            // live here now, and leaving it set would relight the row on the
            // next unrelated recomposition.
            onSpotlightShown()
            flashing = name
            runCatching {
                if (options.viewMode == ViewMode.GRID || options.viewMode == ViewMode.GALLERY) {
                    gridState.animateScrollToItem(index)
                } else {
                    listState.animateScrollToItem(index)
                }
            }
            delay(SPOTLIGHT_FLASH_MILLIS)
            // Only if nothing newer has taken the light in the meantime.
            if (flashing == name) flashing = null
        }

        // A new folder shows from its top. The scroll state is hoisted once and
        // kept across navigations (so the spotlight can reach into it), which
        // means that without this a folder entered after scrolling down the last
        // one opens parked at that same offset -- partway down a list the user
        // has not seen. Keyed on the path, so it fires on moving between folders
        // but not on a pull-to-refresh of the one already open; skipped when a
        // spotlight is about to place the view itself.
        LaunchedEffect(state.path) {
            if (state.spotlight == null) {
                runCatching { listState.scrollToItem(0) }
                runCatching { gridState.scrollToItem(0) }
            }
        }

        // Rows close up over a gap, and open for one put back, instead of
        // jumping. Only while this is one folder in one order: moving to
        // another folder, sorting or filtering replaces the list, and rows
        // that happen to share a name would slide across the screen for no
        // reason. Turned on a frame after the rows are in, so the first
        // listing is simply there. The system's "remove animations" reaches
        // these through Compose, and then the change is instant.
        val order = Triple(state.path, options, state.filter)
        var settledOn by remember { mutableStateOf<Any?>(null) }
        LaunchedEffect(order, state.loading) {
            if (!state.loading) {
                withFrameNanos { }
                settledOn = order
            }
        }
        val settles = settledOn == order

        PullToRefreshBox(
            isRefreshing = refreshIndicatorShown(pulls, state.loading),
            onRefresh = {
                pulls++
                onRefresh()
            },
            modifier = Modifier.fillMaxSize(),
        ) {
            when {
                // A fresh load with nothing to show yet: say what it is doing,
                // and which leg it is on. A blank pane that sits there for
                // seconds reads as a hang; the two-phase text tells the user
                // whether we are still reaching the server ("연결 중") or already
                // talking to it and reading the folder ("불러오는 중"). Only while
                // empty -- once rows are in hand the refresh happens over them.
                state.loading && rows.isEmpty() -> Column(
                    modifier = Modifier.fillMaxSize().padding(32.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    CircularProgressIndicator(strokeWidth = 3.dp)
                    Spacer(Modifier.height(16.dp))
                    Text(
                        stringResource(
                            if (state.connecting) R.string.browse_connecting
                            else R.string.browse_listing,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                // A filter that matches nothing must say so. An empty list
                // otherwise looks like an empty directory, and the user has
                // no way to tell which it is.
                rows.isEmpty() && state.filter.isNotBlank() -> Column {
                    EmptyState(
                        title = stringResource(R.string.filter_none, state.filter),
                        detail = stringResource(R.string.filter_hint),
                        icon = R.drawable.ic_tile_search,
                        modifier = Modifier.weight(1f),
                    )
                    // Nothing here is exactly when the rest of the tree is
                    // worth offering, so the offer is not buried under an
                    // empty state that looks like the end of the matter.
                    HorizontalDivider()
                    SearchDeeperRow(shown = 0, onSearch = onSearchDeeper)
                }

                options.viewMode == ViewMode.GRID -> LazyVerticalGrid(
                    state = gridState,
                    columns = GridCells.Adaptive(minSize = 108.dp),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(8.dp),
                ) {
                    items(rows, key = { it.name }) { entry ->
                        Box(if (settles) Modifier.animateItem(SettleFade, SettleMove, SettleFade) else Modifier) {
                            GridTile(
                                entry,
                                entry.name in state.selection,
                                state.selecting,
                                isLocal = state.isLocal,
                                folder = state.path,
                                actions,
                                site = state.site,
                                thumbs = thumbs,
                                highlighted = entry.name == flashing,
                            )
                        }
                    }
                }

                // The gallery: three big thumbnails across, each filling its
                // square, no name -- for a folder of photos. A long press picks,
                // the same as the tile does elsewhere.
                options.viewMode == ViewMode.GALLERY -> LazyVerticalGrid(
                    state = gridState,
                    // Adaptive rather than a fixed three, so a wide pane on the
                    // fold's main display fills with more squares instead of
                    // three oversized ones, and a narrow phone still gets three.
                    columns = GridCells.Adaptive(minSize = GALLERY_MIN_CELL),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(2.dp),
                ) {
                    items(rows, key = { it.name }) { entry ->
                        Box(if (settles) Modifier.animateItem(SettleFade, SettleMove, SettleFade) else Modifier) {
                            GalleryCell(
                                entry = entry,
                                selected = entry.name in state.selection,
                                selecting = state.selecting,
                                isLocal = state.isLocal,
                                folder = state.path,
                                actions = actions,
                                site = state.site,
                                thumbs = thumbs,
                                highlighted = entry.name == flashing,
                            )
                        }
                    }
                }

                else -> Box(modifier = Modifier.fillMaxSize()) {
                    // Letters only when the rows are in an order letters
                    // describe. Sorted by date, a rail reading ㄱ ㄴ ㄷ would
                    // be a lie about where a tap lands.
                    val stops = remember(rows, options.sortKey) {
                        if (options.sortKey == SortKey.NAME) {
                            ScrollIndex.stopsFor(rows.map { it.name })
                        } else {
                            emptyList()
                        }
                    }
                    val railed = rows.size >= FAST_SCROLL_FROM
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        // The rail gets a lane of its own. Drawn over the
                        // rows it lands on the row menus, and a list whose
                        // last control is under a scroll bar is a list with
                        // two things fighting for the same thumb.
                        contentPadding = PaddingValues(
                            end = if (railed) FAST_SCROLL_WIDTH else 0.dp,
                        ),
                    ) {
                        items(rows, key = { it.name }) { entry ->
                            Column(if (settles) Modifier.animateItem(SettleFade, SettleMove, SettleFade) else Modifier) {
                                EntryRow(
                                    entry = entry,
                                    selected = entry.name in state.selection,
                                    selecting = state.selecting,
                                    isLocal = state.isLocal,
                                    folder = state.path,
                                    // Compact draws the same row, tighter, with a
                                    // small thumbnail and the name alone.
                                    dense = options.viewMode == ViewMode.COMPACT,
                                    // Inside an archive the rows are read only: no
                                    // count from the phone (the path is inside the
                                    // archive, not on disk), no rename or delete,
                                    // no server fetch. A tap opens; that is all.
                                    readOnly = state.archive != null,
                                    actions = actions,
                                    onRename = { renaming = entry },
                                    // The phone's own files go to the trash and
                                    // come back with one tap; a server's do not.
                                    onDelete = {
                                        if (state.isLocal) actions.onDelete(entry) else deleting = entry
                                    },
                                    site = state.site,
                                    thumbs = thumbs,
                                    highlighted = entry.name == flashing,
                                )
                                HorizontalDivider()
                            }
                        }
                        // After the matches, where it reads as "and also"
                        // rather than as a second search box. Only while a
                        // filter is on: with none there is nothing to look
                        // for, and the row would be an invitation to walk
                        // the whole tree for nothing.
                        if (state.filter.isNotBlank()) {
                            item {
                                SearchDeeperRow(shown = rows.size, onSearch = onSearchDeeper)
                                HorizontalDivider()
                            }
                        }
                        // What the folder adds up to. At the foot rather
                        // than in the header, which is one line on purpose
                        // -- a permanent second line costs every screen,
                        // and this is a thing looked at once on arriving
                        // or after scrolling to the end.
                        item {
                            val summary = remember(rows) { summarise(rows) }
                            Text(
                                stringResource(
                                    R.string.folder_summary,
                                    summary.folders,
                                    summary.files,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                            )
                        }
                    }
                    FastScroller(
                        state = listState,
                        rowCount = rows.size,
                        stops = stops,
                        modifier = Modifier.align(Alignment.CenterEnd),
                    )
                }
            }
        }
    }

    // Asked about, which it was not. Deleting a selection has always asked;
    // this one route -- a row's own menu -- went straight through, and since
    // a folder now takes everything inside it, one tap there could remove a
    // tree. There is no undo on a server. On the phone there is, so there the
    // row goes at once and the notice offers it back.
    deleting?.let { entry ->
        OloConfirmDialog(
            title = stringResource(R.string.confirm_delete_one, entry.name),
            detail = stringResource(R.string.confirm_delete_detail),
            confirmLabel = stringResource(R.string.action_delete),
            onDismiss = { deleting = null },
            onConfirm = {
                actions.onDelete(entry)
                deleting = null
            },
        )
    }

    renaming?.let { entry ->
        OloPromptDialog(
            title = R.string.prompt_rename_title,
            confirmLabel = R.string.action_change,
            titleArg = entry.name,
            detail = R.string.rename_detail,
            label = R.string.prompt_new_name,
            initial = entry.name,
            hasExtension = !entry.isDirectory,
            onDismiss = { renaming = null },
            onConfirm = { newName ->
                actions.onRename(entry, newName)
                renaming = null
            },
        )
    }
}

@Composable
private fun FilterBar(filter: String, onChange: (String) -> Unit, onClose: () -> Unit) {
    OloTextField(
        value = filter,
        onValueChange = onChange,
        label = stringResource(R.string.menu_filter),
        placeholder = stringResource(R.string.filter_hint),
        trailingIcon = {
            IconButton(onClick = onClose) {
                Icon(painterResource(R.drawable.ic_action_close), contentDescription = stringResource(R.string.filter_clear))
            }
        },
        // Headroom for the floating label, which rides the top border.
        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, top = 8.dp, end = 12.dp, bottom = 4.dp),
    )
}

/**
 * Whether a row carries a button of its own beside the menu.
 *
 * It carried one on both sides, and on both sides it called exactly what
 * tapping the row calls -- a second control for the same act, inside the
 * control that already did it. The user asked what it was for and whether
 * it marked the files that had an app to open them; it never meant that,
 * and on the phone it meant nothing at all.
 *
 * It stays on a server, where it is the one thing that says a file row can
 * be fetched: "tap a file to download it" is not something a listing
 * teaches by itself, and a file's own menu offers no download either. On
 * the phone, tapping a file to open it is what tapping a file means
 * everywhere, so the button bought nothing and spent about fifty points of
 * the width the file names were being truncated for.
 */
fun showsFetchButton(isLocal: Boolean, isDirectory: Boolean): Boolean =
    !isLocal && !isDirectory

@Composable
private fun EntryRow(
    entry: DirectoryEntry,
    selected: Boolean,
    selecting: Boolean,
    isLocal: Boolean,
    /** The folder this row is in, so a folder row can count what it holds. */
    folder: String,
    /** True inside an archive: no count, no edit menu, no fetch button. */
    readOnly: Boolean,
    actions: EntryActions,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    /** The compact view: a smaller tile, tighter rows, and the name alone. */
    dense: Boolean = false,
    /** The server this row is on, for fetching a thumbnail; null on the phone. */
    site: SiteEntity? = null,
    thumbs: ServerThumbnails? = null,
    /** Lit for a moment because the action that just ran landed on this row. */
    highlighted: Boolean = false,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val chip = if (entry.isDirectory) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.secondary
    }

    // The flash fades out rather than snapping off, so a row that was scrolled
    // to settles into the list instead of blinking.
    val flash by animateColorAsState(
        targetValue = when {
            selected -> MaterialTheme.colorScheme.primaryContainer
            highlighted -> MaterialTheme.colorScheme.tertiaryContainer
            else -> MaterialTheme.colorScheme.surface
        },
        animationSpec = tween(durationMillis = if (highlighted) 0 else 600),
        label = "rowFlash",
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(flash)
            .clickable {
                // In selection mode every tap picks rather than navigates, or
                // choosing several files would keep walking into folders.
                when {
                    selecting -> actions.onToggleSelected(entry)
                    entry.isDirectory -> actions.onOpen(entry)
                    // A tap is "let me see this", and the download button
                    // beside it is "keep a copy". They used to be the same
                    // call, so reading a text file on a server began by
                    // choosing a folder to save it into.
                    else -> actions.onOpenFile(entry)
                }
            }
            .padding(horizontal = 12.dp, vertical = if (dense) 5.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selecting) {
            Checkbox(
                checked = selected,
                onCheckedChange = { actions.onToggleSelected(entry) },
                modifier = Modifier.padding(end = 4.dp),
            )
        }
        // The icon is a second way into selection mode, and the quickest one:
        // picking a folder otherwise means finding "select" in the overflow
        // menu first. The checkbox beside it still shows the state.
        val kind = remember(entry.name, entry.isDirectory) {
            kindOf(entry.name, entry.isDirectory)
        }
        // A local picture, film or song shows its own thumbnail; everything else,
        // and every server row (nothing to thumbnail without fetching it), keeps
        // the kind tile.
        val thumbFile = if (isLocal && !entry.isDirectory && Thumbnails.handles(kind)) {
            remember(folder, entry.name) { java.io.File(folder, entry.name) }
        } else {
            null
        }
        val tileDescription = stringResource(R.string.browse_select, entry.name)
        val tileModifier = Modifier.clickable { actions.onToggleSelected(entry) }
        val tileSize = if (dense) 30.dp else 40.dp
        // A picture or song on a server shows a fetched thumbnail the same way
        // a local one shows a decoded one; everything else keeps the kind tile.
        val serverThumb = thumbs != null && site != null && !entry.isDirectory &&
            !readOnly && thumbs.eligible(kind, entry.size)
        when {
            thumbFile != null -> EntryThumb(
                file = thumbFile,
                kind = kind,
                contentDescription = tileDescription,
                modifier = tileModifier,
                size = tileSize,
            )

            serverThumb -> ServerThumb(
                thumbs = thumbs!!,
                site = site!!,
                remotePath = FilePath.child(folder, entry.name),
                modifiedToken = entry.time?.epochMillis?.toString() ?: "",
                sizeBytes = entry.size,
                kind = kind,
                contentDescription = tileDescription,
                modifier = tileModifier,
                size = tileSize,
            )

            else -> FileTile(
                kind = kind,
                colour = colourFor(kind),
                contentDescription = tileDescription,
                modifier = tileModifier,
                size = tileSize,
            )
        }
        Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
            Text(
                entry.name,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (entry.isDirectory) FontWeight.Medium else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            // Remembered against the row: formatting a date builds a
            // calendar and a formatted string, and doing that for every
            // visible row on every recomposition is paid for in dropped
            // frames while the list is moving.
            // What a folder holds, which is the one thing a folder row is
            // asked and the one thing it did not say. Off the main thread
            // and only for rows on screen: LazyColumn asks for a row when it
            // draws it, so a folder of a thousand subfolders counts the
            // handful that are visible rather than all of them.
            //
            // The phone only. On a server this is a round trip per row --
            // see FolderCount.
            val counted = if (isLocal && entry.isDirectory && !entry.isLink && !readOnly) {
                produceState<Int?>(initialValue = null, entry.name, folder) {
                    value = withContext(Dispatchers.IO) {
                        FolderCount.of(FilePath.child(folder, entry.name))
                    }
                }.value
            } else {
                null
            }
            val held = counted?.let {
                if (it == 0) {
                    stringResource(R.string.folder_empty)
                } else {
                    pluralStringResource(R.plurals.folder_items, it, it)
                }
            }
            val when_ = remember(entry) { formatEntryTime(entry).ifBlank { null } }
            val size = remember(entry) {
                if (entry.isDirectory) null else formatSize(entry.size).ifBlank { null }
            }
            val detail = listOfNotNull(size, held, when_).joinToString("  ·  ")
            // The compact view is the name alone -- the second line is what the
            // roomy list adds and the compact one drops.
            if (detail.isNotBlank() && !dense) {
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
        if (!selecting && !readOnly) {
            if (showsFetchButton(isLocal = isLocal, isDirectory = entry.isDirectory)) {
                IconButton(onClick = { actions.onDownload(entry) }) {
                    Icon(
                        painterResource(R.drawable.ic_action_download),
                        contentDescription = stringResource(R.string.browse_download, entry.name),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            // The Box is the anchor. Without it the menu hangs off the row
            // that contains the button, which is the full width of the
            // screen, and a menu opened from the right edge appears at the
            // left one.
            Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(
                        painterResource(R.drawable.ic_menu_more),
                        contentDescription = stringResource(R.string.browse_more, entry.name),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    // Only on the phone, and only for a file: a row on a
                    // server is not a file this device can hand to anything.
                    if (isLocal && !entry.isDirectory) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.browse_open_with)) },
                            onClick = {
                                menuOpen = false
                                actions.onOpenWith(entry)
                            },
                        )
                    }
                    // A file on a server has the download button beside it;
                    // a folder has nowhere else to be asked for on its own.
                    if (entry.isDirectory && !isLocal) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.browse_download_folder)) },
                            onClick = {
                                menuOpen = false
                                actions.onDownload(entry)
                            },
                        )
                    }
                    // A file on the phone can be summed, to check it against a
                    // published hash or a copy that should be the same bytes.
                    if (isLocal && !entry.isDirectory) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.checksum_menu)) },
                            onClick = {
                                menuOpen = false
                                actions.onChecksum(entry)
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.menu_properties)) },
                        onClick = {
                            menuOpen = false
                            actions.onProperties(entry)
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_rename)) },
                        onClick = {
                            menuOpen = false
                            onRename()
                        },
                    )
                    // Next to properties on purpose: the permissions are
                    // what properties is usually opened to read, and being
                    // able to read them and not change them is how somebody
                    // ends up at a computer to fix a transfer that failed.
                    if (!isLocal) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_change_mode)) },
                            onClick = {
                                menuOpen = false
                                actions.onChangeMode(entry)
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_delete)) },
                        onClick = {
                            menuOpen = false
                            onDelete()
                        },
                    )
                }
            }
        }
    }
}

// A gallery cell is about a third of the screen, so its thumbnail is decoded
// larger than the list's small tile -- but still far under the full photo.
private const val GALLERY_THUMB_PX = 320

// The smallest a gallery square is allowed to get before a column is dropped.
// Three across on a phone (~360dp), four on the fold's cover (~466dp) and each
// pane of its opened-out main display (~485dp) -- so a wide pane shows more
// squares rather than bigger ones.
private val GALLERY_MIN_CELL = 110.dp

// How long the just-landed row stays lit. Long enough to catch the eye after
// the scroll settles, short enough not to look like a selection that stuck.
private const val SPOTLIGHT_FLASH_MILLIS = 1300L

/**
 * One square of the gallery: a big thumbnail filling the cell for a local
 * picture or film, a coloured tile with the kind's glyph for anything else. A
 * tap opens (or picks, in selection mode); a long press starts picking. A picked
 * cell is dimmed with a check in the corner.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun GalleryCell(
    entry: DirectoryEntry,
    selected: Boolean,
    selecting: Boolean,
    isLocal: Boolean,
    folder: String,
    actions: EntryActions,
    site: SiteEntity? = null,
    thumbs: ServerThumbnails? = null,
    /** Ringed for a moment because the action that just ran landed on this cell. */
    highlighted: Boolean = false,
) {
    val kind = remember(entry.name, entry.isDirectory) { kindOf(entry.name, entry.isDirectory) }
    val thumbFile = if (isLocal && !entry.isDirectory && Thumbnails.handles(kind)) {
        remember(folder, entry.name) { java.io.File(folder, entry.name) }
    } else {
        null
    }
    // A picture or song on a server fills its square the same way a local one
    // does, once its preview is fetched; until then a wash of the kind colour
    // with a spinner, and the kind's glyph if there is no picture.
    val serverEligible = thumbs != null && site != null && !entry.isDirectory &&
        thumbs.eligible(kind, entry.size)
    val serverState = if (serverEligible) {
        rememberServerThumb(
            thumbs = thumbs!!,
            site = site!!,
            remotePath = FilePath.child(folder, entry.name),
            modifiedToken = entry.time?.epochMillis?.toString() ?: "",
            sizeBytes = entry.size,
            kind = kind,
            sizePx = GALLERY_THUMB_PX,
        )
    } else {
        null
    }
    val serverBitmap = (serverState as? ServerThumbState.Ready)?.bitmap
    val hasThumb = thumbFile != null || serverBitmap != null
    val description = stringResource(R.string.browse_select, entry.name)
    val ring by animateColorAsState(
        targetValue = if (highlighted) MaterialTheme.colorScheme.tertiary else Color.Transparent,
        animationSpec = tween(durationMillis = if (highlighted) 0 else 600),
        label = "cellRing",
    )
    Box(
        modifier = Modifier
            .padding(2.dp)
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(RoundedCornerShape(10.dp))
            .border(3.dp, ring, RoundedCornerShape(10.dp))
            .background(if (hasThumb) Color.Black else colourFor(kind))
            .combinedClickable(
                onClick = {
                    when {
                        selecting -> actions.onToggleSelected(entry)
                        entry.isDirectory -> actions.onOpen(entry)
                        else -> actions.onOpenFile(entry)
                    }
                },
                onLongClick = { actions.onToggleSelected(entry) },
            ),
        contentAlignment = Alignment.Center,
    ) {
        when {
            thumbFile != null -> GalleryThumb(thumbFile, kind, description)
            serverBitmap != null -> GalleryThumbImage(serverBitmap, kind, description)

            serverState is ServerThumbState.Loading -> {
                Box(Modifier.fillMaxSize().background(colourFor(kind).copy(alpha = 0.35f)))
                CircularProgressIndicator(
                    modifier = Modifier.size(28.dp),
                    strokeWidth = 3.dp,
                    color = Color.White,
                )
            }

            else -> Icon(
                painter = painterResource(kind.glyph),
                contentDescription = description,
                tint = Color.Unspecified,
                modifier = Modifier.fillMaxWidth(0.34f).aspectRatio(1f),
            )
        }
        if (selected) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
            )
            Icon(
                Icons.Filled.CheckCircle,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(22.dp),
            )
        }
    }
}

/** The gallery's thumbnail, loaded to fill the square, or the picture's own black. */
@Composable
private fun GalleryThumb(file: java.io.File, kind: FileKind, description: String?) {
    val thumb = produceState<ImageBitmap?>(null, file.path, file.lastModified()) {
        value = withContext(Dispatchers.IO) { Thumbnails.load(file, kind, GALLERY_THUMB_PX)?.asImageBitmap() }
    }.value
    val bitmap = thumb
    if (bitmap != null) {
        GalleryThumbImage(bitmap, kind, description)
    } else {
        // While it loads (or if it has none), a muted wash of the kind's colour
        // rather than a flash of black.
        Box(Modifier.fillMaxSize().background(colourFor(kind).copy(alpha = 0.35f)))
    }
}

@Composable
private fun GridTile(
    entry: DirectoryEntry,
    selected: Boolean,
    selecting: Boolean,
    isLocal: Boolean,
    folder: String,
    actions: EntryActions,
    site: SiteEntity? = null,
    thumbs: ServerThumbnails? = null,
    /** Tinted for a moment because the action that just ran landed on this tile. */
    highlighted: Boolean = false,
) {
    val kind = remember(entry.name, entry.isDirectory) { kindOf(entry.name, entry.isDirectory) }
    val chip = colourFor(kind)
    val thumbFile = if (isLocal && !entry.isDirectory && Thumbnails.handles(kind)) {
        remember(folder, entry.name) { java.io.File(folder, entry.name) }
    } else {
        null
    }
    val tile by animateColorAsState(
        targetValue = when {
            selected -> MaterialTheme.colorScheme.primaryContainer
            highlighted -> MaterialTheme.colorScheme.tertiaryContainer
            else -> MaterialTheme.colorScheme.surface
        },
        animationSpec = tween(durationMillis = if (highlighted) 0 else 600),
        label = "tileFlash",
    )
    Column(
        modifier = Modifier
            .padding(4.dp)
            .background(tile, RoundedCornerShape(12.dp))
            .clickable {
                when {
                    selecting -> actions.onToggleSelected(entry)
                    entry.isDirectory -> actions.onOpen(entry)
                    else -> actions.onOpenFile(entry)
                }
            }
            .padding(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // A tile has no room for a checkbox beside it, so the icon carries the
        // state as well as the tap: selected, it becomes a filled check;
        // otherwise a local picture, film or song shows its own thumbnail.
        val selectDescription = stringResource(R.string.browse_select, entry.name)
        if (selected) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(chip)
                    .clickable { actions.onToggleSelected(entry) },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Filled.Check,
                    contentDescription = stringResource(R.string.browse_select, entry.name),
                    tint = Color.White,
                )
            }
        } else if (thumbFile != null) {
            EntryThumb(
                file = thumbFile,
                kind = kind,
                contentDescription = selectDescription,
                modifier = Modifier.clickable { actions.onToggleSelected(entry) },
                size = 48.dp,
                cornerRadius = 14.dp,
            )
        } else if (thumbs != null && site != null && !entry.isDirectory && thumbs.eligible(kind, entry.size)) {
            ServerThumb(
                thumbs = thumbs,
                site = site,
                remotePath = FilePath.child(folder, entry.name),
                modifiedToken = entry.time?.epochMillis?.toString() ?: "",
                sizeBytes = entry.size,
                kind = kind,
                contentDescription = selectDescription,
                modifier = Modifier.clickable { actions.onToggleSelected(entry) },
                size = 48.dp,
                cornerRadius = 14.dp,
            )
        } else {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(chip)
                    .clickable { actions.onToggleSelected(entry) },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(kind.glyph),
                    contentDescription = selectDescription,
                    // Already white, and part of it white at reduced alpha,
                    // which is what keeps a page distinct from its lines.
                    tint = Color.Unspecified,
                    modifier = Modifier.size(26.dp),
                )
            }
        }
        Text(
            entry.name,
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (!entry.isDirectory) {
            Text(
                formatSize(entry.size),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}



/**
 * The checksum dialog: a file's fingerprint, the algorithm it is read in, and
 * a box to paste a published value into so a match or a mismatch is plain.
 *
 * The hash is tapped to copy -- a hash is for pasting, and reading forty hex
 * digits back by eye is exactly what this saves. Comparing is forgiving of
 * case and stray spaces, the two ways a pasted sum differs without meaning to.
 */
@Composable
internal fun ChecksumDialog(
    state: ChecksumState,
    onAlgorithm: (Checksums.Algorithm) -> Unit,
    onDismiss: () -> Unit,
) {
    OloDialog(
        title = state.name,
        onDismiss = onDismiss,
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    for (algorithm in Checksums.Algorithm.entries) {
                        AlgorithmChip(
                            label = algorithm.label,
                            chosen = algorithm == state.algorithm,
                            onClick = { onAlgorithm(algorithm) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                when {
                    state.hash == null -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(
                            stringResource(R.string.checksum_computing),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    state.hash.isEmpty() -> Text(
                        stringResource(R.string.checksum_unreadable),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.status.failed,
                    )

                    else -> {
                        val clipboard = LocalClipboardManager.current
                        val context = LocalContext.current
                        val copied = stringResource(R.string.checksum_copied)
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = MaterialTheme.shapes.small,
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        clipboard.setText(AnnotatedString(state.hash))
                                        android.widget.Toast
                                            .makeText(context, copied, android.widget.Toast.LENGTH_SHORT)
                                            .show()
                                    }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    state.hash,
                                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(Modifier.width(8.dp))
                                Icon(
                                    painterResource(R.drawable.ic_action_copy),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }

                        var expected by remember { mutableStateOf("") }
                        OloTextField(
                            value = expected,
                            onValueChange = { expected = it },
                            label = stringResource(R.string.checksum_expected),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        val cleaned = expected.trim().replace(" ", "")
                        if (cleaned.isNotEmpty()) {
                            val matches = cleaned.equals(state.hash, ignoreCase = true)
                            Text(
                                stringResource(
                                    if (matches) R.string.checksum_match else R.string.checksum_mismatch,
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = if (matches) MaterialTheme.status.done else MaterialTheme.status.failed,
                            )
                        }
                    }
                }
            }
        },
        action = {
            TextButton(onClick = onDismiss, shape = MaterialTheme.shapes.small) { Text(stringResource(R.string.action_close)) }
        },
    )
}

/** One algorithm to pick, filled when chosen -- the compress dialog's pill. */
@Composable
private fun AlgorithmChip(
    label: String,
    chosen: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = if (chosen) MaterialTheme.colorScheme.primary else Color.Transparent,
        contentColor = if (chosen) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
        border = if (chosen) null else androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.clickable(onClick = onClick).padding(vertical = 10.dp),
            horizontalArrangement = Arrangement.Center,
        ) {
            Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
        }
    }
}

/**
 * Renaming a batch of files by one rule, with the result shown before it runs.
 *
 * The rule is find-and-replace, a prefix, a suffix, and optional numbering --
 * applied to each name's stem so extensions are never disturbed (see
 * [BulkRename]). The preview below the fields is the very answer the rename
 * will produce, and it turns the confirm off when two files would end up with
 * the same name, when a new name is already taken by a file not being renamed,
 * or when nothing changes -- the three ways a batch rename goes wrong.
 */
@Composable
internal fun BulkRenameDialog(
    targets: List<org.filezilla.android.files.BulkRename.Target>,
    existingNames: Set<String>,
    onDismiss: () -> Unit,
    onRename: (List<org.filezilla.android.files.BulkRename.Change>) -> Unit,
) {
    var prefix by remember { mutableStateOf("") }
    var suffix by remember { mutableStateOf("") }
    var find by remember { mutableStateOf("") }
    var replace by remember { mutableStateOf("") }
    var numbered by remember { mutableStateOf(false) }
    var startText by remember { mutableStateOf("1") }

    val rule = org.filezilla.android.files.BulkRename.Rule(
        prefix = prefix,
        suffix = suffix,
        find = find,
        replace = replace,
        numberFrom = (startText.toIntOrNull() ?: 1).takeIf { numbered },
    )
    val changes = remember(targets, rule) {
        org.filezilla.android.files.BulkRename.apply(targets, rule)
    }
    val oldNames = remember(targets) { targets.map { it.name }.toSet() }
    val newNames = changes.map { it.to }
    val duplicate = newNames.size != newNames.toSet().size
    val empties = changes.any { it.to.isBlank() }
    val collision = changes.any { it.to != it.from && it.to !in oldNames && it.to in existingNames }
    val changedCount = changes.count { it.from != it.to }
    val problem = when {
        empties -> R.string.bulk_rename_empty
        duplicate || collision -> R.string.bulk_rename_conflict
        changedCount == 0 -> R.string.bulk_rename_none
        else -> null
    }

    OloDialog(
        title = stringResource(R.string.bulk_rename_title, targets.size),
        onDismiss = onDismiss,
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OloTextField(prefix, { prefix = it }, stringResource(R.string.bulk_rename_prefix), Modifier.weight(1f))
                    OloTextField(suffix, { suffix = it }, stringResource(R.string.bulk_rename_suffix), Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OloTextField(find, { find = it }, stringResource(R.string.bulk_rename_find), Modifier.weight(1f))
                    OloTextField(replace, { replace = it }, stringResource(R.string.bulk_rename_replace), Modifier.weight(1f))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = numbered, onCheckedChange = { numbered = it })
                    Text(
                        stringResource(R.string.bulk_rename_number),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    androidx.compose.animation.AnimatedVisibility(visible = numbered) {
                        OloTextField(
                            startText,
                            { startText = it.filter { c -> c.isDigit() }.take(6) },
                            stringResource(R.string.bulk_rename_start),
                            Modifier.width(96.dp),
                        )
                    }
                }

                HorizontalDivider()
                // The result, capped so a big selection scrolls rather than
                // pushing the buttons off the screen.
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 190.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    for (change in changes) {
                        val unchanged = change.from == change.to
                        val clashes = !unchanged && change.to != change.from &&
                            change.to !in oldNames && change.to in existingNames
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                change.to.ifBlank { "—" },
                                style = MaterialTheme.typography.bodySmall
                                    .copy(fontFamily = FontFamily.Monospace),
                                color = when {
                                    clashes || change.to.isBlank() -> MaterialTheme.status.failed
                                    unchanged -> MaterialTheme.colorScheme.onSurfaceVariant
                                    else -> MaterialTheme.colorScheme.onSurface
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
                problem?.let {
                    Text(
                        stringResource(it),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.status.failed,
                    )
                }
            }
        },
        action = {
            ConfirmButton(
                text = stringResource(R.string.action_change),
                onClick = { onRename(changes) },
                enabled = problem == null,
            )
        },
    )
}

/** The root's `move` curve and `medium` time (OLO-Design `tokens/motion.md`). */
private val SettleMove = tween<IntOffset>(durationMillis = 250, easing = CubicBezierEasing(0.2f, 0f, 0f, 1f))
private val SettleFade = tween<Float>(durationMillis = 200)
