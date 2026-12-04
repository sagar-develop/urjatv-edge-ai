#include "urjatv/UrjaCoreEngine.h"

#include <cstdio>
#include <cstring>

namespace urjatv {

namespace {
// Minimal zero-dependency Protobuf wire-format primitives (OpenTelemetry OTLP Metrics v1 compatible)
inline void writeVarint(std::vector<uint8_t>& buf, uint64_t val) {
    while (val >= 0x80) {
        buf.push_back(static_cast<uint8_t>((val & 0x7F) | 0x80));
        val >>= 7;
    }
    buf.push_back(static_cast<uint8_t>(val));
}

inline void writeTag(std::vector<uint8_t>& buf, uint32_t fieldNum, uint8_t wireType) {
    writeVarint(buf, (static_cast<uint64_t>(fieldNum) << 3) | wireType);
}

inline void writeFixed64(std::vector<uint8_t>& buf, uint64_t val) {
    for (int i = 0; i < 8; ++i) {
        buf.push_back(static_cast<uint8_t>((val >> (i * 8)) & 0xFF));
    }
}

inline void writeDoubleField(std::vector<uint8_t>& buf, uint32_t fieldNum, double d) {
    writeTag(buf, fieldNum, 1); // wireType 1 = 64-bit
    uint64_t bits = 0;
    std::memcpy(&bits, &d, sizeof(double));
    writeFixed64(buf, bits);
}

inline void writeStringField(std::vector<uint8_t>& buf, uint32_t fieldNum, const std::string& s) {
    writeTag(buf, fieldNum, 2); // wireType 2 = length-delimited
    writeVarint(buf, s.size());
    buf.insert(buf.end(), s.begin(), s.end());
}

inline void writeBytesField(std::vector<uint8_t>& buf, uint32_t fieldNum, const std::vector<uint8_t>& sub) {
    writeTag(buf, fieldNum, 2);
    writeVarint(buf, sub.size());
    buf.insert(buf.end(), sub.begin(), sub.end());
}

std::vector<uint8_t> buildGaugeMetric(const std::string& name, uint64_t timeNano, double value) {
    // NumberDataPoint: field 3 = time_unix_nano (fixed64), field 4 = as_double (double)
    std::vector<uint8_t> dp;
    writeTag(dp, 3, 1);
    writeFixed64(dp, timeNano);
    writeDoubleField(dp, 4, value);

    // Gauge: field 1 = repeated NumberDataPoint
    std::vector<uint8_t> gauge;
    writeBytesField(gauge, 1, dp);

    // Metric: field 1 = name, field 5 = gauge
    std::vector<uint8_t> metric;
    writeStringField(metric, 1, name);
    writeBytesField(metric, 5, gauge);
    return metric;
}
} // namespace

std::vector<uint8_t> OtlpWireEncoder::encodeMetricsProtobuf(const std::string& deviceId, const TelemetrySample& s) {
    const uint64_t timeNano = static_cast<uint64_t>(s.monotonicTimeMs) * 1000000ULL;

    // ScopeMetrics: field 2 = repeated Metric
    std::vector<uint8_t> scopeMetrics;
    writeBytesField(scopeMetrics, 2, buildGaugeMetric("system.memory.available_mb", timeNano, s.memAvailableMb));
    writeBytesField(scopeMetrics, 2, buildGaugeMetric("process.memory.pss_mb", timeNano, s.appPssMb));
    writeBytesField(scopeMetrics, 2, buildGaugeMetric("hw.soc.temperature_celsius", timeNano, s.socTempCelsius));
    writeBytesField(scopeMetrics, 2, buildGaugeMetric("urjatv.ai.anomaly_score", timeNano, s.anomalyScore));
    writeBytesField(scopeMetrics, 2, buildGaugeMetric("urjatv.qoe.abr_stall_risk_5s", timeNano, s.abrStallRisk5s));
    writeBytesField(scopeMetrics, 2, buildGaugeMetric("urjatv.diagnostics.root_cause", timeNano, s.rootCauseCode));

    // Resource attribute: service.instance.id = deviceId
    std::vector<uint8_t> anyVal;
    writeStringField(anyVal, 1, deviceId);
    std::vector<uint8_t> kv;
    writeStringField(kv, 1, "service.instance.id");
    writeBytesField(kv, 2, anyVal);
    std::vector<uint8_t> resource;
    writeBytesField(resource, 1, kv);

    // ResourceMetrics: field 1 = resource, field 2 = repeated ScopeMetrics
    std::vector<uint8_t> resourceMetrics;
    writeBytesField(resourceMetrics, 1, resource);
    writeBytesField(resourceMetrics, 2, scopeMetrics);

    // ExportMetricsServiceRequest: field 1 = repeated ResourceMetrics
    std::vector<uint8_t> request;
    writeBytesField(request, 1, resourceMetrics);
    return request;
}

std::string OtlpWireEncoder::encodeDiagnosticJson(const std::string& deviceId, const TelemetrySample& s) {
    char buf[1024];
    std::snprintf(
        buf, sizeof(buf),
        "{\"resource\":{\"device.id\":\"%s\",\"collector.pid\":%d,\"fg.pid\":%d},"
        "\"metrics\":{\"mem_avail_mb\":%d,\"pss_mb\":%d,\"pss_slope_mb_min\":%.2f,"
        "\"cpu_pct\":%.1f,\"soc_temp_c\":%.1f,\"wifi_rssi_dbm\":%d,\"cdn_ttfb_ms\":%d,"
        "\"buffer_ms\":%d,\"dropped_frames\":%d,\"hdcp_level\":%d},"
        "\"edge_ai\":{\"anomaly_score\":%.3f,\"abr_risk_5s\":%.3f,\"root_cause\":%d,"
        "\"inference_us\":%d,\"suppressed_heartbeats\":%d}}",
        deviceId.c_str(), s.collectorPid, s.foregroundPid,
        s.memAvailableMb, s.appPssMb, s.pssSlopeMbPerMin,
        s.cpuUsagePct, s.socTempCelsius, s.wifiRssiDbm, s.cdnTtfbMs,
        s.bufferDurationMs, s.droppedVideoFrames, s.hdcpConnectedLevel,
        s.anomalyScore, s.abrStallRisk5s, s.rootCauseCode,
        s.inferenceLatencyUs, s.suppressedCount);
    return std::string(buf);
}

} // namespace urjatv
