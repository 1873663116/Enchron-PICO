package com.xiongzhipeng.enchron.mediasource

interface MediaByteSource : AutoCloseable {
    val identifier: String
    val declaredLength: Long?
    fun readAt(offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int): Int
    fun cancel()
}

data class MediaSourceIdentity(
    val scheme: String,
    val sourceId: String,
    val path: String
)

enum class RemoteAddressScope {
    LOOPBACK,
    PRIVATE_LAN,
    LINK_LOCAL,
    CARRIER_GRADE_NAT,
    LOCAL_MDNS,
    BARE_HOSTNAME,
    PUBLIC_INTERNET;

    val keepsCleartextOffThePublicInternet: Boolean
        get() = this != PUBLIC_INTERNET

    companion object {
        fun classify(host: String): RemoteAddressScope {
            val normalized = host.trim().lowercase().removePrefix("[").removeSuffix("]")
            if (normalized.isEmpty()) return PUBLIC_INTERNET
            if (normalized == "localhost" || normalized == "::1") return LOOPBACK
            if (normalized.endsWith(".local")) return LOCAL_MDNS
            val ipv4 = parseIpv4(normalized)
            if (ipv4 != null) {
                val b0 = ipv4[0]
                val b1 = ipv4[1]
                return when {
                    b0 == 127 -> LOOPBACK
                    b0 == 10 -> PRIVATE_LAN
                    b0 == 172 && b1 in 16..31 -> PRIVATE_LAN
                    b0 == 192 && b1 == 168 -> PRIVATE_LAN
                    b0 == 169 && b1 == 254 -> LINK_LOCAL
                    b0 == 100 && b1 in 64..127 -> CARRIER_GRADE_NAT
                    else -> PUBLIC_INTERNET
                }
            }
            if (!normalized.contains('.')) return BARE_HOSTNAME
            return PUBLIC_INTERNET
        }

        private fun parseIpv4(text: String): IntArray? {
            val parts = text.split('.')
            if (parts.size != 4) return null
            val out = IntArray(4)
            for (i in 0 until 4) {
                val value = parts[i].toIntOrNull() ?: return null
                if (value !in 0..255) return null
                out[i] = value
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
    private val acknowledgedHosts: MutableSet<String> = mutableSetOf()
) {
    fun decision(scheme: String, host: String): CleartextDecision {
        if (!scheme.equals("http", ignoreCase = true)) return CleartextDecision.Proceed
        val normalized = host.trim().lowercase()
        if (normalized.isEmpty()) return CleartextDecision.Proceed
        val scope = RemoteAddressScope.classify(normalized)
        if (scope.keepsCleartextOffThePublicInternet) return CleartextDecision.Proceed
        if (normalized in acknowledgedHosts) return CleartextDecision.Proceed
        return CleartextDecision.AskBeforeSending(normalized)
    }

    fun acknowledge(host: String) {
        val normalized = host.trim().lowercase()
        if (normalized.isNotEmpty()) {
            acknowledgedHosts.add(normalized)
        }
    }
}
