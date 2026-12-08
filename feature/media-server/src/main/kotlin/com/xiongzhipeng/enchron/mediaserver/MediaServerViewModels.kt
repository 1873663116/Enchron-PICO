package com.xiongzhipeng.enchron.mediaserver

import com.xiongzhipeng.enchron.mediasource.CleartextDecision
import com.xiongzhipeng.enchron.mediasource.CleartextExposurePolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale
import java.util.UUID

class MediaServerNavigationModel(
    var destination: Destination = Destination.Home,
    initialPath: List<MediaServerLibraryItem> = emptyList()
) {
    sealed interface Destination {
        val id: String

        data object Home : Destination {
            override val id: String = "home"
        }

        data class Library(val libraryId: String) : Destination {
            override val id: String get() = "library-$libraryId"
        }
    }

    var path: List<MediaServerLibraryItem> = initialPath

    fun select(destination: Destination) {
        this.destination = destination
        path = emptyList()
    }

    fun open(item: MediaServerLibraryItem) {
        path = path + item
    }

    fun reset() {
        destination = Destination.Home
        path = emptyList()
    }
}

data class MediaServerDomainHomeShelf(
    val kind: Kind,
    val title: String,
    val items: List<MediaServerLibraryItem>
) {
    sealed interface Kind {
        data object ContinueWatching : Kind
        data object NextUp : Kind
        data class RecentlyAdded(val libraryId: String) : Kind
    }
}

