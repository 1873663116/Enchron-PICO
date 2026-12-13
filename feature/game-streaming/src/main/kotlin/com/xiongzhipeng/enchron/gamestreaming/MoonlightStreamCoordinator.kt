package com.xiongzhipeng.enchron.gamestreaming

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Looper
import android.os.Trace
import android.view.Surface
import com.xiongzhipeng.enchron.nativemedia.NativeClientIdentity
import com.xiongzhipeng.enchron.nativemedia.NativeHdrMetadata
import com.xiongzhipeng.enchron.nativemedia.NativeMoonlightCallbacks
import com.xiongzhipeng.enchron.nativemedia.NativeMoonlightClient
import com.xiongzhipeng.enchron.nativemedia.NativeRttInfo
import com.xiongzhipeng.enchron.playback.ExternalVideoSessionDescriptor
import com.xiongzhipeng.enchron.playback.PlaybackPresentation
import com.xiongzhipeng.enchron.playback.PlaybackRuntime
import com.xiongzhipeng.enchron.playbackcore.SurfaceOwnerKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import java.io.File
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

private val MOONLIGHT_TRACE_AVAILABLE: Boolean = try {
    Trace.isEnabled()
    true
} catch (_: Throwable) {
    false
}

private fun detectActiveVpn(context: Context?): Boolean {
    if (context == null) return false
    return runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }.getOrDefault(false)
}

internal interface NativeMoonlightOperations {
    fun generateClientIdentity(): NativeClientIdentity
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
    fun stopConnection()
    fun interruptConnection()
    fun requestIdrFrame()
    fun estimatedRttInfo(): NativeRttInfo
    fun findExternalAddressIp4(): String?
    fun hdrMetadata(): NativeHdrMetadata?
    fun portFlagsFromStage(stage: Int): Int
}

internal object RealNativeMoonlightOperations : NativeMoonlightOperations {
    override fun generateClientIdentity(): NativeClientIdentity =
        NativeMoonlightClient.generateClientIdentity()

    override fun startConnection(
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
    ): Int = NativeMoonlightClient.startConnection(
        address = address,
        appVersion = appVersion,
        gfeVersion = gfeVersion,
        rtspUrl = rtspUrl,
        serverCodecModeSupport = serverCodecModeSupport,
        width = width,
        height = height,
        fps = fps,
        bitrateKbps = bitrateKbps,
        packetSize = packetSize,
        streamingRemotely = streamingRemotely,
        audioConfiguration = audioConfiguration,
        supportedVideoFormats = supportedVideoFormats,
        colorSpace = colorSpace,
        colorRange = colorRange,
        riAesKey = riAesKey,
        riAesIv = riAesIv,
        callbacks = callbacks
    )

    override fun stopConnection() {
        runCatching { NativeMoonlightClient.stopConnection() }
    }

    override fun interruptConnection() {
        runCatching { NativeMoonlightClient.interruptConnection() }
    }

    override fun requestIdrFrame() {
        runCatching { NativeMoonlightClient.requestIdrFrame() }
    }

    override fun estimatedRttInfo(): NativeRttInfo =
        runCatching { NativeMoonlightClient.estimatedRttInfo() }
            .getOrDefault(NativeRttInfo(available = false, rttMs = 0, varianceMs = 0))

    override fun findExternalAddressIp4(): String? =
        runCatching { NativeMoonlightClient.findExternalAddressIp4() }.getOrNull()

    override fun hdrMetadata(): NativeHdrMetadata? =
        runCatching { NativeMoonlightClient.hdrMetadata() }.getOrNull()

    override fun portFlagsFromStage(stage: Int): Int =
        runCatching { NativeMoonlightClient.portFlagsFromStage(stage) }.getOrDefault(0)
}

data class GameStreamingUiState(
    val hosts: List<MoonlightHostRecord> = emptyList(),
    val selectedHostId: String? = null,
    val apps: List<MoonlightAppEntry> = emptyList(),
    val appsByHostId: Map<String, List<MoonlightAppEntry>> = emptyMap(),
    val appsStateByHostId: Map<String, HostAppsState> = emptyMap(),
    val appArtworkPaths: Map<String, String> = emptyMap(),
    val discoveredHosts: List<DiscoveredHostEntry> = emptyList(),
    val settings: MoonlightStreamSettings = MoonlightStreamSettings(),
    val session: StreamSessionMetrics = StreamSessionMetrics(),
    val sessionSnapshot: StreamSessionSnapshot = StreamSessionSnapshot(),
    val isDiscovering: Boolean = false,
    val isLoadingApps: Boolean = false,
    val pendingPin: String? = null,
    val pendingPairingHostId: String? = null,
    val statusMessage: String? = null,
    val hostFailures: Map<String, StreamFailure> = emptyMap(),
    val hostOccupiedPrompt: HostOccupiedPrompt? = null,
    val launchFailurePrompt: LaunchFailurePrompt? = null,
    val hostQuitFailureAlert: HostQuitFailureAlert? = null
)

