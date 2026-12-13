package com.xiongzhipeng.enchron.gamestreaming

import android.view.KeyEvent
import com.xiongzhipeng.enchron.nativemedia.NativeClientIdentity
import com.xiongzhipeng.enchron.nativemedia.NativeHdrMetadata
import com.xiongzhipeng.enchron.nativemedia.NativeMoonlightCallbacks
import com.xiongzhipeng.enchron.nativemedia.NativeMoonlightClient
import com.xiongzhipeng.enchron.nativemedia.NativeRttInfo
import com.xiongzhipeng.enchron.playback.PlaybackRuntime
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.Files
import java.security.KeyFactory
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.X509TrustManager

class GameStreamingTest {
    @Test
    fun parsesSunshineServerInfoAppListAndLaunchResumeCancel() {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p.startsWith("/serverinfo") -> MockResponse().setBody(
                        """<root status_code="200"><hostname>WIN-SUNSHINE</hostname><uniqueid>HOST-01</uniqueid><appversion>7.1.431.-1</appversion><GfeVersion>3.23.0.74</GfeVersion><mac>AA:BB:CC:DD:EE:FF</mac><HttpsPort>47984</HttpsPort><PairStatus>1</PairStatus><currentgame>0</currentgame><ServerCodecModeSupport>769</ServerCodecModeSupport></root>"""
                    )
                    p.startsWith("/applist") -> MockResponse().setBody(
                        """<root status_code="200"><App><ID>881448767</ID><AppTitle>Desktop</AppTitle><IsHdrSupported>1</IsHdrSupported></App><App><ID>100</ID><AppTitle>Steam Big Picture</AppTitle><IsHdrSupported>0</IsHdrSupported></App></root>"""
                    )
                    p.startsWith("/launch") -> MockResponse().setBody(
                        """<root status_code="200"><gamesession>1</gamesession><sessionUrl0>rtsp://host:48010</sessionUrl0></root>"""
                    )
                    p.startsWith("/cancel") -> MockResponse().setBody(
                        """<root status_code="200"><cancel>1</cancel></root>"""
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val client = SunshineHttpClient(customHttpClient = OkHttpClient())
            val info = client.fetchServerInfo(server.hostName, server.port)
            assertEquals("WIN-SUNSHINE", info.hostname)
            assertTrue(info.pairStatus)
            assertEquals(769, info.serverCodecModeSupport)

            val host = MoonlightHostRecord(
                id = info.uniqueId,
                displayName = info.hostname,
                address = server.hostName,
                httpPort = server.port,
                httpsPort = server.port,
                paired = true
            )
            val dummyIdentity = NativeClientIdentity(ok = true)
            val apps = client.fetchAppList(host, dummyIdentity)
            assertEquals(2, apps.size)
            assertEquals("Desktop", apps.first().title)
            assertTrue(apps.first().isHdrSupported)

            val launch = client.launchOrResume(
                host = host,
                identity = dummyIdentity,
                appId = 881448767,
                settings = MoonlightStreamSettings(),
                riAesKey = ByteArray(16) { 1 },
                riAesKeyId = 42,
                resume = false
            )
            assertTrue(launch.ok)
            assertEquals("rtsp://host:48010", launch.rtspSessionUrl)
            assertTrue(client.cancelActiveApp(host, dummyIdentity))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun persistsHostsAndSettingsAndMapsInputsAndWolMagicPacket() {
        val dir = Files.createTempDirectory("enchron_ml").toFile()
        val hostStore = HostStore(dir.resolve("hosts.json"))
        hostStore.upsert(MoonlightHostRecord("h1", "LivingRoomPC", "sunshine.local", paired = true))
        val reloadedHosts = HostStore(dir.resolve("hosts.json"))
        assertEquals(1, reloadedHosts.list().size)
        assertEquals("LivingRoomPC", reloadedHosts.get("h1")?.displayName)

        val settingsStore = StreamSettingsStore(dir.resolve("settings.json"))
        settingsStore.update(MoonlightStreamSettings(width = 3840, height = 2160, fps = 90, bitrateKbps = 60_000, codecPreference = MoonlightCodecPreference.HEVC))
        val reloadedSettings = StreamSettingsStore(dir.resolve("settings.json")).current()
        assertEquals(3840, reloadedSettings.width)
        assertEquals(90, reloadedSettings.fps)
        assertEquals(MoonlightCodecPreference.HEVC, reloadedSettings.codecPreference)

        assertEquals(0x41.toShort(), AndroidToWindowsVkMapper.mapKeyCode(KeyEvent.KEYCODE_A))
        assertEquals(0x1B.toShort(), AndroidToWindowsVkMapper.mapKeyCode(KeyEvent.KEYCODE_ESCAPE))
        assertTrue(
            AndroidToWindowsVkMapper.isControlsSummonShortcut(
                KeyEvent.KEYCODE_M,
                KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON or KeyEvent.META_SHIFT_ON
            )
        )
        assertFalse(AndroidToWindowsVkMapper.isControlsSummonShortcut(KeyEvent.KEYCODE_M, 0))
        assertEquals(GamepadFlagMapper.A_FLAG, GamepadFlagMapper.flagForKeyCode(KeyEvent.KEYCODE_BUTTON_A))

        val wol = WakeOnLanPacket.buildMagicPacket("AA:BB:CC:DD:EE:FF")
        assertEquals(102, wol.size)
        assertEquals(0xFF.toByte(), wol[0])
        assertEquals(0xAA.toByte(), wol[6])
        dir.deleteRecursively()
    }

    @Test
    fun reusesCachedMtlsClientAndSharedPoolAcrossSunshineCalls() {
        val dir = Files.createTempDirectory("enchron_ml_mtls").toFile()
        val serverP12 = File(dir, "server.p12")
        val client1P12 = File(dir, "client1.p12")
        val client2P12 = File(dir, "client2.p12")
        val password = "changeit"
        generatePkcs12KeyPair(serverP12, "server", "CN=localhost,O=SunshineMock", password)
        val identity1 = loadPemIdentity(generatePkcs12KeyPair(client1P12, "client", "CN=MoonlightClient1", password), "client", password)
        val identity2 = loadPemIdentity(generatePkcs12KeyPair(client2P12, "client", "CN=MoonlightClient2", password), "client", password)

        val serverIdentity = loadPemIdentity(serverP12, "server", password)
        val serverKs = KeyStore.getInstance("PKCS12")
        FileInputStream(serverP12).use { serverKs.load(it, password.toCharArray()) }
        val serverKmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        serverKmf.init(serverKs, password.toCharArray())
        val trustAnyClient = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val serverSsl = SSLContext.getInstance("TLS")
        serverSsl.init(serverKmf.keyManagers, arrayOf(trustAnyClient), SecureRandom())

        val server = MockWebServer()
        server.useHttps(serverSsl.socketFactory, false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p.startsWith("/applist") -> MockResponse().setBody(
                        "<root status_code=\"200\"><App><ID>1</ID><AppTitle>Desktop</AppTitle><IsHdrSupported>1</IsHdrSupported></App></root>"
                    )
                    p.startsWith("/launch") -> MockResponse().setBody(
                        "<root status_code=\"200\"><gamesession>1</gamesession><sessionUrl0>rtsp://127.0.0.1:48010</sessionUrl0></root>"
                    )
                    p.startsWith("/cancel") -> MockResponse().setBody(
                        "<root status_code=\"200\"><cancel>1</cancel></root>"
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val client = SunshineHttpClient()
            val mtls1a = client.buildMtlsClient(identity1, serverIdentity.certPem)
            val mtls1b = client.buildMtlsClient(identity1.copy(), serverIdentity.certPem)
            val mtls2 = client.buildMtlsClient(identity2, serverIdentity.certPem)

            assertSame(mtls1a, mtls1b)
            assertNotSame(mtls1a, mtls2)
            assertSame(client.plainClient.connectionPool, mtls1a.connectionPool)
            assertSame(client.plainClient.dispatcher, mtls1a.dispatcher)
            assertSame(client.plainClient.connectionPool, mtls2.connectionPool)
            assertSame(client.plainClient.dispatcher, mtls2.dispatcher)

            val host = MoonlightHostRecord(
                id = "HOST-TLS",
                displayName = "TLS-SUNSHINE",
                address = server.hostName,
                httpPort = server.port,
                httpsPort = server.port,
                paired = true,
                serverCertPem = serverIdentity.certPem
            )
            val apps = client.fetchAppList(host, identity1)
            assertEquals(1, apps.size)
            val launch = client.launchOrResume(
                host = host,
                identity = identity1,
                appId = 1,
                settings = MoonlightStreamSettings(),
                riAesKey = ByteArray(16) { 2 },
                riAesKeyId = 7,
                resume = false
            )
            assertTrue(launch.ok)
            assertTrue(client.cancelActiveApp(host, identity1))

            assertSame(mtls1a, client.buildMtlsClient(identity1, serverIdentity.certPem))
            assertEquals(1, client.plainClient.connectionPool.connectionCount())
            val r1 = server.takeRequest()
            val r2 = server.takeRequest()
            val r3 = server.takeRequest()
            assertEquals(0, r1.sequenceNumber)
            assertEquals(1, r2.sequenceNumber)
            assertEquals(2, r3.sequenceNumber)
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun pairPhase1UsesExtraLongTimeoutAndSharesPool() {
        val client = SunshineHttpClient()
        assertEquals(180_000, client.pairPhase1Client.readTimeoutMillis)
        assertEquals(15_000, client.plainClient.readTimeoutMillis)
        assertSame(client.plainClient.connectionPool, client.pairPhase1Client.connectionPool)
        assertSame(client.plainClient.dispatcher, client.pairPhase1Client.dispatcher)
    }

    @Test
    fun completesFivePhasePairingWithDeviceNameAndCryptoVerification() {
        val dir = Files.createTempDirectory("enchron_ml_pair_ok").toFile()
        val serverP12 = generatePkcs12KeyPair(File(dir, "server.p12"), "server", "CN=localhost,O=SunshineMock", "changeit")
        val clientP12 = generatePkcs12KeyPair(File(dir, "client.p12"), "client", "CN=NVIDIA GameStream Client", "changeit")
        val serverIdentity = loadPemIdentity(serverP12, "server", "changeit")
        val clientIdentity = loadPemIdentity(clientP12, "client", "changeit")
        val serverCert = parseCert(serverIdentity.certPem)
        val crypto = JcaPairingCrypto()
        val expectedPin = "4821"
        val paths = CopyOnWriteArrayList<String>()

        var aesKey = ByteArray(16)
        var clientCertPem = ""
        var serverChallenge = ByteArray(16)
        var serverSecret = ByteArray(16)

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl ?: return MockResponse().setResponseCode(404)
                if (url.encodedPath == "/serverinfo") {
                    return MockResponse().setBody(
                        """<root status_code="200"><hostname>SUNSHINE</hostname><uniqueid>H-PAIR</uniqueid><appversion>7.1.431.-1</appversion><PairStatus>0</PairStatus><state>SUNSHINE_SERVER_FREE</state></root>"""
                    )
                }
                paths.add(request.path.orEmpty())
                if (url.encodedPath == "/pair") {
                    val phrase = url.queryParameter("phrase")
                    val clientChallengeHex = url.queryParameter("clientchallenge")
                    val serverChallengeRespHex = url.queryParameter("serverchallengeresp")
                    val clientPairingSecretHex = url.queryParameter("clientpairingsecret")
                    return when {
                        phrase == "getservercert" -> {
                            val salt = SunshineHttpClient.hexToBytes(url.queryParameter("salt")!!)
                            clientCertPem = String(SunshineHttpClient.hexToBytes(url.queryParameter("clientcert")!!), Charsets.UTF_8)
                            aesKey = MessageDigest.getInstance("SHA-256")
                                .digest(salt + expectedPin.toByteArray(Charsets.US_ASCII))
                                .copyOf(16)
                            val serverCertHex = SunshineHttpClient.bytesToHex(serverIdentity.certPem.toByteArray(Charsets.UTF_8))
                            MockResponse().setBody("""<root status_code="200"><paired>1</paired><plaincert>$serverCertHex</plaincert></root>""")
                        }
                        clientChallengeHex != null -> {
                            val clientChallenge = crypto.aes128EcbDecrypt(aesKey, SunshineHttpClient.hexToBytes(clientChallengeHex))!!
                            serverSecret = ByteArray(16) { (it + 11).toByte() }
                            serverChallenge = ByteArray(16) { (it + 31).toByte() }
                            val serverHash = MessageDigest.getInstance("SHA-256")
                                .digest(clientChallenge + serverCert.signature + serverSecret)
                            val enc = crypto.aes128EcbEncrypt(aesKey, serverHash + serverChallenge)!!
                            MockResponse().setBody("""<root status_code="200"><paired>1</paired><challengeresponse>${SunshineHttpClient.bytesToHex(enc)}</challengeresponse></root>""")
                        }
                        serverChallengeRespHex != null -> {
                            val clientCert = parseCert(clientCertPem)
                            val decrypted = crypto.aes128EcbDecrypt(aesKey, SunshineHttpClient.hexToBytes(serverChallengeRespHex))!!
                            assertEquals(32, decrypted.size)
                            val serverSig = crypto.signSha256Rsa(serverIdentity.keyPem, serverSecret)!!
                            val pairingSecretHex = SunshineHttpClient.bytesToHex(serverSecret + serverSig)
                            assertTrue(clientCert.signature.isNotEmpty())
                            MockResponse().setBody("""<root status_code="200"><paired>1</paired><pairingsecret>$pairingSecretHex</pairingsecret></root>""")
                        }
                        clientPairingSecretHex != null -> {
                            val secretBytes = SunshineHttpClient.hexToBytes(clientPairingSecretHex)
                            val cSecret = secretBytes.copyOfRange(0, 16)
                            val cSig = secretBytes.copyOfRange(16, secretBytes.size)
                            assertTrue(crypto.verifySha256Rsa(clientCertPem, cSecret, cSig))
                            MockResponse().setBody("""<root status_code="200"><paired>1</paired></root>""")
                        }
                        phrase == "pairchallenge" -> {
                            MockResponse().setBody("""<root status_code="200"><paired>1</paired></root>""")
                        }
                        else -> MockResponse().setResponseCode(400)
                    }
                }
                return MockResponse().setResponseCode(404)
            }
        }
        server.start()
        try {
            val client = SunshineHttpClient(
                clientUniqueId = "0123456789ABCDEF",
                customHttpClient = OkHttpClient(),
                deviceName = "Enchron PICO",
                pairingCrypto = crypto
            )
            val returnedCertPem = client.pairWithPin(
                address = server.hostName,
                httpPort = server.port,
                httpsPort = server.port,
                pin = expectedPin,
                identity = clientIdentity
            )
            assertEquals(serverIdentity.certPem, returnedCertPem)
            assertEquals(5, paths.size)
            assertTrue(paths.all { it.contains("devicename=Enchron%20PICO") })
            assertTrue(paths.none { it.startsWith("/unpair") })
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun pairingFailureOnWrongPinOrTimeoutSendsUnpairCleanup() {
        val dir = Files.createTempDirectory("enchron_ml_pair_fail").toFile()
        val serverP12 = generatePkcs12KeyPair(File(dir, "server.p12"), "server", "CN=localhost,O=SunshineMock", "changeit")
        val clientP12 = generatePkcs12KeyPair(File(dir, "client.p12"), "client", "CN=NVIDIA GameStream Client", "changeit")
        val serverIdentity = loadPemIdentity(serverP12, "server", "changeit")
        val clientIdentity = loadPemIdentity(clientP12, "client", "changeit")
        val serverCert = parseCert(serverIdentity.certPem)
        val crypto = JcaPairingCrypto()

        val wrongPinPaths = CopyOnWriteArrayList<String>()
        var wrongServerAesKey = ByteArray(16)
        val wrongPinServer = MockWebServer()
        wrongPinServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl ?: return MockResponse().setResponseCode(404)
                wrongPinPaths.add(url.encodedPath)
                if (url.encodedPath == "/serverinfo") {
                    return MockResponse().setBody(
                        """<root status_code="200"><hostname>SUNSHINE</hostname><uniqueid>H-WRONG</uniqueid><appversion>7.1.431.-1</appversion><PairStatus>0</PairStatus><state>SUNSHINE_SERVER_FREE</state></root>"""
                    )
                }
                if (url.encodedPath == "/unpair") {
                    return MockResponse().setBody("""<root status_code="200"/>""")
                }
                if (url.encodedPath == "/pair") {
                    val phrase = url.queryParameter("phrase")
                    val clientChallengeHex = url.queryParameter("clientchallenge")
                    val serverChallengeRespHex = url.queryParameter("serverchallengeresp")
                    return when {
                        phrase == "getservercert" -> {
                            val salt = SunshineHttpClient.hexToBytes(url.queryParameter("salt")!!)
                            wrongServerAesKey = MessageDigest.getInstance("SHA-256")
                                .digest(salt + "9999".toByteArray(Charsets.US_ASCII))
                                .copyOf(16)
                            val serverCertHex = SunshineHttpClient.bytesToHex(serverIdentity.certPem.toByteArray(Charsets.UTF_8))
                            MockResponse().setBody("""<root status_code="200"><paired>1</paired><plaincert>$serverCertHex</plaincert></root>""")
                        }
                        clientChallengeHex != null -> {
                            val clientChallenge = crypto.aes128EcbDecrypt(wrongServerAesKey, SunshineHttpClient.hexToBytes(clientChallengeHex))!!
                            val serverSecret = ByteArray(16) { 7 }
                            val serverChallenge = ByteArray(16) { 9 }
                            val serverHash = MessageDigest.getInstance("SHA-256")
                                .digest(clientChallenge + serverCert.signature + serverSecret)
                            val enc = crypto.aes128EcbEncrypt(wrongServerAesKey, serverHash + serverChallenge)!!
                            MockResponse().setBody("""<root status_code="200"><paired>1</paired><challengeresponse>${SunshineHttpClient.bytesToHex(enc)}</challengeresponse></root>""")
                        }
                        serverChallengeRespHex != null -> {
                            val serverSecret = ByteArray(16) { 7 }
                            val serverSig = crypto.signSha256Rsa(serverIdentity.keyPem, serverSecret)!!
                            val pairingSecretHex = SunshineHttpClient.bytesToHex(serverSecret + serverSig)
                            MockResponse().setBody("""<root status_code="200"><paired>1</paired><pairingsecret>$pairingSecretHex</pairingsecret></root>""")
                        }
                        else -> MockResponse().setResponseCode(400)
                    }
                }
                return MockResponse().setResponseCode(404)
            }
        }
        wrongPinServer.start()

        val timeoutPaths = CopyOnWriteArrayList<String>()
        val timeoutServer = MockWebServer()
        timeoutServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl ?: return MockResponse().setResponseCode(404)
                timeoutPaths.add(url.encodedPath)
                return when (url.encodedPath) {
                    "/serverinfo" -> MockResponse().setBody(
                        """<root status_code="200"><hostname>SUNSHINE</hostname><uniqueid>H-TO</uniqueid><appversion>7.1.431.-1</appversion><PairStatus>0</PairStatus><state>SUNSHINE_SERVER_FREE</state></root>"""
                    )
                    "/pair" -> MockResponse()
                        .setBodyDelay(2, TimeUnit.SECONDS)
                        .setBody("""<root status_code="200"><paired>1</paired></root>""")
                    "/unpair" -> MockResponse().setBody("""<root status_code="200"/>""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        timeoutServer.start()

        val cancelStarted = CountDownLatch(1)
        val cancelPaths = CopyOnWriteArrayList<String>()
        val cancelServer = MockWebServer()
        cancelServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl ?: return MockResponse().setResponseCode(404)
                cancelPaths.add(url.encodedPath)
                return when (url.encodedPath) {
                    "/serverinfo" -> MockResponse().setBody(
                        """<root status_code="200"><hostname>SUNSHINE</hostname><uniqueid>H-CAN</uniqueid><appversion>7.1.431.-1</appversion><PairStatus>0</PairStatus><state>SUNSHINE_SERVER_FREE</state></root>"""
                    )
                    "/pair" -> {
                        cancelStarted.countDown()
                        MockResponse()
                            .setBodyDelay(5, TimeUnit.SECONDS)
                            .setBody("""<root status_code="200"><paired>1</paired></root>""")
                    }
                    "/unpair" -> MockResponse().setBody("""<root status_code="200"/>""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        cancelServer.start()

        try {
            val wrongClient = SunshineHttpClient(
                clientUniqueId = "0123456789ABCDEF",
                customHttpClient = OkHttpClient(),
                deviceName = "Enchron PICO",
                pairingCrypto = crypto
            )
            try {
                wrongClient.pairWithPin(wrongPinServer.hostName, wrongPinServer.port, wrongPinServer.port, "1234", clientIdentity)
                fail("Expected Incorrect PIN failure")
            } catch (e: IOException) {
                assertTrue(e.message.orEmpty().contains("Incorrect PIN"))
            }
            assertTrue(wrongPinPaths.contains("/unpair"))

            val shortTimeoutHttp = OkHttpClient.Builder().readTimeout(200, TimeUnit.MILLISECONDS).build()
            val timeoutClient = SunshineHttpClient(
                clientUniqueId = "0123456789ABCDEF",
                customHttpClient = shortTimeoutHttp,
                deviceName = "Enchron PICO",
                pairingCrypto = crypto
            )
            try {
                timeoutClient.pairWithPin(timeoutServer.hostName, timeoutServer.port, timeoutServer.port, "1234", clientIdentity)
                fail("Expected timeout failure")
            } catch (_: IOException) {
            }
            assertTrue(timeoutPaths.contains("/unpair"))

            val cancelClient = SunshineHttpClient(
                clientUniqueId = "0123456789ABCDEF",
                customHttpClient = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build(),
                deviceName = "Enchron PICO",
                pairingCrypto = crypto
            )
            val errRef = AtomicReference<Throwable?>(null)
            val worker = Thread {
                try {
                    cancelClient.pairWithPin(cancelServer.hostName, cancelServer.port, cancelServer.port, "1234", clientIdentity)
                } catch (t: Throwable) {
                    errRef.set(t)
                }
            }
            worker.start()
            assertTrue(cancelStarted.await(3, TimeUnit.SECONDS))
            cancelClient.cancelInFlightPair()
            worker.join(3_000)
            assertTrue(errRef.get() is IOException)
            assertTrue(cancelPaths.contains("/unpair"))
        } finally {
            wrongPinServer.shutdown()
            timeoutServer.shutdown()
            cancelServer.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun pinnedMtlsClientAcceptsMatchingServerCertAndRejectsMismatch() {
        val dir = Files.createTempDirectory("enchron_ml_pin_tls").toFile()
        val password = "changeit"
        val serverP12 = generatePkcs12KeyPair(File(dir, "server.p12"), "server", "CN=localhost,O=SunshineA", password)
        val otherServerP12 = generatePkcs12KeyPair(File(dir, "other.p12"), "server", "CN=localhost,O=SunshineB", password)
        val clientP12 = generatePkcs12KeyPair(File(dir, "client.p12"), "client", "CN=MoonlightClient", password)
        val serverIdentity = loadPemIdentity(serverP12, "server", password)
        val otherServerIdentity = loadPemIdentity(otherServerP12, "server", password)
        val clientIdentity = loadPemIdentity(clientP12, "client", password)

        val serverKs = KeyStore.getInstance("PKCS12")
        FileInputStream(serverP12).use { serverKs.load(it, password.toCharArray()) }
        val serverKmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        serverKmf.init(serverKs, password.toCharArray())
        val trustAny = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val serverSsl = SSLContext.getInstance("TLS")
        serverSsl.init(serverKmf.keyManagers, arrayOf(trustAny), SecureRandom())

        val server = MockWebServer()
        server.useHttps(serverSsl.socketFactory, false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse().setBody("""<root status_code="200"><App><ID>1</ID><AppTitle>Desktop</AppTitle></App></root>""")
            }
        }
        server.start()
        try {
            val client = SunshineHttpClient()
            val goodHost = MoonlightHostRecord(
                id = "HOST-PIN",
                displayName = "PINNED",
                address = server.hostName,
                httpPort = server.port,
                httpsPort = server.port,
                paired = true,
                serverCertPem = serverIdentity.certPem
            )
            assertEquals(1, client.fetchAppList(goodHost, clientIdentity).size)

            val badHost = goodHost.copy(serverCertPem = otherServerIdentity.certPem)
            try {
                client.fetchAppList(badHost, clientIdentity)
                fail("Expected TLS pinning mismatch")
            } catch (_: SSLHandshakeException) {
            }
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun mtlsPerformsFreshHandshakeWithoutSessionResumptionAcrossClosedConnections() {
        val dir = Files.createTempDirectory("enchron_ml_no_resume").toFile()
        val password = "changeit"
        val serverP12 = generatePkcs12KeyPair(File(dir, "server.p12"), "server", "CN=localhost,O=SunshineNoResume", password)
        val clientP12 = generatePkcs12KeyPair(File(dir, "client.p12"), "client", "CN=MoonlightClient", password)
        val serverIdentity = loadPemIdentity(serverP12, "server", password)
        val clientIdentity = loadPemIdentity(clientP12, "client", password)

        val serverKs = KeyStore.getInstance("PKCS12")
        FileInputStream(serverP12).use { serverKs.load(it, password.toCharArray()) }
        val serverKmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        serverKmf.init(serverKs, password.toCharArray())
        val trustAny = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val serverSsl = SSLContext.getInstance("TLS")
        serverSsl.init(serverKmf.keyManagers, arrayOf(trustAny), SecureRandom())

        val server = MockWebServer()
        server.useHttps(serverSsl.socketFactory, false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse()
                    .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
                    .setHeader("Connection", "close")
                    .setBody("""<root status_code="200"><App><ID>1</ID><AppTitle>Desktop</AppTitle></App></root>""")
            }
        }
        server.start()
        try {
            val client = SunshineHttpClient()
            val host = MoonlightHostRecord(
                id = "HOST-NORESUME",
                displayName = "SUNSHINE",
                address = server.hostName,
                httpPort = server.port,
                httpsPort = server.port,
                paired = true,
                serverCertPem = serverIdentity.certPem
            )
            assertEquals(1, client.fetchAppList(host, clientIdentity).size)
            assertEquals(1, client.fetchAppList(host, clientIdentity).size)

            val r1 = server.takeRequest()
            val r2 = server.takeRequest()
            assertEquals(0, r1.sequenceNumber)
            assertEquals(0, r2.sequenceNumber)
            assertTrue(r1.handshake != null && r2.handshake != null)
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun mtlsRejectsMissingPinnedServerCertificate() {
        val dir = Files.createTempDirectory("enchron_ml_missing_pin").toFile()
        val password = "changeit"
        val serverP12 = generatePkcs12KeyPair(File(dir, "server.p12"), "server", "CN=localhost,O=SunshineStrict", password)
        val clientP12 = generatePkcs12KeyPair(File(dir, "client.p12"), "client", "CN=MoonlightClient", password)
        val clientIdentity = loadPemIdentity(clientP12, "client", password)

        val serverKs = KeyStore.getInstance("PKCS12")
        FileInputStream(serverP12).use { serverKs.load(it, password.toCharArray()) }
        val serverKmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        serverKmf.init(serverKs, password.toCharArray())
        val trustAny = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val serverSsl = SSLContext.getInstance("TLS")
        serverSsl.init(serverKmf.keyManagers, arrayOf(trustAny), SecureRandom())

        val server = MockWebServer()
        server.useHttps(serverSsl.socketFactory, false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse().setBody("""<root status_code="200"><App><ID>1</ID><AppTitle>Desktop</AppTitle></App></root>""")
            }
        }
        server.start()
        try {
            val client = SunshineHttpClient()
            val unpinnedHost = MoonlightHostRecord(
                id = "HOST-UNPINNED",
                displayName = "UNPINNED",
                address = server.hostName,
                httpPort = server.port,
                httpsPort = server.port,
                paired = true,
                serverCertPem = ""
            )
            try {
                client.fetchAppList(unpinnedHost, clientIdentity)
                fail("Expected SSLHandshakeException when pinnedServerCertPem is blank")
            } catch (_: SSLHandshakeException) {
            }
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun launchParametersXmlEntitiesPortOffsetAndAppAssetParity() {
        val pngHeader = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52
        )
        val recordedLaunchUrls = CopyOnWriteArrayList<String>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p.startsWith("/serverinfo") -> MockResponse().setBody(
                        """<root status_code="200"><hostname>Tom &amp; Jerry&apos;s PC</hostname><uniqueid>HOST-ENT</uniqueid><appversion>7.1.431.-1</appversion><GfeVersion>3.23.0.74</GfeVersion><mac>AA:BB:CC:DD:EE:FF</mac><HttpsPort>47984</HttpsPort><PairStatus>1</PairStatus><state>SUNSHINE_SERVER_FREE</state><currentgame>999</currentgame><LocalIP>192.168.1.42</LocalIP><ExternalIP>203.0.113.9</ExternalIP><ExternalPort>47989</ExternalPort><ServerCodecModeSupport>7</ServerCodecModeSupport></root>"""
                    )
                    p.startsWith("/launch") -> {
                        recordedLaunchUrls.add(p)
                        if (p.contains("appid=404")) {
                            MockResponse().setBody("""<root status_code="200"><gamesession>1</gamesession></root>""")
                        } else {
                            MockResponse().setBody("""<root status_code="200"><gamesession>1</gamesession><sessionUrl0>rtsp://192.168.1.42:48010</sessionUrl0></root>""")
                        }
                    }
                    p.startsWith("/appasset") -> {
                        if (p.contains("appid=1")) {
                            MockResponse().setBody(Buffer().write(pngHeader))
                        } else {
                            MockResponse().setBody("<root status_code=\"404\"/>")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            assertEquals("[fe80::1]", SunshineHttpClient.formatHostForUrl("fe80::1%wlan0"))
            assertEquals("[2001:db8::1]", SunshineHttpClient.formatHostForUrl("[2001:db8::1]"))
            assertEquals("192.168.1.10", SunshineHttpClient.formatHostForUrl("192.168.1.10"))
            assertEquals(48995, SunshineHttpClient.resolveHttpsPort(49000, 47984))
            assertEquals("rtsp://192.168.1.42:49021", SunshineHttpClient.rewriteRtspUrl("rtsp://192.168.1.42:48010", 49000))
            assertEquals("rtsp://[2001:db8::1]:49021", SunshineHttpClient.rewriteRtspUrl("rtsp://[2001:db8::1]:48010", 49000))

            val client = SunshineHttpClient(customHttpClient = OkHttpClient())
            val info = client.fetchServerInfo(server.hostName, server.port)
            assertEquals("Tom & Jerry's PC", info.hostname)
            assertEquals("192.168.1.42", info.localIp)
            assertEquals("203.0.113.9", info.externalIp)
            assertFalse(info.isServerBusy)
            assertEquals(0, info.currentGameId)

            val busyInfo = SunshineHttpClient.parseServerInfoXml(
                """<root status_code="200"><hostname>PC</hostname><state>SUNSHINE_SERVER_BUSY</state><currentgame>77</currentgame></root>"""
            )
            assertTrue(busyInfo.isServerBusy)
            assertEquals(77, busyInfo.currentGameId)

            val host = MoonlightHostRecord(
                id = "HOST-ENT",
                displayName = info.hostname,
                address = server.hostName,
                httpPort = server.port,
                httpsPort = server.port,
                portBase = 49000,
                paired = true,
                appVersion = "7.1.431.-1",
                gfeVersion = "3.23.0.74"
            )
            val id = NativeClientIdentity(ok = true)
            val hdr71Settings = MoonlightStreamSettings(
                width = 2560,
                height = 1440,
                fps = 90,
                codecPreference = MoonlightCodecPreference.AUTO,
                enableHdr = true,
                audioChannels = StreamAudioChannels.SURROUND_7_1,
                optimizeGameSettings = true
            )
            val res = client.launchOrResume(
                host = host,
                identity = id,
                appId = 1,
                settings = hdr71Settings,
                riAesKey = ByteArray(16) { 3 },
                riAesKeyId = 9,
                resume = false,
                activeGamepadMask = 3
            )
            assertTrue(res.ok)
            assertEquals("rtsp://192.168.1.42:49021", res.rtspSessionUrl)
            val launchPath = recordedLaunchUrls.first()
            assertTrue(launchPath.contains("mode=2560x1440x90"))
            assertTrue(launchPath.contains("sops=1"))
            assertTrue(launchPath.contains("hdrMode=1"))
            assertTrue(launchPath.contains("clientHdrCapMetaDataId=NV_STATIC_METADATA_TYPE_1"))
            assertTrue(launchPath.contains("surroundAudioInfo=${StreamAudioChannels.SURROUND_7_1.surroundAudioInfo}"))
            assertTrue(launchPath.contains("gcmap=3"))
            assertTrue(launchPath.contains("corever=1"))

            val emptyUrlRes = client.launchOrResume(
                host = host,
                identity = id,
                appId = 404,
                settings = hdr71Settings,
                riAesKey = ByteArray(16) { 3 },
                riAesKeyId = 10,
                resume = false
            )
            assertFalse(emptyUrlRes.ok)

            val gfeFps = SunshineHttpClient.resolveLaunchFps(120, "7.1.431.0", "3.23.0.74")
            assertEquals(0, gfeFps)
            assertEquals(120, SunshineHttpClient.resolveLaunchFps(120, "7.1.431.-1", "3.23.0.74"))

            val assetBytes = client.fetchAppAsset(host, id, 1)
            assertNotNull(assetBytes)
            assertArrayEquals(pngHeader, assetBytes)
            assertNull(client.fetchAppAsset(host, id, 2))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun hostStoreAtomicPersistenceApplicationCacheAndForgetHost() {
        val dir = Files.createTempDirectory("enchron_ml_store_s1").toFile()
        try {
            val runtime = PlaybackRuntime(context = null, storageDir = dir)
            val coord = MoonlightStreamCoordinator(
                playbackRuntime = runtime,
                context = null,
                storageDir = dir,
                httpClient = SunshineHttpClient(customHttpClient = OkHttpClient()),
                nativeOps = FakeNativeOps()
            )
            val host = MoonlightHostRecord(
                id = "HOST-1@49000",
                displayName = "GamingPC",
                address = "192.168.1.50",
                httpPort = 49000,
                httpsPort = 48995,
                uniqueId = "HOST-1",
                paired = true,
                customName = "My Rig",
                localAddress = "192.168.1.50",
                externalAddress = "203.0.113.5",
                alternateAddresses = listOf("10.0.0.50"),
                portBase = 49000,
                reachability = HostReachability.ONLINE,
                hiddenAppIds = setOf(10, 20),
                preferredAppId = 5
            )
            coord.hostStore.upsert(host)
            coord.appCacheStore.saveApps(host.id, listOf(MoonlightAppEntry(5, "Desktop", true)))
            val savedArt = coord.appCacheStore.saveArtwork(host.id, 5, byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47))
            assertNotNull(savedArt)
            assertTrue(savedArt!!.exists())

            val reloaded = HostStore(File(dir, "moonlight_hosts.json")).get(host.id)
            assertNotNull(reloaded)
            assertEquals("My Rig", reloaded!!.resolvedDisplayName)
            assertEquals("HOST-1@49000", reloaded.dedupKey)
            assertEquals(setOf(10, 20), reloaded.hiddenAppIds)
            assertEquals(5, reloaded.preferredAppId)
            assertEquals(listOf("10.0.0.50"), reloaded.alternateAddresses)

            coord.hideApp(host.id, 30)
            assertTrue(30 in coord.hostStore.get(host.id)!!.hiddenAppIds)
            coord.unhideApp(host.id, 10)
            assertFalse(10 in coord.hostStore.get(host.id)!!.hiddenAppIds)
            coord.setPreferredApp(host.id, 99)
            assertEquals(99, coord.hostStore.get(host.id)!!.preferredAppId)

            assertTrue(coord.forgetHost(host.id))
            assertNull(coord.hostStore.get(host.id))
            assertNull(coord.appCacheStore.loadApps(host.id))
            assertNull(coord.appCacheStore.artworkFile(host.id, 5))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun coordinatorOccupiedPromptLaunchFailureDiscoveryIsolationAndLoadingFlow() {
        val dir = Files.createTempDirectory("enchron_ml_coord_s1").toFile()
        val serverBusyGameId = AtomicInteger(99)
        val launchShouldFail = AtomicBoolean(false)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p.startsWith("/serverinfo") -> {
                        val gameId = serverBusyGameId.get()
                        val state = if (gameId != 0) "SUNSHINE_SERVER_BUSY" else "SUNSHINE_SERVER_FREE"
                        MockResponse().setBody(
                            """<root status_code="200"><hostname>Rig</hostname><uniqueid>UID-1</uniqueid><appversion>7.1.431.-1</appversion><GfeVersion>3.23.0.74</GfeVersion><PairStatus>1</PairStatus><state>$state</state><currentgame>$gameId</currentgame><ServerCodecModeSupport>7</ServerCodecModeSupport></root>"""
                        )
                    }
                    p.startsWith("/launch") || p.startsWith("/resume") -> {
                        if (launchShouldFail.get()) {
                            MockResponse().setBody("""<root status_code="500" status_message="GPU busy"/>""")
                        } else {
                            MockResponse().setBody("""<root status_code="200"><gamesession>1</gamesession><resume>1</resume><sessionUrl0>rtsp://127.0.0.1:48010</sessionUrl0></root>""")
                        }
                    }
                    p.startsWith("/cancel") -> {
                        serverBusyGameId.set(0)
                        MockResponse().setBody("""<root status_code="200"><cancel>1</cancel></root>""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val runtime = PlaybackRuntime(context = null, storageDir = dir)
            val fakeNative = FakeNativeOps()
            val coord = MoonlightStreamCoordinator(
                playbackRuntime = runtime,
                context = null,
                storageDir = dir,
                httpClient = SunshineHttpClient(customHttpClient = OkHttpClient()),
                nativeOps = fakeNative
            )

            coord.onDiscoveredHostResolved(
                DiscoveredHostEntry(name = "LivingRoom", address = "192.168.1.99", port = 47989, macAddress = "AA:BB:CC:DD:EE:FF")
            )
            assertEquals(1, coord.state.value.discoveredHosts.size)
            assertTrue(coord.hostStore.list().isEmpty())

            val added = coord.addOrProbeHost(server.hostName, server.port, customName = "Desk Rig")
            assertNotNull(added)
            assertEquals("Desk Rig", added!!.resolvedDisplayName)

            coord.startStream(added.id, appId = 1, appTitle = "Desktop")
            waitUntil { coord.state.value.hostOccupiedPrompt != null }
            val occupied = coord.state.value.hostOccupiedPrompt
            assertNotNull(occupied)
            assertEquals(99, occupied!!.runningAppId)
            assertEquals(1, occupied.requestedAppId)
            assertNull(runtime.uiState.value.externalSession)
            assertFalse(coord.isSessionLoadingFlow.value)

            serverBusyGameId.set(0)
            launchShouldFail.set(true)
            coord.dismissHostOccupiedPrompt()
            coord.startStream(added.id, appId = 1, appTitle = "Desktop")
            waitUntil { coord.state.value.launchFailurePrompt != null }
            assertEquals("GPU busy", coord.state.value.launchFailurePrompt?.failure?.message)
            assertNull(runtime.uiState.value.externalSession)
            assertFalse(coord.isSessionLoadingFlow.value)

            launchShouldFail.set(false)
            coord.dismissLaunchFailurePrompt()
            coord.startStream(added.id, appId = 1, appTitle = "Desktop")
            waitUntil { fakeNative.lastCallbacks != null }
            assertNotNull(runtime.uiState.value.externalSession)
            assertTrue(coord.isSessionLoadingFlow.value)
            assertEquals(StreamNetworkCondition.LOCAL_PACKET_SIZE, fakeNative.lastPacketSize)
            assertEquals(NativeMoonlightClient.STREAMING_REMOTELY_NO, fakeNative.lastStreamingRemotely)

            fakeNative.lastCallbacks!!.onConnectionStatusUpdate(NativeMoonlightClient.CONN_STATUS_POOR)
            assertEquals(StreamNetworkHint.POOR, coord.state.value.session.networkHint)

            coord.disconnectStream(quitHostApp = false)
            assertFalse(coord.isSessionLoadingFlow.value)
            assertEquals(MoonlightSessionState.DISCONNECTED, coord.state.value.session.state)
            assertNull(runtime.uiState.value.externalSession)
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun suspendActiveStreamFollowedByEndStreamCancelsSunshineSession() {
        val dir = Files.createTempDirectory("enchron_ml_suspend_end").toFile()
        val cancelRequests = AtomicInteger(0)
        val launchRequests = AtomicInteger(0)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p.startsWith("/serverinfo") -> MockResponse().setBody(
                        """<root status_code="200"><hostname>Rig</hostname><uniqueid>UID-SUSPEND</uniqueid><appversion>7.1.431.-1</appversion><GfeVersion>3.23.0.74</GfeVersion><PairStatus>1</PairStatus><state>SUNSHINE_SERVER_FREE</state><currentgame>0</currentgame><ServerCodecModeSupport>7</ServerCodecModeSupport></root>"""
                    )
                    p.startsWith("/launch") || p.startsWith("/resume") -> {
                        launchRequests.incrementAndGet()
                        MockResponse().setBody(
                            """<root status_code="200"><gamesession>1</gamesession><resume>1</resume><sessionUrl0>rtsp://127.0.0.1:48010</sessionUrl0></root>"""
                        )
                    }
                    p.startsWith("/cancel") -> {
                        cancelRequests.incrementAndGet()
                        MockResponse().setBody("""<root status_code="200"><cancel>1</cancel></root>""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val runtime = PlaybackRuntime(context = null, storageDir = dir)
            val fakeNative = FakeNativeOps()
            val coord = MoonlightStreamCoordinator(
                playbackRuntime = runtime,
                context = null,
                storageDir = dir,
                httpClient = SunshineHttpClient(customHttpClient = OkHttpClient()),
                nativeOps = fakeNative
            )
            val host = coord.addOrProbeHost(server.hostName, server.port, customName = "WinHost")
            assertNotNull(host)

            coord.startStream(host!!.id, appId = 1, appTitle = "Desktop")
            waitUntil {
                fakeNative.lastCallbacks != null &&
                    coord.state.value.session.activity == StreamSessionActivity.WAITING_FOR_FIRST_FRAME
            }
            assertEquals(1, launchRequests.get())

            coord.suspendActiveStream()
            assertEquals(StreamSessionActivity.SUSPENDED, coord.state.value.session.activity)

            coord.endStream()
            waitUntil { cancelRequests.get() >= 1 }
            assertEquals(MoonlightSessionState.DISCONNECTED, coord.state.value.session.state)
            assertEquals(StreamSessionActivity.DISCONNECTED, coord.state.value.session.activity)
            assertNull(runtime.uiState.value.externalSession)

            coord.resumeSuspendedStream()
            Thread.sleep(150L)
            assertEquals(1, launchRequests.get())
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun endStreamCancelsHostConcurrentlyWithoutWaitingForSlowNativeTeardown() {
        val dir = Files.createTempDirectory("ml_concurrent_cancel_test").toFile()
        val server = MockWebServer()
        val cancelRequests = AtomicInteger(0)
        val stopBlocker = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p.startsWith("/serverinfo") -> MockResponse().setBody(
                        """<root status_code="200"><hostname>WinHost</hostname><uniqueid>HOST-CC-1</uniqueid><appversion>7.1.431.-1</appversion><GfeVersion>3.23.0.74</GfeVersion><HttpsPort>47984</HttpsPort><PairStatus>1</PairStatus><state>SUNSHINE_SERVER_FREE</state><currentgame>0</currentgame></root>"""
                    )
                    p.startsWith("/launch") || p.startsWith("/resume") -> MockResponse().setBody(
                        """<root status_code="200"><gamesession>1</gamesession><resume>1</resume><sessionUrl0>rtsp://127.0.0.1:48010</sessionUrl0></root>"""
                    )
                    p.startsWith("/cancel") -> {
                        cancelRequests.incrementAndGet()
                        MockResponse().setBody("""<root status_code="200"><cancel>1</cancel></root>""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val runtime = PlaybackRuntime(context = null, storageDir = dir)
            val fakeNative = FakeNativeOps(stopGate = stopBlocker)
            val coord = MoonlightStreamCoordinator(
                playbackRuntime = runtime,
                context = null,
                storageDir = dir,
                httpClient = SunshineHttpClient(customHttpClient = OkHttpClient()),
                nativeOps = fakeNative
            )
            val host = coord.addOrProbeHost(server.hostName, server.port, customName = "WinHost")
            assertNotNull(host)

            coord.startStream(host!!.id, appId = 1, appTitle = "Desktop")
            waitUntil {
                fakeNative.lastCallbacks != null &&
                    coord.state.value.session.activity == StreamSessionActivity.WAITING_FOR_FIRST_FRAME
            }

            coord.suspendActiveStream()
            assertTrue(coord.hasActiveOrPendingStream())

            coord.endStream()
            assertTrue(coord.awaitPendingHostQuit(timeoutMs = 1_500L))
            assertEquals(1, cancelRequests.get())
            assertFalse(coord.hasActiveOrPendingStream())

            coord.endStream()
            assertTrue(coord.awaitPendingHostQuit(timeoutMs = 500L))
            assertEquals(1, cancelRequests.get())
        } finally {
            stopBlocker.countDown()
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    private fun waitUntil(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(20L)
        }
        assertTrue("Condition timed out after ${timeoutMs}ms", predicate())
    }

    private class FakeNativeOps(
        private val stopGate: java.util.concurrent.CountDownLatch? = null
    ) : NativeMoonlightOperations {
        @Volatile var lastCallbacks: NativeMoonlightCallbacks? = null
        @Volatile var lastPacketSize: Int = 0
        @Volatile var lastStreamingRemotely: Int = -1
        @Volatile var idrRequests: Int = 0
        @Volatile var stopCount: Int = 0

        override fun generateClientIdentity(): NativeClientIdentity =
            NativeClientIdentity(ok = true, certPem = "CERT", keyPem = "KEY", signatureHex = "00")

        override fun startConnection(
            address: String,
            appVersion: String,
            gfeVersion: String?,
            rtspUrl: String?,
            serverCodecModeSupport: Int,
            width: Int,
            height: Int,
            fps: Int,
            bitrateKbps: Int,
            packetSize: Int,
            streamingRemotely: Int,
            audioConfiguration: Int,
            supportedVideoFormats: Int,
            colorSpace: Int,
            colorRange: Int,
            riAesKey: ByteArray,
            riAesIv: ByteArray,
            callbacks: NativeMoonlightCallbacks
        ): Int {
            lastPacketSize = packetSize
            lastStreamingRemotely = streamingRemotely
            lastCallbacks = callbacks
            callbacks.onConnectionStarted()
            return 0
        }

        override fun stopConnection() {
            stopGate?.await(2, java.util.concurrent.TimeUnit.SECONDS)
            stopCount += 1
        }

        override fun interruptConnection() = Unit

        override fun requestIdrFrame() {
            idrRequests += 1
        }

        override fun estimatedRttInfo(): NativeRttInfo = NativeRttInfo(true, 12, 2)

        override fun findExternalAddressIp4(): String? = null

        override fun hdrMetadata(): NativeHdrMetadata? = null

        override fun portFlagsFromStage(stage: Int): Int = 0
    }

    private fun parseCert(certPem: String): X509Certificate {
        val factory = CertificateFactory.getInstance("X.509")
        return factory.generateCertificate(ByteArrayInputStream(certPem.toByteArray(Charsets.UTF_8))) as X509Certificate
    }

    private class JcaPairingCrypto : PairingCrypto {
        override fun aes128EcbEncrypt(key: ByteArray, input: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/ECB/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
            return cipher.doFinal(input)
        }

        override fun aes128EcbDecrypt(key: ByteArray, input: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/ECB/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
            return cipher.doFinal(input)
        }

        override fun signSha256Rsa(keyPem: String, data: ByteArray): ByteArray {
            val keyBase64 = keyPem
                .replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replace(Regex("\\s+"), "")
            val keyBytes = Base64.getDecoder().decode(keyBase64)
            val privateKey = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyBytes))
            val sig = Signature.getInstance("SHA256withRSA")
            sig.initSign(privateKey)
            sig.update(data)
            return sig.sign()
        }

        override fun verifySha256Rsa(certPem: String, data: ByteArray, signature: ByteArray): Boolean {
            val factory = CertificateFactory.getInstance("X.509")
            val cert = factory.generateCertificate(ByteArrayInputStream(certPem.toByteArray(Charsets.UTF_8))) as X509Certificate
            val sig = Signature.getInstance("SHA256withRSA")
            sig.initVerify(cert.publicKey)
            sig.update(data)
            return sig.verify(signature)
        }
    }

    private fun generatePkcs12KeyPair(file: File, alias: String, dname: String, password: String): File {
        val rc = ProcessBuilder(
            "keytool", "-genkeypair", "-alias", alias,
            "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
            "-dname", dname,
            "-storetype", "PKCS12",
            "-keystore", file.absolutePath,
            "-storepass", password, "-keypass", password
        ).redirectErrorStream(true).start().waitFor()
        assertEquals(0, rc)
        return file
    }

    private fun loadPemIdentity(keystoreFile: File, alias: String, password: String): NativeClientIdentity {
        val ks = KeyStore.getInstance("PKCS12")
        FileInputStream(keystoreFile).use { ks.load(it, password.toCharArray()) }
        val cert = ks.getCertificate(alias) as X509Certificate
        val key = ks.getKey(alias, password.toCharArray()) as PrivateKey
        val encoder = Base64.getMimeEncoder(64, "\n".toByteArray(Charsets.US_ASCII))
        val certPem = "-----BEGIN CERTIFICATE-----\n" +
            encoder.encodeToString(cert.encoded) +
            "\n-----END CERTIFICATE-----\n"
        val keyPem = "-----BEGIN PRIVATE KEY-----\n" +
            encoder.encodeToString(key.encoded) +
            "\n-----END PRIVATE KEY-----\n"
        return NativeClientIdentity(
            ok = true,
            certPem = certPem,
            keyPem = keyPem,
            signatureHex = SunshineHttpClient.bytesToHex(cert.signature)
        )
    }
}
