package com.xiongzhipeng.enchron.mediaserver

import com.xiongzhipeng.enchron.mediasource.CleartextExposurePolicy
import com.xiongzhipeng.enchron.mediasource.ContainerIndexCache
import com.xiongzhipeng.enchron.mediasource.ContainerIndexMediaByteSource
import com.xiongzhipeng.enchron.mediasource.ContentRevision
import com.xiongzhipeng.enchron.mediasource.CredentialStore
import com.xiongzhipeng.enchron.mediasource.InMemoryCredentialStore
import com.xiongzhipeng.enchron.mediasource.MediaIdentity
import com.xiongzhipeng.enchron.mediasource.ServerTrustPolicy
import com.xiongzhipeng.enchron.mediasource.StoredCredential
import com.xiongzhipeng.enchron.mediasource.TrackPreferenceScope
import com.xiongzhipeng.enchron.playback.ExternalSubtitleCandidate
import com.xiongzhipeng.enchron.playback.MediaOriginKind
import com.xiongzhipeng.enchron.playback.PlaybackLaunchQueue
import com.xiongzhipeng.enchron.playback.PlaybackProgressEventName
import com.xiongzhipeng.enchron.playback.PlaybackQueueItem
import com.xiongzhipeng.enchron.playback.PlaybackSessionProgressReporter
import com.xiongzhipeng.enchron.playback.ViewingStateAuthority
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

data class MediaServerHomeShelf(
    val id: String,
    val title: String,
    val isStillShelf: Boolean,
    val items: List<MediaServerItem>
)

data class MediaServerUiState(
    val servers: List<MediaServerConfig> = emptyList(),
    val selectedServerId: String? = null,
    val libraries: List<MediaServerLibrary> = emptyList(),
    val selectedLibraryId: String? = null,
    val sortAlphabetical: Boolean = false,
    val continueWatching: List<MediaServerItem> = emptyList(),
    val homeShelves: List<MediaServerHomeShelf> = emptyList(),
    val items: List<MediaServerItem> = emptyList(),
    val selectedItemDetail: MediaServerItem? = null,
    val detailBundle: MediaServerDetailBundle? = null,
    val isLoading: Boolean = false,
    val errorMessage: String? = null
)

data class MediaServerSyncResult(
    val libraries: List<MediaServerLibrary>,
    val continueWatching: List<MediaServerItem>,
    val homeShelves: List<MediaServerHomeShelf>,
    val items: List<MediaServerItem>
)

