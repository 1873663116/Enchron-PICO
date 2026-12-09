package com.xiongzhipeng.enchron.mediaserver

import com.xiongzhipeng.enchron.mediasource.CleartextExposurePolicy
import com.xiongzhipeng.enchron.mediasource.CredentialStore
import com.xiongzhipeng.enchron.mediasource.InMemoryCredentialStore
import com.xiongzhipeng.enchron.mediasource.ServerTrustPolicy
import com.xiongzhipeng.enchron.mediasource.StoredCredential
import com.xiongzhipeng.enchron.mediasource.TrackPreferenceScope
import com.xiongzhipeng.enchron.playback.MediaOriginKind
import com.xiongzhipeng.enchron.playback.PlaybackQueueItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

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
    private val trustPolicy: ServerTrustPolicy = ServerTrustPolicy(),
    private val cleartextPolicy: CleartextExposurePolicy = CleartextExposurePolicy(),
    private val serversFile: File? = null
) {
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
        loadSavedServers()
    }

    fun addOrUpdateServer(config: MediaServerConfig, accessToken: String, username: String = "", userId: String = config.userId) {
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
        credentialStore.remove(serverId)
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
            isLoading = true,
            errorMessage = null
        )
        loadJob = scope.launch {
            runCatching {
                val cred = credentialStore.get(srv.id)
                fetchServerSnapshotSync(srv, cred?.accessToken, cred?.userId)
            }.onSuccess { res ->
                if (_state.value.selectedServerId == srv.id) {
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
                if (_state.value.selectedServerId == srv.id) {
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
        scope.launch {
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
                if (_state.value.selectedLibraryId == libraryId && _state.value.sortAlphabetical == alphabetical) {
                    _state.value = _state.value.copy(items = list, isLoading = false, errorMessage = null)
                }
            }.onFailure { err ->
                if (_state.value.selectedLibraryId == libraryId) {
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
        val chosenVersion = when {
            explicitVersion != null && explicitVersion.streamUrl.isNotBlank() -> explicitVersion
            item.versions.isNotEmpty() -> item.versions.first()
            srv.kind == MediaServerKind.EMBY || srv.kind == MediaServerKind.JELLYFIN -> {
                val client = MediaBrowserClient(srv, cred?.accessToken, trustPolicy, cleartextPolicy)
                val resolved = runCatching { client.resolvePlaybackVersions(userId, item.id) }.getOrDefault(emptyList())
                resolved.firstOrNull() ?: MediaServerVersion(
                    id = item.id,
                    name = "Direct",
                    container = "",
                    sizeBytes = 0L,
                    bitrate = 0L,
                    supportsDirectPlay = true,
                    streamUrl = client.buildDirectPlayStreamUrl(item.id, item.id)
                )
            }
            else -> {
                val detailed = runCatching {
                    PlexClient(srv, cred?.accessToken, trustPolicy = trustPolicy, cleartextPolicy = cleartextPolicy)
                        .getItemDetails(item.id)
                }.getOrNull()
                detailed?.versions?.firstOrNull()
            }
        } ?: return@withContext null
        buildPlaybackQueueItem(item, chosenVersion)
    }

    fun buildPlaybackQueueItem(item: MediaServerItem, version: MediaServerVersion): PlaybackQueueItem? {
        val srv = _state.value.servers.firstOrNull { it.id == item.serverId } ?: return null
        val cred = credentialStore.get(srv.id)
        val origin = when (srv.kind) {
            MediaServerKind.EMBY -> MediaOriginKind.EMBY
            MediaServerKind.JELLYFIN -> MediaOriginKind.JELLYFIN
            MediaServerKind.PLEX -> MediaOriginKind.PLEX
        }
        val scopeKey = item.seriesId?.let { "${srv.id}::series::$it" }
            ?: TrackPreferenceScope.scopeKeyForTitle(srv.id, item.title)
        return PlaybackQueueItem(
            id = "${srv.id}:${item.id}:${version.id}",
            title = item.title,
            subtitle = item.seriesName.orEmpty(),
            overview = item.overview,
            originKind = origin,
            seriesScopeKey = scopeKey,
            resumePositionUs = item.resumePositionUs,
            byteSourceFactory = {
                when (srv.kind) {
                    MediaServerKind.EMBY, MediaServerKind.JELLYFIN ->
                        MediaBrowserClient(srv, cred?.accessToken, trustPolicy, cleartextPolicy).openStreamByteSource(version)
                    MediaServerKind.PLEX ->
                        PlexClient(srv, cred?.accessToken, trustPolicy = trustPolicy, cleartextPolicy = cleartextPolicy).openStreamByteSource(version)
                }
            },
            onPlaybackProgress = { posUs, durUs, paused ->
                scope.launch {
                    runCatching {
                        when (srv.kind) {
                            MediaServerKind.EMBY, MediaServerKind.JELLYFIN ->
                                MediaBrowserClient(srv, cred?.accessToken, trustPolicy, cleartextPolicy)
                                    .reportPlaybackProgress(item.id, version.id, posUs, paused)
                            MediaServerKind.PLEX ->
                                PlexClient(srv, cred?.accessToken, trustPolicy = trustPolicy, cleartextPolicy = cleartextPolicy)
                                    .reportTimeline(
                                        ratingKey = item.id,
                                        state = if (paused) "paused" else "playing",
                                        positionMs = posUs / 1000L,
                                        durationMs = (durUs / 1000L).coerceAtLeast(1L)
                                    )
                        }
                    }
                }
            }
        )
    }

    fun resetCleanState() {
        loadJob?.cancel()
        _state.value.servers.forEach { credentialStore.remove(it.id) }
        synchronized(libraryCache) { libraryCache.clear() }
        serversFile?.delete()
        _state.value = MediaServerUiState()
    }

    fun reloadPersistedServers() {
        loadJob?.cancel()
        synchronized(libraryCache) { libraryCache.clear() }
        _state.value = MediaServerUiState(
            sortAlphabetical = _state.value.sortAlphabetical
        )
        loadSavedServers()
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
