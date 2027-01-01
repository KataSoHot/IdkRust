package com.shorts.rustplayer

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.math.ln

data class UiState(
    val hasPermission: Boolean = false,
    val isScanning: Boolean = false,
    val isInShortsMode: Boolean = false,
    val hubTab: HubTab = HubTab.LIBRARY,
    val activeTab: AppTab = AppTab.FOR_YOU,
    val librarySection: LibrarySection = LibrarySection.HISTORY,
    val isUiHidden: Boolean = false,
    val feeds: Map<AppTab, TabFeedState> = mapOf(
        AppTab.FOR_YOU to TabFeedState(),
        AppTab.LIKES to TabFeedState(),
        AppTab.FAVORITES to TabFeedState()
    ),
    val libraryHistory: List<VideoItem> = emptyList(),
    val libraryLikes: List<VideoItem> = emptyList(),
    val libraryFavorites: List<VideoItem> = emptyList(),
    val libraryHidden: List<VideoItem> = emptyList(),
    val folders: List<FolderInfo> = emptyList(),
    val stats: LibraryStats = LibraryStats(),
    val settings: FilterSettings = FilterSettings(),
    val refreshRateHz: Float = 120f,
    val thermalStatusLabel: String = "Normal",
    val snackbar: SnackbarEvent? = null
) {
    val activeFeed: TabFeedState
        get() = feeds[activeTab] ?: TabFeedState()
}

class ShortsViewModel(application: Application) : AndroidViewModel(application) {

    private val prefs = application.getSharedPreferences("rustshorts_prefs", Context.MODE_PRIVATE)
    val playerPool = PlayerPool(application)

    private val _uiState = MutableStateFlow(
        UiState(settings = loadSavedSettings())
    )
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    private val sessionSeed = System.nanoTime() xor System.currentTimeMillis()
    private var forYouSeed = sessionSeed
    private var historySeed = (sessionSeed xor 1013904223L) * -4658895280553007687L
    private var likesSeed = (sessionSeed xor 2246822519L) * -7723592293110705685L
    private var favoritesSeed = (sessionSeed xor 3266489917L) * 1315423911L
    private val sessionPositions = java.util.concurrent.ConcurrentHashMap<Pair<AppTab, String>, Long>()
    private fun mixHash(seed: Long, filePath: String): Long {
        var x = seed
        for (c in filePath) x = (x * 1315423911L) xor c.code.toLong()
        x = (x xor (x ushr 30)) * -4658895280553007687L
        x = (x xor (x ushr 27)) * -7723592293110705685L
        return x xor (x ushr 31)
    }
    private fun sessionShuffle(list: List<VideoItem>, seed: Long = sessionSeed): List<VideoItem> =
        list.sortedBy { v -> mixHash(seed, v.filePath) }
    private fun smartShuffle(list: List<VideoItem>, seed: Long): List<VideoItem> {
        val nowMs = System.currentTimeMillis()
        return list.map { v ->
            val x = mixHash(seed, v.filePath)
            val u = ((x ushr 12) + 1L).toDouble() / ((1L shl 52) + 1L).toDouble()
            val recency = when {
                !v.watched && v.lastWatchedAt <= 0L -> 1.0
                v.lastWatchedAt <= 0L -> 0.5
                else -> {
                    val hrs = (nowMs - v.lastWatchedAt).coerceAtLeast(0L) / 3_600_000.0
                    when {
                        hrs < 24.0 -> 0.08
                        hrs < 168.0 -> 0.25
                        hrs < 720.0 -> 0.55
                        else -> 0.85
                    }
                }
            }
            val freq = 1.0 / (1.0 + 0.15 * (v.watchCount - 1L).coerceIn(0L, 10L))
            v to (-ln(u) / (recency * freq).coerceAtLeast(0.01))
        }.sortedBy { it.second }.map { it.first }
    }
    private fun filterByFolders(list: List<VideoItem>, folders: Set<String>): List<VideoItem> =
        if (folders.isEmpty()) list else list.filter { it.folder in folders }
    private fun computeResumePos(tab: AppTab, video: VideoItem?): Long {
        if (video == null) return 0L
        val savedPos = sessionPositions[tab to video.filePath] ?: video.lastPositionMs
        return if (
            savedPos > 1500L &&
            video.durationMs > 3000L &&
            savedPos < (video.durationMs - 1500L)
        ) {
            savedPos
        } else 0L
    }
    private fun persistPlaybackPosition(filePath: String, positionMs: Long) {
        val safePos = positionMs.coerceAtLeast(0L)
        viewModelScope.launch(Dispatchers.IO) {
            if (dbReady) {
                RustBridge.setPosition(filePath, safePos)
            }
        }
    }
    @Volatile private var dbReady = false
    private var lastActivatedKey: Pair<AppTab, String>? = null
    private var progressPollerJob: Job? = null
    private var watchedTimerJob: Job? = null
    private var deferredPreloadJob: Job? = null
    private data class SavedFeedAnchor(val filePath: String, val positionMs: Long, val userPaused: Boolean)
    private val feedLoadJobs = HashMap<AppTab, Job>()
    private val appendJobs = HashMap<AppTab, MutableList<Job>>()
    private val tabAppendEpoch = HashMap<AppTab, Long>()
    private val savedAnchorByTab = HashMap<AppTab, SavedFeedAnchor>()
    private val unfilteredFeedSnapshots = HashMap<AppTab, TabFeedState>()
    private var unfilteredForYouSortMode: SortMode? = null

    private fun cancelAppends(tab: AppTab? = null) {
        if (tab == null) {
            for (t in AppTab.entries) tabAppendEpoch[t] = (tabAppendEpoch[t] ?: 0L) + 1L
            appendJobs.values.forEach { list -> list.forEach { it.cancel() } }
            appendJobs.clear()
        } else {
            tabAppendEpoch[tab] = (tabAppendEpoch[tab] ?: 0L) + 1L
            appendJobs.remove(tab)?.forEach { it.cancel() }
        }
    }

    init {
        playerPool.onExternalPause = { path -> onExternalPause(path) }
        startProgressPoller()
    }

    private fun loadSavedSettings(): FilterSettings {
        return FilterSettings(
            portraitOnly = prefs.getBoolean("portrait_only", true),
            maxDurationMs = prefs.getLong("max_duration_ms", 180_000L),
            unwatchedOnly = prefs.getBoolean("unwatched_only", false),
            selectedFolders = prefs.getStringSet("selected_folders", null)?.toSet()
                ?: prefs.getString("selected_folder", null)?.let { setOf(it) }
                ?: emptySet(),
            sortMode = SortMode.fromKey(prefs.getString("sort_mode", SortMode.RANDOM.key)),
            playbackSpeed = prefs.getFloat("playback_speed", 1.0f),
            fillScreen = prefs.getBoolean("fill_screen_default", false),
            showDebugHud = prefs.getBoolean("show_debug_hud", false)
        )
    }

    private fun saveSettings(s: FilterSettings) {
        prefs.edit()
            .putBoolean("portrait_only", s.portraitOnly)
            .putLong("max_duration_ms", s.maxDurationMs)
            .putBoolean("unwatched_only", s.unwatchedOnly)
            .putStringSet("selected_folders", s.selectedFolders)
            .remove("selected_folder")
            .putString("sort_mode", s.sortMode.key)
            .putFloat("playback_speed", s.playbackSpeed)
            .putBoolean("fill_screen_default", s.fillScreen)
            .putBoolean("show_debug_hud", s.showDebugHud)
            .apply()
    }

    fun updateDisplayTelemetry(refreshHz: Float, thermalLabel: String) {
        _uiState.update { it.copy(refreshRateHz = refreshHz, thermalStatusLabel = thermalLabel) }
    }

    fun toggleUiHidden() {
        _uiState.update { it.copy(isUiHidden = !it.isUiHidden) }
    }

    fun onPermissionResult(granted: Boolean) {
        _uiState.update { it.copy(hasPermission = granted) }
        if (granted) {
            initializeAndScan()
        }
    }

    fun initializeAndScan(forceRescan: Boolean = false) {
        if (_uiState.value.isScanning) return
        viewModelScope.launch {
            _uiState.update { it.copy(isScanning = true) }
            withContext(Dispatchers.IO) {
                if (!dbReady) {
                    val dbFile = File(getApplication<Application>().filesDir, "rustshorts.db")
                    dbReady = RustBridge.initDb(dbFile.absolutePath)
                }
                val scanned = MediaScanner.scanDeviceVideos(getApplication())
                if (scanned.isNotEmpty()) {
                    RustBridge.syncVideos(scanned)
                }
            }
            refreshMetaAndLibrary()
            val currentForYou = _uiState.value.feeds[AppTab.FOR_YOU]
            if (currentForYou == null || !currentForYou.isLoaded || currentForYou.videos.isEmpty()) {
                loadTabFeed(AppTab.FOR_YOU, resetPosition = false)
            } else if (forceRescan) {
                // Keep existing feed order & current video; append newly indexed videos to the tail.
                mergeNewVideosIntoLoadedFeeds()
            }
            _uiState.update { it.copy(isScanning = false) }
        }
    }

