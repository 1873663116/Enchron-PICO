package com.xiongzhipeng.enchron.gamestreaming

import com.xiongzhipeng.enchron.nativemedia.NativeMoonlightClient
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

@Serializable
enum class MoonlightCodecPreference {
    AUTO,
    H264,
    HEVC,
    AV1
}

@Serializable
enum class StreamResolutionPreset(
    val width: Int,
    val height: Int,
    val resolution: StreamResolution
) {
    P720(1280, 720, StreamResolution.R1280X720),
    P1080(1920, 1080, StreamResolution.R1920X1080),
    P1440(2560, 1440, StreamResolution.R2560X1440),
    ULTRAWIDE_1440(3360, 1440, StreamResolution.R3360X1440),
    SUPER_ULTRAWIDE_1440(5120, 1440, StreamResolution.R5120X1440),
    P2160(3840, 2160, StreamResolution.R3840X2160),
    CUSTOM(2560, 1440, StreamResolution.CUSTOM);

    companion object {
        fun fromDimensions(width: Int, height: Int): StreamResolutionPreset =
            entries.firstOrNull { it != CUSTOM && it.width == width && it.height == height } ?: CUSTOM
    }
}

@Serializable
enum class StreamFramePacing {
    SMOOTHNESS,
    LOW_LATENCY
}

@Serializable
enum class StreamAudioChannels(
    val channelCount: Int,
    val layout: StreamAudioLayout,
    val surroundAudioInfo: Int,
    val nativeAudioConfig: Int
) {
    STEREO(2, StreamAudioLayout.STEREO, 0x00030002, NativeMoonlightClient.AUDIO_CONFIGURATION_STEREO),
    SURROUND_5_1(6, StreamAudioLayout.SURROUND51, 0x003F0006, NativeMoonlightClient.AUDIO_CONFIGURATION_51_SURROUND),
    SURROUND_7_1(8, StreamAudioLayout.SURROUND71, 0x063F0008, NativeMoonlightClient.AUDIO_CONFIGURATION_71_SURROUND)
}

