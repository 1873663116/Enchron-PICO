package com.xiongzhipeng.enchron.mediasource

import java.net.ConnectException
import java.net.MalformedURLException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URISyntaxException
import java.net.UnknownHostException
import java.util.Collections
import java.util.IdentityHashMap
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import java.security.SecureRandom
import java.security.cert.X509Certificate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

interface MediaByteSource : AutoCloseable {
    val identifier: String
    val declaredLength: Long?
    fun readAt(offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int): Int
    fun cancel()
    fun onSeek() {}
    fun finishContainerIndexOpen() {}
    fun discardContainerIndexOpen() {}
}

data class MediaSourceIdentity(
    val scheme: String,
    val sourceId: String,
    val path: String
)

enum class RemoteAddressScope {
    LOOPBACK,
    PRIVATE_NETWORK,
    LINK_LOCAL,
    CARRIER_GRADE_NAT,
    MULTICAST_DNS_NAME,
    UNQUALIFIED_NAME,
    PUBLIC_ADDRESS,
    QUALIFIED_NAME;

    val keepsCleartextOffThePublicInternet: Boolean
        get() = when (this) {
            LOOPBACK,
            PRIVATE_NETWORK,
            LINK_LOCAL,
            CARRIER_GRADE_NAT,
            MULTICAST_DNS_NAME,
            UNQUALIFIED_NAME -> true
            PUBLIC_ADDRESS,
            QUALIFIED_NAME -> false
        }

    companion object {
        fun classify(host: String): RemoteAddressScope {
            val literal = host.trim().trimStart('[').trimEnd(']')
            val ipv4 = parseIpv4(literal)
            if (ipv4 != null) {
                return scopeOfIpv4(ipv4)
            }
            val ipv6 = parseIpv6(literal)
            if (ipv6 != null) {
                val mapped = extractIpv4Mapped(ipv6)
                return if (mapped != null) scopeOfIpv4(mapped) else scopeOfIpv6(ipv6)
            }
            if (literal.lowercase().endsWith(".local")) {
                return MULTICAST_DNS_NAME
            }
            return if (literal.contains('.')) QUALIFIED_NAME else UNQUALIFIED_NAME
        }

        private fun scopeOfIpv4(octets: IntArray): RemoteAddressScope {
            val b0 = octets[0]
            val b1 = octets[1]
            return when {
                b0 == 127 -> LOOPBACK
                b0 == 10 -> PRIVATE_NETWORK
                b0 == 192 && b1 == 168 -> PRIVATE_NETWORK
                b0 == 172 && b1 in 16..31 -> PRIVATE_NETWORK
                b0 == 169 && b1 == 254 -> LINK_LOCAL
                b0 == 100 && b1 in 64..127 -> CARRIER_GRADE_NAT
                else -> PUBLIC_ADDRESS
            }
        }

        private fun scopeOfIpv6(bytes: IntArray): RemoteAddressScope {
            var allZeroPrefix = true
            for (i in 0 until 15) {
                if (bytes[i] != 0) {
                    allZeroPrefix = false
                    break
                }
            }
            if (allZeroPrefix && bytes[15] == 1) return LOOPBACK
            if (bytes[0] == 0xFE && (bytes[1] and 0xC0) == 0x80) return LINK_LOCAL
            if ((bytes[0] and 0xFE) == 0xFC) return PRIVATE_NETWORK
            return PUBLIC_ADDRESS
        }

        private fun extractIpv4Mapped(bytes: IntArray): IntArray? {
            for (i in 0 until 10) {
                if (bytes[i] != 0) return null
            }
            if (bytes[10] != 0xFF || bytes[11] != 0xFF) return null
            return intArrayOf(bytes[12], bytes[13], bytes[14], bytes[15])
        }

        private fun parseIpv4(text: String): IntArray? {
            val parts = text.split('.')
            if (parts.size != 4) return null
            val out = IntArray(4)
            for (i in 0 until 4) {
                val part = parts[i]
                if (part.isEmpty() || part.length > 3) return null
                if (part.length > 1 && part[0] == '0') return null
                for (ch in part) {
                    if (ch !in '0'..'9') return null
                }
                val value = part.toIntOrNull() ?: return null
                if (value !in 0..255) return null
                out[i] = value
            }
            return out
        }

        private fun parseIpv6(raw: String): IntArray? {
            if (!raw.contains(':')) return null
            val zoneIndex = raw.indexOf('%')
            val text = if (zoneIndex >= 0) raw.substring(0, zoneIndex) else raw
            if (text.isEmpty()) return null
            val doubleColonParts = text.split("::")
            if (doubleColonParts.size > 2) return null

            val leftTokens = parseIpv6Side(doubleColonParts[0]) ?: return null
            val rightTokens = if (doubleColonParts.size == 2) {
                parseIpv6Side(doubleColonParts[1]) ?: return null
            } else {
                emptyList()
            }

            val totalGroups = leftTokens.size + rightTokens.size
            val groups = IntArray(8)
            if (doubleColonParts.size == 2) {
                if (totalGroups >= 8) return null
                var idx = 0
                for (g in leftTokens) groups[idx++] = g
                val zeros = 8 - totalGroups
                idx += zeros
                for (g in rightTokens) groups[idx++] = g
            } else {
                if (totalGroups != 8) return null
                for (i in 0 until 8) groups[i] = leftTokens[i]
            }

            val bytes = IntArray(16)
            for (i in 0 until 8) {
                bytes[i * 2] = (groups[i] ushr 8) and 0xFF
                bytes[i * 2 + 1] = groups[i] and 0xFF
            }
            return bytes
        }

        private fun parseIpv6Side(side: String): List<Int>? {
            if (side.isEmpty()) return emptyList()
            val segments = side.split(':')
            val out = ArrayList<Int>(segments.size + 1)
            for (i in segments.indices) {
                val seg = segments[i]
                if (seg.isEmpty()) return null
                if (seg.contains('.')) {
                    if (i != segments.lastIndex) return null
                    val ipv4 = parseIpv4(seg) ?: return null
                    out.add((ipv4[0] shl 8) or ipv4[1])
                    out.add((ipv4[2] shl 8) or ipv4[3])
                } else {
                    if (seg.length > 4) return null
                    val value = seg.toIntOrNull(16) ?: return null
                    if (value !in 0..0xFFFF) return null
                    out.add(value)
                }
            }
            return out
        }
    }
}

