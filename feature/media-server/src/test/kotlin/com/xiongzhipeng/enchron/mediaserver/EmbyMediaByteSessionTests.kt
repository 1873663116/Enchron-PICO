package com.xiongzhipeng.enchron.mediaserver

import okhttp3.OkHttpClient
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class EmbyMediaByteSessionTests {
    @Test
    fun byteSourceUsesTheTrustedSession() {
        val source = MediaServerByteSource(
            streamUrl = "https://192.0.2.28:8920/emby/Videos/1/stream.mkv",
            accessToken = "token",
            contentLength = 1_024L
        )
        assertTrue(source.usesTrustedPolicyClient)
        assertNotSame(OkHttpClient(), source.httpClient)
        val untrusted = MediaServerByteSource(
            streamUrl = "https://192.0.2.28:8920/emby/Videos/1/stream.mkv",
            accessToken = "token",
            contentLength = 1_024L,
            clientOverride = OkHttpClient()
        )
        assertFalse(untrusted.usesTrustedPolicyClient)
    }
}