    private suspend fun mergeNewVideosIntoLoadedFeeds() {
        val st = _uiState.value
        val s = st.settings
        val loadedTabs = listOf(AppTab.FOR_YOU, AppTab.LIKES, AppTab.FAVORITES)
            .filter { st.feeds[it]?.isLoaded == true }
        if (loadedTabs.isEmpty()) return

        val fetchedByTab = withContext(Dispatchers.IO) {
            loadedTabs.associateWith { tab ->
                val raw = RustBridge.queryFeed(
                    feedType = tab.feedKey,
                    folders = if (tab == AppTab.FOR_YOU) s.selectedFolders else emptySet(),
                    sortMode = if (tab == AppTab.FOR_YOU && s.sortMode == SortMode.RANDOM) SortMode.NEWEST else if (tab == AppTab.FOR_YOU) s.sortMode else SortMode.NEWEST,
                    unwatchedOnly = if (tab == AppTab.FOR_YOU) s.unwatchedOnly else false,
                    portraitOnly = if (tab == AppTab.FOR_YOU) s.portraitOnly else false,
                    maxDurationMs = if (tab == AppTab.FOR_YOU) s.maxDurationMs else 0L
                )
                if (tab == AppTab.FOR_YOU) raw else filterByFolders(raw, s.selectedFolders)
            }
        }

        _uiState.update { state ->
            val patched = state.feeds.toMutableMap()
            for (tab in loadedTabs) {
                val cur = patched[tab] ?: continue
                val latest = fetchedByTab[tab] ?: continue
                val latestByPath = latest.associateBy { it.filePath }
                val kept = cur.videos.mapNotNull { latestByPath[it.filePath] }
                val keptPaths = kept.mapTo(HashSet()) { it.filePath }
                val added = latest.filter { it.filePath !in keptPaths }
                if (added.isEmpty() && kept.size == cur.videos.size) continue
                val currentPath = cur.currentVideo?.filePath
                val newList = kept + added
                val newIdx = if (currentPath != null) {
                    val idx = newList.indexOfFirst { it.filePath == currentPath }
                    if (idx >= 0) idx else cur.currentIndex.coerceIn(0, (newList.size - 1).coerceAtLeast(0))
                } else 0
                patched[tab] = cur.copy(
                    videos = newList,
                    currentIndex = newIdx,
                    generation = if (newList.size != cur.videos.size) cur.generation + 1 else cur.generation
                )
            }
            state.copy(feeds = patched)
        }
    }

    private suspend fun refreshMetaAndLibrary() {
        val s = _uiState.value.settings
        val (folders, stats, history, likes, favs, hidden) = withContext(Dispatchers.IO) {
            val f = RustBridge.getFolders(s.portraitOnly, s.maxDurationMs)
            val st = RustBridge.getStats(s.maxDurationMs)
            val h = sessionShuffle(filterByFolders(RustBridge.queryFeed(feedType = "history", sortMode = SortMode.NEWEST, portraitOnly = false, maxDurationMs = 0L), s.selectedFolders), historySeed)
            val l = sessionShuffle(filterByFolders(RustBridge.queryFeed(feedType = "likes", sortMode = SortMode.NEWEST, portraitOnly = false, maxDurationMs = 0L), s.selectedFolders), likesSeed)
            val fv = sessionShuffle(filterByFolders(RustBridge.queryFeed(feedType = "favorites", sortMode = SortMode.NEWEST, portraitOnly = false, maxDurationMs = 0L), s.selectedFolders), favoritesSeed)
            val hd = RustBridge.queryFeed(feedType = "hidden", portraitOnly = false, maxDurationMs = 0L)
            Tuple6(f, st, h, l, fv, hd)
        }
        _uiState.update {
            it.copy(
                folders = folders,
                stats = stats,
                libraryHistory = history,
                libraryLikes = likes,
                libraryFavorites = favs,
                libraryHidden = hidden
            )
        }
    }

    private data class Tuple6<A, B, C, D, E, F>(
        val a: A, val b: B, val c: C, val d: D, val e: E, val f: F
    )

    private fun loadTabFeed(
        tab: AppTab,
        resetPosition: Boolean = false,
        jumpToPath: String? = null,
        customSortOverride: SortMode? = null
    ) {
        if (tab == AppTab.LIBRARY) return
        if (resetPosition || jumpToPath != null) savedAnchorByTab.remove(tab)
        val anchorSnapshot = if (!resetPosition && jumpToPath == null) savedAnchorByTab[tab] else null
        cancelAppends(tab)
        feedLoadJobs[tab]?.cancel()
        feedLoadJobs[tab] = viewModelScope.launch {
            val s = _uiState.value.settings
            val sortToUse = customSortOverride ?: when (tab) {
                AppTab.FOR_YOU -> s.sortMode
                AppTab.LIKES, AppTab.FAVORITES -> SortMode.NEWEST
                AppTab.LIBRARY -> SortMode.NEWEST
            }
            val list = withContext(Dispatchers.IO) {
                val raw = RustBridge.queryFeed(
                    feedType = tab.feedKey,
                    folders = if (tab == AppTab.FOR_YOU) s.selectedFolders else emptySet(),
                    sortMode = if (tab == AppTab.FOR_YOU && sortToUse == SortMode.RANDOM) SortMode.NEWEST else sortToUse,
                    unwatchedOnly = if (tab == AppTab.FOR_YOU) s.unwatchedOnly else false,
                    portraitOnly = if (tab == AppTab.FOR_YOU) s.portraitOnly else false,
                    maxDurationMs = if (tab == AppTab.FOR_YOU) s.maxDurationMs else 0L
                )
                when {
                    tab == AppTab.LIKES -> smartShuffle(filterByFolders(raw, s.selectedFolders), likesSeed)
                    tab == AppTab.FAVORITES -> smartShuffle(filterByFolders(raw, s.selectedFolders), favoritesSeed)
                    tab == AppTab.FOR_YOU && sortToUse == SortMode.RANDOM -> smartShuffle(raw, forYouSeed)
                    else -> raw
                }
            }

            var consumedAnchor: SavedFeedAnchor? = null
            _uiState.update { state ->
                consumedAnchor = null
                val prev = state.feeds[tab] ?: TabFeedState()
                val startFresh = resetPosition || jumpToPath != null || !prev.isLoaded
                val anchorIdx = if (anchorSnapshot != null && !startFresh) list.indexOfFirst { it.filePath == anchorSnapshot.filePath } else -1
                val prevIdx = if (!startFresh && prev.currentVideo != null) list.indexOfFirst { it.filePath == prev.currentVideo?.filePath } else -1
                val moveAnchorToTop = anchorIdx >= 0 && anchorSnapshot != null && !startFresh
                val finalList = if (moveAnchorToTop && anchorIdx > 0) {
                    ArrayList<VideoItem>(list.size).apply {
                        add(list[anchorIdx])
                        for (i in list.indices) if (i != anchorIdx) add(list[i])
                    }
                } else list
                val (targetIndex, restoredPosMs, restoredPaused) = when {
                    jumpToPath != null -> Triple(finalList.indexOfFirst { it.filePath == jumpToPath }.coerceAtLeast(0), 0L, false)
                    moveAnchorToTop && anchorSnapshot != null -> {
                        consumedAnchor = anchorSnapshot
                        Triple(0, anchorSnapshot.positionMs, anchorSnapshot.userPaused)
                    }
                    prevIdx >= 0 -> Triple(prevIdx, prev.savedPositionMs, prev.userPaused)
                    else -> Triple(0, computeResumePos(tab, finalList.firstOrNull()), false)
                }
                val updated = prev.copy(
                    videos = finalList,
                    currentIndex = targetIndex,
                    savedPositionMs = if (resetPosition || jumpToPath != null) 0L else restoredPosMs,
                    userPaused = if (startFresh) false else restoredPaused,
                    isLoaded = true,
                    generation = prev.generation + 1
                )
                state.copy(feeds = state.feeds + (tab to updated))
            }
            if (anchorSnapshot != null && savedAnchorByTab[tab] === anchorSnapshot) savedAnchorByTab.remove(tab)

            if (_uiState.value.isInShortsMode && _uiState.value.activeTab == tab) {
                activateActiveTabVideo(forceSeek = true)
            }
        }
    }

