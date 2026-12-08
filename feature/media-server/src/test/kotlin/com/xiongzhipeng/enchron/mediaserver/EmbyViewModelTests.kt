package com.xiongzhipeng.enchron.mediaserver

import com.xiongzhipeng.enchron.mediasource.CleartextExposurePolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmbyViewModelTests {
    private val json = Json { encodeDefaults = true }

    @Test
    fun searchNormalizesAndClears() = runBlocking {
        val client = FakeMediaServerClient(itemValues = listOf(EmbyFixture.movie("match")))
        val viewModel = MediaServerSearchViewModel(client = client, session = EmbyFixture.session(client))
        viewModel.query = "  Matrix  "
        viewModel.refresh()
        assertEquals(listOf("Matrix"), client.searchTerms)
        assertEquals(listOf("match"), viewModel.results.map { it.metadata.name })
        viewModel.query = " \n "
        assertFalse(viewModel.hasQuery)
        assertTrue(viewModel.results.isEmpty())
        assertFalse(viewModel.isSearching)
    }

    @Test
    fun searchRetainsResults() = runBlocking {
        val client = FakeMediaServerClient(itemValues = listOf(EmbyFixture.movie("match")))
        val viewModel = MediaServerSearchViewModel(client = client, session = EmbyFixture.session(client))
        viewModel.query = "Matrix"
        viewModel.refreshIfNeeded()
        viewModel.refreshIfNeeded()
        assertEquals(listOf("Matrix"), client.searchTerms)
        assertEquals(listOf("match"), viewModel.results.map { it.metadata.name })
        assertFalse(viewModel.isSearching)
    }

    @Test
    fun searchRejectsLateResponses() = runBlocking {
        for (clearQuery in listOf(false, true)) {
            val gate = SearchResponseGate()
            val client = FakeMediaServerClient(searchResponse = { term -> gate.response(term) })
            val viewModel = MediaServerSearchViewModel(client = client, session = EmbyFixture.session(client))
            viewModel.query = "old"
            val oldRequest = launch { viewModel.refresh() }
            gate.waitForRequest("old")
            viewModel.query = if (clearQuery) "" else "new"
            if (!clearQuery) {
                val newRequest = launch { viewModel.refresh() }
                gate.waitForRequest("new")
                gate.complete("new", listOf(EmbyFixture.movie("new-match")))
                newRequest.join()
            }
            gate.complete("old", listOf(EmbyFixture.movie("old-match")))
            oldRequest.join()
            assertEquals(if (clearQuery) emptyList() else listOf("new-match"), viewModel.results.map { it.metadata.name })
            assertFalse(viewModel.isSearching)
            assertNull(viewModel.errorMessage)
        }
    }

    @Test
    fun homeRefreshOnAppear() = runBlocking {
        val library = MediaServerLibraryView(id = "library", name = "Movies", collectionType = "movies")
        val client = FakeMediaServerClient(
            viewValues = listOf(library),
            resumeValues = listOf(EmbyFixture.movie("resume")),
            nextUpValues = listOf(MediaServerLibraryItem.Episode(vmEpisode("next", "season"))),
            latestValues = mapOf(library.id to listOf(EmbyFixture.movie("latest")))
        )
        val viewModel = MediaServerHomeViewModel(client = client, session = EmbyFixture.session(client))
        viewModel.refresh()
        viewModel.refresh()
        assertEquals(2, client.viewsCallCount)
        assertEquals(
            listOf(
                MediaServerDomainHomeShelf.Kind.ContinueWatching,
                MediaServerDomainHomeShelf.Kind.NextUp,
                MediaServerDomainHomeShelf.Kind.RecentlyAdded(library.id)
            ),
            viewModel.shelves.map { it.kind }
        )
        assertEquals(listOf(listOf("resume"), listOf("next"), listOf("latest")), viewModel.shelves.map { s -> s.items.map { it.metadata.name } })
    }

    @Test
    fun homeRefreshParallelAndDeterministicOrder() = runBlocking {
        val libraries = listOf(
            MediaServerLibraryView(id = "lib-1", name = "Movies", collectionType = "movies"),
            MediaServerLibraryView(id = "lib-2", name = "Shows", collectionType = "tvshows"),
            MediaServerLibraryView(id = "lib-3", name = "Anime", collectionType = "tvshows")
        )
        val tracker = ParallelHomeTracker(expectedWaveOne = 3, expectedLatest = libraries.size)
        val client = ParallelHomeMediaServerClient(
            viewValues = libraries,
            resumeValues = listOf(EmbyFixture.movie("resume-1")),
            nextUpValues = listOf(MediaServerLibraryItem.Episode(vmEpisode("next-1", "season-1"))),
            latestValues = mapOf(
                libraries[0].id to listOf(EmbyFixture.movie("latest-1")),
                libraries[1].id to listOf(EmbyFixture.movie("latest-2")),
                libraries[2].id to listOf(EmbyFixture.movie("latest-3"))
            ),
            tracker = tracker
        )
        val viewModel = MediaServerHomeViewModel(client = client, session = EmbyFixture.session(client))
        viewModel.refresh()

        val (maxWaveOne, maxLatest) = tracker.snapshot()
        assertEquals(3, maxWaveOne)
        assertEquals(libraries.size, maxLatest)
        assertEquals(libraries.map { it.id }, viewModel.libraries.map { it.id })
        assertEquals(
            listOf(
                MediaServerDomainHomeShelf.Kind.ContinueWatching,
                MediaServerDomainHomeShelf.Kind.NextUp,
                MediaServerDomainHomeShelf.Kind.RecentlyAdded(libraries[0].id),
                MediaServerDomainHomeShelf.Kind.RecentlyAdded(libraries[1].id),
                MediaServerDomainHomeShelf.Kind.RecentlyAdded(libraries[2].id)
            ),
            viewModel.shelves.map { it.kind }
        )
        assertEquals(
            listOf(listOf("resume-1"), listOf("next-1"), listOf("latest-1"), listOf("latest-2"), listOf("latest-3")),
            viewModel.shelves.map { s -> s.items.map { it.metadata.name } }
        )
    }

    @Test
    fun acceptedStopInvalidatesContinueWatching() = runBlocking {
        val item = EmbyFixture.movie(id = "movie", mediaSourceId = "source")
        val source = EmbyFixture.source(id = "source", itemId = "movie")
        val playback = MediaServerPlaybackSession(id = "session", mediaSources = listOf(source))
        val selection = MediaServerPlaybackSelection(item, source.id, MediaServerPlaybackStartAction.FROM_BEGINNING)
        val report = MediaServerSessionReportInput(positionSeconds = 30.0, isPaused = false)

        val session = EmbyFixture.session(
            FakeMediaServerClient(
                itemById = mapOf(item.metadata.id to item),
                playbackById = mapOf(item.metadata.id to playback)
            )
        )
        val reporter = session.playbackRequest(selection).sessionReporter
        reporter.playbackStarted(report)
        reporter.playbackProgressed(report, MediaServerPlaybackProgressReason.TIME_UPDATE)
        reporter.waitForPendingReports()
        assertEquals(0L, session.resumeCatalogRevision)
        reporter.playbackStopped(report)
        reporter.waitForPendingReports()
        assertEquals(1L, session.resumeCatalogRevision)

        val failingSession = EmbyFixture.session(
            FakeMediaServerClient(
                itemById = mapOf(item.metadata.id to item),
                playbackById = mapOf(item.metadata.id to playback),
                failingReportEvent = FakeReportEvent.STOPPED
            )
        )
        val failingReporter = failingSession.playbackRequest(selection).sessionReporter
        failingReporter.playbackStopped(report)
        failingReporter.waitForPendingReports()
        assertEquals(0L, failingSession.resumeCatalogRevision)
    }

    @Test
    fun librarySortToggle() = runBlocking {
        val library = MediaServerLibraryView(id = "library", name = "Movies", collectionType = "movies")
        val client = FakeMediaServerClient(itemValues = listOf(EmbyFixture.movie("movie")))
        val viewModel = MediaServerLibraryViewModel(library = library, client = client, session = EmbyFixture.session(client))
        viewModel.refresh()
        viewModel.setSort(MediaServerLibrarySort.ALPHABETICAL)
        viewModel.refresh()
        assertEquals(2, client.itemQueries.size)
        assertEquals(listOf(MediaServerItemSort.DATE_CREATED), client.itemQueries[0].sortBy)
        assertEquals(MediaServerSortOrder.DESCENDING, client.itemQueries[0].sortOrder)
        assertEquals(listOf(MediaServerItemSort.SORT_NAME), client.itemQueries[1].sortBy)
        assertEquals(MediaServerSortOrder.ASCENDING, client.itemQueries[1].sortOrder)
    }

    @Test
    fun freshResumeDecision() = runBlocking {
        for (isEpisode in listOf(false, true)) {
            val staleEpisode = vmEpisode("episode-1", "season-1")
            val freshEpisode = EmbyFixture.episode(id = "episode-1", seasonId = "season-1", seasonNumber = 1, episodeNumber = 1, resumeTicks = 1_547_000_000L)
            val stale: MediaServerLibraryItem = if (isEpisode) MediaServerLibraryItem.Episode(staleEpisode) else EmbyFixture.movie("movie")
            val fresh: MediaServerLibraryItem = if (isEpisode) MediaServerLibraryItem.Episode(freshEpisode) else EmbyFixture.movie("movie", resumeTicks = 1_547_000_000L)
            val detail = makeDetail(stale.metadata.id, FakeMediaServerClient(itemById = mapOf(fresh.metadata.id to fresh)), knownItem = stale)
            val selection = if (isEpisode) {
                detail.playbackSelectionForEpisode(staleEpisode)
            } else {
                detail.playbackSelection(MediaServerPlaybackStartAction.RESUME)
            }
            assertEquals(154.7, selection.resumeCandidateSeconds, 0.0001)
            assertEquals(stale.metadata.id, selection.item.metadata.id)
        }
    }

    @Test
    fun detailPlaybackActions() = runBlocking {
        val item = EmbyFixture.movie(id = "movie", resumeTicks = 75_000_000L, mediaSourceId = "source")
        val client = EmbyFixture.client(item, listOf(EmbyFixture.source(id = "source", itemId = "movie")))
        val session = EmbyFixture.session(client)
        val detail = MediaServerDetailViewModel(itemId = item.metadata.id, client = client, session = session)
        detail.refresh()
        val resumed = session.playbackRequest(detail.playbackSelection(MediaServerPlaybackStartAction.RESUME))
        val restarted = session.playbackRequest(detail.playbackSelection(MediaServerPlaybackStartAction.FROM_BEGINNING))
        assertEquals(MediaServerViewingStateAuthority.MEDIA_SERVER, resumed.viewingStateAuthority)
        assertEquals(MediaServerViewingStateAuthority.MEDIA_SERVER, restarted.viewingStateAuthority)
        assertEquals(7.5, resumed.startPositionSeconds, 0.0001)
        assertEquals(0.0, restarted.startPositionSeconds, 0.0001)
    }

    @Test
    fun episodeQueueConstruction() = runBlocking {
        val series = EmbyFixture.series("series")
        val season = EmbyFixture.season("season-1")
        val episodes = listOf(vmEpisode("episode-1", "season-1"), vmEpisode("episode-2", "season-1"))
        val client = FakeMediaServerClient(
            itemById = mapOf(series.metadata.id to series, episodes[0].metadata.id to MediaServerLibraryItem.Episode(episodes[0])),
            childrenById = mapOf(
                series.metadata.id to listOf(MediaServerLibraryItem.Season(season)),
                season.metadata.id to episodes.map { MediaServerLibraryItem.Episode(it) }
            ),
            playbackById = mapOf(
                episodes[0].metadata.id to MediaServerPlaybackSession(
                    id = "session",
                    mediaSources = listOf(EmbyFixture.source(id = "episode-source", itemId = "episode-1"))
                )
            )
        )
        val session = EmbyFixture.session(client)
        val detail = MediaServerDetailViewModel(itemId = series.metadata.id, client = client, session = session)
        detail.refresh()
        val request = session.playbackRequest(detail.playbackSelectionForEpisode(episodes[0]))
        assertEquals(MediaServerCollectionOrigin.MEDIA_SERVER, request.collectionOrigin)
        assertEquals(listOf("episode-1", "episode-2"), session.playbackQueue.entries.map { it.displayName })
        assertEquals(listOf(true, false), session.playbackQueue.entries.map { it.isCurrent })
    }

    @Test
    fun resumeEpisodeOpensSeriesAndTargetSeason() = runBlocking {
        for (hasSeasonId in listOf(true, false)) {
            val series = EmbyFixture.series("series")
            val first = EmbyFixture.season("season-1")
            val second = EmbyFixture.season("season-2")
            val target = EmbyFixture.episode(
                id = "episode-20",
                name = "Episode 20",
                seasonId = if (hasSeasonId) "season-2" else null,
                seasonNumber = if (hasSeasonId) 2 else null,
                episodeNumber = 20
            )
            val client = FakeMediaServerClient(
                itemById = mapOf(series.metadata.id to series, target.metadata.id to MediaServerLibraryItem.Episode(target)),
                childrenById = mapOf(
                    series.metadata.id to listOf(MediaServerLibraryItem.Season(first), MediaServerLibraryItem.Season(second)),
                    first.metadata.id to listOf(MediaServerLibraryItem.Episode(vmEpisode("episode-1", "season-1"))),
                    second.metadata.id to listOf(MediaServerLibraryItem.Episode(target))
                )
            )
            val detail = makeDetail(target.metadata.id, client, knownItem = MediaServerLibraryItem.Episode(target))
            detail.refresh()
            assertEquals("series", detail.item?.metadata?.id)
            assertEquals("season-2", detail.children.selectedSeasonId)
            assertEquals(listOf("episode-20"), detail.children.episodeList.map { it.metadata.id })
        }
    }

    @Test
    fun naturalSeasonAndEpisodeTitleOrder() = runBlocking {
        val locales = listOf(
            listOf("第10季", "第2季", "第100季", "第1季") to listOf("第10集", "第2集", "第100集", "第1集"),
            listOf("Season 10", "Season 2", "Season 100", "Season 1") to listOf("Episode 10", "Episode 2", "Episode 100", "Episode 1"),
            listOf("シーズン10", "シーズン2", "シーズン100", "シーズン1") to listOf("第10話", "第2話", "第100話", "第1話"),
            listOf("Saison 10", "Saison 2", "Saison 100", "Saison 1") to listOf("Épisode 10", "Épisode 2", "Épisode 100", "Épisode 1"),
            listOf("Staffel 10", "Staffel 2", "Staffel 100", "Staffel 1") to listOf("Folge 10", "Folge 2", "Folge 100", "Folge 1"),
            listOf("Сезон 10", "Сезон 2", "Сезон 100", "Сезон 1") to listOf("Серия 10", "Серия 2", "Серия 100", "Серия 1"),
            listOf("시즌 10", "시즌 2", "시즌 100", "시즌 1") to listOf("에피소드 10", "에피소드 2", "에피소드 100", "에피소드 1")
        )
        val numbers = listOf(10, 2, 100, 1)
        for ((seasonTitles, episodeTitles) in locales) {
            expectSeriesOrder(
                seasons = numbers.zip(seasonTitles).map { (n, t) -> EmbyFixture.season(id = "season-$n", name = t, indexNumber = null) },
                seasonId = "season-1",
                episodes = numbers.zip(episodeTitles).map { (n, t) ->
                    EmbyFixture.episode(id = "episode-$n", name = t, seasonId = "season-1", seasonNumber = null, episodeNumber = null)
                },
                expectedSeasons = listOf("season-1", "season-2", "season-10", "season-100"),
                expectedSelected = "season-1",
                expectedEpisodes = listOf("episode-1", "episode-2", "episode-10", "episode-100")
            )
        }
    }

    @Test
    fun numericMetadataPrecedesTitleOrder() = runBlocking {
        expectSeriesOrder(
            seasons = listOf(
                EmbyFixture.season(id = "season-second", name = "Season 1", indexNumber = 2),
                EmbyFixture.season(id = "season-first", name = "Season 100", indexNumber = 1)
            ),
            seasonId = "season-first",
            episodes = listOf(
                EmbyFixture.episode(id = "episode-second", name = "Episode 1", seasonId = "season-first", seasonNumber = 1, episodeNumber = 2),
                EmbyFixture.episode(id = "episode-first", name = "Episode 100", seasonId = "season-first", seasonNumber = 1, episodeNumber = 1)
            ),
            expectedSeasons = listOf("season-first", "season-second"),
            expectedSelected = "season-first",
            expectedEpisodes = listOf("episode-first", "episode-second")
        )
    }

    @Test
    fun mixedCatalogNumberingKeepsPositionsAndTies() = runBlocking {
        expectSeriesOrder(
            seasons = listOf(
                EmbyFixture.season(id = "season-special", name = "Specials", indexNumber = null),
                EmbyFixture.season(id = "season-2", name = "Season 2", indexNumber = 2),
                EmbyFixture.season(id = "season-extra", name = "Season 100", indexNumber = null),
                EmbyFixture.season(id = "season-1-b", name = "Season 100", indexNumber = 1),
                EmbyFixture.season(id = "season-1-a", name = "Season 1", indexNumber = 1)
            ),
            seasonId = "season-special",
            episodes = listOf(
                EmbyFixture.episode(id = "episode-film", name = "剧场版", seasonId = "season-special", seasonNumber = null, episodeNumber = null),
                EmbyFixture.episode(id = "episode-2", name = "Episode 2", seasonId = "season-special", seasonNumber = null, episodeNumber = 2),
                EmbyFixture.episode(id = "episode-extra", name = "Episode 100", seasonId = "season-special", seasonNumber = null, episodeNumber = null),
                EmbyFixture.episode(id = "episode-1-b", name = "Episode 100", seasonId = "season-special", seasonNumber = null, episodeNumber = 1),
                EmbyFixture.episode(id = "episode-1-a", name = "Episode 1", seasonId = "season-special", seasonNumber = null, episodeNumber = 1)
            ),
            expectedSeasons = listOf("season-special", "season-1-b", "season-extra", "season-1-a", "season-2"),
            expectedSelected = "season-special",
            expectedEpisodes = listOf("episode-film", "episode-1-b", "episode-extra", "episode-1-a", "episode-2")
        )
    }

    @Test
    fun naturalCatalogTitleTiesKeepServiceOrder() = runBlocking {
        expectSeriesOrder(
            seasons = listOf(
                EmbyFixture.season(id = "season-10", name = "Season 10", indexNumber = null),
                EmbyFixture.season(id = "season-2-b", name = "Season 2", indexNumber = null),
                EmbyFixture.season(id = "season-1", name = "Season 1", indexNumber = null),
                EmbyFixture.season(id = "season-2-a", name = "Season 2", indexNumber = null)
            ),
            seasonId = "season-1",
            episodes = listOf(
                EmbyFixture.episode(id = "episode-10", name = "Episode 10", seasonId = "season-1", seasonNumber = null, episodeNumber = null),
                EmbyFixture.episode(id = "episode-2-b", name = "Episode 2", seasonId = "season-1", seasonNumber = null, episodeNumber = null),
                EmbyFixture.episode(id = "episode-1", name = "Episode 1", seasonId = "season-1", seasonNumber = null, episodeNumber = null),
                EmbyFixture.episode(id = "episode-2-a", name = "Episode 2", seasonId = "season-1", seasonNumber = null, episodeNumber = null)
            ),
            expectedSeasons = listOf("season-1", "season-2-b", "season-2-a", "season-10"),
            expectedSelected = "season-1",
            expectedEpisodes = listOf("episode-1", "episode-2-b", "episode-2-a", "episode-10")
        )
    }

    @Test
    fun primaryResumeTargetSurvivesSeasonChange() = runBlocking {
        val series = EmbyFixture.series("series")
        val first = EmbyFixture.season("season-1")
        val second = EmbyFixture.season("season-2")
        val target = EmbyFixture.episode(id = "episode-20", seasonId = "season-2", seasonNumber = 2, episodeNumber = 20, resumeTicks = 75_000_000L, mediaSourceId = "target-source")
        val displayed = EmbyFixture.episode(id = "episode-20", name = "Episode 20", seasonId = "season-2", seasonNumber = 2, episodeNumber = 20)
        val client = FakeMediaServerClient(
            itemById = mapOf(series.metadata.id to series, target.metadata.id to MediaServerLibraryItem.Episode(target)),
            childrenById = mapOf(
                series.metadata.id to listOf(MediaServerLibraryItem.Season(first), MediaServerLibraryItem.Season(second)),
                first.metadata.id to listOf(MediaServerLibraryItem.Episode(vmEpisode("episode-1", "season-1"))),
                second.metadata.id to listOf(MediaServerLibraryItem.Episode(displayed))
            )
        )
        val detail = makeDetail(target.metadata.id, client, knownItem = MediaServerLibraryItem.Episode(displayed))
        detail.refresh()
        detail.selectSeason(first.metadata.id)
        val selection = detail.playbackSelection(MediaServerPlaybackStartAction.RESUME)
        assertEquals("series", detail.item?.metadata?.id)
        assertEquals("season-1", detail.children.selectedSeasonId)
        assertEquals(listOf("episode-1"), detail.children.episodeList.map { it.metadata.id })
        assertEquals("episode-20", detail.primaryPlaybackItem?.metadata?.id)
        assertEquals("target-source", detail.selectedMediaSourceId)
        assertEquals("episode-20", selection.item.metadata.id)
        assertEquals("target-source", selection.mediaSourceId)
        assertEquals(MediaServerPlaybackStartAction.RESUME, selection.startAction)
        assertEquals(7.5, selection.resumeCandidateSeconds, 0.0001)
        assertNull(selection.seasonEpisodes)
    }

    @Test
    fun refreshPreservesSelectedSeason() = runBlocking {
        for (isEpisodeEntry in listOf(false, true)) {
            val series = EmbyFixture.series("series")
            val first = EmbyFixture.season("season-1")
            val second = EmbyFixture.season("season-2")
            val target = EmbyFixture.episode(id = "episode-20", name = "Episode 20", seasonId = "season-2", seasonNumber = 2, episodeNumber = 20)
            val entry: MediaServerLibraryItem = if (isEpisodeEntry) MediaServerLibraryItem.Episode(target) else series
            val client = FakeMediaServerClient(
                itemById = mapOf(series.metadata.id to series, target.metadata.id to MediaServerLibraryItem.Episode(target)),
                childrenById = mapOf(
                    series.metadata.id to listOf(MediaServerLibraryItem.Season(first), MediaServerLibraryItem.Season(second)),
                    first.metadata.id to listOf(MediaServerLibraryItem.Episode(vmEpisode("episode-1", "season-1"))),
                    second.metadata.id to listOf(MediaServerLibraryItem.Episode(target))
                )
            )
            val detail = makeDetail(entry.metadata.id, client, knownItem = entry)
            detail.refresh()
            detail.selectSeason(if (isEpisodeEntry) first.metadata.id else second.metadata.id)
            detail.refresh()
            assertEquals("series", detail.item?.metadata?.id)
            assertEquals(if (isEpisodeEntry) "season-1" else "season-2", detail.children.selectedSeasonId)
            assertEquals(if (isEpisodeEntry) listOf("episode-1") else listOf("episode-20"), detail.children.episodeList.map { it.metadata.id })
            if (isEpisodeEntry) {
                assertEquals("episode-20", detail.primaryPlaybackItem?.metadata?.id)
                assertNull(detail.initialEpisodeId)
            }
        }
    }

    @Test
    fun latestDetailRequestWins() = runBlocking {
        for (holdRefresh in listOf(false, true)) {
            val gate = ViewModelRequestGate()
            val series = EmbyFixture.series("series")
            val first = EmbyFixture.season("season-1")
            val second = EmbyFixture.season("season-2")
            val client = FakeMediaServerClient(
                itemById = mapOf(series.metadata.id to series),
                childrenById = mapOf(
                    series.metadata.id to listOf(MediaServerLibraryItem.Season(first), MediaServerLibraryItem.Season(second)),
                    first.metadata.id to listOf(MediaServerLibraryItem.Episode(vmEpisode("episode-1", "season-1"))),
                    second.metadata.id to listOf(MediaServerLibraryItem.Episode(vmEpisode("episode-2", "season-2")))
                ),
                beforeChildren = { parent ->
                    if (parent.metadata.id == (if (holdRefresh) "series" else "season-2")) {
                        gate.holdIfArmed()
                    }
                }
            )
            val detail = makeDetail(series.metadata.id, client)
            detail.refresh()
            gate.arm()
            val pending = launch {
                if (holdRefresh) detail.refresh() else detail.selectSeason(second.metadata.id)
            }
            gate.waitForArrival()
            assertEquals(if (holdRefresh) "season-1" else "season-2", detail.seasonSelectionId)
            assertEquals("season-1", detail.children.selectedSeasonId)
            assertEquals(listOf("episode-1"), detail.children.episodeList.map { it.metadata.id })
            assertTrue(detail.isLoading)
            detail.selectSeason(if (holdRefresh) second.metadata.id else first.metadata.id)
            assertEquals(if (holdRefresh) "season-2" else "season-1", detail.seasonSelectionId)
            assertFalse(detail.isLoading)
            gate.release()
            pending.join()
            assertEquals(if (holdRefresh) "season-2" else "season-1", detail.children.selectedSeasonId)
            assertEquals(if (holdRefresh) listOf("episode-2") else listOf("episode-1"), detail.children.episodeList.map { it.metadata.id })
            assertFalse(detail.isLoading)
            assertNull(detail.errorMessage)
        }
    }

    @Test
    fun episodePlaybackQueueSurvivesSeasonChange() = runBlocking {
        val gate = ViewModelRequestGate()
        val series = EmbyFixture.series("series")
        val first = EmbyFixture.season("season-1")
        val second = EmbyFixture.season("season-2")
        val episodes = listOf(vmEpisode("episode-1", "season-1"), vmEpisode("episode-2", "season-1"))
        val freshEpisode = EmbyFixture.episode(id = "episode-1", seasonId = "season-1", seasonNumber = 1, episodeNumber = 1, resumeTicks = 75_000_000L)
        val client = FakeMediaServerClient(
            itemById = mapOf(series.metadata.id to series, freshEpisode.metadata.id to MediaServerLibraryItem.Episode(freshEpisode)),
            childrenById = mapOf(
                series.metadata.id to listOf(MediaServerLibraryItem.Season(first), MediaServerLibraryItem.Season(second)),
                first.metadata.id to episodes.map { MediaServerLibraryItem.Episode(it) },
                second.metadata.id to listOf(MediaServerLibraryItem.Episode(vmEpisode("episode-3", "season-2")))
            ),
            beforeItem = { id -> if (id == "episode-1") gate.holdIfArmed() }
        )
        val detail = makeDetail(series.metadata.id, client)
        detail.refresh()
        val card = detail.children.episodeList.first()
        gate.arm()
        val selectionDeferred = CompletableDeferred<MediaServerPlaybackSelection>()
        val pending = launch {
            selectionDeferred.complete(detail.playbackSelectionForEpisode(card))
        }
        gate.waitForArrival()
        detail.selectSeason(second.metadata.id)
        gate.release()
        pending.join()
        val selection = selectionDeferred.await()
        assertEquals("season-2", detail.children.selectedSeasonId)
        assertEquals(listOf("episode-3"), detail.children.episodeList.map { it.metadata.id })
        assertEquals("episode-1", selection.item.metadata.id)
        assertEquals("season-1", selection.item.episodeOrNull?.seasonId)
        assertEquals(listOf("episode-1", "episode-2"), selection.seasonEpisodes?.map { it.metadata.id })
        assertEquals(7.5, selection.resumeCandidateSeconds, 0.0001)
    }

    @Test
    fun episodePlaybackPreservesKnownSeasonMembership() = runBlocking {
        val series = EmbyFixture.series("series")
        val season = EmbyFixture.season("season-2")
        val target = EmbyFixture.episode(id = "episode-2", seasonId = null, seasonNumber = null, episodeNumber = 2, resumeTicks = 100_000_000L, mediaSourceId = "source")
        val first = EmbyFixture.episode(id = "episode-1", name = "Episode 1", seasonId = null, seasonNumber = null, episodeNumber = 1)
        val client = FakeMediaServerClient(
            itemById = mapOf(series.metadata.id to series, target.metadata.id to MediaServerLibraryItem.Episode(target)),
            childrenById = mapOf(
                series.metadata.id to listOf(MediaServerLibraryItem.Season(season)),
                season.metadata.id to listOf(MediaServerLibraryItem.Episode(target), MediaServerLibraryItem.Episode(first))
            ),
            playbackById = mapOf(
                target.metadata.id to MediaServerPlaybackSession(
                    id = "session",
                    mediaSources = listOf(EmbyFixture.source(id = "source", itemId = "episode-2"))
                )
            )
        )
        val session = EmbyFixture.session(client)
        val detail = MediaServerDetailViewModel(itemId = target.metadata.id, client = client, session = session)
        detail.refresh()
        val card = detail.children.episodeList.first { it.metadata.id == "episode-2" }
        val selection = detail.playbackSelectionForEpisode(card)
        val request = session.playbackRequest(selection)
        assertEquals("season-2", selection.item.episodeOrNull?.seasonId)
        assertEquals(listOf("episode-1", "episode-2"), selection.seasonEpisodes?.map { it.metadata.id })
        assertEquals(10.0, request.startPositionSeconds, 0.0001)
        assertEquals(listOf("Episode 1", "episode-2"), session.playbackQueue.entries.map { it.displayName })
        assertEquals(listOf(false, true), session.playbackQueue.entries.map { it.isCurrent })
    }

    @Test
    fun seriesChildren() = runBlocking {
        val series = EmbyFixture.series("series")
        val first = EmbyFixture.season("season-1")
        val second = EmbyFixture.season("season-2")
        val client = FakeMediaServerClient(
            itemById = mapOf(series.metadata.id to series),
            childrenById = mapOf(
                series.metadata.id to listOf(MediaServerLibraryItem.Season(first), MediaServerLibraryItem.Season(second)),
                first.metadata.id to listOf(MediaServerLibraryItem.Episode(vmEpisode("episode-1", "season-1"))),
                second.metadata.id to listOf(MediaServerLibraryItem.Episode(vmEpisode("episode-2", "season-2")))
            )
        )
        val detail = makeDetail(series.metadata.id, client)
        detail.refresh()
        assertEquals("series", detail.item?.metadata?.id)
        assertEquals(
            MediaServerDetailChildren.Seasons(
                all = listOf(first, second),
                selected = first.metadata.id,
                episodes = listOf(vmEpisode("episode-1", "season-1"))
            ),
            detail.children
        )
        detail.selectSeason(second.metadata.id)
        assertEquals(second.metadata.id, detail.children.selectedSeasonId)
        assertEquals(listOf("episode-2"), detail.children.episodeList.map { it.metadata.id })
    }

    @Test
    fun itemChildLayouts() = runBlocking {
        val season = EmbyFixture.season("season-1")
        val seasonDetail = makeDetail(
            season.metadata.id,
            FakeMediaServerClient(
                itemById = mapOf(season.metadata.id to MediaServerLibraryItem.Season(season)),
                childrenById = mapOf(season.metadata.id to listOf(MediaServerLibraryItem.Episode(vmEpisode("episode-1", "season-1"))))
            )
        )
        seasonDetail.refresh()
        assertEquals(MediaServerDetailChildren.Episodes(listOf(vmEpisode("episode-1", "season-1"))), seasonDetail.children)

        val collection = EmbyFixture.boxSet("collection")
        val member = EmbyFixture.movie("member")
        val collectionDetail = makeDetail(
            collection.metadata.id,
            FakeMediaServerClient(
                itemById = mapOf(collection.metadata.id to collection),
                childrenById = mapOf(collection.metadata.id to listOf(member))
            )
        )
        collectionDetail.refresh()
        assertEquals(MediaServerDetailChildren.Collection(listOf(member)), collectionDetail.children)

        val movie = EmbyFixture.movie("movie")
        val movieDetail = makeDetail(movie.metadata.id, FakeMediaServerClient(itemById = mapOf(movie.metadata.id to movie)))
        movieDetail.refresh()
        assertEquals("movie", movieDetail.item?.metadata?.id)
        assertEquals(MediaServerDetailChildren.None, movieDetail.children)
    }

    @Test
    fun aDeclinedCleartextAddressDoesNotConnect() = runBlocking {
        val policy = CleartextExposurePolicy()
        val session = MediaServerSessionViewModel(
            client = FakeMediaServerClient(authenticatedServer = EmbyFixture.server),
            store = InMemoryMediaServerStore()
        )
        val connection = MediaServerConnectionViewModel(
            session = session,
            cleartextExposurePolicy = policy,
            cleartextApprovalHandler = { false }
        )
        connection.address = "http://example.test:8096"
        connection.username = "TestUser"
        connection.password = "secret"
        assertFalse(connection.connect())
        assertNull(session.server)
    }

    @Test
    fun connectionSuccessAndFailure() = runBlocking {
        val successStore = InMemoryMediaServerStore()
        val successSession = MediaServerSessionViewModel(
            client = FakeMediaServerClient(authenticatedServer = EmbyFixture.server),
            store = successStore
        )
        val success = MediaServerConnectionViewModel(
            session = successSession,
            cleartextExposurePolicy = CleartextExposurePolicy(),
            cleartextApprovalHandler = { true }
        )
        success.address = "example.test:8096"
        success.username = "TestUser"
        success.password = "secret"
        assertTrue(success.connect())
        assertEquals(EmbyFixture.server, successSession.server)
        assertEquals(EmbyFixture.server, successStore.savedServer)

        val failureSession = MediaServerSessionViewModel(
            client = FakeMediaServerClient(authenticationError = MediaServerError.HttpStatus(401)),
            store = InMemoryMediaServerStore()
        )
        val failure = MediaServerConnectionViewModel(
            session = failureSession,
            cleartextExposurePolicy = CleartextExposurePolicy(),
            cleartextApprovalHandler = { true }
        )
        failure.address = "http://example.test:8096"
        failure.username = "TestUser"
        assertFalse(failure.connect())
        assertNull(failureSession.server)
        assertNotNull(failure.errorMessage)
    }

    @Test
    fun connectionRemoteFailureMessages() = runBlocking {
        val cases = listOf(
            RemoteConnectionFailure.CREDENTIALS_REJECTED to "Credentials rejected. Check your username and password.",
            RemoteConnectionFailure.REQUIRES_HTTPS to "This server requires HTTPS. Add https:// to the address and try again.",
            RemoteConnectionFailure.SERVER_UNREACHABLE to "Server unreachable. Check the address and your network connection."
        )
        for ((failure, expectedMessage) in cases) {
            val session = MediaServerSessionViewModel(
                client = FakeMediaServerClient(authenticationError = failure.asException()),
                store = InMemoryMediaServerStore()
            )
            val connection = MediaServerConnectionViewModel(
                session = session,
                cleartextExposurePolicy = CleartextExposurePolicy(),
                cleartextApprovalHandler = { true }
            )
            connection.address = "http://example.test:8096"
            assertFalse(connection.connect())
            assertEquals(expectedMessage, connection.errorMessage)
        }
    }

    @Test
    fun embySignInSuccessAndReceiptShape() = runBlocking {
        val store = InMemoryMediaServerStore()
        val session = MediaServerSessionViewModel(
            client = FakeMediaServerClient(authenticatedServer = EmbyFixture.server),
            store = store
        )
        val identityBytes = automationIdentityBytes()
        val digest = "sha256:${sha256Hex(identityBytes)}"
        val receipt = session.embySignIn(identityBytes, digest)
        assertEquals(MediaServerSignInReceipt.SCHEMA_VALUE, receipt.schema)
        assertEquals(digest, receipt.identityDigest)
        assertEquals(EmbyFixture.server.id, receipt.serverID)
        assertEquals(EmbyFixture.server.userId, receipt.userID)
        assertTrue(receipt.persisted)
        assertEquals(EmbyFixture.server, store.savedServer)
        assertEquals(EmbyFixture.server, session.server)

        val encoded = json.encodeToString(receipt)
        val obj = json.parseToJsonElement(encoded).jsonObject
        assertEquals(MediaServerSignInReceipt.SCHEMA_VALUE, obj["schema"]?.jsonPrimitive?.contentOrNull)
        assertEquals(EmbyFixture.server.id, obj["serverID"]?.jsonPrimitive?.contentOrNull)
        assertEquals(EmbyFixture.server.userId, obj["userID"]?.jsonPrimitive?.contentOrNull)
        assertEquals(digest, obj["identityDigest"]?.jsonPrimitive?.contentOrNull)
        assertEquals(true, obj["persisted"]?.jsonPrimitive?.booleanOrNull)
        assertNull(obj["itemID"])
        assertNull(obj["mediaSourceID"])
        assertNull(obj["externalSubtitleStreamIndex"])
        assertNull(obj["externalSubtitleSourceID"])
    }

    @Test
    fun embySignInRejectsDigestMismatch() = runBlocking {
        val store = InMemoryMediaServerStore()
        val session = MediaServerSessionViewModel(
            client = FakeMediaServerClient(authenticatedServer = EmbyFixture.server),
            store = store
        )
        val wrongDigest = "sha256:${"0".repeat(64)}"
        var thrown: MediaServerSignInError? = null
        try {
            session.embySignIn(automationIdentityBytes(), wrongDigest)
        } catch (err: MediaServerSignInError) {
            thrown = err
        }
        assertEquals(MediaServerSignInError.IdentityDigestMismatch, thrown)
        assertNull(store.savedServer)
        assertNull(session.server)
    }

    private fun automationIdentityBytes(): ByteArray {
        val identity = MediaServerAutomationRuntimeIdentity(
            schema = MediaServerAutomationRuntimeIdentity.SCHEMA_VALUE,
            address = "http://example.test:8096",
            username = "TestUser",
            password = "secret",
            serverID = "server",
            userID = "user"
        )
        return json.encodeToString(identity).toByteArray(Charsets.UTF_8)
    }

    private fun makeDetail(
        id: String,
        client: FakeMediaServerClient,
        knownItem: MediaServerLibraryItem? = null
    ): MediaServerDetailViewModel = MediaServerDetailViewModel(
        itemId = id,
        client = client,
        session = EmbyFixture.session(client),
        knownItem = knownItem
    )

    private fun vmEpisode(id: String, seasonId: String): MediaServerEpisode =
        EmbyFixture.episode(id = id, seasonId = seasonId, seasonNumber = 1, episodeNumber = if (id.endsWith("2")) 2 else 1)

    private suspend fun expectSeriesOrder(
        seasons: List<MediaServerSeason>,
        seasonId: String,
        episodes: List<MediaServerEpisode>,
        expectedSeasons: List<String>,
        expectedSelected: String,
        expectedEpisodes: List<String>
    ) {
        val series = EmbyFixture.series("series")
        val client = FakeMediaServerClient(
            itemById = mapOf(series.metadata.id to series),
            childrenById = mapOf(
                series.metadata.id to seasons.map { MediaServerLibraryItem.Season(it) },
                seasonId to episodes.map { MediaServerLibraryItem.Episode(it) }
            )
        )
        val detail = makeDetail(series.metadata.id, client)
        detail.refresh()
        val seasonChildren = detail.children as? MediaServerDetailChildren.Seasons
        assertNotNull(seasonChildren)
        assertEquals("series", detail.item?.metadata?.id)
        assertEquals(expectedSeasons, seasonChildren!!.all.map { it.metadata.id })
        assertEquals(expectedSelected, seasonChildren.selected)
        assertEquals(expectedEpisodes, seasonChildren.episodes.map { it.metadata.id })
    }
}

