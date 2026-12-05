package com.urjalabs.tv.edgeai

enum class RootCause(val code: Int, val label: String, val remediationHint: String) {
    NOMINAL(0, "NOMINAL", "Stream and device health nominal (90%+ routine logs suppressed)"),
    HOME_WIFI_INTERFERENCE(1, "HOME_WIFI_INTERFERENCE", "High router RTT + weak RSSI — switch STB to 5 GHz Wi-Fi or move router closer"),
    HDMI_HDCP_HANDSHAKE_FAULT(2, "HDMI_HDCP_HANDSHAKE_FAULT", "HDCP 2.2 link dropped — re-seat HDMI cable or bypass uncertified splitter"),
    SOC_THERMAL_THROTTLE(3, "SOC_THERMAL_THROTTLE", "SoC thermal throttling detected — improve STB cabinet airflow"),
    MEMORY_LEAK_PRESSURE(4, "MEMORY_LEAK_PRESSURE", "Sustained PSS upward slope — preemptive cache self-healing triggered before lmkd"),
    CDN_OR_DRM_DEGRADATION(5, "CDN_OR_DRM_DEGRADATION", "Home Wi-Fi healthy, WAN CDN TTFB elevated — clamping ABR rung preemptively");

    companion object {
        fun fromCode(code: Int): RootCause = entries.firstOrNull { it.code == code } ?: NOMINAL
    }
}

enum class SiliconTier(val badge: String) {
    TIER1_CPU_NEON_INT8("Tier 1 · ARM/x86 SIMD INT8 (<15 MB RAM, 1 Thread)"),
    TIER2_GPU_NPU_DELEGATE("Tier 2 · Hardware NPU/GPU Delegate Capable")
}

enum class SelfHealAction {
    MEMORY_CACHE_TRIM_BEFORE_LMKD,
    EXOPLAYER_STREAM_AUTO_RECONNECT
}

/**
 * Event-driven callback listener for OTT / Android TV applications integrating [UrjaTvEdgeAi].
 * All methods are invoked on the Android Main Thread and provide default no-op implementations
 * so callers only need to override the callbacks relevant to their app or analytics backend.
 */
interface UrjaQoEListener {
    /**
     * Fired when `anomalyScore >= 0.75` or `abrStallRisk5s >= 0.75` (debounced; silent during healthy playback).
     */
    fun onAnomalyDetected(
        rootCause: RootCause,
        anomalyScore: Float,
        abrStallRisk5s: Float,
        snapshot: UrjaTelemetrySnapshot
    ) {}

    /**
     * Fired when Preemptive ABR clamps [maxBitrateKbps] 4–5s ahead of an impending stall (`isClamped = true`),
     * and again when unrestricted HD bitrate is restored (`isClamped = false`, `maxBitrateKbps = null`).
     */
    fun onPreemptiveAbrChanged(
        isClamped: Boolean,
        maxBitrateKbps: Int?,
        bufferDurationMs: Int
    ) {}

    /**
     * Fired whenever the SDK executes autonomous self-healing (memory cache trim before `lmkd` or stream reconnect).
     */
    fun onSelfHealingTriggered(
        action: SelfHealAction,
        totalHealCount: Int
    ) {}

    /**
     * Fired when a compact OpenTelemetry Metrics binary `Protobuf` incident (`~353 bytes`) and its
     * companion JSON diagnostic summary are persisted and ready to upload to an OTLP / analytics endpoint.
     */
    fun onOtlpIncidentReady(
        otlpProtobuf: ByteArray,
        diagnosticJson: String,
        rootCause: RootCause
    ) {}
}

data class UrjaTelemetrySnapshot(
    val seqNumber: Long = 0L,
    val monotonicTimeMs: Long = 0L,
    val daemonPid: Int = 0,
    val clientUiPid: Int = 0,
    val foregroundPid: Int = 0,
    val memAvailableMb: Int = 0,
    val memTotalMb: Int = 0,
    val appPssMb: Int = 0,
    val pssSlopeMbPerMin: Float = 0f,
    val cpuUsagePct: Float = 0f,
    val socTempCelsius: Float = 0f,
    val thermalStatusName: String = "NONE",
    val wifiRssiDbm: Int = -52,
    val gatewayRttMs: Int = 6,
    val cdnTtfbMs: Int = 38,
    val bufferDurationMs: Int = 0,
    val droppedVideoFrames: Int = 0,
    val hdcpStatusLabel: String = "HDCP-2.2",
    val videoDecoderName: String = "Hardware Codec2",
    val currentVideoBitrateKbps: Int = 0,
    val abrCapBitrateKbps: Int? = null,
    val anomalyScore: Float = 0f,
    val abrStallRisk5s: Float = 0f,
    val rootCause: RootCause = RootCause.NOMINAL,
    val inferenceLatencyUs: Int = 0,
    val suppressedHeartbeats: Int = 0,
    val sqliteIncidentCount: Int = 0,
    val lastProtobufBytes: Int = 0,
    val selfHealActionsCount: Int = 0,
    val lastLmkdExitDetected: Boolean = false,
    val siliconTier: SiliconTier = SiliconTier.TIER1_CPU_NEON_INT8,
    val isOemVendorHalActive: Boolean = false,
    val activeFaultMask: Int = 0,
    val lastOtlpJsonPreview: String = "{}"
)
