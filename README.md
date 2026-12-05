# UrjaTV-EdgeAI

**Modular Android TV / Set-Top Box Platform Telemetry, On-Box Diagnostics & Edge-AI Preemptive Video QoE Suite**

Built and hardware-verified on physical **`1.91 GB` RAM Amlogic S905Y5 (`armeabi-v7a`, Android 14 Google TV OS)** Set-Top Box silicon using a **Dual-Build Architecture** that compiles in **both** full **AOSP Firmware (`Soong` `Android.bp`)** and standard **Android Studio (`Gradle` + NDK `CMakeLists.txt`)**.

---

## Verified Hardware Benchmarks (Amlogic S905Y5 · 2 GB RAM Google TV STB)

* **OEM `/vendor` HAL Daemon (`/vendor/bin/hw/urjatvd`, `oom_score_adj = -1000`):** **`3.6 MB` RSS RAM** (`0.18%` system memory) · **`0.5%` total quad-core CPU** (`2.0%` of 1 core).
* **ARMv7 NEON SIMD `INT8` Neural Inference (`vpaddlq_s16` / `vaddlvq_s16`):** **`5–30 µs`** (`0.005–0.030 ms` per 1-Hz tick, vs. `<2,000 µs` target budget).
* **Google VTS Target Suite (`VtsHalUrjaTvTelemetryTargetTest`):** **`[  PASSED  ] 1 test`** — verifies `ServiceManager` VINTF discovery, `PROT_WRITE` `mmap` rejection (`MAP_FAILED`), `PROT_READ` `SeqLock` integrity, and `<2 ms` inference SLA.
* **Cross-App Live OTT Telemetry:** Tracks active foreground OTT packages (verified live against `com.google.android.youtube.tv` at `131 MB` PSS and `47.3 °C` `soc_thermal`) via O(1) `/dev/cpuset/top-app/cgroup.procs` + `/proc/<pid>/smaps_rollup`.
* **Flash-Safe Circular SQLite (`WAL`) + Binary OTLP `Protobuf`:** **`353`-byte** binary OpenTelemetry `ExportMetricsServiceRequest` payloads persisted into a bounded 500-slot `SQLite WAL` ring (`90%+` routine nominal heartbeats suppressed).
* **On-Box Perfetto Trace:** Archived at `docs/benchmarks/urjatv_qurra_s905y5.perfetto-trace.gz`.

---

## Live 1080p Google TV Hardware Screenshots (`c2.amlogic.avc.decoder`)

### 1. Nominal Baseline (`[OEM /vendor HAL]` Zero-Copy `ashmem` Bound, `5 µs` NEON INT8)
![Nominal OEM HAL Baseline](docs/screenshots/01_nominal_oem_hal.png)

### 2. Preemptive Media3 ABR (`HOME_WIFI_INTERFERENCE` -> Clamped to `950 kbps` 5.2s Ahead of Stall)
![Wi-Fi Jitter Preemptive ABR](docs/screenshots/02_wifi_preemptive_abr.png)

### 3. Memory Leak Trajectory & Preemptive Self-Healing (`MEMORY_LEAK_PRESSURE` Before `lmkd`)
![RAM Leak Preemptive Self-Heal](docs/screenshots/03_ram_leak_self_heal.png)

### 4. HDMI / HDCP Link Drop Detection (`HDMI_HDCP_HANDSHAKE_FAULT`)
![HDMI HDCP Link Fault](docs/screenshots/04_hdmi_hdcp_fault.png)

### 5. Closed-Cabinet SoC Thermal Throttling (`SOC_THERMAL_THROTTLE` at `83.5 °C`)
![SoC Thermal Throttle](docs/screenshots/05_soc_thermal_throttle.png)

---

## Architecture Overview

