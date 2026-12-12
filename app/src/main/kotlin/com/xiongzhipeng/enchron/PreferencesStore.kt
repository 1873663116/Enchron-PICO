package com.xiongzhipeng.enchron

import com.xiongzhipeng.enchron.designsystem.ArtworkStore
import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.mediasource.ContainerIndexCache
import com.xiongzhipeng.enchron.playback.ViewingStateStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File

data class MediaLibraryTabVisibility(
    val emby: Boolean = true,
    val plex: Boolean = true,
    val jellyfin: Boolean = true
)

enum class WindowOverlayVisibility {
    AUTOMATIC,
    HIDDEN
}

data class BrowserWindowVisibility(
    val isMainWindow: Boolean,
    val isBrowsing: Boolean,
    val isCompact: Boolean = false
) {
    val hidesBrowser: Boolean
        get() = isMainWindow && !isBrowsing

    val systemOverlays: WindowOverlayVisibility
        get() = if (hidesBrowser) WindowOverlayVisibility.HIDDEN else WindowOverlayVisibility.AUTOMATIC

    val tabBarVisibility: WindowOverlayVisibility
        get() = if (isCompact) WindowOverlayVisibility.HIDDEN else systemOverlays
}

fun EnchronPrimaryTab.contentDestination(
    visibility: MediaLibraryTabVisibility,
    moonlightEnabled: Boolean = true
): EnchronPrimaryTab {
    return when (this) {
        EnchronPrimaryTab.FILES,
        EnchronPrimaryTab.SETTINGS,
        EnchronPrimaryTab.ENVIRONMENTS -> this
        EnchronPrimaryTab.EMBY -> if (visibility.emby) this else EnchronPrimaryTab.FILES
        EnchronPrimaryTab.PLEX -> if (visibility.plex) this else EnchronPrimaryTab.FILES
        EnchronPrimaryTab.JELLYFIN -> if (visibility.jellyfin) this else EnchronPrimaryTab.FILES
        EnchronPrimaryTab.MOONLIGHT -> if (moonlightEnabled) this else EnchronPrimaryTab.FILES
    }
}

object HoldPlaybackSpeedPolicy {
    const val DEFAULT_HOLD_SPEED: Double = 2.0
    const val MIN_SPEED: Double = 0.25
    const val MAX_SPEED: Double = 5.0

    fun normalize(value: Double): Double {
        if (!value.isFinite() || value == 1.0) return DEFAULT_HOLD_SPEED
        return value.coerceIn(MIN_SPEED, MAX_SPEED)
    }

    fun normalizeFloat(value: Float): Float = normalize(value.toDouble()).toFloat()
}

interface PreferencesKeyValueStore {
    fun get(key: String): Any?
    fun set(key: String, value: Any?)
    fun remove(key: String)
    fun allKeys(): Set<String>
    fun clear()
}

class InMemoryKeyValueStore : PreferencesKeyValueStore {
    private val map = LinkedHashMap<String, Any?>()

    @Synchronized
    override fun get(key: String): Any? = map[key]

    @Synchronized
    override fun set(key: String, value: Any?) {
        if (value == null) {
            map.remove(key)
        } else {
            map[key] = value
        }
    }

    @Synchronized
    override fun remove(key: String) {
        map.remove(key)
    }

    @Synchronized
    override fun allKeys(): Set<String> = map.keys.toSet()

    @Synchronized
    override fun clear() {
        map.clear()
    }
}

