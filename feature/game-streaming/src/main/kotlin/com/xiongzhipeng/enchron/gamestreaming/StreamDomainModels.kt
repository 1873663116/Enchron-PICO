package com.xiongzhipeng.enchron.gamestreaming

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class HostAddress(
    val host: String,
    val portBase: Int = DEFAULT_PORT_BASE
) {
    val cleanHost: String
        get() = host.trim().removePrefix("[").removeSuffix("]").substringBefore('%')

    val urlSafeHost: String
        get() = if (cleanHost.contains(':')) "[$cleanHost]" else cleanHost

    val displayString: String
        get() = if (portBase == DEFAULT_PORT_BASE) cleanHost else "$urlSafeHost:$portBase"

    val httpPort: Int
        get() = portBase

    val httpsPort: Int
        get() = (portBase - 5).coerceIn(1, 65535)

    val rtspPort: Int
        get() = (portBase + 21).coerceIn(1, 65535)

    val portOffset: Int
        get() = portBase - DEFAULT_PORT_BASE

    companion object {
        const val DEFAULT_PORT_BASE: Int = 47989

        fun parse(input: String): HostAddress? {
            val trimmed = input.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.startsWith("[")) {
                val closing = trimmed.indexOf(']')
                if (closing <= 1) return null
                val innerHost = trimmed.substring(1, closing).substringBefore('%').trim()
                if (innerHost.isEmpty()) return null
                val remainder = trimmed.substring(closing + 1)
                return when {
                    remainder.isEmpty() -> HostAddress(host = innerHost)
                    remainder.startsWith(":") -> {
                        val port = remainder.substring(1).toIntOrNull() ?: return null
                        if (port !in 1..65535) return null
                        HostAddress(host = innerHost, portBase = port)
                    }
                    else -> null
                }
            }
            val colonCount = trimmed.count { it == ':' }
            return when {
                colonCount == 0 -> HostAddress(host = trimmed.substringBefore('%'))
                colonCount == 1 -> {
                    val idx = trimmed.indexOf(':')
                    val h = trimmed.substring(0, idx).trim()
                    if (h.isEmpty()) return null
                    val port = trimmed.substring(idx + 1).toIntOrNull() ?: return null
                    if (port !in 1..65535) return null
                    HostAddress(host = h, portBase = port)
                }
                else -> {
                    val clean = trimmed.substringBefore('%')
                    if (clean.isEmpty()) null else HostAddress(host = clean)
                }
            }
        }
    }
}

object StreamAddressPlan {
    fun candidates(
        primary: HostAddress,
        local: HostAddress?,
        alternates: List<HostAddress>?,
        external: HostAddress?
    ): List<HostAddress> {
        val seen = LinkedHashSet<HostAddress>()
        val seeds = buildList {
            if (local != null) add(local)
            add(primary)
            if (alternates != null) addAll(alternates)
            if (external != null) add(external)
        }
        val ordered = mutableListOf<HostAddress>()
        for (address in seeds) {
            if (seen.add(address)) {
                ordered.add(address)
            }
        }
        return ordered
    }
}

data class StreamHostCapabilities(
    val serverCodecModeSupport: Int
) {
    val declaresHevc: Boolean
        get() = (serverCodecModeSupport and 0x01) != 0

    val declaresHdr: Boolean
        get() = (serverCodecModeSupport and 0x02) != 0

    val declaresAv1: Boolean
        get() = (serverCodecModeSupport and 0x04) != 0

    val hasAnyDeclaration: Boolean
        get() = declaresHevc || declaresHdr || declaresAv1
}

enum class StreamResolution(
    val wireValue: String,
    val width: Int,
    val height: Int
) {
    R1280X720("r1280x720", 1280, 720),
    R1920X1080("r1920x1080", 1920, 1080),
    R2560X1440("r2560x1440", 2560, 1440),
    R3360X1440("r3360x1440", 3360, 1440),
    R5120X1440("r5120x1440", 5120, 1440),
    R3840X2160("r3840x2160", 3840, 2160),
    CUSTOM("custom", 2560, 1440);

    val displayValue: String
        get() = "${width}x${height}"

    val pixelCount: Int
        get() = if (this == CUSTOM) MAXIMUM_PIXEL_COUNT else width * height

    fun fits(pixelBudget: Int): Boolean = pixelCount <= pixelBudget

    companion object {
        val CUSTOM_WIDTH_RANGE: IntRange = 320..7680
        val CUSTOM_HEIGHT_RANGE: IntRange = 240..4320
        const val MAXIMUM_PIXEL_COUNT: Int = 7680 * 4320

        fun parsed(raw: String): StreamResolution? {
            entries.firstOrNull { it.wireValue == raw }?.let { return it }
            entries.firstOrNull { it != CUSTOM && it.displayValue == raw }?.let { return it }
            val parts = raw.split("x")
            if (parts.size == 2 && parts[0].toIntOrNull() != null && parts[1].toIntOrNull() != null) {
                return CUSTOM
            }
            return null
        }

        fun isCustomDimensionsValid(width: Int, height: Int): Boolean {
            if (width !in CUSTOM_WIDTH_RANGE || height !in CUSTOM_HEIGHT_RANGE) return false
            return width.toLong() * height.toLong() <= MAXIMUM_PIXEL_COUNT.toLong()
        }
    }
}

