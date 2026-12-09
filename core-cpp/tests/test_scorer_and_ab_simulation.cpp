#include "urjatv/UrjaCoreEngine.h"
#include "urjatv/SharedRingBuffer.h"

#include <cassert>
#include <cmath>
#include <cstdio>
#include <fstream>
#include <random>
#include <vector>

using namespace urjatv;

namespace {

TelemetrySample makeBaseNominal(int64_t tMs) {
    TelemetrySample s{};
    s.monotonicTimeMs = tMs;
    s.collectorPid = 1001;
    s.foregroundPid = 2042;
    s.memAvailableMb = 640;
    s.memTotalMb = 1906;
    s.appPssMb = 145;
    s.memoryPsiAvg10 = 0.12f;
    s.cpuUsagePct = 32.0f;
    s.socTempCelsius = 48.5f;
    s.thermalStatus = 0;
    s.wifiRssiDbm = -49;
    s.gatewayRttMs = 9;
    s.cdnTtfbMs = 46;
    s.bufferDurationMs = 18000;
    s.droppedVideoFrames = 0;
    s.hdcpConnectedLevel = 6;
    s.dmesgHdcpErrors = 0;
    return s;
}

} // namespace

int main() {
    std::setvbuf(stdout, nullptr, _IONBF, 0);
    std::printf("=== UrjaTV-EdgeAI v0.2.0 Native C++17 Verification & Closed-Loop A/B Suite ===\n");

    Int8TinyMlScorer scorer;

    // 1. Nominal live neural evaluation (zero Stage-1 hardcoded constants!)
    {
        TelemetrySample s = makeBaseNominal(1000);
        scorer.evaluate(s, 0);
        std::printf("[TEST 1] Nominal live NEON output: anomaly=%.4f stallRisk=%.4f cause=%d latency=%dus\n",
                    s.anomalyScore, s.abrStallRisk5s, s.rootCauseCode, s.inferenceLatencyUs);
        assert(s.anomalyScore < 0.05f);
        assert(s.abrStallRisk5s < 0.05f);
        assert(s.rootCauseCode == static_cast<int32_t>(RootCauseCode::NOMINAL));
    }

    // 2. Hard-Negative Post-Seek Low Buffer Refill (buffer=3.6s -> 4.8s refilling, fast TTFB=48ms)
    {
        scorer.resetTemporalState();
        TelemetrySample s1 = makeBaseNominal(2000);
        s1.bufferDurationMs = 3600;
        scorer.evaluate(s1, 0);

        TelemetrySample s2 = makeBaseNominal(3000);
        s2.bufferDurationMs = 4800; // Refilling (+1.2s/sec), NOT draining!
        s2.cdnTtfbMs = 48;
        scorer.evaluate(s2, 0);
        std::printf("[TEST 2] Post-seek low buffer refill (3.6s->4.8s, TTFB=48ms): anomaly=%.4f stallRisk=%.4f\n",
                    s2.anomalyScore, s2.abrStallRisk5s);
        assert(s2.abrStallRisk5s < 0.15f && "Post-seek refilling buffer MUST NOT trigger false ABR clamp!");
    }

    // 3. Non-Linear Separation: HDMI/HDCP Fault -> Head 0 ONLY (must NOT clamp network ABR!)
    {
        scorer.resetTemporalState();
        TelemetrySample s = makeBaseNominal(4000);
        s.hdcpConnectedLevel = 1;
        s.dmesgHdcpErrors = 2;
        s.cpuUsagePct = 24.0f;
        s.droppedVideoFrames = 0;
        scorer.evaluate(s, 0);
        std::printf("[TEST 3] HDMI/HDCP Sink Fault (faultMask=0): anomaly=%.4f stallRisk=%.4f cause=%d\n",
                    s.anomalyScore, s.abrStallRisk5s, s.rootCauseCode);
        assert(s.anomalyScore >= 0.85f);
        assert(s.abrStallRisk5s < 0.12f && "HDCP fault MUST NOT cross-bleed into Head 1 ABR stall risk!");
        assert(s.rootCauseCode == static_cast<int32_t>(RootCauseCode::HDMI_HDCP_HANDSHAKE_FAULT));
    }

    // 4. Non-Linear Conjunction + Frame-Drop Decay: Thermal 83.5C + Codec2 Drops -> BOTH Heads, then recovers!
    {
        scorer.resetTemporalState();
        TelemetrySample s0 = makeBaseNominal(5000);
        scorer.evaluate(s0, 0);

        TelemetrySample sHot = makeBaseNominal(6000);
        sHot.socTempCelsius = 83.5f;
        sHot.thermalStatus = 4;
        sHot.cpuUsagePct = 84.0f;
        sHot.droppedVideoFrames = 12; // +12 new frame drops in 1s!
        scorer.evaluate(sHot, 0);
        std::printf("[TEST 4a] SoC Thermal 83.5C + 12 drops/s (faultMask=0): anomaly=%.4f stallRisk=%.4f cause=%d\n",
                    sHot.anomalyScore, sHot.abrStallRisk5s, sHot.rootCauseCode);
        assert(sHot.anomalyScore >= 0.85f);
        assert(sHot.abrStallRisk5s >= 0.85f && "Thermal decode overload MUST fire Head 1 to step down decode load!");
        assert(sHot.rootCauseCode == static_cast<int32_t>(RootCauseCode::SOC_THERMAL_THROTTLE));

        // Now keep cumulative droppedVideoFrames=25 (e.g. 2 hours into movie, 0 NEW drops/sec) & cool down:
        TelemetrySample sCool = makeBaseNominal(7000);
        sCool.droppedVideoFrames = 25;
        scorer.evaluate(sCool, 0);
        for (int t = 0; t < 12; ++t) {
            sCool.monotonicTimeMs += 1000;
            sCool.droppedVideoFrames = 25; // Cumulative counter stays at 25, delta = 0!
            scorer.evaluate(sCool, 0);
        }
        std::printf("[TEST 4b] Cumulative drops=25 with 0 new drops after 12s: anomaly=%.4f stallRisk=%.4f\n",
                    sCool.anomalyScore, sCool.abrStallRisk5s);
        assert(sCool.anomalyScore < 0.05f && sCool.abrStallRisk5s < 0.05f &&
               "Cumulative lifetime dropped frames MUST decay cleanly when no new frames drop!");
    }

    // 5. 236-Byte UW01 OTA Weight Binary Hot-Swap Verification
    {
        std::ifstream f("ml-training/artifacts/urjatv_qoe_int8_v2.bin", std::ios::binary);
        assert(f.good() && "Expected urjatv_qoe_int8_v2.bin artifact");
        std::vector<uint8_t> blob((std::istreambuf_iterator<char>(f)), std::istreambuf_iterator<char>());
        assert(blob.size() == 236);
        assert(scorer.loadWeightsBlob(blob.data(), blob.size()));
        uint8_t bad[10] = {0};
        assert(!scorer.loadWeightsBlob(bad, sizeof(bad)));
        std::printf("[TEST 5] 236-byte UW01 OTA weight hot-swap verified.\n");
    }

    // 6. Closed-Loop A/B Benchmark: 100 Living-Room Wi-Fi Fade Sessions (Reactive ABR vs UrjaTV v0.2.0, faultMask=0)
    int baselineStallSessions = 0, urjaStallSessions = 0;
    double baselineTotalStallSec = 0.0, urjaTotalStallSec = 0.0;
    std::mt19937 rng(20261209);

    for (int ep = 0; ep < 100; ++ep) {
        std::uniform_real_distribution<float> fadeBwDist(550.0f, 1180.0f);   // Fade throughput kbps (below 4800 kbps 1080p, supports 950 kbps!)
        std::uniform_real_distribution<float> initBufDist(7200.0f, 11500.0f); // Realistic live/VOD steady buffer before fade
        float fadeBwKbps = fadeBwDist(rng);
        float initBufMs = initBufDist(rng);

        for (int mode = 0; mode < 2; ++mode) { // 0 = Stock Reactive Throughput ABR, 1 = UrjaTV-EdgeAI v0.2.0
            Int8TinyMlScorer epScorer;
            float bufMs = initBufMs;
            float bitrateKbps = 4800.0f; // 1080p HD rung
            float trailingBwEstKbps = 6200.0f;
            int ticksSinceChunkStart = 0;
            bool stalledThisEp = false;
            double stallSec = 0.0;

            for (int t = 0; t < 35; ++t) {
                bool inWifiFade = (t >= 6 && t <= 24);
                float trueLinkBwKbps = inWifiFade ? fadeBwKbps : 8500.0f;
                int rssi = inWifiFade ? -81 : -48;
                int gwRtt = inWifiFade ? 145 : 9;
                int httpTtfb = inWifiFade ? 640 : 44;

                // Reactive BandwidthMeter only updates estimate once a 4s segment completes (or times out after 5s)!
                ++ticksSinceChunkStart;
                int chunkWaitTicks = inWifiFade ? 5 : 2;
                if (ticksSinceChunkStart >= chunkWaitTicks) {
                    ticksSinceChunkStart = 0;
                    trailingBwEstKbps = 0.55f * trailingBwEstKbps + 0.45f * trueLinkBwKbps;
                    if (mode == 0) {
                        bitrateKbps = (trailingBwEstKbps * 0.80f < 1800.0f) ? 950.0f : 4800.0f;
                    }
                }

                if (mode == 1) {
                    TelemetrySample s = makeBaseNominal(t * 1000);
                    s.wifiRssiDbm = rssi;
                    s.gatewayRttMs = gwRtt;
                    s.cdnTtfbMs = httpTtfb;
                    s.bufferDurationMs = static_cast<int32_t>(std::max(100.0f, bufMs));
                    epScorer.evaluate(s, 0); // faultMask = 0!
                    if (s.abrStallRisk5s >= 0.75f) {
                        bitrateKbps = 950.0f; // Immediate preemptive TrackSelector clamp!
                    } else if (s.abrStallRisk5s < 0.35f && bufMs > 6000.0f && !inWifiFade) {
                        bitrateKbps = 4800.0f;
                    }
                }

                // Buffer physics over 1 second: fills at (trueLinkBw / bitrate) * 1000 ms, drains 1000 ms of playback
                float downloadedMediaMs = (trueLinkBwKbps / bitrateKbps) * 1000.0f;
                bufMs += downloadedMediaMs - 1000.0f;
                if (bufMs <= 0.0f) {
                    stalledThisEp = true;
                    stallSec += std::min(1.0, static_cast<double>(-bufMs) / 1000.0 + 0.35);
                    bufMs = 1200.0f; // Rebuffer recovery
                }
                bufMs = std::min(bufMs, 50000.0f);
            }

            if (mode == 0) {
                if (stalledThisEp) ++baselineStallSessions;
                baselineTotalStallSec += stallSec;
            } else {
                if (stalledThisEp) ++urjaStallSessions;
                urjaTotalStallSec += stallSec;
            }
        }
    }

    // 7. Closed-Loop A/B Benchmark: 100 2GB STB Poster-Wall Browse + Playback Sessions (lmkd threshold = 135 MB)
    int baselineLmkdKills = 0, urjaLmkdKills = 0;
    for (int ep = 0; ep < 100; ++ep) {
        std::uniform_real_distribution<float> startMemDist(265.0f, 340.0f);
        std::uniform_real_distribution<float> leakRateDist(1.45f, 2.35f); // MB/sec (~87-140 MB/min poster/buffer growth over 90s)
        float initFreeMb = startMemDist(rng);
        float leakMbPerSec = leakRateDist(rng);

        for (int mode = 0; mode < 2; ++mode) { // 0 = Stock Static 50s LoadControl, 1 = UrjaLoadControl DRAM Shed
            Int8TinyMlScorer epScorer;
            float exoBufferRamMb = 42.0f; // 50s of 1080p segments in DefaultAllocator
            float posterCacheMb = 48.0f;
            float leakedMb = 0.0f;
            bool shedTriggered = false;
            bool killedByLmkd = false;

            for (int t = 0; t < 90; ++t) {
                leakedMb += leakMbPerSec;
                // Once shedding trims caches & caps bitrate, background allocation growth also slows cleanly
                if (shedTriggered) {
                    leakedMb -= 0.55f * leakMbPerSec;
                }
                float memAvailMb = initFreeMb - leakedMb + (42.0f - exoBufferRamMb) + (48.0f - posterCacheMb);
                float psiAvg10 = std::max(0.1f, (290.0f - memAvailMb) * 0.09f);

                if (mode == 1 && !shedTriggered) {
                    TelemetrySample s = makeBaseNominal(t * 1000);
                    s.memAvailableMb = static_cast<int32_t>(memAvailMb);
                    s.memoryPsiAvg10 = psiAvg10;
                    s.appPssMb = static_cast<int32_t>(135.0f + leakedMb + exoBufferRamMb + posterCacheMb);
                    epScorer.evaluate(s, 0); // faultMask = 0!
                    if (s.anomalyScore >= 0.75f &&
                        s.rootCauseCode == static_cast<int32_t>(RootCauseCode::MEMORY_LEAK_PRESSURE)) {
                        shedTriggered = true;
                        exoBufferRamMb = 7.5f;  // UrjaLoadControl 50s -> 10s @ 950 kbps + DefaultAllocator.trim()!
                        posterCacheMb = 8.0f;   // ComponentCallbacks2 TRIM_MEMORY_RUNNING_CRITICAL bitmap pool flush!
                        memAvailMb = initFreeMb - leakedMb + (42.0f - exoBufferRamMb) + (48.0f - posterCacheMb);
                    }
                }

                if (memAvailMb <= 135.0f) {
                    killedByLmkd = true;
                    break;
                }
            }
            if (mode == 0 && killedByLmkd) ++baselineLmkdKills;
            if (mode == 1 && killedByLmkd) ++urjaLmkdKills;
        }
    }

    std::printf("\n=== Reproducible Closed-Loop A/B Results (faultMask = 0, Pure 236B INT8 NEON MLP) ===\n");
    std::printf("  [Wi-Fi Fade 100 Sessions] Stock Reactive ABR : %d/100 sessions stalled (%.1fs total rebuffer)\n",
                baselineStallSessions, baselineTotalStallSec);
    std::printf("  [Wi-Fi Fade 100 Sessions] UrjaTV-EdgeAI v0.2 : %d/100 sessions stalled (%.1fs total rebuffer)\n",
                urjaStallSessions, urjaTotalStallSec);
    std::printf("  [2GB DRAM   100 Sessions] Stock 50s Buffer   : %d/100 sessions killed by lmkd (<=135MB)\n",
                baselineLmkdKills);
    std::printf("  [2GB DRAM   100 Sessions] UrjaLoadControl    : %d/100 sessions killed by lmkd (<=135MB)\n",
                urjaLmkdKills);

    assert(urjaStallSessions < baselineStallSessions);
    assert(urjaLmkdKills < baselineLmkdKills);
    std::printf("\nALL C++17 NATIVE & A/B VERIFICATION TESTS PASSED!\n");
    return 0;
}