@Serializable
data class MoonlightStreamSettings(
    val width: Int = 2560,
    val height: Int = 1440,
    val fps: Int = 90,
    val bitrateKbps: Int = 40_000,
    val codecPreference: MoonlightCodecPreference = MoonlightCodecPreference.AUTO,
    val enableHdr: Boolean = false,
    val enableSurroundAudio: Boolean = false,
    val playAudioOnHost: Boolean = false,
    val absoluteMouseMode: Boolean = false,
    val resolutionPreset: StreamResolutionPreset = StreamResolutionPreset.P1440,
    val framePacing: StreamFramePacing = StreamFramePacing.SMOOTHNESS,
    val audioChannels: StreamAudioChannels = StreamAudioChannels.STEREO,
    val swapFaceButtons: Boolean = false,
    val showPerformanceStats: Boolean = false,
    val optimizeGameSettings: Boolean = false,
    val useCustomBitrate: Boolean = false,
    val customBitrateKbps: Int = 40_000
) {
    val effectiveBitrateKbps: Int
        get() = if (useCustomBitrate) customBitrateKbps else bitrateKbps

    fun normalize(capabilities: StreamHostCapabilities? = null): MoonlightStreamSettings {
        val rawWidth = if (resolutionPreset == StreamResolutionPreset.CUSTOM) width else width
        val rawHeight = if (resolutionPreset == StreamResolutionPreset.CUSTOM) height else height
        val clampedWidth = (rawWidth.coerceIn(
            StreamResolution.CUSTOM_WIDTH_RANGE.first,
            StreamResolution.CUSTOM_WIDTH_RANGE.last
        ) / 2) * 2
        var clampedHeight = (rawHeight.coerceIn(
            StreamResolution.CUSTOM_HEIGHT_RANGE.first,
            StreamResolution.CUSTOM_HEIGHT_RANGE.last
        ) / 2) * 2
        if (clampedWidth.toLong() * clampedHeight.toLong() > StreamResolution.MAXIMUM_PIXEL_COUNT.toLong()) {
            val maxHeight = (StreamResolution.MAXIMUM_PIXEL_COUNT / maxOf(clampedWidth, 1))
                .coerceAtLeast(StreamResolution.CUSTOM_HEIGHT_RANGE.first)
            clampedHeight = (maxHeight / 2) * 2
        }
        val clampedFps = fps.coerceIn(30, 120)
        val clampedCustomBitrate = customBitrateKbps.coerceIn(
            StreamOptions.CUSTOM_BITRATE_KBPS_RANGE.first,
            StreamOptions.CUSTOM_BITRATE_KBPS_RANGE.last
        )
        val clampedBitrate = if (useCustomBitrate) {
            clampedCustomBitrate
        } else {
            bitrateKbps.coerceIn(
                StreamOptions.BITRATE_RANGE_MBPS.first * 1000,
                StreamOptions.BITRATE_RANGE_MBPS.last * 1000
            )
        }
        var resolvedCodec = codecPreference
        if (capabilities != null && capabilities.hasAnyDeclaration) {
            if (resolvedCodec == MoonlightCodecPreference.AV1 && !capabilities.declaresAv1) {
                resolvedCodec = if (capabilities.declaresHevc) MoonlightCodecPreference.HEVC else MoonlightCodecPreference.AUTO
            }
            if (resolvedCodec == MoonlightCodecPreference.HEVC && !capabilities.declaresHevc) {
                resolvedCodec = MoonlightCodecPreference.H264
            }
        }
        var resolvedHdr = if (resolvedCodec == MoonlightCodecPreference.H264) false else enableHdr
        if (capabilities != null && capabilities.hasAnyDeclaration && !capabilities.declaresHdr) {
            resolvedHdr = false
        }
        val resolvedSurround = audioChannels != StreamAudioChannels.STEREO
        val resolvedPreset = StreamResolutionPreset.fromDimensions(clampedWidth, clampedHeight)
        return copy(
            width = clampedWidth,
            height = clampedHeight,
            fps = clampedFps,
            bitrateKbps = clampedBitrate,
            codecPreference = resolvedCodec,
            enableHdr = resolvedHdr,
            enableSurroundAudio = resolvedSurround,
            resolutionPreset = resolvedPreset,
            customBitrateKbps = clampedCustomBitrate
        )
    }

    fun toStreamOptions(): StreamOptions {
        val codec = when (codecPreference) {
            MoonlightCodecPreference.AUTO -> StreamCodecPreference.AUTO
            MoonlightCodecPreference.H264 -> StreamCodecPreference.H264
            MoonlightCodecPreference.HEVC -> StreamCodecPreference.HEVC
            MoonlightCodecPreference.AV1 -> StreamCodecPreference.AV1
        }
        return StreamOptions(
            resolution = resolutionPreset.resolution,
            customWidth = width,
            customHeight = height,
            frameRate = fps,
            bitrateKbps = effectiveBitrateKbps,
            codec = codec,
            hdrEnabled = enableHdr,
            frameBuffer = framePacing == StreamFramePacing.SMOOTHNESS,
            customBitrateEnabled = useCustomBitrate,
            swapABXYButtons = swapFaceButtons,
            playAudioOnPC = playAudioOnHost,
            mouseTrackingMode = if (absoluteMouseMode) StreamMouseTrackingMode.ABSOLUTE else StreamMouseTrackingMode.RELATIVE,
            optimizeGameSettings = optimizeGameSettings,
            audioLayout = audioChannels.layout,
            showPerformanceOverlay = showPerformanceStats
        )
    }
}

@Serializable
enum class HostReachability {
    UNKNOWN,
    ONLINE,
    OFFLINE
}