class JsonFileKeyValueStore(
    private val backingFile: File,
    deferInitialLoad: Boolean = false
) : PreferencesKeyValueStore {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val map = LinkedHashMap<String, Any?>()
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
    override fun get(key: String): Any? {
        ensureLoadedLocked()
        return map[key]
    }

    @Synchronized
    override fun set(key: String, value: Any?) {
        ensureLoadedLocked()
        if (value == null) {
            map.remove(key)
        } else {
            map[key] = value
        }
        save()
    }

    @Synchronized
    override fun remove(key: String) {
        ensureLoadedLocked()
        map.remove(key)
        save()
    }

    @Synchronized
    override fun allKeys(): Set<String> {
        ensureLoadedLocked()
        return map.keys.toSet()
    }

    @Synchronized
    override fun clear() {
        loaded = true
        map.clear()
        backingFile.delete()
    }

    private fun load() {
        if (!backingFile.exists()) return
        runCatching {
            val root = json.parseToJsonElement(backingFile.readText(Charsets.UTF_8)).jsonObject
            for ((k, v) in root) {
                map[k] = fromJsonElement(v)
            }
        }
    }

    private fun save() {
        runCatching {
            backingFile.parentFile?.mkdirs()
            val obj = buildJsonObject {
                for ((k, v) in map) {
                    put(k, toJsonElement(v))
                }
            }
            backingFile.writeText(obj.toString(), Charsets.UTF_8)
        }
    }

    private fun toJsonElement(value: Any?): JsonElement {
        return when (value) {
            null -> JsonNull
            is Boolean -> JsonPrimitive(value)
            is Number -> {
                val d = value.toDouble()
                if (!d.isFinite()) JsonNull else if (value is Int || value is Long) JsonPrimitive(value.toLong()) else JsonPrimitive(d)
            }
            is String -> JsonPrimitive(value)
            is Map<*, *> -> buildJsonObject {
                for ((k, v) in value) {
                    if (k is String) put(k, toJsonElement(v))
                }
            }
            is List<*> -> JsonArray(value.map { toJsonElement(it) })
            else -> JsonPrimitive(value.toString())
        }
    }

    private fun fromJsonElement(element: JsonElement): Any? {
        return when (element) {
            is JsonNull -> null
            is JsonPrimitive -> {
                if (element.isString) {
                    element.contentOrNull
                } else {
                    element.booleanOrNull
                        ?: element.intOrNull
                        ?: element.doubleOrNull
                        ?: element.contentOrNull
                }
            }
            is JsonObject -> element.mapValues { fromJsonElement(it.value) }
            is JsonArray -> element.map { fromJsonElement(it) }
        }
    }
}

