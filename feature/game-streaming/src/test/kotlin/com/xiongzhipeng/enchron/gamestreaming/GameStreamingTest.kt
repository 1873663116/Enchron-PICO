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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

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
}
