package com.xiongzhipeng.enchron.mediaserver

import com.xiongzhipeng.enchron.mediasource.InMemoryCredentialStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmbyServerStoreTests {
    @Test
    fun serviceIsolation() {
        val credentials = InMemoryCredentialStore()
        for (kind in MediaServerKind.entries) {
            CredentialStoreMediaServerStore(credentials, sourceId = kind.credentialKey).saveServer(
                MediaServerAuthenticatedServer(
                    kind = kind,
                    id = "same",
                    name = kind.title,
                    baseAddress = "http://example.test",
                    accessToken = kind.rawValue,
                    userId = "same"
                )
            )
        }
        CredentialStoreMediaServerStore(credentials, sourceId = MediaServerKind.PLEX.credentialKey).deleteServer()
        val jellyfin = CredentialStoreMediaServerStore(credentials, sourceId = MediaServerKind.JELLYFIN.credentialKey).loadServer()
        val emby = CredentialStoreMediaServerStore(credentials, sourceId = MediaServerKind.EMBY.credentialKey).loadServer()
        assertEquals(MediaServerKind.JELLYFIN, jellyfin?.kind)
        assertEquals("jellyfin", jellyfin?.accessToken)
        assertEquals("emby", emby?.accessToken)
    }

    @Test
    fun roundTrip() {
        val credentials = InMemoryCredentialStore()
        val store = CredentialStoreMediaServerStore(credentials, sourceId = "test-emby")
        val server = MediaServerAuthenticatedServer(
            id = "server",
            name = "Living Room",
            baseAddress = "http://example.test:8096",
            accessToken = "access-token",
            userId = "user"
        )
        store.saveServer(server)
        assertEquals(server, store.loadServer())
        assertEquals("http://example.test:8096", credentials.get("test-emby")?.username)
        assertTrue(credentials.get("test-emby")?.password?.contains("access-token") == true)
        store.deleteServer()
        assertNull(store.loadServer())
    }
}
