package com.xiongzhipeng.enchron.nativemedia

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class NativeClientIdentity(
    val ok: Boolean = false,
    val certPem: String = "",
    val keyPem: String = "",
    val signatureHex: String = ""
)

data class NativeRttInfo(
    val available: Boolean,
    val rttMs: Int,
    val varianceMs: Int
)

data class NativeHdrMetadata(
    val displayPrimariesX: IntArray,
    val displayPrimariesY: IntArray,
    val whitePointX: Int,
    val whitePointY: Int,
    val maxDisplayLuminance: Int,
    val minDisplayLuminance: Int,
    val maxContentLightLevel: Int,
    val maxFrameAverageLightLevel: Int
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NativeHdrMetadata) return false
        return displayPrimariesX.contentEquals(other.displayPrimariesX) &&
            displayPrimariesY.contentEquals(other.displayPrimariesY) &&
            whitePointX == other.whitePointX &&
            whitePointY == other.whitePointY &&
            maxDisplayLuminance == other.maxDisplayLuminance &&
            minDisplayLuminance == other.minDisplayLuminance &&
            maxContentLightLevel == other.maxContentLightLevel &&
            maxFrameAverageLightLevel == other.maxFrameAverageLightLevel
    }

    override fun hashCode(): Int {
        var result = displayPrimariesX.contentHashCode()
        result = 31 * result + displayPrimariesY.contentHashCode()
        result = 31 * result + whitePointX
        result = 31 * result + whitePointY
        result = 31 * result + maxDisplayLuminance
        result = 31 * result + minDisplayLuminance
        result = 31 * result + maxContentLightLevel
        result = 31 * result + maxFrameAverageLightLevel
        return result
    }
}

interface NativeMoonlightCallbacks {
    fun onVideoSetup(videoFormat: Int, width: Int, height: Int, redrawRate: Int)
    fun onVideoFrame(data: ByteArray, frameType: Int, ptsUs: Long, rtpTimestamp: Long): Int
    fun onAudioInit(sampleRate: Int, channels: Int, samplesPerFrame: Int)
    fun onAudioSamples(pcm: ShortArray)
    fun onStageStarting(stage: Int, stageName: String)
    fun onStageComplete(stage: Int, stageName: String)
    fun onStageFailed(stage: Int, stageName: String, errorCode: Int)
    fun onConnectionStarted()
    fun onConnectionTerminated(errorCode: Int)
    fun onRumble(controllerNumber: Int, lowFreqMotor: Int, highFreqMotor: Int)
    fun onSetHdrMode(enabled: Boolean)
    fun onConnectionStatusUpdate(connectionStatus: Int) {}
    fun onRumbleTriggers(controllerNumber: Int, leftTriggerMotor: Int, rightTriggerMotor: Int) {}
    fun onSetMotionEventState(controllerNumber: Int, motionType: Int, reportRateHz: Int) {}
    fun onSetControllerLed(controllerNumber: Int, r: Int, g: Int, b: Int) {}
}

object NativeMoonlightClient {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    const val DR_OK: Int = 0
    const val DR_NEED_IDR: Int = -1
    const val FRAME_TYPE_PFRAME: Int = 0
    const val FRAME_TYPE_IDR: Int = 1

    const val VIDEO_FORMAT_H264: Int = 0x0001
    const val VIDEO_FORMAT_H265: Int = 0x0100
    const val VIDEO_FORMAT_H265_MAIN10: Int = 0x0200
    const val VIDEO_FORMAT_AV1_MAIN8: Int = 0x1000
    const val VIDEO_FORMAT_AV1_MAIN10: Int = 0x2000

    const val AUDIO_CONFIGURATION_STEREO: Int = (0x3 shl 16) or (2 shl 8) or 0xCA
    const val AUDIO_CONFIGURATION_51_SURROUND: Int = (0x3F shl 16) or (6 shl 8) or 0xCA
    const val AUDIO_CONFIGURATION_71_SURROUND: Int = (0x63F shl 16) or (8 shl 8) or 0xCA

