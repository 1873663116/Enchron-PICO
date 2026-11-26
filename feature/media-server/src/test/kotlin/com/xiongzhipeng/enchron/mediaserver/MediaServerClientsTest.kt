package com.xiongzhipeng.enchron.mediaserver

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaServerClientsTest {
    @Test
    fun embyAndJellyfinClientEnforcesMediaBrowserAuthDirectPlayFilterAndExtensionlessStream() {
        val observedAuthHeaders = mutableListOf<String>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                observedAuthHeaders.add(request.getHeader("Authorization").orEmpty())
                return when {
                    request.path?.contains("/Users/AuthenticateByName") == true -> MockResponse().setBody(
                        """{"AccessToken":"tok-jf-1","User":{"Id":"u1"},"ServerId":"srv-jf"}"""
                    )
                    request.path?.contains("/Users/u1/Items?") == true -> MockResponse().setBody(
                        """
                        {
                          "Items": [
                            {
                              "Id": "item-42",
                              "Name": "Eighty Six",
                              "Type": "Episode",
                              "RunTimeTicks": 14400000000,
                              "MediaSources": [
                                {
                                  "Id": "ms-direct",
                                  "Name": "4K HEVC",
                                  "Container": "mkv",
                                  "Size": 500000000,
                                  "SupportsDirectPlay": true,
                                  "MediaStreams": [
                                    {"Type":"Subtitle","Index":5,"IsExternal":true,"Codec":"ass","Language":"chi","DisplayTitle":"Chinese ASS"}
                                  ]
                                },
                                {
                                  "Id": "ms-transcode-only",
                                  "Name": "Transcode",
                                  "Container": "mkv",
                                  "SupportsDirectPlay": false
                                }
                              ]
                            }
                          ]
                        }
                        """.trimIndent()
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val cfg = MediaServerConfig("jf-1", MediaServerKind.JELLYFIN, "Jellyfin", server.url("").toString(), "u1")
            val authClient = MediaBrowserClient(cfg, null, customClient = OkHttpClient())
            val session = authClient.authenticateByName("demo", "pass")
            assertEquals("tok-jf-1", session.accessToken)
            assertTrue(observedAuthHeaders.first().startsWith("MediaBrowser Client=\"Enchron\""))

            val authed = MediaBrowserClient(cfg, session.accessToken, customClient = OkHttpClient())
            val items = authed.listItems(parentId = "lib1")
            assertEquals(1, items.size)
            val versions = items.first().versions
            assertEquals(1, versions.size)
            assertEquals("ms-direct", versions.first().id)
            assertTrue(versions.first().streamUrl.contains("/Videos/item-42/stream?static=true"))
            assertFalse(versions.first().streamUrl.contains(".mkv"))
            assertEquals(1, versions.first().externalSubtitles.size)
            assertEquals(5, versions.first().externalSubtitles.first().deliveryIndex)
            assertTrue(observedAuthHeaders.last().contains("Token=\"tok-jf-1\""))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun plexClientToleratesPin404SeparatesOnDeckAndSendsMandatoryDurationMsOnTimeline() {
        var pinPolls = 0
        var timelineRequestPath = ""
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/v2/pins?strong=true") -> MockResponse().setBody(
                        """{"id":9001,"code":"ABCD","expiresIn":900}"""
                    )
                    path.startsWith("/api/v2/pins/9001") -> {
                        pinPolls++
                        if (pinPolls == 1) MockResponse().setResponseCode(404)
                        else MockResponse().setBody("""{"id":9001,"code":"ABCD","authToken":"plex-tok-9"}""")
                    }
                    path.startsWith("/hubs/continueWatching/items") -> MockResponse().setBody(
                        """{"MediaContainer":{"Metadata":[{"ratingKey":"101","title":"Continue Movie","type":"movie","duration":600000,"viewOffset":120000,"primaryExtraKey":"/library/metadata/999"}]}}"""
                    )
                    path.startsWith("/library/onDeck") -> MockResponse().setBody(
                        """{"MediaContainer":{"Metadata":[{"ratingKey":"202","title":"OnDeck Episode","type":"episode","duration":1200000}]}}"""
                    )
                    path.startsWith("/:/timeline") -> {
                        timelineRequestPath = path
                        MockResponse().setResponseCode(200)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val base = server.url("").toString()
            val cfg = MediaServerConfig("plex-1", MediaServerKind.PLEX, "Plex", base)
            val client = PlexClient(cfg, token = "plex-tok-9", plexTvBaseUrl = base, customClient = OkHttpClient())

            val pin = client.requestPin(nowMs = 1_000L)
            assertEquals(9001L, pin.id)
            assertNull(client.pollPin(pin, nowMs = 2_000L))
            val resolved = client.pollPin(pin, nowMs = 3_000L)
            assertNotNull(resolved)
            assertEquals("plex-tok-9", resolved?.authToken)

            val cw = client.listContinueWatching()
            val od = client.listOnDeck()
            assertEquals("101", cw.first().id)
            assertEquals("/library/metadata/999", cw.first().primaryExtraKey)
            assertEquals("202", od.first().id)

            assertTrue(client.reportTimeline("101", "playing", positionMs = 45_000L, durationMs = 600_000L))
            assertTrue(timelineRequestPath.contains("duration=600000"))
            assertTrue(timelineRequestPath.contains("time=45000"))
        } finally {
            server.shutdown()
        }
    }
}