private class ViewModelRequestGate {
    private val mutex = Mutex()
    private var armed = false
    private var arrived = false
    private var arrival = CompletableDeferred<Unit>()
    private var pending = CompletableDeferred<Unit>()

    suspend fun arm() = mutex.withLock {
        armed = true
        arrived = false
        arrival = CompletableDeferred()
        pending = CompletableDeferred()
    }

    suspend fun holdIfArmed() {
        val releaseSignal = mutex.withLock {
            if (!armed) return
            arrived = true
            arrival.complete(Unit)
            pending
        }
        releaseSignal.await()
    }

    suspend fun waitForArrival() {
        val waiter = mutex.withLock {
            if (arrived) return
            arrival
        }
        waiter.await()
    }

    suspend fun release() = mutex.withLock {
        armed = false
        pending.complete(Unit)
    }
}

private class SearchResponseGate {
    private val mutex = Mutex()
    private val requests = HashMap<String, CompletableDeferred<MediaServerItemPage>>()
    private val waiters = HashMap<String, CompletableDeferred<Unit>>()

    suspend fun response(term: String): MediaServerItemPage {
        val deferred = mutex.withLock {
            val d = CompletableDeferred<MediaServerItemPage>()
            requests[term] = d
            waiters.remove(term)?.complete(Unit)
            d
        }
        return deferred.await()
    }

