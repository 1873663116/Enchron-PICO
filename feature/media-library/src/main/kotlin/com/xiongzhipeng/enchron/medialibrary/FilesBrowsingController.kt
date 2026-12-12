package com.xiongzhipeng.enchron.medialibrary

import android.content.ContentResolver
import com.xiongzhipeng.enchron.mediasource.CleartextExposurePolicy
import com.xiongzhipeng.enchron.mediasource.ContainerIndexCache
import com.xiongzhipeng.enchron.mediasource.ContainerIndexMediaByteSource
import com.xiongzhipeng.enchron.mediasource.ContentRevision
import com.xiongzhipeng.enchron.mediasource.CredentialStore
import com.xiongzhipeng.enchron.mediasource.InMemoryCredentialStore
import com.xiongzhipeng.enchron.mediasource.MediaByteSource
import com.xiongzhipeng.enchron.mediasource.ServerTrustPolicy
import com.xiongzhipeng.enchron.mediasource.StoredCredential
import com.xiongzhipeng.enchron.mediasource.VersionedMediaIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.UUID

data class BrowseLocation(
    val sourceId: String,
    val path: String,
    val title: String
)

data class FilesBrowserUiState(
    val sources: List<FileSourceConfig> = emptyList(),
    val selectedSourceId: String? = null,
    val navigationStack: List<BrowseLocation> = emptyList(),
    val forwardStack: List<BrowseLocation> = emptyList(),
    val entries: List<MediaFileEntry> = emptyList(),
    val sortKey: FileSortKey = FileSortKey.NAME,
    val sortAscending: Boolean = true,
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
    val currentLevelHasSettled: Boolean = false,
    val searchText: String = "",
    val currentBluRayTitles: List<BluRayTitleItem> = emptyList(),
    val currentBluRayGroups: List<BluRayContentGroup> = emptyList(),
    val currentBluRayDiscName: String? = null,
    val isBrowsingBluRayDisc: Boolean = false
) {
    val currentLocation: BrowseLocation?
        get() = navigationStack.lastOrNull()

    val canNavigateBack: Boolean
        get() = isBrowsingBluRayDisc || navigationStack.size > 1

    val canNavigateForward: Boolean
        get() = forwardStack.isNotEmpty()

    val availableSortKeys: List<FileSortKey>
        get() = MediaFileEntrySorter.availableSortKeys(entries)

    val displayedBluRayTitles: List<BluRayTitleItem>
        get() = currentBluRayTitles.filter { MediaLibrarySearch.matches(it, searchText) }

    val files: List<MediaFileEntry>
        get() = entries.filterNot { it.isDirectory }

    val folders: List<MediaFileEntry>
        get() = entries.filter { it.isDirectory }
}

private data class BluRayBrowseSessionState(
    val sourceFile: MediaFileEntry,
    val resolvedUrl: String,
    val discSource: BluRayDiscSource,
    val content: BluRayDiscContent,
    val titles: List<BluRayTitleItem>,
    val streamLanguages: Map<BluRayPlaylistId, Map<Int, String>>,
    val parentEntries: List<MediaFileEntry>,
    val parentLocation: BrowseLocation?
)