class MediaServerSessionViewModel(
    val client: MediaServerClientProtocol,
    private val store: MediaServerServerStoring = CredentialStoreMediaServerStore(),
    private val navigation: MediaServerNavigationModel = MediaServerNavigationModel()
) {
    var server: MediaServerAuthenticatedServer? = null
        private set
    var persistenceErrorMessage: String? = null
        private set
    var playbackQueue: MediaServerPlaybackQueueSnapshot = MediaServerPlaybackQueueSnapshot.EMPTY
        private set
    var resumeCatalogRevision: Long = 0L
        private set
    var evidenceJournal: MediaServerEvidenceJournal = MediaServerEvidenceJournal()
        private set

    val playbackBridge: MediaServerPlaybackBridge

    private val json = Json { ignoreUnknownKeys = false }

    init {
        val loaded = try {
            val s = store.loadServer()
            persistenceErrorMessage = null
            s
        } catch (err: Throwable) {
            persistenceErrorMessage = err.message ?: err.javaClass.simpleName
            null
        }
        server = loaded
        playbackBridge = MediaServerPlaybackBridge(client = client, server = loaded)
    }

    suspend fun connect(address: String, username: String, password: String) {
        val authenticated = client.authenticate(MediaServerLogin.Password(address, username, password))
        install(authenticated)
    }

    suspend fun embySignIn(
        identityData: ByteArray,
        expectedIdentityDigest: String
    ): MediaServerSignInReceipt {
        val actualDigest = "sha256:${sha256Hex(identityData)}"
        if (actualDigest != expectedIdentityDigest) {
            throw MediaServerSignInError.IdentityDigestMismatch
        }
        val text = identityData.toString(Charsets.UTF_8)
        val rawObj = try {
            json.parseToJsonElement(text) as? JsonObject
        } catch (_: Throwable) {
            null
        } ?: throw MediaServerSignInError.InvalidIdentity
        if (rawObj.keys != MediaServerAutomationRuntimeIdentity.EXPECTED_KEYS) {
            throw MediaServerSignInError.InvalidIdentity
        }
        val identity = try {
            json.decodeFromString(MediaServerAutomationRuntimeIdentity.serializer(), text)
        } catch (_: Throwable) {
            throw MediaServerSignInError.InvalidIdentity
        }
        val parsedUrl = identity.address.toHttpUrlOrNull()
        val validUrl = parsedUrl != null &&
            (parsedUrl.scheme.lowercase(Locale.US) == "http" || parsedUrl.scheme.lowercase(Locale.US) == "https") &&
            parsedUrl.host.isNotEmpty() &&
            parsedUrl.username.isEmpty() &&
            parsedUrl.password.isEmpty() &&
            parsedUrl.fragment == null
        if (identity.schema != MediaServerAutomationRuntimeIdentity.SCHEMA_VALUE ||
            identity.address.isEmpty() ||
            identity.username.isEmpty() ||
            identity.password.isEmpty() ||
            identity.serverID.isEmpty() ||
            identity.userID.isEmpty() ||
            !validUrl
        ) {
            throw MediaServerSignInError.InvalidIdentity
        }
        val authenticated = client.authenticate(
            MediaServerLogin.Password(
                address = identity.address,
                username = identity.username,
                password = identity.password
            )
        )
        if (authenticated.id != identity.serverID || authenticated.userId != identity.userID) {
            throw MediaServerSignInError.AuthenticatedIdentityMismatch
        }
        install(authenticated)
        return MediaServerSignInReceipt(
            identityDigest = actualDigest,
            serverID = authenticated.id,
            userID = authenticated.userId,
            persisted = true
        )
    }

    suspend fun install(authenticated: MediaServerAuthenticatedServer) {
        if (authenticated.kind != client.kind) throw MediaServerError.InvalidResponse
        store.saveServer(authenticated)
        server = authenticated
        persistenceErrorMessage = null
        configurePlaybackBridge()
    }

    suspend fun signOut() {
        try {
            store.deleteServer()
            persistenceErrorMessage = null
        } catch (err: Throwable) {
            persistenceErrorMessage = err.message ?: err.javaClass.simpleName
        }
        server = null
        playbackQueue = MediaServerPlaybackQueueSnapshot.EMPTY
        resumeCatalogRevision = 0L
        evidenceJournal = MediaServerEvidenceJournal()
        navigation.reset()
        playbackBridge.configure(server = null)
    }

    suspend fun handleRequestError(error: Throwable): Boolean {
        if (error is MediaServerError.HttpStatus && error.statusCode == 401) {
            signOut()
            return true
        }
        return false
    }

    suspend fun playbackRequest(selection: MediaServerPlaybackSelection): MediaServerPlaybackLaunchRequest {
        configurePlaybackBridge()
        return try {
            val req = playbackBridge.request(selection)
            playbackQueue = playbackBridge.queueSnapshot()
            req
        } catch (err: Throwable) {
            handleRequestError(err)
            throw err
        }
    }

    val hasNextPlaybackRequest: Boolean
        get() {
            val idx = playbackQueue.entries.indexOfFirst { it.isCurrent }
            return idx >= 0 && idx + 1 < playbackQueue.entries.size
        }

    suspend fun nextPlaybackRequest(): MediaServerPlaybackLaunchRequest? {
        val req = playbackBridge.nextRequest()
        playbackQueue = playbackBridge.queueSnapshot()
        return req
    }

    suspend fun playbackRequestForQueueId(id: String): MediaServerPlaybackLaunchRequest? {
        val req = playbackBridge.requestForQueueId(id)
        playbackQueue = playbackBridge.queueSnapshot()
        return req
    }

    private suspend fun configurePlaybackBridge() {
        playbackBridge.configure(
            server = server,
            onUnauthorized = { signOut() },
            onAcceptedReport = { report -> acceptPlaybackReport(report) },
            onPreparedPlayback = { evidence -> evidenceJournal.recordPreparedPlayback(evidence) }
        )
    }

    private fun acceptPlaybackReport(report: MediaServerAcceptedPlaybackReport) {
        evidenceJournal.recordAcceptedPlaybackReport(report)
        val active = server ?: return
        if (report.event == MediaServerAcceptedPlaybackReport.Event.STOPPED &&
            report.serverId == active.id &&
            report.userId == active.userId
        ) {
            resumeCatalogRevision += 1L
        }
    }
}

