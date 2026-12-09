package com.urjalabs.tv.edgeai

import android.content.ComponentCallbacks2
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Debug
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import com.urjalabs.tv.edgeai.daemon.UrjaDaemonService
import com.urjalabs.tv.edgeai.internal.TvHardwareDiagnostics
import com.urjalabs.tv.edgeai.internal.UrjaNativeBridge
import com.urjalabs.tv.edgeai.ipc.IUrjaTelemetryDaemon
import com.urjalabs.tv.edgeai.storage.CircularTelemetryStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Public entry point for **UrjaTV-EdgeAI v0.2.0**:
 * 1. Auto-discovers `/vendor/bin/hw/urjatvd` on OEM Android TV firmware, or falls back to `:urjatvd`
 *    on retail TVs, mapping the zero-copy `ashmem` SeqLock ring buffer (`PROT_READ`).
 * 2. Fuses real Linux `/proc/pressure/memory` (PSI), `/proc/<pid>/smaps_rollup` OLS velocity,
 *    `/sys/class/thermal`, real TCP gateway handshake RTT, and real [UrjaTransferListener] HTTP TTFB
 *    inside a pure 236-byte ARM NEON INT8 QAT neural network (zero post-hoc `std::max` overrides).
 * 3. Executes real physical DRAM shedding via [UrjaLoadControl] (`50s -> 10s` forward buffer +
 *    `DefaultAllocator.trim()`) and preemptive ABR clamping (`TrackSelectionParameters`) 4–5s before stall.
 */