    private fun appendFoldersToFeedTail(
        tab: AppTab,
        addedFolders: Set<String>,
        expectedSettings: FilterSettings
    ) {
        if (tab == AppTab.LIBRARY || addedFolders.isEmpty()) return
        val expectedEpoch = tabAppendEpoch[tab] ?: 0L
        val job = viewModelScope.launch {
            try {
                val newItems = withContext(Dispatchers.IO) {
                    val raw = RustBridge.queryFeed(
                        feedType = tab.feedKey,
                        folders = if (tab == AppTab.FOR_YOU) addedFolders else emptySet(),
                        sortMode = if (tab == AppTab.FOR_YOU && expectedSettings.sortMode == SortMode.RANDOM) SortMode.NEWEST else if (tab == AppTab.FOR_YOU) expectedSettings.sortMode else SortMode.NEWEST,
                        unwatchedOnly = if (tab == AppTab.FOR_YOU) expectedSettings.unwatchedOnly else false,
                        portraitOnly = if (tab == AppTab.FOR_YOU) expectedSettings.portraitOnly else false,
                        maxDurationMs = if (tab == AppTab.FOR_YOU) expectedSettings.maxDurationMs else 0L
                    )
                    if (tab == AppTab.FOR_YOU) raw else filterByFolders(raw, addedFolders)
                }
                if (newItems.isEmpty()) return@launch
                var didAppend = false
                var becameNonEmpty = false
                _uiState.update { state ->
                    didAppend = false
                    becameNonEmpty = false
                    val activeSettings = state.settings
                    if (
                        (tabAppendEpoch[tab] ?: 0L) != expectedEpoch ||
                        activeSettings.selectedFolders.isEmpty() ||
                        activeSettings.sortMode != expectedSettings.sortMode ||
                        activeSettings.portraitOnly != expectedSettings.portraitOnly ||
                        activeSettings.maxDurationMs != expectedSettings.maxDurationMs ||
                        activeSettings.unwatchedOnly != expectedSettings.unwatchedOnly
                    ) return@update state
                    val cur = state.feeds[tab] ?: return@update state
                    if (!cur.isLoaded) return@update state
                    val activeSelected = activeSettings.selectedFolders
                    val wasEmpty = cur.videos.isEmpty()
                    val prefix = if (wasEmpty) emptyList() else cur.videos.subList(0, cur.currentIndex.coerceIn(0, cur.videos.lastIndex) + 1)
                    val prefixPaths = prefix.mapTo(HashSet()) { it.filePath }
                    val existingTail = if (wasEmpty) emptyList() else cur.videos.subList(prefix.size, cur.videos.size)
                    val existingTailPaths = existingTail.mapTo(HashSet()) { it.filePath }
                    val uniqueAdded = newItems.filter {
                        it.folder in activeSelected &&
                            it.filePath !in prefixPaths &&
                            it.filePath !in existingTailPaths
                    }
                    if (uniqueAdded.isEmpty()) return@update state
                    val combinedTail = existingTail + uniqueAdded
                    val sortedTail = when {
                        tab == AppTab.LIKES -> smartShuffle(combinedTail, likesSeed)
                        tab == AppTab.FAVORITES -> smartShuffle(combinedTail, favoritesSeed)
                        expectedSettings.sortMode == SortMode.RANDOM -> smartShuffle(combinedTail, forYouSeed)
                        expectedSettings.sortMode == SortMode.NEWEST -> combinedTail.sortedWith(compareByDescending<VideoItem> { it.dateAdded }.thenBy { it.filePath })
                        expectedSettings.sortMode == SortMode.OLDEST -> combinedTail.sortedWith(compareBy<VideoItem> { it.dateAdded }.thenBy { it.filePath })
                        expectedSettings.sortMode == SortMode.SHORTEST -> combinedTail.sortedWith(compareBy<VideoItem> { it.durationMs }.thenBy { it.filePath })
                        expectedSettings.sortMode == SortMode.LONGEST -> combinedTail.sortedWith(compareByDescending<VideoItem> { it.durationMs }.thenBy { it.filePath })
                        else -> combinedTail
                    }
                    didAppend = true
                    becameNonEmpty = wasEmpty
                    val updatedFeed = if (wasEmpty) {
                        cur.copy(videos = sortedTail, currentIndex = 0, savedPositionMs = 0L, userPaused = false, generation = cur.generation + 1)
                    } else {
                        cur.copy(videos = prefix + sortedTail)
                    }
                    state.copy(feeds = state.feeds + (tab to updatedFeed))
                }
                if (didAppend && _uiState.value.isInShortsMode && _uiState.value.activeTab == tab) {
                    if (becameNonEmpty) {
                        lastActivatedKey = null
                        activateActiveTabVideo(forceSeek = true)
                    } else {
                        activateActiveTabVideo(forceSeek = false, preloadNeighbors = true)
                    }
                }
            } finally {
                val self = coroutineContext[Job]
                if (self != null) appendJobs[tab]?.remove(self)
            }
        }
        if (!job.isCompleted) appendJobs.getOrPut(tab) { mutableListOf() }.add(job)
    }

    fun selectHubTab(tab: HubTab) {
        val state = _uiState.value
        if (state.isInShortsMode && state.activeTab != AppTab.LIBRARY) {
            saveCurrentPlaybackPosition(state.activeTab)
        }
        playerPool.pauseAll()
        watchedTimerJob?.cancel()
        deferredPreloadJob?.cancel()
        lastActivatedKey = null

        _uiState.update {
            it.copy(
                isInShortsMode = false,
                hubTab = tab,
                isUiHidden = false
            )
        }
        viewModelScope.launch { refreshMetaAndLibrary() }
    }

    fun enterShortsMode(tab: AppTab? = null) {
        val state = _uiState.value
        val targetTab = tab ?: if (state.activeTab == AppTab.LIBRARY) AppTab.FOR_YOU else state.activeTab
        _uiState.update {
            it.copy(
                isInShortsMode = true,
                activeTab = targetTab,
                isUiHidden = false
            )
        }
        if (targetTab == AppTab.LIBRARY) {
            viewModelScope.launch { refreshMetaAndLibrary() }
            return
        }
        val targetFeed = _uiState.value.feeds[targetTab]
        if (targetFeed == null || !targetFeed.isLoaded || targetFeed.videos.isEmpty()) {
            loadTabFeed(targetTab, resetPosition = false)
        } else {
            lastActivatedKey = null
            activateActiveTabVideo(forceSeek = true)
        }
    }

    fun exitShortsMode() {
        val state = _uiState.value
        if (!state.isInShortsMode) return
        if (state.activeTab != AppTab.LIBRARY) {
            saveCurrentPlaybackPosition(state.activeTab)
        }
        playerPool.pauseAll()
        watchedTimerJob?.cancel()
        deferredPreloadJob?.cancel()
        lastActivatedKey = null

        _uiState.update {
            it.copy(
                isInShortsMode = false,
                isUiHidden = false
            )
        }
        viewModelScope.launch { refreshMetaAndLibrary() }
    }

    fun openSettingsFromShorts() {
        selectHubTab(HubTab.SETTINGS)
    }

    fun selectTab(newTab: AppTab) {
        val prevTab = _uiState.value.activeTab
        if (prevTab == newTab) return

        if (prevTab != AppTab.LIBRARY) {
            saveCurrentPlaybackPosition(prevTab)
        }
        playerPool.pauseAll()
        watchedTimerJob?.cancel()
        lastActivatedKey = null

        _uiState.update {
            it.copy(
                activeTab = newTab,
                isUiHidden = if (newTab == AppTab.LIBRARY) false else it.isUiHidden
            )
        }

        if (newTab == AppTab.LIBRARY) {
            viewModelScope.launch { refreshMetaAndLibrary() }
            return
        }

        val targetFeed = _uiState.value.feeds[newTab]
        if (targetFeed == null || !targetFeed.isLoaded || targetFeed.videos.isEmpty()) {
            loadTabFeed(newTab, resetPosition = false)
        } else {
            activateActiveTabVideo(forceSeek = true)
        }
    }

    fun selectLibrarySection(section: LibrarySection) {
        _uiState.update { it.copy(librarySection = section) }
        viewModelScope.launch { refreshMetaAndLibrary() }
    }