    const val COLORSPACE_REC_709: Int = 1
    const val COLORSPACE_REC_2020: Int = 2
    const val COLOR_RANGE_LIMITED: Int = 0
    const val COLOR_RANGE_FULL: Int = 1

    const val CONN_STATUS_OKAY: Int = 0
    const val CONN_STATUS_POOR: Int = 1

    const val STREAMING_REMOTELY_NO: Int = 0
    const val STREAMING_REMOTELY_YES: Int = 1
    const val STREAMING_REMOTELY_AUTO: Int = 2

    const val BUTTON_ACTION_PRESS: Byte = 0x07
    const val BUTTON_ACTION_RELEASE: Byte = 0x08
    const val BUTTON_LEFT: Int = 0x01
    const val BUTTON_MIDDLE: Int = 0x02
    const val BUTTON_RIGHT: Int = 0x03
    const val BUTTON_X1: Int = 0x04
    const val BUTTON_X2: Int = 0x05

    const val KEY_ACTION_DOWN: Byte = 0x03
    const val KEY_ACTION_UP: Byte = 0x04
    const val MODIFIER_SHIFT: Byte = 0x01
    const val MODIFIER_CTRL: Byte = 0x02
    const val MODIFIER_ALT: Byte = 0x04
    const val MODIFIER_META: Byte = 0x08
    const val MODIFIER_EXTENDED: Byte = 0x10

    fun generateClientIdentity(): NativeClientIdentity {
        NativeMediaRuntime.ensureLoaded()
        val raw = NativeMoonlightBridge.nativeGenerateClientIdentityJson()
        return json.decodeFromString(NativeClientIdentity.serializer(), raw)
    }

    fun aes128EcbEncrypt(key: ByteArray, input: ByteArray): ByteArray? {
        NativeMediaRuntime.ensureLoaded()
        return NativeMoonlightBridge.nativeAes128Ecb(key, input, true)
    }

    fun aes128EcbDecrypt(key: ByteArray, input: ByteArray): ByteArray? {
        NativeMediaRuntime.ensureLoaded()
        return NativeMoonlightBridge.nativeAes128Ecb(key, input, false)
    }

    fun signSha256Rsa(keyPem: String, data: ByteArray): ByteArray? {
        NativeMediaRuntime.ensureLoaded()
        return NativeMoonlightBridge.nativeSignSha256Rsa(keyPem, data)
    }

    fun verifySha256Rsa(certPem: String, data: ByteArray, signature: ByteArray): Boolean {
        NativeMediaRuntime.ensureLoaded()
        return NativeMoonlightBridge.nativeVerifySha256Rsa(certPem, data, signature)
    }

    fun startConnection(
        address: String,
        appVersion: String,
        gfeVersion: String?,
        rtspUrl: String?,
        serverCodecModeSupport: Int,
        width: Int,
        height: Int,
        fps: Int,
        bitrateKbps: Int,
        packetSize: Int = 1024,
        streamingRemotely: Int = 2,
        audioConfiguration: Int = AUDIO_CONFIGURATION_STEREO,
        supportedVideoFormats: Int = VIDEO_FORMAT_H265 or VIDEO_FORMAT_H264,
        colorSpace: Int = COLORSPACE_REC_709,
        colorRange: Int = COLOR_RANGE_LIMITED,
        riAesKey: ByteArray,
        riAesIv: ByteArray,
        callbacks: NativeMoonlightCallbacks
    ): Int {
        NativeMediaRuntime.ensureLoaded()
        return NativeMoonlightBridge.nativeStartConnection(
            address,
            appVersion,
            gfeVersion,
            rtspUrl,
            serverCodecModeSupport,
            width,
            height,
            fps,
            bitrateKbps,
            packetSize,
            streamingRemotely,
            audioConfiguration,
            supportedVideoFormats,
            colorSpace,
            colorRange,
            riAesKey,
            riAesIv,
            callbacks
        )
    }

    fun stopConnection() {
        NativeMediaRuntime.ensureLoaded()
        NativeMoonlightBridge.nativeStopConnection()
    }

    fun interruptConnection() {
        NativeMediaRuntime.ensureLoaded()
        NativeMoonlightBridge.nativeInterruptConnection()
    }