sealed interface CleartextDecision {
    data object Proceed : CleartextDecision
    data class AskBeforeSending(val host: String) : CleartextDecision
}

class CleartextExposurePolicy(
    private val acknowledgedHosts: MutableSet<String> = mutableSetOf(),
    @Volatile var approvalHandler: (suspend (String) -> Boolean)? = null
) {
    private val lock = Any()

    fun decision(scheme: String, host: String): CleartextDecision {
        if (!scheme.equals("http", ignoreCase = true)) return CleartextDecision.Proceed
        val trimmed = host.trim()
        if (trimmed.isEmpty()) return CleartextDecision.Proceed
        val scope = RemoteAddressScope.classify(trimmed)
        if (scope.keepsCleartextOffThePublicInternet) return CleartextDecision.Proceed
        val key = acknowledgementKey(trimmed)
        val acknowledged = synchronized(lock) { key in acknowledgedHosts || trimmed.lowercase() in acknowledgedHosts }
        if (acknowledged) return CleartextDecision.Proceed
        return CleartextDecision.AskBeforeSending(trimmed)
    }

    fun decision(uri: URI): CleartextDecision {
        val scheme = uri.scheme ?: return CleartextDecision.Proceed
        val host = uri.host ?: return CleartextDecision.Proceed
        return decision(scheme, host)
    }

    fun decision(urlString: String): CleartextDecision {
        val uri = runCatching { URI(urlString) }.getOrNull() ?: return CleartextDecision.Proceed
        return decision(uri)
    }

    suspend fun authorize(uri: URI): Boolean {
        val current = decision(uri)
        if (current !is CleartextDecision.AskBeforeSending) return true
        val handler = approvalHandler ?: return true
        if (!handler(current.host)) return false
        acknowledge(current.host)
        return true
    }

    suspend fun authorize(urlString: String): Boolean {
        val uri = runCatching { URI(urlString) }.getOrNull() ?: return true
        return authorize(uri)
    }

    fun authorizeBlocking(uri: URI): Boolean {
        val current = decision(uri)
        if (current !is CleartextDecision.AskBeforeSending) return true
        val handler = approvalHandler ?: return false
        val approved = runBlocking { handler(current.host) }
        if (approved) {
            acknowledge(current.host)
        }
        return approved
    }

    fun acknowledge(host: String) {
        val normalized = host.trim().lowercase()
        if (normalized.isNotEmpty()) {
            synchronized(lock) {
                acknowledgedHosts.add(acknowledgementKey(normalized))
                acknowledgedHosts.add(normalized)
            }
        }
    }

    companion object {
        val shared = CleartextExposurePolicy()

        private fun acknowledgementKey(host: String): String =
            "cleartext-exposure-acknowledged.${host.trim().lowercase()}"
    }
}

