package org.filezilla.android.ui

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.filezilla.android.service.LocalWorkService
import org.filezilla.android.storage.ConflictChoice
import org.filezilla.android.storage.DownloadConflict
import org.filezilla.android.storage.DownloadDestination
import org.filezilla.android.storage.firstFreeName
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import org.filezilla.android.AppGraph
import org.filezilla.android.R
import org.filezilla.android.archive.ArchiveBrowsing
import org.filezilla.android.archive.ArchiveNav
import org.filezilla.android.archive.WrongPassword
import org.filezilla.android.archive.ArchiveSession
import org.filezilla.android.archive.ArchiveEntry
import org.filezilla.android.archive.ArchiveExtract
import org.filezilla.android.archive.ArchiveWriter
import org.filezilla.android.archive.Archives
import org.filezilla.android.archive.SplitParts
import org.filezilla.android.archive.RarNative
import org.filezilla.android.archive.SevenZipNative
import org.filezilla.android.archive.ExtractResult
import org.filezilla.android.data.RecentEntry
import org.filezilla.android.data.Bookmark
import org.filezilla.android.data.SiteEntity
import org.filezilla.android.files.FileMode
import org.filezilla.ftp.transfer.TransferAbort
import org.filezilla.android.storage.ViewCache
import org.filezilla.ftp.net.CertificateNotTrusted
import org.filezilla.android.files.AccessRoute
import org.filezilla.android.files.FilePath
import org.filezilla.android.files.LocalOperations
import org.filezilla.android.files.LocalWalk
import org.filezilla.android.files.RecentAvailability
import org.filezilla.android.files.RecentLocator
import org.filezilla.android.files.recentAvailability
import org.filezilla.android.files.localParent
import org.filezilla.android.files.StorageRoot
import org.filezilla.android.transfer.ActiveProgress
import org.filezilla.android.transfer.LogLine
import org.filezilla.android.viewer.ComicSeries
import org.filezilla.android.viewer.ImageFiles
import org.filezilla.android.viewer.TextFiles
import org.filezilla.ftp.journal.TransferRecord
import org.filezilla.ftp.journal.TransferState
import org.filezilla.ftp.listing.DirectoryEntry

/**
 * What one pane is showing, and whether it is busy or broken.
 *
 * One type for both sides. The phone and a server differ in how their rows
 * are fetched and in nothing else the screen cares about, so a second
 * near-identical state would only be a second place for the two to drift --
 * which is exactly how the single-file download path came to skip a check
 * the other paths made.
 */
data class BrowseState(
    val source: PaneSource = PaneSource.Empty,
    /**
     * Empty until the pane has been somewhere.
     *
     * Not "/", which is what it was. A pane asks for its remembered folder
     * when its path is empty, and a root that is not empty answered that
     * question wrongly: a restored pane opened the filesystem root, which
     * cannot be listed, instead of the folder it was left in.
     */
    val path: String = "",
    val entries: List<DirectoryEntry> = emptyList(),
    val loading: Boolean = false,
    /**
     * True for the first leg of a remote load -- opening (or reopening) the
     * connection -- and cleared the moment the session is ready, before the
     * directory is listed. [loading] stays set across both legs; this only
     * says which leg we are in, so a slow connect can say "연결 중" and a slow
     * listing "불러오는 중". On the phone, and once connected, it is false.
     */
    val connecting: Boolean = false,
    val error: ConnectionFailure? = null,

    /** Names of the selected rows; empty means selection mode is off. */
    val selection: Set<String> = emptySet(),
    /** True once the user has entered selection mode, even with nothing picked. */
    val selecting: Boolean = false,
    val filter: String = "",
    val filterOpen: Boolean = false,
    /**
     * A search below this folder, or null when only the filter is running.
     *
     * Kept apart from [filter] deliberately. The filter is a pure predicate
     * over [entries] and stays instant; this one reads folders, costs a
     * round trip each on a server, and is something the user asks for.
     */
    val search: SearchState? = null,
    /** The entry whose properties are being shown, if any. */
    val properties: DirectoryEntry? = null,

    /**
     * The name of a row to scroll to and flash once, or null.
     *
     * Set when an action lands a result in this folder -- a folder just made,
     * a file copied or moved in, an upload that finished here -- so the screen
     * goes to the result rather than leaving the user to find it. Carried
     * across the refresh that follows the action (a plain [copy] keeps it),
     * read by the pane, and cleared the moment it has been shown. Cleared on
     * any ordinary navigation, so it never flashes a same-named row in another
     * folder.
     */
    val spotlight: String? = null,

    /**
     * The archive this pane is looking inside, or null for an ordinary folder.
     *
     * When set, the pane's rows are the archive's, its breadcrumb continues
     * into the archive, and the write actions are put away: an archive is
     * browsed, not edited in place.
     */
    val archive: ArchiveSession? = null,
) {

    /** The server this pane is on, or null when it is the phone or empty. */
    val site: SiteEntity? get() = (source as? PaneSource.Remote)?.site

    val isLocal: Boolean get() = source is PaneSource.Local

    /** Selection survives a refresh only for rows that are still there. */
    fun prunedSelection(rows: List<DirectoryEntry>): Set<String> =
        selection intersect rows.map { it.name }.toSet()

    /**
     * Picks or unpicks one row.
     *
     * Selecting always turns selection mode on, because tapping a row's icon
     * is a way *into* selection mode -- otherwise the first tap would add to a
     * selection the screen is not showing, and appear to do nothing.
     */
    fun withToggled(name: String): BrowseState = copy(
        selecting = true,
        selection = if (name in selection) selection - name else selection + name,
    )
}

/**
 * A search below the folder on screen, as the screen sees it.
 *
 * Filled as the walk goes rather than at the end of it: on a server a deep
 * search is a round trip per folder, so waiting for the whole thing before
 * showing anything would mean a blank screen for however long that takes.
 */
data class SearchState(
    /** What is being looked for; kept so a changed filter can end the search. */
    val needle: String,
    val running: Boolean = true,
    val hits: List<SearchHit> = emptyList(),
    /** True when a limit was hit, so the count is not the whole answer. */
    val truncated: Boolean = false,
    val cancelled: Boolean = false,
    /** Folders opened so far, which is what the search has cost. */
    val foldersRead: Int = 0,
)

/** Which side the file tab is showing. The seed of the two panes. */
enum class FileSide { LOCAL, REMOTE }

/**
 * How far a paste inside the phone has got, for the badge in the corner.
 *
 * A copy inside the phone was the one kind of transfer nothing watched. The
 * queue at the foot of the screen is fed by the transfer journal, which only
 * network transfers write to, so a local copy left the bottom count at zero
 * and all the screen could say was a bar sweeping left to right forever --
 * which says "working" and never "how much". This is what the copy is
 * actually doing, kept apart from the pane state because it belongs to the
 * operation rather than to either folder, and read by the round badge that
 * takes the new-thing button's place while a copy runs.
 *
 * [bytesTotal] is null until the background size scan finishes, which is why
 * [fraction] can be null: with no total there is no fraction, and the badge
 * shows an indeterminate sweep until there is one. [done] is set for the brief
 * moment at the end, so the badge can show a tick before it goes away.
 */
data class LocalPasteProgress(
    val filesDone: Int = 0,
    /** Top-level items picked; null only in the first instant, before it is known. */
    val filesTotal: Int? = null,
    val bytesDone: Long = 0,
    val bytesTotal: Long? = null,
    /** The item being copied right now, for the detail sheet. */
    val currentName: String = "",
    val done: Boolean = false,
) {
    /**
     * How full the ring is, 0..1, or null while there is no total to measure
     * against. A total of zero -- every picked item empty -- counts as full
     * rather than as a division by nothing.
     */
    val fraction: Float? get() = bytesTotal?.let { total ->
        if (total <= 0L) 1f else (bytesDone.toFloat() / total).coerceIn(0f, 1f)
    }
}

/** What the local pane is showing, and why it is not showing anything. */
data class LocalBrowseState(
    val path: String = "",
    val entries: List<DirectoryEntry> = emptyList(),
    val loading: Boolean = false,
    /** Already readable; the pane has nowhere better to put a failure. */
    val error: String? = null,
    /** False while the app cannot see the device's storage at all. */
    val granted: Boolean = false,
    val route: AccessRoute = AccessRoute.ALL_FILES_SETTING,
)

