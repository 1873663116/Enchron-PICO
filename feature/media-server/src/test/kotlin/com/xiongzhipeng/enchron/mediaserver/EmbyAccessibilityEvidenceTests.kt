package com.xiongzhipeng.enchron.mediaserver

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EmbyAccessibilityEvidenceTests {
    @Test
    fun routeAndSeasonEvidence() {
        val server = MediaServerAuthenticatedServer(
            id = "server-regression",
            name = "Regression",
            baseAddress = "http://192.0.2.10:8096",
            accessToken = "secret-token-that-must-not-leak",
            userId = "user-regression"
        )
        val library = MediaServerLibraryView(
            id = "library-regression",
            name = "Regression Library",
            collectionType = "tvshows"
        )
        val series = EmbyFixture.series("series-regression")
        val firstSeason = EmbyFixture.season(id = "season-1", seriesId = "series-regression", indexNumber = 1)
        val secondSeason = EmbyFixture.season(id = "season-2", seriesId = "series-regression", indexNumber = 2)
        val firstEpisode = EmbyFixture.episode(id = "episode-1", seriesId = "series-regression", seasonId = "season-1", seasonNumber = 1, episodeNumber = 1)
        val secondEpisode = EmbyFixture.episode(id = "episode-2", seriesId = "series-regression", seasonId = "season-2", seasonNumber = 2, episodeNumber = 1)
        val shelves = listOf(
            MediaServerDomainHomeShelf(MediaServerDomainHomeShelf.Kind.NextUp, "Next Up", listOf(MediaServerLibraryItem.Episode(firstEpisode))),
            MediaServerDomainHomeShelf(MediaServerDomainHomeShelf.Kind.RecentlyAdded(library.id), "Recently Added", listOf(series))
        )
        val journal = MediaServerEvidenceJournal()
        journal.recordHomeActivation(MediaServerHomeCardSurface.POSTER, "Emby-PosterCard-series-regression", series, series.metadata.id)
        journal.recordHomeActivation(MediaServerHomeCardSurface.NEXT_UP, "Emby-PosterCard-episode-1", MediaServerLibraryItem.Episode(firstEpisode), firstEpisode.metadata.id)
        journal.recordDetail(
            item = series,
            children = MediaServerDetailChildren.Seasons(
                all = listOf(firstSeason, secondSeason),
                selected = secondSeason.metadata.id,
                episodes = listOf(secondEpisode)
            ),
            primaryPlaybackItem = null
        )
        journal.recordSeasonTransition(
            seriesId = series.metadata.id,
            declaredSeasons = listOf(firstSeason, secondSeason),
            requestedSeasonId = secondSeason.metadata.id,
            beforeSelectedSeasonId = firstSeason.metadata.id,
            beforeEpisodes = listOf(firstEpisode),
            afterSelectedSeasonId = secondSeason.metadata.id,
            afterEpisodes = listOf(secondEpisode)
        )
        val evidence = MediaServerAccessibilityEvidence(
            server = server,
            navigation = MediaServerNavigationModel(destination = MediaServerNavigationModel.Destination.Home, initialPath = listOf(series)),
            libraries = listOf(library),
            shelves = shelves,
            homeIsLoading = false,
            homeErrorMessage = null,
            journal = journal
        )
        assertEquals("enchron.emby.accessibility-evidence@2", evidence.document.schema)
        assertEquals("server-regression", evidence.document.account.serverID)
        assertEquals("user-regression", evidence.document.account.userID)
        assertEquals(listOf("nextUp", "recentlyAdded"), evidence.document.home.shelves.map { it.kind })
        assertEquals(listOf("poster", "nextUp"), evidence.document.home.activations.map { it.surface })
        assertEquals(listOf("series-regression", "episode-1"), evidence.document.home.activations.map { it.resultingItemID })
        assertEquals("series-regression", evidence.document.detail.value?.seriesID)
        assertEquals(listOf("season-1", "season-2"), evidence.document.detail.value?.declaredSeasonIDs)
        assertEquals(listOf("episode-1"), evidence.document.seasonTransitions.last().beforeEpisodeIDs)
        assertEquals(listOf("episode-2"), evidence.document.seasonTransitions.last().afterEpisodeIDs)
        assertEquals(MediaServerObservation.Status.UNAVAILABLE, evidence.document.fixtureDigest.status)
        assertEquals(MediaServerObservation.Status.UNAVAILABLE, evidence.document.localViewingStateWriteCount.status)
        assertFalse(evidence.accessibilityValue.contains("secret-token"))
    }

    @Test
    fun seriesResumeEvidence() {
        val series = EmbyFixture.series("series-regression")
        val season = EmbyFixture.season(id = "season-2", seriesId = "series-regression", indexNumber = 2)
        val episode = EmbyFixture.episode(id = "episode-20", seriesId = "series-regression", seasonId = "season-2", seasonNumber = 2, episodeNumber = 1)
        val journal = MediaServerEvidenceJournal()
        journal.recordDetail(
            item = series,
            children = MediaServerDetailChildren.Seasons(
                all = listOf(season),
                selected = season.metadata.id,
                episodes = listOf(episode)
            ),
            primaryPlaybackItem = MediaServerLibraryItem.Episode(episode)
        )
        assertEquals("series-regression", journal.detail?.itemID)
        assertEquals("series", journal.detail?.itemKind)
        assertEquals("season-2", journal.detail?.selectedSeasonID)
        assertEquals("episode-20", journal.detail?.primaryPlaybackItemID)
        assertEquals(listOf("Emby-Detail-Play"), journal.detail?.playbackActionIDs)
    }

    @Test
    fun observationStates() {
        val zero = MediaServerObservation.observed(0)
        val missing = MediaServerObservation.unavailable<Int>("not-observed")
        assertEquals(MediaServerObservation.Status.OBSERVED, zero.status)
        assertEquals(0, zero.value)
        assertNull(zero.reason)
        assertEquals(MediaServerObservation.Status.UNAVAILABLE, missing.status)
        assertNull(missing.value)
        assertEquals("not-observed", missing.reason)
        val encoder = Json { encodeDefaults = true }
        assertNotEquals(encoder.encodeToString(zero), encoder.encodeToString(missing))
    }

    @Test
    fun playbackProjection() {
        val server = EmbyFixture.server
        val journal = MediaServerEvidenceJournal()
        journal.recordPreparedPlayback(
            MediaServerPreparedPlaybackEvidence(
                serverId = server.id,
                userId = server.userId,
                itemId = "episode",
                mediaSourceId = "source",
                playSessionId = "play-session",
                requestedAction = MediaServerPlaybackStartAction.RESUME,
                freshServerProgressTicks = 50_000_000L,
                appliedStartTicks = 50_000_000L
            )
        )
        val events = listOf(
            MediaServerAcceptedPlaybackReport.Event.STARTED to 50_000_000L,
            MediaServerAcceptedPlaybackReport.Event.PROGRESS to 60_000_000L,
            MediaServerAcceptedPlaybackReport.Event.STOPPED to 70_000_000L
        )
        for ((event, pos) in events) {
            journal.recordAcceptedPlaybackReport(
                MediaServerAcceptedPlaybackReport(
                    event = event,
                    serverId = server.id,
                    userId = server.userId,
                    itemId = "episode",
                    mediaSourceId = "source",
                    playSessionId = "play-session",
                    positionTicks = pos
                )
            )
        }
        val document = MediaServerAccessibilityEvidence(
            server = server,
            navigation = MediaServerNavigationModel(),
            libraries = emptyList(),
            shelves = emptyList(),
            homeIsLoading = false,
            homeErrorMessage = null,
            journal = journal
        ).document
        assertEquals(listOf("resume"), document.preparedPlaybacks.map { it.requestedAction })
        assertEquals(listOf(50_000_000L), document.preparedPlaybacks.map { it.freshServerProgressTicks.value })
        assertEquals(listOf(50_000_000L), document.preparedPlaybacks.map { it.appliedStartTicks })
        assertEquals(listOf("started", "progress", "stopped"), document.playbackSessions.first().acceptedReports.map { it.event })
        assertEquals(listOf(50_000_000L, 60_000_000L, 70_000_000L), document.playbackSessions.first().acceptedReports.map { it.positionTicks })
        assertEquals(70_000_000L, document.playbackSessions.first().latestPositionTicks)
        assertEquals(MediaServerObservation.Status.UNAVAILABLE, document.playbackSessions.first().serverReadbackProgressTicks.status)
    }
}