class EnchronPreferencesStore(
    private val kv: PreferencesKeyValueStore,
    private val isDebugBuild: Boolean = true
) {
    fun loadPreferences(): EnchronAppPreferences {
        val policy = when (kv.get(RESUME_POLICY_KEY) as? String ?: "askEveryTime") {
            "alwaysResume" -> ResumePlaybackPolicy.ALWAYS_RESUME
            "alwaysStartFromBeginning" -> ResumePlaybackPolicy.ALWAYS_START_OVER
            else -> ResumePlaybackPolicy.ASK_EVERY_TIME
        }
        val endBehavior = if ((kv.get(END_BEHAVIOR_KEY) as? String) == "playNext") {
            PlaybackEndBehavior.PLAY_NEXT
        } else {
            PlaybackEndBehavior.REPLAY
        }
        val defaultSpeed = numericDouble(kv.get(DEFAULT_SPEED_KEY))?.toFloat() ?: 1.0f
        val shortcutsEnabled = strictBooleanOrTrue(kv.get(SURFACE_GESTURES_KEY))
        val holdSpeed = parseHoldSpeed(kv.get(HOLD_SPEED_KEY)).toFloat()
        val autoHide = strictInt(kv.get(CONTROLS_AUTO_HIDE_KEY)) ?: 8
        val devMode = if (isDebugBuild) strictBooleanOrFalse(kv.get(DEVELOPER_MODE_KEY)) else false
        val devDetailedMetrics = if (isDebugBuild) strictBooleanOrFalse(kv.get(DEVELOPER_DETAILED_METRICS_KEY)) else false
        val defaultEnv = runCatching {
            CinemaEnvironmentId.valueOf((kv.get(DEFAULT_ENVIRONMENT_KEY) as? String).orEmpty())
        }.getOrDefault(CinemaEnvironmentId.defaultCardEnvironment)
        val tidalAppearance = runCatching {
            EnvironmentAppearance.valueOf((kv.get(TIDAL_APPEARANCE_KEY) as? String).orEmpty())
        }.getOrDefault(EnvironmentAppearance.LIGHT)
        val dimming = strictBooleanOrTrue(kv.get(SURROUNDINGS_DIMMING_KEY))
        val storedTabs = kv.get(MEDIA_LIBRARY_TABS_KEY) as? Map<*, *>
        val embyTab = strictBooleanOrTrue(storedTabs?.get("emby"))
        val plexTab = strictBooleanOrTrue(storedTabs?.get("plex"))
        val jellyfinTab = strictBooleanOrTrue(storedTabs?.get("jellyfin"))
        val moonlight = strictBooleanOrFalse(kv.get(MOONLIGHT_ENABLED_KEY))
        return EnchronAppPreferences(
            showEmbyTab = embyTab,
            showPlexTab = plexTab,
            showJellyfinTab = jellyfinTab,
            moonlightEnabled = moonlight,
            resumePolicy = policy,
            endBehavior = endBehavior,
            defaultSpeed = defaultSpeed,
            autoHideSeconds = autoHide,
            lowerAmbientBrightness = dimming,
            playbackShortcutsEnabled = shortcutsEnabled,
            holdPlaybackSpeed = holdSpeed,
            developerOverlayEnabled = devMode,
            developerDetailedMetrics = devDetailedMetrics,
            defaultEnvironment = defaultEnv,
            tidalAppearance = tidalAppearance
        )
    }

    fun savePreferences(preferences: EnchronAppPreferences) {
        val policyString = when (preferences.resumePolicy) {
            ResumePlaybackPolicy.ASK_EVERY_TIME -> "askEveryTime"
            ResumePlaybackPolicy.ALWAYS_RESUME -> "alwaysResume"
            ResumePlaybackPolicy.ALWAYS_START_OVER -> "alwaysStartFromBeginning"
        }
        kv.set(RESUME_POLICY_KEY, policyString)
        kv.set(
            END_BEHAVIOR_KEY,
            if (preferences.endBehavior == PlaybackEndBehavior.PLAY_NEXT) "playNext" else "repeatOne"
        )
        kv.set(DEFAULT_SPEED_KEY, preferences.defaultSpeed.toDouble())
        kv.set(SURFACE_GESTURES_KEY, preferences.playbackShortcutsEnabled)
        kv.set(HOLD_SPEED_KEY, HoldPlaybackSpeedPolicy.normalize(preferences.holdPlaybackSpeed.toDouble()))
        kv.set(CONTROLS_AUTO_HIDE_KEY, preferences.autoHideSeconds)
        if (isDebugBuild) {
            kv.set(DEVELOPER_MODE_KEY, preferences.developerOverlayEnabled)
            kv.set(DEVELOPER_DETAILED_METRICS_KEY, preferences.developerDetailedMetrics)
        } else {
            kv.remove(DEVELOPER_MODE_KEY)
            kv.remove(DEVELOPER_DETAILED_METRICS_KEY)
        }
        kv.set(DEFAULT_ENVIRONMENT_KEY, preferences.defaultEnvironment.name)
        kv.set(TIDAL_APPEARANCE_KEY, preferences.tidalAppearance.name)
        kv.set(SURROUNDINGS_DIMMING_KEY, preferences.lowerAmbientBrightness)
        kv.set(
            MEDIA_LIBRARY_TABS_KEY,
            mapOf(
                "emby" to preferences.showEmbyTab,
                "plex" to preferences.showPlexTab,
                "jellyfin" to preferences.showJellyfinTab
            )
        )
        kv.set(MOONLIGHT_ENABLED_KEY, preferences.moonlightEnabled)
    }

    fun clear() {
        kv.clear()
    }

    private fun strictBooleanOrTrue(value: Any?): Boolean = if (value is Boolean) value else true

    private fun strictBooleanOrFalse(value: Any?): Boolean = if (value is Boolean) value else false

    private fun strictInt(value: Any?): Int? = when (value) {
        is Int -> value
        is Long -> value.toInt()
        else -> null
    }

    private fun numericDouble(value: Any?): Double? = when (value) {
        is Boolean -> null
        is Number -> value.toDouble().takeIf { it.isFinite() }
        else -> null
    }

    private fun parseHoldSpeed(value: Any?): Double {
        val number = numericDouble(value) ?: return HoldPlaybackSpeedPolicy.DEFAULT_HOLD_SPEED
        return HoldPlaybackSpeedPolicy.normalize(number)
    }

    companion object {
        const val RESUME_POLICY_KEY: String = "enchron.preferences.resumePolicy"
        const val END_BEHAVIOR_KEY: String = "enchron.preferences.endBehavior"
        const val DEFAULT_SPEED_KEY: String = "enchron.preferences.defaultSpeed"
        const val SURFACE_GESTURES_KEY: String = "enchron.preferences.surfaceGesturesEnabled"
        const val HOLD_SPEED_KEY: String = "enchron.preferences.holdPlaybackSpeed"
        const val CONTROLS_AUTO_HIDE_KEY: String = "enchron.preferences.controlsAutoHideSeconds"
        const val DEVELOPER_MODE_KEY: String = "enchron.preferences.developerMode"
        const val DEVELOPER_DETAILED_METRICS_KEY: String = "enchron.preferences.developerDetailedMetrics"
        const val DEFAULT_ENVIRONMENT_KEY: String = "enchron.preferences.defaultEnvironment"
        const val TIDAL_APPEARANCE_KEY: String = "enchron.preferences.tidalAppearance"
        const val SURROUNDINGS_DIMMING_KEY: String = "enchron.preferences.surroundingsDimming"
        const val MEDIA_LIBRARY_TABS_KEY: String = "enchron.preferences.mediaLibraryTabs"
        const val MOONLIGHT_ENABLED_KEY: String = "enchron.preferences.moonlightEnabled"
    }
}

