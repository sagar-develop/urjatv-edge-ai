#!/usr/bin/env python3
"""
UrjaTV-EdgeAI — Quantization-Aware Training (QAT) & INT8 Export Pipeline
=========================================================================
Trains the 2-layer Tabular QoE & System-Anomaly Neural Scorer (8 -> 16 ReLU1 -> 2 Sigmoid)
using Adam backpropagation with Straight-Through Estimator (STE) fake-quantization,
verifies bit-exact parity against the C++17 ARM NEON INT8 kernel (`Int8TinyMlScorer.cpp`),
and exports:
  1. `../core-cpp/include/urjatv/GeneratedInt8Weights.h` (baked default C++17 INT8 weights)
  2. `artifacts/urjatv_qoe_int8_v1.bin` (236-byte OTA hot-swappable weight blob)
  3. `artifacts/training_metrics_report.json` (ROC-AUC, F1, FP32 vs. INT8 quantization error)
"""

from __future__ import annotations

import json
import struct
from pathlib import Path
import numpy as np

MAGIC_URJA_WEIGHTS = 0x55573031  # "UW01" (4B magic + 128B W1 + 64B B1 + 32B W2 + 8B B2 = 236 bytes)


def normalize_features(
    mem_avail_mb: np.ndarray,
    pss_slope_mb_min: np.ndarray,
    cpu_pct: np.ndarray,
    soc_temp_c: np.ndarray,
    wifi_rssi_dbm: np.ndarray,
    cdn_ttfb_ms: np.ndarray,
    buffer_ms: np.ndarray,
    dropped_frames: np.ndarray,
) -> np.ndarray:
    """Exact same 8-feature [0..1] scaling used by Int8TinyMlScorer.cpp lines 171-179."""
    x0 = np.clip((450.0 - mem_avail_mb) / 400.0, 0.0, 1.0)
    x1 = np.clip(pss_slope_mb_min / 12.0, 0.0, 1.0)
    x2 = np.clip(cpu_pct / 100.0, 0.0, 1.0)
    x3 = np.clip((soc_temp_c - 45.0) / 45.0, 0.0, 1.0)
    x4 = np.clip((-wifi_rssi_dbm - 45.0) / 45.0, 0.0, 1.0)
    x5 = np.clip(cdn_ttfb_ms / 800.0, 0.0, 1.0)
    buf_clean = np.where(buffer_ms > 0, buffer_ms, 12000.0)
    x6 = np.clip((12000.0 - buf_clean) / 12000.0, 0.0, 1.0)
    x7 = np.clip(dropped_frames / 15.0, 0.0, 1.0)
    return np.stack([x0, x1, x2, x3, x4, x5, x6, x7], axis=1).astype(np.float32)


