package com.xiongzhipeng.enchron.debug

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.util.Log
import com.xiongzhipeng.enchron.BuildConfig
import com.xiongzhipeng.enchron.ContainerKind
import com.xiongzhipeng.enchron.EnchronAppGraph
import com.xiongzhipeng.enchron.EnchronPrimaryTab
import com.xiongzhipeng.enchron.ResidencyAction
import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.gamestreaming.MoonlightAppEntry
import com.xiongzhipeng.enchron.gamestreaming.MoonlightCodecPreference
import com.xiongzhipeng.enchron.gamestreaming.MoonlightStreamSettings
import com.xiongzhipeng.enchron.medialibrary.FileSortKey
import com.xiongzhipeng.enchron.medialibrary.FileSourceConfig
import com.xiongzhipeng.enchron.medialibrary.FileSourceKind
import com.xiongzhipeng.enchron.medialibrary.locator
import com.xiongzhipeng.enchron.mediaserver.MediaBrowserClient
import com.xiongzhipeng.enchron.mediaserver.MediaServerConfig
import com.xiongzhipeng.enchron.mediaserver.MediaServerKind
import com.xiongzhipeng.enchron.mediasource.TrackPreferenceScope
import com.xiongzhipeng.enchron.nativemedia.NativeBluRayPlaylistReader
import com.xiongzhipeng.enchron.nativemedia.NativeByteSourceCallback
import com.xiongzhipeng.enchron.nativemedia.NativeFfmpegSession
import com.xiongzhipeng.enchron.nativemedia.NativeMediaRuntime
import com.xiongzhipeng.enchron.nativemedia.NativeMoonlightClient
import com.xiongzhipeng.enchron.playback.MediaOriginKind
import com.xiongzhipeng.enchron.playback.PlaybackLoadingVisibility
import com.xiongzhipeng.enchron.playback.StagePoseMetrics
import com.xiongzhipeng.enchron.playback.PlaybackPresentation
import com.xiongzhipeng.enchron.playback.PlaybackQueueItem
import com.xiongzhipeng.enchron.playback.PlaybackRuntime
import com.xiongzhipeng.enchron.playback.PlayerMenuRoute
import com.xiongzhipeng.enchron.playback.SpatialVideoRig
import com.xiongzhipeng.enchron.playback.WindowPlaybackLoadingVisibility
import com.xiongzhipeng.enchron.playbackcore.AudioTrackClockOutput
import com.xiongzhipeng.enchron.playbackcore.MediaCodecVideoDecoder
import com.xiongzhipeng.enchron.playbackcore.VideoPictureFormat
import com.xiongzhipeng.enchron.playbackcore.VideoProjectionKind
import com.xiongzhipeng.enchron.playbackcore.VideoViewPackingKind
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

object DebugProbeServer {
    private const val TAG = "EnchronDebugProbe"
    const val PORT: Int = 18765

    @Volatile
    private var started: Boolean = false

    @Volatile
    private var appContextRef: Context? = null

    @Volatile
    private var settledSeekEpoch: Long = 0L

    private val resetCounter = AtomicInteger(0)
    private val lastCommand = AtomicReference("none")
    private val lastVerbResult = AtomicReference<JSONObject>(JSONObject())
    private val workerIndex = AtomicInteger(0)
    private val clientExecutor = ThreadPoolExecutor(
        2,
        2,
        0L,
        TimeUnit.MILLISECONDS,
        LinkedBlockingQueue()
    ) { runnable ->
        Thread(runnable, "EnchronDebugProbeWorker-${workerIndex.incrementAndGet()}").apply {
            isDaemon = true
        }
    }

