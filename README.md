# UrjaTV-EdgeAI

**Modular Android TV / Set-Top Box Platform Telemetry, On-Box Diagnostics & Edge-AI Preemptive Video QoE Suite**

Built for resource-constrained `1–2 GB` RAM Android TV & Operator-Tier Set-Top Box (STB) hardware (`<15 MB` RSS RAM, `<2%` CPU, `<2 ms` inference) using a **Dual-Build Architecture** that compiles in **both** full **AOSP Firmware (`Soong` `Android.bp`)** and standard **Android Studio (`Gradle` + NDK `CMakeLists.txt`)**.

---

## Architecture Overview

```text
[ LINUX KERNEL (/proc/meminfo · /proc/stat · /proc/<pid>/smaps_rollup · /sys/class/thermal · /dev/kmsg) ]
         │
         ▼  1 Hz C++17 Collector (core-cpp/)
[ OUT-OF-PROCESS TELEMETRY DAEMON ]
  • AOSP Firmware Mode: /vendor/bin/hw/urjatvd (cc_binary + init.rc + VINTF + Enforcing SELinux)
  • Standalone SDK Mode: :urjatvd isolated service process (fallback for stock retail TVs)
  • Zero-Copy IPC: 60-slot ASharedMemory (ashmem mmap, PROT_READ client lock + lock-free SeqLock)
  • INT8 Quantized Scorer: Stage-1 deadband + Stage-2 NEON SIMD INT8 neural scorer (<2 ms)
         │
         ▼  Binder Stable AIDL + 4-byte ParcelFileDescriptor
[ URJATV QOE SDK (urjatv-qoe-sdk/) & SYSTEM DIAGNOSTICS AGENT ]
  1. Preemptive Media3 / ExoPlayer ABR: Clamps TrackSelectionParameters 4–5s ahead of stall
     using buffer slope, CDN TTFB jitter, Wi-Fi RSSI, and Codec2 dropped-frame counters.
  2. Preemptive Self-Healing: Trims non-critical caches before Android lmkd evicts video.
  3. On-Box Root-Cause Classifier: Separates Home Wi-Fi RF vs. HDMI/HDCP link drop vs.
     SoC thermal throttling vs. WAN CDN/DRM degradation.
  4. Flash-Safe Circular SQLite + OTLP Protobuf: 500-slot WAL ring buffer with binary
     OpenTelemetry Metrics Protobuf encoding (suppressing 90%+ routine nominal heartbeats).
```

---

## Repository Modules

* **`core-cpp/`** — Shared C++17 engine (`SharedRingBuffer.h` lock-free `SeqLock`, `LinuxKernelSampler.cpp`, `Int8TinyMlScorer.cpp` with ARM NEON intrinsics, and zero-dependency `OtlpWireEncoder.cpp`). Ships with **both** `Android.bp` and `CMakeLists.txt`.
* **`aosp-oem/`** — Drop-in AOSP `/vendor` module (`vendor.urjalabs.tv.telemetry` `@VintfStability` Stable AIDL, `UrjaTvHalDaemon.cpp`, `urjatvd.rc`, `manifest_urjatv.xml`, `Enforcing` `hal_urjatv_telemetry.te` SELinux policy, and `VtsHalUrjaTvTelemetryTargetTest.cpp` `GTest` suite).
* **`urjatv-qoe-sdk/`** — Embeddable Kotlin + JNI Android library (`.aar`) with `JNI_OnLoad` `RegisterNatives`, `MediaDrm` HDCP & `PowerManager` thermal diagnostics, `CircularTelemetryStore` (`SQLite` `WAL`), and `Media3` `ExoPlayer` Preemptive ABR.
* **`app-tv-console/`** — Jetpack Compose for TV live Mission-Control & Multi-Bitrate HLS Player APK with interactive D-pad / touch fault-injection controls (`Nominal`, `Wi-Fi Jitter`, `RAM Leak`, `HDMI HDCP`, `Thermal 83C`).

---

## Quick Start

### 1. Android Studio / Standalone Emulator or Retail Android TV (30 Seconds)
```kotlin
// Inside any Media3 / ExoPlayer Android TV app:
val monitor = UrjaTvEdgeAi.attach(context, exoPlayer, trackSelector)
```
To launch the interactive Mission-Control Demo APK:
```bash
./gradlew :app-tv-console:installDebug
adb shell am start -n com.urjalabs.tv.edgeai.console/.MainActivity
```

### 2. Full AOSP Android TV Firmware Integration (`aosp_cf_x86_64_tv`)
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