```text
[ LINUX KERNEL (/proc/meminfo · /dev/cpuset/top-app · /proc/<pid>/smaps_rollup · /sys/class/thermal · /dev/kmsg) ]
         │
         ▼  1 Hz C++17 Collector (core-cpp/)
[ OUT-OF-PROCESS TELEMETRY DAEMON ]
  • AOSP Firmware Mode: /vendor/bin/hw/urjatvd (Treble LL-NDK + init.rc + VINTF + Enforcing SELinux)
  • Standalone SDK Mode: :urjatvd isolated service process (automatic fallback on retail TVs)
  • Zero-Copy IPC: 60-slot /dev/ashmem ring (5,584 B, ASHMEM_SET_PROT_MASK PROT_READ + lock-free SeqLock)
  • INT8 Quantized Scorer: Stage-1 deadband + Stage-2 ARM NEON SIMD INT8 neural scorer (5–30 µs)
         │
         ▼  Binder Stable AIDL (vendor.urjalabs.tv.telemetry.ITvTelemetry/default)
[ URJATV QOE SDK (urjatv-qoe-sdk/) & SYSTEM DIAGNOSTICS AGENT ]
  1. Auto-Discovery: Connects to /vendor/bin/hw/urjatvd via libbinder_ndk when present; falls back to :urjatvd.
  2. Preemptive Media3 / ExoPlayer ABR: Clamps TrackSelectionParameters 4–5s ahead of stall.
  3. Preemptive Self-Healing: Trims caches before Android lmkd evicts foreground playback.
  4. On-Box Root-Cause Classifier: Separates Home Wi-Fi RF vs. HDMI/HDCP link drop vs.
     SoC thermal throttling vs. memory leak slope vs. WAN CDN/DRM degradation.
  5. Flash-Safe Circular SQLite + OTLP Protobuf: 500-slot WAL ring with 353B binary OTLP payloads.
```

---

## Repository Modules

* **`ml-training/`** — Reproducible Python **Quantization-Aware Training (`QAT`)** & Straight-Through Estimator (`STE`) pipeline (`train_quantize_qoe_mlp.py`, `F1 = 0.999`, `FP32` vs. `INT8` MAE = `0.00019`) that generates both baked C++17 `INT8` weights (`GeneratedInt8Weights.h`) and a `236`-byte OTA hot-swappable weight blob (`urjatv_qoe_int8_v1.bin`).
* **`core-cpp/`** — Shared C++17 engine (`SharedRingBuffer.h` lock-free `SeqLock`, `LinuxKernelSampler.cpp`, `Int8TinyMlScorer.cpp` with 64-bit AArch64 & 32-bit ARMv7 NEON intrinsics + runtime OTA weight loader, and zero-dependency `OtlpWireEncoder.cpp`). Ships with **both** `Android.bp` and `CMakeLists.txt`.
* **`aosp-oem/`** — Drop-in AOSP `/vendor` module (`vendor.urjalabs.tv.telemetry` `@VintfStability` structured AIDL, Treble LL-NDK `UrjaTvHalDaemon.cpp`, `urjatvd.rc`, `manifest_urjatv.xml`, `Enforcing` `hal_urjatv_telemetry.te` SELinux policy, and `VtsHalUrjaTvTelemetryTargetTest.cpp` `GTest` suite).
* **`urjatv-qoe-sdk/`** — Embeddable Kotlin + JNI Android library (`.aar`) with `JNI_OnLoad` `RegisterNatives`, `libbinder_ndk` OEM HAL auto-discovery, Amlogic-aware `MediaDrm` HDCP & `PowerManager` thermal diagnostics, `CircularTelemetryStore` (`SQLite WAL`), and `Media3` `ExoPlayer` Preemptive ABR.
* **`app-tv-console/`** — Widescreen 16:9 Jetpack Compose for TV Mission-Control & Multi-Bitrate HLS Player APK with physical Google TV remote D-pad focus rings (`Nominal`, `Wi-Fi Jitter`, `RAM Leak`, `HDMI HDCP`, `Thermal 83C`).

---

## Quick Start

### 1. Android Studio / Retail Android TV or Google TV (30 Seconds)
```kotlin
// Inside any Media3 / ExoPlayer Android TV app:
val monitor = UrjaTvEdgeAi.attach(context, exoPlayer, trackSelector)
```
To launch the interactive 16:9 Mission-Control Demo APK:
```bash
./gradlew :app-tv-console:installDebug
adb shell am start -n com.urjalabs.tv.edgeai.console/.MainActivity
```

### 2. Full AOSP Android TV Firmware Integration
1. Copy `aosp-oem/local_manifests/urjatv.xml` into `<aosp>/.repo/local_manifests/urjatv.xml` (or place this repo at `vendor/urjalabs/tv/edgeai`).
2. Build and verify VINTF + SELinux:
```bash
source build/envsetup.sh
lunch aosp_cf_x86_64_tv-bp2a-userdebug
m urjatvd
```

---

## License
Apache License 2.0 — Copyright (c) 2026 Urja Labs (Sagar Gupta)