enum class StreamCodecPreference(val wireValue: String) {
    AUTO("auto"),
    HEVC("hevc"),
    H264("h264"),
    AV1("av1");

    companion object {
        fun fromWire(raw: String?): StreamCodecPreference? =
            entries.firstOrNull { it.wireValue.equals(raw, ignoreCase = true) }
    }
}

enum class StreamMouseTrackingMode(val wireValue: String) {
    RELATIVE("relative"),
    ABSOLUTE("absolute");

    companion object {
        fun fromWire(raw: String?): StreamMouseTrackingMode? =
            entries.firstOrNull { it.wireValue.equals(raw, ignoreCase = true) }
    }
}

enum class StreamAudioLayout(
    val wireValue: String,
    val channelCount: Int
) {
    STEREO("stereo", 2),
    SURROUND51("surround51", 6),
    SURROUND71("surround71", 8);

    val readableValue: String
        get() = wireValue

    companion object {
        fun fromWire(raw: String?): StreamAudioLayout? =
            entries.firstOrNull { it.wireValue.equals(raw, ignoreCase = true) }
    }
}

data class StreamOptions(
    val resolution: StreamResolution = StreamResolution.R2560X1440,
    val customWidth: Int = 2560,
    val customHeight: Int = 1440,
    val frameRate: Int = 90,
    val bitrateKbps: Int = 40_000,
    val codec: StreamCodecPreference = StreamCodecPreference.AUTO,
    val hdrEnabled: Boolean = false,
    val frameBuffer: Boolean = false,
    val customBitrateEnabled: Boolean = false,
    val swapABXYButtons: Boolean = false,
    val playAudioOnPC: Boolean = false,
    val mouseTrackingMode: StreamMouseTrackingMode = StreamMouseTrackingMode.RELATIVE,
    val optimizeGameSettings: Boolean = false,
    val audioLayout: StreamAudioLayout = StreamAudioLayout.STEREO,
    val showPerformanceOverlay: Boolean = false
) {
    val streamWidth: Int
        get() = if (resolution == StreamResolution.CUSTOM) customWidth else resolution.width

    val streamHeight: Int
        get() = if (resolution == StreamResolution.CUSTOM) customHeight else resolution.height

    val playsAudioLocally: Boolean
        get() = !playAudioOnPC

    val readableValue: String
        get() = listOf(
            "resolution=${streamWidth}x${streamHeight}",
            "fps=$frameRate",
            "bitrate=$bitrateKbps",
            "codec=${codec.wireValue}",
            "hdr=$hdrEnabled",
            "frameBuffer=$frameBuffer",
            "customBitrate=$customBitrateEnabled",
            "swapABXY=$swapABXYButtons",
            "audioOnPC=$playAudioOnPC",
            "mouseTracking=${mouseTrackingMode.wireValue}",
            "optimizeGameSettings=$optimizeGameSettings",
            "audioLayout=${audioLayout.readableValue}",
            "statsOverlay=$showPerformanceOverlay"
        ).joinToString(";")

    fun normalized(): StreamOptions {
        val resolvedHdr = if (codec == StreamCodecPreference.H264) false else hdrEnabled
        val clampedBitrate = if (customBitrateEnabled) {
            bitrateKbps.coerceIn(CUSTOM_BITRATE_KBPS_RANGE.first, CUSTOM_BITRATE_KBPS_RANGE.last)
        } else {
            nearestLadderMbps(bitrateKbps) * 1000
        }
        val clampedWidth = customWidth.coerceIn(
            StreamResolution.CUSTOM_WIDTH_RANGE.first,
            StreamResolution.CUSTOM_WIDTH_RANGE.last
        )
        var clampedHeight = customHeight.coerceIn(
            StreamResolution.CUSTOM_HEIGHT_RANGE.first,
            StreamResolution.CUSTOM_HEIGHT_RANGE.last
        )
        if (clampedWidth.toLong() * clampedHeight.toLong() > StreamResolution.MAXIMUM_PIXEL_COUNT.toLong()) {
            clampedHeight = maxOf(
                StreamResolution.CUSTOM_HEIGHT_RANGE.first,
                StreamResolution.MAXIMUM_PIXEL_COUNT / maxOf(clampedWidth, 1)
            )
        }
        return copy(
            hdrEnabled = resolvedHdr,
            bitrateKbps = clampedBitrate,
            customWidth = clampedWidth,
            customHeight = clampedHeight
        )
    }

    fun suggestedBitrateKbps(): Int {
        val frameRateFactor = (if (frameRate <= 60) frameRate.toDouble() else sqrt(frameRate.toDouble() / 60.0) * 60.0) / 30.0
        val resolutionFactor = resolutionFactor(streamWidth * streamHeight)
        return minOf((resolutionFactor * frameRateFactor).roundToInt() * 1000, 200_000)
    }

    fun encodeJson(): String {
        val obj = buildJsonObject {
            put("resolution", resolution.wireValue)
            put("customWidth", customWidth)
            put("customHeight", customHeight)
            put("frameRate", frameRate)
            put("bitrateKbps", bitrateKbps)
            put("codec", codec.wireValue)
            put("hdrEnabled", hdrEnabled)
            put("frameBuffer", frameBuffer)
            put("customBitrateEnabled", customBitrateEnabled)
            put("swapABXYButtons", swapABXYButtons)
            put("playAudioOnPC", playAudioOnPC)
            put("mouseTrackingMode", mouseTrackingMode.wireValue)
            put("optimizeGameSettings", optimizeGameSettings)
            put("audioLayout", audioLayout.wireValue)
            put("showPerformanceOverlay", showPerformanceOverlay)
        }
        return obj.toString()
    }

    companion object {
        val DEFAULT_FRAME_RATES: List<Int> = listOf(30, 60, 90, 120)
        val BITRATE_LADDER_MBPS: List<Int> = listOf(
            5, 8, 10, 12, 15, 18, 20, 25, 30, 35, 40, 50, 60, 70, 80, 100, 120, 150, 200
        )
        val BITRATE_RANGE_MBPS: IntRange = 5..200
        val CUSTOM_BITRATE_KBPS_RANGE: IntRange = 1_000..500_000
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        fun nearestLadderMbps(kbps: Int): Int {
            val target = kbps.toDouble() / 1000.0
            return BITRATE_LADDER_MBPS.minByOrNull { abs(it.toDouble() - target) } ?: BITRATE_LADDER_MBPS[1]
        }

        private fun resolutionFactor(pixels: Int): Double {
            val table = listOf(
                (640 * 360) to 1.0,
                (854 * 480) to 2.0,
                (1280 * 720) to 5.0,
                (1920 * 1080) to 10.0,
                (2560 * 1440) to 20.0,
                (3840 * 2160) to 40.0
            )
            if (pixels <= table.first().first) return table.first().second
            for (i in 1 until table.size) {
                if (pixels < table[i].first) {
                    val low = table[i - 1]
                    val high = table[i]
                    val ratio = (pixels - low.first).toDouble() / (high.first - low.first).toDouble()
                    return ratio * (high.second - low.second) + low.second
                }
            }
            return table.last().second
        }

        fun decodeJson(raw: String): StreamOptions {
            val obj = json.parseToJsonElement(raw).jsonObject
            return decodeJsonObject(obj)
        }

        fun decodeJsonObject(obj: JsonObject): StreamOptions {
            val resolution = obj["resolution"]?.jsonPrimitive?.contentOrNull?.let { StreamResolution.parsed(it) }
                ?: StreamResolution.R2560X1440
            val customWidth = obj.intOrNull("customWidth") ?: 2560
            val customHeight = obj.intOrNull("customHeight") ?: 1440
            val frameRate = obj.intOrNull("frameRate") ?: 90
            val bitrateKbps = obj.intOrNull("bitrateKbps") ?: 40_000
            val codec = StreamCodecPreference.fromWire(obj["codec"]?.jsonPrimitive?.contentOrNull)
                ?: StreamCodecPreference.AUTO
            val hdrEnabled = obj.strictBooleanOrNull("hdrEnabled") ?: false
            val frameBuffer = obj.strictBooleanOrNull("frameBuffer")
                ?: obj.strictBooleanOrNull("framePacing")
                ?: false
            val customBitrateEnabled = obj.strictBooleanOrNull("customBitrateEnabled") ?: false
            val swapABXYButtons = obj.strictBooleanOrNull("swapABXYButtons") ?: false
            val playAudioOnPC = obj.strictBooleanOrNull("playAudioOnPC") ?: false
            val mouseTrackingMode = StreamMouseTrackingMode.fromWire(obj["mouseTrackingMode"]?.jsonPrimitive?.contentOrNull)
                ?: StreamMouseTrackingMode.RELATIVE
            val optimizeGameSettings = obj.strictBooleanOrNull("optimizeGameSettings") ?: false
            val audioLayout = StreamAudioLayout.fromWire(obj["audioLayout"]?.jsonPrimitive?.contentOrNull)
                ?: StreamAudioLayout.STEREO
            val showPerformanceOverlay = obj.strictBooleanOrNull("showPerformanceOverlay") ?: false
            return StreamOptions(
                resolution = resolution,
                customWidth = customWidth,
                customHeight = customHeight,
                frameRate = frameRate,
                bitrateKbps = bitrateKbps,
                codec = codec,
                hdrEnabled = hdrEnabled,
                frameBuffer = frameBuffer,
                customBitrateEnabled = customBitrateEnabled,
                swapABXYButtons = swapABXYButtons,
                playAudioOnPC = playAudioOnPC,
                mouseTrackingMode = mouseTrackingMode,
                optimizeGameSettings = optimizeGameSettings,
                audioLayout = audioLayout,
                showPerformanceOverlay = showPerformanceOverlay
            )
        }

        private fun JsonObject.strictBooleanOrNull(key: String): Boolean? {
            val prim = this[key] as? JsonPrimitive ?: return null
            if (prim.isString) return null
            return prim.booleanOrNull
        }

        private fun JsonObject.intOrNull(key: String): Int? {
            val prim = this[key] as? JsonPrimitive ?: return null
            if (prim.isString) return null
            return prim.intOrNull
        }
    }
}