class MoonlightStreamCoordinator internal constructor(
    private val playbackRuntime: PlaybackRuntime,
    private val context: Context? = null,
    private val storageDir: File? = null,
    deferInitialLoad: Boolean = false,
    private val httpClient: SunshineHttpClient = SunshineHttpClient(),
    private val nativeOps: NativeMoonlightOperations = RealNativeMoonlightOperations,
    private val vpnDetector: () -> Boolean = { detectActiveVpn(context) }
) {
    constructor(
        playbackRuntime: PlaybackRuntime,
        context: Context? = null,
        storageDir: File? = null,
        deferInitialLoad: Boolean = false
    ) : this(
        playbackRuntime = playbackRuntime,
        context = context,
        storageDir = storageDir,
        deferInitialLoad = deferInitialLoad,
        httpClient = SunshineHttpClient(),
        nativeOps = RealNativeMoonlightOperations
    )

    constructor(
        appContext: Context,
        stateDir: File,
        playbackRuntime: PlaybackRuntime
    ) : this(
        playbackRuntime = playbackRuntime,
        context = appContext,
        storageDir = stateDir,
        deferInitialLoad = false
    )

    private data class ActiveStreamTarget(
        val hostId: String,
        val appId: Int,
        val appTitle: String,
        val presentation: PlaybackPresentation
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }
    val hostStore = HostStore(
        backingFile = storageDir?.let { File(it, "moonlight_hosts.json") },
        deferInitialLoad = deferInitialLoad
    )
    val settingsStore = StreamSettingsStore(
        backingFile = storageDir?.let { File(it, "moonlight_settings.json") },
        deferInitialLoad = deferInitialLoad
    )
    val appCacheStore = ApplicationCacheStore(
        cacheRootDir = storageDir?.let { File(it, "moonlight_cache") }
    )
    private val random by lazy { SecureRandom() }
    private val prewarmLock = Any()
    private val stateLock = Any()
    private val surfaceLock = Any()
    private val artworkSemaphore = Semaphore(ARTWORK_MAX_CONCURRENCY)

    @Volatile
    private var initialStateSynced: Boolean = !deferInitialLoad
    @Volatile
    private var launchJob: Job? = null
    @Volatile
    private var teardownJob: Job? = null
    @Volatile
    private var hostQuitJob: Job? = null
    @Volatile
    private var pairingJob: Job? = null
    @Volatile
    private var statsTickerJob: Job? = null
    @Volatile
    private var autoCloseJob: Job? = null
    @Volatile
    private var reachabilityPollJob: Job? = null
    @Volatile
    private var discoveryResolveJob: Job? = null
    @Volatile
    private var discoveryRestartJob: Job? = null
    @Volatile
    private var stunJob: Job? = null
    @Volatile
    private var stunResolvedIp: String? = null
    @Volatile
    private var cachedIdentity: NativeClientIdentity? = null
    @Volatile
    private var activeVideoDecoder: StreamVideoDecoder? = null
    @Volatile
    private var activeAudioOutput: StreamAudioOutput? = null
    @Volatile
    private var activeSurface: Surface? = null
    @Volatile
    private var activeSurfaceOwner: SurfaceOwnerKind = SurfaceOwnerKind.NONE
    @Volatile
    private var activeTarget: ActiveStreamTarget? = null
    @Volatile
    private var suspendedTarget: ActiveStreamTarget? = null
    @Volatile
    private var reachedStreamingInCurrentSession: Boolean = false
    @Volatile
    private var activePlayAudioOnHost: Boolean = false
    @Volatile
    private var activeConnectionType: String = "LAN"
    @Volatile
    private var nsdListener: NsdManager.DiscoveryListener? = null
    @Volatile
    private var resolveChannel: Channel<NsdServiceInfo>? = null

    private val audioFrameCounter = AtomicLong(0L)
    private val sessionGeneration = AtomicLong(0L)
    private val pairCancelled = AtomicBoolean(false)
    private val discoveryRequested = AtomicBoolean(false)
    private val closingRuntimeSession = AtomicBoolean(false)
    private val pendingHostQuitLatch = AtomicReference<CountDownLatch?>(null)

    private val _state = MutableStateFlow(buildInitialState(deferInitialLoad))
    val state: StateFlow<GameStreamingUiState> = _state.asStateFlow()

    private val _sessionSnapshotFlow = MutableStateFlow(_state.value.sessionSnapshot)
    val sessionSnapshotFlow: StateFlow<StreamSessionSnapshot> = _sessionSnapshotFlow.asStateFlow()

    private val _isSessionLoadingFlow = MutableStateFlow(false)
    val isSessionLoadingFlow: StateFlow<Boolean> = _isSessionLoadingFlow.asStateFlow()

    private val _sessionStatusLinesFlow = MutableStateFlow<List<String>>(emptyList())
    val sessionStatusLinesFlow: StateFlow<List<String>> = _sessionStatusLinesFlow.asStateFlow()

    private fun buildInitialState(deferInitialLoad: Boolean): GameStreamingUiState {
        if (deferInitialLoad) return GameStreamingUiState()
        val loadedHosts = hostStore.list()
        val selectedId = loadedHosts.firstOrNull()?.id
        val cachedApps = selectedId?.let { appCacheStore.loadApps(it) }.orEmpty()
        val appsByHost = if (selectedId != null && cachedApps.isNotEmpty()) {
            mapOf(selectedId to cachedApps)
        } else {
            emptyMap()
        }
        return GameStreamingUiState(
            hosts = loadedHosts,
            selectedHostId = selectedId,
            apps = cachedApps,
            appsByHostId = appsByHost,
            settings = settingsStore.current()
        )
    }

    private fun updateState(transform: (GameStreamingUiState) -> GameStreamingUiState): GameStreamingUiState {
        synchronized(stateLock) {
            val rawNext = transform(_state.value)
            val syncedApps = rawNext.selectedHostId?.let { rawNext.appsByHostId[it] }.orEmpty()
            val snapshot = buildSessionSnapshot(rawNext)
            val next = rawNext.copy(
                apps = syncedApps,
                sessionSnapshot = snapshot
            )
            _state.value = next
            _sessionSnapshotFlow.value = snapshot
            _isSessionLoadingFlow.value = snapshot.isLoading
            _sessionStatusLinesFlow.value = buildStreamingStatusLines(next.session)
            return next
        }
    }

    private fun buildSessionSnapshot(ui: GameStreamingUiState): StreamSessionSnapshot {
        val s = ui.session
        val host = s.activeHostId?.let { id -> ui.hosts.firstOrNull { it.id == id } }
        val hostName = host?.resolvedDisplayName.orEmpty()
        val codecName = if (s.negotiatedVideoFormat != 0) {
            StreamVideoDecoder.codecDisplayName(s.negotiatedVideoFormat)
        } else {
            ""
        }
        val stats = StreamPlaybackStats(
            negotiatedCodec = codecName,
            width = s.width,
            height = s.height,
            fps = s.fps,
            hdrActive = s.hdrActive,
            bitrateKbps = s.bitrateKbps,
            actualFps = s.actualFps,
            receivedFrames = s.receivedFrames,
            decodedFrames = s.decodedFrames,
            renderedFrames = s.renderedFrames,
            droppedFrames = s.droppedFrames,
            rttMs = s.rttMs,
            rttVarianceMs = s.rttVarianceMs,
            decoderName = s.decoderName,
            audioChannels = s.audioChannels,
            hostName = hostName,
            appName = s.activeAppTitle,
            connectionType = s.connectionType
        )
        val failure = s.activeHostId?.let { ui.hostFailures[it] }
        return StreamSessionSnapshot(
            activity = s.activity,
            state = s.state,
            hostId = s.activeHostId,
            hostName = hostName,
            appId = s.activeAppId,
            appTitle = s.activeAppTitle,
            stageName = s.stageName,
            networkHint = s.networkHint,
            stats = stats,
            failure = failure,
            isLoading = s.activity.showsLoading
        )
    }

    fun prewarm() {
        if (initialStateSynced) return
        synchronized(prewarmLock) {
            if (initialStateSynced) return
            hostStore.prewarm()
            settingsStore.prewarm()
            val restoredHosts = hostStore.list()
            val restoredSettings = settingsStore.current()
            inputController.updateInputOptions(
                absoluteMouseMode = restoredSettings.absoluteMouseMode,
                swapFaceButtons = restoredSettings.swapFaceButtons
            )
            updateState { cur ->
                val selectedId = cur.selectedHostId ?: restoredHosts.firstOrNull()?.id
                val cachedAppsMap = cur.appsByHostId.toMutableMap()
                val artworkMap = cur.appArtworkPaths.toMutableMap()
                for (host in restoredHosts) {
                    if (!cachedAppsMap.containsKey(host.id)) {
                        val cached = appCacheStore.loadApps(host.id)
                        if (!cached.isNullOrEmpty()) {
                            cachedAppsMap[host.id] = cached
                            hydrateArtworkPaths(host.id, cached, artworkMap)
                        }
                    }
                }
                cur.copy(
                    hosts = restoredHosts,
                    selectedHostId = selectedId,
                    appsByHostId = cachedAppsMap,
                    appArtworkPaths = artworkMap,
                    settings = restoredSettings
                )
            }
            initialStateSynced = true
        }
        refreshPublicIpIfNeeded()
    }

    val inputController = StreamInputController(
        context = context,
        onPointerCaptureChanged = { captured ->
            updateState { it.copy(session = it.session.copy(pointerCaptured = captured)) }
        },
        onSummonControlsDuringCapture = {
            playbackRuntime.summonControls()
            updateState {
                it.copy(
                    session = it.session.copy(
                        pointerCaptured = false,
                        controlsSummonedDuringCapture = true
                    )
                )
            }
        }
    )

    init {
        val initialSettings = _state.value.settings
        inputController.updateInputOptions(
            absoluteMouseMode = initialSettings.absoluteMouseMode,
            swapFaceButtons = initialSettings.swapFaceButtons
        )
    }

    fun hasBlockingRegularPlayback(): Boolean =
        playbackRuntime.uiState.value.let { it.isActive && it.externalSession == null }

    fun isStreamingSessionActive(): Boolean {
        val activity = _state.value.sessionSnapshot.activity
        return activity == StreamSessionActivity.CONNECTING ||
            activity == StreamSessionActivity.WAITING_FOR_FIRST_FRAME ||
            activity == StreamSessionActivity.STREAMING ||
            activity == StreamSessionActivity.RECONNECTING ||
            activity == StreamSessionActivity.FAILED ||
            playbackRuntime.uiState.value.externalSession != null
    }

    fun hasActiveOrPendingStream(): Boolean {
        if (activeTarget != null || suspendedTarget != null) return true
        val s = _state.value.session
        return s.state == MoonlightSessionState.CONNECTING ||
            s.state == MoonlightSessionState.STREAMING ||
            s.state == MoonlightSessionState.RECONNECTING ||
            playbackRuntime.uiState.value.externalSession != null
    }

    fun awaitPendingHostQuit(timeoutMs: Long = HOST_QUIT_AWAIT_TIMEOUT_MS): Boolean {
        val latch = pendingHostQuitLatch.get() ?: return true
        return runCatching {
            latch.await(timeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
    }

    private fun handleExternalSurfaceReady(owner: SurfaceOwnerKind, surface: Surface) {
        val decoder: StreamVideoDecoder?
        synchronized(surfaceLock) {
            activeSurfaceOwner = owner
            activeSurface = surface
            decoder = activeVideoDecoder
        }
        decoder?.bindSurface(surface)
    }

    private fun handleExternalSurfaceDetached(owner: SurfaceOwnerKind) {
        val detachedSurface: Surface?
        val decoder: StreamVideoDecoder?
        synchronized(surfaceLock) {
            if (owner != SurfaceOwnerKind.NONE && activeSurfaceOwner != owner) {
                return
            }
            detachedSurface = activeSurface
            activeSurface = null
            activeSurfaceOwner = SurfaceOwnerKind.NONE
            decoder = activeVideoDecoder
        }
        if (detachedSurface != null) {
            decoder?.unbindSurface(detachedSurface)
        }
    }

    fun ensureClientIdentity(): NativeClientIdentity {
        cachedIdentity?.let { if (it.ok) return it }
        val file = storageDir?.let { File(it, "moonlight_client_identity.json") }
        if (file != null && file.exists()) {
            val loaded = runCatching {
                json.decodeFromString(NativeClientIdentity.serializer(), file.readText(Charsets.UTF_8))
            }.getOrNull()
            if (loaded != null && loaded.ok) {
                cachedIdentity = loaded
                return loaded
            }
        }
        val created = nativeOps.generateClientIdentity()
        cachedIdentity = created
        if (file != null && created.ok) {
            runCatching {
                val encoded = json.encodeToString(NativeClientIdentity.serializer(), created)
                writeFileAtomically(file, encoded.toByteArray(Charsets.UTF_8))
            }
        }
        return created
    }

    fun selectHost(hostId: String?) {
        prewarm()
        updateState { cur ->
            val appsMap = cur.appsByHostId.toMutableMap()
            val artworkMap = cur.appArtworkPaths.toMutableMap()
            if (hostId != null && !appsMap.containsKey(hostId)) {
                val cached = appCacheStore.loadApps(hostId)
                if (!cached.isNullOrEmpty()) {
                    appsMap[hostId] = cached
                    hydrateArtworkPaths(hostId, cached, artworkMap)
                }
            }
            cur.copy(
                selectedHostId = hostId,
                appsByHostId = appsMap,
                appArtworkPaths = artworkMap
            )
        }
    }

    fun addOrProbeHost(
        address: String,
        httpPort: Int = HostAddress.DEFAULT_PORT_BASE,
        customName: String? = null
    ): MoonlightHostRecord? {
        prewarm()
        val parsed = HostAddress.parse(address)
        if (parsed == null) {
            val failure = StreamFailure(
                stage = StreamFailureStage.CONNECT,
                kind = StreamFailureKind.UNREACHABLE,
                message = "Invalid host address: $address",
                recovery = StreamRecoveryAction.NONE
            )
            updateState { it.copy(statusMessage = failure.message) }
            return null
        }
        val effectivePortBase = if (parsed.portBase != HostAddress.DEFAULT_PORT_BASE) parsed.portBase else httpPort
        val cleanHost = parsed.cleanHost
        val existingByAddress = hostStore.list().firstOrNull {
            (it.address.equals(cleanHost, ignoreCase = true) ||
                it.alternateAddresses.any { alt -> alt.equals(cleanHost, ignoreCase = true) }) &&
                it.effectivePortBase == effectivePortBase
        }
        return runCatching {
            val identity = if (existingByAddress?.serverCertPem?.isNotBlank() == true) {
                runCatching { ensureClientIdentity() }.getOrNull()
            } else {
                null
            }
            val info = httpClient.fetchServerInfo(
                address = cleanHost,
                httpPort = effectivePortBase,
                httpsPort = if (identity != null) existingByAddress?.effectiveHttpsPort else null,
                identity = identity,
                serverCertPem = existingByAddress?.serverCertPem.orEmpty()
            )
            val dedupKey = if (info.uniqueId.isNotBlank()) {
                "${info.uniqueId}@$effectivePortBase"
            } else {
                "$cleanHost@$effectivePortBase"
            }
            val hostId = if (info.uniqueId.isNotBlank()) {
                if (effectivePortBase == HostAddress.DEFAULT_PORT_BASE) info.uniqueId else dedupKey
            } else {
                dedupKey
            }
            val existing = hostStore.get(hostId) ?: hostStore.findByDedupKey(dedupKey) ?: existingByAddress
            val finalId = existing?.id ?: hostId
            val mergedAlternates = buildList {
                existing?.alternateAddresses?.forEach { if (!it.equals(cleanHost, ignoreCase = true)) add(it) }
                if (existing != null && !existing.address.equals(cleanHost, ignoreCase = true)) {
                    add(existing.address)
                }
            }.distinct()
            val resolvedCustomName = customName?.trim()?.takeIf { it.isNotBlank() } ?: existing?.customName
            val resolvedLocal = info.localIp.takeIf { it.isNotBlank() } ?: existing?.localAddress
            val resolvedExternal = info.externalIp.takeIf { it.isNotBlank() }
                ?: existing?.externalAddress
                ?: stunResolvedIp
            val authoritativeCheck = existing?.serverCertPem?.isNotBlank() == true && identity != null
            val resolvedPaired = info.pairStatus
            val resolvedCert = if (authoritativeCheck && !resolvedPaired) "" else existing?.serverCertPem.orEmpty()
            val rec = MoonlightHostRecord(
                id = finalId,
                displayName = info.hostname.ifBlank { existing?.displayName ?: cleanHost },
                address = cleanHost,
                httpPort = effectivePortBase,
                httpsPort = info.httpsPort,
                macAddress = info.macAddress.ifBlank { existing?.macAddress.orEmpty() },
                uniqueId = info.uniqueId.ifBlank { existing?.uniqueId.orEmpty() },
                paired = resolvedPaired,
                serverCertPem = resolvedCert,
                appVersion = info.appVersion.ifBlank { existing?.appVersion ?: "7.1.431.-1" },
                gfeVersion = info.gfeVersion.ifBlank { existing?.gfeVersion ?: "3.23.0.74" },
                serverCodecModeSupport = info.serverCodecModeSupport,
                currentGameId = info.currentGameId,
                customName = resolvedCustomName,
                localAddress = resolvedLocal,
                externalAddress = resolvedExternal,
                manualAddress = existing?.manualAddress ?: HostAddress(cleanHost, effectivePortBase).displayString,
                alternateAddresses = mergedAlternates,
                portBase = effectivePortBase,
                reachability = HostReachability.ONLINE,
                lastSeenEpochMs = System.currentTimeMillis(),
                hiddenAppIds = existing?.hiddenAppIds.orEmpty(),
                preferredAppId = existing?.preferredAppId,
                stateString = info.state,
                isServerBusy = info.isServerBusy
            )
            hostStore.upsert(rec)
            updateState { cur ->
                cur.copy(
                    hosts = hostStore.list(),
                    selectedHostId = rec.id,
                    hostFailures = cur.hostFailures - rec.id,
                    statusMessage = "Host ${rec.resolvedDisplayName} reachable (paired=${rec.paired})"
                )
            }
            refreshPublicIpIfNeeded()
            rec
        }.onFailure { err ->
            val failure = StreamFailure(
                stage = StreamFailureStage.CONNECT,
                kind = StreamFailureKind.UNREACHABLE,
                message = "Host probe failed: ${err.message}",
                recovery = StreamRecoveryAction.RETRY,
                upstreamDetail = err.message
            )
            updateState { cur ->
                cur.copy(
                    statusMessage = failure.message,
                    hostFailures = if (existingByAddress != null) cur.hostFailures + (existingByAddress.id to failure) else cur.hostFailures
                )
            }
        }.getOrNull()
    }

    fun forgetHost(hostId: String): Boolean {
        prewarm()
        val currentSession = _state.value.session
        val sessionActiveForHost = currentSession.activeHostId == hostId &&
            (currentSession.state == MoonlightSessionState.CONNECTING ||
                currentSession.state == MoonlightSessionState.STREAMING ||
                currentSession.state == MoonlightSessionState.RECONNECTING ||
                currentSession.activity == StreamSessionActivity.SUSPENDED)
        if (sessionActiveForHost) {
            val failure = StreamFailure(
                stage = StreamFailureStage.TEARDOWN,
                kind = StreamFailureKind.HOST_BUSY,
                message = "Active stream session on host",
                recovery = StreamRecoveryAction.NONE
            )
            updateState { it.copy(hostFailures = it.hostFailures + (hostId to failure), statusMessage = failure.message) }
            return false
        }
        if (_state.value.pendingPairingHostId == hostId) {
            cancelPairing()
        }
        hostStore.remove(hostId)
        appCacheStore.removeHost(hostId)
        val remaining = hostStore.list()
        updateState { cur ->
            val nextSelected = if (cur.selectedHostId == hostId) remaining.firstOrNull()?.id else cur.selectedHostId
            val artworkPrefix = "$hostId:"
            cur.copy(
                hosts = remaining,
                selectedHostId = nextSelected,
                appsByHostId = cur.appsByHostId - hostId,
                appsStateByHostId = cur.appsStateByHostId - hostId,
                appArtworkPaths = cur.appArtworkPaths.filterKeys { !it.startsWith(artworkPrefix) },
                hostFailures = cur.hostFailures - hostId,
                hostOccupiedPrompt = cur.hostOccupiedPrompt?.takeIf { it.hostId != hostId },
                launchFailurePrompt = cur.launchFailurePrompt?.takeIf { it.hostId != hostId }
            )
        }
        return true
    }

    fun wakeHost(hostId: String): Int {
        prewarm()
        val host = hostStore.get(hostId) ?: return 0
        if (host.macAddress.isBlank()) return 0
        val targets = buildList {
            host.candidateAddresses.forEach { add(it.cleanHost) }
            add("255.255.255.255")
        }.distinct()
        val delivered = WakeOnLanPacket.sendToHosts(targets, host.macAddress)
        scope.launch { probeSingleHostReachability(hostId) }
        return delivered
    }

    fun startReachabilityPolling() {
        prewarm()
        if (reachabilityPollJob?.isActive == true) return
        reachabilityPollJob = scope.launch {
            while (isActive) {
                refreshPublicIpIfNeeded()
                val hosts = hostStore.list()
                for (host in hosts) {
                    if (!isActive) break
                    probeSingleHostReachability(host.id)
                }
                delay(REACHABILITY_POLL_INTERVAL_MS)
            }
        }
    }

    fun stopReachabilityPolling() {
        reachabilityPollJob?.cancel()
        reachabilityPollJob = null
    }

    private fun probeSingleHostReachability(hostId: String) {
        val host = hostStore.get(hostId) ?: return
        val identity = if (host.serverCertPem.isNotBlank()) {
            runCatching { ensureClientIdentity() }.getOrNull()
        } else {
            null
        }
        for (candidate in host.candidateAddresses) {
            val info = runCatching {
                httpClient.fetchServerInfo(
                    address = candidate.cleanHost,
                    httpPort = candidate.httpPort,
                    httpsPort = if (identity != null) candidate.httpsPort else null,
                    identity = identity,
                    serverCertPem = host.serverCertPem,
                    fastFail = true
                )
            }.getOrNull()
            if (info != null) {
                val authoritative = host.serverCertPem.isNotBlank() && identity != null
                val updated = hostStore.update(host.id) { current ->
                    val promotedAddress = candidate.cleanHost
                    val newAlternates = if (!current.address.equals(promotedAddress, ignoreCase = true)) {
                        (current.alternateAddresses + current.address)
                            .filterNot { it.equals(promotedAddress, ignoreCase = true) }
                            .distinct()
                    } else {
                        current.alternateAddresses
                    }
                    current.copy(
                        displayName = info.hostname.ifBlank { current.displayName },
                        address = promotedAddress,
                        httpPort = candidate.httpPort,
                        portBase = candidate.portBase,
                        httpsPort = info.httpsPort,
                        macAddress = info.macAddress.ifBlank { current.macAddress },
                        paired = if (authoritative) info.pairStatus else current.paired,
                        serverCertPem = if (authoritative && !info.pairStatus) "" else current.serverCertPem,
                        appVersion = info.appVersion.ifBlank { current.appVersion },
                        gfeVersion = info.gfeVersion.ifBlank { current.gfeVersion },
                        serverCodecModeSupport = info.serverCodecModeSupport,
                        currentGameId = info.currentGameId,
                        localAddress = info.localIp.takeIf { it.isNotBlank() } ?: current.localAddress,
                        externalAddress = info.externalIp.takeIf { it.isNotBlank() } ?: current.externalAddress,
                        alternateAddresses = newAlternates,
                        reachability = HostReachability.ONLINE,
                        lastSeenEpochMs = System.currentTimeMillis(),
                        stateString = info.state,
                        isServerBusy = info.isServerBusy
                    )
                }
                if (updated != null) {
                    updateState { it.copy(hosts = hostStore.list()) }
                }
                return
            }
        }
        val markedOffline = hostStore.update(host.id) { current ->
            if (current.reachability == HostReachability.OFFLINE) current else current.copy(reachability = HostReachability.OFFLINE)
        }
        if (markedOffline != null) {
            updateState { it.copy(hosts = hostStore.list()) }
        }
    }

    private fun refreshPublicIpIfNeeded() {
        if (stunResolvedIp != null || stunJob?.isActive == true) return
        val needsExternal = hostStore.list().any { it.externalAddress.isNullOrBlank() }
        if (!needsExternal) return
        stunJob = scope.launch {
            val externalIp = nativeOps.findExternalAddressIp4()?.takeIf { it.isNotBlank() } ?: return@launch
            stunResolvedIp = externalIp
            var changed = false
            for (host in hostStore.list()) {
                if (host.externalAddress.isNullOrBlank()) {
                    hostStore.update(host.id) { it.copy(externalAddress = externalIp) }
                    changed = true
                }
            }
            if (changed) {
                updateState { it.copy(hosts = hostStore.list()) }
            }
        }
    }

    fun startPairing(hostId: String, explicitPin: String? = null) {
        pairingJob?.cancel()
        pairingJob = scope.launch {
            pairHost(hostId, explicitPin)
        }
    }

    fun cancelPairing() {
        pairCancelled.set(true)
        pairingJob?.cancel()
        pairingJob = null
        httpClient.cancelInFlightPair()
        updateState {
            it.copy(
                pendingPin = null,
                pendingPairingHostId = null,
                statusMessage = null
            )
        }
    }

    fun pairHost(hostId: String, explicitPin: String? = null): Boolean {
        prewarm()
        val host = hostStore.get(hostId) ?: return false
        httpClient.cancelInFlightPair()
        pairCancelled.set(false)
        val pin = explicitPin ?: "%04d".format(random.nextInt(10000))
        updateState {
            it.copy(
                pendingPin = pin,
                pendingPairingHostId = hostId,
                hostFailures = it.hostFailures - hostId,
                statusMessage = "Pairing PIN: $pin"
            )
        }
        return try {
            val id = ensureClientIdentity()
            val serverCertPem = httpClient.pairWithPin(
                address = host.address,
                httpPort = host.httpPort,
                httpsPort = host.effectiveHttpsPort,
                pin = pin,
                identity = id,
                appVersion = host.appVersion
            )
            val updated = host.copy(
                paired = true,
                serverCertPem = serverCertPem,
                reachability = HostReachability.ONLINE,
                lastSeenEpochMs = System.currentTimeMillis()
            )
            hostStore.upsert(updated)
            updateState {
                it.copy(
                    hosts = hostStore.list(),
                    pendingPin = null,
                    pendingPairingHostId = null,
                    hostFailures = it.hostFailures - hostId,
                    statusMessage = "Paired with ${updated.resolvedDisplayName}"
                )
            }
            scope.launch { refreshAppList(hostId) }
            true
        } catch (_: AlreadyPairedException) {
            val updated = host.copy(paired = true, reachability = HostReachability.ONLINE)
            hostStore.upsert(updated)
            updateState {
                it.copy(
                    hosts = hostStore.list(),
                    pendingPin = null,
                    pendingPairingHostId = null,
                    hostFailures = it.hostFailures - hostId,
                    statusMessage = "Already paired with ${updated.resolvedDisplayName}"
                )
            }
            scope.launch { refreshAppList(hostId) }
            true
        } catch (err: Throwable) {
            if (pairCancelled.getAndSet(false) || err is CancellationException) {
                updateState {
                    it.copy(
                        pendingPin = null,
                        pendingPairingHostId = null,
                        statusMessage = null
                    )
                }
            } else {
                val failure = StreamFailure(
                    stage = StreamFailureStage.PAIRING,
                    kind = StreamFailureKind.PAIRING_REJECTED,
                    message = "Pairing failed: ${err.message}",
                    recovery = StreamRecoveryAction.PAIR_AGAIN,
                    upstreamDetail = err.message
                )
                updateState {
                    it.copy(
                        pendingPin = null,
                        pendingPairingHostId = null,
                        hostFailures = it.hostFailures + (hostId to failure),
                        statusMessage = failure.message
                    )
                }
            }
            false
        }
    }

    fun refreshAppList(hostId: String): List<MoonlightAppEntry> {
        prewarm()
        val host = hostStore.get(hostId) ?: return emptyList()
        val cachedApps = appCacheStore.loadApps(hostId)
        updateState { cur ->
            val appsMap = cur.appsByHostId.toMutableMap()
            val statesMap = cur.appsStateByHostId.toMutableMap()
            val artworkMap = cur.appArtworkPaths.toMutableMap()
            if (!cachedApps.isNullOrEmpty() && !appsMap.containsKey(hostId)) {
                appsMap[hostId] = cachedApps
                hydrateArtworkPaths(hostId, cachedApps, artworkMap)
            }
            if (!appsMap.containsKey(hostId)) {
                statesMap[hostId] = HostAppsState.LOADING
            }
            cur.copy(
                selectedHostId = hostId,
                appsByHostId = appsMap,
                appsStateByHostId = statesMap,
                appArtworkPaths = artworkMap,
                isLoadingApps = host.paired
            )
        }
        if (!host.paired) {
            updateState { it.copy(isLoadingApps = false) }
            return cachedApps.orEmpty()
        }
        val id = runCatching { ensureClientIdentity() }.getOrElse { err ->
            val failure = StreamFailure(
                stage = StreamFailureStage.APPLICATION_LIST,
                kind = StreamFailureKind.UNKNOWN,
                message = "Client identity unavailable: ${err.message}",
                recovery = StreamRecoveryAction.RETRY
            )
            updateState {
                it.copy(
                    isLoadingApps = false,
                    appsStateByHostId = it.appsStateByHostId + (hostId to HostAppsState.FAILED),
                    hostFailures = it.hostFailures + (hostId to failure),
                    statusMessage = failure.message
                )
            }
            return cachedApps.orEmpty()
        }
        var lastError: Throwable? = null
        var fetched: List<MoonlightAppEntry>? = null
        for (attempt in 0 until APPLIST_MAX_ATTEMPTS) {
            val result = runCatching { httpClient.fetchAppList(host, id) }
            if (result.isSuccess) {
                fetched = result.getOrNull()
                break
            }
            lastError = result.exceptionOrNull()
            if (attempt + 1 < APPLIST_MAX_ATTEMPTS) {
                runCatching { Thread.sleep(APPLIST_RETRY_DELAY_MS) }
            }
        }
        val rawApps = fetched
        if (rawApps != null) {
            val sorted = rawApps.sortedBy { it.title.lowercase(Locale.ROOT) }
            appCacheStore.saveApps(hostId, sorted)
            updateState { cur ->
                val artworkMap = cur.appArtworkPaths.toMutableMap()
                hydrateArtworkPaths(hostId, sorted, artworkMap)
                cur.copy(
                    selectedHostId = hostId,
                    appsByHostId = cur.appsByHostId + (hostId to sorted),
                    appsStateByHostId = cur.appsStateByHostId + (hostId to HostAppsState.LOADED),
                    appArtworkPaths = artworkMap,
                    isLoadingApps = false,
                    hostFailures = cur.hostFailures - hostId,
                    statusMessage = null
                )
            }
            fetchMissingArtworkAsync(host, id, sorted)
            return sorted
        }
        val errMsg = lastError?.message ?: "Unknown error"
        val failure = StreamFailure(
            stage = StreamFailureStage.APPLICATION_LIST,
            kind = StreamFailureKind.UNREACHABLE,
            message = "App list failed: $errMsg",
            recovery = StreamRecoveryAction.RETRY,
            upstreamDetail = errMsg
        )
        updateState { cur ->
            val hasCached = !cur.appsByHostId[hostId].isNullOrEmpty()
            cur.copy(
                isLoadingApps = false,
                appsStateByHostId = if (hasCached) cur.appsStateByHostId else cur.appsStateByHostId + (hostId to HostAppsState.FAILED),
                hostFailures = cur.hostFailures + (hostId to failure),
                statusMessage = failure.message
            )
        }
        return _state.value.appsByHostId[hostId].orEmpty()
    }

    private fun hydrateArtworkPaths(
        hostId: String,
        apps: List<MoonlightAppEntry>,
        target: MutableMap<String, String>
    ) {
        for (app in apps) {
            val file = appCacheStore.artworkFile(hostId, app.id)
            if (file != null) {
                target["$hostId:${app.id}"] = file.absolutePath
            }
        }
    }

    private fun fetchMissingArtworkAsync(
        host: MoonlightHostRecord,
        identity: NativeClientIdentity,
        apps: List<MoonlightAppEntry>
    ) {
        for (app in apps) {
            if (appCacheStore.artworkFile(host.id, app.id) != null) continue
            scope.launch {
                artworkSemaphore.withPermit {
                    if (appCacheStore.artworkFile(host.id, app.id) != null) return@withPermit
                    var bytes = httpClient.fetchAppAsset(host, identity, app.id)
                    if (bytes == null) {
                        delay(250L)
                        bytes = httpClient.fetchAppAsset(host, identity, app.id)
                    }
                    val validBytes = bytes ?: return@withPermit
                    val saved = appCacheStore.saveArtwork(host.id, app.id, validBytes) ?: return@withPermit
                    updateState { cur ->
                        cur.copy(appArtworkPaths = cur.appArtworkPaths + ("${host.id}:${app.id}" to saved.absolutePath))
                    }
                }
            }
        }
    }

    fun hideApp(hostId: String, appId: Int) {
        prewarm()
        hostStore.update(hostId) { it.copy(hiddenAppIds = it.hiddenAppIds + appId) }
        updateState { it.copy(hosts = hostStore.list()) }
    }

    fun unhideApp(hostId: String, appId: Int) {
        prewarm()
        hostStore.update(hostId) { it.copy(hiddenAppIds = it.hiddenAppIds - appId) }
        updateState { it.copy(hosts = hostStore.list()) }
    }

    fun setPreferredApp(hostId: String, appId: Int?) {
        prewarm()
        hostStore.update(hostId) { it.copy(preferredAppId = appId) }
        updateState { it.copy(hosts = hostStore.list()) }
    }

    fun updateSettings(next: MoonlightStreamSettings) {
        synchronized(prewarmLock) {
            initialStateSynced = true
            val prev = settingsStore.current()
            var adjusted = next
            if (next.audioChannels == prev.audioChannels && next.enableSurroundAudio != prev.enableSurroundAudio) {
                adjusted = adjusted.copy(
                    audioChannels = if (next.enableSurroundAudio) StreamAudioChannels.SURROUND_5_1 else StreamAudioChannels.STEREO
                )
            }
            if (next.resolutionPreset != prev.resolutionPreset &&
                next.resolutionPreset != StreamResolutionPreset.CUSTOM &&
                next.width == prev.width && next.height == prev.height
            ) {
                adjusted = adjusted.copy(
                    width = next.resolutionPreset.width,
                    height = next.resolutionPreset.height
                )
            }
            val normalized = adjusted.normalize()
            settingsStore.update(normalized)
            inputController.updateInputOptions(
                absoluteMouseMode = normalized.absoluteMouseMode,
                swapFaceButtons = normalized.swapFaceButtons
            )
            val hosts = hostStore.list()
            updateState { cur ->
                cur.copy(
                    hosts = hosts,
                    selectedHostId = cur.selectedHostId ?: hosts.firstOrNull()?.id,
                    settings = normalized
                )
            }
        }
    }

    fun dismissHostOccupiedPrompt() {
        updateState { it.copy(hostOccupiedPrompt = null) }
    }

    fun dismissLaunchFailurePrompt() {
        updateState { it.copy(launchFailurePrompt = null) }
    }

    fun dismissHostQuitFailureAlert() {
        updateState { it.copy(hostQuitFailureAlert = null) }
    }

    fun startStream(
        hostId: String,
        app: MoonlightAppEntry,
        presentation: PlaybackPresentation = PlaybackPresentation.WINDOW
    ) {
        startStream(hostId, app.id, app.title, presentation)
    }

    fun startStream(
        hostId: String,
        appId: Int,
        appTitle: String,
        presentation: PlaybackPresentation = PlaybackPresentation.WINDOW
    ) {
        startStreamInternal(
            hostId = hostId,
            appId = appId,
            appTitle = appTitle,
            presentation = presentation,
            forceResume = false,
            isReconnect = false
        )
    }

    fun resumeRunningApplication(presentation: PlaybackPresentation = PlaybackPresentation.WINDOW) {
        val prompt = _state.value.hostOccupiedPrompt ?: return
        dismissHostOccupiedPrompt()
        startStreamInternal(
            hostId = prompt.hostId,
            appId = prompt.runningAppId,
            appTitle = prompt.runningAppTitle,
            presentation = presentation,
            forceResume = true,
            isReconnect = false
        )
    }

    fun replaceBlockedApplication(presentation: PlaybackPresentation = PlaybackPresentation.WINDOW) {
        val prompt = _state.value.hostOccupiedPrompt ?: return
        dismissHostOccupiedPrompt()
        val host = hostStore.get(prompt.hostId) ?: return
        launchJob?.cancel()
        launchJob = scope.launch {
            val id = runCatching { ensureClientIdentity() }.getOrNull()
            if (id != null) {
                runCatching { httpClient.cancelActiveApp(host, id) }
                waitForHostToReleaseSession(host, id)
            }
            startStreamInternal(
                hostId = prompt.hostId,
                appId = prompt.requestedAppId,
                appTitle = prompt.requestedAppTitle,
                presentation = presentation,
                forceResume = false,
                isReconnect = false
            )
        }
    }

    fun retryLastLaunch() {
        val prompt = _state.value.launchFailurePrompt ?: return
        dismissLaunchFailurePrompt()
        startStream(prompt.hostId, prompt.appId, prompt.appTitle)
    }

    fun reconnectActiveStream() {
        val target = activeTarget ?: return
        startStreamInternal(
            hostId = target.hostId,
            appId = target.appId,
            appTitle = target.appTitle,
            presentation = target.presentation,
            forceResume = true,
            isReconnect = true
        )
    }

    fun suspendActiveStream() {
        val currentState = _state.value.session.state
        if (currentState != MoonlightSessionState.CONNECTING &&
            currentState != MoonlightSessionState.STREAMING &&
            currentState != MoonlightSessionState.RECONNECTING
        ) {
            return
        }
        val target = activeTarget ?: return
        suspendedTarget = target
        inputController.releaseAllPressedInputs()
        stopStatsTicker()
        autoCloseJob?.cancel()
        autoCloseJob = null
        sessionGeneration.incrementAndGet()
        updateState { cur ->
            cur.copy(
                session = cur.session.copy(
                    activity = StreamSessionActivity.SUSPENDED,
                    pointerCaptured = false
                )
            )
        }
        val prevLaunch = launchJob
        launchJob = null
        val prevTeardown = teardownJob
        runCatching { httpClient.cancelInFlightLaunch() }
        nativeOps.interruptConnection()
        prevLaunch?.cancel()
        teardownJob = scope.launch {
            prevLaunch?.join()
            prevTeardown?.join()
            teardownNativeAndMedia()
        }
    }

    fun resumeSuspendedStream() {
        val target = suspendedTarget ?: return
        suspendedTarget = null
        startStreamInternal(
            hostId = target.hostId,
            appId = target.appId,
            appTitle = target.appTitle,
            presentation = target.presentation,
            forceResume = true,
            isReconnect = true
        )
    }

    private fun startStreamInternal(
        hostId: String,
        appId: Int,
        appTitle: String,
        presentation: PlaybackPresentation,
        forceResume: Boolean,
        isReconnect: Boolean
    ) {
        prewarm()
        val host = hostStore.get(hostId)
        if (host == null) {
            publishLaunchFailure(
                hostId = hostId,
                appId = appId,
                appTitle = appTitle,
                failure = StreamFailure(
                    stage = StreamFailureStage.LAUNCH,
                    kind = StreamFailureKind.UNREACHABLE,
                    message = "Host not found",
                    recovery = StreamRecoveryAction.NONE
                )
            )
            return
        }
        if (!host.paired) {
            publishLaunchFailure(
                hostId = hostId,
                appId = appId,
                appTitle = appTitle,
                failure = StreamFailure(
                    stage = StreamFailureStage.PAIRING,
                    kind = StreamFailureKind.NOT_PAIRED,
                    message = "Host is not paired",
                    recovery = StreamRecoveryAction.PAIR_AGAIN
                )
            )
            return
        }

        autoCloseJob?.cancel()
        autoCloseJob = null
        stopStatsTicker()
        suspendedTarget = null
        reachedStreamingInCurrentSession = false
        val generation = sessionGeneration.incrementAndGet()
        activeTarget = ActiveStreamTarget(hostId, appId, appTitle, presentation)

        val settings = settingsStore.current().normalize(host.capabilities)
        val initialActivity = if (isReconnect) StreamSessionActivity.RECONNECTING else StreamSessionActivity.PREPARING
        val initialState = if (isReconnect) MoonlightSessionState.RECONNECTING else MoonlightSessionState.CONNECTING

        updateState { cur ->
            cur.copy(
                hostOccupiedPrompt = null,
                launchFailurePrompt = null,
                hostQuitFailureAlert = null,
                hostFailures = cur.hostFailures - hostId,
                session = StreamSessionMetrics(
                    state = initialState,
                    activeHostId = host.id,
                    activeAppId = appId,
                    activeAppTitle = appTitle,
                    width = settings.width,
                    height = settings.height,
                    fps = settings.fps,
                    bitrateKbps = settings.effectiveBitrateKbps,
                    activity = initialActivity,
                    networkHint = StreamNetworkHint.NONE,
                    audioChannels = settings.audioChannels.channelCount
                )
            )
        }

        val priorLaunch = launchJob
        val priorTeardown = teardownJob
        val priorHostQuit = hostQuitJob
        if (priorLaunch != null) {
            runCatching { httpClient.cancelInFlightLaunch() }
            nativeOps.interruptConnection()
            priorLaunch.cancel()
        }

        launchJob = scope.launch {
            priorLaunch?.join()
            priorTeardown?.join()
            priorHostQuit?.join()
            if (!isActive || sessionGeneration.get() != generation) return@launch

            if (activeVideoDecoder != null || activeAudioOutput != null) {
                teardownNativeAndMedia()
            }

            runCatching {
                val id = ensureClientIdentity()
                val (resolvedHost, freshInfo) = resolveFreshServerInfoForLaunch(host, id)
                if (!isActive || sessionGeneration.get() != generation) return@launch

                if (resolvedHost.serverCertPem.isNotBlank() && !freshInfo.pairStatus) {
                    hostStore.update(resolvedHost.id) { it.copy(paired = false, serverCertPem = "") }
                    updateState { it.copy(hosts = hostStore.list()) }
                    throw LaunchStreamException(
                        StreamFailure(
                            stage = StreamFailureStage.PAIRING,
                            kind = StreamFailureKind.NOT_PAIRED,
                            message = "Host pairing record was removed",
                            recovery = StreamRecoveryAction.PAIR_AGAIN
                        )
                    )
                }

                hostStore.update(resolvedHost.id) {
                    it.copy(
                        appVersion = freshInfo.appVersion.ifBlank { it.appVersion },
                        gfeVersion = freshInfo.gfeVersion.ifBlank { it.gfeVersion },
                        serverCodecModeSupport = freshInfo.serverCodecModeSupport,
                        currentGameId = freshInfo.currentGameId,
                        stateString = freshInfo.state,
                        isServerBusy = freshInfo.isServerBusy,
                        reachability = HostReachability.ONLINE,
                        lastSeenEpochMs = System.currentTimeMillis()
                    )
                }
                val activeHost = hostStore.get(resolvedHost.id) ?: resolvedHost

                if (!forceResume && freshInfo.isServerBusy && freshInfo.currentGameId != 0 && freshInfo.currentGameId != appId) {
                    val runningTitle = _state.value.appsByHostId[activeHost.id]
                        ?.firstOrNull { it.id == freshInfo.currentGameId }
                        ?.title
                        ?: "App ${freshInfo.currentGameId}"
                    activeTarget = null
                    updateState { cur ->
                        cur.copy(
                            hosts = hostStore.list(),
                            hostOccupiedPrompt = HostOccupiedPrompt(
                                hostId = activeHost.id,
                                runningAppId = freshInfo.currentGameId,
                                runningAppTitle = runningTitle,
                                requestedAppId = appId,
                                requestedAppTitle = appTitle
                            ),
                            session = StreamSessionMetrics()
                        )
                    }
                    return@launch
                }

                val resume = forceResume || (freshInfo.isServerBusy && freshInfo.currentGameId == appId)
                val effectiveSettings = settingsStore.current().normalize(activeHost.capabilities)
                val networkPlan = StreamNetworkCondition.plan(
                    address = activeHost.primaryHostAddress,
                    vpnActive = vpnDetector()
                )
                val streamingRemotely = if (networkPlan.streamingRemotely) {
                    NativeMoonlightClient.STREAMING_REMOTELY_YES
                } else {
                    NativeMoonlightClient.STREAMING_REMOTELY_NO
                }
                activePlayAudioOnHost = effectiveSettings.playAudioOnHost
                activeConnectionType = when {
                    networkPlan.vpnDetected -> "VPN"
                    networkPlan.streamingRemotely -> "WAN"
                    else -> "LAN"
                }

                updateState { cur ->
                    cur.copy(
                        hosts = hostStore.list(),
                        session = cur.session.copy(
                            activity = StreamSessionActivity.LAUNCHING,
                            width = effectiveSettings.width,
                            height = effectiveSettings.height,
                            fps = effectiveSettings.fps,
                            bitrateKbps = effectiveSettings.effectiveBitrateKbps,
                            audioChannels = effectiveSettings.audioChannels.channelCount,
                            connectionType = activeConnectionType
                        )
                    )
                }

                val riAesKey = ByteArray(16).also { random.nextBytes(it) }
                val riAesKeyId = random.nextInt(Int.MAX_VALUE)
                val riAesIv = ByteArray(16)
                riAesIv[0] = ((riAesKeyId ushr 24) and 0xFF).toByte()
                riAesIv[1] = ((riAesKeyId ushr 16) and 0xFF).toByte()
                riAesIv[2] = ((riAesKeyId ushr 8) and 0xFF).toByte()
                riAesIv[3] = (riAesKeyId and 0xFF).toByte()

                inputController.updateInputOptions(
                    absoluteMouseMode = effectiveSettings.absoluteMouseMode,
                    swapFaceButtons = effectiveSettings.swapFaceButtons
                )
                inputController.updateStreamReferenceSize(
                    width = effectiveSettings.width,
                    height = effectiveSettings.height
                )

                val launchRes = httpClient.launchOrResume(
                    host = activeHost,
                    identity = id,
                    appId = appId,
                    settings = effectiveSettings,
                    riAesKey = riAesKey,
                    riAesKeyId = riAesKeyId,
                    resume = resume,
                    activeGamepadMask = inputController.activeGamepadMask().takeIf { it != 0 } ?: 1
                )
                if (!isActive || sessionGeneration.get() != generation) return@launch
                if (!launchRes.ok) {
                    throw LaunchStreamException(
                        StreamFailure(
                            stage = StreamFailureStage.LAUNCH,
                            kind = StreamFailureKind.APPLICATION_LAUNCH_FAILED,
                            message = launchRes.errorMessage.ifBlank { "Launch failed" },
                            recovery = StreamRecoveryAction.RETRY,
                            upstreamDetail = launchRes.errorMessage
                        )
                    )
                }

                val supportedFormats = SunshineHttpClient.resolveSupportedVideoFormats(effectiveSettings)
                val audioConfig = effectiveSettings.audioChannels.nativeAudioConfig
                val colorSpace = if (effectiveSettings.enableHdr) {
                    NativeMoonlightClient.COLORSPACE_REC_2020
                } else {
                    NativeMoonlightClient.COLORSPACE_REC_709
                }
                audioFrameCounter.set(0L)

                val decoder = StreamVideoDecoder(
                    onRequestIdr = { nativeOps.requestIdrFrame() },
                    onFrameRendered = { renderedFrames, isFirstFrame ->
                        handleRenderedFrame(generation, renderedFrames, isFirstFrame)
                    },
                    onDecoderConfigured = { decoderName ->
                        if (sessionGeneration.get() == generation) {
                            updateState { cur ->
                                cur.copy(session = cur.session.copy(decoderName = decoderName))
                            }
                        }
                    }
                )
                val boundSurface = synchronized(surfaceLock) {
                    activeVideoDecoder = decoder
                    activeSurface
                }
                activeAudioOutput = StreamAudioOutput()
                boundSurface?.let { decoder.bindSurface(it) }

                updateState { cur ->
                    cur.copy(
                        session = cur.session.copy(
                            activity = StreamSessionActivity.CONNECTING,
                            state = if (isReconnect) MoonlightSessionState.RECONNECTING else MoonlightSessionState.CONNECTING
                        )
                    )
                }

                playbackRuntime.beginExternalVideoSession(
                    descriptor = ExternalVideoSessionDescriptor(
                        sessionId = "moonlight:${activeHost.id}:$appId",
                        title = appTitle,
                        width = effectiveSettings.width,
                        height = effectiveSettings.height,
                        fps = effectiveSettings.fps,
                        onSurfaceReady = { surface ->
                            handleExternalSurfaceReady(SurfaceOwnerKind.WINDOW, surface)
                        },
                        onSurfaceDetached = {
                            handleExternalSurfaceDetached(SurfaceOwnerKind.NONE)
                        },
                        onStopRequested = {
                            if (!closingRuntimeSession.get()) {
                                endStream()
                            }
                        },
                        isLoadingProvider = { isSessionLoadingFlow.value },
                        statusLinesProvider = { sessionStatusLinesFlow.value },
                        isLoadingFlow = isSessionLoadingFlow,
                        statusLinesFlow = sessionStatusLinesFlow,
                        onSurfaceReadyWithOwner = { owner, surface ->
                            handleExternalSurfaceReady(owner, surface)
                        },
                        onSurfaceDetachedWithOwner = { owner ->
                            handleExternalSurfaceDetached(owner)
                        }
                    ),
                    presentation = presentation
                )

                startStatsTicker(generation)

                if (!isActive || sessionGeneration.get() != generation) return@launch
                val rc = nativeOps.startConnection(
                    address = activeHost.address,
                    appVersion = activeHost.appVersion,
                    gfeVersion = activeHost.gfeVersion,
                    rtspUrl = launchRes.rtspSessionUrl.ifBlank { null },
                    serverCodecModeSupport = activeHost.serverCodecModeSupport,
                    width = effectiveSettings.width,
                    height = effectiveSettings.height,
                    fps = effectiveSettings.fps,
                    bitrateKbps = effectiveSettings.effectiveBitrateKbps,
                    packetSize = networkPlan.packetSize,
                    streamingRemotely = streamingRemotely,
                    audioConfiguration = audioConfig,
                    supportedVideoFormats = supportedFormats,
                    colorSpace = colorSpace,
                    colorRange = NativeMoonlightClient.COLOR_RANGE_LIMITED,
                    riAesKey = riAesKey,
                    riAesIv = riAesIv,
                    callbacks = buildNativeCallbacks(generation, effectiveSettings)
                )
                if (rc != 0) {
                    throw LaunchStreamException(
                        StreamFailure(
                            stage = StreamFailureStage.CONNECT,
                            kind = StreamFailureKind.CONNECTION_REFUSED,
                            message = "Connection failed ($rc)",
                            recovery = StreamRecoveryAction.RETRY,
                            upstreamDetail = "LiStartConnection=$rc"
                        )
                    )
                }
            }.onFailure { err ->
                if (!isActive ||
                    err is CancellationException ||
                    sessionGeneration.get() != generation ||
                    _state.value.session.state == MoonlightSessionState.DISCONNECTED
                ) {
                    return@onFailure
                }
                stopStatsTicker()
                teardownNativeAndMedia()
                closePlaybackRuntimeSafely()
                val failure = (err as? LaunchStreamException)?.failure ?: StreamFailure(
                    stage = StreamFailureStage.LAUNCH,
                    kind = StreamFailureKind.UNREACHABLE,
                    message = err.message ?: err.javaClass.simpleName,
                    recovery = StreamRecoveryAction.RETRY,
                    upstreamDetail = err.message
                )
                publishLaunchFailure(hostId, appId, appTitle, failure)
            }
        }
    }

    private class LaunchStreamException(val failure: StreamFailure) : Exception(failure.message)

    private fun resolveFreshServerInfoForLaunch(
        host: MoonlightHostRecord,
        identity: NativeClientIdentity
    ): Pair<MoonlightHostRecord, SunshineServerInfo> {
        var lastError: Throwable? = null
        for (candidate in host.candidateAddresses) {
            val result = runCatching {
                httpClient.fetchServerInfo(
                    address = candidate.cleanHost,
                    httpPort = candidate.httpPort,
                    httpsPort = if (host.serverCertPem.isNotBlank()) candidate.httpsPort else null,
                    identity = if (host.serverCertPem.isNotBlank()) identity else null,
                    serverCertPem = host.serverCertPem
                )
            }
            if (result.isSuccess) {
                val info = result.getOrThrow()
                val updatedHost = if (!host.address.equals(candidate.cleanHost, ignoreCase = true) ||
                    host.effectivePortBase != candidate.portBase
                ) {
                    host.copy(
                        address = candidate.cleanHost,
                        httpPort = candidate.httpPort,
                        portBase = candidate.portBase,
                        httpsPort = info.httpsPort
                    )
                } else {
                    host.copy(httpsPort = info.httpsPort)
                }
                return updatedHost to info
            }
            lastError = result.exceptionOrNull()
        }
        throw lastError ?: IllegalStateException("Host unreachable")
    }

    private fun publishLaunchFailure(
        hostId: String,
        appId: Int,
        appTitle: String,
        failure: StreamFailure
    ) {
        updateState { cur ->
            cur.copy(
                statusMessage = failure.message,
                hostFailures = cur.hostFailures + (hostId to failure),
                launchFailurePrompt = LaunchFailurePrompt(
                    hostId = hostId,
                    appId = appId,
                    appTitle = appTitle,
                    failure = failure
                ),
                session = cur.session.copy(
                    state = MoonlightSessionState.FAILED,
                    activity = StreamSessionActivity.FAILED,
                    lastError = failure.message
                )
            )
        }
    }

    private suspend fun waitForHostToReleaseSession(
        host: MoonlightHostRecord,
        identity: NativeClientIdentity
    ) {
        for (attempt in 0 until HOST_RELEASE_POLL_ATTEMPTS) {
            delay(HOST_RELEASE_POLL_INTERVAL_MS)
            val info = runCatching {
                httpClient.fetchServerInfo(
                    address = host.address,
                    httpPort = host.httpPort,
                    httpsPort = if (host.serverCertPem.isNotBlank()) host.effectiveHttpsPort else null,
                    identity = if (host.serverCertPem.isNotBlank()) identity else null,
                    serverCertPem = host.serverCertPem,
                    fastFail = true
                )
            }.getOrNull() ?: continue
            if (!info.isServerBusy || info.currentGameId == 0) {
                return
            }
        }
    }

    fun endStream() {
        inputController.releaseAllPressedInputs()
        val target = activeTarget ?: suspendedTarget
        suspendedTarget = null
        val session = _state.value.session
        val hostId = target?.hostId ?: session.activeHostId?.takeIf {
            session.state != MoonlightSessionState.IDLE &&
                session.state != MoonlightSessionState.DISCONNECTED
        }
        val appTitle = target?.appTitle ?: session.activeAppTitle
        disconnectStream(quitHostApp = false)
        if (hostId != null) {
            quitHostAppWithRetry(hostId, appTitle)
        }
    }

    private fun quitHostAppWithRetry(hostId: String, appTitle: String) {
        val host = hostStore.get(hostId) ?: return
        val priorHostQuit = hostQuitJob
        val latch = CountDownLatch(1)
        pendingHostQuitLatch.set(latch)
        hostQuitJob = scope.launch {
            try {
                priorHostQuit?.join()
                val id = runCatching { ensureClientIdentity() }.getOrNull() ?: return@launch
                for (attempt in 1..HOST_QUIT_RETRY_ATTEMPTS) {
                    if (!isActive) return@launch
                    if (_state.value.session.state == MoonlightSessionState.CONNECTING ||
                        _state.value.session.state == MoonlightSessionState.STREAMING
                    ) {
                        return@launch
                    }
                    val cancelled = runCatching { httpClient.cancelActiveApp(host, id) }.getOrDefault(false)
                    if (cancelled) return@launch
                    if (attempt < HOST_QUIT_RETRY_ATTEMPTS) {
                        delay(HOST_QUIT_RETRY_DELAY_MS)
                    }
                }
                val stillBusy = runCatching {
                    val info = httpClient.fetchServerInfo(
                        address = host.address,
                        httpPort = host.httpPort,
                        httpsPort = if (host.serverCertPem.isNotBlank()) host.effectiveHttpsPort else null,
                        identity = if (host.serverCertPem.isNotBlank()) id else null,
                        serverCertPem = host.serverCertPem,
                        fastFail = true
                    )
                    info.isServerBusy && info.currentGameId != 0
                }.getOrDefault(false)
                if (stillBusy) {
                    updateState {
                        it.copy(
                            hostQuitFailureAlert = HostQuitFailureAlert(
                                appTitle = appTitle,
                                message = "Host may still be running $appTitle."
                            )
                        )
                    }
                }
            } finally {
                latch.countDown()
                pendingHostQuitLatch.compareAndSet(latch, null)
            }
        }
    }

    fun disconnectStream(quitHostApp: Boolean) {
        inputController.releaseAllPressedInputs()
        sessionGeneration.incrementAndGet()
        stopStatsTicker()
        autoCloseJob?.cancel()
        autoCloseJob = null
        suspendedTarget = null
        val prevLaunch = launchJob
        launchJob = null
        val prevTeardown = teardownJob
        teardownJob = null
        val hostId = _state.value.session.activeHostId
        val appTitle = _state.value.session.activeAppTitle
        activeTarget = null
        reachedStreamingInCurrentSession = false

        updateState { cur ->
            cur.copy(
                session = cur.session.copy(
                    state = MoonlightSessionState.DISCONNECTED,
                    activity = StreamSessionActivity.DISCONNECTED,
                    pointerCaptured = false
                )
            )
        }
        closePlaybackRuntimeSafely()
        runCatching { httpClient.cancelInFlightLaunch() }
        nativeOps.interruptConnection()
        prevLaunch?.cancel()

        if (!isMainLooperThread()) {
            if (quitHostApp && hostId != null) {
                val host = hostStore.get(hostId)
                if (host != null) {
                    runCatching {
                        val id = ensureClientIdentity()
                        httpClient.cancelActiveApp(host, id)
                    }
                }
            }
            if (prevLaunch != null || prevTeardown != null) {
                runBlocking {
                    prevLaunch?.join()
                    prevTeardown?.join()
                }
            }
            teardownNativeAndMedia()
        } else {
            teardownJob = scope.launch {
                prevLaunch?.join()
                prevTeardown?.join()
                teardownNativeAndMedia()
            }
            if (quitHostApp && hostId != null) {
                quitHostAppWithRetry(hostId, appTitle)
            }
        }
    }

    private fun teardownNativeAndMedia() {
        nativeOps.stopConnection()
        val videoDec = synchronized(surfaceLock) {
            val current = activeVideoDecoder
            activeVideoDecoder = null
            current
        }
        videoDec?.release()
        val audioOut = activeAudioOutput
        activeAudioOutput = null
        audioOut?.release()
    }

    private fun closePlaybackRuntimeSafely() {
        if (!closingRuntimeSession.compareAndSet(false, true)) return
        try {
            if (playbackRuntime.uiState.value.externalSession != null) {
                playbackRuntime.stopPlayback()
            }
        } finally {
            closingRuntimeSession.set(false)
        }
    }

    private fun handleRenderedFrame(generation: Long, renderedFrames: Long, isFirstFrame: Boolean) {
        if (sessionGeneration.get() != generation) return
        if (isFirstFrame) {
            reachedStreamingInCurrentSession = true
            updateState { cur ->
                cur.copy(
                    session = cur.session.copy(
                        state = MoonlightSessionState.STREAMING,
                        activity = StreamSessionActivity.STREAMING,
                        decodedFrames = renderedFrames,
                        renderedFrames = renderedFrames
                    )
                )
            }
        }
    }

    private fun startStatsTicker(generation: Long) {
        statsTickerJob?.cancel()
        statsTickerJob = scope.launch {
            var lastRendered = 0L
            var lastSampleMs = System.currentTimeMillis()
            while (isActive && sessionGeneration.get() == generation) {
                delay(STATS_TICKER_INTERVAL_MS)
                if (!isActive || sessionGeneration.get() != generation) break
                val nowMs = System.currentTimeMillis()
                val elapsedMs = (nowMs - lastSampleMs).coerceAtLeast(1L)
                val metrics = activeVideoDecoder?.metricsSnapshot()
                val currentRendered = metrics?.renderedFrames ?: lastRendered
                val deltaFrames = (currentRendered - lastRendered).coerceAtLeast(0L)
                val actualFps = deltaFrames * 1000.0 / elapsedMs.toDouble()
                lastRendered = currentRendered
                lastSampleMs = nowMs

                val rtt = nativeOps.estimatedRttInfo()
                updateState { cur ->
                    cur.copy(
                        session = cur.session.copy(
                            receivedFrames = metrics?.receivedFrames ?: cur.session.receivedFrames,
                            decodedFrames = metrics?.decodedFrames ?: cur.session.decodedFrames,
                            renderedFrames = currentRendered,
                            droppedFrames = metrics?.droppedFrames ?: cur.session.droppedFrames,
                            actualFps = actualFps,
                            decoderName = metrics?.decoderName?.ifBlank { cur.session.decoderName } ?: cur.session.decoderName,
                            audioFramesRendered = audioFrameCounter.get(),
                            rttMs = if (rtt.available) rtt.rttMs else cur.session.rttMs,
                            rttVarianceMs = if (rtt.available) rtt.varianceMs else cur.session.rttVarianceMs
                        )
                    )
                }
            }
        }
    }

    private fun stopStatsTicker() {
        statsTickerJob?.cancel()
        statsTickerJob = null
    }

    private fun isMainLooperThread(): Boolean =
        runCatching { Looper.getMainLooper()?.thread === Thread.currentThread() }.getOrDefault(false)

    internal fun onDiscoveredHostResolved(entry: DiscoveredHostEntry) {
        updateState { cur ->
            val key = "${entry.address}:${entry.port}"
            val updated = cur.discoveredHosts
                .filterNot { "${it.address}:${it.port}" == key || (entry.uniqueId.isNotBlank() && it.uniqueId == entry.uniqueId) } + entry
            cur.copy(discoveredHosts = updated.sortedBy { it.name.lowercase(Locale.ROOT) })
        }
    }

    fun startDiscovery() {
        val ctx = context ?: return
        val nsd = ctx.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        discoveryRequested.set(true)
        if (nsdListener != null) return
        startNsdDiscoveryInternal(nsd)
    }

    private fun startNsdDiscoveryInternal(nsd: NsdManager) {
        if (!discoveryRequested.get()) return
        val channel = Channel<NsdServiceInfo>(Channel.UNLIMITED)
        resolveChannel = channel
        discoveryResolveJob?.cancel()
        discoveryResolveJob = scope.launch {
            for (serviceInfo in channel) {
                if (!isActive || !discoveryRequested.get()) break
                val resolved = resolveServiceWithTimeout(nsd, serviceInfo) ?: continue
                val rawHost = resolved.hostAddresses.firstOrNull()?.hostAddress ?: continue
                val cleanHost = rawHost.substringBefore('%')
                val port = resolved.port.takeIf { it in 1..65535 } ?: HostAddress.DEFAULT_PORT_BASE
                val mac = resolved.attributes["mac"]?.let { String(it, Charsets.UTF_8).trim() }.orEmpty()
                val uniqueId = resolved.attributes["uniqueid"]?.let { String(it, Charsets.UTF_8).trim() }.orEmpty()
                val name = resolved.serviceName?.trim().orEmpty().ifBlank { cleanHost }
                onDiscoveredHostResolved(
                    DiscoveredHostEntry(
                        name = name,
                        address = cleanHost,
                        port = port,
                        macAddress = mac,
                        uniqueId = uniqueId
                    )
                )
            }
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                updateState { it.copy(isDiscovering = true) }
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                resolveChannel?.trySend(serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val lostName = serviceInfo.serviceName ?: return
                updateState { cur ->
                    cur.copy(discoveredHosts = cur.discoveredHosts.filterNot { it.name == lostName })
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                nsdListener = null
                updateState { it.copy(isDiscovering = false) }
                if (discoveryRequested.get()) {
                    scheduleDiscoveryRestart(nsd)
                }
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                nsdListener = null
                updateState { it.copy(isDiscovering = false) }
                if (discoveryRequested.get()) {
                    scheduleDiscoveryRestart(nsd)
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                nsdListener = null
                updateState { it.copy(isDiscovering = false) }
            }
        }
        nsdListener = listener
        runCatching {
            nsd.discoverServices("_nvstream._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            nsdListener = null
            updateState { it.copy(isDiscovering = false) }
            if (discoveryRequested.get()) {
                scheduleDiscoveryRestart(nsd)
            }
        }
    }

    private fun scheduleDiscoveryRestart(nsd: NsdManager) {
        discoveryRestartJob?.cancel()
        discoveryRestartJob = scope.launch {
            delay(DISCOVERY_RESTART_DELAY_MS)
            if (isActive && discoveryRequested.get() && nsdListener == null) {
                startNsdDiscoveryInternal(nsd)
            }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun resolveServiceWithTimeout(
        nsd: NsdManager,
        serviceInfo: NsdServiceInfo
    ): NsdServiceInfo? {
        return withTimeoutOrNull(NSD_RESOLVE_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                runCatching {
                    nsd.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) {
                            if (cont.isActive) cont.resume(null)
                        }

                        override fun onServiceResolved(si: NsdServiceInfo) {
                            if (cont.isActive) cont.resume(si)
                        }
                    })
                }.onFailure {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
    }

    fun stopDiscovery() {
        discoveryRequested.set(false)
        discoveryRestartJob?.cancel()
        discoveryRestartJob = null
        discoveryResolveJob?.cancel()
        discoveryResolveJob = null
        resolveChannel?.close()
        resolveChannel = null
        val listener = nsdListener
        nsdListener = null
        val nsd = context?.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (listener != null && nsd != null) {
            runCatching { nsd.stopServiceDiscovery(listener) }
        }
        updateState { it.copy(isDiscovering = false, discoveredHosts = emptyList()) }
    }

    fun resetCleanState() {
        synchronized(prewarmLock) {
            initialStateSynced = true
        }
        cancelPairing()
        disconnectStream(quitHostApp = false)
        stopDiscovery()
        stopReachabilityPolling()
        hostStore.clear()
        settingsStore.reset()
        appCacheStore.clear()
        val defaultSettings = MoonlightStreamSettings()
        inputController.updateInputOptions(
            absoluteMouseMode = defaultSettings.absoluteMouseMode,
            swapFaceButtons = defaultSettings.swapFaceButtons
        )
        updateState { GameStreamingUiState() }
    }

    fun reloadPersistedHosts() {
        synchronized(prewarmLock) {
            initialStateSynced = true
            cachedIdentity = null
            hostStore.reload()
            val restored = hostStore.list()
            val restoredSettings = settingsStore.current()
            inputController.updateInputOptions(
                absoluteMouseMode = restoredSettings.absoluteMouseMode,
                swapFaceButtons = restoredSettings.swapFaceButtons
            )
            updateState { cur ->
                val selectedId = restored.firstOrNull()?.id
                val appsMap = mutableMapOf<String, List<MoonlightAppEntry>>()
                val artworkMap = mutableMapOf<String, String>()
                for (host in restored) {
                    val cached = appCacheStore.loadApps(host.id)
                    if (!cached.isNullOrEmpty()) {
                        appsMap[host.id] = cached
                        hydrateArtworkPaths(host.id, cached, artworkMap)
                    }
                }
                cur.copy(
                    hosts = restored,
                    selectedHostId = selectedId,
                    appsByHostId = appsMap,
                    appArtworkPaths = artworkMap,
                    settings = restoredSettings
                )
            }
        }
    }

    private fun buildNativeCallbacks(
        generation: Long,
        settings: MoonlightStreamSettings
    ): NativeMoonlightCallbacks {
        return object : NativeMoonlightCallbacks {
            override fun onVideoSetup(videoFormat: Int, width: Int, height: Int, redrawRate: Int) {
                if (sessionGeneration.get() != generation) return
                playbackRuntime.updateExternalSessionDimensions(width, height, redrawRate)
                inputController.updateStreamReferenceSize(width, height)
                val hdrMeta = if (settings.enableHdr) nativeOps.hdrMetadata() else null
                activeVideoDecoder?.configureStream(
                    videoFormat = videoFormat,
                    width = width,
                    height = height,
                    redrawRate = redrawRate,
                    hdrEnabled = settings.enableHdr,
                    hdrMetadata = hdrMeta
                )
                updateState { cur ->
                    cur.copy(
                        session = cur.session.copy(
                            negotiatedVideoFormat = videoFormat,
                            width = width,
                            height = height,
                            fps = redrawRate,
                            activity = if (reachedStreamingInCurrentSession) {
                                StreamSessionActivity.STREAMING
                            } else {
                                StreamSessionActivity.WAITING_FOR_FIRST_FRAME
                            }
                        )
                    )
                }
            }

            override fun onVideoFrame(data: ByteArray, frameType: Int, ptsUs: Long, rtpTimestamp: Long): Int {
                if (sessionGeneration.get() != generation) return NativeMoonlightClient.DR_OK
                if (MOONLIGHT_TRACE_AVAILABLE) {
                    Trace.beginSection("enchron.moonlight.submitFrame")
                }
                return try {
                    val dec = activeVideoDecoder ?: return NativeMoonlightClient.DR_OK
                    dec.submitDecodeUnit(data, frameType, ptsUs)
                } finally {
                    if (MOONLIGHT_TRACE_AVAILABLE) {
                        Trace.endSection()
                    }
                }
            }

            override fun onAudioInit(sampleRate: Int, channels: Int, samplesPerFrame: Int) {
                if (sessionGeneration.get() != generation) return
                val out = activeAudioOutput ?: StreamAudioOutput().also { activeAudioOutput = it }
                out.configure(
                    sampleRate = sampleRate,
                    channels = channels,
                    samplesPerFrame = samplesPerFrame,
                    playAudioOnHost = activePlayAudioOnHost
                )
                updateState { cur ->
                    cur.copy(session = cur.session.copy(audioChannels = channels))
                }
            }

            override fun onAudioSamples(pcm: ShortArray) {
                if (sessionGeneration.get() != generation) return
                activeAudioOutput?.enqueuePcm16(pcm)
                audioFrameCounter.incrementAndGet()
            }

            override fun onStageStarting(stage: Int, stageName: String) {
                if (sessionGeneration.get() != generation) return
                updateState { cur ->
                    cur.copy(session = cur.session.copy(stageName = stageName))
                }
            }

            override fun onStageComplete(stage: Int, stageName: String) {
                if (sessionGeneration.get() != generation) return
                updateState { cur ->
                    cur.copy(session = cur.session.copy(stageName = "$stageName:ok"))
                }
            }

            override fun onStageFailed(stage: Int, stageName: String, errorCode: Int) {
                if (sessionGeneration.get() != generation) return
                stopStatsTicker()
                val portFlags = nativeOps.portFlagsFromStage(stage)
                val detail = "stage=$stageName code=$errorCode ports=0x${portFlags.toString(16)}"
                val failure = StreamFailure(
                    stage = StreamFailureStage.CONNECT,
                    kind = StreamFailureKind.CONNECTION_REFUSED,
                    message = "Stage $stageName failed ($errorCode)",
                    recovery = if (reachedStreamingInCurrentSession) StreamRecoveryAction.RECONNECT else StreamRecoveryAction.RETRY,
                    upstreamDetail = detail
                )
                val target = activeTarget
                scope.launch {
                    teardownNativeAndMedia()
                }
                if (!reachedStreamingInCurrentSession && target != null) {
                    closePlaybackRuntimeSafely()
                    publishLaunchFailure(target.hostId, target.appId, target.appTitle, failure)
                } else {
                    updateState { cur ->
                        val hostId = cur.session.activeHostId
                        cur.copy(
                            statusMessage = failure.message,
                            hostFailures = if (hostId != null) cur.hostFailures + (hostId to failure) else cur.hostFailures,
                            session = cur.session.copy(
                                state = MoonlightSessionState.FAILED,
                                activity = StreamSessionActivity.FAILED,
                                stageName = stageName,
                                lastError = failure.message
                            )
                        )
                    }
                }
            }

            override fun onConnectionStarted() {
                if (sessionGeneration.get() != generation) return
                updateState { cur ->
                    cur.copy(
                        session = cur.session.copy(
                            activity = if (reachedStreamingInCurrentSession) {
                                StreamSessionActivity.STREAMING
                            } else {
                                StreamSessionActivity.WAITING_FOR_FIRST_FRAME
                            }
                        )
                    )
                }
            }

            override fun onConnectionTerminated(errorCode: Int) {
                if (sessionGeneration.get() != generation) return
                inputController.releaseAllPressedInputs()
                stopStatsTicker()
                scope.launch {
                    teardownNativeAndMedia()
                }
                if (errorCode == 0) {
                    updateState { cur ->
                        cur.copy(
                            session = cur.session.copy(
                                state = MoonlightSessionState.DISCONNECTED,
                                activity = StreamSessionActivity.DISCONNECTED,
                                pointerCaptured = false,
                                lastError = null
                            )
                        )
                    }
                    autoCloseJob?.cancel()
                    autoCloseJob = scope.launch {
                        delay(GRACEFUL_TERMINATION_CLOSE_DELAY_MS)
                        if (isActive && sessionGeneration.get() == generation) {
                            closePlaybackRuntimeSafely()
                        }
                    }
                } else {
                    val failure = StreamFailure(
                        stage = StreamFailureStage.STREAM,
                        kind = StreamFailureKind.CONNECTION_LOST,
                        message = "Connection terminated ($errorCode)",
                        recovery = StreamRecoveryAction.RECONNECT,
                        upstreamDetail = "errorCode=$errorCode"
                    )
                    val target = activeTarget
                    if (!reachedStreamingInCurrentSession && target != null) {
                        closePlaybackRuntimeSafely()
                        publishLaunchFailure(target.hostId, target.appId, target.appTitle, failure)
                    } else {
                        updateState { cur ->
                            val hostId = cur.session.activeHostId
                            cur.copy(
                                statusMessage = failure.message,
                                hostFailures = if (hostId != null) cur.hostFailures + (hostId to failure) else cur.hostFailures,
                                session = cur.session.copy(
                                    state = MoonlightSessionState.FAILED,
                                    activity = StreamSessionActivity.FAILED,
                                    pointerCaptured = false,
                                    lastError = failure.message
                                )
                            )
                        }
                    }
                }
            }

            override fun onConnectionStatusUpdate(connectionStatus: Int) {
                if (sessionGeneration.get() != generation) return
                val hint = if (connectionStatus == NativeMoonlightClient.CONN_STATUS_POOR) {
                    StreamNetworkHint.POOR
                } else {
                    StreamNetworkHint.NONE
                }
                updateState { cur ->
                    cur.copy(session = cur.session.copy(networkHint = hint))
                }
            }

            override fun onRumble(controllerNumber: Int, lowFreqMotor: Int, highFreqMotor: Int) {
                inputController.applyRumble(controllerNumber, lowFreqMotor, highFreqMotor)
            }

            override fun onRumbleTriggers(controllerNumber: Int, leftTriggerMotor: Int, rightTriggerMotor: Int) {
                inputController.applyTriggerRumble(controllerNumber, leftTriggerMotor, rightTriggerMotor)
            }

            override fun onSetHdrMode(enabled: Boolean) {
                if (sessionGeneration.get() != generation) return
                val hdrMeta = if (enabled) nativeOps.hdrMetadata() else null
                activeVideoDecoder?.onHdrModeChanged(enabled, hdrMeta)
                updateState { cur ->
                    cur.copy(session = cur.session.copy(hdrActive = enabled))
                }
            }
        }
    }

    companion object {
        private const val ARTWORK_MAX_CONCURRENCY: Int = 4
        private const val APPLIST_MAX_ATTEMPTS: Int = 2
        private const val APPLIST_RETRY_DELAY_MS: Long = 1_000L
        private const val REACHABILITY_POLL_INTERVAL_MS: Long = 5_000L
        private const val DISCOVERY_RESTART_DELAY_MS: Long = 5_000L
        private const val NSD_RESOLVE_TIMEOUT_MS: Long = 3_000L
        private const val STATS_TICKER_INTERVAL_MS: Long = 500L
        private const val HOST_RELEASE_POLL_ATTEMPTS: Int = 12
        private const val HOST_RELEASE_POLL_INTERVAL_MS: Long = 750L
        private const val HOST_QUIT_RETRY_ATTEMPTS: Int = 2
        private const val HOST_QUIT_RETRY_DELAY_MS: Long = 1_000L
        private const val HOST_QUIT_AWAIT_TIMEOUT_MS: Long = 3_000L
        private const val GRACEFUL_TERMINATION_CLOSE_DELAY_MS: Long = 2_000L
    }
}

fun buildStreamingStatusLines(session: StreamSessionMetrics): List<String> {
    val lines = mutableListOf<String>()
    if (session.activeAppTitle.isNotBlank()) {
        lines.add(session.activeAppTitle)
    }
    if (session.stageName.isNotBlank()) {
        lines.add(session.stageName)
    }
    if (session.bitrateKbps > 0) {
        val mbps = session.bitrateKbps / 1000.0
        lines.add(String.format(Locale.US, "%.1f Mbps", mbps))
    }
    if (session.rttMs > 0) {
        lines.add("${session.rttMs} ms")
    }
    if (session.fps > 0) {
        lines.add("${session.fps} fps")
    }
    return lines
}
