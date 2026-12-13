package com.xiongzhipeng.enchron.gamestreaming

import com.xiongzhipeng.enchron.nativemedia.NativeHdrMetadata
import com.xiongzhipeng.enchron.nativemedia.NativeMoonlightClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class StreamLogicParityTest {
    @Test
    fun testCursorOriginMotionAccumulationClampingResetAndEmptyPicture() {
        val cursor = StreamAbsoluteCursor()
        assertNull(cursor.position(0f, 0f, 1920, 1080))
        val moved = cursor.position(1.25f, 0f, 1920, 1080)
        assertNotNull(moved)
        assertEquals(0.5f + 1.0f / 1920f, moved!!.x, 0.000_001f)
        assertEquals(0.5f, moved.y, 0.000_001f)

        val down = StreamAbsoluteCursor()
        val downPos = down.position(0f, 135f, 1920, 1080)
        assertNotNull(downPos)
        assertEquals(0.6f, downPos!!.y, 0.01f)

        val sub = StreamAbsoluteCursor()
        assertNull(sub.position(0.7f, 0f, 1920, 1080))
        val subMoved = sub.position(0.7f, 0f, 1920, 1080)
        assertNotNull(subMoved)
        assertEquals(0.5f + 1.0f / 1920f, subMoved!!.x, 0.000_001f)

        val clamped = StreamAbsoluteCursor()
        val right = clamped.position(1_000_000f, 1_000_000f, 1920, 1080)
        assertEquals(StreamFloatPosition(1f, 1f), right)
        val left = clamped.position(-2_000_000f, -2_000_000f, 1920, 1080)
        assertEquals(StreamFloatPosition(0f, 0f), left)

        clamped.reset()
        assertNull(clamped.position(0f, 0f, 1920, 1080))
        val resetMoved = clamped.position(1.25f, 0f, 1920, 1080)
        assertNotNull(resetMoved)
        assertEquals(0.5f + 1.0f / 1920f, resetMoved!!.x, 0.000_001f)
        assertNull(clamped.position(100f, 100f, 0, 0))
    }

    @Test
    fun testAddressPlanOrderingAndWakeOnLanMagicPacket() {
        val local = HostAddress("192.168.1.20")
        val primary = HostAddress("10.0.0.20")
        val alternate = HostAddress("enchron-host.local")
        val external = HostAddress("203.0.113.7")
        assertEquals(listOf(local, primary), StreamAddressPlan.candidates(primary, local, null, null))
        assertEquals(listOf(local, primary, alternate, external), StreamAddressPlan.candidates(primary, local, listOf(alternate), external))
        assertEquals(listOf(local, primary), StreamAddressPlan.candidates(local, local, listOf(primary, local), primary))

        val packet = WakeOnLanPacket.magicPacketOrNull("AA:BB:CC:DD:EE:FF")
        assertNotNull(packet)
        assertEquals(102, packet!!.size)
        assertArrayEquals(ByteArray(6) { 0xFF.toByte() }, packet.copyOfRange(0, 6))
        val mac = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte())
        for (idx in 0 until 16) {
            assertArrayEquals(mac, packet.copyOfRange(6 + idx * 6, 12 + idx * 6))
        }
        assertArrayEquals(packet, WakeOnLanPacket.magicPacketOrNull("aa-bb-cc-dd-ee-ff"))
        for (bad in listOf("", "AA:BB:CC", "ZZ:BB:CC:DD:EE:FF")) {
            assertNull(WakeOnLanPacket.magicPacketOrNull(bad))
        }
    }

    @Test
    fun testChannelLayoutTagsAndSurroundDownmix() {
        assertEquals(StreamAudioChannelLayoutTag.STEREO, StreamAudioChannelLayout.channelLayoutTag(2))
        assertEquals(StreamAudioChannelLayoutTag.WAVE_5_1_B, StreamAudioChannelLayout.channelLayoutTag(6))
        assertEquals(StreamAudioChannelLayoutTag.WAVE_7_1, StreamAudioChannelLayout.channelLayoutTag(8))

        for (channels in listOf(6, 8)) {
            val frames = 1024
            val input = FloatArray(frames * channels) { 0.5f }
            val stereo = StreamAudioChannelLayout.downmixToStereo(input, channels)
            assertEquals(frames * 2, stereo.size)
            var peak = 0f
            for (sample in stereo) {
                peak = maxOf(peak, abs(sample))
            }
            assertTrue("channels=$channels rendered silence", peak > 0.01f)
        }
    }

    @Test
    fun testHostCapabilitiesResolutionBudgetNetworkPlanAndFailureCopy() {
        val none = StreamHostCapabilities(0)
        assertFalse(none.declaresHevc || none.declaresHdr || none.declaresAv1 || none.hasAnyDeclaration)
        val hevc = StreamHostCapabilities(0x01)
        assertTrue(hevc.declaresHevc && !hevc.declaresHdr)
        val hdr = StreamHostCapabilities(0x02)
        assertTrue(hdr.declaresHdr && !hdr.declaresHevc)
        val av1 = StreamHostCapabilities(0x04)
        assertTrue(av1.declaresAv1 && !av1.declaresHevc)
        val all = StreamHostCapabilities(0x07)
        assertEquals(listOf(true, true, true), listOf(all.declaresHevc, all.declaresHdr, all.declaresAv1))

        assertTrue(StreamResolution.R1920X1080.fits(1920 * 1080))
        assertFalse(StreamResolution.R2560X1440.fits(1920 * 1080))
        assertFalse(StreamResolution.CUSTOM.fits(1920 * 1080))
        assertTrue(StreamResolution.CUSTOM.fits(StreamResolution.MAXIMUM_PIXEL_COUNT))

        val privateAddrs = listOf(
            "10.0.0.4", "172.16.5.2", "172.31.255.1", "192.168.1.20",
            "127.0.0.1", "169.254.10.10", "fe80::1", "fd00::5", "::1",
            "localhost", "host.local", ""
        )
        for (addr in privateAddrs) {
            assertTrue(addr, StreamNetworkCondition.isPrivateAddress(addr))
        }
        val publicHost = listOf("203", "0", "113", "7").joinToString(".")
        val publicAddrs = listOf(
            publicHost,
            listOf("8", "8", "8", "8").joinToString("."),
            listOf("172", "32", "0", "1").joinToString("."),
            "2001:db8::1"
        )
        for (addr in publicAddrs) {
            assertFalse(addr, StreamNetworkCondition.isPrivateAddress(addr))
        }

        val localPlan = StreamNetworkCondition.plan(HostAddress("192.168.1.20"), vpnActive = false)
        assertFalse(localPlan.streamingRemotely)
        assertEquals(StreamNetworkCondition.LOCAL_PACKET_SIZE, localPlan.packetSize)

        val remotePlan = StreamNetworkCondition.plan(HostAddress(publicHost), vpnActive = false)
        assertTrue(remotePlan.streamingRemotely)
        assertEquals(StreamNetworkCondition.REMOTE_PACKET_SIZE, remotePlan.packetSize)

        val vpnPlan = StreamNetworkCondition.plan(HostAddress("192.168.1.20"), vpnActive = true)
        assertTrue(vpnPlan.streamingRemotely && vpnPlan.vpnDetected)
        assertEquals(StreamNetworkCondition.REMOTE_PACKET_SIZE, vpnPlan.packetSize)

        val actions = listOf(
            StreamRecoveryAction.NONE,
            StreamRecoveryAction.RETRY,
            StreamRecoveryAction.RECONNECT,
            StreamRecoveryAction.PAIR_AGAIN,
            StreamRecoveryAction.REPICK_APPLICATION
        )
        assertEquals(actions.size, actions.map { it.advice }.toSet().size)
        assertTrue(actions.all { it.advice.isNotEmpty() })

        val stages = listOf(
            StreamFailureStage.PAIRING,
            StreamFailureStage.LAUNCH,
            StreamFailureStage.STREAM,
            StreamFailureStage.TEARDOWN,
            StreamFailureStage.APPLICATION_LIST
        )
        val titles = stages.map {
            StreamFailure(it, StreamFailureKind.UNKNOWN, "", StreamRecoveryAction.RETRY).categoryTitle
        }
        assertEquals(stages.size, titles.toSet().size)
        assertTrue(titles.all { it.isNotEmpty() })
    }

    @Test
    fun testButtonFlagsSwapAxesAndEmulatedCombos() {
        val wireFlags = listOf(
            StreamGamepadButton.A to 0x1000,
            StreamGamepadButton.B to 0x2000,
            StreamGamepadButton.X to 0x4000,
            StreamGamepadButton.Y to 0x8000,
            StreamGamepadButton.DPAD_UP to 0x0001,
            StreamGamepadButton.DPAD_DOWN to 0x0002,
            StreamGamepadButton.DPAD_LEFT to 0x0004,
            StreamGamepadButton.DPAD_RIGHT to 0x0008,
            StreamGamepadButton.LEFT_SHOULDER to 0x0100,
            StreamGamepadButton.RIGHT_SHOULDER to 0x0200,
            StreamGamepadButton.MENU to 0x0010,
            StreamGamepadButton.OPTIONS to 0x0020,
            StreamGamepadButton.LEFT_THUMBSTICK_BUTTON to 0x0040,
            StreamGamepadButton.RIGHT_THUMBSTICK_BUTTON to 0x0080,
            StreamGamepadButton.SPECIAL to 0x0400
        )
        for ((button, flag) in wireFlags) {
            assertEquals(flag, StreamGamepadMapping.buttonFlags(setOf(button), swapABXYButtons = false))
        }
        val swapped = mapOf(
            StreamGamepadButton.A to 0x2000,
            StreamGamepadButton.B to 0x1000,
            StreamGamepadButton.X to 0x8000,
            StreamGamepadButton.Y to 0x4000
        )
        for ((button, flag) in wireFlags) {
            assertEquals(swapped[button] ?: flag, StreamGamepadMapping.buttonFlags(setOf(button), swapABXYButtons = true))
        }
        assertEquals(
            0x1000 or 0x8000 or 0x0001 or 0x0010,
            StreamGamepadMapping.buttonFlags(
                setOf(StreamGamepadButton.A, StreamGamepadButton.Y, StreamGamepadButton.DPAD_UP, StreamGamepadButton.MENU),
                swapABXYButtons = false
            )
        )
        assertEquals(0, StreamGamepadMapping.buttonFlags(emptySet(), swapABXYButtons = false))
        assertEquals(0, StreamGamepadMapping.buttonFlags(emptySet(), swapABXYButtons = true))

        assertEquals(
            listOf(32_766.toShort(), (-32_766).toShort(), 0.toShort()),
            listOf(StreamGamepadMapping.axisValue(1f), StreamGamepadMapping.axisValue(-1f), StreamGamepadMapping.axisValue(0f))
        )
        assertEquals(
            listOf(255, 127, 0),
            listOf(StreamGamepadMapping.triggerByte(1f), StreamGamepadMapping.triggerByte(0.5f), StreamGamepadMapping.triggerByte(0f))
        )

        assertEquals(
            setOf(StreamGamepadButton.OPTIONS),
            StreamGamepadMapping.combinedButtons(
                setOf(StreamGamepadButton.MENU, StreamGamepadButton.LEFT_SHOULDER),
                hasPhysicalOptions = false,
                hasPhysicalHome = false
            )
        )
        assertEquals(
            setOf(StreamGamepadButton.SPECIAL),
            StreamGamepadMapping.combinedButtons(
                setOf(StreamGamepadButton.MENU, StreamGamepadButton.RIGHT_SHOULDER),
                hasPhysicalOptions = false,
                hasPhysicalHome = false
            )
        )
        assertEquals(
            setOf(StreamGamepadButton.SPECIAL),
            StreamGamepadMapping.combinedButtons(
                setOf(StreamGamepadButton.MENU, StreamGamepadButton.OPTIONS),
                hasPhysicalOptions = true,
                hasPhysicalHome = false
            )
        )
        val held = setOf(
            StreamGamepadButton.MENU,
            StreamGamepadButton.OPTIONS,
            StreamGamepadButton.LEFT_SHOULDER,
            StreamGamepadButton.RIGHT_SHOULDER
        )
        assertEquals(held, StreamGamepadMapping.combinedButtons(held, hasPhysicalOptions = true, hasPhysicalHome = true))
        assertEquals(
            setOf(StreamGamepadButton.MENU),
            StreamGamepadMapping.combinedButtons(setOf(StreamGamepadButton.MENU), hasPhysicalOptions = false, hasPhysicalHome = false)
        )
    }

    @Test
    fun testDirectionAccumulationRemainderAndZero() {
        val right = StreamMouseMotion()
        assertEquals(StreamIntDelta(20, 0), right.screenDelta(25f, 0f))

        val down = StreamMouseMotion()
        assertEquals(StreamIntDelta(0, -20), down.screenDelta(0f, 25f))

        val sub = StreamMouseMotion()
        assertEquals(
            listOf(0, 0, 1),
            listOf(
                sub.screenDelta(0.5f, 0f).x,
                sub.screenDelta(0.5f, 0f).x,
                sub.screenDelta(0.5f, 0f).x
            )
        )

        val rem = StreamMouseMotion()
        assertEquals(
            listOf(-8, -8, 0, -4),
            listOf(
                rem.screenDelta(0f, 10f).y,
                rem.screenDelta(0f, 10f).y,
                rem.screenDelta(0f, 1f).y,
                rem.screenDelta(0f, 4f).y
            )
        )

        val zero = StreamMouseMotion()
        assertEquals(StreamIntDelta(0, 0), zero.screenDelta(0f, 0f))
    }

    @Test
    fun testLegacyDecodingAndMigration() {
        val legacy = StreamOptions.decodeJson(
            """{"resolution":"r1920x1080","frameRate":60,"bitrateKbps":20000,"codec":"hevc","hdrEnabled":true,"framePacing":false,"customBitrateEnabled":true}"""
        )
        assertEquals(StreamResolution.R1920X1080, legacy.resolution)
        assertEquals(60, legacy.frameRate)
        assertEquals(20_000, legacy.bitrateKbps)
        assertEquals(StreamCodecPreference.HEVC, legacy.codec)
        assertTrue(legacy.hdrEnabled)
        assertFalse(legacy.frameBuffer)
        assertTrue(legacy.customBitrateEnabled)
        assertFalse(legacy.swapABXYButtons)
        assertFalse(legacy.playAudioOnPC)
        assertEquals(StreamMouseTrackingMode.RELATIVE, legacy.mouseTrackingMode)
        assertFalse(legacy.optimizeGameSettings)

        assertTrue(StreamOptions.decodeJson("""{"framePacing":true}""").frameBuffer)
        assertFalse(StreamOptions.decodeJson("""{"framePacing":true,"frameBuffer":false}""").frameBuffer)
        assertEquals(
            StreamMouseTrackingMode.RELATIVE,
            StreamOptions.decodeJson("""{"bluetoothMouseEnabled":false,"absoluteTouchMode":true}""").mouseTrackingMode
        )
        assertEquals(StreamAudioLayout.STEREO, StreamOptions.decodeJson("{}").audioLayout)
    }

    @Test
    fun testDefaultsCustomResolutionAudioAndRoundTrip() {
        val defaults = StreamOptions()
        assertEquals(StreamMouseTrackingMode.RELATIVE, defaults.mouseTrackingMode)
        assertFalse(defaults.swapABXYButtons)
        assertFalse(defaults.playAudioOnPC)
        assertFalse(defaults.optimizeGameSettings)
        assertEquals(StreamAudioLayout.STEREO, defaults.audioLayout)
        assertEquals(
            listOf(2, 6, 8),
            listOf(StreamAudioLayout.STEREO, StreamAudioLayout.SURROUND51, StreamAudioLayout.SURROUND71).map { it.channelCount }
        )
        assertTrue(defaults.playsAudioLocally)
        assertFalse(StreamOptions(playAudioOnPC = true).playsAudioLocally)
        assertFalse(defaults.showPerformanceOverlay)

        val custom = StreamOptions(resolution = StreamResolution.CUSTOM, customWidth = 1600, customHeight = 900)
        assertEquals(listOf(1600, 900), listOf(custom.streamWidth, custom.streamHeight))
        assertTrue(custom.readableValue, custom.readableValue.startsWith("resolution=1600x900;"))

        val configured = StreamOptions(
            swapABXYButtons = true,
            playAudioOnPC = true,
            mouseTrackingMode = StreamMouseTrackingMode.ABSOLUTE,
            optimizeGameSettings = true
        )
        assertTrue(
            configured.readableValue,
            configured.readableValue.endsWith(
                "swapABXY=true;audioOnPC=true;mouseTracking=absolute;optimizeGameSettings=true;audioLayout=stereo;statsOverlay=false"
            )
        )
        assertEquals(configured, StreamOptions.decodeJson(configured.encodeJson()))

        val updated = configured.copy(showPerformanceOverlay = true, audioLayout = StreamAudioLayout.SURROUND51)
        val decoded = StreamOptions.decodeJson(updated.encodeJson())
        assertTrue(decoded.showPerformanceOverlay)
        assertEquals(StreamAudioLayout.SURROUND51, decoded.audioLayout)
    }

    @Test
    fun testScrollAccumulationDirectionsWholeAndCancellation() {
        val pos = StreamScrollAccumulator()
        assertEquals(listOf(0, 0, 1, 0, 1), listOf(0.5f, 0.25f, 0.5f, 0.5f, 0.25f).map { pos.clicks(it) })

        val neg = StreamScrollAccumulator()
        assertEquals(listOf(0, -1, -1), listOf(-0.75f, -0.75f, -0.5f).map { neg.clicks(it) })

        val whole = StreamScrollAccumulator()
        assertEquals(listOf(3, -2), listOf(3.0f, -2.0f).map { whole.clicks(it) })

        val cancel = StreamScrollAccumulator()
        assertEquals(listOf(0, 0, 1), listOf(0.75f, -0.75f, 1.0f).map { cancel.clicks(it) })
    }

    @Test
    fun testMoonlightStreamSettingsDefaultsAndNormalization() {
        val defaults = MoonlightStreamSettings()
        assertEquals(2560, defaults.width)
        assertEquals(1440, defaults.height)
        assertEquals(90, defaults.fps)
        assertEquals(40_000, defaults.bitrateKbps)
        assertEquals(StreamResolutionPreset.P1440, defaults.resolutionPreset)
        assertEquals(StreamFramePacing.SMOOTHNESS, defaults.framePacing)
        assertEquals(StreamAudioChannels.STEREO, defaults.audioChannels)

        val h264Hdr = MoonlightStreamSettings(
            width = 1921,
            height = 1081,
            fps = 144,
            codecPreference = MoonlightCodecPreference.H264,
            enableHdr = true,
            audioChannels = StreamAudioChannels.SURROUND_7_1,
            enableSurroundAudio = false
        ).normalize()
        assertFalse(h264Hdr.enableHdr)
        assertTrue(h264Hdr.enableSurroundAudio)
        assertEquals(1920, h264Hdr.width)
        assertEquals(1080, h264Hdr.height)
        assertEquals(120, h264Hdr.fps)

        val noHdrHost = StreamHostCapabilities(0x01)
        val gated = MoonlightStreamSettings(
            codecPreference = MoonlightCodecPreference.AV1,
            enableHdr = true
        ).normalize(noHdrHost)
        assertEquals(MoonlightCodecPreference.HEVC, gated.codecPreference)
        assertFalse(gated.enableHdr)

        val autoHdrFormats = SunshineHttpClient.resolveSupportedVideoFormats(
            MoonlightStreamSettings(codecPreference = MoonlightCodecPreference.AUTO, enableHdr = true)
        )
        assertTrue((autoHdrFormats and NativeMoonlightClient.VIDEO_FORMAT_H265_MAIN10) != 0)
        assertTrue((autoHdrFormats and NativeMoonlightClient.VIDEO_FORMAT_AV1_MAIN10) != 0)
    }

    @Test
    fun testStreamVideoDecoderStateMachineSurfaceGatingIdrAndFirstFrame() {
        val state = StreamVideoDecoderState()
        assertEquals(
            StreamVideoDecoderState.ConfigureAction.DEFER_UNTIL_SURFACE,
            state.onConfigureStream(NativeMoonlightClient.VIDEO_FORMAT_H265, 2560, 1440, 90, hdrEnabled = false)
        )
        assertEquals(StreamVideoDecoderState.SubmitDecision.DROP_AWAITING_SURFACE, state.onSubmitFrame(isIdr = false))
        assertEquals(1L, state.droppedFrames)

        assertEquals(
            StreamVideoDecoderState.SurfaceBindAction.START_CODEC_AND_REQUEST_IDR,
            state.onBindSurface(hadPreviousSurface = false)
        )
        state.onCodecStarted()

        assertEquals(StreamVideoDecoderState.SubmitDecision.REQUEST_IDR, state.onSubmitFrame(isIdr = false))
        assertEquals(StreamVideoDecoderState.SubmitDecision.DECODE, state.onSubmitFrame(isIdr = true))
        val firstRender = state.onFrameRendered()
        assertTrue(firstRender.isFirstFrame)
        assertEquals(1L, firstRender.renderedFrames)
        val secondRender = state.onFrameRendered()
        assertFalse(secondRender.isFirstFrame)
        assertEquals(2L, secondRender.renderedFrames)

        assertEquals(StreamVideoDecoderState.ErrorRecoveryAction.REQUEST_IDR, state.onCodecError())
        assertEquals(StreamVideoDecoderState.ErrorRecoveryAction.REQUEST_IDR, state.onCodecError())
        assertEquals(StreamVideoDecoderState.ErrorRecoveryAction.REBUILD_AND_REQUEST_IDR, state.onCodecError())

        assertTrue(state.onHdrModeChanged(true))
        assertTrue(state.awaitingKeyframe)

        val hdrBuf = StreamVideoDecoder.encodeHdrStaticInfo(
            NativeHdrMetadata(
                displayPrimariesX = intArrayOf(34000, 13250, 7500),
                displayPrimariesY = intArrayOf(16000, 34500, 3000),
                whitePointX = 15635,
                whitePointY = 16450,
                maxDisplayLuminance = 1000,
                minDisplayLuminance = 50,
                maxContentLightLevel = 1000,
                maxFrameAverageLightLevel = 400
            )
        )
        assertEquals(25, hdrBuf.size)
        assertEquals(0.toByte(), hdrBuf[0])
    }

    @Test
    fun testStreamAudioRingBufferPrimeTrimAndHostMute() {
        val ring = StreamAudioRingBuffer()
        ring.configure(sampleRate = 48_000, channels = 2)
        val chunk5ms = ShortArray(240 * 2) { 1000 }
        val dst = ShortArray(240 * 2)

        repeat(3) { ring.write(chunk5ms) }
        assertTrue(ring.stats().priming)
        assertEquals(0, ring.read(dst, 240))

        ring.write(chunk5ms)
        assertFalse(ring.stats().priming)
        assertEquals(240, ring.read(dst, 240))
        assertEquals(1000.toShort(), dst[0])

        repeat(10) { ring.write(chunk5ms) }
        val statsAfterBurst = ring.stats()
        assertTrue(statsAfterBurst.trimmedFrames > 0L)
        assertEquals(30.0, statsAfterBurst.bufferedMilliseconds, 0.01)

        val audioOut = StreamAudioOutput()
        audioOut.configure(sampleRate = 48_000, channels = 2, samplesPerFrame = 240, playAudioOnHost = true)
        assertTrue(audioOut.isMutedForHostPlayback)
        audioOut.enqueuePcm16(chunk5ms)
        assertEquals(0.0, audioOut.stats().bufferedMilliseconds, 0.001)
        audioOut.release()
    }
}
