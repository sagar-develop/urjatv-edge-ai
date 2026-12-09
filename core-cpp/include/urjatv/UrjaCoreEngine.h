#pragma once
#include "urjatv/TelemetryTypes.h"
#include <cstdint>
#include <vector>
#include <string>

namespace urjatv {

class LinuxKernelSampler {
public:
    LinuxKernelSampler();

    // Samples /proc/meminfo, /proc/pressure/memory (PSI), /proc/stat, /proc/<pid>/smaps_rollup,
    // /sys/class/thermal, and /dev/kmsg
    void sampleKernelMetrics(TelemetrySample& out);

private:
    uint64_t prevTotalTicks_ = 0;
    uint64_t prevIdleTicks_ = 0;
    int32_t cachedDmesgHdcpErrors_ = 0;

    void readMemInfo(int32_t& memAvailMb, int32_t& memTotalMb);
    float readMemoryPsiSomeAvg10();
    float readCpuUsagePct();
    int32_t readProcessPssMb(int32_t targetPid);
    int32_t detectForegroundPid();
    float readSocThermalCelsius();
    int32_t scanDmesgHdcpErrors();
};

class Int8TinyMlScorer {
public:
    Int8TinyMlScorer();

    // Computes temporal derivatives (OLS PSS slope, buffer drain velocity, TTFB surge, decaying frame-drop rate)
    // and executes the QAT-trained INT8 symmetric quantized ARM NEON MLP on every tick (zero post-hoc score overrides).
    void evaluate(TelemetrySample& sample, int32_t faultMask = 0);

    // Hot-swaps 236-byte OTA INT8 weight payload ("UW01" magic + W1/B1/W2/B2) at runtime without APK update
    bool loadWeightsBlob(const uint8_t* data, size_t len);

    // Resets temporal state (used by deterministic A/B trace replay & unit tests)
    void resetTemporalState();

private:
    alignas(16) int8_t w1_[16][8]{};
    int32_t b1_[16]{};
    alignas(16) int8_t w2_[2][16]{};
    int32_t b2_[2]{};

    float pssHistoryMb_[30]{};
    uint32_t historyCount_ = 0;
    uint32_t historyHead_ = 0;
    int32_t lastForegroundPid_ = 0;
    int32_t suppressedCount_ = 0;
    float simulatedLeakOffsetMb_ = 0.0f;

    // Temporal derivative state across 1-Hz ticks
    bool hasPrevTick_ = false;
    int32_t prevBufferMs_ = 12000;
    float ttfbEwmaMs_ = 65.0f;
    int32_t prevCumulativeDrops_ = 0;
    float dropRateWindow_ = 0.0f;

    float computePssSlopeMbPerMin(float latestPssMb);
    static float sigmoid(float x);
};

class OtlpWireEncoder {
public:
    // Encodes a TelemetrySample into RFC-compliant binary Protobuf OTLP ExportMetricsServiceRequest bytes
    static std::vector<uint8_t> encodeMetricsProtobuf(const std::string& deviceId, const TelemetrySample& s);

    // Formats human-readable OpenTelemetry JSON for local dumpsys / debug view
    static std::string encodeDiagnosticJson(const std::string& deviceId, const TelemetrySample& s);
};

} // namespace urjatv