class SettingsCoordinator(
    private val store: EnchronPreferencesStore,
    private val onPreferencesChanged: ((EnchronAppPreferences) -> Unit)? = null
) {
    var preferences: EnchronAppPreferences = store.loadPreferences()
        private set

    init {
        onPreferencesChanged?.invoke(preferences)
    }

    fun update(mutate: (EnchronAppPreferences) -> EnchronAppPreferences) {
        val raw = mutate(preferences)
        val normalized = raw.copy(
            holdPlaybackSpeed = HoldPlaybackSpeedPolicy.normalizeFloat(raw.holdPlaybackSpeed)
        )
        preferences = normalized
        store.savePreferences(normalized)
        onPreferencesChanged?.invoke(normalized)
    }
}

data class AppStorageReport(
    val artworkCacheBytes: Long,
    val containerIndexBytes: Long,
    val viewingProgressCount: Int
)

class AppStorageManager(
    private val artworkStore: ArtworkStore,
    private val containerIndexDirectory: File,
    private val viewingStateStore: ViewingStateStore,
    private val containerIndexCache: ContainerIndexCache? = null
) {
    init {
        if (!containerIndexDirectory.exists()) {
            containerIndexDirectory.mkdirs()
        }
    }

    fun report(): AppStorageReport {
        val indexBytes = containerIndexCache?.diskUsageInBytes() ?: directoryBytes(containerIndexDirectory)
        return AppStorageReport(
            artworkCacheBytes = artworkStore.totalDiskBytes(),
            containerIndexBytes = indexBytes,
            viewingProgressCount = viewingStateStore.allRecords().size
        )
    }

    fun clearArtworkCache(): AppStorageReport {
        artworkStore.clear()
        return report()
    }

    fun clearContainerIndexCache(): AppStorageReport {
        if (containerIndexCache != null) {
            containerIndexCache.clear()
        } else {
            containerIndexDirectory.listFiles()?.forEach { child ->
                child.deleteRecursively()
            }
        }
        return report()
    }

    fun clearViewingProgress(): AppStorageReport {
        viewingStateStore.clear()
        return report()
    }

    private fun directoryBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }
}