    fun startIfNeeded(context: Context) {
        appContextRef = context.applicationContext
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
            clientExecutor.prestartAllCoreThreads()
            AudioTrackClockOutput.pcmObserver = DebugAudioPcmMeter
            PlaybackRuntime.transitionObserver = DebugTransitionTraceRing
            val appContext = context.applicationContext
            thread(isDaemon = true, name = "EnchronDebugProbeServer") {
                runServerLoop(appContext)
            }
        }
    }

    fun handleCommand(verb: String, payload: String?): JSONObject {
        val params = if (!payload.isNullOrBlank()) mapOf("payload" to payload) else emptyMap()
        return handleCommandParams(verb, params)
    }

    fun handleCommandParams(verb: String, params: Map<String, String>): JSONObject {
        lastCommand.set(verb)
        val ctx = appContextRef
        val graph = ctx?.let { EnchronAppGraph.get(it).also { g -> g.ensurePrewarmed() } }
        val resultObj = JSONObject()
        if (graph != null) {
            runCatching {
                executeVerb(graph, verb, params, resultObj)
            }.onFailure { err ->
                resultObj.put("ok", false)
                resultObj.put("error", err.message ?: err.javaClass.name)
            }
        }
        lastVerbResult.set(resultObj)
        val snap = buildSnapshot()
        snap.put("commandResult", resultObj)
        return snap
    }

    private fun executeVerb(
        graph: EnchronAppGraph,
        verb: String,
        params: Map<String, String>,
        out: JSONObject
    ) {
        when (verb) {
            "ping", "snapshot" -> out.put("ok", true)
            "resetState" -> {
                resetCounter.incrementAndGet()
                val clearSources = params["clearSources"]?.toBooleanStrictOrNull()
                val keepSources = when {
                    clearSources != null -> !clearSources
                    else -> params["keepSources"]?.toBooleanStrictOrNull() ?: true
                }
                val resetLibrary = params["resetLibrary"]?.toBooleanStrictOrNull() ?: !keepSources
                graph.resetCleanState(keepSources = keepSources, resetLibrary = resetLibrary)
                out.put("ok", true)
                out.put("keepSources", keepSources)
                out.put("resetLibrary", resetLibrary)
            }
            "reloadSources" -> {
                graph.reloadPersistedSources()
                out.put("ok", true)
                out.put("fileSourceCount", graph.filesController.state.value.sources.size)
                out.put("mediaServerCount", graph.mediaServerController.state.value.servers.size)
                out.put("moonlightHostCount", graph.moonlightCoordinator.state.value.hosts.size)
            }
            "resetPlaybackCache" -> {
                graph.resetPlaybackCache()
                out.put("ok", true)
            }
            "coldRestart" -> {
                graph.coldRestartPlayback()
                out.put("ok", true)
            }
            "selectTab" -> {
                val rawTab = params["tab"].orEmpty().uppercase()
                val tab = if (rawTab == "MEDIA_SERVERS") {
                    EnchronPrimaryTab.EMBY
                } else {
                    runCatching { EnchronPrimaryTab.valueOf(rawTab) }.getOrDefault(EnchronPrimaryTab.FILES)
                }
                graph.selectTab(tab)
                out.put("ok", true)
            }
            "playLocal" -> {
                val path = params["path"] ?: params["payload"] ?: error("missing path")
                val autoPlay = params["autoPlay"]?.toBooleanStrictOrNull() ?: true
                val presentation = params["presentation"]?.let { runCatching { PlaybackPresentation.valueOf(it.uppercase()) }.getOrNull() }
                val env = params["environment"]?.let { runCatching { CinemaEnvironmentId.valueOf(it.uppercase()) }.getOrNull() }
                val appearance = params["appearance"]?.let { runCatching { EnvironmentAppearance.valueOf(it.uppercase()) }.getOrNull() }
                val scopeKey = params["seriesScope"] ?: TrackPreferenceScope.scopeKeyForTitle("local", File(path).name)
                if (env != null) graph.playbackRuntime.setEnvironment(env)
                if (appearance != null) graph.playbackRuntime.setAppearance(appearance)
                val lod = params["lod"]?.toFloatOrNull()
                val gain = params["gain"]?.toFloatOrNull()
                if (lod != null || gain != null) {
                    val cur = graph.playbackRuntime.uiState.value
                    graph.playbackRuntime.setReflectionTuning(lod ?: cur.reflectionLod, gain ?: cur.reflectionGain)
                }
                val item = PlaybackQueueItem(
                    id = "local:$path",
                    title = File(path).name,
                    originKind = MediaOriginKind.LOCAL_FILE,
                    localPath = path,
                    seriesScopeKey = scopeKey,
                    resumePositionUs = params["startUs"]?.toLongOrNull() ?: 0L
                )
                val ok = graph.playbackRuntime.enqueueAndPlay(listOf(item), autoPlay = autoPlay, preferredPresentation = presentation)
                if (ok) {
                    val effectivePres = graph.playbackRuntime.uiState.value.presentation
                    if (effectivePres.usesImmersiveStage) {
                        graph.containerCoordinator.openImmersiveStage(effectivePres)
                    } else {
                        graph.containerCoordinator.openPlayerWindow()
                    }
                }
                out.put("ok", ok)
            }
            "playSourceFile" -> {
                val sourceId = params["sourceId"] ?: error("missing sourceId")
                val path = params["path"] ?: error("missing path")
                val autoPlay = params["autoPlay"]?.toBooleanStrictOrNull() ?: true
                val presentation = params["presentation"]?.let { runCatching { PlaybackPresentation.valueOf(it.uppercase()) }.getOrNull() }
                val env = params["environment"]?.let { runCatching { CinemaEnvironmentId.valueOf(it.uppercase()) }.getOrNull() }
                if (env != null) graph.playbackRuntime.setEnvironment(env)
                val srcCfg = graph.filesController.state.value.sources.firstOrNull { it.id == sourceId }
                    ?: error("source not found: $sourceId")
                val fileName = File(path).name
                val entry = com.xiongzhipeng.enchron.medialibrary.MediaFileEntry(
                    id = "$sourceId:$path",
                    sourceId = sourceId,
                    sourceKind = srcCfg.kind,
                    name = fileName,
                    path = path,
                    isDirectory = false
                )
                val origin = when (srcCfg.kind) {
                    FileSourceKind.WEBDAV -> MediaOriginKind.WEBDAV
                    FileSourceKind.SMB -> MediaOriginKind.SMB
                    FileSourceKind.LOCAL_FOLDER -> MediaOriginKind.LOCAL_FILE
                }
                val item = PlaybackQueueItem(
                    id = entry.id,
                    title = fileName,
                    originKind = origin,
                    localPath = if (srcCfg.kind == FileSourceKind.LOCAL_FOLDER) path else null,
                    seriesScopeKey = TrackPreferenceScope.scopeKeyForTitle(sourceId, fileName),
                    byteSourceFactory = if (srcCfg.kind != FileSourceKind.LOCAL_FOLDER) {
                        {
                            graph.filesController.openByteSourceFor(entry)
                                ?: error("Unable to open byte source for $path")
                        }
                    } else null
                )
                DebugAudioPcmMeter.reset()
                val ok = graph.playbackRuntime.enqueueAndPlay(listOf(item), autoPlay = autoPlay, preferredPresentation = presentation)
                if (ok) {
                    val effectivePres = graph.playbackRuntime.uiState.value.presentation
                    if (effectivePres.usesImmersiveStage) {
                        graph.containerCoordinator.openImmersiveStage(effectivePres)
                    } else {
                        graph.containerCoordinator.openPlayerWindow()
                    }
                }
                out.put("ok", ok)
                out.put("sourceId", sourceId)
                out.put("path", path)
            }
            "enqueueLocalQueue" -> {
                val paths = params["paths"].orEmpty().split(",").map { it.trim() }.filter { it.isNotEmpty() }
                val seriesScope = params["seriesScope"]
                val items = paths.map { p ->
                    PlaybackQueueItem(
                        id = "local:$p",
                        title = File(p).name,
                        originKind = MediaOriginKind.LOCAL_FILE,
                        localPath = p,
                        seriesScopeKey = seriesScope ?: TrackPreferenceScope.scopeKeyForTitle("local", File(p).name)
                    )
                }
                val ok = graph.playbackRuntime.enqueueAndPlay(items, startIndex = 0, autoPlay = true)
                if (ok) graph.containerCoordinator.openPlayerWindow()
                out.put("ok", ok)
                out.put("queueSize", items.size)
            }
            "playNext" -> out.put("ok", graph.playbackRuntime.playNextInQueue())
            "playPrevious" -> out.put("ok", graph.playbackRuntime.playPreviousInQueue())
            "inspectBluRay" -> {
                val path = params["path"] ?: error("missing path")
                val cat = NativeBluRayPlaylistReader.inspectCatalogPath(path)
                out.put("ok", cat.ok)
                out.put("error", cat.error)
                out.put("titleCount", cat.titles.size)
                out.put("mainPlaylistId", cat.mainTitle?.playlistId ?: -1)
                out.put("mainDurationSeconds", cat.mainTitle?.durationSeconds ?: 0.0)
            }
            "playBluRay" -> {
                val path = params["path"] ?: error("missing path")
                val playlistId = params["playlistId"]?.toIntOrNull()
                val item = PlaybackQueueItem(
                    id = "bluray:$path",
                    title = File(path).name,
                    originKind = MediaOriginKind.LOCAL_BLURAY,
                    localPath = path,
                    bluRayPlaylistId = playlistId
                )
                val ok = graph.playbackRuntime.enqueueAndPlay(listOf(item), autoPlay = true)
                if (ok) graph.containerCoordinator.openPlayerWindow()
                out.put("ok", ok)
            }
            "playPause", "togglePlayPause" -> {
                graph.playbackRuntime.togglePlayPause()
                out.put("ok", true)
            }
            "replay" -> {
                out.put("ok", graph.playbackRuntime.replay())
            }
            "setEndBehavior" -> {
                val raw = (params["behavior"] ?: params["endBehavior"]).orEmpty().uppercase()
                val appBehavior = when (raw) {
                    "PLAY_NEXT" -> com.xiongzhipeng.enchron.PlaybackEndBehavior.PLAY_NEXT
                    "REPEAT_ONE", "REPLAY" -> com.xiongzhipeng.enchron.PlaybackEndBehavior.REPLAY
                    else -> error("Invalid end behavior: $raw")
                }
                graph.updatePreferences { it.copy(endBehavior = appBehavior) }
                out.put("ok", true)
                out.put("endBehavior", graph.playbackRuntime.uiState.value.endBehavior.name)
            }
            "play" -> {
                graph.playbackRuntime.play()
                out.put("ok", true)
            }
            "pause" -> {
                graph.playbackRuntime.pause()
                out.put("ok", true)
            }
            "seek" -> {
                val targetUs = params["targetUs"]?.toLongOrNull() ?: 0L
                out.put("ok", graph.playbackRuntime.seekTo(targetUs))
            }
            "stepFrames" -> {
                val delta = params["delta"]?.toIntOrNull() ?: 1
                graph.playbackRuntime.stepFrames(delta)
                out.put("ok", true)
            }
            "setRate" -> {
                val rate = params["rate"]?.toFloatOrNull() ?: 1.0f
                graph.playbackRuntime.setPlaybackRate(rate)
                out.put("ok", true)
            }
            "selectAudio" -> {
                val idx = params["streamIndex"]?.toIntOrNull() ?: -1
                out.put("ok", graph.playbackRuntime.selectAudioTrack(idx))
            }
            "selectSubtitle" -> {
                val idx = params["streamIndex"]?.toIntOrNull()
                val outcome = graph.playbackRuntime.selectSubtitleTrack(if (idx == null || idx == -1) null else idx)
                out.put("ok", true)
                out.put("subtitleOutcome", outcome.name)
            }
            "addExternalSubtitle" -> {
                val path = params["path"] ?: error("missing path")
                val file = File(path)
                val fmt = params["format"] ?: file.extension.ifBlank { "srt" }
                val outcome = graph.playbackRuntime.addExternalSubtitle(file.name, fmt, file.readBytes())
                out.put("ok", true)
                out.put("subtitleOutcome", outcome.name)
            }
            "setPictureFormat" -> {
                val cur = graph.playbackRuntime.uiState.value.pipeline.pictureFormat
                val proj = params["projection"]?.let { runCatching { VideoProjectionKind.valueOf(it.uppercase()) }.getOrNull() } ?: cur.projectionKind
                val pack = params["packing"]?.let { runCatching { VideoViewPackingKind.valueOf(it.uppercase()) }.getOrNull() } ?: cur.viewPackingKind
                val fov = params["fov"]?.toIntOrNull() ?: cur.horizontalFieldOfViewDegrees
                val ar = params["aspectRatio"]?.toFloatOrNull()
                graph.playbackRuntime.setPictureFormat(
                    cur.copy(
                        projectionKind = proj,
                        horizontalFieldOfViewDegrees = fov,
                        viewPackingKind = pack,
                        isUserOverride = true,
                        aspectRatioOverride = ar
                    )
                )
                out.put("ok", true)
            }
            "restoreAutomaticFormat" -> {
                graph.playbackRuntime.restoreAutomaticPictureFormat()
                out.put("ok", true)
            }
            "enterImmersive" -> {
                val env = params["environment"]?.let { runCatching { CinemaEnvironmentId.valueOf(it.uppercase()) }.getOrNull() }
                val app = params["appearance"]?.let { runCatching { EnvironmentAppearance.valueOf(it.uppercase()) }.getOrNull() }
                val lod = params["lod"]?.toFloatOrNull()
                val gain = params["gain"]?.toFloatOrNull()
                val target = graph.containerCoordinator.transitionToImmersiveStage(env, app)
                    ?: graph.playbackRuntime.uiState.value.presentation
                if (lod != null || gain != null) {
                    val cur = graph.playbackRuntime.uiState.value
                    graph.playbackRuntime.setReflectionTuning(lod ?: cur.reflectionLod, gain ?: cur.reflectionGain)
                }
                out.put("ok", true)
                out.put("presentation", target.name)
            }
            "exitImmersive" -> {
                val target = graph.containerCoordinator.transitionFromImmersiveStageToWindow()
                    ?: graph.playbackRuntime.uiState.value.presentation
                out.put("ok", true)
                out.put("presentation", target.name)
            }
            "setEnvironment" -> {
                val env = params["environment"]?.let { runCatching { CinemaEnvironmentId.valueOf(it.uppercase()) }.getOrNull() }
                val app = params["appearance"]?.let { runCatching { EnvironmentAppearance.valueOf(it.uppercase()) }.getOrNull() }
                if (env != null) graph.playbackRuntime.setEnvironment(env)
                if (app != null) graph.playbackRuntime.setAppearance(app)
                val lod = params["lod"]?.toFloatOrNull()
                val gain = params["gain"]?.toFloatOrNull()
                if (lod != null || gain != null) {
                    val cur = graph.playbackRuntime.uiState.value
                    graph.playbackRuntime.setReflectionTuning(lod ?: cur.reflectionLod, gain ?: cur.reflectionGain)
                }
                out.put("ok", true)
            }
            "setDockedPlacement" -> {
                val cur = graph.playbackRuntime.uiState.value
                val height = params["heightMeters"]?.toFloatOrNull() ?: cur.dockedHeightMeters
                val distance = params["distanceMeters"]?.toFloatOrNull() ?: cur.dockedDistanceMeters
                val elevation = params["elevationDegrees"]?.toFloatOrNull() ?: cur.dockedElevationDegrees
                graph.playbackRuntime.updateDockedPlacement(height, distance, elevation)
                out.put("ok", true)
            }
            "summonControls" -> {
                graph.playbackRuntime.summonControls()
                out.put("ok", true)
            }
            "hideControls" -> {
                graph.playbackRuntime.hideControls()
                out.put("ok", true)
            }
            "openMenu" -> {
                val route = runCatching { PlayerMenuRoute.valueOf(params["route"].orEmpty().uppercase()) }.getOrDefault(PlayerMenuRoute.ROOT)
                graph.playbackRuntime.openMenu(route)
                out.put("ok", true)
            }
            "togglePrecisionTimeline" -> {
                graph.playbackRuntime.togglePrecisionTimeline()
                out.put("ok", true)
            }
            "stopPlayback" -> {
                graph.playbackRuntime.stopPlayback()
                graph.containerCoordinator.closePlayerWindowToBrowse()
                out.put("ok", true)
            }
            "injectCertPin" -> {
                val host = params["host"] ?: error("missing host")
                val fp = params["fingerprint"] ?: error("missing fingerprint")
                graph.pinStore.trustFingerprint(host, fp)
                out.put("ok", true)
            }
            "simulateCertChanged" -> {
                val host = params["host"] ?: "media.local"
                val observed = params["observedFingerprint"] ?: "FF:EE:DD:CC"
                val eval = graph.trustPolicy.evaluate(host, observed, systemTrusted = false)
                out.put("ok", true)
                out.put("outcome", eval.outcome.name)
            }
            "dismissIssue" -> {
                graph.playbackRuntime.dismissIssue()
                out.put("ok", true)
            }
            "addLocalSource" -> {
                val id = params["id"] ?: "local-test"
                val path = params["path"] ?: error("missing path")
                val cfg = FileSourceConfig(id = id, kind = FileSourceKind.LOCAL_FOLDER, displayName = params["name"] ?: id, rootPath = path)
                val entries = graph.filesController.addAndLoadSourceSync(cfg, pathOverride = path)
                out.put("ok", true)
                out.put("entryCount", entries.size)
            }
            "addSmbSource" -> {
                val id = params["id"] ?: "smb-test"
                val cfg = FileSourceConfig(
                    id = id,
                    kind = FileSourceKind.SMB,
                    displayName = params["name"] ?: id,
                    scheme = "smb",
                    host = params["host"] ?: error("missing host"),
                    port = params["port"]?.toIntOrNull() ?: 445,
                    shareName = params["share"] ?: error("missing share"),
                    username = (params["user"] ?: params["username"]).orEmpty()
                )
                val password = params["pass"] ?: params["password"]
                val entries = graph.filesController.addAndLoadSourceSync(
                    config = cfg,
                    password = password,
                    pathOverride = params["path"].orEmpty()
                )
                out.put("ok", true)
                out.put("entryCount", entries.size)
                val names = JSONArray()
                entries.take(30).forEach { names.put(it.name) }
                out.put("entries", names)
            }
            "addWebDavSource" -> {
                val id = params["id"] ?: "webdav-test"
                val baseUrl = params["baseUrl"] ?: error("missing baseUrl")
                val uri = URI(baseUrl)
                val scheme = uri.scheme ?: "http"
                val defaultPort = if (scheme.equals("https", ignoreCase = true)) 443 else 80
                val cfg = FileSourceConfig(
                    id = id,
                    kind = FileSourceKind.WEBDAV,
                    displayName = params["name"] ?: id,
                    scheme = scheme,
                    host = uri.host ?: "localhost",
                    port = if (uri.port > 0) uri.port else defaultPort,
                    rootPath = uri.rawPath.ifBlank { "/" },
                    username = (params["user"] ?: params["username"]).orEmpty()
                )
                val password = params["pass"] ?: params["password"]
                val entries = graph.filesController.addAndLoadSourceSync(
                    config = cfg,
                    password = password,
                    pathOverride = params["path"].orEmpty()
                )
                out.put("ok", true)
                out.put("entryCount", entries.size)
                val names = JSONArray()
                entries.take(30).forEach { names.put(it.name) }
                out.put("entries", names)
            }
            "setFileSort" -> {
                val key = runCatching { FileSortKey.valueOf(params["sortKey"].orEmpty().uppercase()) }.getOrDefault(FileSortKey.NAME)
                graph.filesController.setSort(key, params["ascending"]?.toBooleanStrictOrNull() ?: true)
                out.put("ok", true)
            }
            "probeByteSource" -> {
                val sourceId = params["sourceId"] ?: error("missing sourceId")
                val path = params["path"] ?: error("missing path")
                val srcCfg = graph.filesController.state.value.sources.firstOrNull { it.id == sourceId }
                    ?: error("source not found: $sourceId")
                val dummyEntry = com.xiongzhipeng.enchron.medialibrary.MediaFileEntry(
                    id = "$sourceId:$path",
                    sourceId = sourceId,
                    sourceKind = srcCfg.kind,
                    name = File(path).name,
                    path = path,
                    isDirectory = false
                )
                val byteSource = graph.filesController.openByteSourceFor(dummyEntry) ?: error("cannot open byte source")
                byteSource.use { bs ->
                    val cb = object : NativeByteSourceCallback {
                        override fun readAt(offset: Long, buffer: ByteArray, length: Int): Int = bs.readAt(offset, buffer, 0, length)
                        override fun isCancelled(): Boolean = false
                    }
                    val ff = NativeFfmpegSession.openByteSource(cb, bs.declaredLength ?: -1L)
                    if (ff == null) {
                        bs.discardContainerIndexOpen()
                        error("ffmpeg openByteSource failed")
                    }
                    bs.finishContainerIndexOpen()
                    ff.use { session ->
                        val p = session.probe()
                        out.put("ok", true)
                        out.put("containerFormat", p.containerFormat)
                        out.put("durationUs", p.durationUs)
                        out.put("videoCount", p.videoStreams.size)
                        out.put("audioCount", p.audioStreams.size)
                        out.put("subtitleCount", p.subtitleStreams.size)
                        out.put("width", p.videoStreams.firstOrNull()?.width ?: 0)
                        out.put("height", p.videoStreams.firstOrNull()?.height ?: 0)
                        out.put("videoCodec", p.videoStreams.firstOrNull()?.codecName.orEmpty())
                    }
                }
            }
            "connectMediaServer" -> {
                val id = params["id"] ?: "srv-1"
                val kind = runCatching { MediaServerKind.valueOf(params["kind"].orEmpty().uppercase()) }.getOrDefault(MediaServerKind.EMBY)
                val baseUrl = params["baseUrl"] ?: error("missing baseUrl")
                val cfg = MediaServerConfig(id = id, kind = kind, displayName = params["name"] ?: id, baseUrl = baseUrl, userId = params["userId"].orEmpty())
                var token = params["token"].orEmpty()
                var userId = params["userId"].orEmpty()
                if (token.isBlank() && (kind == MediaServerKind.EMBY || kind == MediaServerKind.JELLYFIN)) {
                    val auth = MediaBrowserClient(cfg, null, graph.trustPolicy, graph.cleartextPolicy)
                        .authenticateByName(params["username"].orEmpty(), params["password"].orEmpty())
                    token = auth.accessToken
                    userId = auth.userId
                }
                val synced = graph.mediaServerController.connectAndLoadServerSync(
                    config = cfg,
                    accessToken = token,
                    username = params["username"].orEmpty(),
                    userId = userId
                )
                val resolvedCfg = cfg.copy(userId = userId)
                if (kind == MediaServerKind.EMBY || kind == MediaServerKind.JELLYFIN) {
                    val client = MediaBrowserClient(resolvedCfg, token, graph.trustPolicy, graph.cleartextPolicy)
                    val libs = synced.libraries
                    val items = synced.items
                    out.put("ok", true)
                    out.put("libraryCount", libs.size)
                    out.put("itemCount", items.size)
                    val firstPlayable = items.firstOrNull { it.versions.isNotEmpty() }
                    if (firstPlayable != null) {
                        out.put("firstItemId", firstPlayable.id)
                        out.put("firstItemTitle", firstPlayable.title)
                        val ver = firstPlayable.versions.first()
                        val bs = client.openStreamByteSource(ver)
                        bs.use { source ->
                            val cb = object : NativeByteSourceCallback {
                                override fun readAt(offset: Long, buffer: ByteArray, length: Int): Int = source.readAt(offset, buffer, 0, length)
                                override fun isCancelled(): Boolean = false
                            }
                            NativeFfmpegSession.openByteSource(cb, source.declaredLength ?: -1L)?.use { sess ->
                                val pr = sess.probe()
                                out.put("probeContainer", pr.containerFormat)
                                out.put("probeDurationUs", pr.durationUs)
                                out.put("probeWidth", pr.videoStreams.firstOrNull()?.width ?: 0)
                                out.put("probeHeight", pr.videoStreams.firstOrNull()?.height ?: 0)
                                out.put("probeVideoCodec", pr.videoStreams.firstOrNull()?.codecName.orEmpty())
                            }
                        }
                    }
                } else {
                    out.put("ok", true)
                }
            }
            "putArtwork" -> {
                val key = params["key"] ?: "test-art"
                val keyPrefix = params["keyPrefix"]
                val count = params["count"]?.toIntOrNull()?.coerceIn(1, 256) ?: 1
                val hasAlpha = params["alpha"]?.toBooleanStrictOrNull() ?: false
                val rawBytes = ByteArray(128) { 7 }
                var lastKey = key
                if (keyPrefix != null && count > 1) {
                    for (idx in 0 until count) {
                        lastKey = "%s%02d".format(keyPrefix, idx)
                        graph.artworkStore.putRaw(lastKey, rawBytes, hasAlpha)
                    }
                } else {
                    for (idx in 0 until count) {
                        lastKey = if (count == 1) key else "$key-$idx"
                        graph.artworkStore.putRaw(lastKey, rawBytes, hasAlpha)
                    }
                }
                out.put("ok", true)
                out.put("count", count)
                out.put("format", graph.artworkStore.diskFormatForKey(lastKey)?.name.orEmpty())
                out.put("diskBytes", graph.artworkStore.totalDiskBytes())
            }
            "clearArtwork" -> {
                graph.artworkStore.clear()
                out.put("ok", true)
                out.put("diskBytes", graph.artworkStore.totalDiskBytes())
            }
            "moonlightGenerateIdentity" -> {
                val id = graph.moonlightCoordinator.ensureClientIdentity()
                out.put("ok", id.ok)
                out.put("certLength", id.certPem.length)
                out.put("signatureHexLength", id.signatureHex.length)
            }
            "moonlightProbeHost" -> {
                val addr = params["address"] ?: error("missing address")
                val port = params["port"]?.toIntOrNull() ?: 47989
                val rec = graph.moonlightCoordinator.addOrProbeHost(addr, port)
                out.put("ok", rec != null)
                if (rec != null) {
                    out.put("hostId", rec.id)
                    out.put("hostname", rec.displayName)
                    out.put("paired", rec.paired)
                    out.put("httpsPort", rec.httpsPort)
                    out.put("appVersion", rec.appVersion)
                    out.put("serverCodecModeSupport", rec.serverCodecModeSupport)
                }
            }
            "moonlightPair" -> {
                val hostId = params["hostId"] ?: error("missing hostId")
                val pin = params["pin"]
                val ok = graph.moonlightCoordinator.pairHost(hostId, pin)
                out.put("ok", ok)
            }
            "moonlightApps" -> {
                val hostId = params["hostId"] ?: error("missing hostId")
                val apps = graph.moonlightCoordinator.refreshAppList(hostId)
                out.put("ok", apps.isNotEmpty())
                val arr = JSONArray()
                apps.forEach { a ->
                    arr.put(JSONObject().put("id", a.id).put("title", a.title).put("hdr", a.isHdrSupported))
                }
                out.put("apps", arr)
            }
            "moonlightSettings" -> {
                val cur = graph.moonlightCoordinator.settingsStore.current()
                val next = MoonlightStreamSettings(
                    width = params["width"]?.toIntOrNull() ?: cur.width,
                    height = params["height"]?.toIntOrNull() ?: cur.height,
                    fps = params["fps"]?.toIntOrNull() ?: cur.fps,
                    bitrateKbps = params["bitrate"]?.toIntOrNull() ?: cur.bitrateKbps,
                    codecPreference = params["codec"]?.let { runCatching { MoonlightCodecPreference.valueOf(it.uppercase()) }.getOrNull() } ?: cur.codecPreference,
                    enableHdr = params["hdr"]?.toBooleanStrictOrNull() ?: cur.enableHdr
                )
                graph.moonlightCoordinator.updateSettings(next)
                out.put("ok", true)
            }
            "moonlightStart" -> {
                val hostId = params["hostId"] ?: error("missing hostId")
                val appId = params["appId"]?.toIntOrNull() ?: error("missing appId")
                val appTitle = params["title"] ?: "Desktop"
                val pres = params["presentation"]?.let { runCatching { PlaybackPresentation.valueOf(it.uppercase()) }.getOrNull() } ?: PlaybackPresentation.WINDOW
                val env = params["environment"]?.let { runCatching { CinemaEnvironmentId.valueOf(it.uppercase()) }.getOrNull() }
                if (env != null) graph.playbackRuntime.setEnvironment(env)
                graph.moonlightCoordinator.startStream(hostId, MoonlightAppEntry(appId, appTitle), pres)
                if (pres.usesImmersiveStage) {
                    graph.containerCoordinator.openImmersiveStage(pres)
                } else {
                    graph.containerCoordinator.openPlayerWindow()
                }
                out.put("ok", true)
            }
            "moonlightDisconnect" -> {
                val quit = params["quit"]?.toBooleanStrictOrNull() ?: false
                graph.moonlightCoordinator.disconnectStream(quitHostApp = quit)
                graph.playbackRuntime.endExternalVideoSession()
                graph.containerCoordinator.closePlayerWindowToBrowse()
                out.put("ok", true)
            }
            "moonlightSendInput" -> {
                val kind = params["kind"].orEmpty()
                val rc = when (kind) {
                    "mouseMove" -> NativeMoonlightClient.sendMouseMove(
                        (params["dx"]?.toIntOrNull() ?: 10).toShort(),
                        (params["dy"]?.toIntOrNull() ?: 5).toShort()
                    )
                    "keyDown" -> NativeMoonlightClient.sendKeyboardEvent(
                        (params["vk"]?.toIntOrNull() ?: 0x41).toShort(),
                        NativeMoonlightClient.KEY_ACTION_DOWN,
                        0
                    )
                    "keyUp" -> NativeMoonlightClient.sendKeyboardEvent(
                        (params["vk"]?.toIntOrNull() ?: 0x41).toShort(),
                        NativeMoonlightClient.KEY_ACTION_UP,
                        0
                    )
                    "summonControls" -> {
                        graph.playbackRuntime.summonControls()
                        0
                    }
                    else -> 0
                }
                out.put("ok", rc == 0)
            }
            "armTransitionTrace" -> {
                out.put("ok", true)
                out.put("trace", DebugTransitionTraceRing.arm())
            }
            "disarmTransitionTrace" -> {
                out.put("ok", true)
                out.put("trace", DebugTransitionTraceRing.disarm())
            }
            "fetchTransitionTraceSnapshot" -> {
                out.put("ok", true)
                out.put("trace", DebugTransitionTraceRing.snapshot())
            }
            "audioOutputProbe", "audioSelfTest" -> {
                if (params["reset"] == "true") {
                    DebugAudioPcmMeter.reset()
                }
                out.put("ok", true)
                out.put("audio", DebugAudioPcmMeter.snapshot())
            }
            "viewingStorageProbe" -> {
                val records = graph.playbackRuntime.viewingStateStore.allRecords()
                val arr = JSONArray()
                records.forEach { r ->
                    arr.put(
                        JSONObject()
                            .put("mediaId", r.mediaId)
                            .put("positionUs", r.positionUs)
                            .put("durationUs", r.durationUs)
                            .put("watched", r.watched)
                            .put("updatedAtEpochMs", r.updatedAtEpochMs)
                    )
                }
                val digest = MessageDigest.getInstance("SHA-256")
                    .digest(arr.toString().toByteArray(StandardCharsets.UTF_8))
                    .joinToString("") { "%02x".format(it) }
                out.put("ok", true)
                out.put("viewingStateCount", records.size)
                out.put("viewingStates", arr)
                out.put("artworkDiskBytes", graph.artworkStore.totalDiskBytes())
                out.put("trustedPinCount", graph.pinStore.allPins().size)
                out.put("storageDigest", "sha256:$digest")
            }
            "artworkProbe" -> {
                out.put("ok", true)
                out.put("artworkDiskBytes", graph.artworkStore.totalDiskBytes())
            }
            "listMenuItems" -> {
                val snap = graph.playbackRuntime.currentPipelineSnapshot()
                val family = params["family"].orEmpty().lowercase()
                val items = JSONArray()
                when (family) {
                    "audio" -> snap.metadata.audioTracks.forEach { t ->
                        items.put(JSONObject().put("id", t.streamIndex.toString()).put("label", "${t.language} (${t.codecName})").put("selected", t.streamIndex == snap.selectedAudioStreamIndex))
                    }
                    "subtitles" -> {
                        items.put(JSONObject().put("id", "-1").put("label", "Off").put("selected", snap.selectedSubtitleStreamIndex == -1))
                        snap.metadata.subtitleTracks.forEach { t ->
                            items.put(JSONObject().put("id", t.streamIndex.toString()).put("label", "${t.language} (${t.codecName})").put("selected", t.streamIndex == snap.selectedSubtitleStreamIndex))
                        }
                    }
                    "speed" -> listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f).forEach { r ->
                        items.put(JSONObject().put("id", r.toString()).put("label", "${r}x").put("selected", snap.playbackRate == r))
                    }
                    else -> {
                        PlayerMenuRoute.entries.forEach { route ->
                            items.put(JSONObject().put("id", route.name).put("label", route.name))
                        }
                    }
                }
                out.put("ok", true)
                out.put("family", family)
                out.put("items", items)
            }
            "selectMenuItem" -> {
                val family = params["family"].orEmpty().lowercase()
                val target = params["target"].orEmpty()
                val ok = when (family) {
                    "audio" -> target.toIntOrNull()?.let { graph.playbackRuntime.selectAudioTrack(it) } ?: false
                    "subtitles" -> target.toIntOrNull()?.let { graph.playbackRuntime.selectSubtitleTrack(it) } ?: false
                    "speed" -> target.toFloatOrNull()?.let { graph.playbackRuntime.setPlaybackRate(it); true } ?: false
                    else -> {
                        val route = runCatching { PlayerMenuRoute.valueOf(target.uppercase()) }.getOrNull()
                        if (route != null) {
                            graph.playbackRuntime.openMenu(route)
                            true
                        } else {
                            false
                        }
                    }
                }
                out.put("ok", ok)
                out.put("family", family)
                out.put("target", target)
            }
            "listLibrary" -> {
                val fs = graph.filesController.state.value
                val sources = JSONArray()
                fs.sources.forEach { s ->
                    sources.put(JSONObject().put("id", s.id).put("name", s.displayName).put("kind", s.kind.name).put("rootPath", s.rootPath))
                }
                val entries = JSONArray()
                fs.entries.forEach { e ->
                    entries.put(JSONObject().put("name", e.name).put("path", e.path).put("isDirectory", e.isDirectory))
                }
                out.put("ok", true)
                out.put("sources", sources)
                out.put("entries", entries)
            }
            "libraryModel" -> {
                val libraryState = graph.libraryController.state.value
                val folders = JSONArray()
                libraryState.snapshot.folders.forEach { folder ->
                    folders.put(
                        JSONObject()
                            .put("id", folder.id)
                            .put("name", folder.name)
                            .put("parentId", folder.parentId ?: JSONObject.NULL)
                    )
                }
                val references = JSONArray()
                libraryState.references.forEach { reference ->
                    references.put(
                        JSONObject()
                            .put("id", reference.id)
                            .put("name", reference.name)
                            .put("sourceId", reference.sourceId)
                            .put("path", reference.path)
                            .put("contentUri", reference.contentUri ?: JSONObject.NULL)
                            .put("locator", reference.locator()?.javaClass?.simpleName.orEmpty())
                    )
                }
                out.put("ok", true)
                out.put("currentFolderId", libraryState.currentFolderId ?: JSONObject.NULL)
                out.put("libraryMode", libraryState.libraryMode)
                out.put("folders", folders)
                out.put("references", references)
                out.put("folderCount", libraryState.snapshot.folders.size)
                out.put("referenceCount", references.length())
                out.put("totalReferenceCount", libraryState.snapshot.entries.size)
                out.put("importedDirectoryCount", libraryState.snapshot.importedDirectories.size)
            }
            "clearMediaLibrary" -> {
                graph.resetCleanState(keepSources = true, resetLibrary = true)
                out.put("ok", true)
            }
            "importStagedFiles", "importStagedFolder" -> {
                val dirPath = params["path"] ?: "/sdcard/Download/EnchronTestMedia"
                val id = params["id"] ?: "local-staged"
                val name = params["name"] ?: "Staged Fixtures"
                val cfg = FileSourceConfig(
                    id = id,
                    displayName = name,
                    kind = FileSourceKind.LOCAL_FOLDER,
                    rootPath = dirPath
                )
                val entries = graph.filesController.addAndLoadSourceSync(cfg, pathOverride = dirPath)
                out.put("ok", File(dirPath).exists())
                out.put("path", dirPath)
                out.put("entryCount", entries.size)
            }
            "leavePlayback" -> {
                graph.playbackRuntime.stopPlayback()
                graph.containerCoordinator.closePlayerWindowToBrowse()
                out.put("ok", true)
            }
            "playMedia" -> {
                val path = params["path"].orEmpty()
                val title = params["title"] ?: File(path).name
                val scopeKey = TrackPreferenceScope.scopeKeyForTitle("local", title)
                val item = PlaybackQueueItem(
                    id = "local:$path",
                    title = title,
                    originKind = MediaOriginKind.LOCAL_FILE,
                    localPath = path,
                    seriesScopeKey = scopeKey
                )
                DebugAudioPcmMeter.reset()
                val ok = graph.playbackRuntime.enqueueAndPlay(listOf(item), autoPlay = true)
                if (ok) {
                    val effectivePres = graph.playbackRuntime.uiState.value.presentation
                    if (effectivePres.usesImmersiveStage) {
                        graph.containerCoordinator.openImmersiveStage(effectivePres)
                    } else {
                        graph.containerCoordinator.openPlayerWindow()
                    }
                }
                out.put("ok", ok)
                out.put("path", path)
            }
            "enterSpatial" -> {
                val envName = params["environment"]?.uppercase()
                val env = envName?.let { runCatching { CinemaEnvironmentId.valueOf(it) }.getOrNull() }
                val target = graph.containerCoordinator.transitionToImmersiveStage(env, null)
                    ?: graph.playbackRuntime.uiState.value.presentation
                out.put("ok", true)
                out.put("presentation", target.name)
            }
            "exitSpatial" -> {
                val target = graph.playbackRuntime.exitImmersive()
                graph.containerCoordinator.exitImmersiveStageToPlayerWindow()
                out.put("ok", true)
                out.put("presentation", target.name)
            }
            "seekNormalized" -> {
                val ratio = (params["ratio"]?.toDoubleOrNull() ?: 0.5).coerceIn(0.0, 0.99)
                val dur = graph.playbackRuntime.currentPipelineSnapshot().durationUs
                val targetUs = (dur.toDouble() * ratio).toLong()
                graph.playbackRuntime.seekTo(targetUs)
                out.put("ok", dur > 0L)
                out.put("targetUs", targetUs)
            }
            "applyFormat", "setStereoLayout" -> {
                val cur = graph.playbackRuntime.uiState.value.pipeline.pictureFormat
                val proj = params["projection"]?.uppercase()?.let { runCatching { VideoProjectionKind.valueOf(it) }.getOrNull() }
                    ?: cur.projectionKind
                val pack = (params["packing"] ?: params["layout"])?.uppercase()?.let { runCatching { VideoViewPackingKind.valueOf(it) }.getOrNull() }
                    ?: cur.viewPackingKind
                graph.playbackRuntime.setPictureFormat(cur.copy(projectionKind = proj, viewPackingKind = pack, isUserOverride = true))
                out.put("ok", true)
                out.put("projection", proj.name)
                out.put("packing", pack.name)
            }
            "playbackProbe" -> {
                val pb = graph.playbackRuntime.uiState.value
                val snap = graph.playbackRuntime.currentPipelineSnapshot()
                out.put("ok", true)
                out.put("audio", DebugAudioPcmMeter.snapshot())
                out.put("transitionTrace", DebugTransitionTraceRing.snapshot())
                putResourceCounters(out, computeInflightSeekGeneration(pb.isActive, snap))
            }
            "trustCertificate" -> {
                val host = params["host"].orEmpty()
                val fp = params["fingerprint"].orEmpty()
                if (host.isNotBlank() && fp.isNotBlank()) {
                    graph.pinStore.trustFingerprint(host, fp)
                }
                out.put("ok", host.isNotBlank() && fp.isNotBlank())
            }
            "embySignIn" -> {
                val baseUrl = params["baseUrl"].orEmpty()
                val user = params["username"].orEmpty()
                val pass = params["password"].orEmpty()
                val cfg = MediaServerConfig(
                    id = "emby-debug",
                    displayName = "Emby Debug",
                    kind = MediaServerKind.EMBY,
                    baseUrl = baseUrl,
                    userId = ""
                )
                val auth = runCatching {
                    MediaBrowserClient(cfg, null, graph.trustPolicy, graph.cleartextPolicy)
                        .authenticateByName(user, pass)
                }
                out.put("ok", auth.isSuccess)
                if (auth.isSuccess) {
                    val result = auth.getOrThrow()
                    val synced = runCatching {
                        graph.mediaServerController.connectAndLoadServerSync(
                            config = cfg,
                            accessToken = result.accessToken,
                            username = user,
                            userId = result.userId
                        )
                    }.getOrNull()
                    out.put("userId", result.userId)
                    out.put("libraryCount", synced?.libraries?.size ?: 0)
                    out.put("itemCount", synced?.items?.size ?: 0)
                } else {
                    out.put("error", auth.exceptionOrNull()?.message ?: "auth failed")
                }
            }
            "simulateScreenOff" -> {
                graph.containerCoordinator.dispatch(ResidencyAction.ScreenOffLock)
                out.put("ok", true)
            }
            "simulateUserPresent" -> {
                graph.containerCoordinator.dispatch(ResidencyAction.ReturnToForeground(isInteractive = true))
                out.put("ok", true)
            }
            "simulatePlayerWindowBackground" -> {
                graph.containerCoordinator.dispatch(
                    ResidencyAction.ContainerUnstagedOrStopped(
                        kind = ContainerKind.PLAYER_WINDOW,
                        isInteractive = true
                    )
                )
                out.put("ok", true)
            }
            "simulateStageHomeExit" -> {
                graph.containerCoordinator.dispatch(
                    ResidencyAction.ContainerUnstagedOrStopped(
                        kind = ContainerKind.IMMERSIVE_STAGE,
                        isInteractive = true
                    )
                )
                out.put("ok", true)
            }
            "simulatePlayerWindowClose" -> {
                graph.containerCoordinator.dispatch(
                    ResidencyAction.ContainerDestroyed(
                        kind = ContainerKind.PLAYER_WINDOW,
                        isFinishing = true
                    )
                )
                out.put("ok", true)
            }
            "simulateOrphanStubRecovery" -> {
                graph.containerCoordinator.dispatch(
                    ResidencyAction.ColdOrphanContainerDetected(ContainerKind.PLAYER_WINDOW)
                )
                out.put("ok", true)
            }
            "surfaceGesture" -> {
                val action = params["action"]?.lowercase() ?: "tap"
                val owner = java.util.UUID.randomUUID()
                when (action) {
                    "tap" -> {
                        graph.playbackRuntime.beginSurfaceGesture(owner)
                        graph.playbackRuntime.endSurfaceGesture(owner)
                    }
                    "doubletap" -> {
                        graph.playbackRuntime.beginSurfaceGesture(owner)
                        graph.playbackRuntime.endSurfaceGesture(owner)
                        Thread.sleep(60L)
                        graph.playbackRuntime.beginSurfaceGesture(owner)
                        graph.playbackRuntime.endSurfaceGesture(owner)
                    }
                    "hold" -> {
                        val holdMs = params["holdMs"]?.toLongOrNull()?.coerceIn(400L, 3000L) ?: 450L
                        val release = params["release"]?.toBooleanStrictOrNull() ?: true
                        graph.playbackRuntime.beginSurfaceGesture(owner)
                        Thread.sleep(holdMs)
                        out.put("phaseDuringHold", graph.playbackRuntime.uiState.value.surfaceGesturePhase.name)
                        out.put("rateDuringHold", graph.playbackRuntime.currentPipelineSnapshot().playbackRate.toDouble())
                        if (release) {
                            graph.playbackRuntime.endSurfaceGesture(owner)
                        }
                    }
                    "drag" -> {
                        val dx = params["dx"]?.toDoubleOrNull() ?: 300.0
                        val dy = params["dy"]?.toDoubleOrNull() ?: 0.0
                        val release = params["release"]?.toBooleanStrictOrNull() ?: true
                        graph.playbackRuntime.beginSurfaceGesture(owner)
                        graph.playbackRuntime.updateSurfaceGesture(dx, dy, owner)
                        val preview = graph.playbackRuntime.uiState.value.surfaceGesturePreview
                        out.put("previewOriginSeconds", preview?.originSeconds ?: -1.0)
                        out.put("previewTargetSeconds", preview?.targetSeconds ?: -1.0)
                        out.put("previewOffsetSeconds", preview?.offsetSeconds ?: 0.0)
                        if (release) {
                            graph.playbackRuntime.endSurfaceGesture(owner)
                        }
                    }
                    "cancel" -> graph.playbackRuntime.cancelSurfaceGesture()
                }
                out.put("ok", true)
            }
            else -> {
                out.put("ok", false)
                out.put("error", "Unknown verb: $verb")
            }
        }
    }

    fun buildSnapshot(): JSONObject {
        val root = JSONObject()
        root.put("applicationId", BuildConfig.APPLICATION_ID)
        root.put("buildType", BuildConfig.BUILD_TYPE)
        root.put("versionName", BuildConfig.VERSION_NAME)
        root.put("resetCount", resetCounter.get())
        root.put("lastCommand", lastCommand.get())

        val ctx = appContextRef
        val graph = ctx?.let { EnchronAppGraph.get(it).also { g -> g.ensurePrewarmed() } }
        root.put("containerState", graph?.containerCoordinator?.activeContainer?.value ?: "browse_window")
        root.put("selectedTab", graph?.selectedTab?.value?.name ?: "FILES")

        val nativeObj = JSONObject()
        try {
            val versions = NativeMediaRuntime.probeVersions()
            nativeObj.put("loaded", true)
            nativeObj.put("ffmpeg", versions.ffmpeg)
            nativeObj.put("libass", versions.libass)
            nativeObj.put("freetype", versions.freetype)
            nativeObj.put("harfbuzz", versions.harfbuzz)
            nativeObj.put("libbluray", versions.libbluray)
            nativeObj.put("libsmb2Ready", versions.libsmb2Ready)
            nativeObj.put("openssl", versions.openssl)
            nativeObj.put("opus", versions.opus)
            nativeObj.put("moonlightCoreReady", versions.moonlightCoreReady)
        } catch (t: Throwable) {
            nativeObj.put("loaded", false)
            nativeObj.put("error", t.message ?: t.javaClass.name)
        }
        root.put("nativeLibraries", nativeObj)

        var inflightSeekGeneration = 0
        if (graph != null) {
            val pb = graph.playbackRuntime.uiState.value
            val p = graph.playbackRuntime.currentPipelineSnapshot()
            inflightSeekGeneration = computeInflightSeekGeneration(pb.isActive, p)
            val pbObj = JSONObject()
            pbObj.put("isActive", pb.isActive)
            pbObj.put("queueSize", pb.queue.size)
            pbObj.put("queueIndex", pb.currentQueueIndex)
            pbObj.put("currentTitle", pb.currentItem?.title.orEmpty())
            pbObj.put("presentation", pb.presentation.name)
            pbObj.put("environment", pb.environment.name)
            pbObj.put("appearance", pb.appearance.name)
            pbObj.put("reflectionLod", pb.reflectionLod.toDouble())
            pbObj.put("reflectionGain", pb.reflectionGain.toDouble())
            pbObj.put("controlsVisible", pb.controlsVisible)
            pbObj.put("playbackShortcutsEnabled", pb.playbackShortcutsEnabled)
            pbObj.put("holdPlaybackSpeed", pb.holdPlaybackSpeed.toDouble())
            pbObj.put("surfaceGesturePhase", pb.surfaceGesturePhase.name)
            pbObj.put("surfaceGesturePreviewOffset", pb.surfaceGesturePreview?.offsetSeconds ?: 0.0)
            pbObj.put("precisionTimelineExpanded", pb.precisionTimelineExpanded)
            pbObj.put("activeMenu", pb.activeMenu.name)
            pbObj.put("isPlaybackLocked", pb.isPlaybackLocked)
            pbObj.put("activeIssueCode", pb.activeIssue?.code ?: "")
            val availability = pb.transportAvailability
            val loadingVisible = WindowPlaybackLoadingVisibility.shouldShow(
                hasPlaybackError = pb.activeIssue != null,
                loadingVisibility = if (pb.loadingStage != null) {
                    PlaybackLoadingVisibility.LOADING
                } else {
                    PlaybackLoadingVisibility.NONE
                },
                isPresentationTransitionActive = pb.isPresentationTransitionActive
            )
            pbObj.put("settledPresentation", pb.settledPresentation.name)
            pbObj.put("presentationTransitionActive", pb.isPresentationTransitionActive)
            pbObj.put("visualCutoverMayBegin", pb.visualCutoverMayBegin)
            pbObj.put(
                "preparedEnvironments",
                JSONArray(com.xiongzhipeng.enchron.playback.EnvironmentSceneRepository.shared.preparedEnvironments.value.map { it.name })
            )
            pbObj.put(
                "loadingEnvironments",
                JSONArray(com.xiongzhipeng.enchron.playback.EnvironmentSceneRepository.shared.loadingEnvironments.value.map { it.name })
            )
            pbObj.put("status", p.status.name)
            pbObj.put("endReason", p.endReason?.name ?: "")
            pbObj.put("endBehavior", pb.endBehavior.name)
            pbObj.put("primaryTransportAction", availability.primaryAction.name)
            pbObj.put("primaryTransportEnabled", availability.primaryActionEnabled)
            pbObj.put("canSkipForward", availability.canSkipForward)
            pbObj.put("loadingStage", pb.loadingStage?.name ?: "")
            pbObj.put("loadingVisible", loadingVisible)
            pbObj.put("isOpening", p.isOpening)
            pbObj.put("isSeekInProgress", p.isSeekInProgress)
            putResourceCounters(pbObj, inflightSeekGeneration)
            pbObj.put("isStarved", p.isStarved)
            pbObj.put("sourceReadBytesPerSecond", p.sourceReadBytesPerSecond ?: JSONObject.NULL)
            pbObj.put("sourceReadPendingSeconds", p.sourceReadPendingSeconds)
            pbObj.put("epoch", p.epoch)
            pbObj.put("positionUs", p.positionUs)
            pbObj.put("durationUs", p.durationUs)
            pbObj.put("audioClockUs", p.audioClockUs)
            pbObj.put("displayedPtsUs", p.displayedPtsUs)
            pbObj.put("playbackRate", p.playbackRate.toDouble())
            pbObj.put("decodedVideoFrames", p.decodedVideoFrames)
            pbObj.put("droppedVideoFrames", p.droppedVideoFrames)
            pbObj.put("deliveryLagMs", p.deliveryLagMs)
            pbObj.put("activeVideoCodec", p.activeVideoCodec)
            pbObj.put("readVideoPackets", p.readVideoPackets)
            pbObj.put("queuedVideoPackets", p.queuedVideoPackets)
            pbObj.put("lastVideoPacketStatus", p.lastVideoPacketStatus)
            pbObj.put("lastCodecOutputCode", p.lastCodecOutputCode)
            pbObj.put("surfaceOwner", p.surfaceOwner.name)
            pbObj.put("surfaceSwitchFallbackCount", p.surfaceSwitchFallbackCount)
            pbObj.put("selectedAudioStreamIndex", p.selectedAudioStreamIndex)
            pbObj.put("selectedSubtitleStreamIndex", p.selectedSubtitleStreamIndex)
            pbObj.put("subtitleOutcome", p.subtitleOutcome.name)
            pbObj.put("activeSubtitleChangeId", p.activeSubtitleChangeId)
            pbObj.put("containerFormat", p.metadata.containerFormat)
            pbObj.put("width", p.metadata.width)
            pbObj.put("height", p.metadata.height)
            pbObj.put("fps", p.metadata.fps)
            pbObj.put("videoCodec", p.metadata.videoCodec)
            pbObj.put("audioTrackCount", p.metadata.audioTracks.size)
            pbObj.put("subtitleTrackCount", p.metadata.subtitleTracks.size)
            pbObj.put("fontAttachmentCount", p.metadata.fontAttachmentCount)
            pbObj.put("bluRayPlaylistId", p.metadata.bluRayPlaylistId ?: -1)
            pbObj.put("projectionKind", p.pictureFormat.projectionKind.name)
            pbObj.put("viewPackingKind", p.pictureFormat.viewPackingKind.name)
            pbObj.put("horizontalFieldOfViewDegrees", p.pictureFormat.horizontalFieldOfViewDegrees)
            pbObj.put("formatProvenance", if (p.pictureFormat.isUserOverride) "userOverride" else "source")
            pbObj.put("formatPreferenceCount", graph.playbackRuntime.formatPreferenceStore.allRecords().size)
            pbObj.put("isHdr", p.pictureFormat.isHdr)
            pbObj.put("dolbyVisionProfile", p.pictureFormat.dolbyVisionProfile)
            pbObj.put("dynamicRangeMode", p.dynamicRangeMode)
            pbObj.put("renderPath", com.xiongzhipeng.enchron.playback.RenderDiagnostics.lastRenderPath)
            pbObj.put("windowContainerWidthPx", com.xiongzhipeng.enchron.playback.RenderDiagnostics.lastContainerWidthPx)
            pbObj.put("windowContainerHeightPx", com.xiongzhipeng.enchron.playback.RenderDiagnostics.lastContainerHeightPx)
            pbObj.put("availableWidthMeters", com.xiongzhipeng.enchron.playback.RenderDiagnostics.lastAvailableWidthMeters.toDouble())
            pbObj.put("availableHeightMeters", com.xiongzhipeng.enchron.playback.RenderDiagnostics.lastAvailableHeightMeters.toDouble())
            pbObj.put("surfaceWidthMeters", com.xiongzhipeng.enchron.playback.RenderDiagnostics.lastSurfaceWidthMeters.toDouble())
            pbObj.put("surfaceHeightMeters", com.xiongzhipeng.enchron.playback.RenderDiagnostics.lastSurfaceHeightMeters.toDouble())
            pbObj.put("surfaceCenterZ", com.xiongzhipeng.enchron.playback.RenderDiagnostics.lastSurfaceCenterZ.toDouble())
            pbObj.put("subtitleCenterY", com.xiongzhipeng.enchron.playback.RenderDiagnostics.lastSubtitleCenterY.toDouble())
            pbObj.put("subtitleBottomY", com.xiongzhipeng.enchron.playback.RenderDiagnostics.lastSubtitleBottomY.toDouble())
            pbObj.put("subtitleReservedBottomFraction", com.xiongzhipeng.enchron.playback.RenderDiagnostics.lastSubtitleReservedBottomFraction.toDouble())
            val geoPolicy = com.xiongzhipeng.enchron.playback.WindowPlaybackGeometryPolicy.resolveForUiState(pb)
            pbObj.put("windowGeometryAspectRatio", geoPolicy.aspectRatio.toDouble())
            pbObj.put("windowGeometryDefaultWidthDp", geoPolicy.defaultWidthDp.toDouble())
            pbObj.put("windowGeometryDefaultHeightDp", geoPolicy.defaultHeightDp.toDouble())
            pbObj.put("failureKind", p.failureKind.name)
            pbObj.put("lastError", p.lastError ?: "")
            val placement = graph.playbackRuntime.uiState.value
            pbObj.put("dockedHeightMeters", placement.dockedHeightMeters.toDouble())
            pbObj.put("dockedDistanceMeters", placement.dockedDistanceMeters.toDouble())
            pbObj.put("dockedElevationDegrees", placement.dockedElevationDegrees.toDouble())
            for ((key, value) in StagePoseMetrics.values) {
                pbObj.put("stage" + key.replaceFirstChar { it.uppercase() }, value.toDouble())
            }
            val audioArr = JSONArray()
            p.metadata.audioTracks.forEach { t ->
                audioArr.put(JSONObject().put("index", t.streamIndex).put("lang", t.language).put("codec", t.codecName).put("channels", t.channels))
            }
            pbObj.put("audioTracks", audioArr)
            val subArr = JSONArray()
            p.metadata.subtitleTracks.forEach { t ->
                subArr.put(JSONObject().put("index", t.streamIndex).put("lang", t.language).put("codec", t.codecName).put("bitmap", t.isBitmap))
            }
            pbObj.put("subtitleTracks", subArr)
            root.put("playback", pbObj)

            val fs = graph.filesController.state.value
            val filesObj = JSONObject()
            filesObj.put("sourcesCount", fs.sources.size)
            filesObj.put("entriesCount", fs.entries.size)
            filesObj.put("sortKey", fs.sortKey.name)
            filesObj.put("currentPath", fs.currentLocation?.path.orEmpty())
            filesObj.put("errorMessage", fs.errorMessage.orEmpty())
            root.put("files", filesObj)

            val ms = graph.mediaServerController.state.value
            val srvObj = JSONObject()
            srvObj.put("serversCount", ms.servers.size)
            srvObj.put("librariesCount", ms.libraries.size)
            srvObj.put("itemsCount", ms.items.size)
            srvObj.put("continueWatchingCount", ms.continueWatching.size)
            srvObj.put("homeShelvesCount", ms.homeShelves.size)
            srvObj.put("hasDetailBundle", ms.detailBundle != null || ms.selectedItemDetail != null)
            srvObj.put("selectedServerId", ms.selectedServerId.orEmpty())
            srvObj.put("errorMessage", ms.errorMessage.orEmpty())
            root.put("mediaServers", srvObj)

            val libState = graph.libraryController.state.value
            val libObj = JSONObject()
            libObj.put("folderCount", libState.snapshot.folders.size)
            libObj.put("referenceCount", libState.snapshot.entries.size)
            libObj.put("libraryMode", libState.libraryMode)
            root.put("library", libObj)

            val prefs = graph.preferences.value
            val prefsObj = JSONObject()
            prefsObj.put("moonlightEnabled", prefs.moonlightEnabled)
            prefsObj.put("defaultSpeed", prefs.defaultSpeed.toDouble())
            prefsObj.put("resumePolicy", prefs.resumePolicy.name)
            prefsObj.put("endBehavior", prefs.endBehavior.name)
            prefsObj.put("defaultEnvironment", prefs.defaultEnvironment.name)
            prefsObj.put("tidalAppearance", prefs.tidalAppearance.name)
            prefsObj.put("lowerAmbientBrightness", prefs.lowerAmbientBrightness)
            prefsObj.put("autoHideSeconds", prefs.autoHideSeconds)
            root.put("preferences", prefsObj)

            val ml = graph.moonlightCoordinator.state.value
            val mlObj = JSONObject()
            mlObj.put("hostsCount", ml.hosts.size)
            mlObj.put("appsCount", ml.apps.size)
            mlObj.put("sessionState", ml.session.state.name)
            mlObj.put("stageName", ml.session.stageName)
            mlObj.put("decodedFrames", ml.session.decodedFrames)
            mlObj.put("droppedFrames", ml.session.droppedFrames)
            mlObj.put("audioFramesRendered", ml.session.audioFramesRendered)
            mlObj.put("rttMs", ml.session.rttMs)
            mlObj.put("hdrActive", ml.session.hdrActive)
            mlObj.put("width", ml.settings.width)
            mlObj.put("height", ml.settings.height)
            mlObj.put("fps", ml.settings.fps)
            mlObj.put("bitrateKbps", ml.settings.bitrateKbps)
            mlObj.put("codecPreference", ml.settings.codecPreference.name)
            mlObj.put("lastError", ml.session.lastError ?: "")
            root.put("moonlight", mlObj)

            root.put("artworkDiskBytes", graph.artworkStore.totalDiskBytes())
            root.put("trustedPinCount", graph.pinStore.allPins().size)
            root.put("viewingStateCount", graph.playbackRuntime.viewingStateStore.allRecords().size)
            root.put("audioMeter", DebugAudioPcmMeter.snapshot())
            root.put("transitionTrace", DebugTransitionTraceRing.snapshot())

            val res = graph.containerCoordinator.residencyState.value
            val resObj = JSONObject()
            resObj.put("phase", res.phase.name)
            resObj.put("appForeground", res.appForeground.name)
            resObj.put("browseVisible", res.browseVisible)
            resObj.put("playerWindowAlive", res.playerWindowAlive)
            resObj.put("stageAlive", res.stageAlive)
            resObj.put("environmentPreviewOpen", res.environmentPreviewOpen)
            resObj.put("audioActive", res.audioActive)
            resObj.put("internalTransition", res.internalTransition.name)
            resObj.put("hasActiveSession", res.hasActiveSession)
            resObj.put("orphanBlockedCount", res.orphanBlockedCount)
            root.put("residency", resObj)
        }
        putResourceCounters(root, inflightSeekGeneration)
        return root
    }

    private fun computeInflightSeekGeneration(
        isActive: Boolean,
        snap: com.xiongzhipeng.enchron.playbackcore.PlaybackPipelineSnapshot
    ): Int {
        if (!isActive || !snap.isSeekInProgress) {
            settledSeekEpoch = snap.epoch
            return 0
        }
        return maxOf(1, (snap.epoch - settledSeekEpoch).toInt())
    }

    private fun putResourceCounters(target: JSONObject, inflightSeekGeneration: Int) {
        target.put("activeVideoDecoders", MediaCodecVideoDecoder.activeVideoDecoderCount())
        target.put("activeSurfaces", SpatialVideoRig.activeSurfaceCount())
        target.put("inflightSeekGeneration", inflightSeekGeneration)
        target.put("openFdCount", countOpenFds())
        target.put("threadCount", countProcessThreads())
    }

    private fun countOpenFds(): Int =
        runCatching { File("/proc/self/fd").list()?.size ?: 0 }.getOrDefault(0)

    private fun countProcessThreads(): Int =
        runCatching { File("/proc/self/task").list()?.size }
            .getOrNull()
            ?.takeIf { it > 0 }
            ?: Thread.activeCount()

    private fun runServerLoop(context: Context) {
        try {
            val server = ServerSocket(PORT, 16, InetAddress.getByName("127.0.0.1"))
            Log.i(TAG, "DebugProbeServer listening on 127.0.0.1:$PORT for ${context.packageName}")
            while (true) {
                val client = server.accept()
                try {
                    clientExecutor.execute {
                        try {
                            serveClient(client)
                        } catch (t: Throwable) {
                            Log.w(TAG, "DebugProbeServer client error: ${t.message}", t)
                        }
                    }
                } catch (rejected: Throwable) {
                    runCatching { client.close() }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "DebugProbeServer stopped: ${t.message}", t)
            started = false
        }
    }

    private fun serveClient(socket: Socket) {
        socket.use { s ->
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            val path = requestLine.split(" ").getOrNull(1).orEmpty()
            val bodyJson = when {
                path.startsWith("/command") -> {
                    val query = path.substringAfter("?", "")
                    val params = query.split("&")
                        .mapNotNull { kv ->
                            val idx = kv.indexOf('=')
                            if (idx <= 0) null else {
                                val k = URLDecoder.decode(kv.substring(0, idx), "UTF-8")
                                val v = URLDecoder.decode(kv.substring(idx + 1), "UTF-8")
                                k to v
                            }
                        }
                        .toMap()
                    val verb = params["verb"] ?: "ping"
                    handleCommandParams(verb, params)
                }
                path.startsWith("/threads") -> {
                    val out = JSONObject()
                    val arr = JSONArray()
                    Thread.getAllStackTraces().forEach { (thread, frames) ->
                        if (thread.name.startsWith("DefaultDispatcher") ||
                            thread.name.contains("OkHttp") ||
                            thread.name.contains("Enchron") ||
                            thread.name == "main"
                        ) {
                            val stackArr = JSONArray()
                            frames.take(28).forEach { stackArr.put(it.toString()) }
                            arr.put(
                                JSONObject()
                                    .put("name", thread.name)
                                    .put("state", thread.state.name)
                                    .put("stack", stackArr)
                            )
                        }
                    }
                    out.put("threads", arr)
                }
                else -> buildSnapshot()
            }
            val bytes = bodyJson.toString(2).toByteArray(StandardCharsets.UTF_8)
            val header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
            val out = s.getOutputStream()
            out.write(header.toByteArray(StandardCharsets.US_ASCII))
            out.write(bytes)
            out.flush()
        }
    }
}

class DebugProbeInitProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        context?.let { DebugProbeServer.startIfNeeded(it) }
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
