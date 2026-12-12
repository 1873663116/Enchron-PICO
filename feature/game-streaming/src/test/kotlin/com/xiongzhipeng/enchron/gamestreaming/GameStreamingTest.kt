package com.xiongzhipeng.enchron.gamestreaming

import android.view.KeyEvent
import com.xiongzhipeng.enchron.nativemedia.NativeClientIdentity
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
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
            val mtls1a = client.buildMtlsClient(identity1)
            val mtls1b = client.buildMtlsClient(identity1.copy())
            val mtls2 = client.buildMtlsClient(identity2)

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
                paired = true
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

            assertSame(mtls1a, client.buildMtlsClient(identity1))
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
        return NativeClientIdentity(ok = true, certPem = certPem, keyPem = keyPem, signatureHex = "00")
    }
}
