package com.xiongzhipeng.enchron.gamestreaming

import com.xiongzhipeng.enchron.nativemedia.NativeClientIdentity
import com.xiongzhipeng.enchron.nativemedia.NativeMoonlightClient
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

data class SunshineServerInfo(
    val hostname: String,
    val uniqueId: String,
    val appVersion: String,
    val gfeVersion: String,
    val macAddress: String,
    val httpsPort: Int,
    val pairStatus: Boolean,
    val currentGameId: Int,
    val serverCodecModeSupport: Int
)

data class SunshineLaunchResult(
    val ok: Boolean,
    val rtspSessionUrl: String,
    val errorMessage: String = ""
)

object WakeOnLanPacket {
    val WOL_PORTS: List<Int> = listOf(9, 47_009, 47_998, 47_999, 48_000, 48_002, 48_010)

    fun magicPacketOrNull(macAddress: String): ByteArray? {
        val hex = macAddress.replace(":", "").replace("-", "").trim()
        if (hex.length != 12) return null
        val macBytes = ByteArray(6)
        for (i in 0 until 6) {
            val parsed = hex.substring(i * 2, i * 2 + 2).toIntOrNull(16) ?: return null
            macBytes[i] = parsed.toByte()
        }
        val packet = ByteArray(6 + 16 * 6)
        for (i in 0 until 6) packet[i] = 0xFF.toByte()
        for (rep in 0 until 16) {
            System.arraycopy(macBytes, 0, packet, 6 + rep * 6, 6)
        }
        return packet
    }

    fun buildMagicPacket(macAddress: String): ByteArray {
        return magicPacketOrNull(macAddress) ?: throw IllegalArgumentException("Invalid MAC address: $macAddress")
    }

    fun send(macAddress: String, broadcastHost: String = "255.255.255.255", port: Int = 9): Boolean {
        return runCatching {
            val payload = buildMagicPacket(macAddress)
            DatagramSocket().use { sock ->
                sock.broadcast = true
                val pkt = DatagramPacket(payload, payload.size, InetAddress.getByName(broadcastHost), port)
                sock.send(pkt)
            }
            true
        }.getOrDefault(false)
    }

    fun sendToHosts(hosts: List<String>, macAddress: String): Int {
        val payload = magicPacketOrNull(macAddress) ?: return 0
        var delivered = 0
        for (host in hosts) {
            for (port in WOL_PORTS) {
                val ok = runCatching {
                    DatagramSocket().use { sock ->
                        sock.broadcast = true
                        val pkt = DatagramPacket(payload, payload.size, InetAddress.getByName(host), port)
                        sock.send(pkt)
                    }
                    true
                }.getOrDefault(false)
                if (ok) delivered++
            }
        }
        return delivered
    }
}

internal interface PairingCrypto {
    fun aes128EcbEncrypt(key: ByteArray, input: ByteArray): ByteArray?
    fun aes128EcbDecrypt(key: ByteArray, input: ByteArray): ByteArray?
    fun signSha256Rsa(keyPem: String, data: ByteArray): ByteArray?
    fun verifySha256Rsa(certPem: String, data: ByteArray, signature: ByteArray): Boolean
}

internal object NativePairingCrypto : PairingCrypto {
    override fun aes128EcbEncrypt(key: ByteArray, input: ByteArray): ByteArray? =
        NativeMoonlightClient.aes128EcbEncrypt(key, input)

    override fun aes128EcbDecrypt(key: ByteArray, input: ByteArray): ByteArray? =
        NativeMoonlightClient.aes128EcbDecrypt(key, input)

    override fun signSha256Rsa(keyPem: String, data: ByteArray): ByteArray? =
        NativeMoonlightClient.signSha256Rsa(keyPem, data)

    override fun verifySha256Rsa(certPem: String, data: ByteArray, signature: ByteArray): Boolean =
        NativeMoonlightClient.verifySha256Rsa(certPem, data, signature)
}