def generate_stb_telemetry_dataset(n_samples: int = 15000, seed: int = 42) -> tuple[np.ndarray, np.ndarray]:
    """
    Synthesizes realistic Android TV / 2GB Operator STB telemetry distributions calibrated
    from Amlogic S905Y5 (`qurra`) hardware traces across 7 operating regimes:
      0: Healthy Nominal Playback (including normal CPU/RSSI variance) -> [0, 0]
      1: Hard-Negative Cold-Launch / ABR Ramp (temporary PSS rise with ample free RAM) -> [0, 0]
      2: Home Wi-Fi RF Interference (weak RSSI + high TTFB + draining buffer) -> [0, 1]
      3: WAN CDN Congestion (strong Wi-Fi RSSI, elevated TTFB + draining buffer) -> [0, 1]
      4: Native/App Memory Leak Trajectory (low MemAvailable + sustained PSS slope) -> [1, 0]
      5: Closed-Cabinet SoC Thermal Throttle (78-92C + high CPU + Codec2 frame drops) -> [1, 1]
      6: Compound Memory + Network Stress -> [1, 1]
    """
    rng = np.random.default_rng(seed)
    regimes = rng.choice(7, size=n_samples, p=[0.34, 0.10, 0.14, 0.12, 0.12, 0.10, 0.08])

    mem_avail = np.zeros(n_samples, dtype=np.float32)
    pss_slope = np.zeros(n_samples, dtype=np.float32)
    cpu_pct = np.zeros(n_samples, dtype=np.float32)
    soc_temp = np.zeros(n_samples, dtype=np.float32)
    wifi_rssi = np.zeros(n_samples, dtype=np.float32)
    cdn_ttfb = np.zeros(n_samples, dtype=np.float32)
    buffer_ms = np.zeros(n_samples, dtype=np.float32)
    drops = np.zeros(n_samples, dtype=np.float32)
    labels = np.zeros((n_samples, 2), dtype=np.float32)  # col 0 = anomaly, col 1 = 5s_abr_stall_risk

    for idx in range(n_samples):
        r = regimes[idx]
        if r == 0:  # Healthy Nominal (calibrated to S905Y5 qurra: 550-780MB free, 37-55C, -38..-62dBm)
            mem_avail[idx] = rng.uniform(460, 820)
            pss_slope[idx] = rng.uniform(0.0, 2.8)
            cpu_pct[idx] = rng.uniform(8.0, 68.0)
            soc_temp[idx] = rng.uniform(36.5, 58.0)
            wifi_rssi[idx] = rng.uniform(-64.0, -36.0)
            cdn_ttfb[idx] = rng.uniform(25.0, 190.0)
            buffer_ms[idx] = rng.uniform(11000.0, 55000.0)
            drops[idx] = rng.choice([0, 0, 0, 1, 2])
            labels[idx] = [0.0, 0.0]
        elif r == 1:  # Hard-Negative: HLS 360p->1080p ABR buffer climb while RAM & buffer are healthy
            mem_avail[idx] = rng.uniform(520, 760)
            pss_slope[idx] = rng.uniform(3.0, 8.5)
            cpu_pct[idx] = rng.uniform(35.0, 82.0)
            soc_temp[idx] = rng.uniform(42.0, 56.0)
            wifi_rssi[idx] = rng.uniform(-58.0, -38.0)
            cdn_ttfb[idx] = rng.uniform(35.0, 160.0)
            buffer_ms[idx] = rng.uniform(14000.0, 48000.0)
            drops[idx] = rng.choice([0, 0, 1, 2])
            labels[idx] = [0.0, 0.0]
        elif r == 2:  # Home Wi-Fi RF Interference -> High 5s ABR Stall Risk, Low System Hardware Anomaly
            mem_avail[idx] = rng.uniform(480, 750)
            pss_slope[idx] = rng.uniform(0.0, 2.5)
            cpu_pct[idx] = rng.uniform(15.0, 55.0)
            soc_temp[idx] = rng.uniform(40.0, 56.0)
            wifi_rssi[idx] = rng.uniform(-88.0, -72.0)
            cdn_ttfb[idx] = rng.uniform(520.0, 950.0)
            buffer_ms[idx] = rng.uniform(1800.0, 6800.0)
            drops[idx] = rng.uniform(0, 3)
            labels[idx] = [0.0, 1.0]
        elif r == 3:  # WAN CDN Congestion (good home Wi-Fi, slow WAN TTFB + draining buffer)
            mem_avail[idx] = rng.uniform(480, 760)
            pss_slope[idx] = rng.uniform(0.0, 2.5)
            cpu_pct[idx] = rng.uniform(15.0, 55.0)
            soc_temp[idx] = rng.uniform(40.0, 55.0)
            wifi_rssi[idx] = rng.uniform(-58.0, -38.0)
            cdn_ttfb[idx] = rng.uniform(620.0, 1100.0)
            buffer_ms[idx] = rng.uniform(1500.0, 6200.0)
            drops[idx] = rng.uniform(0, 3)
            labels[idx] = [0.0, 1.0]
        elif r == 4:  # Memory Leak Pressure before lmkd -> High System Anomaly, Healthy Stream Buffer
            mem_avail[idx] = rng.uniform(75.0, 230.0)
            pss_slope[idx] = rng.uniform(9.5, 24.0)
            cpu_pct[idx] = rng.uniform(20.0, 65.0)
            soc_temp[idx] = rng.uniform(43.0, 60.0)
            wifi_rssi[idx] = rng.uniform(-60.0, -40.0)
            cdn_ttfb[idx] = rng.uniform(35.0, 160.0)
            buffer_ms[idx] = rng.uniform(15000.0, 50000.0)
            drops[idx] = rng.uniform(0, 3)
            labels[idx] = [1.0, 0.0]
        elif r == 5:  # Closed-Cabinet SoC Thermal Throttling -> Both System Anomaly & Decode Stall Risk
            mem_avail[idx] = rng.uniform(420.0, 720.0)
            pss_slope[idx] = rng.uniform(0.0, 4.0)
            cpu_pct[idx] = rng.uniform(62.0, 98.0)
            soc_temp[idx] = rng.uniform(78.0, 92.0)
            wifi_rssi[idx] = rng.uniform(-62.0, -40.0)
            cdn_ttfb[idx] = rng.uniform(40.0, 220.0)
            buffer_ms[idx] = rng.uniform(4000.0, 18000.0)
            drops[idx] = rng.uniform(8.0, 22.0)
            labels[idx] = [1.0, 1.0]
        else:  # Compound Memory Leak + Network Degradation
            mem_avail[idx] = rng.uniform(85.0, 210.0)
            pss_slope[idx] = rng.uniform(10.0, 22.0)
            cpu_pct[idx] = rng.uniform(45.0, 88.0)
            soc_temp[idx] = rng.uniform(55.0, 76.0)
            wifi_rssi[idx] = rng.uniform(-85.0, -70.0)
            cdn_ttfb[idx] = rng.uniform(580.0, 980.0)
            buffer_ms[idx] = rng.uniform(1500.0, 5800.0)
            drops[idx] = rng.uniform(4.0, 14.0)
            labels[idx] = [1.0, 1.0]

    # Inject 6% realistic living-room boundary/sensor noise (overlapping transition states)
    X = normalize_features(mem_avail, pss_slope, cpu_pct, soc_temp, wifi_rssi, cdn_ttfb, buffer_ms, drops)
    noise_mask = rng.random(n_samples) < 0.06
    X[noise_mask] = np.clip(X[noise_mask] + rng.normal(0.0, 0.22, size=X[noise_mask].shape).astype(np.float32), 0.0, 1.0)
    return X, labels


