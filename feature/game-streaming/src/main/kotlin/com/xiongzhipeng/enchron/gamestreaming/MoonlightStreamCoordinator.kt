package com.xiongzhipeng.enchron.gamestreaming

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Looper
import android.os.Trace
import android.view.Surface
import com.xiongzhipeng.enchron.nativemedia.NativeClientIdentity
import com.xiongzhipeng.enchron.nativemedia.NativeMoonlightCallbacks
import com.xiongzhipeng.enchron.nativemedia.NativeMoonlightClient
import com.xiongzhipeng.enchron.playback.ExternalVideoSessionDescriptor
import com.xiongzhipeng.enchron.playback.PlaybackPresentation
import com.xiongzhipeng.enchron.playback.PlaybackRuntime
import com.xiongzhipeng.enchron.playbackcore.AudioTrackClockOutput
import com.xiongzhipeng.enchron.playbackcore.MediaCodecVideoDecoder
import com.xiongzhipeng.enchron.playbackcore.SurfaceOwnerKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private val MOONLIGHT_TRACE_AVAILABLE: Boolean = try {
    Trace.isEnabled()
    true
} catch (_: Throwable) {
    false
}

data class GameStreamingUiState(
    val hosts: List<MoonlightHostRecord> = emptyList(),
    val selectedHostId: String? = null,
    val apps: List<MoonlightAppEntry> = emptyList(),
    val settings: MoonlightStreamSettings = MoonlightStreamSettings(),
    val session: StreamSessionMetrics = StreamSessionMetrics(),
    val isDiscovering: Boolean = false,
    val isLoadingApps: Boolean = false,
    val pendingPin: String? = null,
    val statusMessage: String? = null
)

