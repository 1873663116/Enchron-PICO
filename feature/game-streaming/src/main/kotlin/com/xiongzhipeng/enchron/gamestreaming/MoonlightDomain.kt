package com.xiongzhipeng.enchron.gamestreaming

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

enum class MoonlightCodecPreference {
    AUTO,
    H264,
    HEVC,
    AV1
}

@Serializable
data class MoonlightStreamSettings(
    val width: Int = 1920,
    val height: Int = 1080,
    val fps: Int = 60,
    val bitrateKbps: Int = 20_000,
    val codecPreference: MoonlightCodecPreference = MoonlightCodecPreference.AUTO,
    val enableHdr: Boolean = false,
    val enableSurroundAudio: Boolean = false,
    val playAudioOnHost: Boolean = false,
    val absoluteMouseMode: Boolean = false
)

@Serializable
data class MoonlightHostRecord(
    val id: String,
    val displayName: String,
    val address: String,
    val httpPort: Int = 47989,
    val httpsPort: Int = 47984,
    val macAddress: String = "",
    val uniqueId: String = "",
    val paired: Boolean = false,
    val serverCertPem: String = "",
    val appVersion: String = "7.1.431.-1",
    val gfeVersion: String = "3.23.0.74",
    val serverCodecModeSupport: Int = 0x101,
    val currentGameId: Int = 0
)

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
    val lastError: String? = null
)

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
            f.parentFile?.mkdirs()
            f.writeText(json.encodeToString(ListSerializer(MoonlightHostRecord.serializer()), hosts.values.toList()), Charsets.UTF_8)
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
            f.parentFile?.mkdirs()
            f.writeText(json.encodeToString(MoonlightStreamSettings.serializer(), settings), Charsets.UTF_8)
        }
    }
}