object StreamNetworkCondition {
    const val LOCAL_PACKET_SIZE: Int = 1392
    const val REMOTE_PACKET_SIZE: Int = 1024

    data class Plan(
        val streamingRemotely: Boolean,
        val packetSize: Int,
        val vpnDetected: Boolean
    ) {
        val readableValue: String
            get() = "remote=$streamingRemotely;vpn=$vpnDetected;packetSize=$packetSize"
    }

    fun plan(address: HostAddress, vpnActive: Boolean): Plan {
        val remoteByAddress = !isPrivateAddress(address.host)
        val streamingRemotely = remoteByAddress || vpnActive
        return Plan(
            streamingRemotely = streamingRemotely,
            packetSize = if (streamingRemotely) REMOTE_PACKET_SIZE else LOCAL_PACKET_SIZE,
            vpnDetected = vpnActive
        )
    }

    fun isPrivateAddress(host: String): Boolean {
        if (host.isEmpty() || host == "localhost" || host.endsWith(".local")) return true
        val parts = host.split(".")
        if (parts.size == 4) {
            val octets = parts.map { it.toIntOrNull() }
            if (octets.all { it != null && it in 0..255 }) {
                val p0 = octets[0]!!
                val p1 = octets[1]!!
                if (p0 == 10) return true
                if (p0 == 127) return true
                if (p0 == 192 && p1 == 168) return true
                if (p0 == 172 && p1 in 16..31) return true
                if (p0 == 169 && p1 == 254) return true
                return false
            }
        }
        if (host.contains(":")) {
            val lowered = host.lowercase()
            if (lowered.startsWith("fe80") || lowered.startsWith("fc") || lowered.startsWith("fd")) return true
            if (lowered == "::1") return true
            return false
        }
        return true
    }
}