class MediaServerController(
    private val credentialStore: CredentialStore = InMemoryCredentialStore(),
    private val trustPolicyProvider: () -> ServerTrustPolicy,
    private val cleartextPolicy: CleartextExposurePolicy = CleartextExposurePolicy(),
    private val serversFile: File? = null,
    deferInitialLoad: Boolean = false,
    private val containerIndexCacheProvider: () -> ContainerIndexCache? = { null }
) {
    constructor(
        credentialStore: CredentialStore = InMemoryCredentialStore(),
        trustPolicy: ServerTrustPolicy = ServerTrustPolicy(),
        cleartextPolicy: CleartextExposurePolicy = CleartextExposurePolicy(),
        serversFile: File? = null
    ) : this(
        credentialStore = credentialStore,
        trustPolicyProvider = { trustPolicy },
        cleartextPolicy = cleartextPolicy,
        serversFile = serversFile,
        deferInitialLoad = false
    )

    private val trustPolicy: ServerTrustPolicy by lazy { trustPolicyProvider() }
    private val initialLoadLock = Any()
    @Volatile
    private var initialServersLoaded: Boolean = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val libraryCache = LinkedHashMap<String, List<MediaServerItem>>()
    @Volatile
    private var loadJob: Job? = null
    @Volatile
    private var detailRequestId: Long = 0L

    private val _state = MutableStateFlow(MediaServerUiState())
    val state: StateFlow<MediaServerUiState> = _state.asStateFlow()

    init {
        if (!deferInitialLoad) {
            ensureInitialServersLoaded()
        }
    }

    fun prewarm() {
        ensureInitialServersLoaded()
    }

    private fun ensureInitialServersLoaded() {
        if (initialServersLoaded) return
        synchronized(initialLoadLock) {
            if (initialServersLoaded) return
            initialServersLoaded = true
            loadSavedServers()
        }
    }

    fun addOrUpdateServer(config: MediaServerConfig, accessToken: String, username: String = "", userId: String = config.userId) {
        ensureInitialServersLoaded()
        val resolved = saveServerConfig(config, accessToken, username, userId)
        if (_state.value.selectedServerId == null) {
            selectServer(resolved.id)
        }
    }

    fun connectAndLoadServerSync(
        config: MediaServerConfig,
        accessToken: String,
        username: String = "",
        userId: String = config.userId
    ): MediaServerSyncResult {
        ensureInitialServersLoaded()
        loadJob?.cancel()
        val resolved = saveServerConfig(config, accessToken, username, userId)
        return runCatching {
            fetchServerSnapshotSync(resolved, accessToken, userId)
        }.onSuccess { res ->
            _state.value = _state.value.copy(
                selectedServerId = resolved.id,
                libraries = res.libraries,
                selectedLibraryId = null,
                continueWatching = res.continueWatching,
                homeShelves = res.homeShelves,
                items = res.items,
                selectedItemDetail = null,
                detailBundle = null,
                isLoading = false,
                errorMessage = null
            )
        }.onFailure { err ->
            _state.value = _state.value.copy(
                selectedServerId = resolved.id,
                isLoading = false,
                errorMessage = err.message ?: err.javaClass.simpleName
            )
        }.getOrThrow()
    }

    private fun saveServerConfig(
        config: MediaServerConfig,
        accessToken: String,
        username: String,
        userId: String
    ): MediaServerConfig {
        val resolved = config.copy(userId = userId)
        credentialStore.put(
            StoredCredential(
                sourceId = resolved.id,
                username = username,
                accessToken = accessToken,
                userId = userId
            )
        )
        val updated = _state.value.servers.filterNot { it.id == resolved.id } + resolved
        _state.value = _state.value.copy(servers = updated)
        persistServers(updated)
        return resolved
    }

    private fun fetchServerSnapshotSync(
        srv: MediaServerConfig,
        accessToken: String?,
        userIdOverride: String?
    ): MediaServerSyncResult {
        val uid = userIdOverride?.ifBlank { srv.userId } ?: srv.userId
        return when (srv.kind) {
            MediaServerKind.EMBY, MediaServerKind.JELLYFIN -> {
                val client = MediaBrowserClient(srv, accessToken, trustPolicy, cleartextPolicy)
                val libs = client.listLibraries(uid)
                val resume = runCatching { client.listContinueWatching(uid) }.getOrDefault(emptyList())
                val nextUp = runCatching { client.listHomeNextUp(uid) }.getOrDefault(emptyList())
                val shelves = buildList {
                    if (resume.isNotEmpty()) {
                        add(MediaServerHomeShelf("continue", "Continue Watching", true, resume))
                    }
                    if (nextUp.isNotEmpty()) {
                        add(MediaServerHomeShelf("nextup", "Next Up", false, nextUp))
                    }
                    libs.forEach { lib ->
                        val latest = runCatching { client.listLatest(uid, lib.id) }.getOrDefault(emptyList())
                        if (latest.isNotEmpty()) {
                            add(MediaServerHomeShelf("latest_${lib.id}", "Recently Added in ${lib.title}", false, latest))
                        }
                    }
                }
                val allItems = libs.flatMap { lib ->
                    runCatching { client.listItems(userId = uid, parentId = lib.id) }.getOrDefault(emptyList())
                }.distinctBy { it.id }
                MediaServerSyncResult(libs, resume, shelves, allItems)
            }
            MediaServerKind.PLEX -> {
                val client = PlexClient(srv, accessToken, trustPolicy = trustPolicy, cleartextPolicy = cleartextPolicy)
                val libs = client.listLibraries()
                val resume = runCatching { client.listContinueWatching() }.getOrDefault(emptyList())
                val nextUp = runCatching { client.listOnDeck() }.getOrDefault(emptyList())
                val allItems = mutableListOf<MediaServerItem>()
                val shelves = buildList {
                    if (resume.isNotEmpty()) {
                        add(MediaServerHomeShelf("continue", "Continue Watching", true, resume))
                    }
                    if (nextUp.isNotEmpty()) {
                        add(MediaServerHomeShelf("nextup", "Next Up", false, nextUp))
                    }
                    libs.forEach { lib ->
                        val latest = runCatching { client.listLatest(lib.id) }.getOrDefault(emptyList())
                        val sectionItems = runCatching { client.listSectionItems(lib.id) }.getOrDefault(emptyList())
                        allItems.addAll(sectionItems)
                        val preview = if (latest.isNotEmpty()) latest else sectionItems.take(20)
                        if (preview.isNotEmpty()) {
                            add(MediaServerHomeShelf("latest_${lib.id}", "Recently Added in ${lib.title}", false, preview))
                        }
                    }
                }
                MediaServerSyncResult(libs, resume, shelves, allItems.distinctBy { it.id })
            }
        }
    }

    fun authenticateServer(config: MediaServerConfig, username: String, password: String): MediaServerAuthSession {
        return MediaBrowserClient(config, null, trustPolicy, cleartextPolicy).authenticateByName(username, password)
    }

    fun removeServer(serverId: String) {
        ensureInitialServersLoaded()
        credentialStore.remove(serverId)
        synchronized(libraryCache) {
            val keysToRemove = libraryCache.keys.filter { it.startsWith("$serverId::") }
            keysToRemove.forEach { libraryCache.remove(it) }
        }
        val updated = _state.value.servers.filterNot { it.id == serverId }
        _state.value = _state.value.copy(
            servers = updated,
            selectedServerId = if (_state.value.selectedServerId == serverId) updated.firstOrNull()?.id else _state.value.selectedServerId,
            libraries = emptyList(),
            homeShelves = emptyList(),
            items = emptyList(),
            continueWatching = emptyList(),
            selectedItemDetail = null,
            detailBundle = null
        )
        persistServers(updated)
    }

    fun selectServer(serverId: String) {
        val srv = _state.value.servers.firstOrNull { it.id == serverId } ?: return
        loadJob?.cancel()
        _state.value = _state.value.copy(
            selectedServerId = srv.id,
            selectedLibraryId = null,
            selectedItemDetail = null,
            detailBundle = null,
            isLoading = true,
            errorMessage = null
        )
        loadJob = scope.launch {
            runCatching {
                val cred = credentialStore.get(srv.id)
                fetchServerSnapshotSync(srv, cred?.accessToken, cred?.userId)
            }.onSuccess { res ->
                if (_state.value.selectedServerId == srv.id && _state.value.selectedLibraryId == null) {
                    _state.value = _state.value.copy(
                        libraries = res.libraries,
                        selectedLibraryId = null,
                        continueWatching = res.continueWatching,
                        homeShelves = res.homeShelves,
                        items = res.items,
                        isLoading = false,
                        errorMessage = null
                    )
                }
            }.onFailure { err ->
                if (_state.value.selectedServerId == srv.id && _state.value.selectedLibraryId == null) {
                    _state.value = _state.value.copy(
                        isLoading = false,
                        errorMessage = err.message ?: err.javaClass.simpleName
                    )
                }
            }
        }
    }

    fun selectLibrary(libraryId: String, sortAlphabeticalOverride: Boolean? = null) {
        val srv = _state.value.servers.firstOrNull { it.id == _state.value.selectedServerId } ?: return
        loadJob?.cancel()
        val alphabetical = sortAlphabeticalOverride ?: _state.value.sortAlphabetical
        val cacheKey = "${srv.id}::$libraryId::$alphabetical"
        val cached = synchronized(libraryCache) { libraryCache[cacheKey] }
        _state.value = _state.value.copy(
            selectedLibraryId = libraryId,
            sortAlphabetical = alphabetical,
            selectedItemDetail = null,
            detailBundle = null,
            items = cached ?: emptyList(),
            isLoading = cached == null,
            errorMessage = null
        )
        loadJob = scope.launch {
            runCatching {
                val cred = credentialStore.get(srv.id)
                val uid = cred?.userId?.ifBlank { srv.userId } ?: srv.userId
                when (srv.kind) {
                    MediaServerKind.EMBY, MediaServerKind.JELLYFIN ->
                        MediaBrowserClient(srv, cred?.accessToken, trustPolicy, cleartextPolicy)
                            .listItems(userId = uid, parentId = libraryId, sortAlphabetical = alphabetical)
                    MediaServerKind.PLEX ->
                        PlexClient(srv, cred?.accessToken, trustPolicy = trustPolicy, cleartextPolicy = cleartextPolicy)
                            .listSectionItems(libraryId)
                }
            }.onSuccess { list ->
                synchronized(libraryCache) { libraryCache[cacheKey] = list }
                if (_state.value.selectedServerId == srv.id && _state.value.selectedLibraryId == libraryId && _state.value.sortAlphabetical == alphabetical) {
                    _state.value = _state.value.copy(items = list, isLoading = false, errorMessage = null)
                }
            }.onFailure { err ->
                if (_state.value.selectedServerId == srv.id && _state.value.selectedLibraryId == libraryId) {
                    _state.value = _state.value.copy(
                        isLoading = false,
                        errorMessage = err.message ?: err.javaClass.simpleName
                    )
                }
            }
        }
    }

    fun setSortAlphabetical(alphabetical: Boolean) {
        if (_state.value.sortAlphabetical == alphabetical) return
        val libId = _state.value.selectedLibraryId
        if (libId != null) {
            selectLibrary(libId, sortAlphabeticalOverride = alphabetical)
        } else {
            _state.value = _state.value.copy(sortAlphabetical = alphabetical)
        }
    }

    fun openItemDetail(item: MediaServerItem) {
        val reqId = ++detailRequestId
        _state.value = _state.value.copy(
            selectedItemDetail = item,
            detailBundle = MediaServerDetailBundle(
                item = item,
                primaryPlaybackItem = item.takeIf { it.versions.isNotEmpty() },
                isLoading = true
            )
        )
        val srv = _state.value.servers.firstOrNull { it.id == item.serverId } ?: return
        val cred = credentialStore.get(srv.id)
        val userId = cred?.userId?.ifBlank { srv.userId } ?: srv.userId
        scope.launch {
            runCatching {
                when (srv.kind) {
                    MediaServerKind.EMBY, MediaServerKind.JELLYFIN -> {
                        val client = MediaBrowserClient(srv, cred?.accessToken, trustPolicy, cleartextPolicy)
                        val detailed = runCatching { client.getItemDetails(userId, item.id) }.getOrNull() ?: item
                        val isEpisodeResume = detailed.kind == MediaServerItemKind.EPISODE && !detailed.seriesId.isNullOrBlank()
                        val displayItem = if (isEpisodeResume) {
                            runCatching { client.getItemDetails(userId, detailed.seriesId!!) }.getOrNull() ?: detailed
                        } else {
                            detailed
                        }
                        val rawSeasons = if (displayItem.kind == MediaServerItemKind.SERIES) {
                            runCatching { client.listSeasons(userId, displayItem.id) }.getOrDefault(emptyList())
                        } else emptyList()
                        val seasons = MediaServerCatalogOrder.order(rawSeasons, { it.episodeNumber }, { it.title })
                        val selectedSeason = if (isEpisodeResume) {
                            seasons.firstOrNull { s ->
                                detailed.seasonNumber != null && s.episodeNumber == detailed.seasonNumber
                            } ?: seasons.firstOrNull()
                        } else {
                            seasons.firstOrNull()
                        }
                        val rawEpisodes = when (displayItem.kind) {
                            MediaServerItemKind.SERIES -> {
                                runCatching {
                                    client.listEpisodes(userId, displayItem.id, selectedSeason?.id)
                                }.getOrDefault(emptyList())
                            }
                            MediaServerItemKind.SEASON -> {
                                val sId = displayItem.seriesId ?: displayItem.id
                                runCatching { client.listEpisodes(userId, sId, displayItem.id) }.getOrDefault(emptyList())
                            }
                            else -> emptyList()
                        }
                        val episodes = MediaServerCatalogOrder.order(rawEpisodes, { it.episodeNumber }, { it.title })
                        val nextUp = if (displayItem.kind == MediaServerItemKind.SERIES && !isEpisodeResume) {
                            runCatching { client.listNextUp(userId, displayItem.id) }.getOrNull()
                        } else null
                        val specials = runCatching { client.listSpecialFeatures(userId, displayItem.id) }.getOrDefault(emptyList())
                        val related = runCatching { client.listSimilar(userId, displayItem.id) }.getOrDefault(emptyList())
                        val primaryPlay = when {
                            isEpisodeResume -> detailed
                            displayItem.versions.isNotEmpty() -> displayItem
                            nextUp != null && nextUp.versions.isNotEmpty() -> nextUp
                            episodes.isNotEmpty() -> episodes.firstOrNull { it.versions.isNotEmpty() } ?: episodes.first()
                            else -> null
                        }
                        MediaServerDetailBundle(
                            item = displayItem,
                            seasons = seasons,
                            selectedSeasonId = selectedSeason?.id,
                            episodes = episodes,
                            specialFeatures = specials,
                            relatedItems = related,
                            primaryPlaybackItem = primaryPlay,
                            isLoading = false
                        )
                    }
                    MediaServerKind.PLEX -> {
                        val client = PlexClient(srv, cred?.accessToken, trustPolicy = trustPolicy, cleartextPolicy = cleartextPolicy)
                        val detailed = runCatching { client.getItemDetails(item.id) }.getOrNull() ?: item
                        val isEpisodeResume = detailed.kind == MediaServerItemKind.EPISODE && !detailed.seriesId.isNullOrBlank()
                        val displayItem = if (isEpisodeResume) {
                            runCatching { client.getItemDetails(detailed.seriesId!!) }.getOrNull() ?: detailed
                        } else {
                            detailed
                        }
                        val rawSeasons = if (displayItem.kind == MediaServerItemKind.SERIES) {
                            runCatching { client.listChildren(displayItem.id) }.getOrDefault(emptyList())
                        } else emptyList()
                        val seasons = MediaServerCatalogOrder.order(rawSeasons, { it.episodeNumber }, { it.title })
                        val selectedSeason = if (isEpisodeResume) {
                            seasons.firstOrNull { s ->
                                detailed.seasonNumber != null && s.episodeNumber == detailed.seasonNumber
                            } ?: seasons.firstOrNull()
                        } else {
                            seasons.firstOrNull()
                        }
                        val rawEpisodes = when (displayItem.kind) {
                            MediaServerItemKind.SERIES -> {
                                selectedSeason?.let {
                                    runCatching { client.listChildren(it.id) }.getOrDefault(emptyList())
                                }.orEmpty()
                            }
                            MediaServerItemKind.SEASON -> {
                                runCatching { client.listChildren(displayItem.id) }.getOrDefault(emptyList())
                            }
                            else -> emptyList()
                        }
                        val episodes = MediaServerCatalogOrder.order(rawEpisodes, { it.episodeNumber }, { it.title })
                        val related = runCatching { client.listRelatedItems(displayItem.id) }.getOrDefault(emptyList())
                        val primaryPlay = when {
                            isEpisodeResume -> detailed
                            displayItem.versions.isNotEmpty() -> displayItem
                            episodes.isNotEmpty() -> episodes.firstOrNull { it.versions.isNotEmpty() } ?: episodes.first()
                            else -> null
                        }
                        MediaServerDetailBundle(
                            item = displayItem,
                            seasons = seasons,
                            selectedSeasonId = selectedSeason?.id,
                            episodes = episodes,
                            specialFeatures = emptyList(),
                            relatedItems = related,
                            primaryPlaybackItem = primaryPlay,
                            isLoading = false
                        )
                    }
                }
            }.onSuccess { bundle ->
                if (detailRequestId == reqId && _state.value.selectedItemDetail?.id == item.id) {
                    _state.value = _state.value.copy(
                        selectedItemDetail = bundle.item,
                        detailBundle = bundle
                    )
                }
            }.onFailure {
                val current = _state.value.detailBundle
                if (detailRequestId == reqId && current != null && current.item.id == item.id) {
                    _state.value = _state.value.copy(detailBundle = current.copy(isLoading = false))
                }
            }
        }
    }

    fun selectDetailSeason(seasonId: String) {
        val bundle = _state.value.detailBundle ?: return
        if (bundle.selectedSeasonId == seasonId) return
        val reqId = ++detailRequestId
        _state.value = _state.value.copy(detailBundle = bundle.copy(selectedSeasonId = seasonId))
        val srv = _state.value.servers.firstOrNull { it.id == bundle.item.serverId } ?: return
        val cred = credentialStore.get(srv.id)
        val userId = cred?.userId?.ifBlank { srv.userId } ?: srv.userId
        scope.launch {
            val rawEps = runCatching {
                when (srv.kind) {
                    MediaServerKind.EMBY, MediaServerKind.JELLYFIN ->
                        MediaBrowserClient(srv, cred?.accessToken, trustPolicy, cleartextPolicy)
                            .listEpisodes(userId, bundle.item.id, seasonId)
                    MediaServerKind.PLEX ->
                        PlexClient(srv, cred?.accessToken, trustPolicy = trustPolicy, cleartextPolicy = cleartextPolicy)
                            .listChildren(seasonId)
                }
            }.getOrDefault(emptyList())
            val eps = MediaServerCatalogOrder.order(rawEps, { it.episodeNumber }, { it.title })
            val latest = _state.value.detailBundle ?: return@launch
            if (detailRequestId == reqId && latest.item.id == bundle.item.id && latest.selectedSeasonId == seasonId) {
                _state.value = _state.value.copy(
                    detailBundle = latest.copy(
                        episodes = eps,
                        primaryPlaybackItem = latest.primaryPlaybackItem ?: eps.firstOrNull()
                    )
                )
            }
        }
    }

    fun closeItemDetail() {
        _state.value = _state.value.copy(selectedItemDetail = null, detailBundle = null)
    }

    suspend fun preparePlaybackQueueItem(
        item: MediaServerItem,
        explicitVersion: MediaServerVersion? = null
    ): PlaybackQueueItem? = withContext(Dispatchers.IO) {
        val srv = _state.value.servers.firstOrNull { it.id == item.serverId } ?: return@withContext null
        val cred = credentialStore.get(srv.id)
        val userId = cred?.userId?.ifBlank { srv.userId } ?: srv.userId
        val freshItem = when (srv.kind) {
            MediaServerKind.EMBY, MediaServerKind.JELLYFIN -> {
                val client = MediaBrowserClient(srv, cred?.accessToken, trustPolicy, cleartextPolicy)
                runCatching { client.getItemDetails(userId, item.id) }.getOrNull() ?: item
            }
            MediaServerKind.PLEX -> {
                val client = PlexClient(srv, cred?.accessToken, trustPolicy = trustPolicy, cleartextPolicy = cleartextPolicy)
                runCatching { client.getItemDetails(item.id) }.getOrNull() ?: item
            }
        }
        val resolvedVersions = when (srv.kind) {
            MediaServerKind.EMBY, MediaServerKind.JELLYFIN -> {
                val client = MediaBrowserClient(srv, cred?.accessToken, trustPolicy, cleartextPolicy)
                runCatching { client.resolvePlaybackVersions(userId, freshItem.id) }.getOrDefault(emptyList())
            }
            MediaServerKind.PLEX -> freshItem.versions
        }
        val baseVersion = when {
            explicitVersion != null -> {
                resolvedVersions.firstOrNull { it.id == explicitVersion.id } ?: explicitVersion
            }
            resolvedVersions.isNotEmpty() -> resolvedVersions.first()
            freshItem.versions.isNotEmpty() -> freshItem.versions.first()
            srv.kind == MediaServerKind.EMBY || srv.kind == MediaServerKind.JELLYFIN -> {
                val client = MediaBrowserClient(srv, cred?.accessToken, trustPolicy, cleartextPolicy)
                MediaServerVersion(
                    id = freshItem.id,
                    name = "Direct",
                    container = "",
                    sizeBytes = 0L,
                    bitrate = 0L,
                    supportsDirectPlay = true,
                    streamUrl = client.buildDirectPlayStreamUrl(freshItem.id, freshItem.id)
                )
            }
            else -> null
        } ?: return@withContext null
        val chosenVersion = if (baseVersion.streamUrl.isNotBlank()) {
            baseVersion
        } else if (explicitVersion != null && explicitVersion.streamUrl.isNotBlank()) {
            baseVersion.copy(streamUrl = explicitVersion.streamUrl)
        } else {
            return@withContext null
        }
        buildPlaybackQueueItem(freshItem, chosenVersion)
    }

    suspend fun preparePlaybackQueue(
        targetItem: MediaServerItem,
        explicitVersion: MediaServerVersion? = null,
        siblingItems: List<MediaServerItem> = emptyList()
    ): PlaybackLaunchQueue? = withContext(Dispatchers.IO) {
        val resolvedTarget = preparePlaybackQueueItem(targetItem, explicitVersion) ?: return@withContext null
        if (siblingItems.isEmpty() || siblingItems.none { it.id == targetItem.id }) {
            return@withContext PlaybackLaunchQueue(items = listOf(resolvedTarget), startIndex = 0)
        }
        val srv = _state.value.servers.firstOrNull { it.id == targetItem.serverId }
            ?: return@withContext PlaybackLaunchQueue(items = listOf(resolvedTarget), startIndex = 0)
        val cred = credentialStore.get(srv.id)
        val token = cred?.accessToken.orEmpty()
        val directPlayClient = if (srv.kind == MediaServerKind.EMBY || srv.kind == MediaServerKind.JELLYFIN) {
            MediaBrowserClient(srv, token, trustPolicy, cleartextPolicy)
        } else {
            null
        }
        val queueItems = mutableListOf<PlaybackQueueItem>()
        val seenIds = HashSet<String>(siblingItems.size)
        var startIndex = -1
        for (sibling in siblingItems) {
            if (!seenIds.add(sibling.id)) continue
            if (sibling.id == targetItem.id) {
                startIndex = queueItems.size
                queueItems.add(resolvedTarget)
            } else {
                val version = sibling.versions.firstOrNull { it.streamUrl.isNotBlank() }
                    ?: directPlayClient?.let { client ->
                        MediaServerVersion(
                            id = sibling.id,
                            name = "Direct",
                            container = "",
                            sizeBytes = 0L,
                            bitrate = 0L,
                            supportsDirectPlay = true,
                            streamUrl = client.buildDirectPlayStreamUrl(sibling.id, sibling.id)
                        )
                    }
                if (version != null && version.streamUrl.isNotBlank()) {
                    buildPlaybackQueueItem(sibling, version)?.let { queueItems.add(it) }
                }
            }
        }
        if (startIndex < 0) {
            PlaybackLaunchQueue(items = listOf(resolvedTarget), startIndex = 0)
        } else {
            PlaybackLaunchQueue(items = queueItems, startIndex = startIndex)
        }
    }

    fun buildPlaybackQueueItem(item: MediaServerItem, version: MediaServerVersion): PlaybackQueueItem? {
        val srv = _state.value.servers.firstOrNull { it.id == item.serverId } ?: return null
        val cred = credentialStore.get(srv.id)
        val userId = cred?.userId?.ifBlank { srv.userId } ?: srv.userId
        val token = cred?.accessToken.orEmpty()
        val origin = when (srv.kind) {
            MediaServerKind.EMBY -> MediaOriginKind.EMBY
            MediaServerKind.JELLYFIN -> MediaOriginKind.JELLYFIN
            MediaServerKind.PLEX -> MediaOriginKind.PLEX
        }
        val provider = srv.kind.name.lowercase()
        val scopeKey = item.seriesId?.takeIf { it.isNotBlank() }?.let { seriesId ->
            TrackPreferenceScope.mediaServer(provider, srv.id, seriesId).storageKey
        } ?: TrackPreferenceScope.item(MediaIdentity.emby(srv.id, item.id, version.id)).storageKey
        val sessionId = version.playSessionId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val authServer = MediaServerAuthenticatedServer(
            kind = srv.kind,
            id = srv.id,
            name = srv.displayName,
            baseAddress = srv.baseUrl,
            accessToken = token,
            userId = userId
        )
        val mediaBrowserClient = if (srv.kind == MediaServerKind.EMBY || srv.kind == MediaServerKind.JELLYFIN) {
            MediaBrowserClient(srv, token, trustPolicy, cleartextPolicy)
        } else {
            null
        }
        val plexClient = if (srv.kind == MediaServerKind.PLEX) {
            PlexClient(srv, token, trustPolicy = trustPolicy, cleartextPolicy = cleartextPolicy)
        } else {
            null
        }
        val externalSubtitles = version.externalSubtitles.map { sub ->
            ExternalSubtitleCandidate(
                id = "${srv.id}:${item.id}:${version.id}:sub:${sub.streamIndex}",
                name = sub.title.ifBlank { sub.language.ifBlank { "Subtitle #${sub.streamIndex}" } },
                language = sub.language.takeIf { it.isNotBlank() },
                format = sub.codec.ifBlank { "srt" },
                serverStreamIndex = sub.streamIndex,
                loader = {
                    when (srv.kind) {
                        MediaServerKind.EMBY, MediaServerKind.JELLYFIN ->
                            mediaBrowserClient?.downloadExternalSubtitle(sub.deliveryUrl, userIdOverride = userId)
                        MediaServerKind.PLEX ->
                            plexClient?.downloadExternalSubtitle(sub.deliveryUrl)
                    }
                }
            )
        }
        val reporter = createSerializedProgressReporter(
            srv = srv,
            authServer = authServer,
            item = item,
            version = version,
            playSessionId = sessionId,
            mediaBrowserClient = mediaBrowserClient,
            plexClient = plexClient
        )
        return PlaybackQueueItem(
            id = "${srv.id}:${item.id}:${version.id}",
            title = item.title,
            subtitle = item.seriesName.orEmpty(),
            overview = item.overview,
            originKind = origin,
            seriesScopeKey = scopeKey,
            resumePositionUs = item.resumePositionUs,
            viewingStateAuthority = ViewingStateAuthority.MEDIA_SERVER,
            serverDefaultAudioIndex = version.defaultAudioStreamIndex,
            serverDefaultSubtitleIndex = version.defaultSubtitleStreamIndex,
            externalSubtitles = externalSubtitles,
            byteSourceFactory = {
                val baseSource = when (srv.kind) {
                    MediaServerKind.EMBY, MediaServerKind.JELLYFIN ->
                        MediaBrowserClient(srv, token, trustPolicy, cleartextPolicy).openStreamByteSource(version)
                    MediaServerKind.PLEX ->
                        PlexClient(srv, token, trustPolicy = trustPolicy, cleartextPolicy = cleartextPolicy).openStreamByteSource(version)
                }
                val cache = containerIndexCacheProvider()
                if (cache != null && version.sizeBytes > 0L) {
                    ContainerIndexMediaByteSource(
                        delegate = baseSource,
                        cache = cache,
                        contentRevision = ContentRevision.remote(
                            entityTag = "${srv.kind.rawValue}:${srv.id}:${item.id}:${version.id}",
                            sizeInBytes = version.sizeBytes
                        ),
                        knownLengthHint = version.sizeBytes
                    )
                } else {
                    baseSource
                }
            },
            progressReporter = reporter
        )
    }

    private fun createSerializedProgressReporter(
        srv: MediaServerConfig,
        authServer: MediaServerAuthenticatedServer,
        item: MediaServerItem,
        version: MediaServerVersion,
        playSessionId: String,
        mediaBrowserClient: MediaBrowserClient?,
        plexClient: PlexClient?
    ): PlaybackSessionProgressReporter {
        val queue = Channel<suspend () -> Unit>(Channel.UNLIMITED)
        scope.launch(Dispatchers.IO) {
            for (action in queue) {
                try {
                    action()
                } catch (err: MediaServerError.HttpStatus) {
                    if (err.statusCode == 401) {
                        removeServer(srv.id)
                        break
                    }
                } catch (_: Throwable) {
                }
            }
        }
        fun buildReport(
            positionUs: Long,
            durationUs: Long,
            isPaused: Boolean,
            audioStreamIndex: Int?,
            subtitleStreamIndex: Int?,
            event: PlaybackProgressEventName?
        ): MediaServerPlaybackReport {
            val mappedEvent = when (event) {
                PlaybackProgressEventName.TIME_UPDATE -> MediaServerPlaybackReport.ProgressEvent.TIME_UPDATE
                PlaybackProgressEventName.PAUSE -> MediaServerPlaybackReport.ProgressEvent.PAUSE
                PlaybackProgressEventName.UNPAUSE -> MediaServerPlaybackReport.ProgressEvent.UNPAUSE
                PlaybackProgressEventName.AUDIO_TRACK_CHANGE -> MediaServerPlaybackReport.ProgressEvent.AUDIO_TRACK_CHANGE
                PlaybackProgressEventName.SUBTITLE_TRACK_CHANGE -> MediaServerPlaybackReport.ProgressEvent.SUBTITLE_TRACK_CHANGE
                null -> null
            }
            val effectiveDurationUs = durationUs.takeIf { it > 0L } ?: item.runtimeUs.takeIf { it > 0L }
            return MediaServerPlaybackReport(
                itemId = item.id,
                mediaSourceId = version.id,
                playSessionId = playSessionId,
                positionTicks = (positionUs.coerceAtLeast(0L)) * 10L,
                durationTicks = effectiveDurationUs?.let { it * 10L },
                audioStreamIndex = audioStreamIndex,
                subtitleStreamIndex = subtitleStreamIndex,
                isPaused = isPaused,
                progressEvent = mappedEvent
            )
        }
        return object : PlaybackSessionProgressReporter {
            override fun onStarted(
                positionUs: Long,
                durationUs: Long,
                isPaused: Boolean,
                audioStreamIndex: Int?,
                subtitleStreamIndex: Int?
            ) {
                val report = buildReport(positionUs, durationUs, isPaused, audioStreamIndex, subtitleStreamIndex, null)
                queue.trySend {
                    mediaBrowserClient?.sendPlayingStarted(report, authServer)
                    plexClient?.sendPlayingStarted(report, authServer)
                }
            }

            override fun onProgress(
                positionUs: Long,
                durationUs: Long,
                isPaused: Boolean,
                audioStreamIndex: Int?,
                subtitleStreamIndex: Int?,
                event: PlaybackProgressEventName
            ) {
                val report = buildReport(positionUs, durationUs, isPaused, audioStreamIndex, subtitleStreamIndex, event)
                queue.trySend {
                    mediaBrowserClient?.sendProgress(report, authServer)
                    plexClient?.sendProgress(report, authServer)
                }
            }

            override fun onStopped(positionUs: Long, durationUs: Long) {
                val report = buildReport(positionUs, durationUs, isPaused = true, audioStreamIndex = null, subtitleStreamIndex = null, event = null)
                queue.trySend {
                    mediaBrowserClient?.sendStopped(report, authServer)
                    plexClient?.sendStopped(report, authServer)
                    refreshServerAfterPlayback(srv.id)
                    queue.close()
                }
            }
        }
    }

    fun refreshServerAfterPlayback(serverId: String) {
        synchronized(libraryCache) {
            val keysToRemove = libraryCache.keys.filter { it.startsWith("$serverId::") }
            keysToRemove.forEach { libraryCache.remove(it) }
        }
        val st = _state.value
        if (st.selectedServerId != serverId) return
        val srv = st.servers.firstOrNull { it.id == serverId } ?: return
        scope.launch {
            runCatching {
                val cred = credentialStore.get(srv.id)
                fetchServerSnapshotSync(srv, cred?.accessToken, cred?.userId)
            }.onSuccess { res ->
                val cur = _state.value
                if (cur.selectedServerId == srv.id) {
                    _state.value = cur.copy(
                        libraries = res.libraries,
                        continueWatching = res.continueWatching,
                        homeShelves = res.homeShelves,
                        items = if (cur.selectedLibraryId == null) res.items else cur.items
                    )
                }
            }
            val currentDetail = _state.value.selectedItemDetail
            if (currentDetail != null && currentDetail.serverId == srv.id) {
                openItemDetail(currentDetail)
            }
        }
    }

    fun resetCleanState() {
        synchronized(initialLoadLock) {
            initialServersLoaded = true
        }
        loadJob?.cancel()
        _state.value.servers.forEach { credentialStore.remove(it.id) }
        synchronized(libraryCache) { libraryCache.clear() }
        serversFile?.delete()
        _state.value = MediaServerUiState()
    }

    fun reloadPersistedServers() {
        synchronized(initialLoadLock) {
            initialServersLoaded = true
            loadJob?.cancel()
            synchronized(libraryCache) { libraryCache.clear() }
            _state.value = MediaServerUiState(
                sortAlphabetical = _state.value.sortAlphabetical
            )
            loadSavedServers()
        }
    }

    private fun loadSavedServers() {
        val f = serversFile ?: return
        if (!f.exists()) return
        runCatching {
            val list = json.decodeFromString(ListSerializer(MediaServerConfig.serializer()), f.readText(Charsets.UTF_8))
            _state.value = _state.value.copy(servers = list)
        }
    }

    private fun persistServers(list: List<MediaServerConfig>) {
        val f = serversFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            f.writeText(json.encodeToString(ListSerializer(MediaServerConfig.serializer()), list), Charsets.UTF_8)
        }
    }
}