    /**
     * Jumps from a Library thumbnail grid straight into playback.
     * Opening from History preserves your existing shuffled For You queue instead of overwriting it.
     */
    fun openVideoFromLibrary(section: LibrarySection, filePath: String) {
        if (section == LibrarySection.HISTORY) {
            cancelAppends(AppTab.FOR_YOU)
            savedAnchorByTab.remove(AppTab.FOR_YOU)
            val selected = _uiState.value.libraryHistory.firstOrNull { it.filePath == filePath } ?: return
            _uiState.update { state ->
                val prevForYou = state.feeds[AppTab.FOR_YOU] ?: TabFeedState()
                val curIdx = prevForYou.currentIndex.coerceIn(0, (prevForYou.videos.size - 1).coerceAtLeast(0))
                val existingIdx = prevForYou.videos.indexOfFirst { it.filePath == filePath }
                val (newList, newIdx) = if (prevForYou.videos.isEmpty()) {
                    state.libraryHistory to state.libraryHistory.indexOfFirst { it.filePath == filePath }.coerceAtLeast(0)
                } else if (existingIdx == curIdx) {
                    prevForYou.videos to curIdx
                } else {
                    val m = prevForYou.videos.toMutableList()
                    var adj = curIdx
                    if (existingIdx >= 0) {
                        m.removeAt(existingIdx)
                        if (existingIdx < adj) adj -= 1
                    }
                    val pos = (adj + 1).coerceIn(0, m.size)
                    m.add(pos, selected)
                    m to pos
                }
                val updated = prevForYou.copy(
                    videos = newList,
                    currentIndex = newIdx,
                    savedPositionMs = 0L,
                    userPaused = false,
                    isLoaded = true,
                    generation = prevForYou.generation + 1
                )
                state.copy(
                    isInShortsMode = true,
                    activeTab = AppTab.FOR_YOU,
                    isUiHidden = false,
                    feeds = state.feeds + (AppTab.FOR_YOU to updated)
                )
            }
            lastActivatedKey = null
            activateActiveTabVideo(forceSeek = true, preloadNeighbors = false)
            return
        }

        val targetTab = when (section) {
            LibrarySection.LIKES -> AppTab.LIKES
            LibrarySection.FAVORITES -> AppTab.FAVORITES
            else -> AppTab.FOR_YOU
        }
        val sourceList = when (section) {
            LibrarySection.LIKES -> _uiState.value.libraryLikes
            LibrarySection.FAVORITES -> _uiState.value.libraryFavorites
            else -> emptyList()
        }
        if (sourceList.isEmpty()) return
        cancelAppends(targetTab)
        savedAnchorByTab.remove(targetTab)

        val idx = sourceList.indexOfFirst { it.filePath == filePath }.coerceAtLeast(0)
        _uiState.update { state ->
            val prev = state.feeds[targetTab] ?: TabFeedState()
            val updated = prev.copy(
                videos = sourceList,
                currentIndex = idx,
                savedPositionMs = 0L,
                userPaused = false,
                isLoaded = true,
                generation = prev.generation + 1
            )
            state.copy(
                isInShortsMode = true,
                activeTab = targetTab,
                isUiHidden = false,
                feeds = state.feeds + (targetTab to updated)
            )
        }
        lastActivatedKey = null
        activateActiveTabVideo(forceSeek = true, preloadNeighbors = false)
    }

    fun onPageSettled(tab: AppTab, pageIndex: Int) {
        if (tab != _uiState.value.activeTab) return
        val feed = _uiState.value.feeds[tab] ?: return
        val targetVideo = feed.videos.getOrNull(pageIndex) ?: return

        val prevVideo = feed.currentVideo
        if (prevVideo != null && prevVideo.filePath != targetVideo.filePath) {
            val prevPos = playerPool.getCurrentPosition(prevVideo.filePath)
            sessionPositions[tab to prevVideo.filePath] = prevPos
            patchVideoInAllFeeds(prevVideo.filePath) { it.copy(lastPositionMs = prevPos) }
            persistPlaybackPosition(prevVideo.filePath, prevPos)
        }

        val pageChanged = (feed.currentIndex != pageIndex)
        if (pageChanged) {
            savedAnchorByTab.remove(tab)
            _uiState.update { state ->
                val cur = state.feeds[tab] ?: return@update state
                val latestTarget = cur.videos.getOrNull(pageIndex) ?: targetVideo
                val resumePos = computeResumePos(tab, latestTarget)
                val updated = cur.copy(
                    currentIndex = pageIndex,
                    savedPositionMs = resumePos,
                    userPaused = false
                )
                state.copy(feeds = state.feeds + (tab to updated))
            }
        }

        if (lastActivatedKey != (tab to targetVideo.filePath)) {
            activateActiveTabVideo(forceSeek = pageChanged)
        }
    }

    private fun activateActiveTabVideo(forceSeek: Boolean, preloadNeighbors: Boolean = true) {
        deferredPreloadJob?.cancel()
        val state = _uiState.value
        val tab = state.activeTab
        if (!state.isInShortsMode || tab == AppTab.LIBRARY) {
            playerPool.pauseAll()
            return
        }
        val feed = state.feeds[tab] ?: return
        val current = feed.currentVideo ?: run {
            playerPool.pauseAll()
            return
        }
        val prev = if (preloadNeighbors) feed.videos.getOrNull(feed.currentIndex - 1) else null
        val next = if (preloadNeighbors) feed.videos.getOrNull(feed.currentIndex + 1) else null

        lastActivatedKey = tab to current.filePath

        playerPool.prepareWindow(
            prev = prev,
            current = current,
            next = next,
            startPositionMs = feed.savedPositionMs,
            shouldPlay = !feed.userPaused,
            speed = state.settings.playbackSpeed,
            forceSeekCurrent = forceSeek
        )

        scheduleWatchedMarkIfPlaying(current.filePath, !feed.userPaused)

        if (!preloadNeighbors) {
            val expectedPath = current.filePath
            deferredPreloadJob = viewModelScope.launch {
                withTimeoutOrNull(800L) {
                    playerPool.firstFramePaths.first { expectedPath in it }
                }
                val st = _uiState.value
                if (st.isInShortsMode && st.activeTab == tab && st.feeds[tab]?.currentVideo?.filePath == expectedPath) {
                    activateActiveTabVideo(forceSeek = false, preloadNeighbors = true)
                }
            }
        }
    }

    fun setPaused(paused: Boolean) {
        val tab = _uiState.value.activeTab
        if (tab == AppTab.LIBRARY) return
        val feed = _uiState.value.feeds[tab] ?: return
        val current = feed.currentVideo ?: return

        val pos = playerPool.getCurrentPosition(current.filePath)
        _uiState.update { state ->
            val cur = state.feeds[tab] ?: return@update state
            state.copy(
                feeds = state.feeds + (tab to cur.copy(userPaused = paused, savedPositionMs = pos))
            )
        }

        playerPool.setPlayWhenReady(current.filePath, !paused)
        if (paused) {
            watchedTimerJob?.cancel()
            sessionPositions[tab to current.filePath] = pos
            patchVideoInAllFeeds(current.filePath) { it.copy(lastPositionMs = pos) }
            persistPlaybackPosition(current.filePath, pos)
        } else {
            scheduleWatchedMarkIfPlaying(current.filePath, true)
        }
    }

    fun seekActiveVideo(positionMs: Long) {
        val current = _uiState.value.activeFeed.currentVideo ?: return
        playerPool.seekTo(current.filePath, positionMs)
        val tab = _uiState.value.activeTab
        _uiState.update { state ->
            val cur = state.feeds[tab] ?: return@update state
            state.copy(feeds = state.feeds + (tab to cur.copy(savedPositionMs = positionMs)))
        }
    }

    fun toggleLike(filePath: String, forceLikeOnly: Boolean = false) {
        val existing = findVideoAnywhere(filePath) ?: return
        val newLiked = if (forceLikeOnly) true else !existing.liked
        if (existing.liked == newLiked) return

        patchVideoInAllFeeds(filePath) { it.copy(liked = newLiked) }
        syncSnapshotMembership(AppTab.LIKES, existing.copy(liked = newLiked), newLiked)

        // Keep inactive LIKES tab cleanly synced on both like AND unlike
        if (_uiState.value.activeTab != AppTab.LIKES) {
            _uiState.update { state ->
                val likesFeed = state.feeds[AppTab.LIKES]
                if (likesFeed != null && likesFeed.isLoaded) {
                    if (newLiked && likesFeed.videos.none { it.filePath == filePath }) {
                        val item = existing.copy(liked = true)
                        val newList = listOf(item) + likesFeed.videos
                        val newIdx = if (likesFeed.videos.isEmpty()) 0 else (likesFeed.currentIndex + 1).coerceAtMost(newList.lastIndex)
                        state.copy(
                            feeds = state.feeds + (
                                AppTab.LIKES to likesFeed.copy(
                                    videos = newList,
                                    currentIndex = newIdx,
                                    generation = likesFeed.generation + 1
                                )
                            )
                        )
                    } else if (!newLiked) {
                        val idx = likesFeed.videos.indexOfFirst { it.filePath == filePath }
                        if (idx >= 0) {
                            val newList = likesFeed.videos.filterNot { it.filePath == filePath }
                            val newIdx = when {
                                newList.isEmpty() -> 0
                                idx < likesFeed.currentIndex -> (likesFeed.currentIndex - 1).coerceAtLeast(0)
                                else -> likesFeed.currentIndex.coerceAtMost(newList.lastIndex)
                            }
                            state.copy(
                                feeds = state.feeds + (
                                    AppTab.LIKES to likesFeed.copy(
                                        videos = newList,
                                        currentIndex = newIdx,
                                        generation = likesFeed.generation + 1
                                    )
                                )
                            )
                        } else state
                    } else state
                } else state
            }
        }

        viewModelScope.launch(Dispatchers.IO) {
            RustBridge.setLiked(filePath, newLiked)
            refreshMetaAndLibrary()
        }
    }