enum class StreamFailureStage(val wireValue: String) {
    DISCOVERY("discovery"),
    CONNECT("connect"),
    PAIRING("pairing"),
    APPLICATION_LIST("applicationList"),
    LAUNCH("launch"),
    STREAM("stream"),
    DECODE("decode"),
    NETWORK("network"),
    TEARDOWN("teardown")
}

enum class StreamFailureKind(val wireValue: String) {
    UNREACHABLE("unreachable"),
    DUPLICATE_HOST("duplicateHost"),
    NOT_PAIRED("notPaired"),
    PAIRING_REJECTED("pairingRejected"),
    CERTIFICATE_MISMATCH("certificateMismatch"),
    APPLICATION_MISSING("applicationMissing"),
    APPLICATION_LAUNCH_FAILED("applicationLaunchFailed"),
    HOST_BUSY("hostBusy"),
    CONNECTION_REFUSED("connectionRefused"),
    CONNECTION_LOST("connectionLost"),
    DECODE_FAILED("decodeFailed"),
    CONFIGURATION_REJECTED("configurationRejected"),
    CANCELLED("cancelled"),
    UNKNOWN("unknown")
}

enum class StreamRecoveryAction(
    val wireValue: String,
    val advice: String
) {
    NONE("none", "No recovery action is available for this failure."),
    RETRY("retry", "Confirm the host is powered on and on the same network, then retry."),
    RECONNECT("reconnect", "Reconnect once the network recovers to renegotiate the stream."),
    PAIR_AGAIN("pairAgain", "Remove this device's pairing record on the host, then pair again."),
    REPICK_APPLICATION("repickApplication", "End the active session on the host or pick another application.")
}