@Serializable
data class MoonlightHostRecord(
    val id: String,
    val displayName: String,
    val address: String,
    val httpPort: Int = HostAddress.DEFAULT_PORT_BASE,
    val httpsPort: Int = 47984,
    val macAddress: String = "",
    val uniqueId: String = "",
    val paired: Boolean = false,
    val serverCertPem: String = "",
    val appVersion: String = "7.1.431.-1",
    val gfeVersion: String = "3.23.0.74",
    val serverCodecModeSupport: Int = 0x101,
    val currentGameId: Int = 0,
    val customName: String? = null,
    val localAddress: String? = null,
    val externalAddress: String? = null,
    val manualAddress: String? = null,
    val alternateAddresses: List<String> = emptyList(),
    val portBase: Int = HostAddress.DEFAULT_PORT_BASE,
    val reachability: HostReachability = HostReachability.UNKNOWN,
    val lastSeenEpochMs: Long = 0L,
    val hiddenAppIds: Set<Int> = emptySet(),
    val preferredAppId: Int? = null,
    val stateString: String = "",
    val isServerBusy: Boolean = false
) {
    val resolvedDisplayName: String
        get() = customName?.takeIf { it.isNotBlank() } ?: displayName

    val effectivePortBase: Int
        get() = portBase

    val effectiveHttpsPort: Int
        get() = if (portBase != HostAddress.DEFAULT_PORT_BASE) {
            (portBase - 5).coerceIn(1, 65535)
        } else {
            httpsPort.coerceIn(1, 65535)
        }

    val dedupKey: String
        get() = if (uniqueId.isNotBlank()) "${uniqueId}@${portBase}" else "${address}@${portBase}"

    val primaryHostAddress: HostAddress
        get() = HostAddress(host = address, portBase = httpPort)

    val candidateAddresses: List<HostAddress>
        get() = StreamAddressPlan.candidates(
            primary = primaryHostAddress,
            local = localAddress?.let { HostAddress.parse(it) },
            alternates = buildList {
                manualAddress?.let { HostAddress.parse(it)?.let(::add) }
                alternateAddresses.forEach { raw -> HostAddress.parse(raw)?.let(::add) }
            },
            external = externalAddress?.let { HostAddress.parse(it) }
        )

    val capabilities: StreamHostCapabilities
        get() = StreamHostCapabilities(serverCodecModeSupport)
}

data class DiscoveredHostEntry(
    val name: String,
    val address: String,
    val port: Int = HostAddress.DEFAULT_PORT_BASE,
    val macAddress: String = "",
    val uniqueId: String = ""
)

enum class HostAppsState {
    IDLE,
    LOADING,
    LOADED,
    FAILED
}

data class HostOccupiedPrompt(
    val hostId: String,
    val runningAppId: Int,
    val runningAppTitle: String,
    val requestedAppId: Int,
    val requestedAppTitle: String
)

data class LaunchFailurePrompt(
    val hostId: String,
    val appId: Int,
    val appTitle: String,
    val failure: StreamFailure
)

data class HostQuitFailureAlert(
    val appTitle: String,
    val message: String
)

@Serializable
data class MoonlightAppEntry(
    val id: Int,
    val title: String,
    val isHdrSupported: Boolean = false
)

enum class MoonlightSessionState {
    IDLE,
    CONNECTING,
    STREAMING,
    RECONNECTING,
    DISCONNECTED,
    FAILED
}

enum class StreamSessionActivity {
    IDLE,
    PREPARING,
    LAUNCHING,
    CONNECTING,
    WAITING_FOR_FIRST_FRAME,
    STREAMING,
    RECONNECTING,
    SUSPENDED,
    DISCONNECTED,
    FAILED;

    val showsLoading: Boolean
        get() = this == PREPARING ||
            this == LAUNCHING ||
            this == CONNECTING ||
            this == WAITING_FOR_FIRST_FRAME ||
            this == RECONNECTING
}

enum class StreamNetworkHint {
    NONE,
    POOR
}

data class StreamPlaybackStats(
    val negotiatedCodec: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val fps: Int = 0,
    val hdrActive: Boolean = false,
    val bitrateKbps: Int = 0,
    val actualFps: Double = 0.0,
    val receivedFrames: Long = 0L,
    val decodedFrames: Long = 0L,
    val renderedFrames: Long = 0L,
    val droppedFrames: Long = 0L,
    val rttMs: Int = 0,
    val rttVarianceMs: Int = 0,
    val decoderName: String = "",
    val audioChannels: Int = 2,
    val hostName: String = "",
    val appName: String = "",
    val connectionType: String = "LAN"
)