    fun sendMouseMove(dx: Short, dy: Short): Int = NativeMoonlightBridge.nativeSendMouseMove(dx, dy)
    fun sendMousePosition(x: Short, y: Short, refWidth: Short, refHeight: Short): Int =
        NativeMoonlightBridge.nativeSendMousePosition(x, y, refWidth, refHeight)

    fun sendMouseButton(action: Byte, button: Int): Int = NativeMoonlightBridge.nativeSendMouseButton(action, button)
    fun sendScroll(clicks: Byte): Int = NativeMoonlightBridge.nativeSendScroll(clicks)
    fun sendKeyboardEvent(keyCode: Short, action: Byte, modifiers: Byte): Int =
        NativeMoonlightBridge.nativeSendKeyboardEvent(keyCode, action, modifiers)

    fun sendUtf8Text(text: String): Int = NativeMoonlightBridge.nativeSendUtf8Text(text)
    fun sendMultiControllerEvent(
        controllerNumber: Short,
        activeGamepadMask: Short,
        buttonFlags: Int,
        leftTrigger: Byte,
        rightTrigger: Byte,
        leftStickX: Short,
        leftStickY: Short,
        rightStickX: Short,
        rightStickY: Short
    ): Int = NativeMoonlightBridge.nativeSendMultiControllerEvent(
        controllerNumber,
        activeGamepadMask,
        buttonFlags,
        leftTrigger,
        rightTrigger,
        leftStickX,
        leftStickY,
        rightStickX,
        rightStickY
    )

    fun sendControllerArrival(
        controllerNumber: Byte,
        activeGamepadMask: Short,
        type: Byte,
        supportedButtonFlags: Int,
        capabilities: Short
    ): Int = NativeMoonlightBridge.nativeSendControllerArrival(
        controllerNumber,
        activeGamepadMask,
        type,
        supportedButtonFlags,
        capabilities
    )

    fun estimatedRttInfo(): NativeRttInfo {
        val arr = NativeMoonlightBridge.nativeGetEstimatedRttInfo()
        return NativeRttInfo(
            available = arr.getOrElse(0) { 0 } == 1,
            rttMs = arr.getOrElse(1) { 0 },
            varianceMs = arr.getOrElse(2) { 0 }
        )
    }

    fun requestIdrFrame() {
        NativeMediaRuntime.ensureLoaded()
        NativeMoonlightBridge.nativeRequestIdrFrame()
    }

    fun launchUrlQueryParameters(): String {
        return runCatching {
            NativeMediaRuntime.ensureLoaded()
            NativeMoonlightBridge.nativeGetLaunchUrlQueryParameters()
        }.getOrDefault("&corever=1")
    }

    fun findExternalAddressIp4(
        stunServer: String = "stun.moonlight-stream.org",
        stunPort: Int = 3478
    ): String? {
        NativeMediaRuntime.ensureLoaded()
        return NativeMoonlightBridge.nativeFindExternalAddressIp4(stunServer, stunPort)
    }

    fun hdrMetadata(): NativeHdrMetadata? {
        NativeMediaRuntime.ensureLoaded()
        val arr = NativeMoonlightBridge.nativeGetHdrMetadata() ?: return null
        if (arr.size < 12) return null
        return NativeHdrMetadata(
            displayPrimariesX = intArrayOf(arr[0], arr[2], arr[4]),
            displayPrimariesY = intArrayOf(arr[1], arr[3], arr[5]),
            whitePointX = arr[6],
            whitePointY = arr[7],
            maxDisplayLuminance = arr[8],
            minDisplayLuminance = arr[9],
            maxContentLightLevel = arr[10],
            maxFrameAverageLightLevel = arr[11]
        )
    }

    fun sendHighResScroll(scrollAmount: Short): Int =
        NativeMoonlightBridge.nativeSendHighResScroll(scrollAmount)

    fun sendHighResHScroll(scrollAmount: Short): Int =
        NativeMoonlightBridge.nativeSendHighResHScroll(scrollAmount)

