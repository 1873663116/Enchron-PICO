package com.xiongzhipeng.enchron.mediaserver

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class EmbyDecodingTests {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun publicSystemInfoFixture() {
        val raw = """
            {
              "LocalAddresses": [],
              "RemoteAddresses": [],
              "ServerName": "Mac-mini",
              "Version": "4.9.5.0",
              "Id": "0123456789abcdef0123456789abcdef"
            }
        """.trimIndent()
        val info = json.decodeFromString(EmbyPublicSystemInfo.serializer(), raw)
        assertEquals("4.9.5.0", info.version)
        assertEquals("Mac-mini", info.serverName)
    }

    @Test
    fun publicUsersFixture() {
        val raw = """
            [
              {
                "Name": "TestUser",
                "ServerId": "0123456789abcdef0123456789abcdef",
                "Id": "fedcba9876543210fedcba9876543210",
                "HasPassword": true,
                "HasConfiguredPassword": true
              }
            ]
        """.trimIndent()
        val users = json.decodeFromString(ListSerializer(EmbyPublicUser.serializer()), raw)
        assertEquals(listOf("TestUser"), users.map { it.name })
        assertFalse(raw.contains("token", ignoreCase = true))
    }
}
