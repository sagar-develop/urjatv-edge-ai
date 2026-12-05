# UrjaTV-EdgeAI — QAT ML Training & INT8 Quantization Pipeline

Trains the **`8 -> 16 (ReLU1, INT8) -> 2 (Sigmoid, INT8)`** Tabular QoE & System-Anomaly Neural Scorer using **Quantization-Aware Training (`QAT`)** with Straight-Through Estimator (`STE`) fake-quantization and `Adam` backpropagation, then exports bit-exact `INT8` weights directly into `core-cpp` and a `236`-byte OTA hot-swap binary.

---

## Run Training & Export

```bash
pip install -r ml-training/requirements.txt
python ml-training/train_quantize_qoe_mlp.py
```

### Generated Artifacts
1. **`core-cpp/include/urjatv/GeneratedInt8Weights.h`** — Baked default `INT8` weights (`kDefaultW1`, `kDefaultB1`, `kDefaultW2`, `kDefaultB2`) compiled directly into `liburjatv_jni.so` (`.aar`) and `/vendor/bin/hw/urjatvd` (`0` external `.tflite` runtime overhead).
2. **`ml-training/artifacts/urjatv_qoe_int8_v1.bin`** (`236` bytes) — Compact binary weight blob (`"UW01"` magic + `128B W1` + `64B B1` + `32B W2` + `8B B2`) for runtime OTA weight updates via `UrjaTvEdgeAi.loadCustomModelWeights(bytes)` without a Play Store APK update.
3. **`ml-training/artifacts/training_metrics_report.json`** — Held-out 3,000-sample evaluation metrics (`F1 = 0.999`, `FP32` vs. `INT8` MAE = `0.00019`) and `Amlogic S905Y5` scenario probe verification.
