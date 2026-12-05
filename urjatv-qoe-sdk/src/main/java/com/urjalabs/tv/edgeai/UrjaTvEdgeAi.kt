package com.urjalabs.tv.edgeai

import android.content.ComponentCallbacks2
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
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
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Public entry point for **UrjaTV-EdgeAI**:
 * 1. Auto-discovers `/vendor/bin/hw/urjatvd` on OEM Android TV firmware, or falls back to `:urjatvd`
 *    on retail TVs, mapping the zero-copy `ashmem` SeqLock ring buffer (`PROT_READ`).
 * 2. Hooks [ExoPlayer] + [DefaultTrackSelector] to predict stalls 4–5 seconds ahead and clamp video ABR.
 * 3. Delivers Main-Thread event callbacks via [UrjaQoEListener] and reactive [telemetryFlow] snapshots.
 */
@OptIn(UnstableApi::class)
class UrjaTvEdgeAi private constructor(
    private val appContext: Context,
    private val exoPlayer: ExoPlayer,
    private val trackSelector: DefaultTrackSelector,
    private val deviceId: String
) {
    companion object {
        private const val TAG = "UrjaTvEdgeAi"
        private const val PREEMPTIVE_BITRATE_CAP_BPS = 950_000 // ~950 Kbps safe 480p/540p rung

        @JvmStatic
        @JvmOverloads
        fun attach(
            context: Context,
            exoPlayer: ExoPlayer,
            trackSelector: DefaultTrackSelector,
            deviceId: String = "STB-${android.os.Build.MODEL.replace(' ', '-')}",
            listener: UrjaQoEListener? = null
        ): UrjaTvEdgeAi {
            return UrjaTvEdgeAi(context.applicationContext, exoPlayer, trackSelector, deviceId).also { engine ->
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
    @Volatile private var latestCdnTtfbMs: Int = 42
    @Volatile private var cumulativeDroppedFrames: Int = 0
    @Volatile private var activeAbrCapKbps: Int? = null
    @Volatile private var activeFaultMask: Int = 0

    private var selfHealCount: Int = 0
    private var lastIncidentPersistMs: Long = 0L
    private var lastAbrClampMs: Long = 0L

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
            val durMs = loadEventInfo.loadDurationMs
            val bytes = loadEventInfo.bytesLoaded
            if (durMs > 0) {
                latestCdnTtfbMs = if (bytes < 65_536L) {
                    durMs.coerceAtMost(2000L).toInt()
                } else {
                    val throughputKbps = (bytes * 8L) / durMs
                    when {
                        throughputKbps >= 4000L -> 42
                        throughputKbps >= 2200L -> 140
                        throughputKbps >= 1200L -> 480
                        else -> 820
                    }
                }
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
            val floats = FloatArray(5)
            val longs = LongArray(15)
            while (isActive) {
                if (exoPlayer.playbackState == Player.STATE_ENDED) {
                    exoPlayer.seekTo(0L)
                    exoPlayer.playWhenReady = true
                }
                val bufMs = exoPlayer.totalBufferedDuration.coerceAtLeast(0L).toInt()
                val (hdcpPair, thermPair, rssi) = withContext(Dispatchers.IO) {
                    val h = TvHardwareDiagnostics.queryHdcpLevel()
                    val t = TvHardwareDiagnostics.queryThermalStatus(appContext)
                    val r = TvHardwareDiagnostics.queryWifiRssiDbm(appContext)
                    try {
                        if (usingVendorHal) {
                            UrjaNativeBridge.nativeVendorHalPushMetrics(
                                r, 6, latestCdnTtfbMs, bufMs,
                                cumulativeDroppedFrames, h.first, t.first
                            )
                        } else {
                            daemonProxy?.pushAppContextMetrics(
                                r, 6, latestCdnTtfbMs, bufMs,
                                cumulativeDroppedFrames, h.first, t.first
                            )
                        }
                    } catch (_: Throwable) {}
                    Triple(h, t, r)
                }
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
                    val rootCause = RootCause.fromCode(rootCode)

                    // 1. Preemptive ABR Bitrate Control (4–5s ahead of stall!)
                    applyPreemptiveAbrPolicy(abrRisk, bufMs)

                    // 2. Selective Anomaly Persistence (SQLite + OTLP Protobuf), Self-Healing & Callbacks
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
                            triggerPreemptiveSelfHealing()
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
                    }

                    val effectiveHdcpLabel = if (longs[13].toInt() == 1) "HDCP-None (Link Fault!)" else hdcpLabel
                    val effectiveTherm = if (longs[7].toInt() >= 4) "CRITICAL" else thermName

                    val snapshot = UrjaTelemetrySnapshot(
                        seqNumber = longs[0],
                        monotonicTimeMs = longs[1],
                        daemonPid = longs[2].toInt(),
                        clientUiPid = Process.myPid(),
                        foregroundPid = longs[3].toInt(),
                        memAvailableMb = longs[4].toInt(),
                        memTotalMb = longs[5].toInt(),
                        appPssMb = longs[6].toInt(),
                        pssSlopeMbPerMin = floats[0],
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

    private fun applyPreemptiveAbrPolicy(abrRisk5s: Float, bufferDurationMs: Int) {
        val now = SystemClock.elapsedRealtime()
        if (abrRisk5s >= 0.75f && activeAbrCapKbps == null) {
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
        } else if (abrRisk5s < 0.35f && activeFaultMask == 0 && activeAbrCapKbps != null &&
            bufferDurationMs >= 4000 && (now - lastAbrClampMs >= 5000L)
        ) {
            activeAbrCapKbps = null
            trackSelector.parameters = trackSelector.buildUponParameters()
                .setMaxVideoBitrate(Int.MAX_VALUE)
                .build()
            Log.i(TAG, "PREEMPTIVE ABR RECOVERED: restored unrestricted TrackSelectionParameters")
            listeners.forEach { l ->
                runCatching { l.onPreemptiveAbrChanged(isClamped = false, maxBitrateKbps = null, bufferDurationMs = bufferDurationMs) }
            }
        }
    }

    private fun triggerPreemptiveSelfHealing() {
        selfHealCount++
        runCatching {
            appContext.cacheDir?.listFiles()?.forEach { f: File ->
                if (f.isFile && f.length() > 65536L) f.delete()
            }
            if (appContext is ComponentCallbacks2) {
                appContext.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
            }
            System.gc()
        }
        Log.i(TAG, "PREEMPTIVE SELF-HEALING EXECUTED (count=$selfHealCount) before lmkd eviction!")
        listeners.forEach { l ->
            runCatching { l.onSelfHealingTriggered(SelfHealAction.MEMORY_CACHE_TRIM_BEFORE_LMKD, selfHealCount) }
        }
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