class MediaServerConnectionViewModel(
    private val session: MediaServerSessionViewModel,
    private val cleartextExposurePolicy: CleartextExposurePolicy = CleartextExposurePolicy(),
    private val cleartextApprovalHandler: suspend (String) -> Boolean = { true }
) {
    var address: String = session.server?.baseAddress.orEmpty()
    var username: String = ""
    var password: String = ""
    var isConnecting: Boolean = false
        private set
    var errorMessage: String? = null
        private set

    suspend fun connect(): Boolean {
        val trimmed = address.trim()
        val withScheme = if (trimmed.contains("://")) trimmed else "http://$trimmed"
        val parsed = withScheme.toHttpUrlOrNull()
        if (parsed == null || parsed.host.isEmpty()) {
            errorMessage = "Enter a valid server address."
            return false
        }
        val decision = cleartextExposurePolicy.decision(parsed.scheme, parsed.host)
        if (decision is CleartextDecision.AskBeforeSending) {
            val approved = cleartextApprovalHandler(withScheme)
            if (!approved) {
                errorMessage = null
                return false
            }
            cleartextExposurePolicy.acknowledge(decision.host)
        }
        isConnecting = true
        return try {
            session.connect(
                address = withScheme,
                username = username.trim(),
                password = password
            )
            errorMessage = null
            password = ""
            true
        } catch (err: Throwable) {
            errorMessage = err.message ?: err.javaClass.simpleName
            false
        } finally {
            isConnecting = false
        }
    }
}

class MediaServerHomeViewModel(
    private val client: MediaServerClientProtocol,
    private val session: MediaServerSessionViewModel
) {
    var libraries: List<MediaServerLibraryView> = emptyList()
        private set
    var shelves: List<MediaServerDomainHomeShelf> = emptyList()
        private set
    var isLoading: Boolean = false
        private set
    var errorMessage: String? = null
        private set

    private val libraryViewModels = LinkedHashMap<String, MediaServerLibraryViewModel>()

    fun libraryViewModel(library: MediaServerLibraryView): MediaServerLibraryViewModel {
        return libraryViewModels.getOrPut(library.id) {
            MediaServerLibraryViewModel(library = library, client = client, session = session)
        }
    }

    suspend fun refresh() {
        val server = session.server
        if (server == null) {
            libraries = emptyList()
            shelves = emptyList()
            return
        }
        isLoading = true
        try {
            val (loadedLibraries, continueWatching, nextUp, latestByLibrary) = coroutineScope {
                val viewsDeferred = async { client.views(server) }
                val resumeDeferred = async {
                    client.resumeItems(
                        server = server,
                        query = MediaServerItemQuery(
                            sortBy = listOf(MediaServerItemSort.DATE_PLAYED),
                            sortOrder = MediaServerSortOrder.DESCENDING,
                            limit = 20
                        )
                    )
                }
                val nextUpDeferred = async {
                    if (client.capabilities.nextUp) {
                        client.nextUp(server = server, seriesId = null, startIndex = null, limit = 20).items
                    } else {
                        emptyList()
                    }
                }
                val loadedLibs = viewsDeferred.await()
                val latestDeferred = loadedLibs.mapIndexed { idx, lib ->
                    async { idx to client.latestItems(viewId = lib.id, server = server, limit = 20) }
                }
                val latestOrdered = latestDeferred.awaitAll().sortedBy { it.first }.map { it.second }
                Quad(loadedLibs, resumeDeferred.await().items, nextUpDeferred.await(), latestOrdered)
            }
            val builtShelves = buildList {
                if (continueWatching.isNotEmpty()) {
                    add(
                        MediaServerDomainHomeShelf(
                            kind = MediaServerDomainHomeShelf.Kind.ContinueWatching,
                            title = "Continue Watching",
                            items = continueWatching
                        )
                    )
                }
                if (nextUp.isNotEmpty()) {
                    add(
                        MediaServerDomainHomeShelf(
                            kind = MediaServerDomainHomeShelf.Kind.NextUp,
                            title = "Next Up",
                            items = nextUp
                        )
                    )
                }
                loadedLibraries.forEachIndexed { index, lib ->
                    val latest = latestByLibrary[index]
                    if (latest.isNotEmpty()) {
                        add(
                            MediaServerDomainHomeShelf(
                                kind = MediaServerDomainHomeShelf.Kind.RecentlyAdded(lib.id),
                                title = "Recently Added in ${lib.name}",
                                items = latest
                            )
                        )
                    }
                }
            }
            libraries = loadedLibraries
            shelves = builtShelves
            errorMessage = null
        } catch (err: CancellationException) {
            throw err
        } catch (err: Throwable) {
            if (!session.handleRequestError(err)) {
                errorMessage = err.message ?: err.javaClass.simpleName
            }
        } finally {
            isLoading = false
        }
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)
}

