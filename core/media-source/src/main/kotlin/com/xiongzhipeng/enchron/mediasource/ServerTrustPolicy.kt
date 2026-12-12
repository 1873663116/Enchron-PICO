package com.xiongzhipeng.enchron.mediasource

import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import java.io.File
import java.lang.ref.WeakReference
import java.net.URI
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

data class ServerCertificateInfo(
    val address: String,
    val certificateName: String,
    val sha256Fingerprint: String,
    val validFrom: Date? = null,
    val validUntil: Date? = null
) {
    val id: String
        get() = address
}

sealed interface ServerCertificateApproval {
    val certificate: ServerCertificateInfo

    data class FirstContact(override val certificate: ServerCertificateInfo) : ServerCertificateApproval
    data class Replacement(
        override val certificate: ServerCertificateInfo,
        val previousFingerprint: String
    ) : ServerCertificateApproval
}

data class ServerCertificateChange(
    val address: String,
    val previousFingerprint: String,
    val currentFingerprint: String
)

class ServerCertificateChangedException(
    val host: String,
    val previousFingerprint: String,
    val observedFingerprint: String
) : CertificateException("Certificate changed for $host: expected $previousFingerprint, got $observedFingerprint")

class UntrustedServerCertificateException(
    val host: String,
    val observedFingerprint: String,
    val insideApprovalWindow: Boolean
) : CertificateException("Untrusted certificate for $host ($observedFingerprint)")

enum class CertificateVerificationOutcome {
    TRUSTED_SYSTEM,
    TRUSTED_PINNED,
    REQUIRES_APPROVAL,
    REJECTED_OUTSIDE_APPROVAL_WINDOW,
    CERTIFICATE_CHANGED
}

data class CertificateVerificationResult(
    val outcome: CertificateVerificationOutcome,
    val host: String,
    val observedFingerprint: String,
    val previousFingerprint: String? = null
)

class CertificatePinStore(
    private val backingFile: File? = null
) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val pins = LinkedHashMap<String, String>()
    private val policies = mutableListOf<WeakReference<ServerTrustPolicy>>()

    init {
        load()
    }

    @Synchronized
    internal fun registerPolicy(policy: ServerTrustPolicy) {
        policies.removeAll { ref ->
            val existing = ref.get()
            existing == null || existing === policy
        }
        policies.add(WeakReference(policy))
    }

    private fun activePoliciesLocked(): List<ServerTrustPolicy> {
        val active = mutableListOf<ServerTrustPolicy>()
        val iterator = policies.iterator()
        while (iterator.hasNext()) {
            val policy = iterator.next().get()
            if (policy == null) {
                iterator.remove()
            } else {
                active.add(policy)
            }
        }
        return active
    }

    @Synchronized
    fun fingerprintFor(host: String): String? = pins[normalizeHost(host)]

    fun trustFingerprint(host: String, derSha256Hex: String) {
        val normalized = normalizeHost(host)
        val updated = derSha256Hex.uppercase()
        val listeners = synchronized(this) {
            val previous = pins.put(normalized, updated)
            save()
            if (previous != null && previous != updated) activePoliciesLocked() else emptyList()
        }
        listeners.forEach { it.evictIdleConnections() }
    }

    fun removePin(host: String) {
        val listeners = synchronized(this) {
            val removed = pins.remove(normalizeHost(host))
            save()
            if (removed != null) activePoliciesLocked() else emptyList()
        }
        listeners.forEach { it.evictIdleConnections() }
    }

    fun clear() {
        val listeners = synchronized(this) {
            val hadPins = pins.isNotEmpty()
            pins.clear()
            backingFile?.delete()
            if (hadPins) activePoliciesLocked() else emptyList()
        }
        listeners.forEach { it.evictIdleConnections() }
    }

    fun reload() {
        val listeners = synchronized(this) {
            val before = LinkedHashMap(pins)
            pins.clear()
            load()
            if (before != pins) activePoliciesLocked() else emptyList()
        }
        listeners.forEach { it.evictIdleConnections() }
    }

    @Synchronized
    fun allPins(): Map<String, String> = LinkedHashMap(pins)

    private fun normalizeHost(host: String): String = host.trim().lowercase()

    private fun load() {
        val file = backingFile ?: return
        if (!file.exists()) return
        runCatching {
            val loaded = json.decodeFromString(
                MapSerializer(String.serializer(), String.serializer()),
                file.readText(Charsets.UTF_8)
            )
            pins.putAll(loaded)
        }
    }

    private fun save() {
        val file = backingFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(
                json.encodeToString(MapSerializer(String.serializer(), String.serializer()), pins),
                Charsets.UTF_8
            )
        }
    }

    companion object {
        fun sha256DerHex(certificate: X509Certificate): String {
            return sha256Hex(certificate.encoded)
        }

        fun sha256Hex(derBytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(derBytes)
            return digest.joinToString(":") { "%02X".format(it) }
        }
    }
}

