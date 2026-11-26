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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

data class MediaServerUiState(
    val servers: List<MediaServerConfig> = emptyList(),
    val selectedServerId: String? = null,
    val libraries: List<MediaServerLibrary> = emptyList(),
    val selectedLibraryId: String? = null,
    val continueWatching: List<MediaServerItem> = emptyList(),
    val items: List<MediaServerItem> = emptyList(),
    val selectedItemDetail: MediaServerItem? = null,
    val isLoading: Boolean = false,
    val errorMessage: String? = null
)

class MediaServerController(
    private val credentialStore: CredentialStore = InMemoryCredentialStore(),
    private val trustPolicy: ServerTrustPolicy = ServerTrustPolicy(),
    private val cleartextPolicy: CleartextExposurePolicy = CleartextExposurePolicy(),
    private val serversFile: File? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    private val _state = MutableStateFlow(MediaServerUiState())
    val state: StateFlow<MediaServerUiState> = _state.asStateFlow()

    init {
        loadSavedServers()
    }

    fun addOrUpdateServer(config: MediaServerConfig, accessToken: String, username: String = "", userId: String = config.userId) {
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
        if (_state.value.selectedServerId == null) {
            selectServer(resolved.id)
        }
    }

    fun removeServer(serverId: String) {
        credentialStore.remove(serverId)
        val updated = _state.value.servers.filterNot { it.id == serverId }
        _state.value = _state.value.copy(
            servers = updated,
            selectedServerId = if (_state.value.selectedServerId == serverId) updated.firstOrNull()?.id else _state.value.selectedServerId,
            libraries = emptyList(),
            items = emptyList(),
            continueWatching = emptyList(),
            selectedItemDetail = null
        )
        persistServers(updated)
    }

    fun selectServer(serverId: String) {
        val srv = _state.value.servers.firstOrNull { it.id == serverId } ?: return
        _state.value = _state.value.copy(
            selectedServerId = srv.id,
            selectedLibraryId = null,
            selectedItemDetail = null,
            isLoading = true,
            errorMessage = null
        )
        scope.launch {
            runCatching {
                val cred = credentialStore.get(srv.id)
                when (srv.kind) {
                    MediaServerKind.EMBY, MediaServerKind.JELLYFIN -> {
                        val client = MediaBrowserClient(srv, cred?.accessToken, trustPolicy, cleartextPolicy)
                        val libs = client.listLibraries(cred?.userId?.ifBlank { srv.userId } ?: srv.userId)
                        val resume = runCatching { client.listContinueWatching() }.getOrDefault(emptyList())
                        val firstItems = libs.firstOrNull()?.let { client.listItems(parentId = it.id) }.orEmpty()
                        Triple(libs, resume, firstItems)
                    }
                    MediaServerKind.PLEX -> {
                        val client = PlexClient(srv, cred?.accessToken, trustPolicy = trustPolicy, cleartextPolicy = cleartextPolicy)
                        val libs = client.listLibraries()
                        val resume = runCatching { client.listContinueWatching() }.getOrDefault(emptyList())
                        val firstItems = libs.firstOrNull()?.let { client.listSectionItems(it.id) }.orEmpty()
                        Triple(libs, resume, firstItems)
                    }
                }
            }.onSuccess { (libs, resume, firstItems) ->
                _state.value = _state.value.copy(
                    libraries = libs,
                    selectedLibraryId = libs.firstOrNull()?.id,
                    continueWatching = resume,
                    items = firstItems,
                    isLoading = false,
                    errorMessage = null
                )
            }.onFailure { err ->
                _state.value = _state.value.copy(
                    isLoading = false,
                    errorMessage = err.message ?: err.javaClass.simpleName
                )
            }
        }
    }

    fun selectLibrary(libraryId: String) {
        val srv = _state.value.servers.firstOrNull { it.id == _state.value.selectedServerId } ?: return
        _state.value = _state.value.copy(selectedLibraryId = libraryId, selectedItemDetail = null, isLoading = true)
        scope.launch {
            runCatching {
                val cred = credentialStore.get(srv.id)
                when (srv.kind) {
                    MediaServerKind.EMBY, MediaServerKind.JELLYFIN ->
                        MediaBrowserClient(srv, cred?.accessToken, trustPolicy, cleartextPolicy).listItems(parentId = libraryId)
                    MediaServerKind.PLEX ->
                        PlexClient(srv, cred?.accessToken, trustPolicy = trustPolicy, cleartextPolicy = cleartextPolicy).listSectionItems(libraryId)
                }
            }.onSuccess { list ->
                _state.value = _state.value.copy(items = list, isLoading = false, errorMessage = null)
            }.onFailure { err ->
                _state.value = _state.value.copy(isLoading = false, errorMessage = err.message ?: err.javaClass.simpleName)
            }
        }
    }

    fun openItemDetail(item: MediaServerItem) {
        _state.value = _state.value.copy(selectedItemDetail = item)
    }

    fun closeItemDetail() {
        _state.value = _state.value.copy(selectedItemDetail = null)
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
        _state.value.servers.forEach { credentialStore.remove(it.id) }
        serversFile?.delete()
        _state.value = MediaServerUiState()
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