data class RemoteConnectionEndpoint(
    val host: String,
    val port: Int
)

enum class RemoteConnectionFailure(val localizedDescription: String) {
    CREDENTIALS_REJECTED("Credentials rejected. Check your username and password."),
    SERVER_UNREACHABLE("Server unreachable. Check the address and your network connection."),
    INVALID_ADDRESS("Invalid address. Check the server address and try again."),
    REQUIRES_HTTPS("This server requires HTTPS. Add https:// to the address and try again.")
}

sealed interface RemoteConnectionResult {
    data object Connected : RemoteConnectionResult
    data class Failed(val failure: RemoteConnectionFailure) : RemoteConnectionResult
}

class RemoteConnectionFailureException(
    val failure: RemoteConnectionFailure,
    cause: Throwable? = null
) : Exception(failure.localizedDescription, cause)

class RemoteConnectionFailureDiagnoser(
    private val tlsProbe: suspend (RemoteConnectionEndpoint) -> Boolean = ::probeTlsHandshake
) {
    suspend fun diagnose(error: Throwable, attemptedUrl: URI): RemoteConnectionFailure {
        val direct = classifyThrowable(error)
        if (direct != null) return direct
        val scheme = attemptedUrl.scheme?.lowercase()
        val host = attemptedUrl.host
        val port = if (attemptedUrl.port > 0) attemptedUrl.port else 80
        if (scheme == "http" && !host.isNullOrEmpty() && port in 1..65535) {
            if (tlsProbe(RemoteConnectionEndpoint(host, port))) {
                return RemoteConnectionFailure.REQUIRES_HTTPS
            }
        }
        return RemoteConnectionFailure.SERVER_UNREACHABLE
    }

    private fun classifyThrowable(error: Throwable): RemoteConnectionFailure? {
        val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = error
        while (current != null && visited.add(current)) {
            when (current) {
                is RemoteConnectionFailureException -> return current.failure
                is MalformedURLException, is URISyntaxException -> return RemoteConnectionFailure.INVALID_ADDRESS
                is MediaSourceReadFailureException -> when (current.failure) {
                    MediaSourceReadFailure.ACCESS_DENIED -> return RemoteConnectionFailure.CREDENTIALS_REJECTED
                    else -> Unit
                }
                is SecurityException -> return RemoteConnectionFailure.CREDENTIALS_REJECTED
                is SocketTimeoutException, is ConnectException, is UnknownHostException, is SocketException -> Unit
            }
            current = current.cause
        }
        return null
    }

    companion object {
        val live = RemoteConnectionFailureDiagnoser(::probeTlsHandshake)

        private suspend fun probeTlsHandshake(endpoint: RemoteConnectionEndpoint): Boolean =
            withContext(Dispatchers.IO) {
                runCatching {
                    val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
                        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                    })
                    val sslContext = SSLContext.getInstance("TLS")
                    sslContext.init(null, trustAll, SecureRandom())
                    val socket = sslContext.socketFactory.createSocket() as SSLSocket
                    socket.use {
                        it.soTimeout = 3_000
                        it.connect(java.net.InetSocketAddress(endpoint.host, endpoint.port), 3_000)
                        it.startHandshake()
                        true
                    }
                }.getOrDefault(false)
            }
    }
}