    fun toggleFavorite(filePath: String, forceFavoriteOnly: Boolean = false) {
        val existing = findVideoAnywhere(filePath) ?: return
        val newFav = if (forceFavoriteOnly) true else !existing.favorited
        if (existing.favorited == newFav) return

        patchVideoInAllFeeds(filePath) { it.copy(favorited = newFav) }
        syncSnapshotMembership(AppTab.FAVORITES, existing.copy(favorited = newFav), newFav)

        if (_uiState.value.activeTab != AppTab.FAVORITES) {
            _uiState.update { state ->
                val favFeed = state.feeds[AppTab.FAVORITES]
                if (favFeed != null && favFeed.isLoaded) {
                    if (newFav && favFeed.videos.none { it.filePath == filePath }) {
                        val item = existing.copy(favorited = true)
                        val newList = listOf(item) + favFeed.videos
                        val newIdx = if (favFeed.videos.isEmpty()) 0 else (favFeed.currentIndex + 1).coerceAtMost(newList.lastIndex)
                        state.copy(
                            feeds = state.feeds + (
                                AppTab.FAVORITES to favFeed.copy(
                                    videos = newList,
                                    currentIndex = newIdx,
                                    generation = favFeed.generation + 1
                                )
                            )
                        )
                    } else if (!newFav) {
                        val idx = favFeed.videos.indexOfFirst { it.filePath == filePath }
                        if (idx >= 0) {
                            val newList = favFeed.videos.filterNot { it.filePath == filePath }
                            val newIdx = when {
                                newList.isEmpty() -> 0
                                idx < favFeed.currentIndex -> (favFeed.currentIndex - 1).coerceAtLeast(0)
                                else -> favFeed.currentIndex.coerceAtMost(newList.lastIndex)
                            }
                            state.copy(
                                feeds = state.feeds + (
                                    AppTab.FAVORITES to favFeed.copy(
                                        videos = newList,
                                        currentIndex = newIdx,
                                        generation = favFeed.generation + 1
                                    )
                                )
                            )
                        } else state
                    } else state
                } else state
            }
        }

        viewModelScope.launch(Dispatchers.IO) {
            RustBridge.setFavorited(filePath, newFav)
            refreshMetaAndLibrary()
        }
    }

    fun hideVideo(filePath: String) {
        savedAnchorByTab.values.removeAll { it.filePath == filePath }
        removeVideoFromSnapshots(filePath)
        val tab = _uiState.value.activeTab
        _uiState.update { state ->
            val updatedFeeds = state.feeds.mapValues { (_, f) ->
                val idx = f.videos.indexOfFirst { it.filePath == filePath }
                if (idx < 0) f
                else {
                    val newList = f.videos.filterNot { it.filePath == filePath }
                    val newIdx = when {
                        newList.isEmpty() -> 0
                        idx < f.currentIndex -> (f.currentIndex - 1).coerceAtLeast(0)
                        else -> f.currentIndex.coerceAtMost(newList.lastIndex)
                    }
                    val resetCurrent = newList.isEmpty() || idx == f.currentIndex
                    f.copy(
                        videos = newList,
                        currentIndex = newIdx,
                        savedPositionMs = if (resetCurrent) 0L else f.savedPositionMs,
                        userPaused = if (resetCurrent) false else f.userPaused,
                        generation = f.generation + 1
                    )
                }
            }
            state.copy(
                feeds = updatedFeeds,
                snackbar = SnackbarEvent(
                    id = System.currentTimeMillis(),
                    message = "Video blocked from feeds",
                    undoHideFilePath = filePath
                )
            )
        }

        if (tab != AppTab.LIBRARY) {
            lastActivatedKey = null
            activateActiveTabVideo(forceSeek = true)
        }

        viewModelScope.launch(Dispatchers.IO) {
            RustBridge.setHidden(filePath, true)
            refreshMetaAndLibrary()
        }
    }

    fun onVideoDeleted(filePath: String) {
        savedAnchorByTab.values.removeAll { it.filePath == filePath }
        removeVideoFromSnapshots(filePath)
        for (t in AppTab.entries) sessionPositions.remove(t to filePath)
        val tab = _uiState.value.activeTab
        _uiState.update { st ->
            val feeds = st.feeds.mapValues { (_, f) ->
                val idx = f.videos.indexOfFirst { it.filePath == filePath }
                if (idx < 0) f else {
                    val nl = f.videos.filterNot { it.filePath == filePath }
                    val ni = if (nl.isEmpty()) 0 else if (idx < f.currentIndex) (f.currentIndex - 1).coerceAtLeast(0) else f.currentIndex.coerceAtMost(nl.lastIndex)
                    val resetCurrent = nl.isEmpty() || idx == f.currentIndex
                    f.copy(videos = nl, currentIndex = ni, savedPositionMs = if (resetCurrent) 0L else f.savedPositionMs, userPaused = if (resetCurrent) false else f.userPaused, generation = f.generation + 1)
                }
            }
            st.copy(feeds = feeds, snackbar = SnackbarEvent(id = System.currentTimeMillis(), message = "Video deleted"))
        }
        if (tab != AppTab.LIBRARY) { lastActivatedKey = null; activateActiveTabVideo(forceSeek = true) }
        viewModelScope.launch(Dispatchers.IO) { RustBridge.deleteVideo(filePath); refreshMetaAndLibrary() }
    }

