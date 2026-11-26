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

    const val BUTTON_ACTION_PRESS: Byte = 0x07
    const val BUTTON_ACTION_RELEASE: Byte = 0x08
    const val BUTTON_LEFT: Int = 0x01
    const val BUTTON_MIDDLE: Int = 0x02
    const val BUTTON_RIGHT: Int = 0x03

    const val KEY_ACTION_DOWN: Byte = 0x03
    const val KEY_ACTION_UP: Byte = 0x04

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
    external fun nativeGenerateClientIdentityJson(): String
    external fun nativeAes128Ecb(key: ByteArray, input: ByteArray, encrypt: Boolean): ByteArray?
    external fun nativeSignSha256Rsa(keyPem: String, data: ByteArray): ByteArray?
    external fun nativeVerifySha256Rsa(certPem: String, data: ByteArray, signature: ByteArray): Boolean
}