class SunshineHttpClient internal constructor(
    private val clientUniqueId: String,
    private val customHttpClient: OkHttpClient?,
    private val deviceName: String,
    private val pairingCrypto: PairingCrypto
) {
    constructor(
        clientUniqueId: String = "0123456789ABCDEF",
        customHttpClient: OkHttpClient? = null,
        deviceName: String = DEFAULT_DEVICE_NAME
    ) : this(
        clientUniqueId = clientUniqueId,
        customHttpClient = customHttpClient,
        deviceName = deviceName,
        pairingCrypto = NativePairingCrypto
    )

    private enum class InFlightKind {
        NONE,
        LAUNCH,
        PAIR
    }

    private data class MtlsClientKey(
        val certPem: String,
        val keyPem: String,
        val pinnedServerCertPem: String = ""
    )

    internal val plainClient: OkHttpClient = customHttpClient ?: OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    internal val pairPhase1Client: OkHttpClient = customHttpClient ?: plainClient.newBuilder()
        .readTimeout(PAIR_PHASE1_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
        .build()

    private val unpairClient: OkHttpClient = customHttpClient ?: plainClient.newBuilder()
        .connectTimeout(UNPAIR_CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
        .readTimeout(UNPAIR_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
        .build()

    private val encodedDeviceName: String =
        URLEncoder.encode(deviceName.ifBlank { DEFAULT_DEVICE_NAME }, Charsets.UTF_8.name()).replace("+", "%20")

    private val mtlsClientCache = ConcurrentHashMap<MtlsClientKey, OkHttpClient>()
    private val inFlightLaunchCall = AtomicReference<Call?>(null)
    private val inFlightPairCall = AtomicReference<Call?>(null)

    fun cancelInFlightLaunch() {
        inFlightLaunchCall.getAndSet(null)?.cancel()
    }

    fun cancelInFlightPair() {
        inFlightPairCall.getAndSet(null)?.cancel()
    }

    fun fetchServerInfo(
        address: String,
        httpPort: Int = 47989,
        httpsPort: Int? = null,
        identity: NativeClientIdentity? = null,
        serverCertPem: String = ""
    ): SunshineServerInfo {
        val (scheme, port, client) = if (httpsPort != null && identity != null && identity.ok) {
            Triple("https", httpsPort, buildMtlsClient(identity, serverCertPem))
        } else {
            Triple("http", httpPort, plainClient)
        }
        val url = "$scheme://$address:$port/serverinfo?uniqueid=$clientUniqueId&uuid=${UUID.randomUUID()}"
        val xml = executeGet(client, url, trackKind = InFlightKind.LAUNCH)
        return parseServerInfoXml(xml)
    }

    fun fetchAppList(host: MoonlightHostRecord, identity: NativeClientIdentity): List<MoonlightAppEntry> {
        val client = customHttpClient ?: buildMtlsClient(identity, host.serverCertPem)
        val scheme = if (customHttpClient != null) "http" else "https"
        val port = if (customHttpClient != null) host.httpPort else host.httpsPort
        val url = "$scheme://${host.address}:$port/applist?uniqueid=$clientUniqueId&uuid=${UUID.randomUUID()}"
        val xml = executeGet(client, url, trackKind = InFlightKind.LAUNCH)
        return parseAppListXml(xml)
    }

    fun launchOrResume(
        host: MoonlightHostRecord,
        identity: NativeClientIdentity,
        appId: Int,
        settings: MoonlightStreamSettings,
        riAesKey: ByteArray,
        riAesKeyId: Int,
        resume: Boolean
    ): SunshineLaunchResult {
        val client = customHttpClient ?: buildMtlsClient(identity, host.serverCertPem)
        val scheme = if (customHttpClient != null) "http" else "https"
        val port = if (customHttpClient != null) host.httpPort else host.httpsPort
        val verb = if (resume) "resume" else "launch"
        val riKeyHex = bytesToHex(riAesKey)
        val sops = if (settings.width >= 1280) 1 else 0
        val surroundInfo = if (settings.enableSurroundAudio) 0x003F0006 else 0x00030002
        val mode = "${settings.width}x${settings.height}x${settings.fps}"
        val url = "$scheme://${host.address}:$port/$verb?uniqueid=$clientUniqueId&uuid=${UUID.randomUUID()}" +
            "&appid=$appId&mode=$mode&additionalStates=1&sops=$sops" +
            "&rikey=$riKeyHex&rikeyid=$riAesKeyId&localAudioPlayMode=${if (settings.playAudioOnHost) 1 else 0}" +
            "&surroundAudioInfo=$surroundInfo&remoteControllersBitmap=1&gcmap=1&gcpersist=1"
        val xml = executeGet(client, url, trackKind = InFlightKind.LAUNCH)
        val sessionUrl = extractXmlTag(xml, "sessionUrl0").orEmpty()
        val statusCode = extractXmlAttr(xml, "status_code")?.toIntOrNull() ?: 200
        val statusMsg = extractXmlAttr(xml, "status_message").orEmpty()
        val ok = statusCode == 200 && (sessionUrl.isNotBlank() || extractXmlTag(xml, "gamesession") == "1" || extractXmlTag(xml, "resume") == "1")
        return SunshineLaunchResult(ok = ok, rtspSessionUrl = sessionUrl, errorMessage = statusMsg)
    }

    fun cancelActiveApp(host: MoonlightHostRecord, identity: NativeClientIdentity): Boolean {
        val client = customHttpClient ?: buildMtlsClient(identity, host.serverCertPem)
        val scheme = if (customHttpClient != null) "http" else "https"
        val port = if (customHttpClient != null) host.httpPort else host.httpsPort
        val url = "$scheme://${host.address}:$port/cancel?uniqueid=$clientUniqueId&uuid=${UUID.randomUUID()}"
        return runCatching {
            val xml = executeGet(client, url, trackKind = InFlightKind.LAUNCH)
            extractXmlTag(xml, "cancel") == "1" || extractXmlAttr(xml, "status_code") == "200"
        }.getOrDefault(false)
    }

    fun unpair(address: String, httpPort: Int) {
        val url = "http://$address:$httpPort/unpair?uniqueid=$clientUniqueId"
        runCatching {
            executeGet(unpairClient, url, trackKind = InFlightKind.NONE)
        }
    }

    fun pairWithPin(
        address: String,
        httpPort: Int,
        httpsPort: Int,
        pin: String,
        identity: NativeClientIdentity,
        appVersion: String = "7.1.431.-1"
    ): String {
        val useSha256 = (appVersion.substringBefore('.').toIntOrNull() ?: 7) >= 7
        val hashAlgorithm = if (useSha256) "SHA-256" else "SHA-1"
        val hashLength = if (useSha256) 32 else 20
        val random = SecureRandom()
        val salt = ByteArray(16).also { random.nextBytes(it) }
        val saltedPin = salt + pin.toByteArray(Charsets.US_ASCII)
        val aesKey = MessageDigest.getInstance(hashAlgorithm).digest(saltedPin).copyOf(16)
        val certHex = bytesToHex(identity.certPem.toByteArray(Charsets.UTF_8))

        try {
            val step1Url = "http://$address:$httpPort/pair?uniqueid=$clientUniqueId&devicename=$encodedDeviceName&updateState=1&phrase=getservercert&salt=${bytesToHex(salt)}&clientcert=$certHex"
            val step1Xml = executeGet(pairPhase1Client, step1Url, trackKind = InFlightKind.PAIR)
            if (extractXmlTag(step1Xml, "paired") != "1") {
                throw IOException("Pairing phase 1 rejected")
            }
            val serverCertHex = extractXmlTag(step1Xml, "plaincert")
                ?.takeIf { it.isNotBlank() }
                ?: throw IOException("Another pairing attempt is already in progress.")
            val serverCertPem = String(hexToBytes(serverCertHex), Charsets.UTF_8)
            val serverCert = parseX509Certificate(serverCertPem)

            val clientChallenge = ByteArray(16).also { random.nextBytes(it) }
            val encChallenge = pairingCrypto.aes128EcbEncrypt(aesKey, clientChallenge)
                ?: throw IOException("AES encrypt failed")
            val step2Url = "http://$address:$httpPort/pair?uniqueid=$clientUniqueId&devicename=$encodedDeviceName&updateState=1&clientchallenge=${bytesToHex(encChallenge)}"
            val step2Xml = executeGet(plainClient, step2Url, trackKind = InFlightKind.PAIR)
            if (extractXmlTag(step2Xml, "paired") != "1") {
                throw IOException("Pairing phase 2 rejected")
            }
            val encServerResp = hexToBytes(extractXmlTag(step2Xml, "challengeresponse") ?: throw IOException("Missing challengeresponse"))
            val decServerResp = pairingCrypto.aes128EcbDecrypt(aesKey, encServerResp)
                ?: throw IOException("AES decrypt failed")
            if (decServerResp.size < hashLength + 16) {
                throw IOException("Server challenge response too short")
            }
            val serverResponse = decServerResp.copyOfRange(0, hashLength)
            val serverChallenge = decServerResp.copyOfRange(hashLength, hashLength + 16)

            val clientSecret = ByteArray(16).also { random.nextBytes(it) }
            val clientSigBytes = hexToBytes(identity.signatureHex)
            val challengeHashInput = serverChallenge + clientSigBytes + clientSecret
            val challengeHash = MessageDigest.getInstance(hashAlgorithm).digest(challengeHashInput)
            val paddedChallengeHash = ByteArray(32).also {
                System.arraycopy(challengeHash, 0, it, 0, challengeHash.size)
            }
            val encResp = pairingCrypto.aes128EcbEncrypt(aesKey, paddedChallengeHash)
                ?: throw IOException("AES encrypt failed in phase 3")
            val step3Url = "http://$address:$httpPort/pair?uniqueid=$clientUniqueId&devicename=$encodedDeviceName&updateState=1&serverchallengeresp=${bytesToHex(encResp)}"
            val step3Xml = executeGet(plainClient, step3Url, trackKind = InFlightKind.PAIR)
            if (extractXmlTag(step3Xml, "paired") != "1") {
                throw IOException("Pairing phase 3 rejected")
            }
            val serverSecretResp = hexToBytes(
                extractXmlTag(step3Xml, "pairingsecret")
                    ?: throw IOException("Missing pairingsecret in phase 3")
            )
            if (serverSecretResp.size <= 16) {
                throw IOException("Server pairing secret too short")
            }
            val serverSecret = serverSecretResp.copyOfRange(0, 16)
            val serverSignature = serverSecretResp.copyOfRange(16, serverSecretResp.size)
            if (!pairingCrypto.verifySha256Rsa(serverCertPem, serverSecret, serverSignature)) {
                throw IOException("Server certificate invalid")
            }
            val expectedServerHash = MessageDigest.getInstance(hashAlgorithm)
                .digest(clientChallenge + serverCert.signature + serverSecret)
            if (!expectedServerHash.contentEquals(serverResponse)) {
                throw IOException("Incorrect PIN")
            }

            val signedSecret = pairingCrypto.signSha256Rsa(identity.keyPem, clientSecret)
                ?: throw IOException("RSA sign failed in phase 4")
            val clientSecretResp = clientSecret + signedSecret
            val step4Url = "http://$address:$httpPort/pair?uniqueid=$clientUniqueId&devicename=$encodedDeviceName&updateState=1&clientpairingsecret=${bytesToHex(clientSecretResp)}"
            val step4Xml = executeGet(plainClient, step4Url, trackKind = InFlightKind.PAIR)
            if (extractXmlTag(step4Xml, "paired") != "1") {
                throw IOException("Pairing phase 4 rejected")
            }

            val mtls = customHttpClient ?: buildMtlsClient(identity, serverCertPem)
            val step5Scheme = if (customHttpClient != null) "http" else "https"
            val step5Port = if (customHttpClient != null) httpPort else httpsPort
            val step5Url = "$step5Scheme://$address:$step5Port/pair?uniqueid=$clientUniqueId&devicename=$encodedDeviceName&updateState=1&phrase=pairchallenge"
            val step5Xml = executeGet(mtls, step5Url, trackKind = InFlightKind.PAIR)
            if (extractXmlTag(step5Xml, "paired") != "1") {
                throw IOException("Pairing phase 5 HTTPS challenge rejected")
            }
            return serverCertPem
        } catch (t: Throwable) {
            unpair(address, httpPort)
            throw t
        }
    }

    private fun executeGet(client: OkHttpClient, url: String, trackKind: InFlightKind = InFlightKind.NONE): String {
        val req = Request.Builder().url(url).get().build()
        val call = client.newCall(req)
        val tracker = when (trackKind) {
            InFlightKind.NONE -> null
            InFlightKind.LAUNCH -> inFlightLaunchCall
            InFlightKind.PAIR -> inFlightPairCall
        }
        tracker?.getAndSet(call)?.cancel()
        return try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("Sunshine HTTP ${resp.code} for $url")
                resp.body?.string().orEmpty()
            }
        } finally {
            tracker?.compareAndSet(call, null)
        }
    }

    internal fun buildMtlsClient(
        identity: NativeClientIdentity,
        pinnedServerCertPem: String = ""
    ): OkHttpClient {
        val key = MtlsClientKey(
            certPem = identity.certPem,
            keyPem = identity.keyPem,
            pinnedServerCertPem = pinnedServerCertPem
        )
        return mtlsClientCache.computeIfAbsent(key) { cacheKey ->
            val cert = parseX509Certificate(cacheKey.certPem)
            val keyBase64 = cacheKey.keyPem
                .replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replace("-----BEGIN RSA PRIVATE KEY-----", "")
                .replace("-----END RSA PRIVATE KEY-----", "")
                .replace(Regex("\\s+"), "")
            val keyBytes = Base64.getDecoder().decode(keyBase64)
            val privateKey = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyBytes))

            val ks = KeyStore.getInstance(KeyStore.getDefaultType())
            ks.load(null, null)
            ks.setKeyEntry("client", privateKey, charArrayOf(), arrayOf(cert))
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(ks, charArrayOf())

            val pinnedServerDer = cacheKey.pinnedServerCertPem
                .takeIf { it.isNotBlank() }
                ?.let { parseX509Certificate(it).encoded }

            val trustManager = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    if (pinnedServerDer == null) return
                    if (chain == null || chain.size != 1 || !chain[0].encoded.contentEquals(pinnedServerDer)) {
                        throw CertificateException("Server certificate mismatch")
                    }
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val socketFactory = NoResumptionSslSocketFactory(kmf.keyManagers, trustManager)
            plainClient.newBuilder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .sslSocketFactory(socketFactory, trustManager)
                .hostnameVerifier { _, _ -> true }
                .build()
        }
    }

    private class NoResumptionSslSocketFactory(
        private val keyManagers: Array<KeyManager>,
        private val trustManager: X509TrustManager
    ) : SSLSocketFactory() {
        private val prototype: SSLSocketFactory = createFreshFactory()

        private fun createFreshFactory(): SSLSocketFactory {
            val ssl = SSLContext.getInstance("TLS")
            ssl.init(keyManagers, arrayOf(trustManager), SecureRandom())
            return ssl.socketFactory
        }

        override fun getDefaultCipherSuites(): Array<String> = prototype.defaultCipherSuites

        override fun getSupportedCipherSuites(): Array<String> = prototype.supportedCipherSuites

        override fun createSocket(): Socket = createFreshFactory().createSocket()

        override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket =
            createFreshFactory().createSocket(s, host, port, autoClose)

        override fun createSocket(host: String?, port: Int): Socket =
            createFreshFactory().createSocket(host, port)

        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            createFreshFactory().createSocket(host, port, localHost, localPort)

        override fun createSocket(host: InetAddress?, port: Int): Socket =
            createFreshFactory().createSocket(host, port)

        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            createFreshFactory().createSocket(address, port, localAddress, localPort)
    }

    private fun parseX509Certificate(certPem: String): X509Certificate {
        val certFactory = CertificateFactory.getInstance("X.509")
        return certFactory.generateCertificate(
            ByteArrayInputStream(certPem.toByteArray(Charsets.UTF_8))
        ) as X509Certificate
    }

    companion object {
        const val DEFAULT_DEVICE_NAME: String = "Enchron PICO"
        const val PAIR_PHASE1_READ_TIMEOUT_SEC: Long = 180L
        private const val UNPAIR_CONNECT_TIMEOUT_SEC: Long = 3L
        private const val UNPAIR_READ_TIMEOUT_SEC: Long = 5L
        fun parseServerInfoXml(xml: String): SunshineServerInfo {
            return SunshineServerInfo(
                hostname = extractXmlTag(xml, "hostname") ?: "Sunshine Host",
                uniqueId = extractXmlTag(xml, "uniqueid").orEmpty(),
                appVersion = extractXmlTag(xml, "appversion") ?: "7.1.431.-1",
                gfeVersion = extractXmlTag(xml, "GfeVersion") ?: "3.23.0.74",
                macAddress = extractXmlTag(xml, "mac").orEmpty(),
                httpsPort = extractXmlTag(xml, "HttpsPort")?.toIntOrNull() ?: 47984,
                pairStatus = extractXmlTag(xml, "PairStatus") == "1",
                currentGameId = extractXmlTag(xml, "currentgame")?.toIntOrNull() ?: 0,
                serverCodecModeSupport = extractXmlTag(xml, "ServerCodecModeSupport")?.toIntOrNull() ?: 0x101
            )
        }

        fun parseAppListXml(xml: String): List<MoonlightAppEntry> {
            val appRegex = Regex("""<App>(.*?)</App>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            return appRegex.findAll(xml).mapNotNull { match ->
                val block = match.groupValues[1]
                val id = extractXmlTag(block, "ID")?.toIntOrNull() ?: return@mapNotNull null
                val title = extractXmlTag(block, "AppTitle") ?: "App $id"
                val hdr = extractXmlTag(block, "IsHdrSupported") == "1"
                MoonlightAppEntry(id = id, title = title, isHdrSupported = hdr)
            }.toList()
        }

        fun extractXmlTag(xml: String, tag: String): String? {
            val regex = Regex("""<$tag\b[^>]*>(.*?)</$tag>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            return regex.find(xml)?.groupValues?.get(1)?.trim()
        }

        fun extractXmlAttr(xml: String, attr: String): String? {
            val regex = Regex("""$attr="([^"]*)"""")
            return regex.find(xml)?.groupValues?.get(1)
        }

        fun bytesToHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

        fun hexToBytes(hex: String): ByteArray {
            val clean = hex.trim()
            return ByteArray(clean.length / 2) { i ->
                clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }
    }
}