    fun sendKeyboardEvent2(keyCode: Short, action: Byte, modifiers: Byte, flags: Byte): Int =
        NativeMoonlightBridge.nativeSendKeyboardEvent2(keyCode, action, modifiers, flags)

    fun sendControllerTouch(
        controllerNumber: Byte,
        eventType: Byte,
        pointerId: Int,
        x: Float,
        y: Float,
        pressure: Float
    ): Int = NativeMoonlightBridge.nativeSendControllerTouch(
        controllerNumber,
        eventType,
        pointerId,
        x,
        y,
        pressure
    )

    fun sendControllerMotion(
        controllerNumber: Byte,
        motionType: Byte,
        x: Float,
        y: Float,
        z: Float
    ): Int = NativeMoonlightBridge.nativeSendControllerMotion(
        controllerNumber,
        motionType,
        x,
        y,
        z
    )

    fun sendControllerBattery(
        controllerNumber: Byte,
        batteryState: Byte,
        batteryPercentage: Byte
    ): Int = NativeMoonlightBridge.nativeSendControllerBattery(
        controllerNumber,
        batteryState,
        batteryPercentage
    )

    fun portFlagsFromStage(stage: Int): Int {
        NativeMediaRuntime.ensureLoaded()
        return NativeMoonlightBridge.nativeGetPortFlagsFromStage(stage)
    }
}

internal object NativeMoonlightBridge {
    external fun nativeStartConnection(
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
    ): Int

    external fun nativeStopConnection()
    external fun nativeInterruptConnection()
    external fun nativeSendMouseMove(dx: Short, dy: Short): Int
    external fun nativeSendMousePosition(x: Short, y: Short, refWidth: Short, refHeight: Short): Int
    external fun nativeSendMouseButton(action: Byte, button: Int): Int
    external fun nativeSendScroll(scrollClicks: Byte): Int
    external fun nativeSendKeyboardEvent(keyCode: Short, keyAction: Byte, modifiers: Byte): Int
    external fun nativeSendUtf8Text(text: String): Int
    external fun nativeSendMultiControllerEvent(
        controllerNumber: Short,
        activeGamepadMask: Short,
        buttonFlags: Int,
        leftTrigger: Byte,
        rightTrigger: Byte,
        leftStickX: Short,
        leftStickY: Short,
        rightStickX: Short,
        rightStickY: Short
    ): Int

    external fun nativeSendControllerArrival(
        controllerNumber: Byte,
        activeGamepadMask: Short,
        type: Byte,
        supportedButtonFlags: Int,
        capabilities: Short
    ): Int

    external fun nativeGetEstimatedRttInfo(): IntArray
    external fun nativeRequestIdrFrame()
    external fun nativeGetLaunchUrlQueryParameters(): String
    external fun nativeFindExternalAddressIp4(stunServer: String, stunPort: Int): String?
    external fun nativeGetHdrMetadata(): IntArray?
    external fun nativeSendHighResScroll(scrollAmount: Short): Int
    external fun nativeSendHighResHScroll(scrollAmount: Short): Int
    external fun nativeSendKeyboardEvent2(keyCode: Short, keyAction: Byte, modifiers: Byte, flags: Byte): Int
    external fun nativeSendControllerTouch(
        controllerNumber: Byte,
        eventType: Byte,
        pointerId: Int,
        x: Float,
        y: Float,
        pressure: Float
    ): Int

    external fun nativeSendControllerMotion(
        controllerNumber: Byte,
        motionType: Byte,
        x: Float,
        y: Float,
        z: Float
    ): Int

    external fun nativeSendControllerBattery(
        controllerNumber: Byte,
        batteryState: Byte,
        batteryPercentage: Byte
    ): Int

    external fun nativeGetPortFlagsFromStage(stage: Int): Int
    external fun nativeGenerateClientIdentityJson(): String
    external fun nativeAes128Ecb(key: ByteArray, input: ByteArray, encrypt: Boolean): ByteArray?
    external fun nativeSignSha256Rsa(keyPem: String, data: ByteArray): ByteArray?
    external fun nativeVerifySha256Rsa(certPem: String, data: ByteArray, signature: ByteArray): Boolean
}
