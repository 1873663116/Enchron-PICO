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
import java.net.URI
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
import javax.net.ssl.SSLException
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
    val serverCodecModeSupport: Int,
    val state: String = "",
    val localIp: String = "",
    val externalIp: String = "",
    val externalPort: Int = 0,
    val statusCode: Int = 200,
    val statusMessage: String = ""
) {
    val isServerBusy: Boolean
        get() = state.endsWith("_SERVER_BUSY")
}

data class SunshineLaunchResult(
    val ok: Boolean,
    val rtspSessionUrl: String,
    val errorMessage: String = "",
    val statusCode: Int = 200
)

class AlreadyPairedException(message: String = "Host is already paired") : IOException(message)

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
    private val pairingCrypto: PairingCrypto,
    private val launchQueryParametersProvider: () -> String = { NativeMoonlightClient.launchUrlQueryParameters() }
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
        PAIR,
        APPLIST,
        LAUNCH,
        CANCEL,
        ASSET
    }

    private data class MtlsClientKey(
        val certPem: String,
        val keyPem: String,
        val pinnedServerCertPem: String = ""
    )

    private class HttpStatusException(val code: Int, message: String) : IOException(message)

    internal val plainClient: OkHttpClient = customHttpClient ?: OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    internal val probeClient: OkHttpClient = customHttpClient ?: plainClient.newBuilder()
        .connectTimeout(PROBE_TIMEOUT_SEC, TimeUnit.SECONDS)
        .readTimeout(PROBE_TIMEOUT_SEC, TimeUnit.SECONDS)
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
    private val mtlsLaunchClientCache = ConcurrentHashMap<MtlsClientKey, OkHttpClient>()
    private val mtlsCancelClientCache = ConcurrentHashMap<MtlsClientKey, OkHttpClient>()
    private val inFlightPairCall = AtomicReference<Call?>(null)
    private val inFlightAppListCall = AtomicReference<Call?>(null)
    private val inFlightLaunchCall = AtomicReference<Call?>(null)
    private val inFlightCancelCall = AtomicReference<Call?>(null)

    fun cancelInFlightLaunch() {
        inFlightLaunchCall.getAndSet(null)?.cancel()
    }

    fun cancelInFlightPair() {
        inFlightPairCall.getAndSet(null)?.cancel()
    }

    fun cancelInFlightAppList() {
        inFlightAppListCall.getAndSet(null)?.cancel()
    }

    fun fetchServerInfo(
        address: String,
        httpPort: Int = HostAddress.DEFAULT_PORT_BASE,
        httpsPort: Int? = null,
        identity: NativeClientIdentity? = null,
        serverCertPem: String = "",
        fastFail: Boolean = false
    ): SunshineServerInfo {
        val safeHost = formatHostForUrl(address)
        val canUseHttps = httpsPort != null && identity != null && identity.ok &&
            (customHttpClient != null || serverCertPem.isNotBlank())
        val baseClient = if (fastFail) probeClient else plainClient

        if (canUseHttps) {
            val effectiveHttpsPort = if (customHttpClient != null) {
                httpsPort!!
            } else {
                resolveHttpsPort(httpPort, httpsPort!!)
            }
            val scheme = if (customHttpClient != null) "http" else "https"
            val mtls = customHttpClient ?: buildMtlsClient(identity!!, serverCertPem)
            val httpsUrl = "$scheme://$safeHost:$effectiveHttpsPort/serverinfo?uniqueid=$clientUniqueId&uuid=${UUID.randomUUID()}"
            val httpsResult = runCatching {
                val xml = executeGet(mtls, httpsUrl, trackKind = InFlightKind.NONE)
                parseServerInfoXml(xml, httpPort)
            }
            val info = httpsResult.getOrNull()
            if (info != null && info.statusCode == 200) {
                return info
            }
            val err = httpsResult.exceptionOrNull()
            val shouldFallback = when {
                info != null && info.statusCode == 401 -> true
                err is HttpStatusException && err.code == 401 -> true
                err is SSLException || err is CertificateException -> true
                err?.cause is CertificateException || err?.cause is SSLException -> true
                else -> false
            }
            if (!shouldFallback) {
                if (err != null) throw err
                throw IOException("serverinfo status=${info?.statusCode} ${info?.statusMessage.orEmpty()}")
            }
        }

        val httpUrl = "http://$safeHost:$httpPort/serverinfo?uniqueid=$clientUniqueId&uuid=${UUID.randomUUID()}"
        val xml = executeGet(baseClient, httpUrl, trackKind = InFlightKind.NONE)
        val parsed = parseServerInfoXml(xml, httpPort)
        if (parsed.statusCode != 200) {
            throw IOException("serverinfo status=${parsed.statusCode} ${parsed.statusMessage}")
        }
        return parsed
    }

    fun fetchAppList(host: MoonlightHostRecord, identity: NativeClientIdentity): List<MoonlightAppEntry> {
        val client = customHttpClient ?: buildMtlsClient(identity, host.serverCertPem)
        val scheme = if (customHttpClient != null) "http" else "https"
        val port = if (customHttpClient != null) host.httpPort else host.effectiveHttpsPort
        val safeHost = formatHostForUrl(host.address)
        val url = "$scheme://$safeHost:$port/applist?uniqueid=$clientUniqueId&uuid=${UUID.randomUUID()}"
        val xml = executeGet(client, url, trackKind = InFlightKind.APPLIST)
        val statusCode = extractXmlAttr(xml, "status_code")?.toIntOrNull() ?: 200
        if (statusCode != 200) {
            val statusMsg = decodeXmlEntities(extractXmlAttr(xml, "status_message").orEmpty())
            throw IOException("applist status=$statusCode $statusMsg")
        }
        return parseAppListXml(xml)
    }

    fun fetchAppAsset(host: MoonlightHostRecord, identity: NativeClientIdentity, appId: Int): ByteArray? {
        val client = customHttpClient ?: buildMtlsClient(identity, host.serverCertPem)
        val scheme = if (customHttpClient != null) "http" else "https"
        val port = if (customHttpClient != null) host.httpPort else host.effectiveHttpsPort
        val safeHost = formatHostForUrl(host.address)
        val url = "$scheme://$safeHost:$port/appasset?uniqueid=$clientUniqueId&uuid=${UUID.randomUUID()}&appid=$appId&AssetType=2&AssetIdx=0"
        val bytes = runCatching {
            executeGetBytes(client, url, trackKind = InFlightKind.ASSET)
        }.getOrNull() ?: return null
        return if (isValidImageBytes(bytes)) bytes else null
    }

    fun launchOrResume(
        host: MoonlightHostRecord,
        identity: NativeClientIdentity,
        appId: Int,
        settings: MoonlightStreamSettings,
        riAesKey: ByteArray,
        riAesKeyId: Int,
        resume: Boolean,
        activeGamepadMask: Int = 1
    ): SunshineLaunchResult {
        val client = customHttpClient ?: buildMtlsLaunchClient(identity, host.serverCertPem)
        val scheme = if (customHttpClient != null) "http" else "https"
        val port = if (customHttpClient != null) host.httpPort else host.effectiveHttpsPort
        val safeHost = formatHostForUrl(host.address)
        val verb = if (resume) "resume" else "launch"
        val normalized = settings.normalize()
        val riKeyHex = bytesToHex(riAesKey)
        val sops = if (normalized.optimizeGameSettings) 1 else 0
        val surroundInfo = normalized.audioChannels.surroundAudioInfo
        val launchFps = resolveLaunchFps(normalized.fps, host.appVersion, host.gfeVersion)
        val mode = "${normalized.width}x${normalized.height}x$launchFps"
        val supportedFormats = resolveSupportedVideoFormats(normalized)
        val hdrQuery = if ((supportedFormats and VIDEO_FORMAT_MASK_10BIT) != 0) {
            HDR_LAUNCH_QUERY_PARAMS
        } else {
            ""
        }
        val extraParams = launchQueryParametersProvider().let { raw ->
            when {
                raw.isBlank() -> ""
                raw.startsWith("&") -> raw
                else -> "&$raw"
            }
        }
        val url = "$scheme://$safeHost:$port/$verb?uniqueid=$clientUniqueId&uuid=${UUID.randomUUID()}" +
            "&appid=$appId&mode=$mode&additionalStates=1&sops=$sops" +
            "&rikey=$riKeyHex&rikeyid=$riAesKeyId$hdrQuery" +
            "&localAudioPlayMode=${if (normalized.playAudioOnHost) 1 else 0}" +
            "&surroundAudioInfo=$surroundInfo&remoteControllersBitmap=$activeGamepadMask" +
            "&gcmap=$activeGamepadMask&gcpersist=1$extraParams"
        val xml = executeGet(client, url, trackKind = InFlightKind.LAUNCH)
        val rawSessionUrl = extractXmlTag(xml, "sessionUrl0").orEmpty()
        val statusCode = extractXmlAttr(xml, "status_code")?.toIntOrNull() ?: 200
        val statusMsg = decodeXmlEntities(extractXmlAttr(xml, "status_message").orEmpty())
        val marker = if (resume) extractXmlTag(xml, "resume") else extractXmlTag(xml, "gamesession")
        val accepted = marker == null || marker != "0"
        val ok = statusCode == 200 && accepted && rawSessionUrl.isNotBlank()
        val finalSessionUrl = if (ok) {
            rewriteRtspUrl(rawSessionUrl, host.portBase)
        } else {
            rawSessionUrl
        }
        val err = when {
            ok -> ""
            statusMsg.isNotBlank() -> statusMsg
            statusCode != 200 -> "$verb status=$statusCode"
            rawSessionUrl.isBlank() -> "$verb response carried no sessionUrl0"
            else -> "Host rejected $verb"
        }
        return SunshineLaunchResult(
            ok = ok,
            rtspSessionUrl = finalSessionUrl,
            errorMessage = err,
            statusCode = statusCode
        )
    }

    fun cancelActiveApp(host: MoonlightHostRecord, identity: NativeClientIdentity): Boolean {
        val client = customHttpClient ?: buildMtlsCancelClient(identity, host.serverCertPem)
        val scheme = if (customHttpClient != null) "http" else "https"
        val port = if (customHttpClient != null) host.httpPort else host.effectiveHttpsPort
        val safeHost = formatHostForUrl(host.address)
        val url = "$scheme://$safeHost:$port/cancel?uniqueid=$clientUniqueId&uuid=${UUID.randomUUID()}"
        return runCatching {
            val xml = executeGet(client, url, trackKind = InFlightKind.CANCEL)
            val statusCode = extractXmlAttr(xml, "status_code")?.toIntOrNull() ?: 200
            statusCode == 200 && (extractXmlTag(xml, "cancel") != "0")
        }.getOrDefault(false)
    }

    fun unpair(address: String, httpPort: Int) {
        val safeHost = formatHostForUrl(address)
        val url = "http://$safeHost:$httpPort/unpair?uniqueid=$clientUniqueId"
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
        val safeHost = formatHostForUrl(address)
        val preInfo = fetchServerInfo(
            address = address,
            httpPort = httpPort,
            httpsPort = null,
            identity = null,
            serverCertPem = ""
        )
        if (preInfo.pairStatus) {
            throw AlreadyPairedException()
        }
        val effectiveAppVersion = preInfo.appVersion.ifBlank { appVersion }
        val serverState = preInfo.state
        val effectiveHttpsPort = if (customHttpClient != null) {
            httpPort
        } else {
            resolveHttpsPort(httpPort, preInfo.httpsPort.takeIf { it > 0 } ?: httpsPort)
        }

        val useSha256 = (effectiveAppVersion.substringBefore('.').toIntOrNull() ?: 7) >= 7
        val hashAlgorithm = if (useSha256) "SHA-256" else "SHA-1"
        val hashLength = if (useSha256) 32 else 20
        val random = SecureRandom()
        val salt = ByteArray(16).also { random.nextBytes(it) }
        val saltedPin = salt + pin.toByteArray(Charsets.US_ASCII)
        val aesKey = MessageDigest.getInstance(hashAlgorithm).digest(saltedPin).copyOf(16)
        val certHex = bytesToHex(identity.certPem.toByteArray(Charsets.UTF_8))

        try {
            val step1Url = "http://$safeHost:$httpPort/pair?uniqueid=$clientUniqueId&devicename=$encodedDeviceName&updateState=1&phrase=getservercert&salt=${bytesToHex(salt)}&clientcert=$certHex"
            val step1Xml = executeGet(pairPhase1Client, step1Url, trackKind = InFlightKind.PAIR)
            if (!isPairXmlOk(step1Xml)) {
                if (serverState.endsWith("_SERVER_BUSY")) {
                    throw IOException("You cannot pair while a previous session is still running on the host PC.")
                }
                throw IOException(extractXmlAttr(step1Xml, "status_message")?.takeIf { it.isNotBlank() } ?: "Pairing phase 1 rejected")
            }
            val serverCertHex = extractXmlTag(step1Xml, "plaincert")
                ?.takeIf { it.isNotBlank() }
                ?: throw IOException("Another pairing attempt is already in progress.")
            val serverCertPem = String(hexToBytes(serverCertHex), Charsets.UTF_8)
            val serverCert = parseX509Certificate(serverCertPem)

            val clientChallenge = ByteArray(16).also { random.nextBytes(it) }
            val encChallenge = pairingCrypto.aes128EcbEncrypt(aesKey, clientChallenge)
                ?: throw IOException("AES encrypt failed")
            val step2Url = "http://$safeHost:$httpPort/pair?uniqueid=$clientUniqueId&devicename=$encodedDeviceName&updateState=1&clientchallenge=${bytesToHex(encChallenge)}"
            val step2Xml = executeGet(plainClient, step2Url, trackKind = InFlightKind.PAIR)
            if (!isPairXmlOk(step2Xml)) {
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
            val step3Url = "http://$safeHost:$httpPort/pair?uniqueid=$clientUniqueId&devicename=$encodedDeviceName&updateState=1&serverchallengeresp=${bytesToHex(encResp)}"
            val step3Xml = executeGet(plainClient, step3Url, trackKind = InFlightKind.PAIR)
            if (!isPairXmlOk(step3Xml)) {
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
            val step4Url = "http://$safeHost:$httpPort/pair?uniqueid=$clientUniqueId&devicename=$encodedDeviceName&updateState=1&clientpairingsecret=${bytesToHex(clientSecretResp)}"
            val step4Xml = executeGet(plainClient, step4Url, trackKind = InFlightKind.PAIR)
            if (!isPairXmlOk(step4Xml)) {
                throw IOException("Pairing phase 4 rejected")
            }

            val mtls = customHttpClient ?: buildMtlsClient(identity, serverCertPem)
            val step5Scheme = if (customHttpClient != null) "http" else "https"
            val step5Url = "$step5Scheme://$safeHost:$effectiveHttpsPort/pair?uniqueid=$clientUniqueId&devicename=$encodedDeviceName&updateState=1&phrase=pairchallenge"
            val step5Xml = executeGet(mtls, step5Url, trackKind = InFlightKind.PAIR)
            if (!isPairXmlOk(step5Xml)) {
                throw IOException("Pairing phase 5 HTTPS challenge rejected")
            }
            return serverCertPem
        } catch (t: Throwable) {
            unpair(address, httpPort)
            throw t
        }
    }

    private fun isPairXmlOk(xml: String): Boolean {
        val statusCode = extractXmlAttr(xml, "status_code")?.toIntOrNull() ?: 200
        return statusCode == 200 && extractXmlTag(xml, "paired") == "1"
    }

    private fun executeGet(client: OkHttpClient, url: String, trackKind: InFlightKind = InFlightKind.NONE): String {
        val bytes = executeGetBytes(client, url, trackKind)
        val raw = String(bytes, Charsets.UTF_8)
        return fixXmlEncodingDeclaration(raw)
    }

    private fun executeGetBytes(client: OkHttpClient, url: String, trackKind: InFlightKind = InFlightKind.NONE): ByteArray {
        val req = Request.Builder().url(url).get().build()
        val call = client.newCall(req)
        val tracker = when (trackKind) {
            InFlightKind.NONE, InFlightKind.ASSET -> null
            InFlightKind.PAIR -> inFlightPairCall
            InFlightKind.APPLIST -> inFlightAppListCall
            InFlightKind.LAUNCH -> inFlightLaunchCall
            InFlightKind.CANCEL -> inFlightCancelCall
        }
        tracker?.getAndSet(call)?.cancel()
        return try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw HttpStatusException(resp.code, "Sunshine HTTP ${resp.code} for $url")
                }
                resp.body?.bytes() ?: ByteArray(0)
            }
        } finally {
            tracker?.compareAndSet(call, null)
        }
    }

    internal fun buildMtlsLaunchClient(
        identity: NativeClientIdentity,
        pinnedServerCertPem: String = ""
    ): OkHttpClient {
        val key = MtlsClientKey(
            certPem = identity.certPem,
            keyPem = identity.keyPem,
            pinnedServerCertPem = pinnedServerCertPem
        )
        return mtlsLaunchClientCache.computeIfAbsent(key) {
            buildMtlsClient(identity, pinnedServerCertPem)
                .newBuilder()
                .readTimeout(LAUNCH_CANCEL_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
                .build()
        }
    }

    internal fun buildMtlsCancelClient(
        identity: NativeClientIdentity,
        pinnedServerCertPem: String = ""
    ): OkHttpClient {
        val key = MtlsClientKey(
            certPem = identity.certPem,
            keyPem = identity.keyPem,
            pinnedServerCertPem = pinnedServerCertPem
        )
        return mtlsCancelClientCache.computeIfAbsent(key) {
            buildMtlsClient(identity, pinnedServerCertPem)
                .newBuilder()
                .connectTimeout(CANCEL_CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
                .readTimeout(CANCEL_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
                .build()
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
                    if (pinnedServerDer == null) {
                        throw CertificateException("HTTPS request without a pinned server certificate")
                    }
                    if (chain == null || chain.size != 1 || !chain[0].encoded.contentEquals(pinnedServerDer)) {
                        throw CertificateException("Server certificate mismatch")
                    }
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val socketFactory = NoResumptionSslSocketFactory(kmf.keyManagers, trustManager)
            plainClient.newBuilder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(MTLS_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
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
        const val PROBE_TIMEOUT_SEC: Long = 5L
        const val MTLS_READ_TIMEOUT_SEC: Long = 20L
        const val LAUNCH_CANCEL_READ_TIMEOUT_SEC: Long = 60L
        const val CANCEL_CONNECT_TIMEOUT_SEC: Long = 3L
        const val CANCEL_READ_TIMEOUT_SEC: Long = 8L
        const val PAIR_PHASE1_READ_TIMEOUT_SEC: Long = 180L
        private const val UNPAIR_CONNECT_TIMEOUT_SEC: Long = 3L
        private const val UNPAIR_READ_TIMEOUT_SEC: Long = 5L
        private const val VIDEO_FORMAT_MASK_10BIT: Int =
            NativeMoonlightClient.VIDEO_FORMAT_H265_MAIN10 or NativeMoonlightClient.VIDEO_FORMAT_AV1_MAIN10
        private const val HDR_LAUNCH_QUERY_PARAMS: String =
            "&hdrMode=1&clientHdrCapVersion=0&clientHdrCapSupportedFlagsInUint32=0" +
                "&clientHdrCapMetaDataId=NV_STATIC_METADATA_TYPE_1&clientHdrCapDisplayData=0x0x0x0x0x0x0x0x0x0x0"

        private val XML_ENTITY_REGEX = Regex("&(#x[0-9a-fA-F]+|#[0-9]+|amp|lt|gt|quot|apos);")

        fun formatHostForUrl(address: String): String {
            val trimmed = address.trim()
            val unwrapped = if (trimmed.startsWith("[") && trimmed.endsWith("]") && trimmed.length >= 2) {
                trimmed.substring(1, trimmed.length - 1)
            } else {
                trimmed
            }
            val withoutScope = unwrapped.substringBefore('%')
            return if (withoutScope.contains(':')) "[$withoutScope]" else withoutScope
        }

        fun resolveHttpsPort(portBase: Int, reportedHttpsPort: Int): Int {
            return if (portBase != HostAddress.DEFAULT_PORT_BASE) {
                (portBase - 5).coerceIn(1, 65535)
            } else {
                reportedHttpsPort.takeIf { it in 1..65535 } ?: 47984
            }
        }

        fun rewriteRtspUrl(url: String, portBase: Int): String {
            if (portBase == HostAddress.DEFAULT_PORT_BASE || url.isBlank()) return url
            val targetPort = (portBase + 21).coerceIn(1, 65535)
            return runCatching {
                val uri = URI(url)
                val host = uri.host ?: return url
                val safeHost = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
                val userInfo = uri.rawUserInfo?.let { "$it@" }.orEmpty()
                val path = uri.rawPath.orEmpty()
                val query = uri.rawQuery?.let { "?$it" }.orEmpty()
                val fragment = uri.rawFragment?.let { "#$it" }.orEmpty()
                "${uri.scheme}://$userInfo$safeHost:$targetPort$path$query$fragment"
            }.getOrDefault(url)
        }

        fun resolveLaunchFps(fps: Int, appVersion: String, gfeVersion: String): Int {
            val isSunshine = appVersion.contains(".-")
            if (isSunshine) return fps
            val appMajor = appVersion.substringBefore('.').toIntOrNull() ?: 7
            val gfeMajor = gfeVersion.substringBefore('.').toIntOrNull() ?: 3
            return if (fps > 60 && (appMajor < 7 || gfeMajor < 7)) 0 else fps
        }

        fun resolveSupportedVideoFormats(settings: MoonlightStreamSettings): Int {
            return when (settings.codecPreference) {
                MoonlightCodecPreference.H264 -> NativeMoonlightClient.VIDEO_FORMAT_H264
                MoonlightCodecPreference.HEVC -> if (settings.enableHdr) {
                    NativeMoonlightClient.VIDEO_FORMAT_H265_MAIN10 or NativeMoonlightClient.VIDEO_FORMAT_H265
                } else {
                    NativeMoonlightClient.VIDEO_FORMAT_H265
                }
                MoonlightCodecPreference.AV1 -> if (settings.enableHdr) {
                    NativeMoonlightClient.VIDEO_FORMAT_AV1_MAIN10 or NativeMoonlightClient.VIDEO_FORMAT_AV1_MAIN8
                } else {
                    NativeMoonlightClient.VIDEO_FORMAT_AV1_MAIN8
                }
                MoonlightCodecPreference.AUTO -> if (settings.enableHdr) {
                    NativeMoonlightClient.VIDEO_FORMAT_H265_MAIN10 or
                        NativeMoonlightClient.VIDEO_FORMAT_AV1_MAIN10 or
                        NativeMoonlightClient.VIDEO_FORMAT_H265 or
                        NativeMoonlightClient.VIDEO_FORMAT_H264
                } else {
                    NativeMoonlightClient.VIDEO_FORMAT_H265 or NativeMoonlightClient.VIDEO_FORMAT_H264
                }
            }
        }

        fun isValidImageBytes(bytes: ByteArray): Boolean {
            if (bytes.size < 12) return false
            val isPng = bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
                bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
            if (isPng) return true
            val isJpeg = bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
            if (isJpeg) return true
            val isWebp = bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
                bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
                bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
            return isWebp
        }

        fun decodeXmlEntities(raw: String): String {
            if (!raw.contains('&')) return raw
            return XML_ENTITY_REGEX.replace(raw) { match ->
                val token = match.groupValues[1]
                when {
                    token == "amp" -> "&"
                    token == "lt" -> "<"
                    token == "gt" -> ">"
                    token == "quot" -> "\""
                    token == "apos" -> "'"
                    token.startsWith("#x") || token.startsWith("#X") -> {
                        val cp = token.substring(2).toIntOrNull(16)
                        if (cp != null && Character.isValidCodePoint(cp)) String(Character.toChars(cp)) else match.value
                    }
                    token.startsWith("#") -> {
                        val cp = token.substring(1).toIntOrNull(10)
                        if (cp != null && Character.isValidCodePoint(cp)) String(Character.toChars(cp)) else match.value
                    }
                    else -> match.value
                }
            }
        }

        private fun fixXmlEncodingDeclaration(xml: String): String {
            return if (xml.contains("UTF-16", ignoreCase = true)) {
                xml.replace("UTF-16", "UTF-8", ignoreCase = true)
            } else {
                xml
            }
        }

        fun parseServerInfoXml(xml: String, portBase: Int = HostAddress.DEFAULT_PORT_BASE): SunshineServerInfo {
            val fixed = fixXmlEncodingDeclaration(xml)
            val statusCode = extractXmlAttr(fixed, "status_code")?.toIntOrNull() ?: 200
            val statusMessage = decodeXmlEntities(extractXmlAttr(fixed, "status_message").orEmpty())
            val state = decodeXmlEntities(extractXmlTag(fixed, "state").orEmpty())
            val rawCurrentGame = extractXmlTag(fixed, "currentgame")?.toIntOrNull() ?: 0
            val resolvedCurrentGame = if (state.endsWith("_SERVER_BUSY")) rawCurrentGame else 0
            val reportedHttpsPort = extractXmlTag(fixed, "HttpsPort")?.toIntOrNull() ?: 47984
            val resolvedHttpsPort = resolveHttpsPort(portBase, reportedHttpsPort)
            val rawLocalIp = decodeXmlEntities(extractXmlTag(fixed, "LocalIP").orEmpty())
            val localIp = if (rawLocalIp.startsWith("127.")) "" else rawLocalIp
            val externalIp = decodeXmlEntities(extractXmlTag(fixed, "ExternalIP").orEmpty())
            val externalPort = extractXmlTag(fixed, "ExternalPort")?.toIntOrNull() ?: 0
            return SunshineServerInfo(
                hostname = decodeXmlEntities(extractXmlTag(fixed, "hostname") ?: "Sunshine Host"),
                uniqueId = decodeXmlEntities(extractXmlTag(fixed, "uniqueid").orEmpty()),
                appVersion = decodeXmlEntities(extractXmlTag(fixed, "appversion") ?: "7.1.431.-1"),
                gfeVersion = decodeXmlEntities(extractXmlTag(fixed, "GfeVersion") ?: "3.23.0.74"),
                macAddress = decodeXmlEntities(extractXmlTag(fixed, "mac").orEmpty()),
                httpsPort = resolvedHttpsPort,
                pairStatus = extractXmlTag(fixed, "PairStatus") == "1",
                currentGameId = resolvedCurrentGame,
                serverCodecModeSupport = extractXmlTag(fixed, "ServerCodecModeSupport")?.toIntOrNull() ?: 0x101,
                state = state,
                localIp = localIp,
                externalIp = externalIp,
                externalPort = externalPort,
                statusCode = statusCode,
                statusMessage = statusMessage
            )
        }

        fun parseAppListXml(xml: String): List<MoonlightAppEntry> {
            val fixed = fixXmlEncodingDeclaration(xml)
            val appRegex = Regex("""<App>(.*?)</App>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            return appRegex.findAll(fixed).mapNotNull { match ->
                val block = match.groupValues[1]
                val id = extractXmlTag(block, "ID")?.toIntOrNull() ?: return@mapNotNull null
                val title = decodeXmlEntities(extractXmlTag(block, "AppTitle") ?: "App $id")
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