data class StreamFailure(
    val stage: StreamFailureStage,
    val kind: StreamFailureKind,
    val message: String,
    val recovery: StreamRecoveryAction,
    val upstreamDetail: String? = null
) {
    val categoryTitle: String
        get() = when (stage) {
            StreamFailureStage.PAIRING -> "Pairing Failed"
            StreamFailureStage.LAUNCH -> "Unable to Launch Application"
            StreamFailureStage.STREAM, StreamFailureStage.DECODE -> "Stream Interrupted"
            StreamFailureStage.TEARDOWN -> "Stream Ended Unexpectedly"
            StreamFailureStage.DISCOVERY, StreamFailureStage.CONNECT, StreamFailureStage.NETWORK -> "Unable to Connect to Host"
            StreamFailureStage.APPLICATION_LIST -> "Unable to Load Application List"
        }

    val readableValue: String
        get() = "stage=${stage.wireValue};kind=${kind.wireValue};recovery=${recovery.wireValue};message=$message"
}

enum class StreamControllerKind(val rawValue: Int) {
    UNKNOWN(0),
    XBOX(1),
    PLAYSTATION(2),
    NINTENDO(3),
    STEAM(4)
}

data class StreamControllerCapabilities(val rawValue: Int) {
    operator fun plus(other: StreamControllerCapabilities): StreamControllerCapabilities =
        StreamControllerCapabilities(rawValue or other.rawValue)

    fun contains(other: StreamControllerCapabilities): Boolean =
        (rawValue and other.rawValue) == other.rawValue

    companion object {
        val NONE = StreamControllerCapabilities(0)
        val ANALOG_TRIGGERS = StreamControllerCapabilities(0x01)
        val RUMBLE = StreamControllerCapabilities(0x02)
        val TRIGGER_RUMBLE = StreamControllerCapabilities(0x04)
        val TOUCHPAD = StreamControllerCapabilities(0x08)
        val ACCELEROMETER = StreamControllerCapabilities(0x10)
        val GYROSCOPE = StreamControllerCapabilities(0x20)
        val BATTERY = StreamControllerCapabilities(0x40)
        val INDICATOR_LIGHT = StreamControllerCapabilities(0x80)
        val ALL = StreamControllerCapabilities(0xFF)

        fun of(vararg flags: StreamControllerCapabilities): StreamControllerCapabilities {
            var mask = 0
            for (flag in flags) mask = mask or flag.rawValue
            return StreamControllerCapabilities(mask)
        }
    }
}

data class StreamControllerArrival(
    val controllerNumber: Int,
    val activeGamepadMask: Int,
    val kind: StreamControllerKind,
    val supportedButtons: Int,
    val capabilities: StreamControllerCapabilities
)

sealed interface StreamControllerFeedback {
    data class Rumble(
        val controllerNumber: Int,
        val lowFrequency: Int,
        val highFrequency: Int
    ) : StreamControllerFeedback

    data class TriggerRumble(
        val controllerNumber: Int,
        val leftTrigger: Int,
        val rightTrigger: Int
    ) : StreamControllerFeedback

    data class MotionRequest(
        val controllerNumber: Int,
        val motionType: Int,
        val reportRateHz: Int
    ) : StreamControllerFeedback

    data class IndicatorLight(
        val controllerNumber: Int,
        val red: Int,
        val green: Int,
        val blue: Int
    ) : StreamControllerFeedback
}
