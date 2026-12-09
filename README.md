# UrjaTV-EdgeAI

**Modular Android TV / Set-Top Box Platform Telemetry, On-Box Diagnostics & Edge-AI Preemptive Video QoE Suite**

Built and hardware-verified on physical **`1.91 GB` RAM Amlogic S905Y5 (`armeabi-v7a`, Android 14 Google TV OS)** Set-Top Box silicon using a **Dual-Build Architecture** that compiles in **both** full **AOSP Firmware (`Soong` `Android.bp`)** and standard **Android Studio (`Gradle` + NDK `CMakeLists.txt`)**.

---

## Verified Hardware Benchmarks (Amlogic S905Y5 · 2 GB RAM Google TV STB)

* **OEM `/vendor` HAL Daemon (`/vendor/bin/hw/urjatvd`, `oom_score_adj = -1000`):** **`3.1 MB` RSS RAM** (`3,144 kB` · `0.16%` system memory) · **`0.5%` total quad-core CPU** (`2.0%` of 1 core).
* **ARMv7 NEON SIMD `INT8` QAT Neural Inference (`vpaddlq_s16` / `vaddlvq_s16`):** **`6–9 µs`** (`0.006–0.009 ms` per 1-Hz tick, vs. `<2,000 µs` target budget; `FP32`-vs-`INT8` MAE = `0.000199`).
* **Google VTS Target Suite (`VtsHalUrjaTvTelemetryTargetTest`):** **`[  PASSED  ] 1 test`** — verifies `ServiceManager` VINTF discovery, `PROT_WRITE` `mmap` rejection (`MAP_FAILED`), `PROT_READ` `SeqLock` integrity, and `<2 ms` inference SLA.
* **Cross-App Live OTT Telemetry:** Tracks active foreground OTT packages (verified live against `com.google.android.youtube.tv` at `131 MB` PSS and `47.3 °C` `soc_thermal`) via O(1) `/dev/cpuset/top-app/cgroup.procs` + `/proc/<pid>/smaps_rollup`.
* **Flash-Safe Circular SQLite (`WAL`) + Binary OTLP `Protobuf`:** **`353`-byte** binary OpenTelemetry `ExportMetricsServiceRequest` payloads persisted into a bounded 500-slot `SQLite WAL` ring (`90%+` routine nominal heartbeats suppressed).
* **On-Box Perfetto Trace:** Archived at `docs/benchmarks/urjatv_qurra_s905y5.perfetto-trace.gz`.