enum class MediaServerLibrarySort(val title: String) {
    RECENTLY_ADDED("Recently Added"),
    ALPHABETICAL("Alphabetical")
}

class MediaServerLibraryViewModel(
    val library: MediaServerLibraryView,
    private val client: MediaServerClientProtocol,
    private val session: MediaServerSessionViewModel
) {
    var items: List<MediaServerLibraryItem> = emptyList()
        private set
    var sort: MediaServerLibrarySort = MediaServerLibrarySort.RECENTLY_ADDED
        private set
    var isLoading: Boolean = false
        private set
    var errorMessage: String? = null
        private set

    fun setSort(sort: MediaServerLibrarySort) {
        this.sort = sort
    }

    suspend fun refresh() {
        val server = session.server
        if (server == null) {
            items = emptyList()
            return
        }
        isLoading = true
        try {
            val query = when (sort) {
                MediaServerLibrarySort.RECENTLY_ADDED -> MediaServerItemQuery(
                    sortBy = listOf(MediaServerItemSort.DATE_CREATED),
                    sortOrder = MediaServerSortOrder.DESCENDING,
                    includeItemTypes = library.topLevelItemKinds
                )
                MediaServerLibrarySort.ALPHABETICAL -> MediaServerItemQuery(
                    sortBy = listOf(MediaServerItemSort.SORT_NAME),
                    sortOrder = MediaServerSortOrder.ASCENDING,
                    includeItemTypes = library.topLevelItemKinds
                )
            }
            items = client.items(viewId = library.id, server = server, query = query).items
            errorMessage = null
        } catch (err: CancellationException) {
            throw err
        } catch (err: Throwable) {
            if (!session.handleRequestError(err)) {
                errorMessage = err.message ?: err.javaClass.simpleName
            }
        } finally {
            isLoading = false
        }
    }
}

class MediaServerSearchViewModel(
    private val client: MediaServerClientProtocol,
    private val session: MediaServerSessionViewModel
) {
    var query: String = ""
        set(value) {
            if (field == value) return
            field = value
            requestId = UUID.randomUUID().toString()
            loadedQuery = null
            results = emptyList()
            errorMessage = null
            isSearching = hasQuery && session.server != null
        }

    val hasQuery: Boolean
        get() = query.trim().isNotEmpty()

    var results: List<MediaServerLibraryItem> = emptyList()
        private set
    var isSearching: Boolean = false
        private set
    var errorMessage: String? = null
        private set

    private var requestId: String = UUID.randomUUID().toString()
    private var loadedQuery: String? = null

    suspend fun refreshIfNeeded() {
        if (loadedQuery == query.trim()) return
        refresh()
    }

    suspend fun refresh() {
        val term = query.trim()
        val server = session.server
        if (term.isEmpty() || server == null) {
            requestId = UUID.randomUUID().toString()
            results = emptyList()
            errorMessage = null
            isSearching = false
            return
        }
        val activeRequestId = UUID.randomUUID().toString()
        requestId = activeRequestId
        isSearching = true
        try {
            val response = client.search(
                searchTerm = term,
                server = server,
                query = MediaServerItemQuery(
                    sortBy = listOf(MediaServerItemSort.SORT_NAME),
                    sortOrder = MediaServerSortOrder.ASCENDING,
                    includeItemTypes = listOf(
                        MediaServerItemKind.MOVIE,
                        MediaServerItemKind.SERIES,
                        MediaServerItemKind.BOX_SET
                    )
                )
            ).items
            if (requestId != activeRequestId || session.server != server) return
            results = response
            loadedQuery = term
            errorMessage = null
        } catch (_: CancellationException) {
            return
        } catch (err: Throwable) {
            if (requestId != activeRequestId || session.server != server) return
            if (!session.handleRequestError(err) && requestId == activeRequestId) {
                errorMessage = err.message ?: err.javaClass.simpleName
            }
        } finally {
            if (requestId == activeRequestId) {
                isSearching = false
            }
        }
    }
}

