#pragma once
#include <cstdint>

namespace urjatv {

enum class RootCauseCode : int32_t {
    NOMINAL = 0,
    HOME_WIFI_INTERFERENCE = 1,
    HDMI_HDCP_HANDSHAKE_FAULT = 2,
    SOC_THERMAL_THROTTLE = 3,
    MEMORY_LEAK_PRESSURE = 4,
    CDN_OR_DRM_DEGRADATION = 5
};

enum class SiliconTier : int32_t {
    TIER1_CPU_NEON_INT8 = 1,
    TIER2_GPU_NPU_DELEGATE = 2
};

#pragma pack(push, 1)
struct TelemetrySample {
    int64_t monotonicTimeMs;
    int32_t collectorPid;
    int32_t foregroundPid;
    int32_t memAvailableMb;
    int32_t memTotalMb;
    int32_t appPssMb;
    float   pssSlopeMbPerMin;
    float   memoryPsiAvg10;      // Linux /proc/pressure/memory "some avg10" stall %
    float   cpuUsagePct;
    float   socTempCelsius;
    int32_t thermalStatus;       // PowerManager.THERMAL_STATUS_* (0..6)
    int32_t wifiRssiDbm;
    int32_t gatewayRttMs;
    int32_t cdnTtfbMs;
    int32_t bufferDurationMs;
    int32_t droppedVideoFrames;
    int32_t hdcpConnectedLevel;  // MediaDrm.HDCP_*
    int32_t dmesgHdcpErrors;
    float   anomalyScore;        // [0.0f .. 1.0f] pure QAT INT8 neural output
    float   abrStallRisk5s;      // [0.0f .. 1.0f] pure QAT INT8 neural output
    int32_t rootCauseCode;       // RootCauseCode
    int32_t inferenceLatencyUs;  // Microseconds
    int32_t suppressedCount;     // Cumulative suppressed nominal heartbeats
};
#pragma pack(pop)

static_assert(sizeof(TelemetrySample) == 96, "TelemetrySample binary layout must stay 96 bytes (8-byte aligned) across C++ and JNI");

} // namespace urjatv