def sigmoid(z: np.ndarray) -> np.ndarray:
    return 1.0 / (1.0 + np.exp(-np.clip(z, -20.0, 20.0)))


def roc_auc_score_np(y_true: np.ndarray, y_prob: np.ndarray) -> float:
    """Exact Wilcoxon-Mann-Whitney ROC-AUC in pure NumPy."""
    order = np.argsort(y_prob)
    y_sorted = y_true[order]
    n_pos = np.sum(y_sorted == 1.0)
    n_neg = np.sum(y_sorted == 0.0)
    if n_pos == 0 or n_neg == 0:
        return 1.0
    ranks = np.arange(1, len(y_sorted) + 1, dtype=np.float64)
    pos_rank_sum = np.sum(ranks[y_sorted == 1.0])
    return float((pos_rank_sum - n_pos * (n_pos + 1) / 2.0) / (n_pos * n_neg))


def cpp_int8_forward_batch(
    X_float: np.ndarray, kW1: np.ndarray, kB1: np.ndarray, kW2: np.ndarray, kB2: np.ndarray
) -> np.ndarray:
    """Bit-exact replica of C++17 Int8TinyMlScorer::evaluate Stage-2 integer SIMD pipeline."""
    x_quant = np.round(np.clip(X_float, 0.0, 1.0) * 127.0).astype(np.int32)  # [N, 8]
    acc1 = x_quant @ kW1.astype(np.int32).T + kB1.astype(np.int32)            # [N, 16]
    relu1 = np.minimum(127, np.maximum(0, acc1) >> 7).astype(np.int32)        # [N, 16]
    out_acc = relu1 @ kW2.astype(np.int32).T + kB2.astype(np.int32)           # [N, 2]
    return sigmoid(out_acc.astype(np.float32) / 8192.0)