class MainViewModel @JvmOverloads constructor(
    application: Application,
    /**
     * Where blocking work -- reading an archive, listing a folder, a storage
     * round trip -- is run, off the main thread. Injected so a test can pass a
     * dispatcher it controls and have that work finish deterministically when it
     * pumps the looper, rather than racing a real thread pool under load (which
     * is what made the archive end-to-end tests flaky). Defaults to
     * [Dispatchers.IO] in the app.
     */
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : AndroidViewModel(application) {

    private val graph = AppGraph.of(application)

    val sites: StateFlow<List<SiteEntity>> = graph.database.sites().observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * The standing scheduled mirrors: the list and its CRUD, lifted out of here
     * into one class. The draft a new job is built from still comes from the
     * panes via [syncJobDraftFromPanes], which stays here because only this
     * knows the panes.
     */
    val scheduledSync = ScheduledSyncController(application, graph.database.syncJobs(), viewModelScope)

    /**
     * The phone's trash -- the waiting files and the restore/erase of them --
     * lifted out of here into one class. It depends on this only for two
     * things the view model alone can answer: naming the volume a path sits on
     * ([recentSource]) and redrawing the open folders after a restore
     * ([relistLocalPanes]), both handed in rather than reached back for.
     */
    val trash = TrashController(
        application,
        graph.volumes,
        graph.preferences,
        viewModelScope,
        ::recentSource,
        ::relistLocalPanes,
        logError = { graph.log.log(org.filezilla.ftp.protocol.LogLevel.ERROR, it) },
    )

    /**
     * The photo info sheet -- an image's EXIF and the few edits made to it --
     * lifted out of here into one class. It knows nothing of panes or servers:
     * the view model resolves the open image to a file and hands it to
     * [PhotoController.open].
     */
    val photo = PhotoController(application, viewModelScope)

    val transfers: StateFlow<List<TransferRecord>> = graph.transfers.observeTransfers()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * Whether the queue holds work the service should be running -- the states
     * [runQueue][org.filezilla.android.transfer.TransferManager] actually
     * drains. A paused or finished transfer is not it, so this never asks the
     * service to start for something it would not touch; it is what the resumed
     * screen checks before handing the queue back to the service, in case an
     * earlier start was refused while a permission dialog had the app off-top.
     */
    fun hasQueuedWork(): Boolean = transfers.value.any {
        it.state == TransferState.PENDING || it.state == TransferState.INTERRUPTED
    }

    val log: StateFlow<List<LogLine>> get() = graph.log.log

    /**
     * The transfers moving right now, keyed by id.
     *
     * Two run at once, so the queue screen matches each card against this
     * rather than against one "current" transfer.
     */
    val active: StateFlow<Map<String, ActiveProgress>> = graph.transfers.activeTransfers

    // ------------------------------------------------------------ the panes

    private var paneStates by mutableStateOf(
        mapOf(
            PaneId.LEFT to BrowseState(source = defaultSourceFor(PaneId.LEFT)),
            PaneId.RIGHT to BrowseState(source = defaultSourceFor(PaneId.RIGHT)),
        ),
    )

    /**
     * The pane the user is looking at.
     *
     * Read from the pager rather than tracked alongside it: two ideas of
     * which pane is in front is one more than can be kept in step, and the
     * toolbar acting on the pane you cannot see is the bug that would follow.
     */
    var activePane by mutableStateOf(PaneId.LEFT)
        private set

    fun pane(id: PaneId): BrowseState = paneStates.getValue(id)

    /**
     * Makes [id] the pane the toolbar and the bars act on, without opening it.
     *
     * Separate from [showPane] because with both panes on screen focus moves
     * by touch, many times, and re-listing a folder on every touch would be a
     * listing nobody asked for -- and, on a server, a login.
     */
    fun focusPane(id: PaneId) {
        if (activePane != id) activePane = id
    }

    /** Lists [id] if it has nothing yet, and leaves it alone if it has. */
    fun ensureOpen(id: PaneId) {
        val state = pane(id)
        if (state.entries.isEmpty() && !state.loading && state.error == null) open(id)
    }

    fun showPane(id: PaneId) {
        activePane = id
        val state = pane(id)
        // A pane swiped to for the first time has nothing in it yet.
        if (state.entries.isEmpty() && !state.loading && state.error == null) open(id)
    }

    private fun update(id: PaneId, block: (BrowseState) -> BrowseState) {
        paneStates = paneStates + (id to block(paneStates.getValue(id)))
    }

    /**
     * Which listing each pane is waiting for.
     *
     * A listing is asked for on the main thread and answered later, so two
     * can be in flight at once and the one that lands last wins -- whichever
     * was asked for last. Tapping into a folder while the one above it was
     * still being read left the header naming the folder tapped and the rows
     * belonging to the folder left behind, and the app looked like it had
     * simply failed to open anything.
     *
     * Comparing paths is not enough to sort that out: a refresh lists the
     * path it is already on, and a server decides for itself where a path
     * landed. So each ask takes a number and only the newest may speak.
     */
    private val listingAsked = mutableMapOf<PaneId, Int>()

    /** Claims the pane for a new listing, and hands back the number to quote. */
    private fun askForListing(id: PaneId): Int {
        val next = (listingAsked[id] ?: 0) + 1
        listingAsked[id] = next
        return next
    }

    /** Whether an answer that started as [asked] is still the one being waited for. */
    private fun stillWanted(id: PaneId, asked: Int): Boolean = listingAsked[id] == asked

    /**
     * The pane every existing action works on.
     *
     * The toolbar, the selection and the download button were all written
     * against one browser, and they all mean "the one in front" -- so rather
     * than thread a pane through every one of them, the one in front is what
     * this returns.
     */
    var browse: BrowseState
        get() = pane(activePane)
        private set(value) {
            paneStates = paneStates + (activePane to value)
        }

    /** Sort, view and folder options, remembered between runs. */
    var options by mutableStateOf(graph.preferences.browseOptions)
        private set

    /** The listing as the screen shows it: filtered, sorted, arranged. */
    val visibleEntries: List<DirectoryEntry>
        get() = visibleEntries(activePane)

    /** One pane's rows as the screen shows them, through the shared ordering. */
    fun visibleEntries(id: PaneId): List<DirectoryEntry> =
        pane(id).let { BrowseListing.arrange(it.entries, optionsFor(id), it.filter) }

    /** Whether transfers wait for Wi-Fi rather than using mobile data. */
    var wifiOnly by mutableStateOf(graph.preferences.wifiOnly)
        private set

    /**
     * Takes effect at once, not on the next app start: someone turning this on
     * because they just noticed a 1.9 GB download on mobile data means now.
     */
    fun applyWifiOnly(enabled: Boolean) {
        graph.preferences.wifiOnly = enabled
        wifiOnly = enabled
        graph.networkGate.policy = graph.preferences.networkPolicy
    }

    /** Fetches and decodes thumbnails for pictures and songs on a server. */
    val serverThumbnails get() = graph.serverThumbnails

    /** Whether server pictures and songs show a fetched thumbnail. */
    var serverThumbnailsEnabled by mutableStateOf(graph.preferences.serverThumbnails)
        private set

    /** Whether those thumbnails are fetched only on an unmetered connection. */
    var serverThumbnailsWifiOnly by mutableStateOf(graph.preferences.serverThumbnailsWifiOnly)
        private set

    fun applyServerThumbnails(enabled: Boolean) {
        graph.preferences.serverThumbnails = enabled
        serverThumbnailsEnabled = enabled
    }

    fun applyServerThumbnailsWifiOnly(enabled: Boolean) {
        graph.preferences.serverThumbnailsWifiOnly = enabled
        serverThumbnailsWifiOnly = enabled
    }

    /**
     * Whether a transfer started now would actually run.
     *
     * False when the user asked for Wi-Fi only and the phone is on mobile
     * data. The queue screen uses it to explain why a transfer it was just
     * told to restart has gone back to waiting, rather than leaving the button
     * looking broken in exactly the case it is most likely to be pressed.
     */
    fun transfersAllowedNow(): Boolean = graph.networkGate.currentlyAllowed()

    /**
     * Where a download from [from] would land; see [destinationFor].
     *
     * The other pane, always. What this replaces was a folder chosen once
     * through the system picker and then never seen again -- so a transfer
     * could be running while the header said no folder had been chosen, and
     * both were true.
     */
    fun downloadDestination(from: PaneId = activePane): Destination =
        destinationFor(pane(facing(from)), storageGranted)

    /** The pane that is not this one. There are two, and that is the point. */
    fun facing(id: PaneId): PaneId = PaneId.entries.first { it != id }

    // ------------------------------------------------------- pane navigation

    /**
     * Lists whatever [id] is pointed at, from its own remembered folder.
     *
     * One entry point for both sides. Which one it goes to is the pane's
     * source and nothing else, so a pane that is switched from the phone to a
     * server keeps behaving like the same pane.
     */
    fun open(id: PaneId) {
        when (val source = pane(id).source) {
            is PaneSource.Local -> openLocal(id, pane(id).path.ifEmpty { rememberedLocal(id) })
            // A null path lets the server choose, which is what PWD is for.
            is PaneSource.Remote -> loadRemote(
                id,
                source.site,
                // A fresh pane -- a restart, or a server just picked -- starts
                // at the site's own initial folder, not wherever it was last
                // left. A deep last folder with a lot in it is slow to list, and
                // a launch should not wait on it; a null path then lets the
                // server's PWD decide. The current folder (a refresh) is kept.
                pane(id).path.ifEmpty { source.site.initialPath.orEmpty() }
                    .takeIf { it.isNotEmpty() },
                // This is the refresh gesture as well as the first load, and
                // refresh means ask the server. A pane that answered a pull
                // from memory would be a pane that cannot be made to tell
                // the truth, which is worse than a slow one.
                fresh = true,
            )

            PaneSource.Empty -> Unit
        }
    }

    /** Lists [path] in [id], whichever kind of place it is. */
    fun openPath(id: PaneId, path: String) {
        // Ordinary navigation forgets any pending spotlight: a row flagged to
        // flash in the folder we are leaving must not relight a same-named row
        // in the one we arrive at.
        if (pane(id).spotlight != null) update(id) { it.copy(spotlight = null) }
        when (val source = pane(id).source) {
            is PaneSource.Local -> openLocal(id, path)
            is PaneSource.Remote -> loadRemote(id, source.site, path)
            PaneSource.Empty -> Unit
        }
    }

    /**
     * Flags [name] to be scrolled to and flashed in [id] once it next appears.
     *
     * Set before the refresh that an action triggers; the refresh keeps it,
     * and the pane clears it through [spotlit] the instant it has been shown.
     */
    private fun spotlight(id: PaneId, name: String?) {
        update(id) { it.copy(spotlight = name) }
    }

    /** The pane has scrolled to and flashed its spotlight row; forget it. */
    fun spotlit(id: PaneId) {
        if (pane(id).spotlight != null) update(id) { it.copy(spotlight = null) }
    }

    fun openChild(id: PaneId, name: String) = openPath(id, FilePath.child(pane(id).path, name))

    /** Walks up, or does nothing at the top rather than looping. */
    fun up(id: PaneId) {
        if (pane(id).archive != null) { archiveUp(id); return }
        parentOf(id)?.let { openPath(id, it) }
    }

    fun canGoUp(id: PaneId): Boolean = pane(id).archive != null || parentOf(id) != null

    /**
     * The folder above this pane's, bounded by what the pane can reach.
     *
     * A server's tree ends at its own root, which plain path arithmetic
     * already gets right. The phone's does not: above a volume there are
     * folders no app may list, and walking into one turned the up button into
     * three more presses that each produced an error.
     */
    private fun parentOf(id: PaneId): String? {
        val state = pane(id)
        return if (state.isLocal) {
            localParent(state.path, graph.volumes.volumePaths())
        } else {
            FilePath.parent(state.path)
        }
    }

    /** Points a pane at the phone, remembering that it is there. */
    fun showLocal(id: PaneId) = showLocalAt(id, rememberedLocal(id))

    /**
     * Points a pane at one folder on the phone, whatever it was showing.
     *
     * Separate from [showLocal] because picking a volume from the storage
     * list means that volume, not the folder the pane was last left in --
     * which on a pane already showing the phone would ignore the tap.
     */
    fun showLocalAt(id: PaneId, path: String) {
        graph.preferences.setPaneIsLocal(id.name, true)
        graph.preferences.setPaneSiteId(id.name, null)
        update(id) { BrowseState(source = PaneSource.Local) }
        refreshStorageAccess()
        if (storageGranted) openLocal(id, path)
    }

    /** Points a pane at a server, remembering which. */
    fun showSite(id: PaneId, site: SiteEntity) {
        graph.preferences.setPaneIsLocal(id.name, false)
        graph.preferences.setPaneSiteId(id.name, site.id)
        update(id) { BrowseState(source = PaneSource.Remote(site), loading = true) }
        loadRemote(id, site, site.initialPath?.takeIf { it.isNotBlank() })
    }

    /** Points a pane at a server and a particular folder on it -- a bookmark's target. */
    fun showSiteAt(id: PaneId, site: SiteEntity, path: String) {
        graph.preferences.setPaneIsLocal(id.name, false)
        graph.preferences.setPaneSiteId(id.name, site.id)
        update(id) { BrowseState(source = PaneSource.Remote(site), loading = true) }
        loadRemote(id, site, path.takeIf { it.isNotBlank() })
    }

    // ------------------------------------------------------------ bookmarks

    /** Saved places, newest first; mirrors what is stored so the sheet updates. */
    var bookmarks by mutableStateOf(graph.preferences.bookmarks())
        private set

    /** Whether this pane is somewhere that can be saved -- a folder, not empty. */
    fun canBookmark(id: PaneId): Boolean = pane(id).source != PaneSource.Empty

    /**
     * Saves the pane's current folder. The label is the folder's own name, or
     * the server's name at a root where there is no folder name to take.
     */
    fun bookmarkCurrent(id: PaneId) {
        val state = pane(id)
        val site = state.site
        val fallback = site?.name?.ifBlank { site.host } ?: state.path.ifEmpty { FilePath.ROOT }
        val label = FilePath.name(state.path).ifEmpty { fallback }
        val bookmark = when {
            state.isLocal -> Bookmark(label, isLocal = true, path = state.path, siteId = "")
            site != null -> Bookmark(label, isLocal = false, path = state.path, siteId = site.id)
            else -> return
        }
        graph.preferences.addBookmark(bookmark)
        bookmarks = graph.preferences.bookmarks()
    }

    fun removeBookmark(bookmark: Bookmark) {
        graph.preferences.removeBookmark(bookmark)
        bookmarks = graph.preferences.bookmarks()
    }

    /**
     * Sends [id] to a saved place. A server bookmark whose site has since been
     * deleted cannot be opened, so it is dropped rather than left a dead row.
     */
    fun openBookmark(id: PaneId, bookmark: Bookmark) {
        if (bookmark.isLocal) {
            showLocalAt(id, bookmark.path)
            return
        }
        val site = sites.value.firstOrNull { it.id == bookmark.siteId }
        if (site == null) {
            removeBookmark(bookmark)
            return
        }
        showSiteAt(id, site, bookmark.path)
    }

    // ------------------------------------------------------------ checksum

    /** Summing a local file's fingerprint; the state and work live here. */
    val checksum = ChecksumController(viewModelScope)

    /** Opens the checksum dialog for a local file and starts summing it. */
    fun openChecksum(id: PaneId, entry: DirectoryEntry) {
        val folder = pane(id).path.takeIf { it.isNotEmpty() && pane(id).isLocal } ?: return
        if (entry.isDirectory) return
        checksum.start(java.io.File(folder, entry.name))
    }

    /**
     * Puts each pane back where it was left.
     *
     * Run once, from the view model's own start rather than from the screen,
     * so that a pane is already pointed somewhere before it is first drawn --
     * otherwise the left pane appears empty for as long as the first listing
     * takes, which reads as having lost the folder.
     */
    private fun restorePanes() {
        for (id in PaneId.entries) {
            val siteId = graph.preferences.paneSiteId(id.name)

            when {
                graph.preferences.paneIsLocal(id.name) ->
                    update(id) { it.copy(source = PaneSource.Local) }

                siteId != null -> viewModelScope.launch {
                    // The saved server may have been deleted since. Then the
                    // pane offers a choice rather than pointing at nothing.
                    graph.database.sites().byId(siteId)?.let { site ->
                        update(id) { it.copy(source = PaneSource.Remote(site)) }
                        if (activePane == id) open(id)
                    }
                }
            }
        }
        // Assigned rather than going through refreshStorageAccess, which
        // re-lists on a change and would list the active pane twice here --
        // once for the change from its starting false, once below.
        storageGranted = graph.storageAccess.isGranted()
        storageRoute = graph.storageAccess.route
        open(activePane)
    }

    /**
     * Where this pane last was on the phone.
     *
     * Kept apart from where it last was on a server, which is the bug this
     * shape fixes: one slot per pane meant switching a pane from a server to
     * the phone reused the server's path. A server sitting at "/" therefore
     * sent the pane to the root of the filesystem, which cannot be listed.
     *
     * A folder that has since gone -- deleted, or on a card that was removed
     * -- falls back to the default rather than opening an error, since the
     * pane has somewhere sensible to be and no reason not to be there.
     */
    private fun rememberedLocal(id: PaneId): String {
        val remembered = graph.preferences.panePath(id.name, LOCAL_SOURCE_KEY)
        if (remembered != null && java.io.File(remembered).isDirectory) return remembered
        return graph.volumes.defaultPath()
    }



    // ------------------------------------------------------- the clipboard

    /** What was cut or copied, and where from. Null until something is. */
    var clipboard by mutableStateOf<Clipboard?>(null)
        private set

    /**
     * How far the copy inside the phone has got, or null when none is running.
     *
     * Read by the round badge in the corner. Written from the ticker below
     * rather than from the copy loop itself: a buffered copy reports every
     * few kilobytes, and turning each of those into a recomposition would
     * spend more time drawing the badge than copying the file. So the loop
     * adds to plain counters and the ticker lifts them into this state a few
     * times a second, which is as often as a ring is worth redrawing.
     */
    var localPaste by mutableStateOf<LocalPasteProgress?>(null)
        private set

    // Written from the copy thread, read by the ticker. Plain and atomic
    // rather than snapshot state, so the copy does not touch the composition
    // on every chunk; the ticker is the one place these become state.
    private val pasteBytes = java.util.concurrent.atomic.AtomicLong(0)
    private val pasteFiles = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var pasteName = ""
    @Volatile private var pasteStopped = false

    /** Stops the running copy at the next chunk; the files already copied stay. */
    fun cancelPaste() {
        pasteStopped = true
    }

    /** Picks up the pane's selection, leaving the originals where they are. */
    fun copySelection(id: PaneId) = pickUp(id, ClipboardMode.COPY)

    /** Picks it up to be moved: the originals go when it is put down. */
    fun cutSelection(id: PaneId) = pickUp(id, ClipboardMode.MOVE)

    private fun pickUp(id: PaneId, mode: ClipboardMode) {
        val state = pane(id)
        if (state.selection.isEmpty()) return
        clipboard = Clipboard(mode, state.source, state.path, state.selection.toList())
        update(id) { it.copy(selection = emptySet(), selecting = false) }
    }

    fun clearClipboard() {
        clipboard = null
    }

    /** Why a paste into [id] would not work, or null when it would. */
    fun pasteRefusal(id: PaneId): PasteRefusal? =
        PasteRules.refusal(clipboard, pane(id).source, pane(id).path)

    fun pasteKind(id: PaneId): PasteKind? = PasteRules.kind(clipboard, pane(id).source)

    /**
     * Puts down what is held, as a transfer when the two sides differ.
     *
     * Each item is done in turn and the failures are collected rather than
     * thrown, because stopping at the first one leaves the user with half a
     * paste and no idea which half. A move empties the clipboard afterwards; a
     * copy keeps it, so the same thing can be put in several places. The same
     * gesture works either way, which is the point of the two panes: copy on one
     * side, paste on the other, and whether that is a file operation or a
     * transfer is the app's problem rather than the user's.
     */
    fun pasteAcross(id: PaneId, onQueued: (Int) -> Unit) {
        val held = clipboard ?: return
        val target = pane(id)
        val from = held.source
        val to = target.source

        when {
            from is PaneSource.Local && to is PaneSource.Remote ->
                uploadHeld(held, to.site, target.path, onQueued)

            from is PaneSource.Remote && to is PaneSource.Local ->
                downloadHeld(held, from.site, target.path, onQueued)

            else -> Unit
        }
    }

    /**
     * One thing on its way to a server.
     *
     * A file a pane walked to and a document the system picker returned are
     * the same job once they are here, and giving them one shape is what lets
     * both go through the one check -- the app-bar upload used to have a
     * queueing path of its own, and it asked the server nothing.
     */
    data class Outgoing(
        val source: Uri,
        val name: String,
        val size: Long?,
        /** Folders to recreate on the server; empty for a file picked directly. */
        val subPath: List<String>,
    )

    /** An upload waiting on the user to say what to do about files already there. */
    data class PendingUpload(
        val files: List<Outgoing>,
        /** Including the empty ones, which no file would imply. */
        val folders: List<List<String>>,
        val site: SiteEntity,
        val remoteDirectory: String,
        val conflicts: List<DownloadConflict>,
        /** The names the server already has, so the choice is applied to those. */
        val clashing: Set<String>,
        /**
         * Cut rather than copied.
         *
         * Carried this far because the conflict dialog sits between the
         * paste and the queue, and it is the queue that has to know: each
         * upload removes its own file once the server has it.
         */
        val moving: Boolean = false,
        /** The folders on the phone the move may have emptied. */
        val sourceFolders: List<String> = emptyList(),
    )

    /** Set when the server already has files of the same name. */
    var pendingUploadConflicts by mutableStateOf<PendingUpload?>(null)
        private set

    fun dismissUploadConflicts() {
        pendingUploadConflicts = null
    }

    /** Goes ahead with [choice] applied to every clashing file. */
    fun resolveUploadConflicts(choice: ConflictChoice, onQueued: (Int) -> Unit) {
        val pending = pendingUploadConflicts ?: return
        pendingUploadConflicts = null
        fireAndForget("Queuing the uploads") {
            onQueued(
                queueUploads(
                    pending.files,
                    pending.folders,
                    pending.site,
                    pending.remoteDirectory,
                    choice,
                    pending.clashing,
                    pending.moving,
                    pending.sourceFolders,
                ),
            )
        }
    }

    /**
     * Walks the held folders and queues every file under them.
     *
     * The server is asked what it already has before anything is queued. It
     * was not, and an upload with resume left on treats a file already there
     * as a half-sent copy of this one -- so sending over an existing file
     * silently spliced two different files together, with nothing asked and
     * nothing said.
     */
    private fun uploadHeld(
        held: Clipboard,
        site: SiteEntity,
        remoteDirectory: String,
        onQueued: (Int) -> Unit,
    ) {
        val moving = held.mode == ClipboardMode.MOVE
        viewModelScope.launch {
            val picked = held.paths()
            val files = withContext(io) {
                picked.flatMap { LocalWalk.filesUnder(it) }.map {
                    Outgoing(Uri.fromFile(java.io.File(it.path)), it.name, it.size, it.subPath)
                }
            }
            // Folders too, and not only the ones a file implies. A folder
            // holding nothing produces no files, so an upload built out of
            // files alone simply lost it -- nothing queued, nothing said,
            // and nothing on the server afterwards.
            val folders = withContext(io) {
                picked.flatMap { LocalWalk.foldersUnder(it) }.distinct()
            }
            // The folders that were cut, as paths on the phone, so the
            // sweep after the queue drains knows where to look. Only the ones
            // picked: a sweep is not licensed to wander up out of them.
            val sourceFolders = if (moving) {
                withContext(io) { picked.filter { java.io.File(it).isDirectory } }
            } else {
                emptyList()
            }
            sendToServer(files, folders, site, remoteDirectory, moving, sourceFolders, onQueued)
        }
    }

    /**
     * Asks the server what it already has, then queues what the user decided.
     *
     * The one way anything reaches the upload queue. Queued straight past
     * this, an upload with resume left on treats a file already there as a
     * half-sent copy of the one being sent and appends the rest -- so sending
     * over an existing file spliced two different files together, with
     * nothing asked and nothing said.
     */
    private fun sendToServer(
        files: List<Outgoing>,
        folders: List<List<String>>,
        site: SiteEntity,
        remoteDirectory: String,
        /** Cut rather than copied: each upload takes its own file away after. */
        moving: Boolean = false,
        /** The folders on the phone that the move may empty. */
        sourceFolders: List<String> = emptyList(),
        onQueued: (Int) -> Unit,
    ) {
        // Guarded: remoteNames is caught below, but the queueUploads in its
        // onSuccess (journal.put) is not, so a write that throws there is
        // logged rather than crashing the upload.
        fireAndForget("Preparing the upload") {
            runCatching { remoteNames(site, remoteDirectory, files) }
                .onSuccess { existing ->
                    val conflicts = files.filter { it.name in existing }.map { file ->
                        DownloadConflict(
                            displayName = file.name,
                            // The local copy is the one being sent, so it is
                            // the "remote" side of the comparison from the
                            // dialog's point of view -- the one arriving.
                            remoteSize = file.size,
                            remoteModifiedMillis = null,
                            localSize = existing.getValue(file.name),
                            localModifiedMillis = 0,
                        )
                    }
                    if (conflicts.isEmpty()) {
                        onQueued(
                            queueUploads(
                                files,
                                folders,
                                site,
                                remoteDirectory,
                                ConflictChoice.DEFAULT,
                                emptySet(),
                                moving,
                                sourceFolders,
                            ),
                        )
                    } else {
                        pendingUploadConflicts = PendingUpload(
                            files,
                            folders,
                            site,
                            remoteDirectory,
                            conflicts,
                            conflicts.map { it.displayName }.toSet(),
                            moving,
                            sourceFolders,
                        )
                        onQueued(0)
                    }
                }
                .onFailure { error ->
                    update(activePane) {
                        it.copy(error = failureOn(pane(activePane).site, error))
                    }
                    onQueued(0)
                }
        }
    }

    /**
     * Makes the copied folders on the server, shallowest first.
     *
     * Every folder in the selection, not only the empty ones: the ones with
     * files in them cost a single `MKD` that the server answers "already
     * there", which is cheaper than working out which is which and much
     * easier to be sure of.
     *
     * A failure is not fatal to the paste. The usual reason is that the
     * folder is already there, and the files still have their own folders
     * made for them as they go -- so a refusal here loses an empty folder
     * rather than the copy.
     */
    private suspend fun makeRemoteFolders(
        site: SiteEntity,
        remoteDirectory: String,
        folders: List<List<String>>,
    ) {
        if (folders.isEmpty()) return
        runCatching {
            graph.transfers.browse(site) { session ->
                for (folder in folders.sortedBy { it.size }) {
                    val path = folder.fold(remoteDirectory, FilePath::child)
                    runCatching { session.createDirectory(path) }
                }
            }
        }
    }

    /** What the destination folder on the server already holds, by name and size. */
    private suspend fun remoteNames(
        site: SiteEntity,
        remoteDirectory: String,
        files: List<Outgoing>,
    ): Map<String, Long> {
        // Only the folders the upload will actually write into, so a deep
        // folder costs one listing per level rather than one per file.
        val directories = files.map { it.subPath }.distinct()
        return graph.transfers.browse(site) { session ->
            buildMap {
                for (subPath in directories) {
                    val path = subPath.fold(remoteDirectory, FilePath::child)
                    // A folder that is not there yet clashes with nothing.
                    runCatching {
                        session.changeDirectory(path)
                        for (entry in session.list()) {
                            if (!entry.isDirectory) put(entry.name, entry.size)
                        }
                    }
                }
            }
        }
    }

    private suspend fun queueUploads(
        files: List<Outgoing>,
        folders: List<List<String>>,
        site: SiteEntity,
        remoteDirectory: String,
        choice: ConflictChoice,
        clashing: Set<String>,
        moving: Boolean = false,
        sourceFolders: List<String> = emptyList(),
    ): Int {
        // Made here rather than left to the transfers, because a transfer
        // only ever makes the folders above the file it is carrying -- and
        // an empty folder has no file to carry. Made before anything is
        // queued, so a copy of a folder tree arrives as a folder tree even
        // if the files in it are still on their way.
        makeRemoteFolders(site, remoteDirectory, folders)

        var queued = 0
        val taken = clashing.toMutableSet()
        for (file in files) {
            val clashes = file.name in clashing
            var name = file.name
            if (clashes) {
                when (choice) {
                    ConflictChoice.SKIP -> continue
                    ConflictChoice.OVERWRITE -> Unit
                    ConflictChoice.KEEP_BOTH -> {
                        // Numbered the same way a download is, so a file kept
                        // beside another reads the same wherever it lands.
                        // Against `taken`, not just the folder, so two files in
                        // one batch do not both land on "(1)".
                        name = firstFreeName(file.name) { it in taken }
                        taken += name
                    }
                }
            }
            graph.transfers.enqueueUpload(
                site = site,
                // The folders a file sat in, spliced back in, so uploading a
                // folder gives a folder rather than its contents strewn
                // across the one it landed in. Making them on the server is
                // the transfer's job, not the queue's -- see
                // FtpFileOperations.ensureParentsOf. This comment used to
                // say they were recreated, which nothing was doing.
                remotePath = FilePath.child(
                    remoteDirectory,
                    (file.subPath + name).joinToString(FilePath.SEPARATOR.toString()),
                ),
                source = file.source,
                totalBytes = file.size,
                overwrite = clashes && choice == ConflictChoice.OVERWRITE,
                // A move: this upload takes its own file away once the
                // server has it. Not before -- an upload that has only been
                // queued has not moved anything.
                removeSource = moving,
            )
            queued++
        }
        // Not deleted here. A move whose upload has only been queued would
        // remove the original before it had gone anywhere, and a failed
        // transfer would then have lost the file. Each upload takes its own
        // file away when it lands, and the folders left behind are cleared
        // when the queue drains -- noted now, because that may be minutes
        // later and may be after this process has been killed.
        if (moving && queued > 0) noteFoldersToClear(null, sourceFolders)
        clipboard = null
        return queued
    }

    /**
     * Writes down folders a move may empty, for the sweep after the queue.
     *
     * Added to rather than replacing: two moves can be in the queue at once,
     * and the second one must not make the app forget the first one's
     * folders.
     */
    private fun noteFoldersToClear(siteId: String?, paths: List<String>) {
        if (paths.isEmpty()) return
        val preferences = graph.preferences
        preferences.foldersToClearAfterMove = preferences.foldersToClearAfterMove +
            paths.map { org.filezilla.android.data.MovedFolder(siteId, it) }
    }

    /**
     * The listing a clipboard was taken from, as the panes still hold it.
     *
     * A clipboard carries names, not rows, and a name on its own does not say
     * whether it is a folder. The pane it came from still has the rows, so
     * this finds it by what the clipboard remembers about its origin.
     */
    private fun rowsHeldIn(held: Clipboard): List<DirectoryEntry> =
        PaneId.entries.map { pane(it) }
            .firstOrNull {
                it.source == held.source &&
                    FilePath.normalize(it.path) == FilePath.normalize(held.directory)
            }
            ?.entries
            .orEmpty()

    /** Queues the held remote files into an ordinary folder on the phone. */
    private fun downloadHeld(
        held: Clipboard,
        site: SiteEntity,
        localDirectory: String,
        onQueued: (Int) -> Unit,
    ) {
        // The rows of the pane the items were picked up in, not of the active
        // one -- the active pane is the target, which is the phone. Taken
        // from there, no name ever matched and every pick fell back to a bare
        // DirectoryEntry, whose isDirectory is false. So a folder pasted from
        // a server was planned as if it were a file, and the download fetched
        // nothing.
        val rows = rowsHeldIn(held)
        val moving = held.mode == ClipboardMode.MOVE
        viewModelScope.launch {
            val picks = held.names.map { name ->
                rows.firstOrNull { it.name == name } ?: DirectoryEntry(name = name)
            }
            val stop = Stoppable()
            runCatching {
                val plan = if (FolderDownload.needsRemoteWalk(picks)) {
                    serverWork = ServerWork(ServerWork.Kind.SCANNING, stopper = stop::stop)
                    graph.transfers.browse(site) { session ->
                        planDownload(session, held.directory, picks, stop)
                    }
                } else {
                    FolderDownload.plan({ emptyList() }, held.directory, picks)
                }
                serverWork = null
                if (plan.cancelled) {
                    // Nothing queued, and said so: a paste that looked like
                    // it did nothing is the thing being avoided here.
                    workOutcome = WorkOutcome(org.filezilla.android.R.string.work_scan_stopped, 0, 0)
                    return@runCatching 0
                }
                val folder = android.net.Uri.fromFile(java.io.File(localDirectory))
                // Through the one path that looks in the destination first.
                // Queued straight from here, this would have asked nothing
                // about files already in the folder and quietly saved a
                // second numbered copy -- which is the bug the single-file
                // download had, arriving again by a new route.
                // The folders the move may empty: the ones cut, plus every
                // one a fetched file sat in. Both, because a folder that had
                // nothing in it produces no file to point at it, and a
                // folder deep in the tree is not named by the pick above it.
                val emptied = if (moving) {
                    (
                        picks.filter { it.isDirectory }
                            .map { FilePath.child(held.directory, it.name) } +
                            plan.files.mapNotNull { FilePath.parent(it.remotePath) }
                        ).distinct()
                } else {
                    emptyList()
                }
                val conflicts = findConflicts(plan, folder)
                if (conflicts.isEmpty()) {
                    val queued = enqueuePlan(plan, site, folder, ConflictChoice.DEFAULT, moving)
                    if (moving && queued.files.isNotEmpty()) noteFoldersToClear(site.id, emptied)
                    queued.files.size
                } else {
                    pendingConflicts =
                        PendingDownload(plan, site, folder, conflicts, moving, emptied)
                    0
                }
            }.onSuccess { count ->
                if (held.mode == ClipboardMode.MOVE) clipboard = null
                onQueued(count)
            }.onFailure { error ->
                update(activePane) { it.copy(error = failureOn(pane(activePane).site, error)) }
                onQueued(0)
            }
        }
    }

    /** A paste waiting on the user to say what to do about what is there. */
    data class PendingPaste(
        val held: Clipboard,
        val pane: PaneId,
        val target: String,
        val conflicts: List<DownloadConflict>,
        /** True for a move within one server, which is carried out differently. */
        val remote: Boolean = false,
    )

    var pendingPasteConflicts by mutableStateOf<PendingPaste?>(null)
        private set

    fun dismissPasteConflicts() {
        pendingPasteConflicts = null
    }

    fun resolvePasteConflicts(choice: ConflictChoice) {
        val pending = pendingPasteConflicts ?: return
        pendingPasteConflicts = null
        if (pending.remote) {
            runRemoteMove(pending.held, pending.pane, pending.target, choice)
        } else {
            runPaste(pending.held, pending.pane, pending.target, choice)
        }
    }

    /**
     * Moves what is held to another folder on the same server.
     *
     * FTP has no copy and no move, but `RNFR`/`RNTO` renames across
     * directories, which is a move. What this replaces reported a same-server
     * paste as a plain file operation -- "the same place, so a file
     * operation" -- and a file operation is `java.io.File` work on the phone.
     * So cutting on a server and pasting quietly asked the phone to move a
     * file at a path it does not have, and the listing came back unchanged.
     */
    fun moveOnServer(id: PaneId) {
        val held = clipboard ?: return
        if (pasteRefusal(id) != null) return
        val site = pane(id).site ?: return
        val target = pane(id).path
        update(id) { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            runCatching {
                graph.transfers.browse(site) { session ->
                    session.changeDirectory(target)
                    val existing = session.list().map { it.name }.toSet()
                    held.names.filter { it in existing }
                }
            }.onSuccess { clashing ->
                if (clashing.isEmpty()) {
                    runRemoteMove(held, id, target, ConflictChoice.DEFAULT)
                } else {
                    // Sizes are not offered: the two sides of this comparison
                    // are both on the server, and a listing of one folder does
                    // not describe the other. The names are the question.
                    pendingPasteConflicts = PendingPaste(
                        held = held,
                        pane = id,
                        target = target,
                        conflicts = clashing.map {
                            DownloadConflict(it, null, null, -1, 0)
                        },
                        remote = true,
                    )
                    update(id) { it.copy(loading = false) }
                }
            }.onFailure { error ->
                update(id) {
                    it.copy(loading = false, error = failureOn(pane(id).site, error))
                }
            }
        }
    }

    private fun runRemoteMove(
        held: Clipboard,
        id: PaneId,
        target: String,
        choice: ConflictChoice,
    ) {
        val site = pane(id).site ?: return
        update(id) { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            val failure = runCatching {
                graph.transfers.browse(site) { session ->
                    session.changeDirectory(target)
                    val rows = session.list()
                    val taken = rows.map { it.name }.toMutableSet()
                    for (name in held.names) {
                        var asName = name
                        // The item being replaced can contain the one
                        // replacing it -- a folder moved up onto a same-named
                        // parent. Removing the destination would then take the
                        // source down with it, so it is moved aside under a
                        // free name first and only then is the destination
                        // cleared and the set-aside item renamed into place.
                        val fromWithin = name in taken && choice == ConflictChoice.OVERWRITE &&
                            FilePath.isWithin(FilePath.child(held.directory, name), FilePath.child(target, name))
                        if (fromWithin) {
                            val aside = firstFreeName(name) { it in taken }
                            session.rename(
                                FilePath.child(held.directory, name),
                                FilePath.child(target, aside),
                            )
                            deleteRemoteTree(session, target, rows.first { it.name == name })
                            session.rename(
                                FilePath.child(target, aside),
                                FilePath.child(target, name),
                            )
                            taken += name
                            continue
                        }
                        if (name in taken) {
                            when (choice) {
                                ConflictChoice.SKIP -> continue
                                // Removed first, contents and all: RNTO onto
                                // an existing name is refused by some servers
                                // and silently overwrites on others, and
                                // neither is a thing to leave to chance.
                                ConflictChoice.OVERWRITE ->
                                    deleteRemoteTree(session, target, rows.first { it.name == name })

                                ConflictChoice.KEEP_BOTH ->
                                    asName = firstFreeName(name) { it in taken }
                            }
                        }
                        taken += asName
                        session.rename(
                            FilePath.child(held.directory, name),
                            FilePath.child(target, asName),
                        )
                    }
                    // The walk an overwrite does leaves the connection deep in
                    // the tree it removed, and the re-list starts from here.
                    session.changeDirectory(target)
                }
            }.exceptionOrNull()

            clipboard = null
            // The folder the items left has to be redrawn too, or the other
            // pane goes on showing things that are no longer there.
            for (other in PaneId.entries) {
                if (other != id && pane(other).path == held.directory && !pane(other).isLocal) {
                    open(other)
                }
            }
            open(id)
            failure?.let { error ->
                update(id) {
                    it.copy(error = failureOn(pane(id).site, error))
                }
            }
        }
    }

    /**
     * Removes [row] under [directory] on the server, contents and all.
     *
     * RNTO onto an existing name is refused by some servers and silently
     * overwrites on others, so an overwrite clears the way first. Walked with
     * [RemoteDelete] rather than a single command because a folder has to be
     * emptied depth first before it can go.
     */
    private fun deleteRemoteTree(
        session: org.filezilla.android.transfer.RemoteSession,
        directory: String,
        row: org.filezilla.ftp.listing.DirectoryEntry,
    ) {
        val plan = RemoteDelete.plan(
            lister = { path ->
                session.changeDirectory(path)
                session.list()
            },
            directory = directory,
            picks = listOf(row),
        )
        if (plan.truncated) throw TooMuchToDeleteException()
        for (step in plan.steps) {
            if (step.isDirectory) session.removeDirectory(step.path) else session.deleteFile(step.path)
        }
    }

    /**
     * Puts down what is held, asking first about anything already there.
     *
     * It did not ask. The operations refuse to write over something, so a
     * paste onto an existing name failed outright -- and the pane, re-listed
     * and unchanged, looked as though the paste had simply not happened.
     */
    fun paste(id: PaneId) {
        val held = clipboard ?: return
        if (pasteRefusal(id) != null) return
        // One local paste at a time. The progress badge is driven by a single
        // set of process-wide counters (pasteBytes/pasteFiles/pasteName) and
        // one `localPaste`; a second paste starting mid-copy would reset those
        // to zero under the first, corrupt its badge and total, and a single
        // cancel would stop both. The badge sits where the paste button is, so
        // this is not a case the user can easily reach, and ignoring the second
        // press until the first finishes is less surprising than garbling it.
        if (localPaste != null) return
        val target = pane(id).path
        fireAndForget("Preparing the paste") {
            val conflicts = withContext(io) {
                localPasteConflicts(target, held.directory, held.names.toList())
            }
            if (conflicts.isEmpty()) {
                runPaste(held, id, target, ConflictChoice.DEFAULT)
            } else {
                pendingPasteConflicts = PendingPaste(held, id, target, conflicts)
            }
        }
    }

    private fun runPaste(
        held: Clipboard,
        id: PaneId,
        target: String,
        choice: ConflictChoice,
    ) {
        val paths = held.paths()
        // Reset the counters and raise the badge before a byte moves. No top
        // bar: the sweeping line that said "working" and nothing else is what
        // this replaces, and two things saying the same thing at once is one
        // too many.
        pasteBytes.set(0)
        pasteFiles.set(0)
        pasteName = ""
        pasteStopped = false
        localPaste = LocalPasteProgress(filesTotal = paths.size)
        // Put down at once, so the paste bar gives way to the badge rather
        // than sitting over the corner the badge wants. Keeping a copy to
        // paste twice is rarer than wondering why the bar will not leave.
        clipboard = null

        viewModelScope.launch {
          // Hold the process up for the length of the copy. A copy between two
          // folders is the user's bytes moving as much as a download is, but
          // with the screen off and nothing foregrounding the process Android
          // freezes it and the copy stops mid-file -- the reported bug. The
          // service keeps it alive and the CPU awake; it comes down in the
          // finally, whichever way the copy ends.
          LocalWorkService.start(getApplication())
          try {
            // The size is learned alongside the copy, not before it: the copy
            // starts this instant and the ring is an indeterminate sweep until
            // the scan comes back with a total, which for lengths the
            // filesystem already knows is a moment. Starting the copy only
            // after measuring would have the user waiting on a scan to watch a
            // folder they can already see being copied.
            val sizeScan = launch(io) {
                val total = runCatching { paths.sumOf { LocalOperations.sizeOf(it) } }.getOrNull()
                localPaste = localPaste?.copy(bytesTotal = total)
            }
            // A few times a second the counters become state. Often enough to
            // read as motion, seldom enough that the copy is not drawing the
            // badge instead of copying.
            val ticker = launch {
                while (isActive) {
                    localPaste = localPaste?.copy(
                        filesDone = pasteFiles.get(),
                        bytesDone = pasteBytes.get(),
                        currentName = pasteName,
                    )
                    delay(120)
                }
            }

            val failure = withContext(io) {
                runCatching {
                    pasteLocally(
                        held.mode, paths, target, choice,
                        onProgress = { done, name ->
                            pasteFiles.set(done)
                            pasteName = name
                        },
                        onBytes = { pasteBytes.addAndGet(it) },
                        isCancelled = { pasteStopped },
                    )
                }.exceptionOrNull()
            }
            sizeScan.cancel()
            ticker.cancel()

            if (held.mode == ClipboardMode.MOVE) {
                // The folder the items left also has to be redrawn, or the
                // other pane goes on showing things that are no longer there.
                for (other in PaneId.entries) {
                    if (other != id && pane(other).path == held.directory) open(other)
                }
            }
            // Scroll to what was pasted. One name is enough -- the first, so a
            // batch lands the eye on the group rather than on nothing -- and
            // the refresh that follows keeps the flag.
            held.names.firstOrNull()?.let { spotlight(id, it) }
            listLocal(id, pane(id).path)

            when {
                // Stopped on purpose is not a failure: the files that did copy
                // are real, so the pane is left re-listed and the badge simply
                // goes, with no tick and no error.
                failure is LocalOperations.Cancelled -> localPaste = null
                failure != null -> {
                    localPaste = null
                    update(id) { it.copy(error = describeLocalFailure(failure)) }
                }
                // A full ring and a tick for a moment, so "done" is seen rather
                // than the badge just vanishing, and then it gives the corner
                // back to the new-thing button.
                else -> {
                    localPaste = localPaste?.copy(
                        done = true,
                        filesDone = pasteFiles.get(),
                        bytesDone = pasteBytes.get(),
                    )
                    delay(700)
                    localPaste = null
                }
            }
          } finally {
            LocalWorkService.stop(getApplication())
          }
        }
    }

    // ------------------------------------------------------- file operations

    // ------------------------------------ what the screen asks of one pane

    /*
     * These three dispatch on the pane's source, and that is the whole reason
     * they exist. The screen used to call the phone's own versions directly,
     * on whichever pane was in front -- so selecting files on a server and
     * pressing delete ran java.io.File work against the server's path. The
     * phone has no such path, so nothing was deleted, and the pane was then
     * re-listed by the phone's file reader, which reported the server's
     * folder as missing in the phone's words. Three call sites, one wrong
     * assumption each, and nothing in a compile to say so.
     */

    /** Removes [id]'s selection, wherever that pane is pointed. */
    fun deleteSelectionIn(id: PaneId) {
        if (pane(id).isLocal) {
            deleteSelection(id)
            return
        }
        val chosen = pane(id).selection.toSet()
        removeRemotely(id, pane(id).entries.filter { it.name in chosen })
        clearSelectionIn(id)
    }

    /** Renames one row of [id], wherever that pane is pointed. */
    fun renameIn(id: PaneId, entry: DirectoryEntry, newName: String) {
        // The renamed row under its new name is where the eye should land.
        spotlight(id, newName)
        if (pane(id).isLocal) {
            renameLocal(id, entry, newName)
        } else {
            mutate(id) { it.rename(entry.name, newName) }
        }
    }

    /**
     * The row whose permissions are being changed, if any.
     *
     * Only ever a row on a server. The phone's files are reached through
     * the storage framework, which hands out documents rather than a
     * filesystem and has no permission bits to set -- so this is offered
     * where it means something and absent where it does not, rather than
     * offered everywhere and refused.
     */
    var changingMode by mutableStateOf<Pair<PaneId, DirectoryEntry>?>(null)
        private set

    fun changeModeOf(id: PaneId, entry: DirectoryEntry) {
        if (!pane(id).isLocal) changingMode = id to entry
    }

    // -------------------------------------------------- the storage sheet

    /**
     * Which pane's storage sheet is open, or null when none is.
     *
     * Held here, in the view model, rather than inside the pane's own chrome,
     * for two reasons. It outlives an activity the system recreates -- a
     * rotation, a theme switch -- so the sheet is still there afterwards. And
     * it lets the sheet be reopened from elsewhere: a tool opened from the
     * sheet (recents, the queue, the log...) remembers where it came from, so
     * closing that tool returns to the sheet it was launched from rather than
     * to a bare files screen the user never asked to see.
     */
    var storageSheetPane by mutableStateOf<PaneId?>(null)
        private set

    // The pane whose sheet to reopen once the tool it launched is closed, or
    // null when the current screen was not reached through the sheet.
    private var reopenSheetPane: PaneId? = null

    // ------------------------------------------------------- the app lock

    /** Whether the app asks for a fingerprint or the device PIN before it opens. */
    var appLockEnabled by mutableStateOf(graph.preferences.appLockEnabled)
        private set

    fun setAppLock(on: Boolean) {
        graph.preferences.appLockEnabled = on
        appLockEnabled = on
    }

    /** Opens [id]'s storage sheet. */
    fun openStorageSheet(id: PaneId) {
        storageSheetPane = id
    }

    /** Closes the storage sheet, without arming any reopen. */
    fun closeStorageSheet() {
        storageSheetPane = null
    }

    /**
     * A tool screen is being opened from [id]'s storage sheet. The sheet is put
     * away for now, and armed to come back when the tool closes -- which is what
     * makes back from the tool land on the sheet it was launched from.
     */
    fun toolOpenedFromSheet(id: PaneId) {
        reopenSheetPane = id
        storageSheetPane = null
    }

    /**
     * Called when a tool is closed and the app returns to the files screen. If
     * the tool was launched from the storage sheet, the sheet reopens where it
     * left off; otherwise nothing happens, so an ordinary trip to the files
     * screen stays bare.
     */
    fun onReturnedHome() {
        reopenSheetPane?.let {
            storageSheetPane = it
            reopenSheetPane = null
        }
    }

    /**
     * Cancels a pending sheet reopen without opening it.
     *
     * For when a tool moves *forward* into content rather than being closed --
     * connecting to a server picked in the sheet, opening a file from recents.
     * The user chose to go somewhere, so the menu they came through should not
     * spring back over what they chose.
     */
    fun cancelSheetReopen() {
        reopenSheetPane = null
    }

    fun dismissChangeMode() {
        changingMode = null
    }

    /**
     * Sets [entry]'s permissions to [mode], keeping any bit this cannot edit.
     *
     * [extra] is the setuid/setgid/sticky digit the server reported. It is
     * sent back unchanged: `SITE CHMOD 777` on a sticky shared folder
     * clears the bit that keeps people from deleting each other's files,
     * and nobody editing "who may read this" is asking for that.
     */
    fun applyMode(id: PaneId, entry: DirectoryEntry, mode: FileMode, extra: String?) {
        changingMode = null
        mutate(id) { it.changeMode(entry.name, extra.orEmpty() + mode.toString()) }
    }

    /** Makes a folder in [id]'s current directory, wherever that is. */
    fun createFolderIn(id: PaneId, name: String) {
        // The new folder, so the refresh that follows scrolls to it and lights
        // it rather than leaving the user to find where it was dropped in.
        spotlight(id, name)
        if (pane(id).isLocal) {
            createFolder(id, name)
        } else {
            mutate(id) { it.createDirectory(name) }
        }
    }

    /**
     * Makes an empty file, which only the phone's side offers.
     *
     * A server could be sent an empty file, but "new file" on a server is not
     * something this app claims to do, and doing it silently by upload would
     * be a surprise. Refused visibly instead of half-done.
     */
    fun createFileIn(id: PaneId, name: String) {
        if (pane(id).isLocal) {
            spotlight(id, name)
            createFile(id, name)
        }
    }

    fun clearSelectionIn(id: PaneId) {
        update(id) { it.copy(selecting = false, selection = emptySet()) }
    }

    /** Makes a folder in [id]'s current directory. */
    fun createFolder(id: PaneId, name: String) = writeThen(id) {
        LocalOperations.createDirectory(pane(id).path, name)
    }

    /** Makes an empty file, which is what the screenshot's "new file" does. */
    fun createFile(id: PaneId, name: String) = writeThen(id) {
        LocalOperations.createFile(pane(id).path, name)
    }

    fun renameLocal(id: PaneId, entry: DirectoryEntry, newName: String) = writeThen(id) {
        LocalOperations.rename(FilePath.child(pane(id).path, entry.name), newName)
    }

    /**
     * Renames many files on the phone at once, by the changes the bulk-rename
     * dialog worked out. Only the ones whose name really changes are touched.
     *
     * Done in two passes -- everything to a temporary name first, then each to
     * its final one -- so a new name that is also another file's old name in
     * the same batch (numbers shifting, two files swapping names) does not
     * collide with a file not yet renamed. Rename refuses to overwrite, so
     * without the temporary pass such a batch would fail half-done.
     */
    fun bulkRename(id: PaneId, changes: List<org.filezilla.android.files.BulkRename.Change>) {
        val folder = pane(id).path.takeIf { it.isNotEmpty() && pane(id).isLocal } ?: return
        val real = changes.filter { it.from != it.to }
        if (real.isEmpty()) {
            clearSelectionIn(id)
            return
        }
        clearSelectionIn(id)
        writeThen(id) {
            val stamp = System.nanoTime()
            val staged = real.mapIndexed { index, change ->
                val temp = ".olo_rename_${stamp}_$index"
                LocalOperations.rename(FilePath.child(folder, change.from), temp)
                temp to change.to
            }
            for ((temp, to) in staged) {
                LocalOperations.rename(FilePath.child(folder, temp), to)
            }
        }
    }

    /** Removes the pane's selection, folders and all. */
    fun deleteSelection(id: PaneId) {
        val names = pane(id).selection.toList()
        if (names.isEmpty()) return
        update(id) { it.copy(selection = emptySet(), selecting = false) }
        stash(id, names)
    }

    /** What was just deleted from the phone, until its notice has been shown. */
    var localDeletion by mutableStateOf<LocalDeletion?>(null)
        private set

    /** Forgets [shown], unless a newer delete has already taken its place. */
    fun localDeletionShown(shown: LocalDeletion) {
        if (localDeletion === shown) localDeletion = null
    }

    /** How many files an undo could not put back, until that has been said. */
    var undoFailed by mutableStateOf<Int?>(null)
        private set

    fun undoFailedShown() {
        undoFailed = null
    }

    fun undoDeletion(deletion: LocalDeletion) = trash.undo(deletion.trashPaths) { undoFailed = it }

    /**
     * Moves [names] from the phone pane [id] to the trash, and offers them back.
     *
     * Not asked about first, because it can be taken back -- see
     * [LocalDeletion]. What did move is offered even when a later one failed:
     * those files are gone from the folder just the same.
     */
    private fun stash(id: PaneId, names: List<String>) {
        val folder = pane(id).path
        val gone = mutableListOf<Pair<String, String>>()
        writeThen(
            id,
            onDone = {
                if (gone.isNotEmpty()) {
                    localDeletion = LocalDeletion(gone.map { it.first }, gone.map { it.second })
                }
            },
        ) {
            for (name in names) {
                trash.stashLocal(FilePath.child(folder, name))?.let { gone += name to it }
            }
        }
    }

    /**
     * Runs a write and re-lists, whatever it did.
     *
     * Re-listing even on failure, because a write that failed partway still
     * changed something, and a screen showing what was there before the
     * attempt is the one that misleads.
     */
    private fun writeThen(id: PaneId, onDone: () -> Unit = {}, block: () -> Unit) {
        update(id) { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            val failure = withContext(io) { runCatching(block).exceptionOrNull() }
            // Waited for, not launched alongside: the refresh clears the
            // error field, so reporting the failure first meant the refresh
            // erased it a moment later.
            listLocal(id, pane(id).path)
            failure?.let { error -> update(id) { it.copy(error = describeLocalFailure(error)) } }
            onDone()
        }
    }

    // ------------------------------------------------------------ local files

    /** Whether the app may read the device's storage at all. Device-wide, not per pane. */
    var storageGranted by mutableStateOf(false)
        private set

    var storageRoute by mutableStateOf(AccessRoute.ALL_FILES_SETTING)
        private set

    /** The volumes and shortcuts a local pane can jump to. */
    fun storageRoots(): List<StorageRoot> = graph.volumes.roots()

    /** How full a volume is, for the storage list. Null when it cannot be read. */
    fun capacityOf(path: String) = graph.volumes.capacityOf(path)

    /** Points a pane at nothing, so it offers the choice again. */
    fun showEmpty(id: PaneId) {
        graph.preferences.setPaneIsLocal(id.name, false)
        graph.preferences.setPaneSiteId(id.name, null)
        update(id) { BrowseState(source = PaneSource.Empty) }
    }

    /**
     * This pane's path as a row of places; see [breadcrumbs].
     *
     * The trail stops at the volume the folder is on, or at the server's own
     * root. Shortcuts are not floors: Downloads sits inside internal storage,
     * and a trail that began there would offer no way back up to the rest of
     * the phone.
     */
    fun breadcrumbsFor(id: PaneId): List<Crumb> {
        val state = pane(id)
        state.archive?.let { session ->
            // The whole nesting chain, outermost first, so the trail reads
            // folder / outer.7z / ... / inner.zip / ... rather than exposing
            // the cache the inner copies sit in.
            val chain = generateSequence(session) { it.parent }.toList().asReversed()
            // The base is the real folder the outermost archive sits in.
            val out = folderCrumbs(state, chain.first().home).toMutableList()
            chain.forEachIndexed { depth, link ->
                out += Crumb(link.origin ?: link.name, ArchiveNav.crumb(depth, ""))
                var walked = ""
                for (segment in link.at.split('/').filter { it.isNotEmpty() }) {
                    walked = if (walked.isEmpty()) segment else "$walked/$segment"
                    out += Crumb(segment, ArchiveNav.crumb(depth, walked))
                }
            }
            return out
        }
        return folderCrumbs(state)
    }

    private fun folderCrumbs(state: BrowseState, path: String = state.path): List<Crumb> {
        if (state.isLocal) {
            val volume = storageRoots()
                .filter { it.kind != StorageRoot.Kind.SHORTCUT }
                .firstOrNull { FilePath.isWithin(path, it.path) }
            return breadcrumbs(
                path,
                volume?.path ?: FilePath.ROOT,
                volume?.label ?: FilePath.ROOT,
            )
        }
        val name = state.site?.let { it.name.ifBlank { it.host } } ?: FilePath.ROOT
        return breadcrumbs(path, FilePath.ROOT, name)
    }

    /**
     * Re-asks the platform whether the app may read storage, and lists if so.
     *
     * Called again every time the screen comes back, because granting this
     * happens in Settings -- the user leaves the app to do it, and something
     * has to notice that they did. Remembering the answer instead would show
     * them an empty pane after they had just said yes.
     */
    fun refreshStorageAccess() {
        val was = storageGranted
        // A card put in while the app was away shows up here, and nowhere
        // else: this is the one moment storage is looked at again.
        graph.volumes.forget()
        storageGranted = graph.storageAccess.isGranted()
        storageRoute = graph.storageAccess.route
        if (storageGranted) {
            // A volume a pane was on may have been ejected while the app was
            // away. Its path is gone, so the pane is dropped to the storage list
            // now, before it is asked to list and raises "no longer there".
            val live = graph.volumes.volumePaths()
            for (id in PaneId.entries) {
                val p = pane(id)
                if (p.isLocal && p.path.isNotEmpty() && live.none { FilePath.isWithin(p.path, it) }) {
                    showEmpty(id)
                }
            }
        }
        if (storageGranted && !was) {
            // Only the panes actually pointed at the phone, and only once the
            // answer has changed: re-listing a server every time the screen
            // resumes would be a login nobody asked for.
            for (id in PaneId.entries) if (pane(id).isLocal) openLocal(id, rememberedLocal(id))
        }
    }

    private fun openLocal(id: PaneId, path: String) {
        viewModelScope.launch { listLocal(id, path) }
    }

    /**
     * The listing itself, as something a caller can wait for.
     *
     * [openLocal] fires and forgets, which is right for a tap. It is wrong
     * for a write: a write re-lists and then reports what went wrong, and a
     * re-list that has not finished yet clears the error on its way in and
     * again when it lands. So a failed rename set an error, the refresh wiped
     * it, and the pane came back looking exactly as it had -- which is what
     * "it does nothing" looks like from outside.
     */
    private suspend fun listLocal(id: PaneId, path: String) {
        val target = FilePath.normalize(path)
        val cameFrom = pane(id).path
        val asked = askForListing(id)
        update(id) { it.copy(path = target, loading = true, error = null) }
        run {
            val rows = withContext(io) {
                runCatching { graph.localFiles.list(target) }
            }
            // Somewhere else was asked for while this was being read, so
            // these rows are a folder nobody is looking at any more -- and
            // the pane they would land in is not the one they came from.
            if (!stillWanted(id, asked)) return
            rows.onSuccess { entries ->
                graph.preferences.setPanePath(id.name, LOCAL_SOURCE_KEY, target)
                update(id) {
                    it.copy(
                        entries = entries,
                        selection = if (target == it.path) it.prunedSelection(entries) else emptySet(),
                        loading = false,
                        error = null,
                    )
                }
            }.onFailure { failure ->
                if (volumeIsGone(target)) {
                    // The whole volume is gone, not one folder on it -- a card
                    // ejected from the system files app, a reader unplugged. There
                    // is nothing to go back to, so the pane drops to the storage
                    // list rather than showing "no longer there" over stale rows.
                    showEmpty(id)
                } else {
                    // Back to where the pane was. The rows already on screen are
                    // kept -- losing someone's place because one folder would not
                    // open is the worse answer -- but the path has to go back with
                    // them, or the header names a folder the rows did not come
                    // from and the screen is telling two different stories.
                    update(id) {
                        it.copy(path = cameFrom, loading = false, error = describeLocalFailure(failure))
                    }
                }
            }
        }
    }

    /**
     * Whether [target]'s volume is no longer mounted -- so listing it can only
     * raise "no longer there". The volumes are re-read first, so a card ejected
     * while the app was away is seen to be gone; a folder merely deleted from a
     * volume that is still there does not count, and keeps the usual error.
     */
    private suspend fun volumeIsGone(target: String): Boolean =
        withContext(io) {
            graph.volumes.forget()
            graph.volumes.volumePaths().none { FilePath.isWithin(target, it) }
        }

    /** Where to send the user to grant access, or null when asking is the way. */
    fun storageSettingsIntent(): android.content.Intent? = graph.storageAccess.settingsIntent()

    fun storagePermissionsToRequest(): Array<String> = graph.storageAccess.permissionsToRequest()

    // ----------------------------------------------------------------- sites

    /** Encrypts the password on its way to the row; see [SiteDraft]. */
    fun saveSite(draft: SiteDraft) {
        fireAndForget("Saving the server") {
            val dao = graph.database.sites()
            // A site being edited keeps where the user put it. Only a new one
            // needs a place, and its place is the end -- see [SiteDao.nextPosition].
            val before = dao.byId(draft.id)
            val position = before?.position ?: dao.nextPosition()
            dao.upsert(draft.toEntity(graph.passwords).copy(position = position))
            // The kept browsing connection was opened against the old
            // settings. An edited host, port or encoding would otherwise
            // go on being talked to for as long as the connection is
            // considered fresh.
            before?.let { graph.transfers.forget(it) }
        }
    }

    /**
     * Moves a site one place up or down the list.
     *
     * The order comes from what is on screen rather than from the database,
     * because that is what the user was looking at when they pressed the
     * button. Reading it again could answer with a list they have not seen.
     */
    fun moveSite(site: SiteEntity, towards: Move) {
        val order = SiteOrder.moved(sites.value.map { it.id }, site.id, towards) ?: return
        fireAndForget("Reordering the servers") { graph.database.sites().reorder(order) }
    }

    /** Opens a site for editing, decrypting its password for the form only. */
    fun draftOf(site: SiteEntity): SiteDraft = SiteDraft.of(site, graph.passwords)

    /**
     * Tries the draft's settings against the server, without saving it, so the
     * editor can say whether they work before they are committed.
     *
     * It opens a connection and logs in -- which for SMB and WebDAV also proves
     * the share and the HTTP/HTTPS choice -- then lets it go. A transient entity,
     * never written, so testing an edit cannot overwrite the saved site; and the
     * throwaway connection is forgotten afterwards rather than left in the pool
     * under an id nothing will reuse. Failures read through the same
     * [describeFailure] the panes use, so "login rejected" or "share not found"
     * is worded identically here.
     */
    suspend fun testConnection(draft: SiteDraft): SiteTestResult {
        val site = draft.toEntity(graph.passwords)
        return try {
            // A fresh connection outside the pool: a pooled reuse would answer
            // for the saved site's old settings, so editing a share or password
            // and testing it could falsely report success. verifyConnection also
            // closes its own connection, so it never evicts a live browse one.
            graph.transfers.verifyConnection(site) { it.currentDirectory() }
            SiteTestResult.Success
        } catch (e: Exception) {
            val (cert, hostKey) = acceptableFirstMeeting(e)
            SiteTestResult.Failure(
                failure = describeFailure(e, graph.networkGate.currentlyOnline()),
                acceptCertificate = cert,
                acceptHostKey = hostKey,
            )
        }
    }

    // ----------------------------------------------- backup and restore

    /**
     * Writes the saved servers and favourites to [uri] as a backup sealed under
     * [passphrase]. The passphrase is wiped once used, success or not; the
     * callback gets how many of each were written.
     */
    fun exportBackup(
        uri: android.net.Uri,
        passphrase: CharArray,
        onDone: (sites: Int, bookmarks: Int) -> Unit,
        onError: () -> Unit,
    ) {
        viewModelScope.launch {
            val result = withContext(io) {
                runCatching {
                    val sites = graph.database.sites().all()
                    val bookmarks = graph.preferences.bookmarks()
                    val bytes = org.filezilla.android.data.SettingsBackup.export(
                        passphrase, sites, graph.passwords, bookmarks,
                    )
                    getApplication<Application>().contentResolver.openOutputStream(uri)?.use {
                        it.write(bytes)
                    } ?: error("could not write the backup")
                    sites.size to bookmarks.size
                }
            }
            passphrase.fill('\u0000')
            result.onSuccess { (s, b) -> onDone(s, b) }.onFailure { onError() }
        }
    }

    /**
     * Restores servers and favourites from the backup at [uri], opened with
     * [passphrase] and re-sealed under this device's keystore. The passphrase is
     * wiped once used; a wrong one (or a damaged file) reaches [onError] cleanly.
     */
    fun importBackup(
        uri: android.net.Uri,
        passphrase: CharArray,
        onDone: (sites: Int, bookmarks: Int) -> Unit,
        onError: () -> Unit,
    ) {
        viewModelScope.launch {
            val result = withContext(io) {
                runCatching {
                    val bytes = getApplication<Application>().contentResolver.openInputStream(uri)
                        ?.use { it.readBytes() } ?: error("could not read the backup")
                    val dao = graph.database.sites()
                    val restored = org.filezilla.android.data.SettingsBackup.import(
                        bytes, passphrase, graph.passwords, dao.nextPosition(),
                    )
                    for (site in restored.sites) dao.upsert(site)
                    for (mark in restored.bookmarks) graph.preferences.addBookmark(mark)
                    restored.sites.size to restored.bookmarks.size
                }
            }
            passphrase.fill('\u0000')
            result.onSuccess { (s, b) -> onDone(s, b) }.onFailure { onError() }
        }
    }

    fun deleteSite(site: SiteEntity) {
        fireAndForget("Deleting the server") {
            graph.database.sites().delete(site)
            graph.transfers.forget(site)
            if (browse.site?.id == site.id) browse = BrowseState()
        }
    }

    fun newSite(): SiteDraft = SiteDraft.blank()

    // ---------------------------------------------------------------- browse

    /**
     * Opens a server from the site list.
     *
     * Into the right pane, which is the server side of the arrangement the
     * screen is built around: what you have on the left, what you are sending
     * it to on the right.
     */
    fun connect(site: SiteEntity) {
        showSite(PaneId.RIGHT, site)
        activePane = PaneId.RIGHT
    }

    // These are what the toolbar calls, and they now mean the same thing on
    // either kind of pane -- which is the point of there being one pane type
    // rather than two.
    fun goUp() = up(activePane)

    fun refresh() = open(activePane)

    /**
     * Lists [path] on [site] into pane [id].
     *
     * [fresh] asks the server even when the last answer is still being
     * held. Navigation leaves it off -- walking back up a tree is where
     * every cache hit comes from -- and refresh turns it on.
     */
    // ------------------------------------------------ long work on a server

    /**
     * A flag a walk and a loop both read, set from the screen.
     *
     * Not coroutine cancellation: that would interrupt whatever command is
     * in flight and leave the control connection with a reply nobody read,
     * which the next borrower of that connection would read as its own.
     * Asked between steps instead, so the protocol is always at a boundary
     * when the work stops.
     */
    class Stoppable {
        @Volatile
        private var asked = false

        fun stop() {
            asked = true
        }

        fun stopped(): Boolean = asked
    }

    /**
     * Walks a server tree to plan a download, saying how far it has got.
     *
     * The walk is a listing per folder and nothing is queued until it ends,
     * so on a deep tree the app has taken a selection and gone quiet. The
     * transfer list takes over once there is something in it; this covers
     * the part before that.
     */
    private fun planDownload(
        session: org.filezilla.android.transfer.RemoteSession,
        directory: String,
        picks: List<DirectoryEntry>,
        stop: Stoppable,
    ): DownloadPlan = FolderDownload.plan(
        lister = { path ->
            session.changeDirectory(path)
            session.list()
        },
        directory = directory,
        picks = picks,
        cancelled = stop::stopped,
        onFolder = { read ->
            serverWork = ServerWork(
                ServerWork.Kind.SCANNING,
                foldersRead = read,
                stopper = stop::stop,
            )
        },
    )

    /** What to say about work that stopped early. Nothing to say otherwise. */
    data class WorkOutcome(@androidx.annotation.StringRes val message: Int, val done: Int, val total: Int)

    var serverWork by mutableStateOf<ServerWork?>(null)
        private set

    var workOutcome by mutableStateOf<WorkOutcome?>(null)
        private set

    fun stopServerWork() {
        serverWork?.stop()
    }

    fun outcomeShown() {
        workOutcome = null
    }

    // -------------------------------------------------- opening a server file

    /**
     * A server file on its way to being looked at.
     *
     * Tapping a row on a server used to queue a download, which meant a
     * destination folder had to be chosen before anything could be read --
     * so looking at a text file began with deciding where to keep it. The
     * download button beside the row still does that, because that is what
     * it is for; the tap now fetches a copy and opens it.
     */
    data class Viewing(
        val name: String,
        val bytes: Long,
        val total: Long?,
        private val abort: TransferAbort,
    ) {
        fun stop() = abort.stop()
    }

    var viewing by mutableStateOf<Viewing?>(null)
        private set

    /**
     * The fetched copy, waiting for the screen to open it.
     *
     * Handed over rather than opened here: which app opens a file, whether
     * it is an APK that needs permission first, and what the chooser looks
     * like are all the screen's business and all already written for files
     * on the phone. This is the same file by the time it gets there.
     */
    var readyToOpen by mutableStateOf<java.io.File?>(null)
        private set

    /**
     * Where the file waiting in [readyToOpen] came from, when it came from a
     * server -- so a text file fetched to be looked at can be edited and put
     * back where it was. Null for a file unpacked from an archive, which has no
     * one place to save to.
     */
    var readyToOpenOrigin by mutableStateOf<TextOrigin?>(null)
        private set

    /** Said once, before the first server file is ever opened. */
    var warnReadOnly by mutableStateOf(false)
        private set

    var viewingFailure by mutableStateOf<ConnectionFailure?>(null)
        private set

    fun openedReady() {
        readyToOpen = null
        readyToOpenOrigin = null
    }

    fun dismissViewingFailure() {
        viewingFailure = null
    }

    /**
     * How much the viewing cache is holding, recounted when it is looked at.
     *
     * Not kept as state: it changes when files are fetched and when Android
     * decides it wants the space back, and the second of those happens
     * without this app being told.
     */
    fun viewCacheBytes(): Long = graph.viewCache.totalBytes()

    fun emptyViewCache() = graph.viewCache.clear()

    // -------------------------------------------------------- in-app viewers

    /**
     * Where an edited text file must be written back when it lives on a server:
     * the pane it was opened from, that pane's server, and the file's path there.
     */
    data class TextOrigin(val id: PaneId, val site: SiteEntity, val remotePath: String)

    /**
     * A text file shown in the app's own reader. Editable on the phone's own
     * files, and on a server file once [origin] says where to save it back.
     */
    data class TextViewer(
        val file: java.io.File,
        val name: String,
        val editable: Boolean,
        val origin: TextOrigin? = null,
    )

    var textViewer by mutableStateOf<TextViewer?>(null)
        private set

    /**
     * What the media player is showing: a playlist of files on the phone, which
     * one is playing, and the key its place is saved under.
     *
     * The files are on disk -- a phone file, or a server file already fetched to
     * the cache -- because a player reads a file, not a listing. A folder of
     * videos or songs opens as a playlist so one runs on to the next, the way a
     * folder of pictures swipes through.
     */
    data class MediaViewer(
        val items: List<java.io.File>,
        val index: Int,
        /**
         * The real playable URI for each item, when it is not a plain file --
         * a document another app handed in to stream. Null for the ordinary
         * case, where each item is a file on disk and plays from its own path.
         * Same order and length as [items]; [items] still carries the name the
         * title shows and the key the resume position is kept under.
         */
        val sources: List<android.net.Uri>? = null,
    ) {
        /** The URI the player reads [items] at [index] from: the stream, or the file. */
        fun uriOf(index: Int): android.net.Uri =
            sources?.getOrNull(index) ?: android.net.Uri.fromFile(items[index])
    }

    var mediaViewer by mutableStateOf<MediaViewer?>(null)
        private set

    /**
     * Opens [file] in the player with the other media of its kind in the folder.
     *
     * Video with video, sound with sound: a folder holding both a film and its
     * soundtrack should not fold them into one playlist, and the tap says which
     * kind was meant. Ordered for playing by natural name, like the pages of a
     * comic.
     */
    fun openLocalMedia(id: PaneId, file: java.io.File) {
        val folder = pane(id).path
        val candidates = pane(id).entries
            .filter { !it.isDirectory }
            .map { java.io.File(folder, it.name) }
        val viewer = mediaPlaylist(candidates, file)
        // A pane tap that matches nothing opens nothing and is not a recent.
        if (viewer.items.isEmpty()) return
        recordRecent(file)
        mediaViewer = viewer
    }

    /**
     * A playlist of the media of [file]'s kind among [candidates], opened at
     * [file]. Video with video, sound with sound -- a folder holding both a film
     * and its soundtrack does not fold them into one playlist, and the tap says
     * which kind was meant -- ordered for playing by natural name, like the pages
     * of a comic. The two openers differ only in where the candidates come from
     * (a pane's listing, or the disk), so the sift is written here once.
     */
    private fun mediaPlaylist(candidates: List<java.io.File>, file: java.io.File): MediaViewer {
        val wantVideo = looksVideo(file.name)
        val items = candidates
            .filter { looksMedia(it.name) && looksVideo(it.name) == wantVideo }
            .sortedWith(org.filezilla.android.files.NaturalOrder.by { it.name })
        val index = items.indexOfFirst { it.name == file.name }.coerceAtLeast(0)
        return MediaViewer(items, index)
    }

    /**
     * Opens one media file already on disk -- a server file fetched to the
     * cache -- on its own, since its neighbours are still on the server.
     */
    fun openCachedMedia(file: java.io.File) {
        mediaViewer = MediaViewer(listOf(file), 0)
    }

    /**
     * Opens [file] with the other media of its kind sitting beside it on disk, as
     * a playlist -- the way [openLocalMedia] does from a pane, but reading the
     * folder from disk rather than a listing, for a file reopened from recents
     * whose pane may be long gone. Always opens at least the file itself, since a
     * recents reopen must open something.
     */
    fun openMediaFolder(file: java.io.File) {
        val candidates = file.parentFile?.listFiles()?.filter { it.isFile }.orEmpty()
        val viewer = mediaPlaylist(candidates, file)
        recordRecent(file)
        mediaViewer = if (viewer.items.isEmpty()) MediaViewer(listOf(file), 0) else viewer
    }

    fun closeMediaViewer() {
        mediaViewer = null
    }

    /** Where a media file was last left, in milliseconds, or 0 to start over. */
    fun mediaPosition(file: java.io.File): Long = graph.preferences.mediaPosition(file.path)

    /** Remembers where a media file was left, so it reopens there. */
    fun setMediaPosition(file: java.io.File, positionMs: Long) {
        graph.preferences.setMediaPosition(file.path, positionMs)
    }

    /** How large the player draws subtitles, as a fraction of the screen. */
    fun subtitleScale(): Float = graph.preferences.subtitleScale()

    /** What colour the player draws subtitles. */
    fun subtitleColor(): Int = graph.preferences.subtitleColor()

    /** Remembers the subtitle size and colour, applied to every video. */
    fun setSubtitleStyle(scale: Float, color: Int) {
        graph.preferences.setSubtitleStyle(scale, color)
    }

    /** Which subtitle a file was last watched with, or null for none saved. */
    fun subtitleChoice(file: java.io.File): String? = graph.preferences.subtitleChoice(file.path)

    /** Remembers the subtitle a file is watched with, so it reopens the same. */
    fun setSubtitleChoice(file: java.io.File, token: String) {
        graph.preferences.setSubtitleChoice(file.path, token)
    }

    /**
     * The images the viewer can swipe through, which one is on screen, and --
     * for a comic, whose pages are worth remembering -- the key its place is
     * saved under. Null [comicKey] is a one-off view that keeps no place.
     *
     * [book] marks a comic archive rather than a loose folder of pictures, so
     * the reader can offer an end and a next; [nextVolume] is the following
     * volume in the same series, when there is one to go on to.
     */
    data class ImageViewer(
        val images: List<ImageRef>,
        val index: Int,
        val comicKey: String?,
        val book: Boolean = false,
        val nextVolume: NextVolume? = null,
        /**
         * The reading mode to open in when nothing is saved for this book:
         * carried from the volume just read so a series keeps its shape on
         * "continue". Null means fall back to what the first page looks like.
         * [initialWebtoonExplicit] says whether that carried mode was a choice
         * rather than a guess, so a guess is not written down as one.
         */
        val initialWebtoon: Boolean? = null,
        val initialWebtoonExplicit: Boolean = false,
    )

    var imageViewer by mutableStateOf<ImageViewer?>(null)
        private set

    /** Right-to-left paging for manga, remembered across books. */
    var readerRtl by mutableStateOf(graph.preferences.readerRtl)
        private set

    /** Two pages side by side on a wide screen, remembered across books. */
    var readerTwoPage by mutableStateOf(graph.preferences.readerTwoPage)
        private set

    /** A webtoon read in a narrow centred column rather than the full width. */
    var readerWebtoonNarrow by mutableStateOf(graph.preferences.readerWebtoonNarrow)
        private set

    /** That column's width, as a percent of the screen, remembered across books. */
    var readerWebtoonWidthPercent by mutableStateOf(graph.preferences.readerWebtoonWidthPercent)
        private set

    fun applyReaderRtl(value: Boolean) {
        readerRtl = value
        graph.preferences.readerRtl = value
    }

    fun applyReaderTwoPage(value: Boolean) {
        readerTwoPage = value
        graph.preferences.readerTwoPage = value
    }

    fun applyReaderWebtoonNarrow(value: Boolean) {
        readerWebtoonNarrow = value
        graph.preferences.readerWebtoonNarrow = value
    }

    fun applyReaderWebtoonWidthPercent(value: Int) {
        val clamped = value.coerceIn(
            org.filezilla.android.data.AppPreferences.MIN_WEBTOON_WIDTH,
            org.filezilla.android.data.AppPreferences.MAX_WEBTOON_WIDTH,
        )
        readerWebtoonWidthPercent = clamped
        graph.preferences.readerWebtoonWidthPercent = clamped
    }

    // The reading mode of the comic on screen, carried to the next volume so a
    // series keeps its shape without being set again on every book. Read only
    // when opening the next volume, so a fresh, unrelated comic does not inherit.
    private var inheritWebtoon: Boolean? = null
    private var inheritWebtoonExplicit = false

    /** How this book was last read on purpose, or null to judge by its first page. */
    fun comicWebtoon(key: String?): Boolean? = key?.let { graph.preferences.comicWebtoon(it) }

    /**
     * The reader's word on how the book on screen is being read.
     *
     * Kept so the next volume opens the same way, and -- when the mode was
     * chosen rather than guessed -- written down for this book so it, too,
     * reopens the way it was left.
     */
    fun rememberReaderWebtoon(key: String?, webtoon: Boolean, explicit: Boolean) {
        inheritWebtoon = webtoon
        inheritWebtoonExplicit = explicit
        if (explicit && key != null) graph.preferences.setComicWebtoon(key, webtoon)
    }

    fun openTextViewer(file: java.io.File, editable: Boolean, origin: TextOrigin? = null) {
        recordRecent(file)
        textViewer = TextViewer(file, file.name, editable, origin)
    }

    fun closeTextViewer() {
        textViewer = null
    }

    /** A PDF shown in the app's own page-by-page reader. */
    data class PdfViewer(val file: java.io.File, val name: String)

    var pdfViewer by mutableStateOf<PdfViewer?>(null)
        private set

    /**
     * Opens [file] in the PDF reader.
     *
     * The file is on disk either way -- a phone file, or a server file already
     * fetched to the cache -- because the reader hands it to Android's
     * PdfRenderer, which reads a file descriptor, not a stream off a socket.
     */
    fun openPdfViewer(file: java.io.File) {
        recordRecent(file)
        pdfViewer = PdfViewer(file, file.name)
    }

    fun closePdfViewer() {
        pdfViewer = null
    }

    /** The page [file] was last left on, so the reader reopens there. */
    fun pdfStartPage(file: java.io.File): Int = graph.preferences.pdfPage(file.absolutePath) ?: 0

    /** Remembers the page [file] is being read at, for reopening later. */
    fun rememberPdfPage(file: java.io.File, page: Int) {
        graph.preferences.setPdfPage(file.absolutePath, page)
    }

    /** An EPUB shown in the app's own chapter-by-chapter reader. */
    data class EpubViewer(val file: java.io.File, val name: String)

    var epubViewer by mutableStateOf<EpubViewer?>(null)
        private set

    /**
     * Opens [file] in the EPUB reader. The file is on disk either way -- a
     * phone file, or a server file already fetched to the cache -- because
     * the reader reads it as a zip.
     */
    fun openEpubViewer(file: java.io.File) {
        recordRecent(file)
        epubViewer = EpubViewer(file, file.name)
    }

    fun closeEpubViewer() {
        epubViewer = null
    }

    /** The chapter [file] was last left on, so the reader reopens there. */
    fun epubStartChapter(file: java.io.File): Int = graph.preferences.epubChapter(file.absolutePath) ?: 0

    /** Remembers the chapter [file] is being read at, for reopening later. */
    fun rememberEpubChapter(file: java.io.File, chapter: Int) {
        graph.preferences.setEpubChapter(file.absolutePath, chapter)
    }

    /**
     * The files opened in a viewer, most recent first -- what the recents screen
     * shows. Held as state so the screen redraws when a file is opened, removed,
     * or the list is cleared; the stored list is the source of truth.
     */
    var recents by mutableStateOf<List<RecentEntry>>(emptyList())
        private set

    /**
     * A screen the view model has asked to move to, for when an action that
     * finished off the main thread needs the screen to change -- reopening a
     * moved archive from recents, found by a background walk. Null when there is
     * nothing pending; the host clears it once applied.
     */
    var pendingScreen by mutableStateOf<Screen?>(null)

    fun clearPendingScreen() {
        pendingScreen = null
    }

    /**
     * Reconciles the recents list against the disk: heals the path of any file
     * that has moved (found again by its fingerprint) and leaves the ones that
     * cannot be found in place, faded, for the tidy action to clear.
     *
     * Run when the screen opens. The walk happens only when something is
     * actually stale, so the common case -- every file still where it was --
     * costs one stat per row and no walk at all.
     */
    fun reconcileRecents() {
        recents = graph.preferences.recents()
        fireAndForget("Reconciling recents") {
            val resolved = withContext(io) { resolveRecents(removeMissing = false) }
            if (resolved != null) recents = resolved
        }
    }

    /** Heals what can be found and clears the records whose file is gone for good. */
    fun clearMissingRecents() {
        fireAndForget("Clearing missing recents") {
            val resolved = withContext(io) { resolveRecents(removeMissing = true) }
            recents = resolved ?: graph.preferences.recents()
        }
    }

    /**
     * Walks the volumes once to resolve every stale entry: a moved file has its
     * path healed, and one that cannot be found is either kept (faded) or
     * dropped, per [removeMissing]. Returns the new list, or null when nothing
     * was stale so nothing changed.
     */
    private fun resolveRecents(removeMissing: Boolean): List<RecentEntry>? {
        val current = graph.preferences.recents()
        val stale = current.any { recentAvailability(it, java.io.File(it.path)) != RecentAvailability.PRESENT }
        if (!stale) return null
        val roots = graph.volumes.volumePaths().map { java.io.File(it) }
        val out = mutableListOf<RecentEntry>()
        for (entry in current) {
            val file = java.io.File(entry.path)
            if (recentAvailability(entry, file) == RecentAvailability.PRESENT) {
                out.add(entry)
                continue
            }
            val found = if (entry.hasFingerprint) {
                RecentLocator.find(roots, file.name, entry.size, entry.modified)
            } else {
                null
            }
            when {
                found != null -> out.add(entry.copy(path = found.path))
                !removeMissing -> out.add(entry)
            }
        }
        // Healing can land two entries on one path -- a moved file found where
        // another recent already sits -- and the recents list is keyed by path,
        // so a duplicate would crash the screen on its next draw. Keep the first
        // (the more recent, since the list is newest-first) and drop the rest.
        val deduped = out.distinctBy { it.path }
        graph.preferences.setRecents(deduped)
        return deduped
    }

    /**
     * Notes that [file] was opened in a viewer, but only when it is a file on the
     * phone -- a server file fetched to the cache is not on any volume and is
     * left out, which is what "local files only" means for the recents list.
     */
    private fun recordRecent(file: java.io.File) {
        val onVolume = graph.volumes.volumePaths().any { FilePath.isWithin(file.path, it) }
        if (!onVolume) return
        // Size and modified time go in with the path: the fingerprint that finds
        // the file again if it is moved, and tells it from a different file put
        // in its place. See RecentLocator.
        graph.preferences.addRecent(
            RecentEntry(
                path = file.path,
                time = System.currentTimeMillis(),
                size = file.length(),
                modified = file.lastModified(),
            ),
        )
        recents = graph.preferences.recents()
    }

    /** Drops one file from the recents list. */
    fun removeRecent(path: String) {
        graph.preferences.removeRecent(path)
        recents = graph.preferences.recents()
    }

    /** Forgets the whole recents list. */
    fun clearRecents() {
        graph.preferences.clearRecents()
        recents = emptyList()
    }

    /** The volume a recent file sits on, named the way the storage list names it. */
    fun recentSource(path: String): String =
        graph.volumes.roots()
            .filter { it.kind != StorageRoot.Kind.SHORTCUT }
            .firstOrNull { FilePath.isWithin(path, it.path) }
            ?.label
            .orEmpty()

    /**
     * Reopens a recents entry in the viewer its kind calls for. Returns the
     * screen to move to -- the files screen for an archive, which opens in a
     * pane [pane] -- or null to stay put while a viewer opens over the top.
     *
     * When the recorded file is still at its path it opens at once. When it is
     * not -- moved to another folder, or a different file put in its place --
     * the recorded file is looked for by its fingerprint off the main thread
     * and, if found, opened where it now is with its record healed; if it
     * cannot be found the record is dropped. It never opens a different file
     * that happens to sit at the old path.
     */
    fun openRecent(entry: RecentEntry, pane: PaneId): Screen? {
        val file = java.io.File(entry.path)
        if (recentAvailability(entry, file) == RecentAvailability.PRESENT) {
            return openResolved(file, pane)
        }
        fireAndForget("Opening a recent file") {
            val found = withContext(io) {
                if (entry.hasFingerprint) {
                    RecentLocator.find(
                        graph.volumes.volumePaths().map { java.io.File(it) },
                        java.io.File(entry.path).name,
                        entry.size,
                        entry.modified,
                    )
                } else {
                    null
                }
            }
            if (found == null) {
                removeRecent(entry.path)
                return@fireAndForget
            }
            healRecentPath(entry.path, found.path)
            openResolved(found, pane)?.let { pendingScreen = it }
        }
        return null
    }

    /**
     * Opens a file another app handed in through an "Open with" (a VIEW
     * intent), in the viewer its kind calls for.
     *
     * The document is resolved to a real file off the main thread -- a file
     * already is one, a content URI is read in place when it has a path or
     * copied into the cache when it does not -- and then opened the same way a
     * tap in the file list opens a recent, with the screen switched through
     * [pendingScreen] once it is ready.
     */
    fun openExternalDocument(uri: Uri) {
        viewModelScope.launch {
            val name = withContext(io) { graph.storage.displayName(uri) }
            val type = withContext(io) { graph.storage.contentType(uri) }
            // A sound or a film plays straight from the handed-in URI, so a large
            // video off a cloud app starts at once instead of after a full copy.
            // Everything else becomes a file, because those viewers read one.
            if (streamsAsMedia(name, type)) {
                openStreamedMedia(uri, streamName(name, type))
                return@launch
            }
            val file = withContext(io) { graph.storage.resolveForViewing(uri) }
            if (file == null) {
                graph.log.log(
                    org.filezilla.ftp.protocol.LogLevel.ERROR,
                    "could not open the file handed in: $uri",
                )
                return@launch
            }
            openResolved(file, activePane)?.let { pendingScreen = it }
        }
    }

    /**
     * Opens a handed-in media URI in the player, streaming rather than copying.
     *
     * The player keys the title, the resume position and the audio-or-video
     * choice off a file's name, so a stand-in file carries [name] -- its path is
     * never read, only its name -- while [MediaViewer.sources] carries the URI
     * the bytes actually come from.
     */
    private fun openStreamedMedia(uri: Uri, name: String) {
        val placeholder = java.io.File(java.io.File(getApplication<Application>().cacheDir, "stream"), name)
        mediaViewer = MediaViewer(items = listOf(placeholder), index = 0, sources = listOf(uri))
    }

    /**
     * A name for a streamed document that the player can read a kind from.
     *
     * A streaming provider often names its document without an extension, so one
     * is taken from the declared type when the name has no media kind of its own
     * -- audio or video, since that is all this path is reached for.
     */
    private fun streamName(name: String?, mimeType: String?): String {
        val base = name?.takeIf { it.isNotBlank() } ?: "media"
        if (looksMedia(base)) return base
        val extension = mimeType
            ?.let { android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
            ?: if (mimeType?.startsWith("video/") == true) "mp4" else "mp3"
        return "$base.$extension"
    }

    /** Points a recents entry at where its file was found after a move. */
    private fun healRecentPath(oldPath: String, newPath: String) {
        if (oldPath == newPath) return
        // Keyed by path, so if the found path already names another recent the
        // heal would make two entries share one key and crash the screen. Keep
        // the first (the more recent) and drop the duplicate.
        val updated = graph.preferences.recents()
            .map { if (it.path == oldPath) it.copy(path = newPath) else it }
            .distinctBy { it.path }
        graph.preferences.setRecents(updated)
        recents = updated
    }

    /** Opens a file that has been resolved to a real place, in the viewer its kind calls for. */
    private fun openResolved(file: java.io.File, pane: PaneId): Screen? {
        // A PDF and an EPUB are both DOCUMENT by kind, so they are asked about
        // by name before that -- otherwise reopening one from recents would
        // fall to the text viewer and show the binary as gibberish, opening it
        // as something quite different from the reader the tap first used.
        if (looksPdf(file.name)) {
            openPdfViewer(file)
            return null
        }
        if (looksEpub(file.name)) {
            openEpubViewer(file)
            return null
        }
        return when (kindOf(file.name, false)) {
            FileKind.VIDEO, FileKind.AUDIO -> {
                // Reopen with the folder's other media beside it, so a song's
                // previous and next -- and a film's run-on -- work from recents
                // the same as from the files list. openMediaFolder records it.
                openMediaFolder(file)
                null
            }
            FileKind.IMAGE -> {
                openImageViewer(listOf(ImageRef.OnDisk(file)), index = 0, comicKey = null)
                null
            }
            FileKind.COMIC -> {
                openComicFile(file)
                null
            }
            FileKind.ARCHIVE -> {
                // An image-only zip opens the reader over this screen; a real
                // archive opens in a pane, so the files screen is brought up to
                // show it. openArchiveOrComic decides between the two.
                openArchiveOrComic(pane, file, file.parent ?: FilePath.ROOT)
                Screen.FILES
            }
            else -> {
                openTextViewer(file, editable = true)
                null
            }
        }
    }

    /**
     * Opens the viewer on [images], at [index] unless a place was kept for
     * [comicKey] -- then it reopens quietly where it was last left.
     */
    fun openImageViewer(
        images: List<ImageRef>,
        index: Int,
        comicKey: String?,
        book: Boolean = false,
        nextVolume: NextVolume? = null,
        initialWebtoon: Boolean? = null,
        initialWebtoonExplicit: Boolean = false,
    ) {
        if (images.isEmpty()) return
        val start = comicKey?.let { graph.preferences.comicPage(it) } ?: index
        imageViewer = ImageViewer(
            images = images,
            index = start.coerceIn(0, images.size - 1),
            comicKey = comicKey,
            book = book,
            nextVolume = nextVolume,
            initialWebtoon = initialWebtoon,
            initialWebtoonExplicit = initialWebtoonExplicit,
        )
    }

    /**
     * Opens [file] in the image viewer with the other pictures in its folder,
     * so a folder of photos swipes through like the pages of a comic does.
     */
    fun openLocalImage(id: PaneId, file: java.io.File) {
        recordRecent(file)
        val folder = pane(id).path
        // Ordered for reading, not by whatever the browser is sorted by: a
        // folder shown newest-first would otherwise open its pictures in that
        // order, so the pages are put back into natural name order here.
        val images = pane(id).entries
            .filter { !it.isDirectory && ImageFiles.looksImage(it.name) }
            .sortedWith(org.filezilla.android.files.NaturalOrder.by { it.name })
        openImageViewer(
            images = images.map { ImageRef.OnDisk(java.io.File(folder, it.name)) },
            index = images.indexOfFirst { it.name == file.name },
            // No remembered place for a folder of photos: tapping a picture
            // opens that picture, not wherever the folder was last left -- a
            // saved page would override the very image the tap chose.
            comicKey = null,
        )
    }

    /**
     * The next comic in the same series as [file], sitting beside it, or null.
     *
     * Only a real file on the phone has a "beside": a comic unpacked into the
     * viewing cache has none, so it never runs on to a next this way.
     */
    private fun nextComicAfter(file: java.io.File): java.io.File? {
        if (graph.viewCache.holds(file)) return null
        val folder = file.parentFile ?: return null
        val names = folder.list()?.toList() ?: return null
        return ComicSeries.nextVolume(file.name, names)?.let { java.io.File(folder, it) }
    }

    /**
     * The next volume after the comic [session] is reading, wherever it lives.
     *
     * A collection is bundled in one of three shapes, and each is looked for in
     * turn: a folder of the series sitting beside this one inside the same
     * archive, an archive of the series sitting beside this one inside the outer
     * archive, or -- for a comic that is its own file -- another file beside it
     * on the phone. The first that has a next in the series answers.
     */
    private fun nextVolumeAfter(session: ArchiveSession): NextVolume? {
        folderVolumeAfter(session)?.let { return it }
        val parent = session.parent
        val origin = session.origin
        if (parent != null && origin != null) archiveVolumeAfter(parent, origin)?.let { return it }
        if (parent == null) nextComicAfter(session.file)?.let { return NextVolume.LocalFile(it) }
        return null
    }

    /** The sibling folder that continues the one [session] is reading, or null. */
    private fun folderVolumeAfter(session: ArchiveSession): NextVolume? {
        val at = session.at
        if (at.isEmpty()) return null
        val here = at.substringAfterLast('/')
        val parent = ArchiveBrowsing.upFrom(at).orEmpty()
        // Sibling folders that actually hold pages, so an empty or stray folder
        // is not offered as the next book.
        val siblings = ArchiveBrowsing.rowsIn(session.entries, parent)
            .filter { it.isDirectory }
            .map { it.name }
            .filter { name ->
                val folder = if (parent.isEmpty()) name else "$parent/$name"
                session.entries.any { !it.isDirectory && it.parent == folder && ImageFiles.looksImage(it.name) }
            }
        val next = ComicSeries.nextVolume(here, siblings) ?: return null
        return NextVolume.InArchiveFolder(session, if (parent.isEmpty()) next else "$parent/$next")
    }

    /** The sibling sub-archive that continues [origin] inside [outer], or null. */
    private fun archiveVolumeAfter(outer: ArchiveSession, origin: String): NextVolume? {
        val siblings = ArchiveNav.rows(outer)
            .filter { !it.isDirectory && ArchiveNav.browsable(it.name) }
            .map { it.name }
        val next = ComicSeries.nextVolume(origin, siblings) ?: return null
        return NextVolume.InArchiveEntry(outer, next)
    }

    /** Runs on to [next] when a comic ends, whichever shape of volume it is. */
    fun openNextVolume(next: NextVolume) {
        when (next) {
            is NextVolume.LocalFile -> openComicFile(next.file)
            is NextVolume.InArchiveFolder -> openArchiveFolderComic(next.session, next.at)
            is NextVolume.InArchiveEntry -> openNestedArchiveComic(next.outer, next.name)
        }
    }

    /**
     * The image entries of a comic under [at] of [session], in reading order.
     *
     * Everything under [at], not only its direct children -- a comic archive
     * often wraps its pages in a folder of the book's name, or splits them into
     * chapter folders, and a reader that only looked at the top level found no
     * pages and would not open. All the images sort together by their full
     * path, so a wrapper folder or a run of chapters still reads straight
     * through. [at] empty is the whole archive.
     */
    private fun pagesUnder(session: ArchiveSession, at: String): List<ImageRef> {
        val prefix = if (at.isEmpty()) "" else "$at/"
        return session.entries
            .filter {
                !it.isDirectory && ImageFiles.looksImage(it.name) &&
                    (at.isEmpty() || it.path.startsWith(prefix))
            }
            .sortedWith(org.filezilla.android.files.NaturalOrder.by { it.path })
            .map { ImageRef.InArchive(session, it) }
    }

    /**
     * Opens a comic archive straight into the reader, at its first page or
     * wherever it was last left. Used to run on to the next volume when one
     * ends, so it lands in the reader rather than in a list of its pages.
     */
    fun openComicFile(file: java.io.File) {
        recordRecent(file)
        archiveOpening = file.name
        viewModelScope.launch {
            val opened = withContext(io) { runCatching { Archives.open(file).use { it.entries } } }
            archiveOpening = null
            val entries = opened.getOrNull()
            if (entries == null) {
                archiveOutcome = ArchiveOutcome(R.string.archive_not_readable)
                return@launch
            }
            val session = ArchiveSession(file, file.name, file.parent ?: "", entries)
            val pages = pagesUnder(session, "")
            if (pages.isEmpty()) {
                archiveOutcome = ArchiveOutcome(R.string.archive_not_readable)
                return@launch
            }
            val next = withContext(io) { nextVolumeAfter(session) }
            openImageViewer(
                images = pages,
                index = 0,
                comicKey = "arc\u0000${file.path}\u0000",
                book = true,
                nextVolume = next,
                initialWebtoon = inheritWebtoon,
                initialWebtoonExplicit = inheritWebtoonExplicit,
            )
        }
    }

    /**
     * Opens [file] as a comic when it holds nothing but pictures, and as an
     * archive to browse otherwise -- so a zip full of images (a comic in all but
     * its extension) lands straight in the reader, the way a .cbz does, rather
     * than in a list of its pages. The peek reads the archive's index only, on
     * the IO thread; the real open follows on the answer.
     */
    fun openArchiveOrComic(id: PaneId, file: java.io.File, home: String) {
        archiveOpening = file.name
        viewModelScope.launch {
            val entries = withContext(io) {
                runCatching { Archives.open(file).use { it.entries } }.getOrNull()
            }
            archiveOpening = null
            if (entries != null && isComicArchive(entries)) {
                openComicFile(file)
            } else {
                openArchive(id, file, home)
            }
        }
    }

    /**
     * Whether an archive is a comic: it holds pictures and, beside them, nothing
     * but the odd note or system file a comic is packed with -- a readme.txt, an
     * info.nfo, a Thumbs.db. The pictures have to be the bulk of it, so a comic
     * with a note beside it reads while a pack of text with one cover picture
     * does not. Directories do not count -- a comic's pages often sit in a folder
     * inside the zip.
     */
    private fun isComicArchive(entries: List<ArchiveEntry>): Boolean {
        val files = entries.filterNot { it.isDirectory || isArchiveJunk(it.name) }
        val images = files.count { ImageFiles.looksImage(it.name) }
        if (images == 0) return false
        val notes = files.count { isComicNote(it.name) }
        val others = files.size - images - notes
        return others == 0 && images >= notes
    }

    /** A note packed beside a comic's pages -- a readme or a scene-info file. */
    private fun isComicNote(name: String): Boolean =
        when (name.substringAfterLast('.', "").lowercase()) {
            "txt", "nfo" -> true
            else -> false
        }

    private fun isArchiveJunk(name: String): Boolean {
        val leaf = name.substringAfterLast('/').substringAfterLast('\\').lowercase()
        return leaf == "thumbs.db" || leaf == ".ds_store" || leaf == "desktop.ini" ||
            leaf.startsWith("._")
    }

    /** Opens the sub-folder [at] of [session] into the reader, as the next volume. */
    private fun openArchiveFolderComic(session: ArchiveSession, at: String) {
        val pages = pagesUnder(session, at)
        if (pages.isEmpty()) {
            archiveOutcome = ArchiveOutcome(R.string.archive_not_readable)
            return
        }
        val next = nextVolumeAfter(session.copy(at = at))
        openImageViewer(
            images = pages,
            index = 0,
            comicKey = "arc\u0000${session.file.path}\u0000$at",
            book = true,
            nextVolume = next,
            initialWebtoon = inheritWebtoon,
            initialWebtoonExplicit = inheritWebtoonExplicit,
        )
    }

    /**
     * Extracts the sub-archive [name] from [outer] and opens it in the reader.
     *
     * The next volume when a bundle is a folder of archives. A locked one is
     * handed to the ordinary open-and-browse path, which knows how to ask for a
     * password; there is nowhere to put that question mid-read.
     */
    private fun openNestedArchiveComic(outer: ArchiveSession, name: String) {
        val entry = ArchiveNav.entryFor(outer, name) ?: return
        if (entry.encrypted) {
            openArchiveEntry(activePane, outer, name, password = null)
            return
        }
        archiveOpening = name
        viewModelScope.launch {
            val held = withContext(io) {
                runCatching { cachedArchiveEntry(outer, entry, null) }.getOrNull()
            }
            val entries = held?.let {
                withContext(io) { runCatching { Archives.open(it).use { a -> a.entries } }.getOrNull() }
            }
            archiveOpening = null
            if (held == null || entries == null) {
                archiveOutcome = ArchiveOutcome(R.string.archive_open_failed, listOf(name, ""))
                return@launch
            }
            val inner = ArchiveSession(held, name, held.parent ?: "", entries, parent = outer, origin = name)
            val pages = pagesUnder(inner, "")
            if (pages.isEmpty()) {
                archiveOutcome = ArchiveOutcome(R.string.archive_not_readable)
                return@launch
            }
            val next = withContext(io) { nextVolumeAfter(inner) }
            openImageViewer(
                images = pages,
                index = 0,
                comicKey = "arc\u0000${held.path}\u0000",
                book = true,
                nextVolume = next,
                initialWebtoon = inheritWebtoon,
                initialWebtoonExplicit = inheritWebtoonExplicit,
            )
        }
    }

    fun closeImageViewer() {
        imageViewer = null
        photo.close()
    }

    fun setImageIndex(index: Int) {
        imageViewer = imageViewer?.let { viewer ->
            val at = index.coerceIn(0, viewer.images.size - 1)
            // A comic keeps its place as the pages turn, so it reopens here.
            viewer.comicKey?.let { graph.preferences.setComicPage(it, at) }
            viewer.copy(index = at)
        }
    }

    /** Reads a text file off the IO thread, or null when it is too big or unreadable. */
    suspend fun loadText(file: java.io.File): TextFiles.Loaded? = withContext(io) {
        if (file.length() > TextFiles.MAX_BYTES) return@withContext null
        runCatching { TextFiles.decode(file.readBytes()) }.getOrNull()
    }

    /**
     * Writes edited text back where it came from, in the encoding it came in.
     *
     * A phone file is written in place. A server file is written to the fetched
     * copy first and then sent back up over the original, so the copy on the
     * phone and the file on the server say the same thing; [onDone] hears false
     * if either the write or the upload failed, leaving the editor's unsaved
     * mark on so the work is not lost. Afterwards the panes are re-listed, the
     * server one asked afresh, because the size and time on the row have just
     * changed.
     */
    fun saveText(
        file: java.io.File,
        loaded: TextFiles.Loaded,
        text: String,
        origin: TextOrigin?,
        onDone: (Boolean) -> Unit,
    ) {
        viewModelScope.launch {
            val wrote = withContext(io) {
                runCatching { file.writeBytes(TextFiles.encode(text, loaded)) }.isSuccess
            }
            if (!wrote) {
                onDone(false)
                return@launch
            }
            if (origin == null) {
                relistLocalPanes()
                onDone(true)
                return@launch
            }
            val sent = withContext(io) {
                runCatching {
                    graph.transfers.uploadAfterEditing(
                        origin.site,
                        origin.remotePath,
                        file,
                        TransferAbort(),
                    ) { _, _ -> }
                }.isSuccess
            }
            // Re-list the pane it came from, so its row shows the new size and
            // time and the next open fetches the version just saved.
            if (sent && pane(origin.id).site?.id == origin.site.id) open(origin.id)
            onDone(sent)
        }
    }

    /**
     * Decodes an image off the IO thread.
     *
     * A page still inside its archive is read straight into memory and
     * decoded there, rather than unpacked to a cache file and read back --
     * one pass over the bytes instead of a write and two reads, which is what
     * a page turn was waiting on.
     */
    suspend fun loadImage(ref: ImageRef, reqWidth: Int, reqHeight: Int): android.graphics.Bitmap? =
        withContext(io) {
            when (ref) {
                is ImageRef.OnDisk -> ImageFiles.decode(ref.file, reqWidth, reqHeight)
                is ImageRef.InArchive -> {
                    val bytes = imageBytes(ref) ?: return@withContext null
                    ImageFiles.decode(bytes, reqWidth, reqHeight)
                }
            }
        }

    /**
     * A moving image -- an animated GIF or WebP -- ready to play, or null when
     * the file is a still (every other image, and these two when they hold one
     * frame). The caller shows the drawable when it is here and falls back to
     * [loadImage]'s one frame when it is not.
     */
    suspend fun loadAnimatedImage(
        ref: ImageRef,
        reqWidth: Int,
        reqHeight: Int,
    ): android.graphics.drawable.Drawable? =
        withContext(io) {
            when (ref) {
                is ImageRef.OnDisk -> ImageFiles.decodeAnimated(ref.file, reqWidth, reqHeight)
                is ImageRef.InArchive -> {
                    val bytes = imageBytes(ref) ?: return@withContext null
                    ImageFiles.decodeAnimated(bytes, reqWidth, reqHeight)
                }
            }
        }

    /**
     * A few recently read image files, kept whole in memory.
     *
     * A webtoon strip is decoded a band at a time, and every band reads the
     * same source file -- so without this, scrolling one strip would unpack it
     * from its archive dozens of times over. Small and access-ordered: the
     * strip in front and its neighbours stay, the rest fall out, and a handful
     * of image files is little beside the bitmaps they decode to.
     */
    private val imageByteCache = object : LinkedHashMap<String, ByteArray>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>): Boolean =
            size > IMAGE_BYTE_CACHE
    }

    private fun imageCacheKey(ref: ImageRef): String = when (ref) {
        is ImageRef.OnDisk -> "f:${ref.file.path}"
        is ImageRef.InArchive -> "a:${ref.session.file.path}\u0000${ref.entry.path}"
    }

    /** The raw bytes of [ref]'s image, from the small cache or freshly read. */
    private fun imageBytes(ref: ImageRef): ByteArray? {
        val key = imageCacheKey(ref)
        synchronized(imageByteCache) { imageByteCache[key] }?.let { return it }
        val bytes = runCatching {
            when (ref) {
                is ImageRef.OnDisk -> ref.file.readBytes()
                is ImageRef.InArchive -> Archives.open(ref.session.file).use { archive ->
                    archive.open(ref.entry).use { it.readBytes() }
                }
            }
        }.getOrNull() ?: return null
        synchronized(imageByteCache) { imageByteCache[key] = bytes }
        return bytes
    }

    /** [ref]'s real pixel size, read from its header alone, for planning a strip. */
    suspend fun imageSize(ref: ImageRef): android.util.Size? = withContext(io) {
        imageBytes(ref)?.let { ImageFiles.sizeOf(it) }
    }

    /**
     * The sizes of a whole strip's pages, in order, for laying it out.
     *
     * A run of pages inside one archive is measured in a single pass over it:
     * the archive is opened once and each page's header sniffed from its own
     * stream, rather than the archive being reopened and a page extracted whole
     * for every one of them -- which, on a long webtoon, is the difference
     * between a moment and a stall. Pages on disk are measured one by one,
     * which is already cheap. A page that will not read is a null in its place.
     */
    suspend fun imageSizes(refs: List<ImageRef>): List<android.util.Size?> = withContext(io) {
        val session = (refs.firstOrNull() as? ImageRef.InArchive)?.session
        // The common case, and the one worth the single pass: every page is an
        // entry of the one archive. Anything else falls back to one at a time.
        if (session != null && refs.all { it is ImageRef.InArchive && it.session === session }) {
            runCatching {
                Archives.open(session.file).use { archive ->
                    refs.map { ref ->
                        val entry = (ref as ImageRef.InArchive).entry
                        runCatching { archive.open(entry).use { ImageFiles.sizeOf(it) } }.getOrNull()
                    }
                }
            }.getOrElse { refs.map { null } }
        } else {
            refs.map { ref -> imageBytes(ref)?.let { ImageFiles.sizeOf(it) } }
        }
    }

    /** Decodes the rows [top, bottom) of [ref], shrunk by [sample], as one band of a strip. */
    suspend fun loadBand(ref: ImageRef, top: Int, bottom: Int, sample: Int): android.graphics.Bitmap? =
        withContext(io) {
            imageBytes(ref)?.let { ImageFiles.decodeRegion(it, top, bottom, sample) }
        }

    fun acknowledgeReadOnly() {
        graph.preferences.warnedThatViewingIsReadOnly = true
        warnReadOnly = false
    }

    fun cancelViewing() {
        viewing?.stop()
        viewing = null
    }

    /**
     * Fetches [entry] from [id]'s server and hands it to the screen to open.
     *
     * A copy already held is used as it is -- that is the whole point of
     * holding it -- but only when it is a copy of *this* version: the cache
     * is keyed on the size and the modification time as well as the path,
     * so a file edited on the server is fetched again rather than shown as
     * it used to be.
     */
    fun viewOnServer(id: PaneId, entry: DirectoryEntry) {
        if (pane(id).isLocal || entry.isDirectory) return
        val site = pane(id).site ?: return
        val remotePath = FilePath.child(pane(id).path, entry.name)

        val key = ViewCache.Key(
            serverKey = listOf(site.host, site.port.toString(), site.user).joinToString("\u0000"),
            path = remotePath,
            name = entry.name,
            size = entry.size,
            modifiedMillis = entry.time?.epochMillis ?: 0,
        )

        val home = pane(id).path
        val origin = TextOrigin(id, site, remotePath)
        graph.viewCache.readyFile(key)?.let { held ->
            graph.viewCache.touch(held)
            offerToOpen(id, home, held, origin)
            return
        }

        val abort = TransferAbort()
        viewing = Viewing(entry.name, 0, entry.size.takeIf { it >= 0 }, abort)
        // Written under a name of its own and renamed into place once it
        // has all arrived. A stopped fetch then cannot delete what a second
        // attempt is writing, and one killed with the app cannot leave a
        // piece behind for the next tap to open as though it were whole.
        val partial = graph.viewCache.partialFor(key)

        viewModelScope.launch {
            runCatching {
                graph.transfers.fetchForViewing(site, remotePath, partial, abort) { bytes, total ->
                    viewing = viewing?.copy(bytes = bytes, total = total ?: viewing?.total)
                }
            }.onSuccess {
                viewing = null
                val held = graph.viewCache.finish(partial, key)
                if (held == null) {
                    viewingFailure = describeFailure(
                        java.io.IOException("the copy could not be put in place"),
                        graph.networkGate.currentlyOnline(),
                    )
                    return@launch
                }
                graph.viewCache.evictDownTo(keep = held)
                offerToOpen(id, home, held, origin)
            }.onFailure { error ->
                viewing = null
                partial.delete()
                if (!abort.isStopped) viewingFailure = failureOn(site, error)
            }
        }
    }

    private fun offerToOpen(id: PaneId, home: String, file: java.io.File, origin: TextOrigin) {
        // An archive fetched from a server is browsed in the pane it came
        // from, the same as one on the phone; backing out returns to the
        // server folder. Anything else is handed to whatever reads it, with
        // the read-only note first because it is a copy of a server file.
        if (ArchiveNav.browsable(file.name)) {
            openArchive(id, file, home)
            return
        }
        // The read-only notice is for the copies that really are read-only --
        // a picture, a film, a PDF. A text file small enough for the editor is
        // no longer one of them: it saves straight back to the server now, so
        // warning that edits will not reach it would be untrue.
        val editableText = TextFiles.looksTextual(file.name) && file.length() <= TextFiles.MAX_BYTES
        if (!editableText && !graph.preferences.warnedThatViewingIsReadOnly) warnReadOnly = true
        readyToOpen = file
        // Remembered so an edited text file can be sent back to where it was
        // fetched from; the screen uses it only for a text file, and ignores
        // it for the pictures and films that stay read-only copies.
        readyToOpenOrigin = origin
    }

    // ---------------------------------------------------------------- archives

    /**
     * What an unpack or a compress had to say for itself.
     *
     * Separate from [WorkOutcome], which carries two counts: these
     * sentences carry a folder name and a file name, and squeezing a name
     * into an int was not going to work.
     */
    data class ArchiveOutcome(
        @androidx.annotation.StringRes val message: Int,
        val args: List<Any> = emptyList(),
    )

    private val _archiveBusy = mutableStateOf<ArchiveBusy?>(null)

    /**
     * The archive operation under way -- extract, compress, join, or opening a
     * file out of an archive -- with its progress, or null when none runs.
     *
     * Setting it raises the same keep-alive a local paste uses, for the same
     * reason: unpacking or building a large archive is the user's bytes moving
     * on the device, and with the screen off and no foreground service holding
     * the process up Android freezes it and the work stops mid-file. The cover
     * goes up when an operation starts (null to non-null) and comes down when
     * it ends (non-null to null); the progress updates in between, which keep
     * the value non-null, do not toggle it.
     */
    var archiveBusy: ArchiveBusy?
        get() = _archiveBusy.value
        private set(value) {
            val wasActive = _archiveBusy.value != null
            _archiveBusy.value = value
            when {
                value != null && !wasActive -> LocalWorkService.start(getApplication(), value.title)
                value == null && wasActive -> LocalWorkService.stop(getApplication())
            }
        }

    /**
     * The name of an archive being opened, while its index is read.
     *
     * Reading the index is usually instant, but a large archive on slow
     * storage is not, and a tap that shows nothing for two seconds looks
     * like a tap that did nothing. So this is set the moment the tap
     * lands, on the same frame, and a spinner rides on it.
     */
    var archiveOpening by mutableStateOf<String?>(null)
        private set

    var archiveOutcome by mutableStateOf<ArchiveOutcome?>(null)
        private set

    /**
     * Set when something locked has to be opened before it can be unpacked.
     *
     * Asked once, at the front, rather than at the seventh file of thirty:
     * a dialog that appears part way through a progress bar is a dialog
     * nobody is looking at.
     */
    var archivePasswordAsked by mutableStateOf(false)
        private set

    var archivePasswordWrong by mutableStateOf(false)
        private set

    /** What a password, once given, is for: an extract, or opening one file. */
    private sealed interface PendingPassword {
        val id: PaneId
        val session: ArchiveSession
        data class Extract(override val id: PaneId, override val session: ArchiveSession, val picks: Set<String>, val into: java.io.File, val overwrite: Boolean) : PendingPassword
        data class Open(override val id: PaneId, override val session: ArchiveSession, val name: String) : PendingPassword
    }

    private var pendingPassword: PendingPassword? = null

    /**
     * A just-extracted nested archive and the entry name it came from.
     *
     * The extracted copy is named by a digest, so [openArchive] reads the real
     * volume name from here (matched by the exact file) when the copy is opened
     * to browse -- for the breadcrumb, and to find the next volume in a bundle
     * of sub-archives. Set when the copy is handed on, consumed once.
     */
    private var nestedOrigin: Pair<java.io.File, String>? = null

    fun archiveOutcomeShown() {
        archiveOutcome = null
    }

    /** Lists the phone's panes again, because something wrote to it. */
    private fun relistLocalPanes() {
        for (id in PaneId.entries) if (pane(id).isLocal) openLocal(id, pane(id).path)
    }

    /**
     * Opens [file] as an archive inside pane [id], showing it like a folder.
     *
     * The pane keeps its real source and remembers [home] -- the folder to
     * return to when the archive is backed out of -- so an archive is a
     * place the pane walks into, not a window over the top of it. The bytes
     * are on disk whether the archive is on the phone or was fetched from a
     * server to be looked at, so this one path serves both.
     */
    fun openArchive(id: PaneId, file: java.io.File, home: String) {
        // The entry name this file was extracted from, when it is a nested
        // archive: the cache file is named by a digest, so its real volume name
        // is only knowable from what asked for it. Consumed once, here.
        val origin = nestedOrigin?.takeIf { it.first == file }?.second
        nestedOrigin = null
        recordRecent(file)
        archiveOpening = origin ?: file.name
        viewModelScope.launch {
            val opened = withContext(io) {
                runCatching { Archives.open(file).use { it.entries } }
            }
            archiveOpening = null
            opened.onSuccess { entries ->
                // Opened from inside another archive, the pane still holds that
                // outer one -- keep it as this one's parent so backing out
                // returns to it rather than to the cache the copy sits in.
                val parent = pane(id).archive
                val session = ArchiveSession(file, origin ?: file.name, home, entries, parent = parent, origin = origin)
                update(id) {
                    it.copy(
                        archive = session,
                        path = home,
                        entries = ArchiveNav.rows(session),
                        selection = emptySet(),
                        selecting = false,
                        filter = "",
                        filterOpen = false,
                    )
                }
            }.onFailure { failure ->
                // The reason, not a bare "cannot read": a truncated
                // download, an unsupported variant and a file that is not
                // an archive at all are different problems, and the one
                // word that tells them apart is the exception's own.
                archiveOutcome = ArchiveOutcome(
                    R.string.archive_open_failed,
                    listOf(file.name, failure.message ?: failure.javaClass.simpleName),
                )
            }
        }
    }

    /**
     * Where unpacking [file] would put things.
     *
     * Beside it, in a new folder, when the archive is on the phone: that
     * is what every file manager does and it needs no explaining. A file
     * fetched from a server is in the cache of copies kept for opening,
     * and that folder is emptied whenever Android wants the room -- so
     * there is no "beside it" and the answer is the phone's pane, which
     * is where a download from this app goes.
     */
    fun unpackInto(file: java.io.File): java.io.File {
        val beside = file.parentFile
        if (beside != null && !graph.viewCache.holds(file)) return beside
        val shown = PaneId.entries
            .firstOrNull { pane(it).isLocal && pane(it).path.isNotEmpty() }
            ?.let { java.io.File(pane(it).path) }
        return shown ?: beside ?: file
    }

    /** A row tapped inside an archive: into a folder, or open a file. */
    fun archiveTap(id: PaneId, name: String) {
        val session = pane(id).archive ?: return
        val rows = ArchiveNav.rows(session)
        val row = rows.firstOrNull { it.name == name } ?: return
        when {
            row.isDirectory -> {
                val next = ArchiveNav.into(session, name)
                update(id) { it.copy(archive = next, entries = ArchiveNav.rows(next), selection = emptySet(), filter = "") }
            }
            // A picture opens in the viewer, and the other pictures in the same
            // archive folder come with it so it can be swiped through -- which
            // is what reading a cbz is. The images are still inside the archive
            // and unpacked one at a time as they are reached.
            ImageFiles.looksImage(name) -> {
                val images = rows
                    .filter { !it.isDirectory && ImageFiles.looksImage(it.name) }
                    .sortedWith(org.filezilla.android.files.NaturalOrder.by { it.name })
                val refs = images.mapNotNull { r ->
                    ArchiveNav.entryFor(session, r.name)?.let { ImageRef.InArchive(session, it) }
                }
                // The book is the archive and the folder within it; its place is
                // kept under that, so it reopens where it was left, and it runs
                // on to the next volume beside it when it ends. Finding that
                // next volume reads the folder off disk, so it is done off the
                // main thread before the viewer is opened.
                val index = images.indexOfFirst { it.name == name }
                val comicKey = "arc\u0000${session.file.path}\u0000${session.at}"
                viewModelScope.launch {
                    val next = withContext(io) { nextVolumeAfter(session) }
                    openImageViewer(
                        images = refs,
                        index = index,
                        comicKey = comicKey,
                        book = true,
                        nextVolume = next,
                    )
                }
            }
            else -> openArchiveEntry(id, session, name, password = null)
        }
    }

    /**
     * Back a step inside an archive: a shallower folder, or out of it.
     *
     * Backing out of the root lists [ArchiveSession.home] again, so the
     * one gesture walks up through the archive and then out into the folder
     * it was opened from -- exactly what the back button does in a folder.
     */
    fun archiveUp(id: PaneId): Boolean {
        val session = pane(id).archive ?: return false
        val up = ArchiveNav.up(session)
        if (up != null) {
            update(id) { it.copy(archive = up, entries = ArchiveNav.rows(up), selection = emptySet(), filter = "") }
            return true
        }
        // At the archive's root: step out into the archive that contains this
        // one, or -- when there is none -- out to the folder it sits in.
        val parent = session.parent
        if (parent != null) {
            update(id) {
                it.copy(archive = parent, path = parent.home, entries = ArchiveNav.rows(parent), selection = emptySet(), filter = "")
            }
        } else {
            update(id) { it.copy(archive = null, entries = emptyList(), selection = emptySet(), selecting = false, filter = "") }
            openPath(id, session.home)
        }
        return true
    }

    /** A breadcrumb tap while inside an archive: another archive folder, or out. */
    fun crumbTap(id: PaneId, path: String) {
        val session = pane(id).archive
        if (session != null) {
            val leg = ArchiveNav.leg(path)
            if (leg != null) {
                // A folder in this archive or one that contains it: walk the
                // nesting chain to the depth the crumb names.
                val (depth, at) = leg
                val chain = generateSequence(session) { it.parent }.toList().asReversed()
                val next = chain.getOrNull(depth)?.copy(at = at) ?: return
                update(id) {
                    it.copy(archive = next, path = next.home, entries = ArchiveNav.rows(next), selection = emptySet(), filter = "")
                }
                return
            }
            // A real-path crumb: leave every archive and show that folder.
            update(id) { it.copy(archive = null, entries = emptyList(), selection = emptySet(), selecting = false, filter = "") }
        }
        openPath(id, path)
    }

    /** True while [id] is showing the inside of an archive. */
    fun inArchive(id: PaneId): Boolean = pane(id).archive != null

    fun dismissArchivePassword() {
        archivePasswordAsked = false
        archivePasswordWrong = false
        pendingPassword = null
    }

    /** The answer to the password prompt, dispatched to whatever asked for it. */
    fun submitArchivePassword(password: CharArray) {
        val pending = pendingPassword ?: return
        archivePasswordAsked = false
        when (pending) {
            is PendingPassword.Extract -> runExtract(pending.id, pending.session, pending.picks, pending.into, pending.overwrite, password)
            is PendingPassword.Open -> openArchiveEntry(pending.id, pending.session, pending.name, password)
        }
    }

    /**
     * Opens one file from inside an archive with whatever reads it.
     *
     * The bytes are unpacked to a private cache file and handed to the same
     * door a tapped phone file goes through, so the remembered app, the
     * chooser and the nested-archive case are the ones already written. A
     * locked entry asks for the password first.
     */
    private fun openArchiveEntry(id: PaneId, session: ArchiveSession, name: String, password: CharArray?) {
        val entry = ArchiveNav.entryFor(session, name) ?: return
        if (entry.unreadable != null) {
            archiveOutcome = ArchiveOutcome(R.string.archive_open_failed, listOf(name, ""))
            return
        }
        if (entry.encrypted && password == null) {
            pendingPassword = PendingPassword.Open(id, session, name)
            archivePasswordAsked = true
            return
        }
        // The copy goes in the viewing cache, not somewhere of its own. That
        // folder is the one this app declares to the FileProvider, so the URI
        // handed to "open with" can be built at all -- a copy written
        // anywhere else has no shareable URI, and the chooser comes up empty
        // with "no app can open this". It is also capped and evicted, so
        // opening files out of archives cannot quietly fill the phone.
        graph.viewCache.readyFile(archiveEntryKey(session, entry))?.let { held ->
            graph.viewCache.touch(held)
            if (ArchiveNav.browsable(name)) nestedOrigin = held to name
            readyToOpen = held
            return
        }
        archiveBusy = ArchiveBusy(
            getApplication<android.app.Application>().getString(R.string.archive_extracting),
            name, 0L, 0L, {},
        )
        viewModelScope.launch {
            val opened = withContext(io) {
                runCatching { cachedArchiveEntry(session, entry, password) }
            }
            archiveBusy = null
            opened.onSuccess { held ->
                if (ArchiveNav.browsable(name)) nestedOrigin = held to name
                readyToOpen = held
            }
                .onFailure { failure ->
                    if (failure is WrongPassword) {
                        pendingPassword = PendingPassword.Open(id, session, name)
                        archivePasswordAsked = true
                        archivePasswordWrong = true
                    } else {
                        archiveOutcome = ArchiveOutcome(R.string.archive_open_failed, listOf(name, failure.message ?: ""))
                    }
                }
        }
    }

    private fun archiveEntryKey(session: ArchiveSession, entry: ArchiveEntry) = ViewCache.Key(
        serverKey = "archive\u0000" + session.file.path,
        path = entry.path,
        name = entry.name,
        size = entry.size,
        modifiedMillis = entry.modifiedMillis ?: 0,
    )

    /**
     * The cache file holding one archive entry, unpacking it there if it is
     * not already held. Blocking, for an IO context; throws [WrongPassword] or
     * an IOException. The copy lives in the viewing cache -- capped, evicted,
     * and declared to the FileProvider -- so unpacking files out of archives
     * neither fills the phone nor lands somewhere with no shareable URI.
     */
    private fun cachedArchiveEntry(session: ArchiveSession, entry: ArchiveEntry, password: CharArray?): java.io.File {
        val key = archiveEntryKey(session, entry)
        graph.viewCache.readyFile(key)?.let { held ->
            graph.viewCache.touch(held)
            return held
        }
        val partial = graph.viewCache.partialFor(key)
        try {
            Archives.open(session.file).use { archive ->
                // The native readers unpack straight into the cache slot; the
                // rest hand back a stream to copy in. A 7z or rar entry is
                // otherwise written to a temp file and read all the way back
                // out to write here again -- twice the disk for a 100 MB comic.
                if (!archive.extractTo(entry, partial, password)) {
                    archive.open(entry, password).use { source ->
                        partial.outputStream().use { sink -> source.copyTo(sink) }
                    }
                }
            }
        } catch (failure: Throwable) {
            partial.delete()
            throw failure
        }
        val held = graph.viewCache.finish(partial, key)
            ?: throw java.io.IOException("the copy could not be put in place")
        graph.viewCache.evictDownTo(keep = held)
        return held
    }

    /**
     * Unpacks the selected rows of the archive open in [id].
     *
     * The selection is names in the current folder; a chosen folder brings
     * what is under it, the same as everywhere else. With nothing chosen
     * this unpacks the whole archive, which is what the button says then.
     */
    fun extractSelected(id: PaneId) {
        val session = pane(id).archive ?: return
        val names = pane(id).selection
        val picks = if (names.isEmpty()) emptySet() else names.mapTo(mutableSetOf()) { name ->
            val base = if (session.at.isEmpty()) name else session.at + "/" + name
            val isFolder = session.entries.none { it.path == base && !it.isDirectory }
            if (isFolder) "$base/" else base
        }.let { ArchiveBrowsing.expand(session.entries, it) }
        extractModeAsk = PendingExtract.Opened(id, session, picks)
    }

    /** Whether an unpack makes a folder of the archive's name, or lands as-is. */
    enum class ExtractMode { NEW_FOLDER, HERE }

    /** An unpack waiting on the "new folder, or here" answer. */
    sealed interface PendingExtract {
        val archiveName: String

        data class Opened(
            val id: PaneId,
            val session: ArchiveSession,
            val picks: Set<String>,
        ) : PendingExtract {
            override val archiveName: String get() = session.name
        }

        data class Rows(val id: PaneId, val names: List<String>) : PendingExtract {
            override val archiveName: String get() = names.firstOrNull().orEmpty()
        }
    }

    var extractModeAsk by mutableStateOf<PendingExtract?>(null)
        private set

    fun dismissExtractMode() {
        extractModeAsk = null
    }

    /**
     * The answer to "unpack into a new folder, or straight into this one".
     * New-folder keeps today's behaviour (a folder named for the archive, with
     * the folder-exists question); here drops the files beside the archive,
     * replacing any of the same name.
     */
    fun chooseExtractMode(mode: ExtractMode) {
        val pending = extractModeAsk ?: return
        extractModeAsk = null
        when (pending) {
            is PendingExtract.Opened -> when (mode) {
                ExtractMode.NEW_FOLDER -> askDestination(pending.id, pending.session, pending.picks)
                ExtractMode.HERE -> beginExtract(
                    pending.id,
                    pending.session,
                    pending.picks,
                    into = unpackInto(pending.session.file),
                    overwrite = true,
                )
            }
            is PendingExtract.Rows -> extractRows(pending.id, pending.names, mode)
        }
    }

    /** An unpack whose destination folder already exists, awaiting an answer. */
    data class ArchiveConflict(
        val id: PaneId,
        val session: ArchiveSession,
        val picks: Set<String>,
        val folderName: String,
    )

    var archiveConflict by mutableStateOf<ArchiveConflict?>(null)
        private set

    /**
     * Decides where an unpack lands, asking once when a folder of that name
     * is already there.
     *
     * The whole archive gets one answer -- overwrite what is there, keep it,
     * or a new numbered folder -- and it is applied to every file, rather
     * than a question per file.
     */
    private fun askDestination(id: PaneId, session: ArchiveSession, picks: Set<String>) {
        val base = java.io.File(unpackInto(session.file), Archives.folderNameFor(session.name))
        if (base.exists()) {
            archiveConflict = ArchiveConflict(id, session, picks, base.name)
        } else {
            beginExtract(id, session, picks, base, overwrite = true)
        }
    }

    fun dismissArchiveConflict() {
        archiveConflict = null
    }

    /** The answer to "a folder of this name is already here". */
    fun resolveArchiveConflict(choice: ConflictChoice) {
        val conflict = archiveConflict ?: return
        archiveConflict = null
        val root = unpackInto(conflict.session.file)
        val base = java.io.File(root, Archives.folderNameFor(conflict.session.name))
        val into: java.io.File
        val overwrite: Boolean
        when (choice) {
            // Keep both: a new numbered folder, so nothing already there is
            // touched -- the safe default and today's behaviour.
            ConflictChoice.KEEP_BOTH -> {
                into = java.io.File(root, freeNameIn(root.path, Archives.folderNameFor(conflict.session.name)))
                overwrite = true
            }
            // Overwrite: into the existing folder, replacing same-name files.
            ConflictChoice.OVERWRITE -> { into = base; overwrite = true }
            // Skip: into the existing folder, keeping files already there --
            // resuming an unpack that was stopped part way.
            ConflictChoice.SKIP -> { into = base; overwrite = false }
        }
        beginExtract(conflict.id, conflict.session, conflict.picks, into, overwrite)
    }

    private fun beginExtract(id: PaneId, session: ArchiveSession, picks: Set<String>, into: java.io.File, overwrite: Boolean) {
        val locked = session.entries.any {
            !it.isDirectory && it.encrypted &&
                it.unreadable != ArchiveEntry.Unreadable.ENCRYPTED_METHOD &&
                (picks.isEmpty() || it.path in picks)
        }
        if (locked) {
            pendingPassword = PendingPassword.Extract(id, session, picks, into, overwrite)
            archivePasswordAsked = true
            return
        }
        runExtract(id, session, picks, into, overwrite, null)
    }

    /**
     * Unpacks a selected, unopened archive row -- the bottom bar's counterpart
     * to compress -- into a new folder beside it.
     */
    fun extractArchives(id: PaneId, names: List<String>) {
        if (names.isEmpty()) return
        extractModeAsk = PendingExtract.Rows(id, names)
    }

    private fun extractRows(id: PaneId, names: List<String>, mode: ExtractMode) {
        val folder = pane(id).path.takeIf { it.isNotEmpty() && pane(id).isLocal } ?: return
        val files = names.map { java.io.File(folder, it) }.filter { ArchiveNav.browsable(it.name) }
        if (files.isEmpty()) return
        clearSelectionIn(id)
        // One archive, unpacked into a new folder, gets the same destination
        // question as one opened and unpacked; several keep numbering, so a
        // batch is not a wall of prompts. Unpacking here needs no such question,
        // so it goes straight through the batch path either way.
        if (files.size == 1 && mode == ExtractMode.NEW_FOLDER) {
            val file = files.first()
            archiveOpening = file.name
            viewModelScope.launch {
                val entries = withContext(io) {
                    runCatching { Archives.open(file).use { it.entries } }
                }.getOrNull()
                archiveOpening = null
                if (entries == null) {
                    archiveOutcome = ArchiveOutcome(R.string.archive_not_readable)
                } else {
                    askDestination(id, ArchiveSession(file, file.name, file.parent ?: "", entries), emptySet())
                }
            }
        } else {
            extractNext(id, files, 0, mode)
        }
    }

    /**
     * One archive at a time, so several selected archives each get their own
     * folder and each reports its own result -- then on to the next. A batch
     * keeps numbering rather than a folder dialog per archive, which would be
     * a wall of prompts.
     */
    private fun extractNext(id: PaneId, files: List<java.io.File>, index: Int, mode: ExtractMode) {
        if (index >= files.size) {
            relistLocalPanes()
            return
        }
        val file = files[index]
        archiveOpening = file.name
        viewModelScope.launch {
            val opened = withContext(io) { runCatching { Archives.open(file).use { it.entries } } }
            archiveOpening = null
            val session = opened.getOrNull()?.let { ArchiveSession(file, file.name, file.parent ?: "", it) }
            // A new folder for each, numbered so several never collide; or the
            // archive's own folder, files landing beside it and replacing any of
            // the same name.
            val into = when (mode) {
                ExtractMode.NEW_FOLDER ->
                    java.io.File(unpackInto(file), freeNameIn(file.parent ?: "", Archives.folderNameFor(file.name)))
                ExtractMode.HERE -> unpackInto(file)
            }
            when {
                session == null -> {
                    archiveOutcome = ArchiveOutcome(R.string.archive_not_readable)
                    extractNext(id, files, index + 1, mode)
                }
                // A locked one asks for its password; extracting it and going
                // on is left to the answer, so the prompt is not racing the
                // next archive's own progress.
                session.entries.any { it.encrypted } -> {
                    pendingPassword = PendingPassword.Extract(id, session, emptySet(), into, overwrite = true)
                    archivePasswordAsked = true
                }
                else -> runExtract(id, session, emptySet(), into, overwrite = true, null) {
                    extractNext(id, files, index + 1, mode)
                }
            }
        }
    }

    /** How a native reader's extraction ended, the same for rar and 7z. */
    private enum class NativeOutcome { OK, CANCELLED, WRONG_PASSWORD, FAILED }

    private fun RarNative.Result.toOutcome() = when (this) {
        RarNative.Result.OK -> NativeOutcome.OK
        RarNative.Result.CANCELLED -> NativeOutcome.CANCELLED
        RarNative.Result.WRONG_PASSWORD -> NativeOutcome.WRONG_PASSWORD
        RarNative.Result.FAILED -> NativeOutcome.FAILED
    }

    private fun SevenZipNative.Result.toOutcome() = when (this) {
        SevenZipNative.Result.OK -> NativeOutcome.OK
        SevenZipNative.Result.CANCELLED -> NativeOutcome.CANCELLED
        SevenZipNative.Result.WRONG_PASSWORD -> NativeOutcome.WRONG_PASSWORD
        SevenZipNative.Result.FAILED -> NativeOutcome.FAILED
    }

    /**
     * The shared body of the native extractors (rar, 7z).
     *
     * Both unpack in one call rather than entry by entry -- a solid archive
     * would otherwise decode everything before a file once per file -- and
     * both report progress, stop and re-ask for a password the same way. Only
     * the call into the reader differs, which [extract] supplies: it is given
     * where to write, the expanded picks (null for everything), the byte
     * total, whether to keep existing files, a progress report and a stop
     * check, and returns how it ended.
     */
    private fun runNativeExtract(
        id: PaneId,
        session: ArchiveSession,
        picks: Set<String>,
        into: java.io.File,
        overwrite: Boolean,
        onDone: () -> Unit,
        extract: (
            into: java.io.File,
            picks: Set<String>?,
            total: Long,
            skipExisting: Boolean,
            onProgress: (Long, Long, String) -> Unit,
            stopRequested: () -> Boolean,
        ) -> NativeOutcome,
    ) {
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val extracting = getApplication<android.app.Application>().getString(R.string.archive_extracting)
        archiveBusy = ArchiveBusy(extracting, "", 0L, 0L, { stop.set(true) }, bytes = true)

        val covered = if (picks.isEmpty()) null else ArchiveBrowsing.expand(session.entries, picks)
        val total = session.entries
            .filter { !it.isDirectory && (covered == null || it.path in covered) }
            .sumOf { it.size.coerceAtLeast(0) }

        viewModelScope.launch {
            val outcome = withContext(io) {
                runCatching {
                    into.mkdirs()
                    extract(
                        into, covered, total, !overwrite,
                        { done, totalBytes, name -> archiveBusy = archiveBusy?.copy(done = done, total = totalBytes, path = name) },
                        { stop.get() },
                    ) to into
                }
            }
            archiveBusy = null

            outcome.onSuccess { (result, into) ->
                when (result) {
                    NativeOutcome.WRONG_PASSWORD -> {
                        runCatching { into.deleteRecursively() }
                        pendingPassword = PendingPassword.Extract(id, session, picks, into, overwrite)
                        archivePasswordAsked = true
                        archivePasswordWrong = true
                        return@onSuccess
                    }
                    NativeOutcome.CANCELLED -> {
                        archivePasswordWrong = false
                        val written = into.walkTopDown().count { it.isFile }
                        archiveOutcome = ArchiveOutcome(R.string.archive_extract_stopped, listOf(written))
                    }
                    else -> {
                        archivePasswordWrong = false
                        val written = into.walkTopDown().count { it.isFile }
                        archiveOutcome = when {
                            written == 0 -> ArchiveOutcome(R.string.archive_extract_none)
                            result == NativeOutcome.FAILED ->
                                ArchiveOutcome(R.string.archive_extracted_some, listOf(written, 0))
                            else -> ArchiveOutcome(R.string.archive_extracted, listOf(written, into.name))
                        }
                    }
                }
                relistLocalPanes()
                onDone()
            }.onFailure {
                archiveOutcome = ArchiveOutcome(R.string.archive_not_readable)
            }
        }
    }

    private fun runExtract(
        id: PaneId,
        session: ArchiveSession,
        picks: Set<String>,
        into: java.io.File,
        overwrite: Boolean,
        password: CharArray?,
        onDone: () -> Unit = {},
    ) {
        // RAR and 7z are unpacked by their native readers in one call rather
        // than entry by entry: a solid archive would otherwise decode
        // everything before a file once per file. The shared body handles the
        // bar, the stop button and the password re-ask; only the reader call
        // differs. A no-op entry() -- the listing is not wanted here.
        when (Archives.kindOf(session.file)) {
            Archives.Kind.RAR -> {
                runNativeExtract(id, session, picks, into, overwrite, onDone) { dest, expanded, total, skip, onProgress, stopRequested ->
                    RarNative.extract(session.file, dest, expanded, password, total, skip,
                        object : RarNative.Sink {
                            override fun entry(name: String, size: Long, isDirectory: Boolean, modifiedMillis: Long, encrypted: Boolean) = Unit
                            override fun progress(doneBytes: Long, totalBytes: Long, name: String) = onProgress(doneBytes, totalBytes, name)
                            override fun cancelled() = stopRequested()
                        }).toOutcome()
                }
                return
            }
            Archives.Kind.SEVENZ -> {
                runNativeExtract(id, session, picks, into, overwrite, onDone) { dest, expanded, total, skip, onProgress, stopRequested ->
                    SevenZipNative.extract(session.file, dest, expanded, password, total, skip,
                        object : SevenZipNative.Sink {
                            override fun entry(name: String, size: Long, isDirectory: Boolean, modifiedMillis: Long, encrypted: Boolean, unsupported: Boolean) = Unit
                            override fun progress(doneBytes: Long, totalBytes: Long, name: String) = onProgress(doneBytes, totalBytes, name)
                            override fun cancelled() = stopRequested()
                        }).toOutcome()
                }
                return
            }
            else -> Unit
        }
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val extracting = getApplication<android.app.Application>().getString(R.string.archive_extracting)
        archiveBusy = ArchiveBusy(extracting, "", 0L, 0L, { stop.set(true) }, bytes = true)

        viewModelScope.launch {
            val outcome = withContext(io) {
                runCatching {
                    into.mkdirs()
                    Archives.open(session.file).use { opened ->
                        ArchiveExtract.run(
                            archive = opened,
                            into = into,
                            picks = picks,
                            password = password,
                            overwrite = overwrite,
                            cancelled = { stop.get() },
                        ) { done, total, path ->
                            archiveBusy = archiveBusy?.copy(done = done, total = total, path = path)
                        }
                    } to into
                }
            }
            archiveBusy = null

            outcome.onSuccess { (result, into) ->
                val allLocked = result.written.isEmpty() &&
                    result.skipped.isNotEmpty() &&
                    result.skipped.all { it.reason == ExtractResult.Reason.PASSWORD }
                if (allLocked) {
                    runCatching { into.delete() }
                    pendingPassword = PendingPassword.Extract(id, session, picks, into, overwrite)
                    archivePasswordAsked = true
                    archivePasswordWrong = true
                    return@onSuccess
                }
                archivePasswordWrong = false
                archiveOutcome = when {
                    result.cancelled -> ArchiveOutcome(R.string.archive_extract_stopped, listOf(result.written.size))
                    result.written.isEmpty() -> ArchiveOutcome(R.string.archive_extract_none)
                    result.skipped.isEmpty() -> ArchiveOutcome(R.string.archive_extracted, listOf(result.written.size, into.name))
                    else -> ArchiveOutcome(R.string.archive_extracted_some, listOf(result.written.size, result.skipped.size))
                }
                if (result.written.isNotEmpty()) relistLocalPanes()
                onDone()
            }.onFailure {
                archiveOutcome = ArchiveOutcome(R.string.archive_not_readable)
            }
        }
    }

    /**
     * A compress waiting on the choice of how it is made.
     *
     * [bundled] is whether the bundling and structure questions apply at all:
     * a lone file is only ever itself at the archive's root, so those two are
     * moot and only the split size is worth asking. It is false for that case.
     */
    data class CompressRequest(val id: PaneId, val picks: List<String>, val bundled: Boolean)

    var compressRequest by mutableStateOf<CompressRequest?>(null)
        private set

    /** The bundling, structure and split the last compress used, to open the dialog on. */
    val compressSeparateDefault: Boolean get() = graph.preferences.compressSeparate
    val compressFlatDefault: Boolean get() = graph.preferences.compressFlat
    val compressSplitDefault: Long get() = graph.preferences.compressSplitBytes

    /**
     * Starts a compress by asking how it should be made.
     *
     * Every compress is put through the dialog now, because the one question
     * that fits every case -- whether to cut the archive into parts small
     * enough to send -- is the reason a lone large file is compressed at all.
     * The bundling and structure questions are the ones that need more than one
     * item or a folder to mean anything, so a lone file is marked not
     * [bundled][CompressRequest.bundled] and shown only the split choice.
     */
    fun askCompress(id: PaneId, picks: List<String>) {
        if (picks.isEmpty()) return
        val hasFolder = pane(id).entries.any { it.name in picks && it.isDirectory }
        compressRequest = CompressRequest(id, picks, bundled = picks.size > 1 || hasFolder)
    }

    fun dismissCompress() {
        compressRequest = null
    }

    /**
     * Carries out the pending compress, and remembers how for next time.
     *
     * [separate] makes one archive per item; [flat] drops the wrapping folder
     * so the contents sit at the archive's root; [splitBytes] cuts the archive
     * into parts of that size, or 0 leaves it whole.
     */
    fun runCompress(separate: Boolean, flat: Boolean, splitBytes: Long) {
        val request = compressRequest ?: return
        compressRequest = null
        graph.preferences.compressSeparate = separate
        graph.preferences.compressFlat = flat
        graph.preferences.compressSplitBytes = splitBytes
        if (separate) compressEach(request.id, request.picks, flat, splitBytes)
        else compress(request.id, request.picks, flat, splitBytes)
    }

    /**
     * Makes a zip of [picks] in [folder], and puts it there.
     *
     * Always a zip; see [ArchiveWriter] for why there is no choice to make. The
     * name is the folder's own when one folder was chosen and the containing
     * folder's otherwise, which is what a person would have typed. [flat] lays
     * a folder's contents at the archive root; otherwise a folder keeps its
     * name, and a plain handful of files is given a folder of the archive's.
     */
    fun compress(id: PaneId, picks: List<String>, flat: Boolean = false, splitBytes: Long = 0) {
        if (picks.isEmpty()) return
        val folder = pane(id).path.takeIf { it.isNotEmpty() && pane(id).isLocal } ?: return
        val sources = picks.map { java.io.File(folder, it) }
        val stem = if (sources.size == 1) Archives.folderNameFor(sources.first().name)
        else java.io.File(folder).name.ifEmpty { "archive" }
        val target = freeArchiveTarget(folder, stem, splitBytes)
        // Foldered: a folder keeps its own name already, so only a selection
        // that is all files needs a folder made for it.
        val wrap = if (!flat && sources.all { it.isFile }) stem else null

        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val compressing = getApplication<android.app.Application>()
            .getString(R.string.archive_compressing)
        archiveBusy = ArchiveBusy(compressing, "", 0L, 0L, onStop = { stop.set(true) }, bytes = true)

        viewModelScope.launch {
            val result = withContext(io) {
                runCatching {
                    ArchiveWriter.zip(sources, target, flatten = flat, wrap = wrap, partBytes = splitBytes, cancelled = { stop.get() }) { done, total, name ->
                        archiveBusy = archiveBusy?.copy(done = done, total = total, path = name)
                    }
                }
            }
            archiveBusy = null
            result.onSuccess { written ->
                if (written.cancelled) {
                    // Half a zip is a file that opens and is wrong, so it
                    // goes rather than being left to be found later; the same
                    // for a half-written run of parts.
                    deleteArchiveParts(target)
                    archiveOutcome = ArchiveOutcome(
                        R.string.archive_compress_stopped,
                        listOf(target.name),
                    )
                } else if (written.parts.size > 1) {
                    archiveOutcome = ArchiveOutcome(
                        R.string.archive_compressed_split,
                        listOf(target.name, written.parts.size),
                    )
                } else {
                    archiveOutcome = ArchiveOutcome(
                        R.string.archive_compressed,
                        listOf(target.name, written.entries),
                    )
                }
                clearSelectionIn(id)
                relistLocalPanes()
            }.onFailure {
                deleteArchiveParts(target)
                archiveOutcome = ArchiveOutcome(R.string.archive_compress_stopped, listOf(target.name))
            }
        }
    }

    /**
     * Joins a split archive back into one file, from its first part [name]
     * (a `.001`) sitting in [id]'s folder.
     *
     * The counterpart to a split compress: the consecutive parts beside the
     * `.001` are laid end to end into the file they rebuild to, given a free
     * name so nothing is overwritten. Stoppable partway, and a stopped or
     * failed join takes its half-written file with it.
     */
    fun joinParts(id: PaneId, name: String) {
        val folder = pane(id).path.takeIf { it.isNotEmpty() && pane(id).isLocal } ?: return
        val first = java.io.File(folder, name)
        val parts = SplitParts.partsFor(first)
        val target = java.io.File(folder, freeNameIn(folder, SplitParts.baseNameOf(name)))

        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val joining = getApplication<android.app.Application>().getString(R.string.archive_joining)
        archiveBusy = ArchiveBusy(joining, "", 0L, 0L, onStop = { stop.set(true) }, bytes = true)

        viewModelScope.launch {
            val written = withContext(io) {
                runCatching {
                    SplitParts.join(parts, target, cancelled = { stop.get() }) { done, total ->
                        archiveBusy = archiveBusy?.copy(done = done, total = total, path = target.name)
                    }
                }
            }
            archiveBusy = null
            written.onSuccess { bytes ->
                if (bytes < 0) {
                    // A half-joined file opens and is wrong, so it goes rather
                    // than being left to be found later.
                    runCatching { target.delete() }
                    archiveOutcome = ArchiveOutcome(R.string.archive_join_stopped, listOf(target.name))
                } else {
                    archiveOutcome = ArchiveOutcome(R.string.archive_joined, listOf(target.name, parts.size))
                }
                clearSelectionIn(id)
                relistLocalPanes()
            }.onFailure {
                runCatching { target.delete() }
                archiveOutcome = ArchiveOutcome(R.string.archive_join_stopped, listOf(target.name))
            }
        }
    }

    /**
     * A free name for an archive in [folder] built on [stem], safe for a split
     * too: when the archive will be cut into parts, its first part `name.001`
     * must also be free, or a second split beside the first would write parts
     * over its parts while leaving its own `name.zip` untouched and the clash
     * unseen.
     */
    private fun freeArchiveTarget(folder: String, stem: String, splitBytes: Long): java.io.File {
        var name = freeNameIn(folder, "$stem.zip")
        if (splitBytes > 0) {
            var n = 1
            while (java.io.File(folder, "$name.001").exists()) {
                name = freeNameIn(folder, "$stem (${n++}).zip")
            }
        }
        return java.io.File(folder, name)
    }

    /**
     * Removes an archive and every part of it -- `name.zip` and any
     * `name.zip.001`, `.002` beside it -- so a stopped or failed split leaves
     * nothing half-made behind. The three-digit tail is what a part is; a file
     * a user happened to name `name.zip.notes` is not touched.
     */
    private fun deleteArchiveParts(target: java.io.File) {
        runCatching { target.delete() }
        val parent = target.parentFile ?: return
        val partOf = Regex("^" + Regex.escape(target.name) + "\\.\\d{3}$")
        parent.listFiles()?.forEach { file ->
            if (partOf.matches(file.name)) runCatching { file.delete() }
        }
    }

    /**
     * Zips each of [picks] into its own archive, named after it.
     *
     * A folder of chapters kept as one book each: "1권/" becomes "1권.zip"
     * beside it, and so on. Done one after another so the progress bar means
     * something, and stoppable partway -- what was made stays, the one being
     * written when stopped is thrown away rather than left half done.
     */
    private fun compressEach(id: PaneId, picks: List<String>, flat: Boolean = false, splitBytes: Long = 0) {
        if (picks.isEmpty()) return
        val folder = pane(id).path.takeIf { it.isNotEmpty() && pane(id).isLocal } ?: return
        val sources = picks.map { java.io.File(folder, it) }

        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val compressing = getApplication<android.app.Application>().getString(R.string.archive_compressing)
        archiveBusy = ArchiveBusy(compressing, "", 0L, 0L, onStop = { stop.set(true) }, bytes = true)

        viewModelScope.launch {
            val made = withContext(io) {
                var count = 0
                for (source in sources) {
                    if (stop.get()) break
                    val stem = Archives.folderNameFor(source.name)
                    val target = freeArchiveTarget(folder, stem, splitBytes)
                    // A folder keeps its own name unless flattened; a lone file
                    // under "folder made" gets one of the archive's name.
                    val wrap = if (!flat && source.isFile) stem else null
                    val result = runCatching {
                        ArchiveWriter.zip(listOf(source), target, flatten = flat, wrap = wrap, partBytes = splitBytes, cancelled = { stop.get() }) { done, total, name ->
                            archiveBusy = archiveBusy?.copy(done = done, total = total, path = name)
                        }
                    }.getOrNull()
                    if (result == null || result.cancelled) {
                        // A half-written zip opens and is wrong, so it goes;
                        // a stop ends the run, a failure skips to the next.
                        deleteArchiveParts(target)
                        if (result?.cancelled == true) break else continue
                    }
                    count++
                }
                count
            }
            archiveBusy = null
            archiveOutcome = if (made > 0) {
                ArchiveOutcome(R.string.archive_compressed_each, listOf(made))
            } else {
                ArchiveOutcome(R.string.archive_compress_stopped, listOf(""))
            }
            clearSelectionIn(id)
            relistLocalPanes()
        }
    }

    // ------------------------------------------------- the server's certificate

    /**
     * The certificate somebody is being asked to recognise, if any.
     *
     * One at a time and app-wide rather than per pane: the question is
     * about a server, both panes can be pointed at the same one, and being
     * asked the same question twice is how people learn to dismiss it
     * without reading.
     */
    var certificateQuestion by mutableStateOf<CertificateQuestion?>(null)
        private set

    /**
     * Turns a failure into something to show, and raises the certificate
     * question when that is what the failure was.
     *
     * Every connection failure in this class goes through here, so a
     * refused certificate cannot reach the user as a bare "could not
     * connect" from whichever operation happened to be first.
     *
     * A refusal during a queued transfer is not routed here and does not
     * need to be: it fails the transfer, which is the safe outcome, and the
     * next time the user browses that server they get asked properly.
     */
    private fun failureOn(site: SiteEntity?, error: Throwable): ConnectionFailure {
        val refused = generateSequence(error) { it.cause }
            .filterIsInstance<CertificateNotTrusted>()
            .firstOrNull()
        if (refused != null && site != null && certificateQuestion == null) {
            certificateQuestion = CertificateQuestion(
                site = site,
                certificate = refused.certificate,
                replacing = refused.previouslyTrusted,
            )
        }
        // The SSH parallel: an unrecognised or changed host key is the same
        // kind of question, and reaches the user the same way rather than as a
        // bare "could not connect".
        val unknownHostKey = generateSequence(error) { it.cause }
            .filterIsInstance<org.filezilla.ftp.sftp.HostKeyNotTrusted>()
            .firstOrNull()
        if (unknownHostKey != null && site != null && hostKeyQuestion == null) {
            hostKeyQuestion = HostKeyQuestion(
                site = site,
                hostKey = unknownHostKey.hostKey,
                replacing = unknownHostKey.previouslyTrusted,
            )
        }
        return describeFailure(error, graph.networkGate.currentlyOnline())
    }

    fun dismissCertificateQuestion() {
        certificateQuestion = null
    }

    /**
     * Records that this certificate is the server, and goes back in.
     *
     * The fingerprint is saved against the site before anything reconnects,
     * and the pooled connection for that site is dropped -- its key
     * includes the pin, but a connection opened under the old settings
     * would otherwise be handed to the retry.
     */
    fun trustCertificate() {
        val question = certificateQuestion ?: return
        certificateQuestion = null
        fireAndForget("Trusting the certificate") {
            val pinned = question.site.copy(
                pinnedCertificate = question.certificate.fingerprint,
            )
            graph.database.sites().upsert(pinned)
            graph.transfers.forget(question.site)

            // Both panes, because both may be sitting on the failure. The
            // site object each pane holds is the one from before the pin,
            // so it is replaced rather than reused -- a stale copy would
            // reconnect with no pin and be refused again.
            for (id in PaneId.entries) {
                val source = pane(id).source
                if (source is PaneSource.Remote && source.site.id == pinned.id) {
                    update(id) { it.copy(source = PaneSource.Remote(pinned), error = null) }
                    loadRemote(id, pinned, pane(id).path.takeIf { it.isNotEmpty() }, fresh = true)
                }
            }
        }
    }

    // -------------------------------------------------- the server's host key

    /**
     * The SSH host key somebody is being asked to recognise, if any. The SSH
     * parallel of [certificateQuestion]; one at a time and app-wide for the
     * same reasons.
     */
    var hostKeyQuestion by mutableStateOf<HostKeyQuestion?>(null)
        private set

    fun dismissHostKeyQuestion() {
        hostKeyQuestion = null
    }

    /**
     * Records that this host key is the server, and goes back in -- the SSH
     * parallel of [trustCertificate]. The fingerprint is saved against the site
     * before anything reconnects, and the pooled connection is dropped, because
     * its key includes the pin and a connection opened under the old settings
     * would otherwise be handed to the retry.
     */
    fun trustHostKey() {
        val question = hostKeyQuestion ?: return
        hostKeyQuestion = null
        fireAndForget("Trusting the host key") {
            val pinned = question.site.copy(knownHostKey = question.hostKey.fingerprint)
            graph.database.sites().upsert(pinned)
            graph.transfers.forget(question.site)

            for (id in PaneId.entries) {
                val source = pane(id).source
                if (source is PaneSource.Remote && source.site.id == pinned.id) {
                    update(id) { it.copy(source = PaneSource.Remote(pinned), error = null) }
                    loadRemote(id, pinned, pane(id).path.takeIf { it.isNotEmpty() }, fresh = true)
                }
            }
        }
    }

    private fun loadRemote(id: PaneId, site: SiteEntity, path: String?, fresh: Boolean = false) {
        val asked = askForListing(id)
        if (!fresh && path != null) {
            // Straight onto the screen, in this frame, with no coroutine and
            // no loading state: a spinner for a listing that is already in
            // hand would put a flicker where the win was supposed to be.
            val known = graph.transfers.listings.recall(site, path)
            if (known != null) {
                update(id) {
                    it.copy(
                        source = PaneSource.Remote(site),
                        path = known.path,
                        entries = known.entries,
                        selection = if (known.path == it.path) {
                            it.prunedSelection(known.entries)
                        } else {
                            emptySet()
                        },
                        loading = false,
                        connecting = false,
                        error = null,
                    )
                }
                return
            }
        }
        // Moving to a different folder starts from an empty list, so a large,
        // slow folder shows the loading state and then fills in from nothing as
        // the listing streams in -- rather than sitting on the folder just left
        // until the whole new one arrives. A refresh of the same folder keeps
        // its rows and refreshes over them.
        val navigating = path != null && path != pane(id).path
        update(id) {
            it.copy(
                source = PaneSource.Remote(site),
                loading = true,
                connecting = true,
                error = null,
                entries = if (navigating) emptyList() else it.entries,
            )
        }
        // Read before the question is asked, handed back with the answer.
        // A write that lands while this listing is in flight empties the
        // cache, and without this the answer -- taken before the write --
        // would be put back in afterwards.
        val asOf = graph.transfers.listings.asOf()
        viewModelScope.launch {
            runCatching {
                graph.transfers.browse(site) { session ->
                    // Connected: the first leg is over. The listing is the
                    // second, and [loading] stays set for it.
                    if (stillWanted(id, asked) && pane(id).connecting) {
                        update(id) { it.copy(connecting = false) }
                    }
                    // Where the server says we are, never the path that was
                    // asked for: it may have been relative or a symbolic
                    // link, and building the next path on a guess is how a
                    // browser ends up listing the wrong directory.
                    //
                    // Many servers answer that in the CWD reply itself, and
                    // taking it there saves a round trip on every folder
                    // opened -- a quarter of the cost, on a server far
                    // enough away to notice. The ones that do not get asked.
                    val moved = if (path != null) session.changeDirectory(path) else null
                    val here = moved ?: session.currentDirectory()
                    // Fill the pane as the listing streams in (FTP), so a big,
                    // slow folder is not a blank wait. The final list is set in
                    // onSuccess; these are the part-built views along the way,
                    // dropped once the user has moved on.
                    here to session.list(onBatch = { partial ->
                        viewModelScope.launch {
                            // Only while the load is still running: once
                            // onSuccess has set the finished list and cleared
                            // loading, a late part-built batch must not land on
                            // top of it and make the list shrink.
                            if (stillWanted(id, asked) && pane(id).loading) {
                                update(id) { it.copy(entries = partial) }
                            }
                        }
                    })
                }
            }.onSuccess { (here, entries) ->
                if (!stillWanted(id, asked)) return@launch
                // Kept under the path that was asked for, not under the one
                // the server resolved it to: the next visit will ask by the
                // same name this one did.
                if (path != null) graph.transfers.listings.remember(site, path, here, entries, asOf)
                update(id) {
                    it.copy(
                        path = here,
                        entries = entries,
                        // A directory the user moved into has nothing selected,
                        // and a refresh keeps only what is still there.
                        selection = if (here == it.path) it.prunedSelection(entries) else emptySet(),
                        loading = false,
                        connecting = false,
                        error = null,
                    )
                }
            }.onFailure { error ->
                if (!stillWanted(id, asked)) return@launch
                update(id) {
                    it.copy(
                        loading = false,
                        connecting = false,
                        error = failureOn(pane(id).site, error),
                    )
                }
            }
        }
    }

    /**
     * Folders that have been given settings of their own, by key.
     *
     * Mirrored in memory as well as in preferences so that changing one
     * redraws the pane: preferences are not state Compose watches.
     */
    private var folderOptions by mutableStateOf<Map<String, BrowseOptions>>(emptyMap())

    /**
     * What identifies a folder across runs: which side, and where.
     *
     * The site's id rather than its name, so renaming a server does not
     * lose every folder's arrangement -- and "local", not an empty string,
     * so a path on the phone cannot collide with one on a server that has
     * no id.
     */
    private fun folderKeyFor(state: BrowseState): String? {
        if (state.path.isEmpty()) return null
        val side = (state.source as? PaneSource.Remote)?.site?.id ?: "local"
        return "$side:" + FilePath.normalize(state.path)
    }

    /** The settings [id] is arranged by: its own if it has any, else the shared ones. */
    fun optionsFor(id: PaneId): BrowseOptions {
        val key = folderKeyFor(pane(id)) ?: return options
        return folderOptions[key] ?: graph.preferences.optionsForFolder(key) ?: options
    }

    /** True when this folder is arranged by settings of its own. */
    fun hasOwnOptions(id: PaneId): Boolean {
        val key = folderKeyFor(pane(id)) ?: return false
        return folderOptions.containsKey(key) || graph.preferences.optionsForFolder(key) != null
    }

    /**
     * Applies [next] to [id], to this folder alone or to everything.
     *
     * [onlyHere] off does not merely stop writing the folder's own
     * settings: it takes them away. Leaving them behind would mean turning
     * "이 폴더만" off and watching the folder go on being arranged by the
     * settings it is no longer supposed to have.
     */
    fun applyOptions(id: PaneId, next: BrowseOptions, onlyHere: Boolean) {
        val key = folderKeyFor(pane(id))
        if (onlyHere && key != null) {
            folderOptions = folderOptions + (key to next)
            graph.preferences.setOptionsForFolder(key, next)
            return
        }
        if (key != null) {
            folderOptions = folderOptions - key
            graph.preferences.setOptionsForFolder(key, null)
        }
        options = next
        graph.preferences.browseOptions = next
    }

    /** The shared settings, for the screens that have no pane behind them. */
    fun applyOptions(next: BrowseOptions) {
        options = next
        graph.preferences.browseOptions = next
    }

    // ------------------------------------------------------------- selection

    fun toggleSelectionMode() {
        browse = if (browse.selecting) {
            browse.copy(selecting = false, selection = emptySet())
        } else {
            browse.copy(selecting = true)
        }
    }

    fun toggleSelected(name: String) {
        browse = browse.withToggled(name)
    }

    fun selectAll() {
        browse = browse.copy(selecting = true, selection = visibleEntries.map { it.name }.toSet())
    }

    fun clearSelection() {
        browse = browse.copy(selecting = false, selection = emptySet())
    }

    // ---------------------------------------------------------------- filter

    fun setFilter(text: String) {
        // A search is an answer to the old text. Left standing it would sit
        // there claiming to be results for what is now in the box.
        if (browse.search != null && browse.search?.needle != text.trim()) stopSearch(activePane)
        browse = browse.copy(filter = text)
    }

    fun toggleFilter() {
        // Closing the bar clears the filter: leaving a hidden one applied is
        // how a directory comes to look empty for no visible reason.
        browse = if (browse.filterOpen) {
            stopSearch(activePane)
            browse.copy(filterOpen = false, filter = "", search = null)
        } else {
            browse.copy(filterOpen = true)
        }
    }

    // ------------------------------------------------------------ searching

    /**
     * Walks in progress, by pane, so one can be called off.
     *
     * Per pane rather than one for the app: both sides can be searched, and
     * starting one on the server must not silently end the one running on
     * the phone.
     */
    private val searchJobs = mutableMapOf<PaneId, Job>()

    /**
     * Looks for the filter's text below the folder [id] is showing.
     *
     * Asked for explicitly, never automatic. The filter above it stays a
     * pure predicate over the rows already on screen -- instant, no network
     * -- and this is the paid-for version: on a server it is a round trip
     * per folder, which is fine once and would not be fine on a keystroke.
     */
    fun searchDeeper(id: PaneId) {
        val state = pane(id)
        val needle = state.filter.trim()
        if (needle.isEmpty()) return

        stopSearch(id)
        update(id) { it.copy(search = SearchState(needle = needle)) }

        val job = viewModelScope.launch {
            // Cancellation must propagate rather than be caught: a cancelled
            // walk (replaced by a newer search, or stopped by the user) must
            // not run the completion below -- it would write "finished" onto
            // the newer search's state and, worse, remove the newer search's
            // job from the map so it could no longer be stopped, leaving it
            // walking the server with nothing able to call it off. So only a
            // genuine failure becomes a result; a CancellationException is
            // rethrown and ends this coroutine here.
            val outcome = try {
                Result.success(
                    withContext(io) { walkFor(state, needle) { hit -> reportHit(id, needle, hit) } },
                )
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                Result.failure(error)
            }
            update(id) { pane ->
                // Only if this is still the same search. A second one
                // started while this was walking owns the state now.
                val current = pane.search ?: return@update pane
                if (current.needle != needle) return@update pane
                val found = outcome.getOrNull()
                pane.copy(
                    search = current.copy(
                        running = false,
                        // The streamed hits, not the returned ones: a search
                        // called off mid-folder has already shown them.
                        truncated = found?.truncated ?: false,
                        cancelled = found?.cancelled ?: (outcome.isFailure),
                        foldersRead = found?.foldersRead ?: current.foldersRead,
                    ),
                )
            }
            // Only this job's own entry, never a newer search's that replaced it.
            if (searchJobs[id] === coroutineContext[kotlinx.coroutines.Job]) searchJobs.remove(id)
        }
        searchJobs[id] = job
    }

    /** Calls off [id]'s search and forgets its results. */
    fun stopSearch(id: PaneId) {
        searchJobs.remove(id)?.cancel()
        update(id) { it.copy(search = null) }
    }

    /** Calls off the walk but keeps what it has already found on screen. */
    fun stopWalking(id: PaneId) {
        searchJobs.remove(id)?.cancel()
        update(id) { pane ->
            pane.copy(search = pane.search?.copy(running = false, cancelled = true))
        }
    }

    /** Goes to where a result lives: the folder itself, or the one holding it. */
    fun openHit(id: PaneId, hit: SearchHit) {
        val target = if (hit.entry.isDirectory && !hit.entry.isLink) hit.path else hit.folder
        stopSearch(id)
        // The filter stays on, so the row that was tapped is the one in
        // front when the folder opens.
        openPath(id, target)
    }

    private fun reportHit(id: PaneId, needle: String, hit: SearchHit) {
        viewModelScope.launch {
            update(id) { pane ->
                val current = pane.search ?: return@update pane
                if (current.needle != needle) return@update pane
                // The results list is keyed by path, so a path already found --
                // a server that lists one name twice in a folder -- must not be
                // added again, or the list would crash rather than draw.
                if (current.hits.any { it.path == hit.path }) return@update pane
                pane.copy(search = current.copy(hits = current.hits + hit))
            }
        }
    }

    /** The same walk on either side; only what lists a folder differs. */
    private suspend fun walkFor(
        state: BrowseState,
        needle: String,
        onHit: (SearchHit) -> Unit,
    ): SearchOutcome {
        val source = state.source
        val showHidden = options.showHidden
        // Captured here, where this is still a suspend function. The walk
        // itself is blocking, so asking the coroutine context from inside it
        // would answer about whatever thread it ended up on.
        val job = kotlinx.coroutines.currentCoroutineContext()[Job]
        val stopped = { job?.isActive == false }
        return when (source) {
            is PaneSource.Local -> DeepSearch.walk(
                root = state.path,
                lister = RemoteLister { path ->
                    org.filezilla.android.files.LocalFileSource("").list(path)
                },
                needle = needle,
                showHidden = showHidden,
                cancelled = stopped,
                onHit = onHit,
            )

            is PaneSource.Remote -> graph.transfers.browse(source.site) { session ->
                DeepSearch.walk(
                    root = state.path,
                    // One session for the whole walk. A login per folder
                    // would cost more than the listings do.
                    lister = RemoteLister { path ->
                        session.changeDirectory(path)
                        session.list()
                    },
                    needle = needle,
                    showHidden = showHidden,
                    cancelled = stopped,
                    onHit = onHit,
                )
            }

            PaneSource.Empty -> SearchOutcome()
        }
    }

    // ----------------------------------------------------------- folder sync

    /**
     * A mirror worked out and waiting on the preview, or null when none is.
     *
     * Set by [prepareSync] once both sides are scanned, shown by the preview
     * dialog, and cleared by [dismissSync] or when [runSync] finishes.
     */
    var syncState by mutableStateOf<SyncState?>(null)
        private set

    /** How the last mirror turned out, for the line shown when it is done. */
    var syncOutcome by mutableStateOf<SyncOutcome?>(null)
        private set

    /** Why a mirror could not even be planned, as a message, or null. */
    @get:androidx.annotation.StringRes
    var syncRefusal by mutableStateOf<Int?>(null)
        private set

    /** The run's stop, held so the preview's cancel can reach it mid-run. */
    private var syncStop: Stoppable? = null

    fun dismissSync() {
        syncState = null
    }

    fun syncOutcomeShown() {
        syncOutcome = null
    }

    fun syncRefusalShown() {
        syncRefusal = null
    }

    /**
     * Turns the extras-deletion switch on or off in the waiting preview.
     *
     * The plan always knows the extras -- they are worked out once, when both
     * sides are scanned -- so the switch only decides whether [runSync] carries
     * the deletions out. Nothing is rescanned, and the preview highlights or
     * greys the deletions from this flag.
     */
    fun setSyncDeleteExtras(on: Boolean) {
        syncState = syncState?.copy(deleteExtras = on)
    }

    /**
     * Switches the preview between a one-way mirror and a two-way sync, redoing
     * the diff from the listings already in hand. Two-way never deletes, so the
     * delete switch is turned off with it.
     */
    fun setSyncTwoWay(on: Boolean) {
        val state = syncState ?: return
        syncState = if (on) {
            val two = org.filezilla.android.files.TwoWayDiff.diff(state.sourceTree, state.targetTree)
            state.copy(
                twoWay = true,
                deleteExtras = false,
                plan = two.forward,
                reversePlan = two.backward,
            )
        } else {
            state.copy(
                twoWay = false,
                reversePlan = null,
                plan = org.filezilla.android.files.SyncDiff.diff(
                    state.sourceTree, state.targetTree, deleteExtras = true,
                ),
            )
        }
    }

    /** Stops the mirror -- the scan through its work dialog, the run through this. */
    fun stopSync() {
        syncStop?.stop()
    }

    /** One end of a mirror, captured from a pane so the run does not depend on it. */
    private fun endpointOf(state: BrowseState): SyncEndpoint? = when (val source = state.source) {
        is PaneSource.Local -> SyncEndpoint.LocalDir(state.path, state.path)
        is PaneSource.Remote -> SyncEndpoint.RemoteDir(
            root = state.path,
            label = "${source.site.name.ifBlank { source.site.host }}:${state.path}",
            site = source.site,
        )

        PaneSource.Empty -> null
    }

    // ---------------------------------------------------------- scheduled sync

    /**
     * The two ends a new scheduled job would mirror, read from the panes now.
     *
     * A job needs a folder on the phone and a folder on a server, so this is
     * null unless one pane is each -- the editor shows the hint to open them
     * when it is. Captured whole here, the same way [prepareSync] captures the
     * one-shot mirror, so the job does not depend on the panes staying put.
     */
    fun syncJobDraftFromPanes(): SyncJobDraft? {
        val ends = PaneId.entries.mapNotNull { endpointOf(pane(it)) }
        val local = ends.filterIsInstance<SyncEndpoint.LocalDir>().firstOrNull()
        val remote = ends.filterIsInstance<SyncEndpoint.RemoteDir>().firstOrNull()
        if (local == null || remote == null || local.root.isBlank() || remote.root.isBlank()) return null
        val siteName = remote.site.name.ifBlank { remote.site.host }
        return SyncJobDraft(
            localRoot = local.root,
            localLabel = compactPath(local.root),
            siteId = remote.site.id,
            remoteRoot = remote.root,
            remoteLabel = "$siteName:${compactPath(remote.root)}",
            suggestedName = remote.root.substringAfterLast('/').ifBlank { siteName },
        )
    }

    /** A folder path shown as its last two segments, so a deep path still fits a row. */
    private fun compactPath(path: String): String {
        val trimmed = path.trim('/')
        if (trimmed.isEmpty()) return "/"
        val parts = trimmed.split('/')
        return parts.takeLast(2).joinToString("/")
    }

    // Making, editing, enabling, deleting and running a scheduled job now live
    // in [ScheduledSyncController] (exposed as [scheduledSync]); only the draft
    // above, which reads the panes, stays here.

    /**
     * Scans both panes, works out the mirror, and hands it to the preview.
     *
     * [sourceId] is the pane that is the answer; the pane facing it is made to
     * match. Refused before any scan when there is nothing to mirror between,
     * when both sides are servers (v1 does not carry bytes server to server),
     * or when two folders on the phone overlap -- mirroring a folder into
     * itself or its own parent would delete or copy without end.
     *
     * The plan is always worked out with the extras in it, so the preview can
     * show them; whether they are actually removed is the preview's switch,
     * off to begin with -- see [setSyncDeleteExtras] and [runSync].
     */
    fun prepareSync(sourceId: PaneId) {
        val targetId = facing(sourceId)
        val source = endpointOf(pane(sourceId))
        val target = endpointOf(pane(targetId))
        if (source == null || target == null || source.root.isBlank() || target.root.isBlank()) {
            syncRefusal = R.string.sync_needs_two_folders
            return
        }
        if (source is SyncEndpoint.RemoteDir && target is SyncEndpoint.RemoteDir) {
            syncRefusal = R.string.sync_server_to_server
            return
        }
        if (source is SyncEndpoint.LocalDir && target is SyncEndpoint.LocalDir) {
            val from = FilePath.normalize(source.root)
            val to = FilePath.normalize(target.root)
            if (from == to || FilePath.isWithin(from, to) || FilePath.isWithin(to, from)) {
                syncRefusal = R.string.sync_overlap
                return
            }
        }

        val stop = Stoppable()
        serverWork = ServerWork(ServerWork.Kind.SCANNING, stopper = stop::stop)
        viewModelScope.launch {
            val scanned = runCatching {
                val sourceTree = scanEndpoint(source, stop)
                val targetTree = scanEndpoint(target, stop)
                sourceTree to targetTree
            }
            serverWork = null
            scanned.onSuccess { (sourceTree, targetTree) ->
                if (sourceTree.cancelled || targetTree.cancelled) {
                    workOutcome = WorkOutcome(R.string.work_scan_stopped, 0, 0)
                    return@onSuccess
                }
                val plan = org.filezilla.android.files.SyncDiff.diff(
                    source = sourceTree.entries,
                    target = targetTree.entries,
                    deleteExtras = true,
                )
                syncState = SyncState(
                    source = source,
                    target = target,
                    plan = plan,
                    // Off until the user says otherwise in the preview.
                    deleteExtras = false,
                    truncated = sourceTree.truncated || targetTree.truncated,
                    skippedLinks = sourceTree.skippedLinks + targetTree.skippedLinks,
                    sourceTree = sourceTree.entries,
                    targetTree = targetTree.entries,
                )
            }.onFailure {
                syncRefusal = R.string.sync_scan_failed
            }
        }
    }

    /** Enumerates one end, on the phone directly or over a borrowed session. */
    private suspend fun scanEndpoint(end: SyncEndpoint, stop: Stoppable): ScanResult {
        val onFolder: (Int) -> Unit = { read ->
            serverWork = ServerWork(ServerWork.Kind.SCANNING, foldersRead = read, stopper = stop::stop)
        }
        return when (end) {
            is SyncEndpoint.LocalDir -> withContext(io) {
                SyncScan.scan(
                    root = end.root,
                    lister = RemoteLister { org.filezilla.android.files.LocalFileSource("").list(it) },
                    showHidden = options.showHidden,
                    cancelled = stop::stopped,
                    onFolder = onFolder,
                )
            }

            is SyncEndpoint.RemoteDir -> graph.transfers.browse(end.site) { session ->
                SyncScan.scan(
                    root = end.root,
                    // One session for the whole scan: a login per folder would
                    // cost far more than the listings do.
                    lister = RemoteLister { path ->
                        session.changeDirectory(path)
                        session.list()
                    },
                    showHidden = options.showHidden,
                    cancelled = stop::stopped,
                    onFolder = onFolder,
                )
            }
        }
    }

    /**
     * Carries out the mirror the user confirmed: make folders, move the files
     * through the queue, and -- only if asked -- remove the extras afterwards.
     */
    fun runSync() {
        val state = syncState ?: return
        val stop = Stoppable()
        syncStop = stop
        syncState = state.copy(running = true)
        viewModelScope.launch {
            val outcome = runCatching { carryOutSync(state, stop) }
                .getOrElse { SyncOutcome(failed = state.plan.copyCount) }
            syncStop = null
            syncState = null
            syncOutcome = outcome
            // Both panes: the target changed, and re-listing the source costs
            // one listing and keeps the two sides honest with each other.
            for (id in PaneId.entries) open(id)
        }
    }

    private suspend fun carryOutSync(state: SyncState, stop: Stoppable): SyncOutcome {
        // A two-way sync is the one-way carry-out run both ways: source onto
        // target, then target onto source, neither deleting. The sub-states
        // carry no reverse plan, so this does not recurse past the two halves.
        state.reversePlan?.let { back ->
            val forward = carryOutSync(
                state.copy(reversePlan = null, deleteExtras = false), stop,
            )
            if (stop.stopped()) return forward.copy(cancelled = true)
            val backward = carryOutSync(
                SyncState(
                    source = state.target,
                    target = state.source,
                    plan = back,
                    deleteExtras = false,
                ),
                stop,
            )
            return SyncOutcome(
                made = forward.made + backward.made,
                copied = forward.copied + backward.copied,
                deleted = 0,
                failed = forward.failed + backward.failed,
                cancelled = forward.cancelled || backward.cancelled,
            )
        }
        val source = state.source
        val target = state.target
        return when {
            source is SyncEndpoint.LocalDir && target is SyncEndpoint.LocalDir ->
                withContext(io) {
                    val result = syncLocally(
                        actions = effectiveActions(state),
                        sourceRoot = source.root,
                        targetRoot = target.root,
                        copyFiles = true,
                        cancelled = stop::stopped,
                    )
                    SyncOutcome(
                        made = result.made,
                        copied = result.copied,
                        deleted = result.deleted,
                        failed = result.failed,
                        cancelled = stop.stopped(),
                    )
                }

            source is SyncEndpoint.LocalDir && target is SyncEndpoint.RemoteDir ->
                syncLocalToRemote(state, source, target, stop)

            source is SyncEndpoint.RemoteDir && target is SyncEndpoint.LocalDir ->
                syncRemoteToLocal(state, source, target, stop)

            // Server to server was refused before the scan; nothing to do.
            else -> SyncOutcome()
        }
    }

    /** Uploads the plan's copies (folders first) and removes the extras after. */
    private suspend fun syncLocalToRemote(
        state: SyncState,
        source: SyncEndpoint.LocalDir,
        target: SyncEndpoint.RemoteDir,
        stop: Stoppable,
    ): SyncOutcome {
        val folders = state.plan.actions.filterIsInstance<org.filezilla.android.files.SyncAction.MakeDir>()
            .map { it.rel.split('/') }
        val files = state.plan.actions.filterIsInstance<org.filezilla.android.files.SyncAction.Copy>()
            .map { copy ->
                val parentRel = copy.rel.substringBeforeLast('/', "")
                Outgoing(
                    source = Uri.fromFile(java.io.File(FilePath.child(source.root, copy.rel))),
                    name = copy.rel.substringAfterLast('/'),
                    size = copy.size,
                    subPath = if (parentRel.isEmpty()) emptyList() else parentRel.split('/'),
                )
            }
        // The source is the answer, so every file replaces what the server has
        // rather than resuming onto it: named as clashing, with overwrite chosen.
        val queued = queueUploads(
            files = files,
            folders = folders,
            site = target.site,
            remoteDirectory = target.root,
            choice = ConflictChoice.OVERWRITE,
            clashing = files.map { it.name }.toSet(),
        )
        val deleted = if (state.deleteExtras) {
            deleteRemoteExtras(target, topLevelExtras(state.plan.actions), stop)
        } else {
            0
        }
        return SyncOutcome(made = folders.size, copied = queued, deleted = deleted)
    }

    /**
     * Fetches the plan's copies through the download queue, makes the empty
     * folders the queue would not, and removes the extras after.
     */
    private suspend fun syncRemoteToLocal(
        state: SyncState,
        source: SyncEndpoint.RemoteDir,
        target: SyncEndpoint.LocalDir,
        stop: Stoppable,
    ): SyncOutcome {
        val copies = state.plan.actions.filterIsInstance<org.filezilla.android.files.SyncAction.Copy>()
        val plan = DownloadPlan(
            files = copies.map { copy ->
                val parentRel = copy.rel.substringBeforeLast('/', "")
                PlannedDownload(
                    remotePath = FilePath.child(source.root, copy.rel),
                    size = copy.size,
                    subPath = if (parentRel.isEmpty()) emptyList() else parentRel.split('/'),
                )
            },
        )
        val folder = Uri.fromFile(java.io.File(target.root))
        val queued = enqueuePlan(plan, source.site, folder, ConflictChoice.OVERWRITE)
        // The queue makes the folders a file needs, but not the empty ones, and
        // it never removes anything -- so the local side handles those two here,
        // with the copies left to the queue.
        val local = withContext(io) {
            syncLocally(
                actions = effectiveActions(state),
                sourceRoot = source.root,
                targetRoot = target.root,
                copyFiles = false,
                cancelled = stop::stopped,
            )
        }
        return SyncOutcome(
            made = local.made,
            copied = queued.files.size,
            deleted = local.deleted,
            failed = local.failed,
        )
    }

    /**
     * The plan's actions with deletions dropped unless the user asked for them.
     *
     * The plan always carries the extras; this is where the preview's switch
     * decides whether the local carry-out acts on them.
     */
    private fun effectiveActions(state: SyncState): List<org.filezilla.android.files.SyncAction> =
        if (state.deleteExtras) {
            state.plan.actions
        } else {
            state.plan.actions.filterNot { it is org.filezilla.android.files.SyncAction.Delete }
        }

    /**
     * The extras to remove as whole subtrees: a deleted path whose parent is
     * also deleted is already covered by removing the parent, so only the
     * shallowest of each run is asked for.
     */
    private fun topLevelExtras(
        actions: List<org.filezilla.android.files.SyncAction>,
    ): List<org.filezilla.android.files.SyncAction.Delete> {
        val deleted = actions.filterIsInstance<org.filezilla.android.files.SyncAction.Delete>()
        val rels = deleted.map { it.rel }.toSet()
        return deleted.filter { it.rel.substringBeforeLast('/', "").let { p -> p.isEmpty() || p !in rels } }
    }

    /** Removes each extra on the server, contents and all, through the delete walk. */
    private suspend fun deleteRemoteExtras(
        target: SyncEndpoint.RemoteDir,
        extras: List<org.filezilla.android.files.SyncAction.Delete>,
        stop: Stoppable,
    ): Int {
        if (extras.isEmpty()) return 0
        return graph.transfers.browse(target.site) { session ->
            var removed = 0
            for (extra in extras) {
                if (stop.stopped()) break
                val parentRel = extra.rel.substringBeforeLast('/', "")
                val directory = if (parentRel.isEmpty()) target.root else FilePath.child(target.root, parentRel)
                val row = DirectoryEntry(name = extra.rel.substringAfterLast('/'), isDirectory = extra.isDir)
                // Through the same recursive delete a selection uses, so an
                // extra folder with anything in it does not fail a bare RMD.
                runCatching { deleteRemoteTree(session, directory, row) }.onSuccess { removed++ }
            }
            removed
        }
    }

    // ------------------------------------------------------------ properties

    fun showProperties(entry: DirectoryEntry?) {
        browse = browse.copy(properties = entry)
    }

    fun createDirectory(name: String) = createFolderIn(activePane, name)

    /**
     * Queues everything selected, walking into any selected folder.
     *
     * The walk needs the network, so this reports through [onQueued] rather
     * than returning a count: a folder of a thousand files takes a moment to
     * list, and the alternative is a button that appears to do nothing while
     * it works. The return value still says only whether there was anywhere to
     * put the files, so the caller can ask for a folder first.
     */
    fun enqueueSelected(onQueued: (DownloadPlan) -> Unit): Boolean =
        enqueuePicks(visibleEntries.filter { it.name in browse.selection }, onQueued)

    /**
     * Queues one row -- a file, or a folder and everything under it.
     *
     * A file used to have a path of its own that queued it directly, and the
     * bug that came of it is the reason this does not: only the selection and
     * folder paths checked the destination for a file of the same name, so
     * downloading a single file twice never asked anything and quietly saved
     * a second numbered copy. Everything now goes through [enqueuePicks], so
     * there is one place where that check can be forgotten rather than three.
     */
    fun enqueueEntry(entry: DirectoryEntry, onQueued: (DownloadPlan) -> Unit): Boolean =
        enqueuePicks(listOf(entry), onQueued)

    private fun enqueuePicks(picks: List<DirectoryEntry>, onQueued: (DownloadPlan) -> Unit): Boolean {
        val site = browse.site ?: return false
        val destination = downloadDestination() as? Destination.Folder ?: return false
        // A file:// tree, which is what a paste has always used. The storage
        // layer reads both kinds, so a transfer queued before this change
        // still finds the folder it was given.
        val folder = Uri.fromFile(java.io.File(destination.path))
        if (picks.isEmpty()) {
            onQueued(DownloadPlan())
            return true
        }
        val directory = browse.path

        browse = browse.copy(loading = true, error = null)
        val stop = Stoppable()
        // Guarded: the inner runCatching surfaces a planning failure to the
        // pane, but the enqueue in its onSuccess (journal.put) runs outside it,
        // and a write that throws there must be logged, not crash the app.
        fireAndForget("Preparing the download") {
            runCatching {
                val plan = if (FolderDownload.needsRemoteWalk(picks)) {
                    // One connection for the whole walk: a session per folder
                    // would reconnect for every level of the tree.
                    serverWork = ServerWork(ServerWork.Kind.SCANNING, stopper = stop::stop)
                    graph.transfers.browse(site) { session ->
                        planDownload(session, directory, picks, stop)
                    }
                } else {
                    // Files name themselves, so there is nothing to ask the
                    // server. Connecting anyway would put a login in front of
                    // every single-file download, which is most of them.
                    FolderDownload.plan({ emptyList() }, directory, picks)
                }
                plan to findConflicts(plan, folder)
            }.onSuccess { (plan, conflicts) ->
                serverWork = null
                browse = browse.copy(loading = false)
                if (plan.cancelled) {
                    workOutcome = WorkOutcome(org.filezilla.android.R.string.work_scan_stopped, 0, 0)
                    onQueued(DownloadPlan())
                    return@onSuccess
                }
                clearSelection()
                if (conflicts.isEmpty()) {
                    enqueuePlan(plan, site, folder, ConflictChoice.DEFAULT)
                    onQueued(plan)
                } else {
                    // Nothing is queued yet. Asking before spending the data
                    // is the point: the user may well be about to say skip.
                    pendingConflicts = PendingDownload(plan, site, folder, conflicts)
                }
            }.onFailure { error ->
                serverWork = null
                browse = browse.copy(
                    loading = false,
                    error = failureOn(site, error),
                )
            }
        }
        return true
    }

    // -------------------------------------------------------- name conflicts

    /** A download waiting on the user to say what to do about existing files. */
    data class PendingDownload(
        val plan: DownloadPlan,
        val site: SiteEntity,
        val folder: Uri,
        val conflicts: List<DownloadConflict>,
        /** Cut rather than copied: each file goes from the server once it lands. */
        val moving: Boolean = false,
        /** The folders on the server the move may have emptied. */
        val sourceFolders: List<String> = emptyList(),
    )

    /** Set when files of the same name are already in the chosen folder. */
    var pendingConflicts by mutableStateOf<PendingDownload?>(null)
        private set

    /** Goes ahead with [choice] applied to every clashing file. */
    fun resolveConflicts(choice: ConflictChoice, onQueued: (DownloadPlan) -> Unit) {
        val pending = pendingConflicts ?: return
        pendingConflicts = null
        fireAndForget("Queuing the downloads") {
            val queued =
                enqueuePlan(pending.plan, pending.site, pending.folder, choice, pending.moving)
            if (pending.moving && queued.files.isNotEmpty()) {
                noteFoldersToClear(pending.site.id, pending.sourceFolders)
            }
            onQueued(queued)
        }
    }

    /** Queues nothing and forgets the plan. */
    fun dismissConflicts() {
        pendingConflicts = null
    }

    private suspend fun findConflicts(plan: DownloadPlan, folder: Uri): List<DownloadConflict> =
        withContext(io) {
            plan.files.mapNotNull { file ->
                val destination = DownloadDestination(folder, file.subPath)
                val existing = graph.storage.existingDocument(destination, file.displayName)
                    ?: return@mapNotNull null
                DownloadConflict(
                    displayName = file.displayName,
                    remoteSize = file.size,
                    remoteModifiedMillis = file.modifiedMillis,
                    localSize = existing.size,
                    localModifiedMillis = existing.modifiedMillis,
                )
            }
        }

    /**
     * Queues the plan, applying [choice] to the files that clash.
     *
     * Skipping drops them here rather than at the end of the transfer. The
     * user said they did not want them; fetching them anyway and throwing the
     * bytes away afterwards would spend their data to reach the same place.
     *
     * @return the plan as it was actually queued.
     */
    private suspend fun enqueuePlan(
        plan: DownloadPlan,
        site: SiteEntity,
        folder: Uri,
        choice: ConflictChoice,
        /** Cut rather than copied: each file goes from the server once it lands. */
        moving: Boolean = false,
    ): DownloadPlan {
        val clashing = if (choice == ConflictChoice.SKIP) {
            findConflicts(plan, folder).map { it.displayName }.toSet()
        } else {
            emptySet()
        }
        val queued = plan.files.filterNot { it.displayName in clashing }
        for (file in queued) {
            graph.transfers.enqueueDownload(
                site = site,
                remotePath = file.remotePath,
                totalBytes = file.size,
                destinationTree = folder,
                subPath = file.subPath,
                onConflict = choice,
                // Only once it is in the user's own folder, and never when
                // they chose to keep the file already there -- those bytes
                // are dropped, which would make the server's copy the last
                // one. See TransferManager.publish.
                removeSource = moving,
            )
        }
        return plan.copy(files = queued)
    }

    /**
     * Removes one row from whichever kind of pane it is in.
     *
     * Dispatched on the source rather than assuming a server. Keyed on the
     * site, as it was, a local pane had no site and the call returned having
     * done nothing at all -- a delete that silently did not happen.
     */
    fun delete(entry: DirectoryEntry) {
        val id = activePane
        if (pane(id).isLocal) {
            stash(id, listOf(entry.name))
            return
        }
        removeRemotely(id, listOf(entry))
    }

    /**
     * Removes rows from the server, contents and all.
     *
     * FTP has no recursive delete: `RMD` refuses a directory that is not
     * empty, so this used to come back as "550 Directory not empty" and the
     * folder stayed where it was -- while deleting a file worked, which made
     * it look like the app was broken rather than the protocol being narrow.
     * The walk that empties it first is [RemoteDelete].
     */
    private fun removeRemotely(id: PaneId, rows: List<DirectoryEntry>) {
        if (rows.isEmpty()) return
        val directory = pane(id).path
        val stop = Stoppable()
        serverWork = ServerWork(ServerWork.Kind.SCANNING, stopper = stop::stop)

        mutate(id) { session ->
            val plan = RemoteDelete.plan(
                // One connection for the whole walk, and the same one that
                // then does the removing: a session per folder would
                // reconnect for every level of the tree.
                lister = { path ->
                    session.changeDirectory(path)
                    session.list()
                },
                directory = directory,
                picks = rows,
                cancelled = stop::stopped,
                onFolder = { read ->
                    serverWork = ServerWork(
                        ServerWork.Kind.SCANNING,
                        foldersRead = read,
                        stopper = stop::stop,
                    )
                },
            )
            // Stopped before anything was removed. Nothing to report beyond
            // the pane coming back as it was.
            if (plan.cancelled) return@mutate
            // Refused rather than part-done. Half a delete leaves a tree the
            // user did not ask for and cannot see the shape of, and the
            // failing RMD at the end of it would not say which half.
            //
            // Not the same thing as the stop above, which is somebody
            // deciding to halt a plan they can see the size of. This is the
            // app not knowing the shape of the tree at all.
            if (plan.truncated) throw TooMuchToDeleteException()

            val done = RemoteDelete.remove(
                steps = plan.steps,
                remover = { step ->
                    if (step.isDirectory) {
                        session.removeDirectory(step.path)
                    } else {
                        session.deleteFile(step.path)
                    }
                },
                cancelled = stop::stopped,
                onProgress = { sent, total, next ->
                    serverWork = ServerWork(
                        ServerWork.Kind.DELETING,
                        done = sent,
                        total = total,
                        current = next.path.substringAfterLast('/'),
                        stopper = stop::stop,
                    )
                },
            )
            if (done < plan.steps.size) {
                workOutcome = WorkOutcome(
                    org.filezilla.android.R.string.work_delete_stopped,
                    done,
                    plan.steps.size,
                )
            }
            // Back where the pane is looking, because the walk left the
            // connection wherever the deepest folder was -- and the re-list
            // that follows starts from the current directory.
            session.changeDirectory(directory)
        }
    }

    fun rename(entry: DirectoryEntry, to: String) = renameIn(activePane, entry, to)

    private fun mutate(
        id: PaneId = activePane,
        block: (org.filezilla.android.transfer.RemoteSession) -> Unit,
    ) {
        val site = pane(id).site ?: return
        val path = pane(id).path
        val asked = askForListing(id)
        update(id) { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            runCatching {
                graph.transfers.browse(site) { session ->
                    session.changeDirectory(path)
                    block(session)
                    // Where the server says it is, not where the pane thought
                    // it was: an operation can leave the connection somewhere
                    // else, and a pane whose path and rows disagree shows a
                    // trail of folders the rows did not come from.
                    session.currentDirectory() to session.list()
                }
            }.onSuccess { (here, entries) ->
                serverWork = null
                if (!stillWanted(id, asked)) return@launch
                update(id) {
                    it.copy(
                        path = here,
                        entries = entries,
                        selection = if (here == it.path) it.prunedSelection(entries) else emptySet(),
                        loading = false,
                        // Cleared, which it was not. A successful operation
                        // left the last failure's card sitting above the rows
                        // for the rest of the session -- so the app went on
                        // reporting a folder as unreadable while listing it.
                        error = null,
                    )
                }
            }.onFailure { error ->
                serverWork = null
                if (!stillWanted(id, asked)) return@launch
                update(id) {
                    it.copy(
                        loading = false,
                        error = failureOn(pane(id).site, error),
                    )
                }
            }
        }
    }

    // -------------------------------------------------------------- transfers

    /**
     * Sends a document the system picker returned.
     *
     * Through the same check as a paste. It had a queueing path of its own
     * that asked the server nothing, so picking a file already on the server
     * appended to it rather than asking -- the same fault as the paste, by a
     * second route.
     */
    // ------------------------------------------- files shared in to upload

    /**
     * Files another app shared for uploading, waiting on a server folder.
     *
     * A share arrives before there is any way to know where it should go, so
     * the files are held here and a bar on the files screen offers to upload
     * them once the user has opened the server folder they belong in.
     */
    var sharedUploads by mutableStateOf<List<Uri>>(emptyList())
        private set

    fun receiveSharedUploads(uris: List<Uri>) {
        if (uris.isNotEmpty()) sharedUploads = uris
    }

    fun clearSharedUploads() {
        sharedUploads = emptyList()
    }

    /**
     * Uploads the shared files to the folder on screen, when it is a server's.
     * Does nothing on the phone's own side, which has no "upload".
     */
    fun uploadSharedTo(onQueued: (Int) -> Unit) {
        if (browse.site == null) return
        val uris = sharedUploads
        sharedUploads = emptyList()
        for (uri in uris) enqueueUpload(uri) { count -> if (count > 0) onQueued(count) }
    }

    fun enqueueUpload(source: Uri, onQueued: (Int) -> Unit) {
        val site = browse.site ?: return
        val described = graph.storage.describeDocument(source) ?: return
        graph.storage.persistReadPermission(source)
        val (name, size) = described
        sendToServer(
            listOf(Outgoing(source, name, size.takeIf { it > 0 }, emptyList())),
            // One document the system picker handed over; there is no folder
            // around it to recreate.
            emptyList(),
            site,
            browse.path,
            onQueued = onQueued,
        )
    }

    /**
     * Runs a one-shot journal or database write and forgets it, logging rather
     * than crashing if it throws.
     *
     * The queue controls, the site writes and the trust toggles each dispatch a
     * short write that nothing is waiting on. A disk-full or locked-database
     * error there reached the top of a bare `launch` and force-closed the app;
     * here the tap becomes a no-op instead, which is the right outcome for a
     * write with no result to return. Cancellation is let through so the scope
     * still tears down cleanly.
     */
    private fun fireAndForget(what: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                graph.log.log(org.filezilla.ftp.protocol.LogLevel.ERROR, "$what did not complete: ${e.message}")
            }
        }
    }

    fun pause(id: String) = fireAndForget("Pausing a transfer") { graph.transfers.pause(id) }

    fun resume(id: String) = fireAndForget("Resuming a transfer") { graph.transfers.resume(id) }

    fun cancel(id: String) = fireAndForget("Cancelling a transfer") { graph.transfers.cancel(id) }

    fun clearCompleted() = fireAndForget("Clearing finished transfers") { graph.transfers.clearCompleted() }

    fun pauseAll() = fireAndForget("Pausing all transfers") { graph.transfers.pauseAll() }

    /**
     * Sets everything outstanding going again.
     *
     * [onReady] runs once the journal has been written, and starts the
     * service. Ordered, because a service that drains the queue before the
     * records say PENDING drains an empty one and stops.
     */
    fun startAll(onReady: () -> Unit) = fireAndForget("Starting all transfers") {
        graph.transfers.startAll()
        onReady()
    }

    fun clearFailed() = fireAndForget("Clearing failed transfers") { graph.transfers.clearFailed() }

    fun clearAllTransfers() = fireAndForget("Clearing the transfer list") { graph.transfers.clearAll() }

    fun clearLog() = graph.log.clear()

    /**
     * Ids of the transfers already seen finished, so each is acted on once.
     *
     * Seeded from the first emission without re-listing anything: everything
     * completed in an earlier run is already finished as far as the panes are
     * concerned, and re-listing for it would mean a connection on every start.
     */
    private var finishedSeen: Set<String>? = null

    /**
     * Completed transfers waiting for the queue to fall quiet before the panes
     * they landed in are refreshed.
     *
     * A refresh on a server is a LIST round trip, and a paste of a hundred
     * files completes a hundred times. Refreshing on each one meant a hundred
     * listings of the same folder while the copy was still going -- the list
     * flickering, the connection busy with work no one asked for. FileZilla
     * refreshes once, when the queue finishes; this holds the finished records
     * and flushes them in one pass the moment nothing is pending or running, so
     * a burst costs one listing per touched pane instead of one per file.
     */
    private val finishedAwaitingRefresh = mutableListOf<TransferRecord>()

    /**
     * Re-lists a pane when a transfer puts something new in the folder it is
     * showing; see [finishedTransferTouches].
     */
    private fun watchFinishedTransfers() {
        viewModelScope.launch {
            // Collect `transfers`, not the raw query: this is also what keeps
            // the WhileSubscribed StateFlow alive, so dropping it for the raw
            // flow left nothing subscribed and `transfers.value` stuck empty.
            //
            // drop(1) skips the StateFlow's initial value. A StateFlow hands a
            // new collector its current value (emptyList, before the query has
            // loaded) first, so seeding from "the first emission" seeded on that
            // empty list; the real load then arrived with every already-finished
            // transfer looking fresh, and re-listed -- a server login -- for each
            // one whose folder a pane was showing. Skipping that synthetic first
            // emission seeds from the real state instead.
            transfers.drop(1).collect { records ->
                val finished = records
                    .filter { it.state == TransferState.COMPLETED }
                    .associateBy { it.id }
                val seen = finishedSeen
                finishedSeen = finished.keys
                if (seen == null) return@collect
                val fresh = finished.filterKeys { it !in seen }.values
                finishedAwaitingRefresh += fresh

                // Still working: hold the refresh until the burst is over. A
                // transfer that is pending or running (or waiting for a
                // network it will get back) means more completions are coming,
                // and refreshing now would only be undone by the next one.
                val busy = records.any {
                    it.state == TransferState.PENDING ||
                        it.state == TransferState.RUNNING ||
                        it.state == TransferState.WAITING_FOR_NETWORK
                }
                if (busy || finishedAwaitingRefresh.isEmpty()) return@collect

                // The queue is quiet and something finished since the last
                // flush: refresh each pane the results landed in, once. The
                // touch is judged against the pane's path now, not at the
                // moment each transfer finished -- a pane the user has since
                // moved away from is left alone.
                val landed = finishedAwaitingRefresh.toList()
                finishedAwaitingRefresh.clear()
                for (id in PaneId.entries) {
                    val state = pane(id)
                    if (state.path.isEmpty()) continue
                    val here = landed.filter {
                        finishedTransferTouches(
                            record = it,
                            isLocal = state.isLocal,
                            path = state.path,
                            host = state.site?.host,
                            port = state.site?.port,
                            user = state.site?.user,
                        )
                    }
                    if (here.isEmpty()) continue
                    // Light the uploaded file on the server side, where the row
                    // name is exactly the file's name. A download lands through
                    // the storage framework under a name the folder, not the
                    // transfer, decides, so that side is refreshed but not
                    // flagged -- a wrong flag would be worse than none.
                    if (!state.isLocal) {
                        here.lastOrNull()?.let { spotlight(id, FilePath.name(it.remotePath)) }
                    }
                    open(id)
                }
            }
        }
    }

    /**
     * Last in the class on purpose, not for tidiness.
     *
     * An init block runs where it is written, and this one assigns to state
     * declared further down -- which, placed at the top, meant writing to a
     * delegate that did not exist yet and crashing the app before its first
     * frame. Anything it touches is therefore already built by the time it
     * runs.
     */
    init {
        restorePanes()
        watchFinishedTransfers()
    }

    private companion object {
        /** The slot the phone's own folder is remembered in, per pane. */
        const val LOCAL_SOURCE_KEY = "local"

        /** How many whole image files the band decoder keeps around at once. */
        const val IMAGE_BYTE_CACHE = 4
    }
}