sealed interface MediaServerDetailChildren {
    data object None : MediaServerDetailChildren
    data class Seasons(
        val all: List<MediaServerSeason>,
        val selected: String?,
        val episodes: List<MediaServerEpisode>
    ) : MediaServerDetailChildren

    data class Episodes(val episodes: List<MediaServerEpisode>) : MediaServerDetailChildren
    data class Collection(val items: List<MediaServerLibraryItem>) : MediaServerDetailChildren

    val episodeList: List<MediaServerEpisode>
        get() = when (this) {
            is Seasons -> episodes
            is Episodes -> episodes
            None, is Collection -> emptyList()
        }

    val selectedSeasonId: String?
        get() = (this as? Seasons)?.selected
}

class MediaServerDetailViewModel(
    val itemId: String,
    private val client: MediaServerClientProtocol,
    private val session: MediaServerSessionViewModel,
    knownItem: MediaServerLibraryItem? = null
) {
    private sealed interface Context {
        val item: MediaServerLibraryItem
        val primaryPlaybackItem: MediaServerLibraryItem?

        data class Item(override val item: MediaServerLibraryItem) : Context {
            override val primaryPlaybackItem: MediaServerLibraryItem?
                get() = item.takeIf { it.isPlayable }
        }

        data class SeriesResume(
            val series: MediaServerSeries,
            val resumeEpisode: MediaServerEpisode
        ) : Context {
            override val item: MediaServerLibraryItem get() = MediaServerLibraryItem.Series(series)
            override val primaryPlaybackItem: MediaServerLibraryItem
                get() = MediaServerLibraryItem.Episode(resumeEpisode)
        }
    }

    private var context: Context? = if (knownItem != null && knownItem.episodeOrNull == null) {
        Context.Item(knownItem)
    } else {
        null
    }

    val item: MediaServerLibraryItem? get() = context?.item
    val primaryPlaybackItem: MediaServerLibraryItem? get() = context?.primaryPlaybackItem
    val seasonSelectionId: String? get() = preferredSeasonId ?: children.selectedSeasonId
    val initialEpisodeId: String?
        get() {
            val ctx = context as? Context.SeriesResume ?: return null
            return if (children.episodeList.any { it.metadata.id == ctx.resumeEpisode.metadata.id }) {
                ctx.resumeEpisode.metadata.id
            } else {
                null
            }
        }

    var children: MediaServerDetailChildren = MediaServerDetailChildren.None
        private set
    var specialFeatures: List<MediaServerLibraryItem> = emptyList()
        private set
    var relatedItems: List<MediaServerLibraryItem> = emptyList()
        private set
    var selectedMediaSourceId: String? = knownItem?.metadata?.mediaSources?.firstOrNull()?.id
    var isLoading: Boolean = false
        private set
    var errorMessage: String? = null
        private set

    private var requestId: String = UUID.randomUUID().toString()
    private var preferredSeasonId: String? = null

    suspend fun refresh() {
        val activeRequest = UUID.randomUUID().toString()
        requestId = activeRequest
        val server = session.server
        if (server == null) {
            clear()
            return
        }
        val preferred = preferredSeasonId
        isLoading = true
        try {
            val freshItem = client.item(itemId, server)
            val loadedContext = when (freshItem) {
                is MediaServerLibraryItem.Episode -> {
                    val parent = client.item(freshItem.episode.seriesId, server)
                    if (parent !is MediaServerLibraryItem.Series) throw MediaServerError.InvalidResponse
                    Context.SeriesResume(parent.series, freshItem.episode)
                }
                else -> Context.Item(freshItem)
            }
            val displayId = loadedContext.item.metadata.id
            val (loadedChildren, loadedFeatures, loadedRelated) = coroutineScope {
                val featuresDeferred = async {
                    if (client.capabilities.specialFeatures) client.specialFeatures(displayId, server) else emptyList()
                }
                val relatedDeferred = async {
                    if (client.capabilities.similarItems) {
                        client.similarItems(displayId, server, limit = 20).items
                    } else {
                        emptyList()
                    }
                }
                val ch = loadChildren(loadedContext, preferred, server)
                Triple(ch, featuresDeferred.await(), relatedDeferred.await())
            }
            if (requestId != activeRequest || session.server != server) return
            context = loadedContext
            children = loadedChildren
            preferredSeasonId = loadedChildren.selectedSeasonId
            specialFeatures = loadedFeatures
            relatedItems = loadedRelated
            val availableSources = primaryPlaybackItem?.metadata?.mediaSources.orEmpty()
            if (availableSources.none { it.id == selectedMediaSourceId }) {
                selectedMediaSourceId = availableSources.firstOrNull()?.id
            }
            errorMessage = null
        } catch (_: CancellationException) {
            return
        } catch (err: Throwable) {
            if (requestId != activeRequest || session.server != server) return
            if (!session.handleRequestError(err) && requestId == activeRequest) {
                errorMessage = err.message ?: err.javaClass.simpleName
            }
        } finally {
            if (requestId == activeRequest) {
                isLoading = false
            }
        }
    }

    suspend fun selectSeason(seasonId: String) {
        val current = children as? MediaServerDetailChildren.Seasons ?: return
        if (current.selected == seasonId && preferredSeasonId == seasonId) return
        val season = current.all.firstOrNull { it.metadata.id == seasonId } ?: return
        val server = session.server ?: return
        val activeRequest = UUID.randomUUID().toString()
        requestId = activeRequest
        preferredSeasonId = seasonId
        isLoading = true
        try {
            val loadedEpisodes = episodesOf(season, server)
            if (requestId != activeRequest || session.server != server) return
            children = MediaServerDetailChildren.Seasons(
                all = current.all,
                selected = seasonId,
                episodes = loadedEpisodes
            )
            errorMessage = null
        } catch (_: CancellationException) {
            return
        } catch (err: Throwable) {
            if (requestId != activeRequest || session.server != server) return
            if (!session.handleRequestError(err) && requestId == activeRequest) {
                errorMessage = err.message ?: err.javaClass.simpleName
            }
        } finally {
            if (requestId == activeRequest) {
                isLoading = false
            }
        }
    }

    suspend fun playbackSelection(startAction: MediaServerPlaybackStartAction): MediaServerPlaybackSelection {
        val target = primaryPlaybackItem ?: throw MediaServerError.NotAuthenticated
        val freshItem = currentPlaybackItem(target.metadata.id)
        when (val current = context) {
            is Context.SeriesResume -> {
                if (freshItem !is MediaServerLibraryItem.Episode) throw MediaServerError.InvalidResponse
                context = Context.SeriesResume(current.series, freshItem.episode)
            }
            is Context.Item -> {
                context = Context.Item(freshItem)
            }
            null -> throw MediaServerError.NotAuthenticated
        }
        return MediaServerPlaybackSelection(
            item = freshItem,
            mediaSourceId = selectedMediaSourceId,
            startAction = startAction
        )
    }

    suspend fun playbackSelectionForEpisode(episode: MediaServerEpisode): MediaServerPlaybackSelection {
        val seasonEpisodes = children.episodeList
        val fresh = currentPlaybackItem(episode.metadata.id)
        if (fresh !is MediaServerLibraryItem.Episode) throw MediaServerError.InvalidResponse
        val freshEpisode = fresh.episode
        val playable = MediaServerEpisode(
            metadata = freshEpisode.metadata,
            seriesId = freshEpisode.seriesId,
            seasonId = freshEpisode.seasonId ?: episode.seasonId,
            seasonNumber = freshEpisode.seasonNumber,
            episodeNumber = freshEpisode.episodeNumber
        )
        return MediaServerPlaybackSelection(
            episode = playable,
            mediaSourceId = freshEpisode.metadata.mediaSources.firstOrNull()?.id,
            startAction = MediaServerPlaybackStartAction.RESUME,
            seasonEpisodes = seasonEpisodes
        )
    }

    private suspend fun currentPlaybackItem(id: String): MediaServerLibraryItem {
        val server = session.server ?: throw MediaServerError.NotAuthenticated
        return try {
            val loaded = client.item(id, server)
            if (session.server != server) throw MediaServerError.NotAuthenticated
            loaded
        } catch (err: Throwable) {
            if (session.server == server) {
                session.handleRequestError(err)
            }
            throw err
        }
    }

    private suspend fun loadChildren(
        ctx: Context,
        preferredSeason: String?,
        server: MediaServerAuthenticatedServer
    ): MediaServerDetailChildren {
        val displayItem = ctx.item
        return when (displayItem) {
            is MediaServerLibraryItem.Movie, is MediaServerLibraryItem.Episode -> MediaServerDetailChildren.None
            is MediaServerLibraryItem.Series -> {
                val rawSeasons = childPage(displayItem, server, sortBy = emptyList()).items.mapNotNull { it.seasonOrNull }
                val seasons = MediaServerCatalogOrder.order(rawSeasons, { it.indexNumber }, { it.metadata.name })
                val preferredObj = seasons.firstOrNull { it.metadata.id == preferredSeason }
                if (preferredObj != null) {
                    return MediaServerDetailChildren.Seasons(
                        all = seasons,
                        selected = preferredObj.metadata.id,
                        episodes = episodesOf(preferredObj, server)
                    )
                }
                if (ctx is Context.SeriesResume) {
                    val episode = ctx.resumeEpisode
                    val candidates = seasons.sortedBy { season ->
                        when {
                            season.metadata.id == episode.seasonId -> 0
                            episode.seasonNumber != null && season.indexNumber == episode.seasonNumber -> 1
                            else -> 2
                        }
                    }
                    for (season in candidates) {
                        val shown = episodesOf(season, server)
                        if (shown.any { it.metadata.id == episode.metadata.id }) {
                            return MediaServerDetailChildren.Seasons(
                                all = seasons,
                                selected = season.metadata.id,
                                episodes = shown
                            )
                        }
                    }
                    throw MediaServerError.ChildrenUnavailable(episode.metadata.id)
                }
                val first = seasons.firstOrNull()
                    ?: return MediaServerDetailChildren.Seasons(emptyList(), null, emptyList())
                MediaServerDetailChildren.Seasons(
                    all = seasons,
                    selected = first.metadata.id,
                    episodes = episodesOf(first, server)
                )
            }
            is MediaServerLibraryItem.Season -> MediaServerDetailChildren.Episodes(episodesOf(displayItem.season, server))
            is MediaServerLibraryItem.BoxSet -> MediaServerDetailChildren.Collection(childPage(displayItem, server).items)
        }
    }

    private suspend fun episodesOf(
        season: MediaServerSeason,
        server: MediaServerAuthenticatedServer
    ): List<MediaServerEpisode> {
        val eps = childPage(MediaServerLibraryItem.Season(season), server, sortBy = emptyList())
            .items
            .mapNotNull { it.episodeOrNull }
            .map { ep ->
                MediaServerEpisode(
                    metadata = ep.metadata,
                    seriesId = ep.seriesId,
                    seasonId = ep.seasonId ?: season.metadata.id,
                    seasonNumber = ep.seasonNumber,
                    episodeNumber = ep.episodeNumber
                )
            }
        return MediaServerCatalogOrder.order(eps, { it.episodeNumber }, { it.metadata.name })
    }

    private suspend fun childPage(
        parent: MediaServerLibraryItem,
        server: MediaServerAuthenticatedServer,
        sortBy: List<MediaServerItemSort> = listOf(MediaServerItemSort.SORT_NAME)
    ): MediaServerItemPage = client.children(
        parent = parent,
        server = server,
        query = MediaServerItemQuery(sortBy = sortBy, sortOrder = MediaServerSortOrder.ASCENDING, recursive = false)
    )

    private fun clear() {
        context = null
        children = MediaServerDetailChildren.None
        specialFeatures = emptyList()
        relatedItems = emptyList()
        selectedMediaSourceId = null
        preferredSeasonId = null
        isLoading = false
    }
}