class ServerTrustPolicy(
    val pinStore: CertificatePinStore = CertificatePinStore(),
    private val systemTrustManager: X509TrustManager? = loadDefaultTrustManager(),
    var onApprovalRequested: ((host: String, fingerprint: String) -> Boolean)? = null,
    var onCertificateChanged: ((host: String, previousFingerprint: String, observedFingerprint: String) -> Unit)? = null,
    @Volatile var approvalHandler: (suspend (ServerCertificateApproval) -> Boolean)? = null,
    @Volatile var certificateChangeHandler: ((ServerCertificateChange) -> Unit)? = null
) {
    private data class ClientCacheKey(
        val normalizedHost: String,
        val connectTimeoutSeconds: Long,
        val readTimeoutSeconds: Long
    )

    private val globalApprovalDepth = AtomicInteger(0)
    private val addressLock = Any()
    private val connectionApprovalDepth = HashMap<String, Int>()
    private val baseHttpClientLazy = lazy { OkHttpClient() }
    private val baseHttpClient: OkHttpClient by baseHttpClientLazy
    private val clientCache = ConcurrentHashMap<ClientCacheKey, OkHttpClient>()
    private val sslContexts = ConcurrentHashMap.newKeySet<SSLContext>()

    init {
        pinStore.registerPolicy(this)
    }

    internal fun evictIdleConnections() {
        for (sslContext in sslContexts) {
            val sessionContext = sslContext.clientSessionContext ?: continue
            val ids = sessionContext.ids
            while (ids.hasMoreElements()) {
                val id = ids.nextElement()
                sessionContext.getSession(id)?.invalidate()
            }
        }
        if (baseHttpClientLazy.isInitialized()) {
            baseHttpClient.connectionPool.evictAll()
        }
    }

    fun enterApprovalWindow() {
        globalApprovalDepth.incrementAndGet()
    }

    fun exitApprovalWindow() {
        globalApprovalDepth.updateAndGet { current -> if (current > 0) current - 1 else 0 }
    }

    val isInsideApprovalWindow: Boolean
        get() = globalApprovalDepth.get() > 0

    fun isInsideApprovalWindowFor(address: String): Boolean {
        val normalized = address.trim().lowercase()
        return synchronized(addressLock) {
            (connectionApprovalDepth[normalized] ?: 0) > 0
        } || globalApprovalDepth.get() > 0
    }

    fun <T> withApprovalWindow(block: () -> T): T {
        enterApprovalWindow()
        try {
            return block()
        } finally {
            exitApprovalWindow()
        }
    }

    suspend fun <T> withConnectionApproval(uri: URI, operation: suspend () -> T): T {
        val address = addressKey(uri)
        synchronized(addressLock) {
            connectionApprovalDepth[address] = (connectionApprovalDepth[address] ?: 0) + 1
        }
        try {
            return operation()
        } finally {
            synchronized(addressLock) {
                val remaining = (connectionApprovalDepth[address] ?: 1) - 1
                if (remaining <= 0) {
                    connectionApprovalDepth.remove(address)
                } else {
                    connectionApprovalDepth[address] = remaining
                }
            }
        }
    }

    suspend fun <T> withConnectionApproval(urlString: String, operation: suspend () -> T): T =
        withConnectionApproval(URI(urlString), operation)

    fun reportUntrustedCertificate(
        address: String,
        currentFingerprint: String,
        previousFingerprint: String?
    ): Boolean {
        val normalizedAddress = address.trim().lowercase()
        val normalizedCurrent = currentFingerprint.uppercase()
        if (previousFingerprint != null) {
            val normalizedPrev = previousFingerprint.uppercase()
            val change = ServerCertificateChange(
                address = normalizedAddress,
                previousFingerprint = normalizedPrev,
                currentFingerprint = normalizedCurrent
            )
            certificateChangeHandler?.invoke(change)
            onCertificateChanged?.invoke(normalizedAddress, normalizedPrev, normalizedCurrent)
        }
        return synchronized(addressLock) {
            (connectionApprovalDepth[normalizedAddress] ?: 0) > 0
        }
    }

    fun evaluate(host: String, observedFingerprint: String, systemTrusted: Boolean): CertificateVerificationResult {
        val normalizedHost = host.trim().lowercase()
        val normalizedFp = observedFingerprint.uppercase()
        val pinned = pinStore.fingerprintFor(normalizedHost)
        if (pinned != null) {
            return if (pinned.equals(normalizedFp, ignoreCase = true)) {
                CertificateVerificationResult(
                    outcome = CertificateVerificationOutcome.TRUSTED_PINNED,
                    host = normalizedHost,
                    observedFingerprint = normalizedFp,
                    previousFingerprint = pinned
                )
            } else {
                onCertificateChanged?.invoke(normalizedHost, pinned, normalizedFp)
                certificateChangeHandler?.invoke(
                    ServerCertificateChange(
                        address = normalizedHost,
                        previousFingerprint = pinned,
                        currentFingerprint = normalizedFp
                    )
                )
                CertificateVerificationResult(
                    outcome = CertificateVerificationOutcome.CERTIFICATE_CHANGED,
                    host = normalizedHost,
                    observedFingerprint = normalizedFp,
                    previousFingerprint = pinned
                )
            }
        }
        if (systemTrusted) {
            return CertificateVerificationResult(
                outcome = CertificateVerificationOutcome.TRUSTED_SYSTEM,
                host = normalizedHost,
                observedFingerprint = normalizedFp
            )
        }
        if (!isInsideApprovalWindowFor(normalizedHost)) {
            return CertificateVerificationResult(
                outcome = CertificateVerificationOutcome.REJECTED_OUTSIDE_APPROVAL_WINDOW,
                host = normalizedHost,
                observedFingerprint = normalizedFp
            )
        }
        val approved = onApprovalRequested?.invoke(normalizedHost, normalizedFp) == true
        if (approved) {
            pinStore.trustFingerprint(normalizedHost, normalizedFp)
            return CertificateVerificationResult(
                outcome = CertificateVerificationOutcome.TRUSTED_PINNED,
                host = normalizedHost,
                observedFingerprint = normalizedFp
            )
        }
        return CertificateVerificationResult(
            outcome = CertificateVerificationOutcome.REQUIRES_APPROVAL,
            host = normalizedHost,
            observedFingerprint = normalizedFp
        )
    }

    fun buildOkHttpClient(
        host: String,
        connectTimeoutSeconds: Long = 15L,
        readTimeoutSeconds: Long = 30L
    ): OkHttpClient {
        val key = ClientCacheKey(
            normalizedHost = host.trim().lowercase(),
            connectTimeoutSeconds = connectTimeoutSeconds,
            readTimeoutSeconds = readTimeoutSeconds
        )
        return clientCache.computeIfAbsent(key) { cacheKey ->
            val tm = HostBoundTofuTrustManager(cacheKey.normalizedHost, this, systemTrustManager)
            val sslContext = SSLContext.getInstance("TLS")
            sslContext.init(null, arrayOf(tm), SecureRandom())
            sslContexts.add(sslContext)
            baseHttpClient.newBuilder()
                .connectTimeout(cacheKey.connectTimeoutSeconds, TimeUnit.SECONDS)
                .readTimeout(cacheKey.readTimeoutSeconds, TimeUnit.SECONDS)
                .writeTimeout(cacheKey.readTimeoutSeconds, TimeUnit.SECONDS)
                .sslSocketFactory(sslContext.socketFactory, tm)
                .hostnameVerifier { hostname, session ->
                    val pinned = pinStore.fingerprintFor(hostname) != null || pinStore.fingerprintFor(cacheKey.normalizedHost) != null
                    pinned || javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier().verify(hostname, session)
                }
                .build()
        }
    }

    private class HostBoundTofuTrustManager(
        private val host: String,
        private val policy: ServerTrustPolicy,
        private val systemTm: X509TrustManager?
    ) : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val leaf = chain?.firstOrNull() ?: throw CertificateException("Empty server certificate chain")
            val fp = CertificatePinStore.sha256DerHex(leaf)
            val localSys = systemTm
            val systemTrusted = if (localSys != null) {
                runCatching {
                    localSys.checkServerTrusted(chain, authType)
                    true
                }.getOrDefault(false)
            } else {
                false
            }
            val result = policy.evaluate(host, fp, systemTrusted)
            when (result.outcome) {
                CertificateVerificationOutcome.TRUSTED_SYSTEM,
                CertificateVerificationOutcome.TRUSTED_PINNED -> Unit
                CertificateVerificationOutcome.CERTIFICATE_CHANGED -> throw ServerCertificateChangedException(
                    host = result.host,
                    previousFingerprint = result.previousFingerprint.orEmpty(),
                    observedFingerprint = result.observedFingerprint
                )
                CertificateVerificationOutcome.REQUIRES_APPROVAL -> throw UntrustedServerCertificateException(
                    host = result.host,
                    observedFingerprint = result.observedFingerprint,
                    insideApprovalWindow = true
                )
                CertificateVerificationOutcome.REJECTED_OUTSIDE_APPROVAL_WINDOW -> throw UntrustedServerCertificateException(
                    host = result.host,
                    observedFingerprint = result.observedFingerprint,
                    insideApprovalWindow = false
                )
            }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = systemTm?.acceptedIssuers ?: emptyArray()
    }

    companion object {
        val shared = ServerTrustPolicy()

        fun addressKey(uri: URI): String {
            val port = if (uri.port > 0) {
                uri.port
            } else if (uri.scheme?.equals("http", ignoreCase = true) == true) {
                80
            } else {
                443
            }
            val host = (uri.host ?: "").lowercase()
            return "$host:$port"
        }

        private fun loadDefaultTrustManager(): X509TrustManager? {
            return runCatching {
                val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                tmf.init(null as KeyStore?)
                tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
            }.getOrNull()
        }
    }
}