    suspend fun waitForRequest(term: String) {
        val waiter = mutex.withLock {
            if (requests.containsKey(term)) return
            waiters.getOrPut(term) { CompletableDeferred() }
        }
        waiter.await()
    }

    suspend fun complete(term: String, items: List<MediaServerLibraryItem>) {
        val d = mutex.withLock { requests.remove(term) }
        d?.complete(MediaServerItemPage(items, items.size))
    }
}

private class ParallelHomeTracker(
    private val expectedWaveOne: Int,
    private val expectedLatest: Int
) {
    private val mutex = Mutex()
    private var activeWaveOne = 0
    private var maxWaveOne = 0
    private val waveOneBarrier = CompletableDeferred<Unit>()
    private var activeLatest = 0
    private var maxLatest = 0
    private val latestBarrier = CompletableDeferred<Unit>()

    suspend fun enterWaveOne() {
        val shouldWait = mutex.withLock {
            activeWaveOne += 1
            if (activeWaveOne > maxWaveOne) maxWaveOne = activeWaveOne
            if (activeWaveOne >= expectedWaveOne) {
                waveOneBarrier.complete(Unit)
                false
            } else {
                true
            }
        }
        if (shouldWait) waveOneBarrier.await()
    }

    suspend fun leaveWaveOne() = mutex.withLock { activeWaveOne -= 1 }

    suspend fun enterLatest() {
        val shouldWait = mutex.withLock {
            activeLatest += 1
            if (activeLatest > maxLatest) maxLatest = activeLatest
            if (activeLatest >= expectedLatest) {
                latestBarrier.complete(Unit)
                false
            } else {
                true
            }
        }
        if (shouldWait) latestBarrier.await()
    }

    suspend fun leaveLatest() = mutex.withLock { activeLatest -= 1 }

    suspend fun snapshot(): Pair<Int, Int> = mutex.withLock { maxWaveOne to maxLatest }
}

