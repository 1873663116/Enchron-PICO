package com.xiongzhipeng.enchron.medialibrary

import com.xiongzhipeng.enchron.mediasource.CleartextExposurePolicy
import com.xiongzhipeng.enchron.mediasource.CredentialStore
import com.xiongzhipeng.enchron.mediasource.InMemoryCredentialStore
import com.xiongzhipeng.enchron.mediasource.MediaByteSource
import com.xiongzhipeng.enchron.mediasource.ServerTrustPolicy
import com.xiongzhipeng.enchron.mediasource.StoredCredential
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
    val virtualLibraryEntries: List<MediaFileEntry> = emptyList(),
    val sortKey: FileSortKey = FileSortKey.NAME,
    val sortAscending: Boolean = true,
    val isLoading: Boolean = false,
    val errorMessage: String? = null
) {
    val currentLocation: BrowseLocation?
        get() = navigationStack.lastOrNull()

    val canNavigateBack: Boolean
        get() = navigationStack.size > 1

    val canNavigateForward: Boolean
        get() = forwardStack.isNotEmpty()

    val availableSortKeys: List<FileSortKey>
        get() = MediaFileEntrySorter.availableSortKeys(entries)
}

class FilesBrowsingController(
    private val credentialStore: CredentialStore = InMemoryCredentialStore(),
    private val trustPolicy: ServerTrustPolicy = ServerTrustPolicy(),
    private val cleartextPolicy: CleartextExposurePolicy = CleartextExposurePolicy(),
    private val sourcesFile: File? = null,
    private val onSourceError: ((sourceTitle: String, error: Throwable) -> Unit)? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val locationCache = LinkedHashMap<String, List<MediaFileEntry>>()
    @Volatile
    private var loadJob: Job? = null

    private val _state = MutableStateFlow(FilesBrowserUiState())
    val state: StateFlow<FilesBrowserUiState> = _state.asStateFlow()

    init {
        loadSavedSources()
    }

    fun addSource(config: FileSourceConfig, password: String? = null) {
        saveSourceConfig(config, password)
        if (_state.value.selectedSourceId == null) {
            selectSource(config.id)
        }
    }

    fun addAndLoadSourceSync(
        config: FileSourceConfig,
        password: String? = null,
        pathOverride: String? = null
    ): List<MediaFileEntry> {
        loadJob?.cancel()
        saveSourceConfig(config, password)
        val targetPath = pathOverride ?: rootLocationPath(config)
        val displayPath = if (config.kind == FileSourceKind.WEBDAV && targetPath.isEmpty()) config.rootPath else targetPath
        val root = BrowseLocation(sourceId = config.id, path = displayPath, title = config.displayName)
        return runCatching {
            fetchEntriesSync(config, targetPath)
        }.onSuccess { raw ->
            val cacheKey = "${config.id}::$displayPath"
            synchronized(locationCache) { locationCache[cacheKey] = raw }
            val sorted = MediaFileEntrySorter.sort(raw, _state.value.sortKey, _state.value.sortAscending)
            _state.value = _state.value.copy(
                selectedSourceId = config.id,
                navigationStack = listOf(root),
                forwardStack = emptyList(),
                entries = sorted,
                isLoading = false,
                errorMessage = null
            )
        }.onFailure { err ->
            _state.value = _state.value.copy(
                selectedSourceId = config.id,
                navigationStack = listOf(root),
                forwardStack = emptyList(),
                entries = emptyList(),
                isLoading = false,
                errorMessage = err.message ?: err.javaClass.simpleName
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
        val current = _state.value.sources.toMutableList()
        if (fromIndex !in current.indices || toIndex !in current.indices) return
        val moved = current.removeAt(fromIndex)
        current.add(toIndex, moved)
        _state.value = _state.value.copy(sources = current)
        persistSources(current)
    }

    fun removeSources(sourceIds: Set<String>) {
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

    fun selectSource(sourceId: String) {
        val src = _state.value.sources.firstOrNull { it.id == sourceId } ?: return
        val root = BrowseLocation(sourceId = src.id, path = rootLocationPath(src), title = src.displayName)
        _state.value = _state.value.copy(
            selectedSourceId = src.id,
            navigationStack = listOf(root),
            forwardStack = emptyList(),
            errorMessage = null
        )
        loadLocation(src, root)
    }

    fun openDirectory(entry: MediaFileEntry) {
        if (!entry.isDirectory) return
        val src = _state.value.sources.firstOrNull { it.id == entry.sourceId } ?: return
        val next = BrowseLocation(sourceId = src.id, path = entry.path, title = entry.name)
        _state.value = _state.value.copy(
            navigationStack = _state.value.navigationStack + next,
            forwardStack = emptyList(),
            errorMessage = null
        )
        loadLocation(src, next)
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
            errorMessage = null
        )
        loadLocation(src, loc)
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
            errorMessage = null
        )
        loadLocation(src, target)
        return true
    }

    fun refreshCurrentLocation() {
        val loc = _state.value.currentLocation ?: return
        val src = _state.value.sources.firstOrNull { it.id == loc.sourceId } ?: return
        synchronized(locationCache) { locationCache.remove("${src.id}::${loc.path}") }
        loadLocation(src, loc)
    }

    fun createLocalSubfolder(folderName: String): Boolean {
        val clean = folderName.trim()
        if (clean.isEmpty() || clean.contains('/')) return false
        val loc = _state.value.currentLocation ?: return false
        val src = _state.value.sources.firstOrNull { it.id == loc.sourceId } ?: return false
        if (src.kind != FileSourceKind.LOCAL_FOLDER) return false
        val targetDir = File(loc.path, clean)
        val ok = targetDir.mkdirs() || targetDir.isDirectory
        if (ok) refreshCurrentLocation()
        return ok
    }

    fun renameLocalEntry(entry: MediaFileEntry, newName: String): Boolean {
        val clean = newName.trim()
        if (clean.isEmpty() || clean.contains('/')) return false
        val src = _state.value.sources.firstOrNull { it.id == entry.sourceId } ?: return false
        if (src.kind != FileSourceKind.LOCAL_FOLDER) return false
        val file = File(entry.path)
        val dest = File(file.parentFile, clean)
        val ok = file.exists() && !dest.exists() && file.renameTo(dest)
        if (ok) refreshCurrentLocation()
        return ok
    }

    fun removeLocalEntries(entries: List<MediaFileEntry>): Boolean {
        if (entries.isEmpty()) return false
        var anyRemoved = false
        entries.forEach { entry ->
            val src = _state.value.sources.firstOrNull { it.id == entry.sourceId }
            if (src?.kind == FileSourceKind.LOCAL_FOLDER) {
                val f = File(entry.path)
                val deleted = if (f.isDirectory) f.deleteRecursively() else f.delete()
                if (deleted) anyRemoved = true
            }
        }
        if (anyRemoved) refreshCurrentLocation()
        return anyRemoved
    }

    fun addRemoteEntryToLibrary(entry: MediaFileEntry) {
        val updated = (_state.value.virtualLibraryEntries.filterNot { it.id == entry.id }) + entry
        _state.value = _state.value.copy(virtualLibraryEntries = updated)
    }

    fun setSort(sortKey: FileSortKey, ascending: Boolean = true) {
        val allowed = _state.value.availableSortKeys
        val chosen = if (sortKey in allowed) sortKey else FileSortKey.NAME
        val sorted = MediaFileEntrySorter.sort(_state.value.entries, chosen, ascending)
        _state.value = _state.value.copy(sortKey = chosen, sortAscending = ascending, entries = sorted)
    }

    fun openByteSourceFor(entry: MediaFileEntry): MediaByteSource? {
        val src = _state.value.sources.firstOrNull { it.id == entry.sourceId } ?: return null
        val cred = credentialStore.get(src.id)
        return when (src.kind) {
            FileSourceKind.LOCAL_FOLDER -> LocalFileDataSourceAdapter(src.id).openByteSource(entry.path)
            FileSourceKind.SMB -> SmbDataSourceAdapter(
                sourceId = src.id,
                host = src.host,
                share = src.shareName,
                username = cred?.username ?: src.username,
                password = cred?.password,
                port = src.port
            ).openByteSource(entry.path)
            FileSourceKind.WEBDAV -> WebDavDataSourceAdapter(
                sourceId = src.id,
                baseUrl = "${src.scheme}://${src.host}:${src.port}${src.rootPath}",
                username = cred?.username ?: src.username,
                password = cred?.password,
                trustPolicy = trustPolicy,
                cleartextPolicy = cleartextPolicy
            ).openByteSource(entry.path, knownLength = entry.sizeBytes.takeIf { it > 0L })
        }
    }

    fun refreshVirtualMediaLibrary() {
        scope.launch {
            val aggregated = mutableListOf<MediaFileEntry>()
            for (src in _state.value.sources) {
                val list = runCatching { fetchEntriesSync(src, rootLocationPath(src)) }.getOrDefault(emptyList())
                aggregated.addAll(list.filter { it.isVideoFile || it.isBluRayDisc })
            }
            val sorted = MediaFileEntrySorter.sort(aggregated, FileSortKey.NAME, ascending = true)
            _state.value = _state.value.copy(virtualLibraryEntries = sorted)
        }
    }

    fun resetCleanState() {
        loadJob?.cancel()
        _state.value.sources.forEach { credentialStore.remove(it.id) }
        synchronized(locationCache) { locationCache.clear() }
        sourcesFile?.delete()
        _state.value = FilesBrowserUiState()
    }

    private fun loadLocation(src: FileSourceConfig, loc: BrowseLocation) {
        loadJob?.cancel()
        val cacheKey = "${src.id}::${loc.path}"
        val cached = synchronized(locationCache) { locationCache[cacheKey] }
        if (cached != null) {
            val sortedCached = MediaFileEntrySorter.sort(cached, _state.value.sortKey, _state.value.sortAscending)
            _state.value = _state.value.copy(entries = sortedCached, isLoading = false, errorMessage = null)
        } else {
            _state.value = _state.value.copy(entries = emptyList(), isLoading = true, errorMessage = null)
        }
        loadJob = scope.launch {
            runCatching {
                fetchEntriesSync(src, loc.path)
            }.onSuccess { raw ->
                synchronized(locationCache) { locationCache[cacheKey] = raw }
                val latest = _state.value.currentLocation
                if (latest?.sourceId == loc.sourceId && latest.path == loc.path) {
                    val sorted = MediaFileEntrySorter.sort(raw, _state.value.sortKey, _state.value.sortAscending)
                    _state.value = _state.value.copy(entries = sorted, isLoading = false, errorMessage = null)
                }
            }.onFailure { err ->
                val latest = _state.value.currentLocation
                if (latest?.sourceId == loc.sourceId && latest.path == loc.path) {
                    _state.value = _state.value.copy(
                        entries = cached ?: emptyList(),
                        isLoading = false,
                        errorMessage = err.message ?: err.javaClass.simpleName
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
            val list = json.decodeFromString(ListSerializer(FileSourceConfig.serializer()), f.readText(Charsets.UTF_8))
            _state.value = _state.value.copy(sources = list)
            if (list.isNotEmpty() && _state.value.selectedSourceId == null) {
                selectSource(list.first().id)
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
}