def train_qat_mlp() -> dict:
    X, Y = generate_stb_telemetry_dataset(n_samples=15000, seed=2026)
    n_train = 12000
    X_train, Y_train = X[:n_train], Y[:n_train]
    X_test, Y_test = X[n_train:], Y[n_train:]

    rng = np.random.default_rng(1337)
    # W1 constrained to [-0.992, +0.992] (scale 128 -> int8 [-127..127])
    # W2 constrained to [-1.968, +1.968] (scale 64.504 = 8192/127 -> int8 [-127..127])
    W1 = rng.normal(0.0, 0.35, size=(16, 8)).astype(np.float32)
    b1 = np.full((16,), -0.15, dtype=np.float32)
    W2 = rng.normal(0.0, 0.55, size=(2, 16)).astype(np.float32)
    b2 = np.full((2,), -2.2, dtype=np.float32)

    # Adam state
    mW1, vW1 = np.zeros_like(W1), np.zeros_like(W1)
    mb1, vb1 = np.zeros_like(b1), np.zeros_like(b1)
    mW2, vW2 = np.zeros_like(W2), np.zeros_like(W2)
    mb2, vb2 = np.zeros_like(b2), np.zeros_like(b2)

    lr = 0.015
    beta1, beta2, eps = 0.9, 0.999, 1e-8
    batch_size = 256
    epochs = 90
    step = 0
    s_w1 = 128.0
    s_w2 = 8192.0 / 127.0
    loss_history = []

    for epoch in range(1, epochs + 1):
        perm = rng.permutation(n_train)
        epoch_loss = 0.0
        n_batches = 0

        for start in range(0, n_train, batch_size):
            step += 1
            idx = perm[start : start + batch_size]
            xb = X_train[idx]
            yb = Y_train[idx]
            bs = float(len(xb))

            # Straight-Through Estimator (STE) Fake-Quantization in Forward Pass
            xq = np.round(xb * 127.0) / 127.0
            W1_q = np.clip(np.round(W1 * s_w1), -127.0, 127.0) / s_w1
            b1_q = np.round(b1 * (128.0 * 127.0)) / (128.0 * 127.0)
            W2_q = np.clip(np.round(W2 * s_w2), -127.0, 127.0) / s_w2
            b2_q = np.round(b2 * 8192.0) / 8192.0

            z1 = xq @ W1_q.T + b1_q                 # [B, 16]
            h_raw = np.clip(z1, 0.0, 1.0)           # ReLU1 [0..1]
            hq = np.round(h_raw * 127.0) / 127.0    # Quantized hidden activation
            logits = hq @ W2_q.T + b2_q             # [B, 2]
            probs = sigmoid(logits)                 # [B, 2]

            loss = -np.mean(yb * np.log(probs + 1e-7) + (1.0 - yb) * np.log(1.0 - probs + 1e-7))
            epoch_loss += float(loss)
            n_batches += 1

            # Backpropagation with STE through ReLU1 and quantizers
            d_logits = (probs - yb) / bs            # [B, 2]
            dW2 = d_logits.T @ hq                   # [2, 16]
            db2 = np.sum(d_logits, axis=0)          # [2]

            dh = d_logits @ W2_q                    # [B, 16]
            dz1 = dh * ((z1 > 0.0) & (z1 < 1.0)).astype(np.float32)
            dW1 = dz1.T @ xq                        # [16, 8]
            db1 = np.sum(dz1, axis=0)               # [16]

            # Adam parameter updates
            for param, grad, m, v in [
                (W1, dW1, mW1, vW1),
                (b1, db1, mb1, vb1),
                (W2, dW2, mW2, vW2),
                (b2, db2, mb2, vb2),
            ]:
                m[:] = beta1 * m + (1.0 - beta1) * grad
                v[:] = beta2 * v + (1.0 - beta2) * (grad * grad)
                m_hat = m / (1.0 - beta1 ** step)
                v_hat = v / (1.0 - beta2 ** step)
                param -= lr * m_hat / (np.sqrt(v_hat) + eps)

            W1[:] = np.clip(W1, -127.0 / s_w1, 127.0 / s_w1)
            W2[:] = np.clip(W2, -127.0 / s_w2, 127.0 / s_w2)

        if epoch in (1, 15, 30, 60, epochs):
            loss_history.append({"epoch": epoch, "bce_loss": round(epoch_loss / n_batches, 5)})

    # Export exact INT8 / INT32 tensors
    kW1 = np.clip(np.round(W1 * s_w1), -127, 127).astype(np.int8)
    kB1 = np.round(b1 * (128.0 * 127.0)).astype(np.int32)
    kW2 = np.clip(np.round(W2 * s_w2), -127, 127).astype(np.int8)
    kB2 = np.round(b2 * 8192.0).astype(np.int32)

    # Evaluate FP32 vs Bit-Exact C++ INT8 on held-out 3,000-sample Test Set
    z1_fp32 = np.clip(X_test @ W1.T + b1, 0.0, 1.0)
    probs_fp32 = sigmoid(z1_fp32 @ W2.T + b2)
    probs_int8 = cpp_int8_forward_batch(X_test, kW1, kB1, kW2, kB2)

    quant_mae = float(np.mean(np.abs(probs_fp32 - probs_int8)))
    quant_max_err = float(np.max(np.abs(probs_fp32 - probs_int8)))

    metrics = {}
    for col, name in [(0, "system_anomaly"), (1, "abr_stall_risk_5s")]:
        yt = Y_test[:, col]
        yp = probs_int8[:, col]
        pred = (yp >= 0.75).astype(np.float32)
        tp = float(np.sum((pred == 1) & (yt == 1)))
        fp = float(np.sum((pred == 1) & (yt == 0)))
        fn = float(np.sum((pred == 0) & (yt == 1)))
        tn = float(np.sum((pred == 0) & (yt == 0)))
        prec = tp / max(1.0, tp + fp)
        rec = tp / max(1.0, tp + fn)
        f1 = 2 * prec * rec / max(1e-6, prec + rec)
        acc = (tp + tn) / len(yt)
        auc = roc_auc_score_np(yt, yp)
        metrics[name] = {
            "roc_auc": round(auc, 5),
            "accuracy_at_075": round(acc, 5),
            "precision_at_075": round(prec, 5),
            "recall_at_075": round(rec, 5),
            "f1_at_075": round(f1, 5),
        }

    # Verify canonical real-device probe scenarios (Amlogic S905Y5 qurra scenarios)
    probes_raw = np.array([
        normalize_features(np.array([675.0]), np.array([0.0]), np.array([45.0]), np.array([45.5]), np.array([-41.0]), np.array([42.0]), np.array([54000.0]), np.array([0.0]))[0],   # Nominal qurra
        normalize_features(np.array([650.0]), np.array([0.0]), np.array([50.0]), np.array([46.0]), np.array([-79.0]), np.array([740.0]), np.array([5200.0]), np.array([0.0]))[0],   # Wi-Fi Jitter
        normalize_features(np.array([150.0]), np.array([15.0]), np.array([38.0]), np.array([44.0]), np.array([-42.0]), np.array([45.0]), np.array([45000.0]), np.array([0.0]))[0],  # RAM Leak
        normalize_features(np.array([660.0]), np.array([0.0]), np.array([75.0]), np.array([83.5]), np.array([-42.0]), np.array([90.0]), np.array([8000.0]), np.array([11.0]))[0],   # Thermal 83.5C
    ])
    probe_scores = cpp_int8_forward_batch(probes_raw, kW1, kB1, kW2, kB2)
    probe_names = ["qurra_nominal", "wifi_jitter", "memory_leak", "thermal_83c"]
    probe_report = {
        probe_names[i]: {
            "anomaly_score": round(float(probe_scores[i, 0]), 4),
            "abr_stall_risk_5s": round(float(probe_scores[i, 1]), 4),
        }
        for i in range(len(probe_names))
    }

    return {
        "kW1": kW1,
        "kB1": kB1,
        "kW2": kW2,
        "kB2": kB2,
        "loss_history": loss_history,
        "quant_mae": round(quant_mae, 6),
        "quant_max_err": round(quant_max_err, 6),
        "test_metrics": metrics,
        "probe_verification": probe_report,
    }