    fun unhideVideo(filePath: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { RustBridge.setHidden(filePath, false) }
            refreshMetaAndLibrary()
            val tabs = buildList {
                add(AppTab.FOR_YOU)
                if (_uiState.value.feeds[AppTab.LIKES]?.isLoaded == true) add(AppTab.LIKES)
                if (_uiState.value.feeds[AppTab.FAVORITES]?.isLoaded == true) add(AppTab.FAVORITES)
            }
            for (tab in tabs) {
                val st = _uiState.value
                val prev = st.feeds[tab]
                val active = st.isInShortsMode && st.activeTab == tab
                val av = prev?.currentVideo
                if (active && prev != null && av != null && av.filePath != filePath) {
                    val s = st.settings
                    val item = withContext(Dispatchers.IO) {
                        val raw = RustBridge.queryFeed(tab.feedKey, if (tab == AppTab.FOR_YOU) s.selectedFolders else emptySet(), SortMode.NEWEST, if (tab == AppTab.FOR_YOU) s.unwatchedOnly else false, if (tab == AppTab.FOR_YOU) s.portraitOnly else false, if (tab == AppTab.FOR_YOU) s.maxDurationMs else 0L)
                        (if (tab == AppTab.FOR_YOU) raw else filterByFolders(raw, s.selectedFolders)).firstOrNull { it.filePath == filePath }
                    }
                    if (item != null) {
                        var inserted = false
                        _uiState.update { state ->
                            inserted = false
                            val cur = state.feeds[tab] ?: return@update state
                            if (cur.videos.any { it.filePath == filePath }) return@update state
                            val pos = (cur.currentIndex + 1).coerceIn(0, cur.videos.size)
                            inserted = true
                            state.copy(feeds = state.feeds + (tab to cur.copy(videos = cur.videos.toMutableList().apply { add(pos, item) })))
                        }
                        if (inserted && _uiState.value.isInShortsMode && _uiState.value.activeTab == tab) activateActiveTabVideo(forceSeek = false, preloadNeighbors = true)
                    }
                } else {
                    if (active) saveCurrentPlaybackPosition(tab)
                    loadTabFeed(tab, resetPosition = false)
                }
            }
            for (tab in unfilteredFeedSnapshots.keys.toList()) {
                val curSnap = unfilteredFeedSnapshots[tab] ?: continue
                if (curSnap.videos.any { it.filePath == filePath }) continue
                val s = _uiState.value.settings
                val item = withContext(Dispatchers.IO) {
                    val raw = RustBridge.queryFeed(
                        tab.feedKey,
                        emptySet(),
                        SortMode.NEWEST,
                        if (tab == AppTab.FOR_YOU) s.unwatchedOnly else false,
                        if (tab == AppTab.FOR_YOU) s.portraitOnly else false,
                        if (tab == AppTab.FOR_YOU) s.maxDurationMs else 0L
                    )
                    raw.firstOrNull { it.filePath == filePath }
                }
                if (item != null) {
                    val latestSnap = unfilteredFeedSnapshots[tab] ?: continue
                    if (latestSnap.videos.none { it.filePath == filePath }) {
                        val pos = (latestSnap.currentIndex + 1).coerceIn(0, latestSnap.videos.size)
                        unfilteredFeedSnapshots[tab] = latestSnap.copy(
                            videos = latestSnap.videos.toMutableList().apply { add(pos, item) }
                        )
                    }
                }
            }
            _uiState.update { it.copy(snackbar = SnackbarEvent(id = System.currentTimeMillis(), message = "Video restored")) }
        }
    }

    fun toggleFolder(folder: String?) {
        updateSettings({ s ->
            if (folder == null) {
                s.copy(selectedFolders = emptySet())
            } else {
                val next = if (folder in s.selectedFolders) {
                    s.selectedFolders - folder
                } else {
                    s.selectedFolders + folder
                }
                s.copy(selectedFolders = next)
            }
        }, reloadForYou = true)
    }

    fun clearActiveFilters() {
        updateSettings(
            { it.copy(selectedFolders = emptySet(), unwatchedOnly = false) },
            reloadForYou = true
        )
    }


    fun exportBackupToUri(uri: android.net.Uri) {
        viewModelScope.launch {
            val countMsg = withContext(Dispatchers.IO) {
                try {
                    val json = RustBridge.exportBackup()
                    val os = getApplication<Application>().contentResolver.openOutputStream(uri)
                        ?: return@withContext "Export failed"
                    os.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                    val n = org.json.JSONArray(json).length()
                    "Exported $n saved videos"
                } catch (e: Exception) {
                    "Export failed: ${e.message ?: "error"}"
                }
            }
            _uiState.update {
                it.copy(snackbar = SnackbarEvent(id = System.currentTimeMillis(), message = countMsg))
            }
        }
    }

    fun importBackupFromUri(uri: android.net.Uri) {
        viewModelScope.launch {
            val imported = withContext(Dispatchers.IO) {
                try {
                    val ins = getApplication<Application>().contentResolver.openInputStream(uri)
                        ?: return@withContext -1
                    val json = ins.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    RustBridge.importBackup(json)
                } catch (_: Exception) {
                    -1
                }
            }
            if (imported >= 0) {
                cancelAppends()
                unfilteredFeedSnapshots.clear()
                unfilteredForYouSortMode = null
                refreshMetaAndLibrary()
                loadTabFeed(AppTab.FOR_YOU, resetPosition = false)
                loadTabFeed(AppTab.LIKES, resetPosition = false)
                loadTabFeed(AppTab.FAVORITES, resetPosition = false)
                _uiState.update {
                    it.copy(snackbar = SnackbarEvent(id = System.currentTimeMillis(), message = "Imported $imported videos"))
                }
            } else {
                _uiState.update {
                    it.copy(snackbar = SnackbarEvent(id = System.currentTimeMillis(), message = "Import failed"))
                }
            }
        }
    }

    fun dismissSnackbar() {
        _uiState.update { it.copy(snackbar = null) }
    }

    fun updateSettings(transform: (FilterSettings) -> FilterSettings, reloadForYou: Boolean) {
        val before = _uiState.value
        val prev = before.settings
        val updated = transform(prev)
        val foldersChanged = updated.selectedFolders != prev.selectedFolders
        val sortChanged = updated.sortMode != prev.sortMode
        val filtersChanged = foldersChanged || updated.portraitOnly != prev.portraitOnly || updated.maxDurationMs != prev.maxDurationMs || updated.unwatchedOnly != prev.unwatchedOnly
        if ((reloadForYou || foldersChanged) && before.isInShortsMode && before.activeTab != AppTab.LIBRARY) {
            saveCurrentPlaybackPosition(before.activeTab)
        }
        val stateNow = _uiState.value
        val otherFiltersChanged = sortChanged ||
            updated.portraitOnly != prev.portraitOnly ||
            updated.maxDurationMs != prev.maxDurationMs ||
            updated.unwatchedOnly != prev.unwatchedOnly
        val enteringFolderFilter = foldersChanged && prev.selectedFolders.isEmpty() && updated.selectedFolders.isNotEmpty()
        val clearingFolderFilter = foldersChanged && prev.selectedFolders.isNotEmpty() && updated.selectedFolders.isEmpty()

        if (otherFiltersChanged) {
            cancelAppends()
            unfilteredFeedSnapshots.clear()
            unfilteredForYouSortMode = null
        } else if (enteringFolderFilter) {
            unfilteredForYouSortMode = prev.sortMode
            for ((tab, f) in stateNow.feeds) {
                if (tab != AppTab.LIBRARY && f.isLoaded && f.videos.isNotEmpty()) {
                    unfilteredFeedSnapshots[tab] = f
                }
            }
        }
        if (clearingFolderFilter && !otherFiltersChanged) cancelAppends()

        val restoredTabs = HashSet<AppTab>()
        if (clearingFolderFilter && !otherFiltersChanged && unfilteredFeedSnapshots.isNotEmpty()) {
            val snapCopy = unfilteredFeedSnapshots.toMap()
            val restoredSort = unfilteredForYouSortMode
            unfilteredFeedSnapshots.clear()
            unfilteredForYouSortMode = null
            for (tab in snapCopy.keys) {
                feedLoadJobs[tab]?.cancel()
                savedAnchorByTab.remove(tab)
                restoredTabs.add(tab)
            }
            val finalUpdated = if (restoredSort != null && AppTab.FOR_YOU in restoredTabs) updated.copy(sortMode = restoredSort) else updated
            _uiState.update { state ->
                val patched = state.feeds.toMutableMap()
                for ((tab, snap) in snapCopy) {
                    patched[tab] = snap.copy(generation = (patched[tab]?.generation ?: snap.generation) + 1)
                }
                state.copy(settings = finalUpdated, feeds = patched)
            }
            saveSettings(finalUpdated)
            playerPool.setSpeed(finalUpdated.playbackSpeed)
            if (_uiState.value.isInShortsMode && _uiState.value.activeTab in restoredTabs) {
                lastActivatedKey = null
                activateActiveTabVideo(forceSeek = true)
            }
            viewModelScope.launch {
                refreshMetaAndLibrary()
                if ((reloadForYou || _uiState.value.feeds[AppTab.FOR_YOU]?.isLoaded == true) && AppTab.FOR_YOU !in restoredTabs) {
                    savedAnchorByTab.remove(AppTab.FOR_YOU)
                    if (_uiState.value.activeTab == AppTab.FOR_YOU) lastActivatedKey = null
                    loadTabFeed(AppTab.FOR_YOU, resetPosition = false)
                }
                for (tab in listOf(AppTab.LIKES, AppTab.FAVORITES)) {
                    if (tab !in restoredTabs && _uiState.value.feeds[tab]?.isLoaded == true) {
                        savedAnchorByTab.remove(tab)
                        if (_uiState.value.activeTab == tab) lastActivatedKey = null
                        loadTabFeed(tab, resetPosition = false)
                    }
                }
            }
            return
        }

        val onlyAddedFolders = foldersChanged && !otherFiltersChanged &&
            prev.selectedFolders.isNotEmpty() && updated.selectedFolders.isNotEmpty() &&
            updated.selectedFolders.containsAll(prev.selectedFolders)
        val onlyRemovedFolders = foldersChanged && !otherFiltersChanged &&
            prev.selectedFolders.isNotEmpty() && updated.selectedFolders.isNotEmpty() &&
            prev.selectedFolders.containsAll(updated.selectedFolders)
        val addedFolders = if (onlyAddedFolders) updated.selectedFolders - prev.selectedFolders else emptySet()
        val removedFolders = if (onlyRemovedFolders) prev.selectedFolders - updated.selectedFolders else emptySet()

        if (onlyAddedFolders && addedFolders.isNotEmpty()) {
            saveSettings(updated)
            _uiState.update { state -> state.copy(settings = updated) }
            playerPool.setSpeed(updated.playbackSpeed)
            val tabsToAppend = buildList {
                if (reloadForYou) add(AppTab.FOR_YOU)
                for (tab in listOf(AppTab.LIKES, AppTab.FAVORITES)) {
                    if (_uiState.value.feeds[tab]?.isLoaded == true) add(tab)
                }
            }
            for (tab in tabsToAppend) {
                val curFeed = _uiState.value.feeds[tab]
                if (curFeed == null || !curFeed.isLoaded || curFeed.videos.isEmpty() || feedLoadJobs[tab]?.isActive == true) {
                    if (_uiState.value.activeTab == tab) lastActivatedKey = null
                    loadTabFeed(tab, resetPosition = false)
                } else {
                    savedAnchorByTab.remove(tab)
                    appendFoldersToFeedTail(tab, addedFolders, updated)
                }
            }
            viewModelScope.launch { refreshMetaAndLibrary() }
            return
        }

        if (onlyRemovedFolders && removedFolders.isNotEmpty()) {
            saveSettings(updated)
            val tabsToPrune = buildList {
                if (reloadForYou) add(AppTab.FOR_YOU)
                for (tab in listOf(AppTab.LIKES, AppTab.FAVORITES)) {
                    if (_uiState.value.feeds[tab]?.isLoaded == true) add(tab)
                }
            }
            val tabsToReload = mutableListOf<AppTab>()
            val tabsToPruneInPlace = mutableListOf<AppTab>()
            for (tab in tabsToPrune) {
                if (feedLoadJobs[tab]?.isActive == true) {
                    val f = _uiState.value.feeds[tab]
                    val cv = f?.currentVideo
                    if (cv != null && cv.folder !in removedFolders) {
                        if (tab !in savedAnchorByTab) savedAnchorByTab[tab] = SavedFeedAnchor(cv.filePath, f.savedPositionMs, f.userPaused)
                    } else savedAnchorByTab.remove(tab)
                    tabsToReload.add(tab)
                } else {
                    savedAnchorByTab.remove(tab)
                    tabsToPruneInPlace.add(tab)
                }
            }
            var activeCurrentChanged = false
            var activeNeedsReactivate = false
            _uiState.update { state ->
                activeCurrentChanged = false
                activeNeedsReactivate = false
                val patchedFeeds = state.feeds.toMutableMap()
                for (tab in tabsToPruneInPlace) {
                    val cur = patchedFeeds[tab] ?: continue
                    if (!cur.isLoaded || cur.videos.isEmpty()) continue
                    val oldIdx = cur.currentIndex.coerceIn(0, cur.videos.lastIndex)
                    val oldCurrent = cur.videos[oldIdx]
                    val removedBefore = cur.videos.subList(0, oldIdx).count { it.folder in removedFolders }
                    val newList = cur.videos.filterNot { it.folder in removedFolders }
                    if (newList.size == cur.videos.size) continue
                    val currentRemoved = oldCurrent.folder in removedFolders
                    val newIdx = if (newList.isEmpty()) 0 else (oldIdx - removedBefore).coerceIn(0, newList.lastIndex)
                    val bumpGen = currentRemoved || removedBefore > 0 || newList.isEmpty()
                    if (tab == state.activeTab) {
                        activeNeedsReactivate = true
                        if (currentRemoved || newList.isEmpty()) activeCurrentChanged = true
                    }
                    patchedFeeds[tab] = cur.copy(
                        videos = newList,
                        currentIndex = newIdx,
                        savedPositionMs = if (currentRemoved || newList.isEmpty()) 0L else cur.savedPositionMs,
                        userPaused = if (currentRemoved || newList.isEmpty()) false else cur.userPaused,
                        generation = if (bumpGen) cur.generation + 1 else cur.generation
                    )
                }
                state.copy(settings = updated, feeds = patchedFeeds)
            }
            playerPool.setSpeed(updated.playbackSpeed)
            if (_uiState.value.isInShortsMode && activeNeedsReactivate) {
                lastActivatedKey = null
                activateActiveTabVideo(forceSeek = activeCurrentChanged)
            }
            for (tab in tabsToReload) {
                if (_uiState.value.activeTab == tab) lastActivatedKey = null
                loadTabFeed(tab, resetPosition = false)
            }
            viewModelScope.launch { refreshMetaAndLibrary() }
            return
        }

        if (sortChanged) {
            savedAnchorByTab.remove(AppTab.FOR_YOU)
        } else if (filtersChanged) {
            for ((tab, f) in stateNow.feeds) {
                if (tab == AppTab.LIBRARY || !f.isLoaded) continue
                if (tab != AppTab.FOR_YOU && !foldersChanged) continue
                val cv = f.currentVideo
                if (cv != null && tab !in savedAnchorByTab) savedAnchorByTab[tab] = SavedFeedAnchor(cv.filePath, f.savedPositionMs, f.userPaused)
            }
        }

        saveSettings(updated)
        _uiState.update { state -> state.copy(settings = updated) }
        playerPool.setSpeed(updated.playbackSpeed)
        viewModelScope.launch {
            refreshMetaAndLibrary()
            if (reloadForYou) {
                if (_uiState.value.activeTab == AppTab.FOR_YOU) lastActivatedKey = null
                loadTabFeed(AppTab.FOR_YOU, resetPosition = sortChanged)
            }
            if (foldersChanged) {
                for (tab in listOf(AppTab.LIKES, AppTab.FAVORITES)) {
                    if (_uiState.value.feeds[tab]?.isLoaded == true) {
                        if (_uiState.value.activeTab == tab) lastActivatedKey = null
                        loadTabFeed(tab, resetPosition = false)
                    }
                }
            }
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        val updated = _uiState.value.settings.copy(playbackSpeed = speed)
        saveSettings(updated)
        _uiState.update { it.copy(settings = updated) }
        playerPool.setSpeed(speed)
    }

    fun reshuffleActiveTab() {
        val tab = _uiState.value.activeTab
        if (tab == AppTab.LIBRARY) return
        val inFolders = _uiState.value.settings.selectedFolders.isNotEmpty()
        cancelAppends(tab)
        savedAnchorByTab.remove(tab)
        if (!inFolders) {
            unfilteredFeedSnapshots.remove(tab)
            if (tab == AppTab.FOR_YOU) unfilteredForYouSortMode = null
        }
        sessionPositions.keys.toList().forEach { if (it.first == tab) sessionPositions.remove(it) }
        val salt = System.nanoTime()
        when (tab) {
            AppTab.FOR_YOU -> {
                forYouSeed = salt xor (forYouSeed * 6364136223846793005L + 1442695040888963407L)
                val updated = _uiState.value.settings.copy(sortMode = SortMode.RANDOM)
                saveSettings(updated)
                _uiState.update { it.copy(settings = updated) }
            }
            AppTab.LIKES -> likesSeed = (salt xor 2246822519L) xor (likesSeed * 6364136223846793005L + 1442695040888963407L)
            AppTab.FAVORITES -> favoritesSeed = (salt xor 3266489917L) xor (favoritesSeed * 6364136223846793005L + 1442695040888963407L)
            AppTab.LIBRARY -> return
        }
        lastActivatedKey = null
        loadTabFeed(tab, resetPosition = true)
        if (tab == AppTab.LIKES || tab == AppTab.FAVORITES) viewModelScope.launch { refreshMetaAndLibrary() }
        val keepAll = inFolders && tab in unfilteredFeedSnapshots
        val label = when (tab) {
            AppTab.FOR_YOU -> if (inFolders) "Folders" else "For You"
            AppTab.LIKES -> "Likes"
            AppTab.FAVORITES -> "Favorites"
            AppTab.LIBRARY -> ""
        }
        _uiState.update { it.copy(snackbar = SnackbarEvent(id = System.currentTimeMillis(), message = if (keepAll) "$label reshuffled (All saved)" else "$label reshuffled")) }
    }

    fun reshuffleForYou() {
        val inFolders = _uiState.value.settings.selectedFolders.isNotEmpty()
        cancelAppends()
        savedAnchorByTab.clear()
        if (!inFolders) {
            unfilteredFeedSnapshots.clear()
            unfilteredForYouSortMode = null
        }
        sessionPositions.clear()
        val salt = System.nanoTime()
        forYouSeed = salt xor (forYouSeed * 6364136223846793005L + 1442695040888963407L)
        historySeed = (salt xor 1013904223L) xor (historySeed * 6364136223846793005L + 1442695040888963407L)
        likesSeed = (salt xor 2246822519L) xor (likesSeed * 6364136223846793005L + 1442695040888963407L)
        favoritesSeed = (salt xor 3266489917L) xor (favoritesSeed * 6364136223846793005L + 1442695040888963407L)
        val updated = _uiState.value.settings.copy(sortMode = SortMode.RANDOM)
        saveSettings(updated)
        _uiState.update { state ->
            val resetFeeds = state.feeds.mapValues { (tab, f) ->
                if ((tab == AppTab.LIKES || tab == AppTab.FAVORITES) && !(state.isInShortsMode && state.activeTab == tab)) {
                    f.copy(videos = emptyList(), currentIndex = 0, savedPositionMs = 0L, userPaused = false, isLoaded = false, generation = f.generation + 1)
                } else f
            }
            state.copy(settings = updated, feeds = resetFeeds)
        }
        lastActivatedKey = null
        loadTabFeed(AppTab.FOR_YOU, resetPosition = true)
        val active = _uiState.value.activeTab
        if (_uiState.value.isInShortsMode && (active == AppTab.LIKES || active == AppTab.FAVORITES)) {
            loadTabFeed(active, resetPosition = true)
        }
        viewModelScope.launch { refreshMetaAndLibrary() }
        _uiState.update {
            it.copy(
                snackbar = SnackbarEvent(
                    id = System.currentTimeMillis(),
                    message = if (inFolders && unfilteredFeedSnapshots.isNotEmpty()) "All feeds reshuffled (All saved)" else "All feeds reshuffled"
                )
            )
        }
    }

    private fun scheduleWatchedMarkIfPlaying(filePath: String, isPlaying: Boolean) {
        watchedTimerJob?.cancel()
        if (!isPlaying) return
        watchedTimerJob = viewModelScope.launch {
            delay(1500L)
            val state = _uiState.value
            val current = state.activeFeed.currentVideo
            if (state.activeTab != AppTab.LIBRARY && current?.filePath == filePath && !state.activeFeed.userPaused) {
                val now = System.currentTimeMillis()
                patchVideoInAllFeeds(filePath) {
                    it.copy(
                        watched = true,
                        watchCount = it.watchCount + 1L,
                        lastWatchedAt = now
                    )
                }
                withContext(Dispatchers.IO) {
                    RustBridge.markWatched(filePath, now)
                }
            }
        }
    }

    private fun syncSnapshotMembership(tab: AppTab, item: VideoItem, include: Boolean) {
        val snap = unfilteredFeedSnapshots[tab] ?: return
        if (!snap.isLoaded) return
        if (include) {
            if (snap.videos.none { it.filePath == item.filePath }) {
                val newList = listOf(item) + snap.videos
                val newIdx = if (snap.videos.isEmpty()) 0 else (snap.currentIndex + 1).coerceAtMost(newList.lastIndex)
                unfilteredFeedSnapshots[tab] = snap.copy(videos = newList, currentIndex = newIdx)
            }
        } else {
            val idx = snap.videos.indexOfFirst { it.filePath == item.filePath }
            if (idx >= 0) {
                val newList = snap.videos.filterNot { it.filePath == item.filePath }
                val newIdx = when {
                    newList.isEmpty() -> 0
                    idx < snap.currentIndex -> (snap.currentIndex - 1).coerceAtLeast(0)
                    else -> snap.currentIndex.coerceAtMost(newList.lastIndex)
                }
                val resetCurrent = newList.isEmpty() || idx == snap.currentIndex
                unfilteredFeedSnapshots[tab] = snap.copy(
                    videos = newList,
                    currentIndex = newIdx,
                    savedPositionMs = if (resetCurrent) 0L else snap.savedPositionMs,
                    userPaused = if (resetCurrent) false else snap.userPaused
                )
            }
        }
    }

    private fun removeVideoFromSnapshots(filePath: String) {
        for ((tab, snap) in unfilteredFeedSnapshots.toMap()) {
            val idx = snap.videos.indexOfFirst { it.filePath == filePath }
            if (idx >= 0) {
                val nl = snap.videos.filterNot { it.filePath == filePath }
                val ni = when {
                    nl.isEmpty() -> 0
                    idx < snap.currentIndex -> (snap.currentIndex - 1).coerceAtLeast(0)
                    else -> snap.currentIndex.coerceAtMost(nl.lastIndex)
                }
                val resetCurrent = nl.isEmpty() || idx == snap.currentIndex
                unfilteredFeedSnapshots[tab] = snap.copy(
                    videos = nl,
                    currentIndex = ni,
                    savedPositionMs = if (resetCurrent) 0L else snap.savedPositionMs,
                    userPaused = if (resetCurrent) false else snap.userPaused
                )
            }
        }
    }

    private fun patchVideoInAllFeeds(filePath: String, transform: (VideoItem) -> VideoItem) {
        unfilteredFeedSnapshots.entries.forEach { (tab, snap) ->
            val idx = snap.videos.indexOfFirst { it.filePath == filePath }
            if (idx >= 0) {
                val mutable = snap.videos.toMutableList()
                mutable[idx] = transform(mutable[idx])
                unfilteredFeedSnapshots[tab] = snap.copy(videos = mutable)
            }
        }
        _uiState.update { state ->
            val patchedFeeds = state.feeds.mapValues { (_, feed) ->
                val idx = feed.videos.indexOfFirst { it.filePath == filePath }
                if (idx < 0) feed
                else {
                    val mutable = feed.videos.toMutableList()
                    mutable[idx] = transform(mutable[idx])
                    feed.copy(videos = mutable)
                }
            }
            state.copy(feeds = patchedFeeds)
        }
    }

    private fun findVideoAnywhere(filePath: String): VideoItem? {
        for (feed in _uiState.value.feeds.values) {
            feed.videos.firstOrNull { it.filePath == filePath }?.let { return it }
        }
        return _uiState.value.libraryHistory.firstOrNull { it.filePath == filePath }
            ?: _uiState.value.libraryLikes.firstOrNull { it.filePath == filePath }
            ?: _uiState.value.libraryFavorites.firstOrNull { it.filePath == filePath }
    }

    private fun saveCurrentPlaybackPosition(tab: AppTab) {
        val feed = _uiState.value.feeds[tab] ?: return
        val current = feed.currentVideo ?: return
        val pos = playerPool.getCurrentPosition(current.filePath)
        _uiState.update { state ->
            val cur = state.feeds[tab] ?: return@update state
            state.copy(feeds = state.feeds + (tab to cur.copy(savedPositionMs = pos)))
        }
        sessionPositions[tab to current.filePath] = pos
        patchVideoInAllFeeds(current.filePath) { it.copy(lastPositionMs = pos) }
        persistPlaybackPosition(current.filePath, pos)
    }

    private fun onExternalPause(filePath: String) {
        val state = _uiState.value
        val tab = state.activeTab
        if (!state.isInShortsMode || tab == AppTab.LIBRARY) return
        val feed = state.feeds[tab] ?: return
        val current = feed.currentVideo ?: return
        if (current.filePath != filePath || feed.userPaused) return
        val pos = playerPool.getCurrentPosition(filePath)
        watchedTimerJob?.cancel()
        sessionPositions[tab to filePath] = pos
        patchVideoInAllFeeds(filePath) { it.copy(lastPositionMs = pos) }
        persistPlaybackPosition(filePath, pos)
        _uiState.update { st ->
            val cur = st.feeds[tab] ?: return@update st
            st.copy(feeds = st.feeds + (tab to cur.copy(userPaused = true, savedPositionMs = pos)))
        }
    }

    fun onAppPaused() {
        val state = _uiState.value
        if (state.isInShortsMode && state.activeTab != AppTab.LIBRARY) {
            saveCurrentPlaybackPosition(state.activeTab)
        }
        watchedTimerJob?.cancel()
        deferredPreloadJob?.cancel()
        progressPollerJob?.cancel()
        progressPollerJob = null
        playerPool.pauseAll()
    }

    fun onAppResumed() {
        startProgressPoller()
        val state = _uiState.value
        if (state.isInShortsMode && state.activeTab != AppTab.LIBRARY && state.activeFeed.currentVideo != null) {
            val shouldPlay = !state.activeFeed.userPaused
            playerPool.rebindActiveSurfaceIfAvailable(shouldPlay)
            if (shouldPlay) {
                state.activeFeed.currentVideo?.let { scheduleWatchedMarkIfPlaying(it.filePath, true) }
            }
        }
    }

    private fun startProgressPoller() {
        progressPollerJob?.cancel()
        progressPollerJob = viewModelScope.launch {
            while (isActive) {
                val st = _uiState.value
                if (st.isInShortsMode && st.activeTab != AppTab.LIBRARY && st.activeFeed.currentVideo != null && !st.activeFeed.userPaused) {
                    playerPool.pollActiveProgress()
                    delay(33L)
                } else {
                    delay(120L)
                }
            }
        }
    }

    override fun onCleared() {
        cancelAppends()
        feedLoadJobs.values.forEach { it.cancel() }
        feedLoadJobs.clear()
        progressPollerJob?.cancel()
        watchedTimerJob?.cancel()
        deferredPreloadJob?.cancel()
        playerPool.release()
        super.onCleared()
    }
}