@OptIn(UnstableApi::class)
class UrjaTvEdgeAi private constructor(
    private val appContext: Context,
    private val exoPlayer: ExoPlayer,
    private val trackSelector: DefaultTrackSelector,
    private val deviceId: String,
    private val loadControl: UrjaLoadControl?,
    private val transferListener: UrjaTransferListener?
) {
    companion object {
        private const val TAG = "UrjaTvEdgeAi"
        private const val PREEMPTIVE_BITRATE_CAP_BPS = 950_000 // ~950 Kbps safe 540p rung

        /**
         * Creates a Media3 [DefaultMediaSourceFactory] pre-wired with [transferListener] so every
         * HLS / DASH / progressive HTTP request reports exact monotonic Time-To-First-Byte (`TTFB`).
         */
        @JvmStatic
        @JvmOverloads
        fun createMediaSourceFactory(
            context: Context,
            transferListener: UrjaTransferListener,
            userAgent: String = "UrjaTV-EdgeAI/0.2.0"
        ): DefaultMediaSourceFactory {
            val httpFactory = DefaultHttpDataSource.Factory()
                .setUserAgent(userAgent)
                .setTransferListener(transferListener)
                .setAllowCrossProtocolRedirects(true)
            val dataSourceFactory = DefaultDataSource.Factory(context, httpFactory)
                .setTransferListener(transferListener)
            return DefaultMediaSourceFactory(dataSourceFactory)
        }

        @JvmStatic
        @JvmOverloads
        fun attach(
            context: Context,
            exoPlayer: ExoPlayer,
            trackSelector: DefaultTrackSelector,
            deviceId: String = "STB-${android.os.Build.MODEL.replace(' ', '-')}",
            listener: UrjaQoEListener? = null,
            loadControl: UrjaLoadControl? = null,
            transferListener: UrjaTransferListener? = null
        ): UrjaTvEdgeAi {
            return UrjaTvEdgeAi(
                context.applicationContext,
                exoPlayer,
                trackSelector,
                deviceId,
                loadControl,
                transferListener
            ).also { engine ->
                if (listener != null) engine.addListener(listener)
                engine.start()
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val listeners = CopyOnWriteArraySet<UrjaQoEListener>()
    private val sqliteStore = CircularTelemetryStore(appContext)
    private val siliconTier = TvHardwareDiagnostics.detectSiliconTier(appContext)
    private val previousLmkdExit = TvHardwareDiagnostics.checkPreviousLmkdExit(appContext)

    private var daemonProxy: IUrjaTelemetryDaemon? = null
    private var usingVendorHal: Boolean = false
    private var ringPfd: ParcelFileDescriptor? = null
    private var ringHandle: Long = 0L
    private var pollJob: Job? = null

    @Volatile private var latestDecoderName: String = "Codec2 (initializing)"
    @Volatile private var latestBitrateKbps: Int = 2400
    @Volatile private var fallbackManifestTtfbMs: Int = 45
    @Volatile private var cumulativeDroppedFrames: Int = 0
    @Volatile private var activeAbrCapKbps: Int? = null
    @Volatile private var memoryAbrCapActive: Boolean = false
    @Volatile private var totalReclaimedDramMb: Float = 0f
    @Volatile private var activeFaultMask: Int = 0

    private var selfHealCount: Int = 0
    private var lastIncidentPersistMs: Long = 0L
    private var lastAbrClampMs: Long = 0L
    private var lastAbrUnclampMs: Long = 0L
    private var lastMemoryShedMs: Long = 0L
    private var lastValidBufferMs: Int = 12_000

    private val _state = MutableStateFlow(
        UrjaTelemetrySnapshot(
            clientUiPid = Process.myPid(),
            siliconTier = siliconTier,
            lastLmkdExitDetected = previousLmkdExit,
            sqliteIncidentCount = sqliteStore.countStoredIncidents()
        )
    )
    val telemetryFlow: StateFlow<UrjaTelemetrySnapshot> = _state.asStateFlow()

    fun addListener(listener: UrjaQoEListener) {
        listeners.add(listener)
    }

    fun removeListener(listener: UrjaQoEListener) {
        listeners.remove(listener)
    }

    private val analyticsListener = object : AnalyticsListener {
        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long
        ) {
            latestDecoderName = decoderName
        }

        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?
        ) {
            if (format.bitrate > 0) {
                latestBitrateKbps = format.bitrate / 1000
            } else if (format.height > 0) {
                latestBitrateKbps = when {
                    format.height >= 1080 -> 4800
                    format.height >= 720 -> 2400
                    else -> 900
                }
            }
        }

        override fun onDroppedVideoFrames(
            eventTime: AnalyticsListener.EventTime,
            droppedFrames: Int,
            elapsedMs: Long
        ) {
            cumulativeDroppedFrames += droppedFrames
        }

        override fun onLoadCompleted(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData
        ) {
            // Fallback real TTFB estimator for callers that didn't wire UrjaTransferListener:
            // HLS/DASH manifest & init-segment loads (< 32 KB) are dominated by HTTP header TTFB.
            val durMs = loadEventInfo.loadDurationMs
            val bytes = loadEventInfo.bytesLoaded
            if (durMs > 0 && (mediaLoadData.dataType == C.DATA_TYPE_MANIFEST || bytes in 1L..32_768L)) {
                fallbackManifestTtfbMs = durMs.coerceIn(1L, 3_500L).toInt()
            }
        }

        override fun onPlayerError(eventTime: AnalyticsListener.EventTime, error: PlaybackException) {
            Log.w(TAG, "ExoPlayer PlaybackException code=${error.errorCodeName} — scheduling automatic stream self-heal!")
            scope.launch {
                delay(1500L)
                if (isActive && exoPlayer.playbackState == Player.STATE_IDLE) {
                    val resumePos = exoPlayer.currentPosition.coerceAtLeast(0L)
                    selfHealCount++
                    exoPlayer.prepare()
                    if (resumePos > 0L) exoPlayer.seekTo(resumePos)
                    exoPlayer.playWhenReady = true
                    Log.i(TAG, "STREAM SELF-HEALING RECONNECT: re-prepared ExoPlayer at pos=${resumePos}ms after ${error.errorCodeName}")
                    listeners.forEach { l ->
                        runCatching { l.onSelfHealingTriggered(SelfHealAction.EXOPLAYER_STREAM_AUTO_RECONNECT, selfHealCount) }
                    }
                }
            }
        }

        override fun onVideoDisabled(eventTime: AnalyticsListener.EventTime, decoderCounters: DecoderCounters) {}
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val proxy = IUrjaTelemetryDaemon.Stub.asInterface(service) ?: return
            daemonProxy = proxy
            service?.linkToDeath({
                Log.w(TAG, "Remote :urjatvd process died — cleaning up mmap & awaiting auto-rebind!")
                unmapRing()
            }, 0)

            val pfd = proxy.sharedRingBufferFd
            if (pfd != null) {
                ringPfd = pfd
                ringHandle = UrjaNativeBridge.nativeMapReadOnlyRing(pfd.fd)
                Log.i(TAG, "Mapped zero-copy ashmem ring in UI PID=${Process.myPid()} from Daemon PID=${proxy.daemonPid}")
            }
            proxy.setFaultMask(activeFaultMask)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            daemonProxy = null
            unmapRing()
        }
    }

    private fun start() {
        exoPlayer.addAnalyticsListener(analyticsListener)

        val outPid = IntArray(1)
        val vendorFd = UrjaNativeBridge.nativeTryConnectVendorHal(outPid)
        if (vendorFd >= 0) {
            usingVendorHal = true
            val pfd = ParcelFileDescriptor.adoptFd(vendorFd)
            ringPfd = pfd
            ringHandle = UrjaNativeBridge.nativeMapReadOnlyRing(pfd.fd)
            UrjaNativeBridge.nativeVendorHalSetFaultMask(activeFaultMask)
            Log.i(TAG, "Bound to OEM /vendor HAL urjatvd (PID=${outPid[0]}) via zero-copy ashmem")
        } else {
            usingVendorHal = false
            val intent = Intent(appContext, UrjaDaemonService::class.java)
            appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        }

        pollJob = scope.launch {
            val floats = FloatArray(6)
            val longs = LongArray(15)
            while (isActive) {
                if (exoPlayer.playbackState == Player.STATE_ENDED) {
                    exoPlayer.seekTo(0L)
                    exoPlayer.playWhenReady = true
                }
                val rawBufMs = exoPlayer.totalBufferedDuration.coerceAtLeast(0L).toInt()
                val nowTickMs = SystemClock.elapsedRealtime()
                // Media3 HlsMediaPeriod transiently reports totalBufferedDuration=0 while splicing a newly
                // upgraded variant playlist; preserve lastValidBufferMs unless player is actually buffering.
                val bufMs = if (rawBufMs == 0 && exoPlayer.playbackState == Player.STATE_READY &&
                    (nowTickMs - lastAbrUnclampMs < 4_500L || exoPlayer.isPlaying)
                ) {
                    lastValidBufferMs
                } else {
                    if (rawBufMs > 0) lastValidBufferMs = rawBufMs
                    rawBufMs
                }
                val realHttpTtfbMs = transferListener?.latestTtfbMs?.takeIf { it > 0 } ?: fallbackManifestTtfbMs

                val ioQuad = withContext(Dispatchers.IO) {
                    val h = TvHardwareDiagnostics.queryHdcpLevel()
                    val t = TvHardwareDiagnostics.queryThermalStatus(appContext)
                    val r = TvHardwareDiagnostics.queryWifiRssiDbm(appContext)
                    val gwRtt = TvHardwareDiagnostics.measureGatewayRttMs(appContext)
                    try {
                        if (usingVendorHal) {
                            UrjaNativeBridge.nativeVendorHalPushMetrics(
                                r, gwRtt, realHttpTtfbMs, bufMs,
                                cumulativeDroppedFrames, h.first, t.first
                            )
                        } else {
                            daemonProxy?.pushAppContextMetrics(
                                r, gwRtt, realHttpTtfbMs, bufMs,
                                cumulativeDroppedFrames, h.first, t.first
                            )
                        }
                    } catch (_: Throwable) {}
                    arrayOf<Any>(h, t, r, gwRtt)
                }
                @Suppress("UNCHECKED_CAST")
                val hdcpPair = ioQuad[0] as Pair<Int, String>
                @Suppress("UNCHECKED_CAST")
                val thermPair = ioQuad[1] as Pair<Int, String>
                val (_, hdcpLabel) = hdcpPair
                val (_, thermName) = thermPair

                val handle = ringHandle
                if (handle != 0L && UrjaNativeBridge.nativeReadSeqLockSnapshot(handle, floats, longs)) {
                    val packedMeta = longs[14]
                    val rootCode = (packedMeta ushr 32).toInt()
                    val suppressed = ((packedMeta ushr 16) and 0xFFFFL).toInt()
                    val latencyUs = (packedMeta and 0xFFFFL).toInt()
                    val anomaly = floats[3]
                    val abrRisk = floats[4]
                    val memPsi = floats[5]
                    val memAvailMb = longs[4].toInt()
                    val rootCause = RootCause.fromCode(rootCode)

                    // 1. Preemptive ABR Bitrate Control (network stall risk OR thermal decode overload!)
                    applyPreemptiveAbrPolicy(abrRisk, anomaly, memAvailMb, bufMs)

                    // 2. Selective Anomaly Persistence (SQLite + OTLP Protobuf), DRAM Shedding & Callbacks
                    var sqliteCount = _state.value.sqliteIncidentCount
                    var protoSize = _state.value.lastProtobufBytes
                    var jsonPreview = _state.value.lastOtlpJsonPreview
                    var emittedProto: ByteArray? = null
                    var firedIncidentThisTick = false
                    val nowElapsed = SystemClock.elapsedRealtime()

                    if ((anomaly >= 0.75f || abrRisk >= 0.75f) && (nowElapsed - lastIncidentPersistMs >= 2500L)) {
                        lastIncidentPersistMs = nowElapsed
                        firedIncidentThisTick = true
                        if (rootCause == RootCause.MEMORY_LEAK_PRESSURE) {
                            triggerPreemptiveDramSelfHealing(bufMs)
                        }
                        val protoBytes = UrjaNativeBridge.nativeEncodeOtlpProtobuf(handle, deviceId)
                        jsonPreview = UrjaNativeBridge.nativeEncodeOtlpJson(handle, deviceId)
                        if (protoBytes != null) {
                            emittedProto = protoBytes
                            protoSize = protoBytes.size
                            sqliteCount = sqliteStore.recordIncident(
                                System.currentTimeMillis(),
                                rootCode,
                                anomaly,
                                protoBytes,
                                jsonPreview
                            )
                            Log.i(TAG, "Persisted OTLP Protobuf (${protoBytes.size} B) to Circular SQLite (rows=$sqliteCount, cause=${rootCause.label})")
                        }
                    } else if (loadControl?.isMemorySheddingActive == true) {
                        // Keep trimming any newly retired 64KB segments while memory shedding is active
                        val freedBytes = loadControl.trimAllocator()
                        if (freedBytes > 0) {
                            totalReclaimedDramMb += freedBytes / (1024f * 1024f)
                        }
                    }

                    val allocMb = (loadControl?.allocatedBufferBytes() ?: 0) / (1024f * 1024f)
                    val effectiveHdcpLabel = if (longs[13].toInt() == 1) "HDCP-None (Link Fault!)" else hdcpLabel
                    val effectiveTherm = if (longs[7].toInt() >= 4) "CRITICAL" else thermName

                    val snapshot = UrjaTelemetrySnapshot(
                        seqNumber = longs[0],
                        monotonicTimeMs = longs[1],
                        daemonPid = longs[2].toInt(),
                        clientUiPid = Process.myPid(),
                        foregroundPid = longs[3].toInt(),
                        memAvailableMb = memAvailMb,
                        memTotalMb = longs[5].toInt(),
                        memoryPsiAvg10 = memPsi,
                        appPssMb = longs[6].toInt(),
                        pssSlopeMbPerMin = floats[0],
                        playerBufferAllocatedMb = allocMb,
                        lastReclaimedDramMb = totalReclaimedDramMb,
                        isMemorySheddingActive = loadControl?.isMemorySheddingActive == true,
                        cpuUsagePct = floats[1],
                        socTempCelsius = floats[2],
                        thermalStatusName = effectiveTherm,
                        wifiRssiDbm = longs[8].toInt(),
                        gatewayRttMs = longs[9].toInt(),
                        cdnTtfbMs = longs[10].toInt(),
                        bufferDurationMs = longs[11].toInt(),
                        droppedVideoFrames = longs[12].toInt(),
                        hdcpStatusLabel = effectiveHdcpLabel,
                        videoDecoderName = latestDecoderName,
                        currentVideoBitrateKbps = latestBitrateKbps,
                        abrCapBitrateKbps = activeAbrCapKbps,
                        anomalyScore = anomaly,
                        abrStallRisk5s = abrRisk,
                        rootCause = rootCause,
                        inferenceLatencyUs = latencyUs,
                        suppressedHeartbeats = suppressed,
                        sqliteIncidentCount = sqliteCount,
                        lastProtobufBytes = protoSize,
                        selfHealActionsCount = selfHealCount,
                        lastLmkdExitDetected = previousLmkdExit,
                        siliconTier = siliconTier,
                        isOemVendorHalActive = usingVendorHal,
                        activeFaultMask = activeFaultMask,
                        lastOtlpJsonPreview = jsonPreview
                    )
                    _state.value = snapshot

                    if (firedIncidentThisTick) {
                        listeners.forEach { l ->
                            runCatching { l.onAnomalyDetected(rootCause, anomaly, abrRisk, snapshot) }
                            if (emittedProto != null) {
                                runCatching { l.onOtlpIncidentReady(emittedProto, jsonPreview, rootCause) }
                            }
                        }
                    }
                }
                delay(1000L)
            }
        }
    }

    private fun applyPreemptiveAbrPolicy(
        abrRisk5s: Float,
        anomalyScore: Float,
        memAvailMb: Int,
        bufferDurationMs: Int
    ) {
        val now = SystemClock.elapsedRealtime()
        val unclampCooldownDone = (activeFaultMask != 0) || (now - lastAbrUnclampMs >= 6_000L)
        if (abrRisk5s >= 0.75f && activeAbrCapKbps == null && unclampCooldownDone) {
            lastAbrClampMs = now
            val capKbps = PREEMPTIVE_BITRATE_CAP_BPS / 1000
            activeAbrCapKbps = capKbps
            trackSelector.parameters = trackSelector.buildUponParameters()
                .setMaxVideoBitrate(PREEMPTIVE_BITRATE_CAP_BPS)
                .build()
            Log.i(TAG, "PREEMPTIVE ABR TRIGGERED: risk=${"%.2f".format(abrRisk5s)}, clamping maxVideoBitrate=${capKbps}kbps while buffer=${bufferDurationMs}ms")
            listeners.forEach { l ->
                runCatching { l.onPreemptiveAbrChanged(isClamped = true, maxBitrateKbps = capKbps, bufferDurationMs = bufferDurationMs) }
            }
        } else if (abrRisk5s < 0.35f && anomalyScore < 0.35f && activeFaultMask == 0) {
            // Restore full 50s LoadControl buffer horizon once DRAM pressure clears
            if (loadControl?.isMemorySheddingActive == true && memAvailMb >= 340 && (now - lastMemoryShedMs >= 6000L)) {
                loadControl.setMemoryShedding(false)
                memoryAbrCapActive = false
                Log.i(TAG, "DRAM PRESSURE RECOVERED: restored UrjaLoadControl 50s forward buffer ceiling")
            }
            if (activeAbrCapKbps != null && !memoryAbrCapActive &&
                bufferDurationMs >= 4000 && (now - lastAbrClampMs >= 5000L)
            ) {
                activeAbrCapKbps = null
                lastAbrUnclampMs = now
                trackSelector.parameters = trackSelector.buildUponParameters()
                    .setMaxVideoBitrate(Int.MAX_VALUE)
                    .build()
                Log.i(TAG, "PREEMPTIVE ABR RECOVERED: restored unrestricted TrackSelectionParameters")
                listeners.forEach { l ->
                    runCatching { l.onPreemptiveAbrChanged(isClamped = false, maxBitrateKbps = null, bufferDurationMs = bufferDurationMs) }
                }
            }
        }
    }

    /**
     * Real physical DRAM reclamation before Android's `lmkd` kills the foreground TV app:
     * 1. Switches [UrjaLoadControl] from `50s` (`~40-60 MB`) to `10s` (`~4-8 MB`) max forward buffer.
     * 2. Steps down `DefaultTrackSelector` bitrate (`950 kbps`) so unplayed high-bitrate future HD
     *    segments are spliced out and [UrjaLoadControl.trimAllocator] frees their `64 KB` pages.
     * 3. Dispatches `ComponentCallbacks2.onTrimMemory(TRIM_MEMORY_RUNNING_CRITICAL)` to flush
     *    registered Glide / Coil / Compose in-memory bitmap pools, measuring actual PSS delta via `Debug.getPss()`.
     */
    private fun triggerPreemptiveDramSelfHealing(bufferDurationMs: Int) {
        selfHealCount++
        lastMemoryShedMs = SystemClock.elapsedRealtime()
        val pssBeforeKb = runCatching { Debug.getPss() }.getOrDefault(0L)
        val allocBeforeBytes = loadControl?.allocatedBufferBytes() ?: 0

        if (activeAbrCapKbps == null) {
            val capKbps = PREEMPTIVE_BITRATE_CAP_BPS / 1000
            activeAbrCapKbps = capKbps
            memoryAbrCapActive = true
            lastAbrClampMs = lastMemoryShedMs
            trackSelector.parameters = trackSelector.buildUponParameters()
                .setMaxVideoBitrate(PREEMPTIVE_BITRATE_CAP_BPS)
                .build()
            listeners.forEach { l ->
                runCatching { l.onPreemptiveAbrChanged(isClamped = true, maxBitrateKbps = capKbps, bufferDurationMs = bufferDurationMs) }
            }
        }

        val immediateTrimBytes = loadControl?.setMemoryShedding(true) ?: 0
        runCatching {
            if (appContext is ComponentCallbacks2) {
                appContext.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
            }
        }

        // Notify host app listeners first so app-owned memory pools (e.g. poster caches) release immediately
        listeners.forEach { l ->
            runCatching { l.onSelfHealingTriggered(SelfHealAction.EXOPLAYER_DRAM_BUFFER_SHED_BEFORE_LMKD, selfHealCount) }
            runCatching { l.onSelfHealingTriggered(SelfHealAction.MEMORY_CACHE_TRIM_BEFORE_LMKD, selfHealCount) }
        }

        Runtime.getRuntime().gc()
        val postTrimBytes = loadControl?.trimAllocator() ?: 0
        val allocAfterBytes = loadControl?.allocatedBufferBytes() ?: 0
        val pssAfterKb = runCatching { Debug.getPss() }.getOrDefault(pssBeforeKb)

        val allocatorFreedMb = ((allocBeforeBytes - allocAfterBytes).coerceAtLeast(immediateTrimBytes + postTrimBytes)) / (1024f * 1024f)
        val pssFreedMb = ((pssBeforeKb - pssAfterKb).coerceAtLeast(0L)) / 1024f
        val measuredReclaimedMb = maxOf(allocatorFreedMb, pssFreedMb)
        if (measuredReclaimedMb > 0f) {
            totalReclaimedDramMb += measuredReclaimedMb
        }

        Log.i(
            TAG,
            "PREEMPTIVE DRAM SELF-HEAL #$selfHealCount: LoadControl 50s->10s, allocatorFreed=${"%.2f".format(allocatorFreedMb)}MB, pssDelta=${"%.2f".format(pssFreedMb)}MB"
        )
    }

    fun setFaultSimulationMask(mask: Int) {
        activeFaultMask = mask
        if (mask == 0) cumulativeDroppedFrames = 0
        if (usingVendorHal) {
            UrjaNativeBridge.nativeVendorHalSetFaultMask(mask)
        } else {
            runCatching { daemonProxy?.setFaultMask(mask) }
        }
    }

    /**
     * Optional OTA weight hot-swap: loads a 236-byte QAT-quantized `UW01` INT8 model binary
     * produced by `ml-training/train_quantize_qoe_mlp.py` without requiring an APK update.
     */
    fun loadCustomModelWeights(weightsBlob: ByteArray): Boolean {
        return UrjaNativeBridge.nativeLoadCustomWeights(weightsBlob)
    }

    private fun unmapRing() {
        if (ringHandle != 0L) {
            UrjaNativeBridge.nativeUnmapRing(ringHandle)
            ringHandle = 0L
        }
        runCatching { ringPfd?.close() }
        ringPfd = null
    }

    fun release() {
        listeners.clear()
        pollJob?.cancel()
        scope.cancel()
        exoPlayer.removeAnalyticsListener(analyticsListener)
        if (!usingVendorHal) {
            runCatching { appContext.unbindService(connection) }
        }
        unmapRing()
    }
}