class FilesBrowsingController(
    private val credentialStore: CredentialStore = InMemoryCredentialStore(),
    private val trustPolicyProvider: () -> ServerTrustPolicy,
    private val cleartextPolicy: CleartextExposurePolicy = CleartextExposurePolicy(),
    private val sourcesFile: File? = null,
    private val contentResolver: ContentResolver? = null,
    private val onSourceError: ((sourceTitle: String, error: Throwable) -> Unit)? = null,
    private val uiState: MediaLibraryUiState? = null,
    private val localFileSource: MediaLibraryFileSource? = null,
    private val localDataSourceId: String = UUID.randomUUID().toString(),
    private val makeRemoteAdapter: ((PersistedDataSource, CredentialStore) -> MediaLibraryFileSource?)? = null,
    private val bluRayCatalogLoader: (suspend (String) -> BluRayDiscCatalog)? = null,
    private val onPlayItem: ((LibraryPlaybackItem) -> Unit)? = null,
    deferInitialLoad: Boolean = false,
    private val containerIndexCacheProvider: (() -> ContainerIndexCache)? = null
) {
    constructor(
        credentialStore: CredentialStore = InMemoryCredentialStore(),
        trustPolicy: ServerTrustPolicy = ServerTrustPolicy(),
        cleartextPolicy: CleartextExposurePolicy = CleartextExposurePolicy(),
        sourcesFile: File? = null,
        contentResolver: ContentResolver? = null,
        onSourceError: ((sourceTitle: String, error: Throwable) -> Unit)? = null,
        uiState: MediaLibraryUiState? = null,
        localFileSource: MediaLibraryFileSource? = null,
        localDataSourceId: String = UUID.randomUUID().toString(),
        makeRemoteAdapter: ((PersistedDataSource, CredentialStore) -> MediaLibraryFileSource?)? = null,
        bluRayCatalogLoader: (suspend (String) -> BluRayDiscCatalog)? = null,
        onPlayItem: ((LibraryPlaybackItem) -> Unit)? = null,
        containerIndexCache: ContainerIndexCache? = null
    ) : this(
        credentialStore = credentialStore,
        trustPolicyProvider = { trustPolicy },
        cleartextPolicy = cleartextPolicy,
        sourcesFile = sourcesFile,
        contentResolver = contentResolver,
        onSourceError = onSourceError,
        uiState = uiState,
        localFileSource = localFileSource,
        localDataSourceId = localDataSourceId,
        makeRemoteAdapter = makeRemoteAdapter,
        bluRayCatalogLoader = bluRayCatalogLoader,
        onPlayItem = onPlayItem,
        deferInitialLoad = false,
        containerIndexCacheProvider = containerIndexCache?.let { cache -> { cache } }
    )

    private val trustPolicy: ServerTrustPolicy by lazy { trustPolicyProvider() }
    private val containerIndexCache: ContainerIndexCache?
        get() = containerIndexCacheProvider?.invoke()
    private val initialLoadLock = Any()
    @Volatile
    private var initialSourcesLoaded: Boolean = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val locationCache = LinkedHashMap<String, List<MediaFileEntry>>()
    @Volatile
    private var loadJob: Job? = null
    private var activeRemoteAdapter: MediaLibraryFileSource? = null
    private var activeDataSource: PersistedDataSource? = null
    private var currentRemotePath: String = "/"
    private var remotePathStack: MutableList<String> = mutableListOf()
    private var forwardRemotePaths: MutableList<String> = mutableListOf()
    private var sourceGeneration: Long = 0L
    private var reconnectAttempted: Boolean = false
    private var currentBluRaySession: BluRayBrowseSessionState? = null
    private var forwardBluRaySession: BluRayBrowseSessionState? = null

    private val _state = MutableStateFlow(
        FilesBrowserUiState(
            sortKey = uiState?.sortCriteria?.key ?: FileSortKey.NAME,
            sortAscending = uiState?.sortCriteria?.ascending ?: true
        )
    )
    val state: StateFlow<FilesBrowserUiState> = _state.asStateFlow()

    init {
        if (!deferInitialLoad) {
            ensureInitialSourcesLoaded()
        }
        uiState?.observeSortCriteriaChanges { criteria ->
            applySharedSort(criteria)
        }
    }

    fun prewarm() {
        ensureInitialSourcesLoaded()
    }

    private fun ensureInitialSourcesLoaded() {
        if (initialSourcesLoaded) return
        synchronized(initialLoadLock) {
            if (initialSourcesLoaded) return
            initialSourcesLoaded = true
            loadSavedSources()
        }
    }

    fun applySharedSort(criteria: MediaSortCriteria) {
        val current = _state.value
        val sortedFiles = criteria.sortedFiles(current.files)
        val sortedFolders = criteria.sortedFolders(current.folders)
        _state.value = current.copy(
            sortKey = criteria.key,
            sortAscending = criteria.ascending,
            entries = sortedFolders + sortedFiles
        )
    }

    fun setEntriesForTest(files: List<MediaFileEntry>, folders: List<MediaFileEntry>) {
        _state.value = _state.value.copy(entries = folders + files)
    }

    fun setSearchText(query: String) {
        _state.value = _state.value.copy(searchText = query)
    }

    fun dismissCurrentError() {
        _state.value = _state.value.copy(errorMessage = null)
    }

    suspend fun connectToDataSource(source: PersistedDataSource): RemoteConnectionResult {
        sourceGeneration += 1L
        val generation = sourceGeneration
        activeDataSource = source
        currentBluRaySession = null
        forwardBluRaySession = null
        val rootPath = source.connectionInfo.normalizedRootPath
        remotePathStack = mutableListOf(rootPath)
        forwardRemotePaths = mutableListOf()
        currentRemotePath = rootPath
        _state.value = _state.value.copy(
            selectedSourceId = source.id,
            navigationStack = listOf(BrowseLocation(sourceId = source.id, path = rootPath, title = source.name)),
            forwardStack = emptyList(),
            entries = emptyList(),
            isLoading = true,
            errorMessage = null,
            currentLevelHasSettled = false,
            isBrowsingBluRayDisc = false,
            currentBluRayTitles = emptyList(),
            currentBluRayDiscName = null
        )
        val adapter = makeRemoteAdapter?.invoke(source, credentialStore)
            ?: return RemoteConnectionResult.Failed(RemoteConnectionFailure.SERVER_UNREACHABLE)
        activeRemoteAdapter?.disconnect()
        return try {
            adapter.connect(source.connectionInfo)
            if (sourceGeneration != generation || activeDataSource?.id != source.id) {
                adapter.disconnect()
                return RemoteConnectionResult.Connected
            }
            activeRemoteAdapter = adapter
            val listing = adapter.listDirectorySinglePass(rootPath)
            if (sourceGeneration != generation || activeDataSource?.id != source.id) {
                adapter.disconnect()
                return RemoteConnectionResult.Connected
            }
            val criteria = MediaSortCriteria(_state.value.sortKey, _state.value.sortAscending)
            val combined = criteria.sortedFolders(listing.folders) + criteria.sortedFiles(listing.files)
            _state.value = _state.value.copy(
                entries = combined,
                isLoading = false,
                errorMessage = null,
                currentLevelHasSettled = true
            )
            RemoteConnectionResult.Connected
        } catch (err: Throwable) {
            adapter.disconnect()
            val failure = connectionFailure(err)
            if (sourceGeneration == generation && activeDataSource?.id == source.id) {
                activeRemoteAdapter = null
                _state.value = _state.value.copy(
                    entries = emptyList(),
                    isLoading = false,
                    errorMessage = null,
                    currentLevelHasSettled = true
                )
            }
            RemoteConnectionResult.Failed(failure)
        }
    }

    suspend fun loadCurrentLevel() {
        val generation = sourceGeneration
        _state.value = _state.value.copy(isLoading = true)
        val adapter = activeRemoteAdapter
        if (adapter != null) {
            try {
                val listing = adapter.listDirectorySinglePass(currentRemotePath)
                if (sourceGeneration != generation) return
                val criteria = MediaSortCriteria(_state.value.sortKey, _state.value.sortAscending)
                val combined = criteria.sortedFolders(listing.folders) + criteria.sortedFiles(listing.files)
                _state.value = _state.value.copy(
                    entries = combined,
                    isLoading = false,
                    errorMessage = null,
                    currentLevelHasSettled = true
                )
            } catch (err: Throwable) {
                if (sourceGeneration != generation) return
                val ds = activeDataSource
                if (!reconnectAttempted && isNetworkRecoverableError(err) && ds != null) {
                    reconnectAttempted = true
                    reconnectAndSurfaceFailure(ds)
                    reconnectAttempted = false
                    return
                }
                _state.value = _state.value.copy(
                    isLoading = false,
                    errorMessage = "Failed to load files: ${err.message ?: err.javaClass.simpleName}",
                    currentLevelHasSettled = true
                )
            }
            return
        }
        val ds = activeDataSource
        if (ds != null) {
            reconnectAndSurfaceFailure(ds)
            return
        }
        val local = localFileSource ?: return
        val localPath = if (remotePathStack.isEmpty()) "." else currentRemotePath
        try {
            val listing = local.listDirectorySinglePass(localPath)
            if (sourceGeneration != generation) return
            val criteria = MediaSortCriteria(_state.value.sortKey, _state.value.sortAscending)
            val combined = criteria.sortedFolders(listing.folders) + criteria.sortedFiles(listing.files)
            _state.value = _state.value.copy(
                entries = combined,
                isLoading = false,
                errorMessage = null,
                currentLevelHasSettled = true
            )
        } catch (err: Throwable) {
            if (sourceGeneration != generation) return
            _state.value = _state.value.copy(
                isLoading = false,
                errorMessage = "Failed to load files: ${err.message ?: err.javaClass.simpleName}",
                currentLevelHasSettled = true
            )
        }
    }

    suspend fun navigateToFolderAsync(folder: MediaFileEntry) {
        forwardBluRaySession = null
        if (remotePathStack.isEmpty()) {
            remotePathStack.add(if (activeRemoteAdapter != null) currentRemotePath else "/")
        }
        remotePathStack.add(folder.path)
        currentRemotePath = folder.path
        forwardRemotePaths.clear()
        val loc = BrowseLocation(sourceId = folder.sourceId, path = folder.path, title = folder.name)
        _state.value = _state.value.copy(
            navigationStack = _state.value.navigationStack + loc,
            forwardStack = emptyList(),
            entries = emptyList(),
            isLoading = true,
            errorMessage = null,
            currentLevelHasSettled = false
        )
        loadCurrentLevel()
    }

    suspend fun navigateUpAsync(): Boolean {
        val bd = currentBluRaySession
        if (bd != null) {
            currentBluRaySession = null
            forwardBluRaySession = bd
            _state.value = _state.value.copy(
                entries = bd.parentEntries,
                isBrowsingBluRayDisc = false,
                currentBluRayTitles = emptyList(),
                currentBluRayDiscName = null,
                forwardStack = listOf(BrowseLocation(bd.sourceFile.sourceId, bd.sourceFile.path, bd.content.name)),
                currentLevelHasSettled = true
            )
            return true
        }
        if (remotePathStack.size <= 1) return false
        val popped = remotePathStack.removeAt(remotePathStack.lastIndex)
        forwardRemotePaths.add(popped)
        val previous = remotePathStack.lastOrNull() ?: "/"
        currentRemotePath = previous
        val nav = _state.value.navigationStack
        val nextNav = if (nav.size > 1) nav.dropLast(1) else nav
        val poppedLoc = if (nav.size > 1) listOf(nav.last()) else emptyList()
        _state.value = _state.value.copy(
            navigationStack = nextNav,
            forwardStack = _state.value.forwardStack + poppedLoc,
            entries = emptyList(),
            isLoading = true,
            errorMessage = null,
            currentLevelHasSettled = false
        )
        loadCurrentLevel()
        return true
    }

    suspend fun navigateForwardAsync(): Boolean {
        val fwdBd = forwardBluRaySession
        if (fwdBd != null) {
            forwardBluRaySession = null
            currentBluRaySession = fwdBd
            _state.value = _state.value.copy(
                entries = emptyList(),
                isBrowsingBluRayDisc = true,
                currentBluRayTitles = fwdBd.titles,
                currentBluRayDiscName = fwdBd.content.name,
                forwardStack = emptyList(),
                currentLevelHasSettled = true
            )
            return true
        }
        val nextPath = forwardRemotePaths.removeLastOrNull() ?: return false
        remotePathStack.add(nextPath)
        currentRemotePath = nextPath
        _state.value = _state.value.copy(
            entries = emptyList(),
            isLoading = true,
            errorMessage = null,
            currentLevelHasSettled = false
        )
        loadCurrentLevel()
        return true
    }

    suspend fun openBluRayDisc(file: MediaFileEntry) {
        val parentEntries = _state.value.entries
        val parentLoc = _state.value.currentLocation
        _state.value = _state.value.copy(
            entries = emptyList(),
            isLoading = true,
            errorMessage = null,
            currentLevelHasSettled = false
        )
        try {
            val provider = activeRemoteAdapter ?: localFileSource
            val resolvedUrl = provider?.resolvePlayableUrl(file) ?: file.path
            val catalog = bluRayCatalogLoader?.invoke(resolvedUrl)
                ?: throw BluRayDiscError.Unsupported("Blu-ray catalog loader unavailable.")
            val loaded = LoadedBluRayCatalog(catalog, BluRayCatalogProjectionLoader.fallbackManifest(catalog.titles))
            val sourceName = ExternalSubtitleAssociation.stemOfName(file.name)
            val (content, titles) = loaded.present(sourceName = sourceName, identity = null)
            val session = BluRayBrowseSessionState(
                sourceFile = file,
                resolvedUrl = resolvedUrl,
                discSource = BluRayDiscSource.LocalUrl(resolvedUrl),
                content = content,
                titles = titles,
                streamLanguages = catalog.streamLanguagesByPlaylist,
                parentEntries = parentEntries,
                parentLocation = parentLoc
            )
            currentBluRaySession = session
            forwardBluRaySession = null
            _state.value = _state.value.copy(
                entries = emptyList(),
                isLoading = false,
                errorMessage = null,
                currentLevelHasSettled = true,
                isBrowsingBluRayDisc = true,
                currentBluRayTitles = titles,
                currentBluRayGroups = emptyList(),
                currentBluRayDiscName = content.name
            )
        } catch (err: Throwable) {
            _state.value = _state.value.copy(
                entries = parentEntries,
                isLoading = false,
                errorMessage = BluRayDiscErrorPresentation.message(err),
                currentLevelHasSettled = true,
                isBrowsingBluRayDisc = false,
                currentBluRayTitles = emptyList(),
                currentBluRayDiscName = null
            )
        }
    }

    fun openBluRayGroup(kind: BluRayContentGroupKind) {
        Unit
    }

    fun selectBluRayTitle(title: BluRayTitleItem) {
        val session = currentBluRaySession ?: return
        if (session.titles.none { it.playlistId == title.playlistId }) return
        val item = LibraryPlaybackItem(
            id = title.mediaItemId,
            urlOrPath = session.resolvedUrl,
            displayName = title.displayName,
            stableIdentifier = title.versionedIdentity?.mediaIdentity?.storageKey,
            sizeInBytes = session.sourceFile.sizeBytes,
            collectionOrigin = MediaCollectionOrigin.SOURCE_DIRECTORY,
            versionedIdentity = title.versionedIdentity,
            selection = MediaPlaybackSelection.BluRayPlaylist(title.playlistId, session.discSource),
            streamLanguages = session.streamLanguages[title.playlistId].orEmpty()
        )
        onPlayItem?.invoke(item)
    }

    suspend fun resolveLocalSourcePath(dataSourceId: String, path: String): String {
        if (dataSourceId != localDataSourceId) {
            throw IOException("The original network source is unavailable. Reconnect it and try again.")
        }
        val parsed = runCatching { URI(path) }.getOrNull()
        if (parsed != null && parsed.scheme != null) return path
        if (path.startsWith("/")) return path
        throw LocalDataSourceException(LocalDataSourceError.ITEM_NOT_REACHABLE)
    }

    suspend fun playbackItemFor(file: MediaFileEntry): LibraryPlaybackItem {
        val provider = activeRemoteAdapter ?: localFileSource
            ?: throw IOException("No active file source.")
        val playableUrl = provider.resolvePlayableUrl(file)
        val parentDir = parentDirectoryOf(file.path)
        val discovery = ExternalSubtitleDiscovery {
            val subtitleFiles = runCatching { provider.listSubtitleFiles(parentDir) }.getOrDefault(emptyList())
            ExternalSubtitleAssociation.matching(file.name, subtitleFiles).mapNotNull { candidate ->
                val resolvedSub = runCatching { provider.resolvePlayableUrl(candidate) }.getOrNull()
                    ?: return@mapNotNull null
                val id = LibraryMediaIdentity.localPathFallback(resolvedSub).storageKey
                ResolvedExternalSubtitleSource(
                    id = id,
                    pathOrUrl = resolvedSub,
                    displayName = candidate.name
                )
            }
        }
        return LibraryPlaybackItem(
            id = file.id,
            urlOrPath = playableUrl,
            displayName = file.name,
            sizeInBytes = file.sizeBytes,
            collectionOrigin = MediaCollectionOrigin.SOURCE_DIRECTORY,
            externalSubtitleDiscovery = discovery
        )
    }

    private fun parentDirectoryOf(pathOrUrl: String): String {
        val uri = runCatching { URI(pathOrUrl) }.getOrNull()
        val rawPath = if (uri != null && uri.scheme != null) uri.path.orEmpty() else pathOrUrl
        val parent = rawPath.substringBeforeLast('/', "")
        return parent.ifEmpty { "/" }
    }

    private suspend fun reconnectAndSurfaceFailure(ds: PersistedDataSource) {
        val result = connectToDataSource(ds)
        if (result is RemoteConnectionResult.Failed && activeDataSource?.id == ds.id && activeRemoteAdapter == null && !_state.value.isLoading) {
            _state.value = _state.value.copy(errorMessage = result.failure.sourceConnectionMessage)
        }
    }

    fun addSource(
        config: FileSourceConfig,
        password: String? = null,
        userInitiatedApproval: Boolean = false,
        select: Boolean = _state.value.selectedSourceId == null
    ) {
        ensureInitialSourcesLoaded()
        if (userInitiatedApproval) {
            synchronized(locationCache) {
                locationCache.keys.removeAll { it.startsWith("${config.id}::") }
            }
        }
        saveSourceConfig(config, password)
        if (select) {
            selectSource(config.id, userInitiatedApproval = userInitiatedApproval)
        }
    }

    fun addAndLoadSourceSync(
        config: FileSourceConfig,
        password: String? = null,
        pathOverride: String? = null,
        userInitiatedApproval: Boolean = false
    ): List<MediaFileEntry> {
        ensureInitialSourcesLoaded()
        loadJob?.cancel()
        val previouslyExisted = _state.value.sources.any { it.id == config.id }
        val previousCredential = if (previouslyExisted) credentialStore.get(config.id) else null
        if (!password.isNullOrEmpty() || config.username.isNotEmpty()) {
            credentialStore.put(
                StoredCredential(
                    sourceId = config.id,
                    username = config.username,
                    password = password.orEmpty()
                )
            )
        }
        val targetPath = pathOverride ?: rootLocationPath(config)
        val displayPath = if (config.kind == FileSourceKind.WEBDAV && targetPath.isEmpty()) config.rootPath else targetPath
        val root = BrowseLocation(sourceId = config.id, path = displayPath, title = config.displayName)
        return runCatching {
            if (userInitiatedApproval) {
                trustPolicy.withApprovalWindow {
                    fetchEntriesSync(config, targetPath)
                }
            } else {
                fetchEntriesSync(config, targetPath)
            }
        }.onSuccess { raw ->
            saveSourceConfig(config, password)
            val cacheKey = "${config.id}::$displayPath"
            synchronized(locationCache) { locationCache[cacheKey] = raw }
            val sorted = MediaFileEntrySorter.sort(raw, _state.value.sortKey, _state.value.sortAscending)
            _state.value = _state.value.copy(
                selectedSourceId = config.id,
                navigationStack = listOf(root),
                forwardStack = emptyList(),
                entries = sorted,
                isLoading = false,
                errorMessage = null,
                currentLevelHasSettled = true
            )
        }.onFailure { err ->
            if (!previouslyExisted) {
                credentialStore.remove(config.id)
            } else if (previousCredential != null) {
                credentialStore.put(previousCredential)
            }
            _state.value = _state.value.copy(
                isLoading = false,
                errorMessage = err.message ?: err.javaClass.simpleName,
                currentLevelHasSettled = true
            )
            onSourceError?.invoke(config.displayName, err)
        }.getOrThrow()
    }

    private fun saveSourceConfig(config: FileSourceConfig, password: String?) {
        if (!password.isNullOrEmpty() || config.username.isNotEmpty()) {
            credentialStore.put(
                StoredCredential(
                    sourceId = config.id,
                    username = config.username,
                    password = password.orEmpty()
                )
            )
        }
        val updated = _state.value.sources.filterNot { it.id == config.id } + config
        _state.value = _state.value.copy(sources = updated)
        persistSources(updated)
    }

    private fun rootLocationPath(src: FileSourceConfig): String {
        return if (src.kind == FileSourceKind.WEBDAV) "" else src.rootPath
    }

    fun removeSource(sourceId: String) {
        ensureInitialSourcesLoaded()
        credentialStore.remove(sourceId)
        val updated = _state.value.sources.filterNot { it.id == sourceId }
        val nextSelected = if (_state.value.selectedSourceId == sourceId) updated.firstOrNull()?.id else _state.value.selectedSourceId
        _state.value = _state.value.copy(
            sources = updated,
            selectedSourceId = nextSelected,
            navigationStack = emptyList(),
            entries = emptyList()
        )
        persistSources(updated)
        if (nextSelected != null) {
            selectSource(nextSelected)
        }
    }

    fun reorderSource(fromIndex: Int, toIndex: Int) {
        ensureInitialSourcesLoaded()
        val current = _state.value.sources.toMutableList()
        if (fromIndex !in current.indices || toIndex !in current.indices) return
        val moved = current.removeAt(fromIndex)
        current.add(toIndex, moved)
        _state.value = _state.value.copy(sources = current)
        persistSources(current)
    }

    fun removeSources(sourceIds: Set<String>) {
        ensureInitialSourcesLoaded()
        if (sourceIds.isEmpty()) return
        sourceIds.forEach { credentialStore.remove(it) }
        val updated = _state.value.sources.filterNot { it.id in sourceIds }
        val currentSelected = _state.value.selectedSourceId
        val nextSelected = if (currentSelected in sourceIds) updated.firstOrNull()?.id else currentSelected
        _state.value = _state.value.copy(
            sources = updated,
            selectedSourceId = nextSelected,
            navigationStack = if (currentSelected in sourceIds) emptyList() else _state.value.navigationStack,
            forwardStack = if (currentSelected in sourceIds) emptyList() else _state.value.forwardStack,
            entries = if (currentSelected in sourceIds) emptyList() else _state.value.entries
        )
        persistSources(updated)
        if (currentSelected in sourceIds && nextSelected != null) {
            selectSource(nextSelected)
        }
    }

    fun selectSource(sourceId: String, userInitiatedApproval: Boolean = false) {
        val src = _state.value.sources.firstOrNull { it.id == sourceId } ?: return
        val root = BrowseLocation(sourceId = src.id, path = rootLocationPath(src), title = src.displayName)
        _state.value = _state.value.copy(
            selectedSourceId = src.id,
            navigationStack = listOf(root),
            forwardStack = emptyList(),
            errorMessage = null,
            currentLevelHasSettled = false
        )
        loadLocation(src, root, isRefresh = false, userInitiatedApproval = userInitiatedApproval)
    }

    fun openDirectory(entry: MediaFileEntry) {
        if (!entry.isDirectory) return
        val src = _state.value.sources.firstOrNull { it.id == entry.sourceId } ?: return
        val next = BrowseLocation(sourceId = src.id, path = entry.path, title = entry.name)
        _state.value = _state.value.copy(
            navigationStack = _state.value.navigationStack + next,
            forwardStack = emptyList(),
            errorMessage = null,
            currentLevelHasSettled = false
        )
        loadLocation(src, next, isRefresh = false)
    }

    fun navigateUp(): Boolean {
        val stack = _state.value.navigationStack
        if (stack.size <= 1) return false
        val poppedTop = stack.last()
        val popped = stack.dropLast(1)
        val loc = popped.last()
        val src = _state.value.sources.firstOrNull { it.id == loc.sourceId } ?: return false
        _state.value = _state.value.copy(
            navigationStack = popped,
            forwardStack = _state.value.forwardStack + poppedTop,
            errorMessage = null,
            currentLevelHasSettled = false
        )
        loadLocation(src, loc, isRefresh = false)
        return true
    }

    fun navigateForward(): Boolean {
        val fwd = _state.value.forwardStack
        if (fwd.isEmpty()) return false
        val target = fwd.last()
        val src = _state.value.sources.firstOrNull { it.id == target.sourceId } ?: return false
        _state.value = _state.value.copy(
            navigationStack = _state.value.navigationStack + target,
            forwardStack = fwd.dropLast(1),
            errorMessage = null,
            currentLevelHasSettled = false
        )
        loadLocation(src, target, isRefresh = false)
        return true
    }

    fun refreshCurrentLocation() {
        val loc = _state.value.currentLocation ?: return
        val src = _state.value.sources.firstOrNull { it.id == loc.sourceId } ?: return
        synchronized(locationCache) { locationCache.remove("${src.id}::${loc.path}") }
        loadLocation(src, loc, isRefresh = true)
    }

    fun setSort(sortKey: FileSortKey, ascending: Boolean = true) {
        val allowed = _state.value.availableSortKeys
        val chosen = if (sortKey in allowed) sortKey else FileSortKey.NAME
        val sorted = MediaFileEntrySorter.sort(_state.value.entries, chosen, ascending)
        _state.value = _state.value.copy(sortKey = chosen, sortAscending = ascending, entries = sorted)
    }

    fun openByteSourceFor(entry: MediaFileEntry): MediaByteSource? {
        ensureInitialSourcesLoaded()
        val document = entry.contentUri?.trim().orEmpty()
        if (document.isNotEmpty()) {
            val resolver = contentResolver
                ?: throw IOException(SafDocuments.DOCUMENT_UNAVAILABLE_MESSAGE)
            val declaredLength = entry.sizeBytes.takeIf { it > 0L }
            return SafDocuments.openByteSource(resolver, document, entry.sourceId, declaredLength)
        }
        val src = _state.value.sources.firstOrNull { it.id == entry.sourceId } ?: return null
        val cred = credentialStore.get(src.id)
        return when (src.kind) {
            FileSourceKind.LOCAL_FOLDER -> LocalFileDataSourceAdapter(src.id).openByteSource(entry.path)
            FileSourceKind.SMB -> {
                val effectiveEntry = resolveCachedRemoteEntryMetadata(src.id, entry)
                val raw = SmbDataSourceAdapter(
                    sourceId = src.id,
                    host = src.host,
                    share = src.shareName,
                    username = cred?.username ?: src.username,
                    password = cred?.password,
                    port = src.port
                ).openByteSource(entry.path)
                wrapWithContainerIndexIfAvailable(src, effectiveEntry, raw)
            }
            FileSourceKind.WEBDAV -> {
                val effectiveEntry = resolveCachedRemoteEntryMetadata(src.id, entry)
                val knownLength = effectiveEntry.sizeBytes.takeIf { it > 0L }
                val raw = WebDavDataSourceAdapter(
                    sourceId = src.id,
                    baseUrl = "${src.scheme}://${src.host}:${src.port}${src.rootPath}",
                    username = cred?.username ?: src.username,
                    password = cred?.password,
                    trustPolicy = trustPolicy,
                    cleartextPolicy = cleartextPolicy
                ).openByteSource(entry.path, knownLength = knownLength)
                wrapWithContainerIndexIfAvailable(src, effectiveEntry, raw)
            }
        }
    }

    private fun resolveCachedRemoteEntryMetadata(sourceId: String, entry: MediaFileEntry): MediaFileEntry {
        if (entry.sizeBytes > 0L || !entry.remoteEntityTag.isNullOrBlank() || entry.modifiedEpochSecNullable != null) {
            return entry
        }
        val normalizedTarget = entry.path.replace('\\', '/').trim('/')
        val fromCurrent = _state.value.entries.firstOrNull {
            !it.isDirectory && it.sourceId == sourceId && it.path.replace('\\', '/').trim('/') == normalizedTarget
        }
        if (fromCurrent != null) {
            return entry.copy(
                sizeBytes = fromCurrent.sizeBytes,
                modifiedEpochSec = fromCurrent.modifiedEpochSec,
                remoteEntityTag = fromCurrent.remoteEntityTag,
                modifiedEpochSecNullable = fromCurrent.modifiedEpochSecNullable
            )
        }
        val fromLocationCache = synchronized(locationCache) {
            locationCache.entries.asSequence()
                .filter { it.key.startsWith("$sourceId::") }
                .flatMap { it.value.asSequence() }
                .firstOrNull {
                    !it.isDirectory && it.sourceId == sourceId && it.path.replace('\\', '/').trim('/') == normalizedTarget
                }
        }
        return if (fromLocationCache != null) {
            entry.copy(
                sizeBytes = fromLocationCache.sizeBytes,
                modifiedEpochSec = fromLocationCache.modifiedEpochSec,
                remoteEntityTag = fromLocationCache.remoteEntityTag,
                modifiedEpochSecNullable = fromLocationCache.modifiedEpochSecNullable
            )
        } else {
            entry
        }
    }

    private fun wrapWithContainerIndexIfAvailable(
        src: FileSourceConfig,
        entry: MediaFileEntry,
        delegate: MediaByteSource
    ): MediaByteSource {
        val cache = containerIndexCache ?: return delegate
        val trimmedPath = entry.path.replace('\\', '/').trim('/')
        val canonicalPath = if (trimmedPath.isEmpty()) "/" else "/$trimmedPath"
        val revision = VersionedMediaIdentity.remote(
            sourceKey = src.id,
            canonicalPath = canonicalPath,
            entityTag = entry.remoteEntityTag,
            sizeInBytes = entry.sizeBytes,
            modifiedAtEpochSeconds = entry.modifiedEpochSecNullable?.toDouble()
        )?.contentRevision ?: ContentRevision.remote(
            entityTag = "${src.id}:$canonicalPath",
            sizeInBytes = entry.sizeBytes
        )
        return ContainerIndexMediaByteSource(
            delegate = delegate,
            cache = cache,
            contentRevision = revision,
            knownLengthHint = entry.sizeBytes.takeIf { it > 0L }
        )
    }

    fun reportError(message: String) {
        _state.value = _state.value.copy(errorMessage = message)
    }

    fun resetCleanState() {
        synchronized(initialLoadLock) {
            initialSourcesLoaded = true
        }
        loadJob?.cancel()
        _state.value.sources.forEach { credentialStore.remove(it.id) }
        synchronized(locationCache) { locationCache.clear() }
        sourcesFile?.delete()
        _state.value = FilesBrowserUiState()
    }

    fun resetTransientSources() {
        ensureInitialSourcesLoaded()
        val current = _state.value
        val persisted = current.sources.filter { it.kind.isPersistedSource }
        if (persisted.size == current.sources.size) return
        val keptIds = persisted.mapTo(HashSet()) { it.id }
        val nextSelected = current.selectedSourceId?.takeIf { it in keptIds } ?: persisted.firstOrNull()?.id
        _state.value = current.copy(
            sources = persisted,
            selectedSourceId = nextSelected,
            navigationStack = if (current.selectedSourceId in keptIds) current.navigationStack else emptyList(),
            forwardStack = if (current.selectedSourceId in keptIds) current.forwardStack else emptyList(),
            entries = if (current.selectedSourceId in keptIds) current.entries else emptyList(),
            errorMessage = null
        )
    }

    fun reloadPersistedSources() {
        synchronized(initialLoadLock) {
            initialSourcesLoaded = true
            loadJob?.cancel()
            synchronized(locationCache) { locationCache.clear() }
            _state.value = FilesBrowserUiState(
                sortKey = _state.value.sortKey,
                sortAscending = _state.value.sortAscending
            )
            loadSavedSources()
        }
    }

    private fun loadLocation(
        src: FileSourceConfig,
        loc: BrowseLocation,
        isRefresh: Boolean,
        userInitiatedApproval: Boolean = false
    ) {
        loadJob?.cancel()
        val cacheKey = "${src.id}::${loc.path}"
        val cached = synchronized(locationCache) { locationCache[cacheKey] }
        if (cached != null) {
            val sortedCached = MediaFileEntrySorter.sort(cached, _state.value.sortKey, _state.value.sortAscending)
            _state.value = _state.value.copy(
                entries = sortedCached,
                isLoading = false,
                errorMessage = null,
                currentLevelHasSettled = true
            )
        } else {
            _state.value = _state.value.copy(
                entries = if (isRefresh) _state.value.entries else emptyList(),
                isLoading = true,
                errorMessage = null,
                currentLevelHasSettled = isRefresh && _state.value.currentLevelHasSettled
            )
        }
        loadJob = scope.launch {
            runCatching {
                if (userInitiatedApproval) {
                    trustPolicy.withApprovalWindow {
                        fetchEntriesSync(src, loc.path)
                    }
                } else {
                    fetchEntriesSync(src, loc.path)
                }
            }.onSuccess { raw ->
                synchronized(locationCache) { locationCache[cacheKey] = raw }
                val latest = _state.value.currentLocation
                if (latest?.sourceId == loc.sourceId && latest.path == loc.path) {
                    val sorted = MediaFileEntrySorter.sort(raw, _state.value.sortKey, _state.value.sortAscending)
                    _state.value = _state.value.copy(
                        entries = sorted,
                        isLoading = false,
                        errorMessage = null,
                        currentLevelHasSettled = true
                    )
                }
            }.onFailure { err ->
                val latest = _state.value.currentLocation
                if (latest?.sourceId == loc.sourceId && latest.path == loc.path) {
                    _state.value = _state.value.copy(
                        entries = cached ?: emptyList(),
                        isLoading = false,
                        errorMessage = err.message ?: err.javaClass.simpleName,
                        currentLevelHasSettled = true
                    )
                }
                onSourceError?.invoke(src.displayName, err)
            }
        }
    }

    fun fetchEntriesSync(src: FileSourceConfig, path: String): List<MediaFileEntry> {
        val cred = credentialStore.get(src.id)
        return when (src.kind) {
            FileSourceKind.LOCAL_FOLDER -> LocalFileDataSourceAdapter(src.id).listDirectory(path)
            FileSourceKind.SMB -> SmbDataSourceAdapter(
                sourceId = src.id,
                host = src.host,
                share = src.shareName,
                username = cred?.username ?: src.username,
                password = cred?.password,
                port = src.port
            ).listDirectory(path)
            FileSourceKind.WEBDAV -> WebDavDataSourceAdapter(
                sourceId = src.id,
                baseUrl = "${src.scheme}://${src.host}:${src.port}${src.rootPath}",
                username = cred?.username ?: src.username,
                password = cred?.password,
                trustPolicy = trustPolicy,
                cleartextPolicy = cleartextPolicy
            ).listDirectory(path)
        }
    }

    private fun loadSavedSources() {
        val f = sourcesFile ?: return
        if (!f.exists()) return
        runCatching {
            val stored = json.decodeFromString(ListSerializer(FileSourceConfig.serializer()), f.readText(Charsets.UTF_8))
            val kept = stored.filter { it.kind.isPersistedSource }
            _state.value = _state.value.copy(sources = kept)
            if (kept.size != stored.size) {
                persistSources(kept)
            }
            if (kept.isNotEmpty() && _state.value.selectedSourceId == null) {
                selectSource(kept.first().id)
            }
        }
    }

    private fun persistSources(sources: List<FileSourceConfig>) {
        val f = sourcesFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            f.writeText(json.encodeToString(ListSerializer(FileSourceConfig.serializer()), sources), Charsets.UTF_8)
        }
    }

    companion object {
        fun connectionFailure(error: Throwable): RemoteConnectionFailure {
            if (error is RemoteConnectionFailureException) return error.failure
            if (error is ConnectionInfoException) return RemoteConnectionFailure.INVALID_ADDRESS
            if (error is WebDavError) {
                return when (error) {
                    is WebDavError.RequestFailed -> if (error.statusCode == 401 || error.statusCode == 403) {
                        RemoteConnectionFailure.CREDENTIALS_REJECTED
                    } else {
                        RemoteConnectionFailure.SERVER_UNREACHABLE
                    }
                    is WebDavError.InvalidConnectionInfo -> RemoteConnectionFailure.INVALID_ADDRESS
                    is WebDavError.NotConnected,
                    is WebDavError.InvalidResponse,
                    is WebDavError.MalformedResponse,
                    is WebDavError.StreamingFailed -> RemoteConnectionFailure.SERVER_UNREACHABLE
                }
            }
            if (error is SmbError) return SmbDataSourceAdapter.connectionFailure(error)
            var current: Throwable? = error
            val visited = mutableSetOf<Throwable>()
            while (current != null && visited.add(current)) {
                if (current is UrlFailureException) {
                    return when (current.code) {
                        UrlFailureCode.USER_AUTHENTICATION_REQUIRED,
                        UrlFailureCode.USER_CANCELLED_AUTHENTICATION -> RemoteConnectionFailure.CREDENTIALS_REJECTED
                        UrlFailureCode.BAD_URL,
                        UrlFailureCode.UNSUPPORTED_URL -> RemoteConnectionFailure.INVALID_ADDRESS
                        else -> RemoteConnectionFailure.SERVER_UNREACHABLE
                    }
                }
                current = current.cause
            }
            return RemoteConnectionFailure.SERVER_UNREACHABLE
        }

        private fun isNetworkRecoverableError(error: Throwable): Boolean {
            if (error is SmbError.NetworkFailed || error is SmbError.NotConnected) return true
            if (error is WebDavError.NotConnected) return true
            if (error is WebDavError.RequestFailed && error.statusCode >= 500) return true
            return error is UrlFailureException || error is IOException
        }
    }
}