class MoonlightStreamCoordinator(
    private val playbackRuntime: PlaybackRuntime,
    private val context: Context? = null,
    private val storageDir: File? = null,
    deferInitialLoad: Boolean = false
) {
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
    private val httpClient by lazy { SunshineHttpClient() }
    private val random by lazy { SecureRandom() }
    private val prewarmLock = Any()
    @Volatile
    private var initialStateSynced: Boolean = !deferInitialLoad
    @Volatile
    private var launchJob: Job? = null
    @Volatile
    private var quitJob: Job? = null

    private val _state = MutableStateFlow(
        if (deferInitialLoad) {
            GameStreamingUiState()
        } else {
            val loadedHosts = hostStore.list()
            GameStreamingUiState(
                hosts = loadedHosts,
                selectedHostId = loadedHosts.firstOrNull()?.id,
                settings = settingsStore.current()
            )
        }
    )
    val state: StateFlow<GameStreamingUiState> = _state.asStateFlow()

    fun prewarm() {
        if (initialStateSynced) return
        synchronized(prewarmLock) {
            if (initialStateSynced) return
            hostStore.prewarm()
            settingsStore.prewarm()
            val restoredHosts = hostStore.list()
            val restoredSettings = settingsStore.current()
            val cur = _state.value
            _state.value = cur.copy(
                hosts = restoredHosts,
                selectedHostId = cur.selectedHostId ?: restoredHosts.firstOrNull()?.id,
                settings = restoredSettings
            )
            initialStateSynced = true
        }
    }

    val inputController = StreamInputController(
        context = context,
        onPointerCaptureChanged = { captured ->
            _state.value = _state.value.copy(
                session = _state.value.session.copy(pointerCaptured = captured)
            )
        },
        onSummonControlsDuringCapture = {
            playbackRuntime.summonControls()
            _state.value = _state.value.copy(
                session = _state.value.session.copy(
                    pointerCaptured = false,
                    controlsSummonedDuringCapture = true
                )
            )
        }
    )

    @Volatile
    private var cachedIdentity: NativeClientIdentity? = null

    @Volatile
    private var activeDecoder: MediaCodecVideoDecoder? = null

    @Volatile
    private var activeAudioOut: AudioTrackClockOutput? = null

    @Volatile
    private var activeSurface: Surface? = null

    @Volatile
    private var nsdListener: NsdManager.DiscoveryListener? = null

    private val videoFrameCounter = AtomicLong(0L)
    private val audioFrameCounter = AtomicLong(0L)
    private val pairCancelled = AtomicBoolean(false)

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
        val created = NativeMoonlightClient.generateClientIdentity()
        cachedIdentity = created
        if (file != null && created.ok) {
            runCatching {
                file.parentFile?.mkdirs()
                file.writeText(json.encodeToString(NativeClientIdentity.serializer(), created), Charsets.UTF_8)
            }
        }
        return created
    }

    fun addOrProbeHost(address: String, httpPort: Int = 47989): MoonlightHostRecord? {
        prewarm()
        return runCatching {
            val info = httpClient.fetchServerInfo(address, httpPort)
            val id = info.uniqueId.ifBlank { address }
            val existing = hostStore.get(id)
            val rec = MoonlightHostRecord(
                id = id,
                displayName = info.hostname,
                address = address,
                httpPort = httpPort,
                httpsPort = info.httpsPort,
                macAddress = info.macAddress,
                uniqueId = info.uniqueId,
                paired = info.pairStatus || existing?.paired == true,
                serverCertPem = existing?.serverCertPem.orEmpty(),
                appVersion = info.appVersion,
                gfeVersion = info.gfeVersion,
                serverCodecModeSupport = info.serverCodecModeSupport,
                currentGameId = info.currentGameId
            )
            hostStore.upsert(rec)
            _state.value = _state.value.copy(
                hosts = hostStore.list(),
                selectedHostId = rec.id,
                statusMessage = "Host ${rec.displayName} reachable (paired=${rec.paired})"
            )
            rec
        }.onFailure { err ->
            _state.value = _state.value.copy(statusMessage = "Host probe failed: ${err.message}")
        }.getOrNull()
    }

    fun cancelPairing() {
        pairCancelled.set(true)
        httpClient.cancelInFlightPair()
        _state.value = _state.value.copy(
            pendingPin = null,
            statusMessage = null
        )
    }

    fun pairHost(hostId: String, explicitPin: String? = null): Boolean {
        val host = hostStore.get(hostId) ?: return false
        httpClient.cancelInFlightPair()
        pairCancelled.set(false)
        val pin = explicitPin ?: "%04d".format(random.nextInt(10000))
        _state.value = _state.value.copy(pendingPin = pin, statusMessage = "Pairing PIN: $pin")
        return runCatching {
            val id = ensureClientIdentity()
            val serverCertPem = httpClient.pairWithPin(
                address = host.address,
                httpPort = host.httpPort,
                httpsPort = host.httpsPort,
                pin = pin,
                identity = id,
                appVersion = host.appVersion
            )
            val updated = host.copy(paired = true, serverCertPem = serverCertPem)
            hostStore.upsert(updated)
            _state.value = _state.value.copy(
                hosts = hostStore.list(),
                pendingPin = null,
                statusMessage = "Paired with ${updated.displayName}"
            )
            true
        }.onFailure { err ->
            if (pairCancelled.getAndSet(false)) {
                _state.value = _state.value.copy(
                    pendingPin = null,
                    statusMessage = null
                )
            } else {
                _state.value = _state.value.copy(
                    pendingPin = null,
                    statusMessage = "Pairing failed: ${err.message}"
                )
            }
        }.getOrDefault(false)
    }

    fun refreshAppList(hostId: String): List<MoonlightAppEntry> {
        val host = hostStore.get(hostId) ?: return emptyList()
        _state.value = _state.value.copy(selectedHostId = hostId, isLoadingApps = true)
        return runCatching {
            val id = ensureClientIdentity()
            val apps = httpClient.fetchAppList(host, id)
            _state.value = _state.value.copy(
                selectedHostId = hostId,
                apps = apps,
                isLoadingApps = false,
                statusMessage = null
            )
            apps
        }.onFailure { err ->
            _state.value = _state.value.copy(
                isLoadingApps = false,
                statusMessage = "App list failed: ${err.message}"
            )
        }.getOrDefault(emptyList())
    }

    fun updateSettings(next: MoonlightStreamSettings) {
        synchronized(prewarmLock) {
            initialStateSynced = true
            settingsStore.update(next)
            val hosts = hostStore.list()
            _state.value = _state.value.copy(
                hosts = hosts,
                selectedHostId = _state.value.selectedHostId ?: hosts.firstOrNull()?.id,
                settings = next
            )
        }
    }

    fun startStream(
        hostId: String,
        app: MoonlightAppEntry,
        presentation: PlaybackPresentation = PlaybackPresentation.WINDOW
    ) {
        val host = hostStore.get(hostId) ?: return
        val settings = settingsStore.current()
        val resume = host.currentGameId == app.id && app.id != 0
        _state.value = _state.value.copy(
            session = StreamSessionMetrics(
                state = MoonlightSessionState.CONNECTING,
                activeHostId = host.id,
                activeAppId = app.id,
                activeAppTitle = app.title,
                width = settings.width,
                height = settings.height,
                fps = settings.fps,
                bitrateKbps = settings.bitrateKbps
            )
        )
        playbackRuntime.beginExternalVideoSession(
            descriptor = ExternalVideoSessionDescriptor(
                sessionId = "moonlight:${host.id}:${app.id}",
                title = app.title,
                width = settings.width,
                height = settings.height,
                fps = settings.fps,
                onSurfaceReady = { surface ->
                    activeSurface = surface
                    activeDecoder?.switchSurface(SurfaceOwnerKind.WINDOW, surface)
                },
                onSurfaceDetached = {
                    val detached = activeSurface
                    activeSurface = null
                    activeDecoder?.detachSurface(SurfaceOwnerKind.WINDOW, detached)
                },
                onStopRequested = {
                    disconnectStream(quitHostApp = false)
                },
                isLoadingProvider = {
                    val current = _state.value.session
                    current.state == MoonlightSessionState.CONNECTING ||
                        current.state == MoonlightSessionState.RECONNECTING ||
                        (current.state == MoonlightSessionState.STREAMING && current.decodedFrames == 0L)
                },
                statusLinesProvider = {
                    buildStreamingStatusLines(_state.value.session)
                }
            ),
            presentation = presentation
        )

        val priorLaunch = launchJob
        val priorQuit = quitJob
        if (priorLaunch != null) {
            runCatching { httpClient.cancelInFlightLaunch() }
            runCatching { NativeMoonlightClient.interruptConnection() }
            priorLaunch.cancel()
        }
        launchJob = scope.launch {
            priorLaunch?.join()
            priorQuit?.join()
            if (!isActive || _state.value.session.state != MoonlightSessionState.CONNECTING) {
                return@launch
            }
            runCatching {
                val id = ensureClientIdentity()
                val riAesKey = ByteArray(16).also { random.nextBytes(it) }
                val riAesKeyId = random.nextInt(Int.MAX_VALUE)
                val riAesIv = ByteArray(16)
                riAesIv[0] = ((riAesKeyId ushr 24) and 0xFF).toByte()
                riAesIv[1] = ((riAesKeyId ushr 16) and 0xFF).toByte()
                riAesIv[2] = ((riAesKeyId ushr 8) and 0xFF).toByte()
                riAesIv[3] = (riAesKeyId and 0xFF).toByte()

                val launchRes = httpClient.launchOrResume(host, id, app.id, settings, riAesKey, riAesKeyId, resume)
                if (!isActive || _state.value.session.state != MoonlightSessionState.CONNECTING) {
                    return@launch
                }
                if (!launchRes.ok) {
                    throw IllegalStateException("Launch failed: ${launchRes.errorMessage}")
                }
                val supportedFormats = resolveVideoFormats(settings)
                val audioConfig = if (settings.enableSurroundAudio) {
                    NativeMoonlightClient.AUDIO_CONFIGURATION_51_SURROUND
                } else {
                    NativeMoonlightClient.AUDIO_CONFIGURATION_STEREO
                }
                val colorSpace = if (settings.enableHdr) {
                    NativeMoonlightClient.COLORSPACE_REC_2020
                } else {
                    NativeMoonlightClient.COLORSPACE_REC_709
                }
                videoFrameCounter.set(0L)
                audioFrameCounter.set(0L)

                if (!isActive || _state.value.session.state != MoonlightSessionState.CONNECTING) {
                    return@launch
                }
                val rc = NativeMoonlightClient.startConnection(
                    address = host.address,
                    appVersion = host.appVersion,
                    gfeVersion = host.gfeVersion,
                    rtspUrl = launchRes.rtspSessionUrl.ifBlank { null },
                    serverCodecModeSupport = host.serverCodecModeSupport,
                    width = settings.width,
                    height = settings.height,
                    fps = settings.fps,
                    bitrateKbps = settings.bitrateKbps,
                    audioConfiguration = audioConfig,
                    supportedVideoFormats = supportedFormats,
                    colorSpace = colorSpace,
                    colorRange = NativeMoonlightClient.COLOR_RANGE_LIMITED,
                    riAesKey = riAesKey,
                    riAesIv = riAesIv,
                    callbacks = buildNativeCallbacks()
                )
                if (rc != 0) {
                    throw IllegalStateException("LiStartConnection returned $rc")
                }
            }.onFailure { err ->
                if (!isActive ||
                    err is kotlinx.coroutines.CancellationException ||
                    _state.value.session.state == MoonlightSessionState.DISCONNECTED
                ) {
                    return@onFailure
                }
                val msg = err.message ?: err.javaClass.simpleName
                _state.value = _state.value.copy(
                    statusMessage = msg,
                    session = _state.value.session.copy(
                        state = MoonlightSessionState.FAILED,
                        lastError = msg
                    )
                )
            }
        }
    }

    fun disconnectStream(quitHostApp: Boolean) {
        val prevLaunch = launchJob
        launchJob = null
        val prevQuit = quitJob
        quitJob = null
        val hostId = _state.value.session.activeHostId
        _state.value = _state.value.copy(
            session = _state.value.session.copy(
                state = MoonlightSessionState.DISCONNECTED,
                pointerCaptured = false
            )
        )
        runCatching { httpClient.cancelInFlightLaunch() }
        runCatching { NativeMoonlightClient.interruptConnection() }
        prevLaunch?.cancel()
        if (!isMainLooperThread()) {
            if (prevLaunch != null || prevQuit != null) {
                runBlocking {
                    prevLaunch?.join()
                    prevQuit?.join()
                }
            }
            runCatching { NativeMoonlightClient.stopConnection() }
            activeDecoder?.close()
            activeDecoder = null
            activeAudioOut?.close()
            activeAudioOut = null
            if (quitHostApp && hostId != null) {
                val host = hostStore.get(hostId)
                if (host != null) {
                    runCatching {
                        val id = ensureClientIdentity()
                        httpClient.cancelActiveApp(host, id)
                    }
                }
            }
        } else {
            activeDecoder?.close()
            activeDecoder = null
            activeAudioOut?.close()
            activeAudioOut = null
            quitJob = scope.launch {
                prevLaunch?.join()
                prevQuit?.join()
                runCatching { NativeMoonlightClient.stopConnection() }
                if (quitHostApp && hostId != null) {
                    val host = hostStore.get(hostId) ?: return@launch
                    runCatching {
                        val id = ensureClientIdentity()
                        httpClient.cancelActiveApp(host, id)
                    }
                }
            }
        }
    }

    private fun isMainLooperThread(): Boolean =
        runCatching { Looper.getMainLooper()?.thread === Thread.currentThread() }.getOrDefault(false)

    fun startDiscovery() {
        val ctx = context ?: return
        val nsd = ctx.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        if (nsdListener != null) return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                _state.value = _state.value.copy(isDiscovering = true)
            }
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                nsd.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) = Unit
                    override fun onServiceResolved(si: NsdServiceInfo) {
                        val hostAddr = si.host?.hostAddress ?: return
                        scope.launch { addOrProbeHost(hostAddr, si.port.takeIf { it > 0 } ?: 47989) }
                    }
                })
            }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
            override fun onDiscoveryStopped(serviceType: String) {
                _state.value = _state.value.copy(isDiscovering = false)
            }
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                nsdListener = null
                _state.value = _state.value.copy(isDiscovering = false)
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        nsdListener = listener
        runCatching { nsd.discoverServices("_nvstream._tcp.", NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure {
                nsdListener = null
                _state.value = _state.value.copy(isDiscovering = false)
            }
    }

    fun stopDiscovery() {
        val ctx = context ?: return
        val listener = nsdListener ?: return
        nsdListener = null
        val nsd = ctx.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        runCatching { nsd.stopServiceDiscovery(listener) }
    }

    fun resetCleanState() {
        synchronized(prewarmLock) {
            initialStateSynced = true
        }
        cancelPairing()
        disconnectStream(quitHostApp = false)
        stopDiscovery()
        hostStore.clear()
        settingsStore.reset()
        _state.value = GameStreamingUiState()
    }

    fun reloadPersistedHosts() {
        synchronized(prewarmLock) {
            initialStateSynced = true
            cachedIdentity = null
            hostStore.reload()
            val restored = hostStore.list()
            _state.value = _state.value.copy(
                hosts = restored,
                selectedHostId = restored.firstOrNull()?.id,
                settings = settingsStore.current()
            )
        }
    }

    private fun resolveVideoFormats(settings: MoonlightStreamSettings): Int {
        return when (settings.codecPreference) {
            MoonlightCodecPreference.H264 -> NativeMoonlightClient.VIDEO_FORMAT_H264
            MoonlightCodecPreference.HEVC -> if (settings.enableHdr) {
                NativeMoonlightClient.VIDEO_FORMAT_H265_MAIN10 or NativeMoonlightClient.VIDEO_FORMAT_H265
            } else {
                NativeMoonlightClient.VIDEO_FORMAT_H265
            }
            MoonlightCodecPreference.AV1 -> if (settings.enableHdr) {
                NativeMoonlightClient.VIDEO_FORMAT_AV1_MAIN10 or NativeMoonlightClient.VIDEO_FORMAT_AV1_MAIN8
            } else {
                NativeMoonlightClient.VIDEO_FORMAT_AV1_MAIN8
            }
            MoonlightCodecPreference.AUTO -> NativeMoonlightClient.VIDEO_FORMAT_H265 or NativeMoonlightClient.VIDEO_FORMAT_H264
        }
    }

    private fun buildNativeCallbacks(): NativeMoonlightCallbacks {
        return object : NativeMoonlightCallbacks {
            override fun onVideoSetup(videoFormat: Int, width: Int, height: Int, redrawRate: Int) {
                val codecName = when {
                    (videoFormat and 0xF000) != 0 -> "av1"
                    (videoFormat and 0x0F00) != 0 -> "hevc"
                    else -> "h264"
                }
                activeDecoder?.close()
                val dec = MediaCodecVideoDecoder()
                dec.configure(
                    codecName = codecName,
                    videoWidth = width,
                    videoHeight = height,
                    annexBCsd = null,
                    outputSurface = activeSurface,
                    owner = SurfaceOwnerKind.WINDOW,
                    enableLowLatency = true
                )
                activeDecoder = dec
                _state.value = _state.value.copy(
                    session = _state.value.session.copy(
                        negotiatedVideoFormat = videoFormat,
                        width = width,
                        height = height,
                        fps = redrawRate
                    )
                )
            }

            override fun onVideoFrame(data: ByteArray, frameType: Int, ptsUs: Long, rtpTimestamp: Long): Int {
                if (MOONLIGHT_TRACE_AVAILABLE) {
                    Trace.beginSection("enchron.moonlight.submitFrame")
                }
                try {
                    val dec = activeDecoder ?: return NativeMoonlightClient.DR_OK
                    val ok = dec.queueInput(
                        data = data,
                        offset = 0,
                        size = data.size,
                        ptsUs = ptsUs,
                        isKeyframe = frameType == NativeMoonlightClient.FRAME_TYPE_IDR,
                        epoch = 1L,
                        timeoutUs = 2_000L
                    )
                    if (!ok) return NativeMoonlightClient.DR_NEED_IDR
                    dec.drainOutput(audioClockUs = ptsUs, isPaused = false, lowLatencyImmediate = true)
                    val count = videoFrameCounter.incrementAndGet()
                    if ((count % 30L) == 0L) {
                        val rtt = NativeMoonlightClient.estimatedRttInfo()
                        _state.value = _state.value.copy(
                            session = _state.value.session.copy(
                                decodedFrames = count,
                                droppedFrames = dec.droppedFrameCount,
                                rttMs = if (rtt.available) rtt.rttMs else _state.value.session.rttMs,
                                rttVarianceMs = if (rtt.available) rtt.varianceMs else _state.value.session.rttVarianceMs
                            )
                        )
                    }
                    return NativeMoonlightClient.DR_OK
                } finally {
                    if (MOONLIGHT_TRACE_AVAILABLE) {
                        Trace.endSection()
                    }
                }
            }

            override fun onAudioInit(sampleRate: Int, channels: Int, samplesPerFrame: Int) {
                activeAudioOut?.close()
                val out = AudioTrackClockOutput()
                out.configure(sampleRate, channels, containerContext = context, lowLatency = true)
                out.play(0L)
                activeAudioOut = out
            }

            override fun onAudioSamples(pcm: ShortArray) {
                activeAudioOut?.writePcm16(pcm)
                val c = audioFrameCounter.incrementAndGet()
                if ((c % 50L) == 0L) {
                    _state.value = _state.value.copy(
                        session = _state.value.session.copy(audioFramesRendered = c)
                    )
                }
            }

            override fun onStageStarting(stage: Int, stageName: String) {
                _state.value = _state.value.copy(
                    session = _state.value.session.copy(stageName = stageName)
                )
            }

            override fun onStageComplete(stage: Int, stageName: String) {
                _state.value = _state.value.copy(
                    session = _state.value.session.copy(stageName = "$stageName:ok")
                )
            }

            override fun onStageFailed(stage: Int, stageName: String, errorCode: Int) {
                _state.value = _state.value.copy(
                    session = _state.value.session.copy(
                        state = MoonlightSessionState.FAILED,
                        stageName = stageName,
                        lastError = "Stage $stageName failed ($errorCode)"
                    )
                )
            }

            override fun onConnectionStarted() {
                _state.value = _state.value.copy(
                    session = _state.value.session.copy(state = MoonlightSessionState.STREAMING)
                )
            }

            override fun onConnectionTerminated(errorCode: Int) {
                _state.value = _state.value.copy(
                    session = _state.value.session.copy(
                        state = if (errorCode == 0) MoonlightSessionState.DISCONNECTED else MoonlightSessionState.FAILED,
                        lastError = if (errorCode == 0) null else "Connection terminated ($errorCode)"
                    )
                )
            }

            override fun onRumble(controllerNumber: Int, lowFreqMotor: Int, highFreqMotor: Int) {
                inputController.applyRumble(lowFreqMotor, highFreqMotor)
            }

            override fun onSetHdrMode(enabled: Boolean) {
                _state.value = _state.value.copy(
                    session = _state.value.session.copy(hdrActive = enabled)
                )
            }
        }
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
        lines.add(String.format(java.util.Locale.US, "%.1f Mbps", mbps))
    }
    if (session.rttMs > 0) {
        lines.add("${session.rttMs} ms")
    }
    if (session.fps > 0) {
        lines.add("${session.fps} fps")
    }
    return lines
}