private class ParallelHomeMediaServerClient(
    private val viewValues: List<MediaServerLibraryView>,
    private val resumeValues: List<MediaServerLibraryItem>,
    private val nextUpValues: List<MediaServerLibraryItem>,
    private val latestValues: Map<String, List<MediaServerLibraryItem>>,
    private val tracker: ParallelHomeTracker
) : MediaServerClientProtocol {
    override val kind: MediaServerKind = MediaServerKind.EMBY

    override suspend fun authenticate(login: MediaServerLogin): MediaServerAuthenticatedServer = EmbyFixture.server

    override suspend fun views(server: MediaServerAuthenticatedServer): List<MediaServerLibraryView> {
        tracker.enterWaveOne()
        try {
            return viewValues
        } finally {
            tracker.leaveWaveOne()
        }
    }

    override suspend fun resumeItems(
        server: MediaServerAuthenticatedServer,
        query: MediaServerItemQuery
    ): MediaServerItemPage {
        tracker.enterWaveOne()
        try {
            return MediaServerItemPage(resumeValues, resumeValues.size)
        } finally {
            tracker.leaveWaveOne()
        }
    }

    override suspend fun nextUp(
        server: MediaServerAuthenticatedServer,
        seriesId: String?,
        startIndex: Int?,
        limit: Int?
    ): MediaServerItemPage {
        tracker.enterWaveOne()
        try {
            return MediaServerItemPage(nextUpValues, nextUpValues.size)
        } finally {
            tracker.leaveWaveOne()
        }
    }

    override suspend fun latestItems(
        viewId: String,
        server: MediaServerAuthenticatedServer,
        limit: Int?
    ): List<MediaServerLibraryItem> {
        tracker.enterLatest()
        try {
            return latestValues[viewId].orEmpty()
        } finally {
            tracker.leaveLatest()
        }
    }

    override suspend fun items(viewId: String, server: MediaServerAuthenticatedServer, query: MediaServerItemQuery): MediaServerItemPage =
        MediaServerItemPage(emptyList(), 0)

    override suspend fun item(itemId: String, server: MediaServerAuthenticatedServer): MediaServerLibraryItem =
        throw MediaServerError.InvalidResponse

    override suspend fun children(parent: MediaServerLibraryItem, server: MediaServerAuthenticatedServer, query: MediaServerItemQuery): MediaServerItemPage =
        MediaServerItemPage(emptyList(), 0)

    override suspend fun search(searchTerm: String, server: MediaServerAuthenticatedServer, query: MediaServerItemQuery): MediaServerItemPage =
        MediaServerItemPage(emptyList(), 0)

    override fun imageUrl(itemId: String, type: MediaServerImageType, tag: String?, size: MediaServerImageSize?, server: MediaServerAuthenticatedServer): String =
        "http://example.test/image"

    override suspend fun playbackInfo(item: MediaServerLibraryItem, server: MediaServerAuthenticatedServer): MediaServerPlaybackSession =
        throw MediaServerError.DirectPlayUnavailable(item.metadata.id)

    override fun externalSubtitleUrl(stream: MediaServerMediaStream, server: MediaServerAuthenticatedServer): String =
        throw MediaServerError.ExternalSubtitleUnavailable(stream.index)

    override suspend fun sendPlayingStarted(report: MediaServerPlaybackReport, server: MediaServerAuthenticatedServer) = Unit
    override suspend fun sendProgress(report: MediaServerPlaybackReport, server: MediaServerAuthenticatedServer) = Unit
    override suspend fun sendStopped(report: MediaServerPlaybackReport, server: MediaServerAuthenticatedServer) = Unit
}
