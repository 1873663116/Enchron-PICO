package com.xiongzhipeng.enchron.mediaserver

import com.xiongzhipeng.enchron.mediasource.CredentialStore
import com.xiongzhipeng.enchron.mediasource.InMemoryCredentialStore
import com.xiongzhipeng.enchron.mediasource.StoredCredential
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.URI

interface MediaServerServerStoring {
    fun loadServer(): MediaServerAuthenticatedServer?
    fun saveServer(server: MediaServerAuthenticatedServer)
    fun deleteServer()
}

class CredentialStoreMediaServerStore(
    private val credentials: CredentialStore = InMemoryCredentialStore(),
    private val sourceId: String = MediaServerKind.EMBY.credentialKey
) : MediaServerServerStoring {
    @Serializable
    private data class Payload(
        val kind: MediaServerKind? = null,
        val serverId: String,
        val serverName: String,
        val userId: String,
        val accessToken: String
    )

    private val json = Json { ignoreUnknownKeys = true }

    override fun loadServer(): MediaServerAuthenticatedServer? {
        val stored = credentials.get(sourceId) ?: return null
        val address = stored.username.takeIf { it.isNotBlank() } ?: return null
        val uri = runCatching { URI(address) }.getOrNull() ?: return null
        if (uri.scheme.isNullOrBlank() || uri.host.isNullOrBlank()) return null
        val payload = json.decodeFromString(Payload.serializer(), stored.password)
        return MediaServerAuthenticatedServer(
            kind = payload.kind ?: MediaServerKind.EMBY,
            id = payload.serverId,
            name = payload.serverName,
            baseAddress = address,
            accessToken = payload.accessToken,
            userId = payload.userId
        )
    }

    override fun saveServer(server: MediaServerAuthenticatedServer) {
        val payload = Payload(
            kind = server.kind,
            serverId = server.id,
            serverName = server.name,
            userId = server.userId,
            accessToken = server.accessToken
        )
        val encoded = json.encodeToString(Payload.serializer(), payload)
        credentials.put(
            StoredCredential(
                sourceId = sourceId,
                username = server.baseAddress,
                password = encoded,
                accessToken = server.accessToken,
                userId = server.userId
            )
        )
    }

    override fun deleteServer() {
        credentials.remove(sourceId)
    }
}