data class StreamSessionSnapshot(
    val activity: StreamSessionActivity = StreamSessionActivity.IDLE,
    val state: MoonlightSessionState = MoonlightSessionState.IDLE,
    val hostId: String? = null,
    val hostName: String = "",
    val appId: Int = 0,
    val appTitle: String = "",
    val stageName: String = "",
    val networkHint: StreamNetworkHint = StreamNetworkHint.NONE,
    val stats: StreamPlaybackStats = StreamPlaybackStats(),
    val failure: StreamFailure? = null,
    val isLoading: Boolean = false
)

data class StreamSessionMetrics(
    val state: MoonlightSessionState = MoonlightSessionState.IDLE,
    val activeHostId: String? = null,
    val activeAppId: Int = 0,
    val activeAppTitle: String = "",
    val stageName: String = "",
    val negotiatedVideoFormat: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
    val fps: Int = 0,
    val bitrateKbps: Int = 0,
    val decodedFrames: Long = 0L,
    val droppedFrames: Long = 0L,
    val audioFramesRendered: Long = 0L,
    val rttMs: Int = 0,
    val rttVarianceMs: Int = 0,
    val hdrActive: Boolean = false,
    val pointerCaptured: Boolean = false,
    val controlsSummonedDuringCapture: Boolean = false,
    val lastError: String? = null,
    val activity: StreamSessionActivity = StreamSessionActivity.IDLE,
    val networkHint: StreamNetworkHint = StreamNetworkHint.NONE,
    val receivedFrames: Long = 0L,
    val renderedFrames: Long = 0L,
    val actualFps: Double = 0.0,
    val decoderName: String = "",
    val audioChannels: Int = 2,
    val connectionType: String = "LAN"
)

internal fun writeFileAtomically(target: File, bytes: ByteArray) {
    target.parentFile?.mkdirs()
    val tmp = File(target.parentFile, "${target.name}.tmp.${System.nanoTime()}")
    tmp.writeBytes(bytes)
    try {
        Files.move(
            tmp.toPath(),
            target.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE
        )
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(
            tmp.toPath(),
            target.toPath(),
            StandardCopyOption.REPLACE_EXISTING
        )
    } catch (t: Throwable) {
        tmp.delete()
        throw t
    }
}

class HostStore(
    private val backingFile: File? = null,
    deferInitialLoad: Boolean = false
) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val hosts = LinkedHashMap<String, MoonlightHostRecord>()
    private var loaded: Boolean = false

    init {
        if (!deferInitialLoad) {
            ensureLoadedLocked()
        }
    }

    @Synchronized
    fun prewarm() {
        ensureLoadedLocked()
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        load()
    }

    @Synchronized
    fun upsert(record: MoonlightHostRecord) {
        ensureLoadedLocked()
        hosts[record.id] = record
        save()
    }

    @Synchronized
    fun update(id: String, mutate: (MoonlightHostRecord) -> MoonlightHostRecord): MoonlightHostRecord? {
        ensureLoadedLocked()
        val current = hosts[id] ?: return null
        val updated = mutate(current)
        hosts[id] = updated
        save()
        return updated
    }

    @Synchronized
    fun findByDedupKey(dedupKey: String): MoonlightHostRecord? {
        ensureLoadedLocked()
        return hosts.values.firstOrNull { it.dedupKey == dedupKey }
    }

    @Synchronized
    fun remove(id: String) {
        ensureLoadedLocked()
        hosts.remove(id)
        save()
    }

    @Synchronized
    fun get(id: String): MoonlightHostRecord? {
        ensureLoadedLocked()
        return hosts[id]
    }

    @Synchronized
    fun list(): List<MoonlightHostRecord> {
        ensureLoadedLocked()
        return hosts.values.toList()
    }

    @Synchronized
    fun clear() {
        loaded = true
        hosts.clear()
        backingFile?.delete()
    }

    @Synchronized
    fun reload() {
        loaded = true
        hosts.clear()
        load()
    }

    private fun load() {
        val f = backingFile ?: return
        if (!f.exists()) return
        runCatching {
            val loaded = json.decodeFromString(ListSerializer(MoonlightHostRecord.serializer()), f.readText(Charsets.UTF_8))
            loaded.forEach { hosts[it.id] = it }
        }
    }

    private fun save() {
        val f = backingFile ?: return
        runCatching {
            val encoded = json.encodeToString(ListSerializer(MoonlightHostRecord.serializer()), hosts.values.toList())
            writeFileAtomically(f, encoded.toByteArray(Charsets.UTF_8))
        }
    }
}