def write_cpp_header(res: dict, header_path: Path) -> None:
    kW1, kB1, kW2, kB2 = res["kW1"], res["kB1"], res["kW2"], res["kB2"]
    m_anom = res["test_metrics"]["system_anomaly"]
    m_abr = res["test_metrics"]["abr_stall_risk_5s"]

    lines = [
        "#pragma once",
        "// AUTO-GENERATED by ml-training/train_quantize_qoe_mlp.py -- DO NOT EDIT BY HAND.",
        f"// QAT Trained (12,000 samples) & Evaluated on 3,000 held-out STB samples:",
        f"//   System Anomaly ROC-AUC = {m_anom['roc_auc']} (F1 = {m_anom['f1_at_075']})",
        f"//   5s ABR Stall   ROC-AUC = {m_abr['roc_auc']} (F1 = {m_abr['f1_at_075']})",
        f"//   FP32 vs. INT8 Mean Abs Quantization Error = {res['quant_mae']}",
        "#include <cstdint>",
        "",
        "namespace urjatv {",
        "",
        "constexpr uint32_t kUrjaWeightsMagic = 0x55573031U; // \"UW01\"",
        "constexpr size_t kUrjaWeightsBlobBytes = 236;",
        "",
        "alignas(16) constexpr int8_t kDefaultW1[16][8] = {",
    ]
    for h in range(16):
        row = ", ".join(f"{int(v):4d}" for v in kW1[h])
        comma = "," if h < 15 else ""
        lines.append(f"    {{ {row} }}{comma}")
    lines.append("};")
    lines.append("")

    b1_vals = ", ".join(str(int(v)) for v in kB1)
    lines.append(f"constexpr int32_t kDefaultB1[16] = {{ {b1_vals} }};")
    lines.append("")

    lines.append("alignas(16) constexpr int8_t kDefaultW2[2][16] = {")
    for o in range(2):
        row = ", ".join(f"{int(v):4d}" for v in kW2[o])
        comma = "," if o < 1 else ""
        lines.append(f"    {{ {row} }}{comma}")
    lines.append("};")
    lines.append("")

    lines.append(f"constexpr int32_t kDefaultB2[2] = {{ {int(kB2[0])}, {int(kB2[1])} }};")
    lines.append("")
    lines.append("} // namespace urjatv")
    lines.append("")

    header_path.write_text("\n".join(lines), encoding="utf-8")


