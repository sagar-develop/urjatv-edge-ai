#pragma once
#include "urjatv/TelemetryTypes.h"
#include <cstdint>
#include <vector>
#include <string>

namespace urjatv {

class LinuxKernelSampler {
public:
    LinuxKernelSampler();

    // Samples /proc/meminfo, /proc/stat, /proc/<pid>/smaps_rollup, /sys/class/thermal, and /dev/kmsg
    void sampleKernelMetrics(TelemetrySample& out);

private:
    uint64_t prevTotalTicks_ = 0;
    uint64_t prevIdleTicks_ = 0;
    int32_t cachedDmesgHdcpErrors_ = 0;

    void readMemInfo(int32_t& memAvailMb, int32_t& memTotalMb);
    float readCpuUsagePct();
    int32_t readProcessPssMb(int32_t targetPid);
    int32_t detectForegroundPid();
    float readSocThermalCelsius();
    int32_t scanDmesgHdcpErrors();
};

class Int8TinyMlScorer {
public:
    Int8TinyMlScorer();

    // Stage 1 deadband check + Stage 2 QAT-trained INT8 symmetric quantized MLP inference
    void evaluate(TelemetrySample& sample, int32_t faultMask);

    // Hot-swaps 236-byte OTA INT8 weight payload ("UW01" magic + W1/B1/W2/B2) at runtime without APK update
    bool loadWeightsBlob(const uint8_t* data, size_t len);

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