### What's New in `v0.2.0` — Zero Synthetic Shortcuts & Closed-Loop A/B Proof
* **Pure 236-Byte NEON Forward Pass (`0` Post-Hoc `std::max` Overrides):** `Int8TinyMlScorer.cpp` runs the `5–8 µs` ARM NEON `INT8` MLP on every 1-Hz tick with **zero** post-inference `if/else` score clamping. Non-linear hidden units cleanly separate **HDMI/HDCP link faults** (`Head 0 = 0.96, Head 1 = 0.01` — don't clamp ABR!) from **SoC thermal + `Codec2` frame-drop overload** (`Head 0 = 0.99, Head 1 = 0.99` — alert platform *and* step down decode bitrate, fixing a blind spot of `DefaultBandwidthMeter`), while keeping **post-seek fast buffer refills** (`3.8s` refilling buffer, `0` drain, `48 ms` TTFB) completely un-clamped (`Head 1 = 0.005`).
* **Real Physical DRAM Shedding (`UrjaLoadControl`):** Extends Media3 `DefaultLoadControl` + `DefaultAllocator(true, 64 KB)` to drop forward video buffering from `50s` (`~40 MB`) down to `10s` (`~5 MB`) and invoke `allocator.trim()` on `MEMORY_LEAK_PRESSURE` (verified live freeing `11.1–19.5 MB` of `DefaultAllocator` pages + `96.3 MB` of process PSS with `faultMask = 0`).
* **Real Monotonic Network Sensors & Linux Kernel PSI:** `UrjaTransferListener` measures exact `onTransferInitializing -> onTransferStart` HTTP Time-To-First-Byte (`TTFB` ms); `TvHardwareDiagnostics.measureGatewayRttMs()` measures real 1-hop local router TCP handshake RTT (`SYN -> SYN-ACK/RST`) without `CAP_NET_RAW`; `LinuxKernelSampler.cpp` reads `/proc/pressure/memory` (`some avg10` Linux PSI) and computes decaying frame-drop velocity (`frames/s`).
* **Reproducible 200-Session Closed-Loop A/B Suite (`core-cpp/tests/test_scorer_and_ab_simulation.cpp`, `faultMask = 0`):**
  * **100 Living-Room Wi-Fi Fade Sessions:** Stock reactive throughput ABR stalled in **`25 / 100`** sessions (`20.6 s` total rebuffer) vs. **`0 / 100`** stalls (`0.0 s`) with `UrjaTV-EdgeAI v0.2.0`.
  * **100 2 GB STB Poster-Browse + Playback Memory Sessions:** Static 50s `DefaultLoadControl` hit `lmkd` eviction (`<= 135 MB`) in **`64 / 100`** sessions vs. **`0 / 100`** kills with `UrjaLoadControl` DRAM shedding.
  * **4,000 Held-Out Trajectory Test Set:** `236-byte` QAT `INT8` MLP achieves **`F1 = 0.9992 / 1.0000`** (`0.036% / 0.0%` false-positive rate) vs. static single-feature threshold rules at **`F1 = 0.8840 / 0.8319`** (`11.9% / 22.6%` false-positive rate).

---

## Live 1080p Google TV Hardware Screenshots (`c2.amlogic.avc.decoder` · `v0.2.0`)

### 1. Nominal Baseline (`[OEM /vendor HAL]` Zero-Copy `ashmem` Bound, `9 µs` Pure NEON INT8, `0.01 / 0.01`)
![Nominal OEM HAL Baseline](docs/screenshots/01_nominal_oem_hal.png)

### 2. Preemptive Media3 ABR (`HOME_WIFI_INTERFERENCE` · Stall Risk `0.97` -> Clamped to `950 kbps` 5.2s Ahead of Stall)
![Wi-Fi Jitter Preemptive ABR](docs/screenshots/02_wifi_preemptive_abr.png)

### 3. Linux PSI (`11.55%`) & `UrjaLoadControl` DRAM Buffer Shed (`40.3 MB -> 6.6 MB`, `ABR UNRESTRICTED 6221 kbps`)
![Linux PSI & UrjaLoadControl DRAM Shed](docs/screenshots/03_ram_leak_self_heal.png)

### 4. Disentangled HDMI / HDCP Link Drop (`HDMI_HDCP_HANDSHAKE_FAULT` · Anomaly `0.98`, Stall Risk `0.01` — No False ABR Clamp)
![HDMI HDCP Link Fault](docs/screenshots/04_hdmi_hdcp_fault.png)

### 5. Closed-Cabinet SoC Thermal + `Codec2` Decode Overload (`83.5 °C` · `374` Drops · Both Heads `0.97 / 0.99` -> `950 kbps` Cap)
![SoC Thermal Throttle](docs/screenshots/05_soc_thermal_throttle.png)

### 6. Real DRAM Stress Hard-Negative Proof (`faultMask = 0` · `+384 MB/min` PSS with `646 MB` Free & `0% PSI` -> Calm `0.02 / 0.01`)
![Real DRAM Hard-Negative Immunity](docs/screenshots/06_nominal_recovered.png)

---

## Integrating `urjatv-qoe-sdk` Into Your Android TV / Media3 App

`com.urjalabs.tv:urjatv-qoe-sdk:0.2.0` is released directly on GitHub (`v0.2.0` Release + GitHub-hosted Maven repository) for any Android TV / Google TV project (`minSdk >= 29`).

> **Zero Model Setup Required:** The QAT-trained `INT8` neural network weights (`236` bytes) and C++17 NEON/SSE inference engine (`liburjatv_jni.so` for `armeabi-v7a`, `arm64-v8a`, `x86`, and `x86_64`), Android manifest `:urjatvd` fallback service declaration, and R8 `consumer-rules.pro` rules are **automatically merged** into your APK from the SDK—no external `.tflite` asset files, no NDK setup, and no manual `AndroidManifest.xml` edits are needed.

### Option A: Direct GitHub Maven Dependency (Recommended — 30 Seconds, No Clone Needed)

Resolves the precompiled `.aar`, `.pom` (transitive Media3 & Coroutines dependencies), and `-sources.jar` (Android Studio KDoc & Jump-to-Source) directly over HTTPS:

**Step 1 — Add the GitHub Maven repository to your app's `settings.gradle.kts`:**
```kotlin
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://raw.githubusercontent.com/sagar-develop/urjatv-edge-ai/maven-repo") }
    }
}
```

**Step 2 — Add the dependency in your app module's `build.gradle.kts`:**
```kotlin
dependencies {
    implementation("com.urjalabs.tv:urjatv-qoe-sdk:0.2.0")
}
```

### Option B: Download Prebuilt `.aar` or Demo `.apk` from GitHub Releases (`v0.2.0`)

Download precompiled artifacts directly from **[GitHub Release `v0.2.0`](https://github.com/sagar-develop/urjatv-edge-ai/releases/tag/v0.2.0)**:
* **`app-tv-console-v0.2.0-debug.apk`** — Ready-to-install 16:9 Google TV Mission-Control & HLS Player demo (`adb install -r app-tv-console-v0.2.0-debug.apk`).
* **`urjatv-qoe-sdk-0.2.0.aar`** — Drop into `app/libs/` for air-gapped CI environments (declare alongside Media3 & Coroutines in `app/build.gradle.kts`):
```kotlin
dependencies {
    implementation(files("libs/urjatv-qoe-sdk-0.2.0.aar"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-datasource:1.4.1")
    implementation("androidx.media3:media3-hls:1.4.1")
    implementation("androidx.media3:media3-common:1.4.1")
}
```

### Option C: Local Source Development (`mavenLocal()` or `includeBuild`)

If you are modifying the C++17 / Kotlin SDK locally:
```bash
git clone https://github.com/sagar-develop/urjatv-edge-ai.git
cd urjatv-edge-ai
./gradlew :urjatv-qoe-sdk:publishToMavenLocal
```
Then add `mavenLocal()` to `settings.gradle.kts` (or use `includeBuild("../urjatv-edge-ai")` for live composite builds).

*(JitPack is also supported via `jitpack.yml`: add `maven { url = uri("https://jitpack.io") }` and `implementation("com.github.sagar-develop:urjatv-edge-ai:v0.2.0")`.)*

---

## Receiving Kotlin Callbacks & Live Telemetry (`UrjaQoEListener` + `StateFlow`)

`UrjaTvEdgeAi` exposes two ways for your Kotlin (or Java) application to react to Edge-AI events:

1. **Event-Driven Main-Thread Callbacks (`UrjaQoEListener`):** Pass a `UrjaQoEListener` to `UrjaTvEdgeAi.attach(...)` (or call `monitor.addListener(...)` / `monitor.removeListener(...)`). Every method has a default empty body so you only override what your app needs, and **all callbacks run on the Android Main Thread**:
   * `onAnomalyDetected(rootCause, anomalyScore, abrStallRisk5s, snapshot)` — Fired when `anomalyScore >= 0.75f` or `abrStallRisk5s >= 0.75f` (debounced to 2.5s; completely silent during healthy `NOMINAL` playback). Provides the classified `RootCause` enum (`HOME_WIFI_INTERFERENCE`, `MEMORY_LEAK_PRESSURE`, `HDMI_HDCP_HANDSHAKE_FAULT`, `SOC_THERMAL_THROTTLE`, `CDN_OR_DRM_DEGRADATION`), `rootCause.remediationHint`, disentangled neural scores, and full kernel/player metrics.
   * `onPreemptiveAbrChanged(isClamped, maxBitrateKbps, bufferDurationMs)` — Fired when the SDK clamps `DefaultTrackSelector` (`isClamped = true`, `maxBitrateKbps = 950`) 4–5 seconds ahead of an impending rebuffer, and fired again (`isClamped = false`, `maxBitrateKbps = null`) once network/buffer health recovers and unrestricted HD/4K playback resumes.
   * `onSelfHealingTriggered(action, totalHealCount)` — Fired when autonomous self-healing executes (`SelfHealAction.MEMORY_CACHE_TRIM_BEFORE_LMKD` before Android's `lmkd` kills playback, or `SelfHealAction.EXOPLAYER_STREAM_AUTO_RECONNECT` after a network drop).
   * `onOtlpIncidentReady(otlpProtobuf, diagnosticJson, rootCause)` — Fired whenever a compact `~353`-byte binary OpenTelemetry `ExportMetricsServiceRequest` payload (`otlpProtobuf: ByteArray`) is persisted to the local SQLite ring, ready for your app to `POST` (`Content-Type: application/x-protobuf`) to your backend OTLP collector.
2. **Continuous 1-Hz Reactive Stream (`monitor.telemetryFlow`):** A Kotlin `StateFlow<UrjaTelemetrySnapshot>` for driving custom "Stats for Nerds" TV overlays or Compose UI.

### Complete Kotlin Player Activity Example

```kotlin
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import com.urjalabs.tv.edgeai.RootCause
import com.urjalabs.tv.edgeai.SelfHealAction
import com.urjalabs.tv.edgeai.UrjaQoEListener
import com.urjalabs.tv.edgeai.UrjaTelemetrySnapshot
import com.urjalabs.tv.edgeai.UrjaTvEdgeAi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class TvPlayerActivity : ComponentActivity() {

    private lateinit var trackSelector: DefaultTrackSelector
    private lateinit var exoPlayer: ExoPlayer
    private var urjaMonitor: UrjaTvEdgeAi? = null

    private val qoeListener = object : UrjaQoEListener {

        override fun onAnomalyDetected(
            rootCause: RootCause,
            anomalyScore: Float,
            abrStallRisk5s: Float,
            snapshot: UrjaTelemetrySnapshot
        ) {
            // Runs on Main Thread — show non-intrusive TV toast/banner or tag player analytics
            Log.w(
                "TvPlayerQoE",
                "RootCause=${rootCause.label} anomaly=$anomalyScore stallRisk=$abrStallRisk5s " +
                    "hint='${rootCause.remediationHint}' pss=${snapshot.appPssMb}MB temp=${snapshot.socTempCelsius}C"
            )
            when (rootCause) {
                RootCause.HDMI_HDCP_HANDSHAKE_FAULT -> { /* Prompt user to check HDMI cable / splitter */ }
                RootCause.HOME_WIFI_INTERFERENCE -> { /* Suggest 5 GHz Wi-Fi or Ethernet */ }
                RootCause.SOC_THERMAL_THROTTLE -> { /* Notify closed-cabinet overheating */ }
                else -> Unit
            }
        }

        override fun onPreemptiveAbrChanged(
            isClamped: Boolean,
            maxBitrateKbps: Int?,
            bufferDurationMs: Int
        ) {
            if (isClamped) {
                Log.i("TvPlayerQoE", "Preemptive ABR clamped to ${maxBitrateKbps} kbps (buffer=${bufferDurationMs} ms)")
            } else {
                Log.i("TvPlayerQoE", "Stream healthy — unrestricted HD/4K ABR restored (buffer=${bufferDurationMs} ms)")
            }
        }

        override fun onSelfHealingTriggered(action: SelfHealAction, totalHealCount: Int) {
            Log.i("TvPlayerQoE", "Autonomous self-heal executed: $action (count=$totalHealCount)")
            if (action == SelfHealAction.MEMORY_CACHE_TRIM_BEFORE_LMKD) {
                // Optional: clear app-specific Glide / Coil / custom image caches here
            }
        }

        override fun onOtlpIncidentReady(
            otlpProtobuf: ByteArray,
            diagnosticJson: String,
            rootCause: RootCause
        ) {
            // Upload compact ~353-byte OpenTelemetry binary Protobuf payload off the main thread
            lifecycleScope.launch(Dispatchers.IO) {
                // httpClient.post("https://otel.example.com/v1/metrics") {
                //     header("Content-Type", "application/x-protobuf")
                //     setBody(otlpProtobuf)
                // }
                Log.d("TvPlayerQoE", "Ready to ship ${otlpProtobuf.size} B OTLP payload: $diagnosticJson")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        trackSelector = DefaultTrackSelector(this)
        val urjaLoadControl = UrjaLoadControl() // Dynamic 50s -> 10s DRAM shedding before lmkd
        val urjaTransferListener = UrjaTransferListener() // Monotonic HTTP TTFB sensor
        exoPlayer = ExoPlayer.Builder(this)
            .setTrackSelector(trackSelector)
            .setLoadControl(urjaLoadControl)
            .setMediaSourceFactory(UrjaTvEdgeAi.createMediaSourceFactory(this, urjaTransferListener))
            .build()

        // 1. Attach UrjaTV-EdgeAI (auto-binds /vendor/bin/hw/urjatvd on OEM firmware, or :urjatvd on retail TVs)
        val monitor = UrjaTvEdgeAi.attach(
            context = this,
            exoPlayer = exoPlayer,
            trackSelector = trackSelector,
            deviceId = "STB-LivingRoom-01",
            listener = qoeListener,
            loadControl = urjaLoadControl,
            transferListener = urjaTransferListener
        )
        urjaMonitor = monitor

        // 2. Optional: Observe 1-Hz snapshots for a custom "Stats for Nerds" overlay
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                monitor.telemetryFlow.collect { snap ->
                    // snap.anomalyScore, snap.abrStallRisk5s, snap.inferenceLatencyUs, snap.isOemVendorHalActive
                }
            }
        }

        // 3. Optional: Hot-swap a 236-byte OTA-downloaded INT8 model blob without updating the APK
        // val updatedWeights: ByteArray = fetchOtaWeights("urjatv_qoe_int8_v2.bin")
        // monitor.loadCustomModelWeights(updatedWeights)

        exoPlayer.setMediaItem(MediaItem.fromUri("https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8"))
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true
    }

    override fun onDestroy() {
        // Always release to unbind IPC, unmap ashmem, and detach ExoPlayer AnalyticsListener
        urjaMonitor?.release()
        urjaMonitor = null
        exoPlayer.release()
        super.onDestroy()
    }
}
```

*(Java Interoperability: `UrjaTvEdgeAi.attach(...)` is annotated with `@JvmStatic` and `@JvmOverloads`, so Java callers can invoke `UrjaTvEdgeAi.attach(this, exoPlayer, trackSelector, "STB-01", listener)` directly.)*

---

## Architecture Overview

![UrjaTV-EdgeAI 236-Byte C++17 ARM NEON INT8 Neural Architecture](docs/screenshots/00_neon_int8_neural_architecture.png)

```text
[ LINUX KERNEL (/proc/meminfo · /proc/pressure/memory PSI · /dev/cpuset/top-app · /proc/<pid>/smaps_rollup · /sys/class/thermal · /dev/kmsg) ]
         │
         ▼  1 Hz C++17 Collector (core-cpp/)
[ OUT-OF-PROCESS TELEMETRY DAEMON ]
  • AOSP Firmware Mode: /vendor/bin/hw/urjatvd (Treble LL-NDK + init.rc + VINTF + Enforcing SELinux, 3.1 MB RSS)
  • Standalone SDK Mode: :urjatvd isolated service process (automatic fallback on retail TVs)
  • Zero-Copy IPC: 60-slot /dev/ashmem ring (5,824 B, ASHMEM_SET_PROT_MASK PROT_READ + lock-free SeqLock)
  • Pure INT8 Neural Scorer: 236-byte ARM NEON SIMD INT8 QAT MLP (6–9 µs, 0 heuristic overrides) + OTLP/SQLite deadband
         │
         ▼  Binder Stable AIDL (vendor.urjalabs.tv.telemetry.ITvTelemetry/default)
[ URJATV QOE SDK (urjatv-qoe-sdk/) & SYSTEM DIAGNOSTICS AGENT ]
  1. Auto-Discovery: Connects to /vendor/bin/hw/urjatvd via libbinder_ndk when present; falls back to :urjatvd.
  2. Preemptive Media3 / ExoPlayer ABR: Clamps TrackSelectionParameters 4–5s ahead of stall or thermal Codec2 drops.
  3. Physical DRAM Shedding (UrjaLoadControl): Drops forward buffer 50s -> 10s + DefaultAllocator.trim() before lmkd.
  4. Real Network Sensors: UrjaTransferListener HTTP TTFB + 1-hop local router TCP handshake RTT.
  5. Main-Thread Callbacks & OTLP Protobuf: UrjaQoEListener + 500-slot SQLite WAL ring (353B binary OTLP).
```

---

## Quantization-Aware Training (`QAT`) & OTA Model Weights (`ml-training/`)

Rather than bundling a heavy `4–12 MB` TFLite runtime on `2 GB` RAM Set-Top Boxes, `UrjaTV-EdgeAI` trains a 2-layer Multi-Task Neural Network (`8 -> 16 [ReLU1] -> 2 [Sigmoid]`) in Python using **Quantization-Aware Training (`QAT`)** with a **Straight-Through Estimator (`STE`)** for symmetric `INT8` fake-quantization during forward propagation:

* **Disentangled Dual Heads:** Separates **Head 0 (`anomalyScore`)** (Linux PSI + PSS memory leak slope, HDMI/HDCP link drop, SoC thermal throttling) from **Head 1 (`abrStallRisk5s`)** (Wi-Fi RSSI/gateway TCP jitter, WAN CDN TTFB surge, buffer drain velocity, and thermal `Codec2` decode overload).
* **Verified Hold-Out Accuracy (`4,000` test trajectories across `10` dynamical regimes):**
  * `System Anomaly` Head: **`F1 = 0.9992`** (`ROC-AUC = 1.0000`, `FPR = 0.036%`)
  * `5s Stall Risk` Head: **`F1 = 1.0000`** (`ROC-AUC = 1.0000`, `FPR = 0.000%`)
  * `FP32` vs. C++17 `INT8` Quantization Mean Absolute Error: **`0.000199`**
* **Retrain & Export Weights (`236` Bytes):**
```bash
python ml-training/train_quantize_qoe_mlp.py
```
This regenerates:
1. `core-cpp/include/urjatv/GeneratedInt8Weights.h` — Baked directly into `liburjatv_jni.so` and `/vendor/bin/hw/urjatvd` at compile time.
2. `ml-training/artifacts/urjatv_qoe_int8_v2.bin` (`236` bytes, `UW01` header) — Can be fetched from your CDN and hot-swapped at runtime via `monitor.loadCustomModelWeights(bytes)` without an APK update.

---

## Repository Modules & Full AOSP Firmware Integration

* **`ml-training/`** — Python `QAT` + `STE` neural training pipeline (`train_quantize_qoe_mlp.py`), `236`-byte binary weight artifact (`urjatv_qoe_int8_v2.bin`), and hold-out benchmark report (`training_metrics_report.json`).
* **`core-cpp/`** — Shared C++17 engine (`SharedRingBuffer.h` lock-free `SeqLock`, `LinuxKernelSampler.cpp`, `Int8TinyMlScorer.cpp` with AArch64 & ARMv7 NEON intrinsics + OTA weight loader, and zero-dependency `OtlpWireEncoder.cpp`). Ships with **both** `Android.bp` and `CMakeLists.txt`.
* **`aosp-oem/`** — Drop-in AOSP `/vendor` module (`vendor.urjalabs.tv.telemetry` `@VintfStability` structured AIDL, Treble LL-NDK `UrjaTvHalDaemon.cpp`, `urjatvd.rc`, `manifest_urjatv.xml`, `Enforcing` `hal_urjatv_telemetry.te` SELinux policy, and `VtsHalUrjaTvTelemetryTargetTest.cpp` `GTest` suite).
* **`urjatv-qoe-sdk/`** — Embeddable Kotlin + JNI Android library (`.aar`) with `maven-publish`, `UrjaQoEListener` callbacks, `libbinder_ndk` OEM HAL auto-discovery, `CircularTelemetryStore` (`SQLite WAL`), and `Media3` Preemptive ABR.
* **`app-tv-console/`** — Widescreen 16:9 Jetpack Compose for TV Mission-Control & Multi-Bitrate HLS Player APK with Google TV D-pad focus rings (`Nominal`, `Wi-Fi Jitter`, `RAM Leak`, `HDMI HDCP`, `Thermal 83C`).

### Run the 16:9 Google TV Mission-Control Demo APK
```bash
./gradlew :app-tv-console:installDebug
adb shell am start -n com.urjalabs.tv.edgeai.console/.MainActivity
```

### Build Inside Full AOSP Android TV Firmware (`Soong`)
1. Copy `aosp-oem/local_manifests/urjatv.xml` into `<aosp>/.repo/local_manifests/urjatv.xml` (or place this repository at `vendor/urjalabs/tv/edgeai`).
2. Build the `/vendor` HAL daemon and VTS compliance suite:
```bash
source build/envsetup.sh
lunch aosp_cf_x86_64_tv-bp2a-userdebug
m urjatvd VtsHalUrjaTvTelemetryTargetTest
```

---

## License
Apache License 2.0 — Copyright (c) 2026 Urja Labs (Sagar Gupta)