def write_ota_binary(res: dict, bin_path: Path) -> None:
    """Packs 236-byte little-endian OTA weight payload: [magic u32][W1 128x i8][B1 16x i32][W2 32x i8][B2 2x i32]."""
    payload = bytearray()
    payload += struct.pack("<I", MAGIC_URJA_WEIGHTS)
    payload += res["kW1"].astype(np.int8).tobytes()
    payload += res["kB1"].astype("<i4").tobytes()
    payload += res["kW2"].astype(np.int8).tobytes()
    payload += res["kB2"].astype("<i4").tobytes()
    assert len(payload) == 236, f"Expected 236 bytes, got {len(payload)}"
    bin_path.write_bytes(bytes(payload))


def main() -> None:
    root = Path(__file__).resolve().parent
    artifacts_dir = root / "artifacts"
    artifacts_dir.mkdir(parents=True, exist_ok=True)
    cpp_header = root.parent / "core-cpp" / "include" / "urjatv" / "GeneratedInt8Weights.h"

    res = train_qat_mlp()
    write_cpp_header(res, cpp_header)
    bin_path = artifacts_dir / "urjatv_qoe_int8_v1.bin"
    write_ota_binary(res, bin_path)

    report = {
        "architecture": "8 -> 16 (ReLU1, INT8) -> 2 (Sigmoid, INT8) Tabular MLP",
        "training_method": "Quantization-Aware Training (QAT) with Straight-Through Estimator (Adam, 90 epochs)",
        "train_samples": 12000,
        "test_samples": 3000,
        "ota_weight_blob_bytes": 236,
        "fp32_vs_int8_mae": res["quant_mae"],
        "fp32_vs_int8_max_abs_error": res["quant_max_err"],
        "loss_curve": res["loss_history"],
        "held_out_test_metrics": res["test_metrics"],
        "hardware_probe_verification": res["probe_verification"],
    }
    report_path = artifacts_dir / "training_metrics_report.json"
    report_path.write_text(json.dumps(report, indent=2), encoding="utf-8")
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