class StreamSettingsStore(
    private val backingFile: File? = null,
    deferInitialLoad: Boolean = false
) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private var settings: MoonlightStreamSettings = MoonlightStreamSettings()
    private var loaded: Boolean = false

    init {
        if (!deferInitialLoad) {
            ensureLoadedLocked()
        }
    }

    @Synchronized
    fun prewarm() {
        ensureLoadedLocked()
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        load()
    }

    @Synchronized
    fun current(): MoonlightStreamSettings {
        ensureLoadedLocked()
        return settings
    }

    @Synchronized
    fun update(next: MoonlightStreamSettings) {
        loaded = true
        settings = next
        save()
    }

    @Synchronized
    fun reset() {
        loaded = true
        settings = MoonlightStreamSettings()
        backingFile?.delete()
    }

    private fun load() {
        val f = backingFile ?: return
        if (!f.exists()) return
        runCatching {
            settings = json.decodeFromString(MoonlightStreamSettings.serializer(), f.readText(Charsets.UTF_8))
        }
    }

    private fun save() {
        val f = backingFile ?: return
        runCatching {
            val encoded = json.encodeToString(MoonlightStreamSettings.serializer(), settings)
            writeFileAtomically(f, encoded.toByteArray(Charsets.UTF_8))
        }
    }
}

class ApplicationCacheStore(
    private val cacheRootDir: File? = null
) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }
    private val appsDir: File? get() = cacheRootDir?.let { File(it, "apps") }
    private val artworkDir: File? get() = cacheRootDir?.let { File(it, "artwork") }

    @Synchronized
    fun loadApps(hostId: String): List<MoonlightAppEntry>? {
        val file = appsFile(hostId) ?: return null
        if (!file.exists()) return null
        return runCatching {
            json.decodeFromString(ListSerializer(MoonlightAppEntry.serializer()), file.readText(Charsets.UTF_8))
        }.getOrNull()
    }

    @Synchronized
    fun saveApps(hostId: String, apps: List<MoonlightAppEntry>) {
        val file = appsFile(hostId) ?: return
        runCatching {
            val encoded = json.encodeToString(ListSerializer(MoonlightAppEntry.serializer()), apps)
            writeFileAtomically(file, encoded.toByteArray(Charsets.UTF_8))
        }
    }

    @Synchronized
    fun artworkFile(hostId: String, appId: Int): File? {
        val file = artworkTargetFile(hostId, appId) ?: return null
        return if (file.exists() && file.length() > 0L) file else null
    }

    @Synchronized
    fun saveArtwork(hostId: String, appId: Int, bytes: ByteArray): File? {
        if (bytes.isEmpty()) return null
        val file = artworkTargetFile(hostId, appId) ?: return null
        return runCatching {
            writeFileAtomically(file, bytes)
            file
        }.getOrNull()
    }

    @Synchronized
    fun removeHost(hostId: String) {
        appsFile(hostId)?.delete()
        val prefix = "host_${safeKey(hostId)}_app_"
        artworkDir?.listFiles()?.forEach { candidate ->
            if (candidate.name.startsWith(prefix)) {
                candidate.delete()
            }
        }
    }

    @Synchronized
    fun clear() {
        appsDir?.deleteRecursively()
        artworkDir?.deleteRecursively()
    }

    private fun appsFile(hostId: String): File? =
        appsDir?.let { File(it, "host_${safeKey(hostId)}.json") }

    private fun artworkTargetFile(hostId: String, appId: Int): File? =
        artworkDir?.let { File(it, "host_${safeKey(hostId)}_app_${appId}.png") }

    private fun safeKey(hostId: String): String =
        hostId.replace(Regex("[^A-Za-z0-9._-]"), "_")
}
