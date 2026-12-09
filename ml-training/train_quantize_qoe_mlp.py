#!/usr/bin/env python3
"""
UrjaTV-EdgeAI v0.2.0 — Quantization-Aware Training (QAT) & INT8 Export Pipeline
================================================================================
Trains the 2-layer Cross-Layer + Temporal QoE & System-Anomaly Neural Scorer
(8 -> 16 ReLU1 -> 2 Sigmoid, 194 parameters, 236-byte UW01 wire payload) using
Adam backpropagation with Straight-Through Estimator (STE) fake-quantization.

Key v0.2.0 Upgrades (Zero Post-Inference C++ Heuristic Overrides):
  1. Bit-exact parity with C++17 `Int8TinyMlScorer.cpp` temporal + PSI features:
     - x0: Effective DRAM scarcity + Linux `/proc/pressure/memory` PSI `some avg10`
     - x1: 30-sample rolling OLS PSS velocity (`dPSS/dt` MB/min)
     - x2: System CPU saturation (`/proc/stat` busy delta)
     - x3: Platform hardware stress (`max(SoC thermal, HDCP link drop)`)
     - x4: Wi-Fi RF attenuation + real local gateway TCP handshake RTT
     - x5: Real HTTP TTFB + positive TTFB surge (`+dTTFB/dt`)
     - x6: Forward buffer depletion + temporal drain velocity (`-dBuffer/dt`)
     - x7: Decaying frame-drop velocity (`frames/s`, fixing cumulative counter saturation)
  2. Trained across 10 dynamical STB operating regimes including non-linear cases
     where single-threshold `if/else` rules fail:
     - Post-seek low buffer (`2.5-6.5s`) that is *refilling* (`drain=0`, fast TTFB) -> [0, 0]
     - Cold HLS 360p->1080p ramp (rising PSS + high CPU, healthy RAM & PSI) -> [0, 0]
     - HDMI/HDCP sink fault (`x3=1.0`, low CPU, `dropRate=0`) -> [1, 0] (don't clamp ABR!)
     - Closed-cabinet SoC thermal throttle (`83C`, high CPU, `Codec2` frame drops) -> [1, 1]
       (alert platform AND step down decode bitrate/resolution — blind spot of DefaultBandwidthMeter)
"""

from __future__ import annotations

import json
import struct
from pathlib import Path
import numpy as np

MAGIC_URJA_WEIGHTS = 0x55573031  # "UW01" (4B magic + 128B W1 + 64B B1 + 32B W2 + 8B B2 = 236 bytes)


def normalize_features(
    mem_avail_mb: np.ndarray,
    mem_psi_avg10: np.ndarray,
    pss_slope_mb_min: np.ndarray,
    cpu_pct: np.ndarray,
    soc_temp_c: np.ndarray,
    thermal_status: np.ndarray,
    hdcp_fault: np.ndarray,
    wifi_rssi_dbm: np.ndarray,
    gateway_rtt_ms: np.ndarray,
    cdn_ttfb_ms: np.ndarray,
    ttfb_surge_ms: np.ndarray,
    buffer_ms: np.ndarray,
    buf_drain_ms_s: np.ndarray,
    drop_rate_window: np.ndarray,
) -> np.ndarray:
    """Bit-exact replica of Int8TinyMlScorer.cpp v0.2.0 8-feature [0..1] scaling."""
    mem_scarcity = np.clip((450.0 - mem_avail_mb) / 380.0, 0.0, 1.0)
    psi_stress = np.clip(mem_psi_avg10 / 15.0, 0.0, 1.0)
    x0 = np.clip(np.maximum(mem_scarcity, 0.65 * mem_scarcity + 0.55 * psi_stress), 0.0, 1.0)

    x1 = np.clip(pss_slope_mb_min / 12.0, 0.0, 1.0)
    x2 = np.clip(cpu_pct / 100.0, 0.0, 1.0)

    therm_stress = np.maximum((soc_temp_c - 45.0) / 42.0, thermal_status / 4.0)
    x3 = np.clip(np.maximum(therm_stress, hdcp_fault), 0.0, 1.0)

    rf_atten = np.clip((-wifi_rssi_dbm - 45.0) / 45.0, 0.0, 1.0)
    gw_stress = np.clip((gateway_rtt_ms - 8.0) / 160.0, 0.0, 1.0)
    x4 = np.clip(0.65 * rf_atten + 0.35 * gw_stress, 0.0, 1.0)

    x5 = np.clip((cdn_ttfb_ms + 0.45 * np.maximum(0.0, ttfb_surge_ms)) / 800.0, 0.0, 1.0)

    buf_clean = np.where(buffer_ms > 0, buffer_ms, 12000.0)
    buf_low = np.clip((12000.0 - buf_clean) / 12000.0, 0.0, 1.0)
    buf_drain = np.clip(np.maximum(0.0, buf_drain_ms_s) / 2200.0, 0.0, 1.0)
    x6 = np.clip(0.72 * buf_low + 0.28 * buf_drain, 0.0, 1.0)

    x7 = np.clip(drop_rate_window / 12.0, 0.0, 1.0)
    return np.stack([x0, x1, x2, x3, x4, x5, x6, x7], axis=1).astype(np.float32)


def generate_dynamical_stb_trajectories(n_samples: int = 20000, seed: int = 2026) -> tuple[np.ndarray, np.ndarray]:
    """
    Generates 10 physical + temporal Android TV operating regimes anchored on Amlogic S905Y5
    (`qurra`, 1,906 MB DRAM, Android 14 Google TV) kernel & Media3 playback baselines.
    """
    rng = np.random.default_rng(seed)
    probs_regime = [0.22, 0.09, 0.09, 0.06, 0.12, 0.10, 0.11, 0.07, 0.08, 0.06]
    regimes = rng.choice(10, size=n_samples, p=probs_regime)

    mem_avail = np.zeros(n_samples, dtype=np.float32)
    mem_psi = np.zeros(n_samples, dtype=np.float32)
    pss_slope = np.zeros(n_samples, dtype=np.float32)
    cpu_pct = np.zeros(n_samples, dtype=np.float32)
    soc_temp = np.zeros(n_samples, dtype=np.float32)
    therm_st = np.zeros(n_samples, dtype=np.float32)
    hdcp_flt = np.zeros(n_samples, dtype=np.float32)
    wifi_rssi = np.zeros(n_samples, dtype=np.float32)
    gw_rtt = np.zeros(n_samples, dtype=np.float32)
    cdn_ttfb = np.zeros(n_samples, dtype=np.float32)
    ttfb_surge = np.zeros(n_samples, dtype=np.float32)
    buffer_ms = np.zeros(n_samples, dtype=np.float32)
    buf_drain = np.zeros(n_samples, dtype=np.float32)
    drop_rate = np.zeros(n_samples, dtype=np.float32)
    labels = np.zeros((n_samples, 2), dtype=np.float32)

    for i in range(n_samples):
        r = regimes[i]
        if r == 0:  # Healthy Nominal Playback (S905Y5 baseline: 480-820 MB free, 38-58C)
            mem_avail[i] = rng.uniform(460, 820)
            mem_psi[i] = rng.uniform(0.0, 0.8)
            pss_slope[i] = rng.uniform(0.0, 2.4)
            cpu_pct[i] = rng.uniform(8.0, 62.0)
            soc_temp[i] = rng.uniform(37.0, 58.0)
            wifi_rssi[i] = rng.uniform(-63.0, -36.0)
            gw_rtt[i] = rng.uniform(2.0, 22.0)
            cdn_ttfb[i] = rng.uniform(22.0, 175.0)
            ttfb_surge[i] = rng.uniform(0.0, 45.0)
            buffer_ms[i] = rng.uniform(11500.0, 50000.0)
            buf_drain[i] = rng.uniform(0.0, 250.0)
            drop_rate[i] = rng.uniform(0.0, 1.2)
            labels[i] = [0.0, 0.0]

        elif r == 1:  # Hard Negative A: Cold Launch / HLS 360p->1080p ABR Ramp (PSS climbs, RAM healthy)
            mem_avail[i] = rng.uniform(500, 780)
            mem_psi[i] = rng.uniform(0.0, 1.4)
            pss_slope[i] = rng.uniform(3.2, 8.8)
            cpu_pct[i] = rng.uniform(38.0, 84.0)
            soc_temp[i] = rng.uniform(42.0, 60.0)
            wifi_rssi[i] = rng.uniform(-58.0, -38.0)
            gw_rtt[i] = rng.uniform(3.0, 20.0)
            cdn_ttfb[i] = rng.uniform(28.0, 150.0)
            ttfb_surge[i] = rng.uniform(0.0, 40.0)
            buffer_ms[i] = rng.uniform(13000.0, 48000.0)
            buf_drain[i] = 0.0
            drop_rate[i] = rng.uniform(0.0, 1.8)
            labels[i] = [0.0, 0.0]

        elif r == 2:  # Hard Negative B: Post-Seek Low Buffer Refilling Fast (do NOT clamp ABR!)
            mem_avail[i] = rng.uniform(470, 790)
            mem_psi[i] = rng.uniform(0.0, 0.9)
            pss_slope[i] = rng.uniform(0.0, 3.0)
            cpu_pct[i] = rng.uniform(22.0, 68.0)
            soc_temp[i] = rng.uniform(40.0, 58.0)
            wifi_rssi[i] = rng.uniform(-60.0, -37.0)
            gw_rtt[i] = rng.uniform(2.0, 24.0)
            cdn_ttfb[i] = rng.uniform(24.0, 130.0)
            ttfb_surge[i] = rng.uniform(0.0, 30.0)
            buffer_ms[i] = rng.uniform(2200.0, 7200.0)  # Low buffer right after seek!
            buf_drain[i] = 0.0                          # Refilling, NOT draining!
            drop_rate[i] = rng.uniform(0.0, 1.5)
            labels[i] = [0.0, 0.0]

        elif r == 3:  # Hard Negative C: Brief UI/GC 1-2 Frame Blip at Normal Temperature
            mem_avail[i] = rng.uniform(440, 750)
            mem_psi[i] = rng.uniform(0.2, 2.0)
            pss_slope[i] = rng.uniform(0.0, 2.8)
            cpu_pct[i] = rng.uniform(30.0, 76.0)
            soc_temp[i] = rng.uniform(44.0, 61.0)
            wifi_rssi[i] = rng.uniform(-62.0, -40.0)
            gw_rtt[i] = rng.uniform(3.0, 25.0)
            cdn_ttfb[i] = rng.uniform(30.0, 180.0)
            buffer_ms[i] = rng.uniform(12000.0, 42000.0)
            drop_rate[i] = rng.uniform(1.0, 3.0)
            labels[i] = [0.0, 0.0]

        elif r == 4:  # Home Wi-Fi RF Interference + Draining Buffer -> [0, 1]
            mem_avail[i] = rng.uniform(460, 770)
            mem_psi[i] = rng.uniform(0.0, 1.0)
            pss_slope[i] = rng.uniform(0.0, 2.4)
            cpu_pct[i] = rng.uniform(14.0, 56.0)
            soc_temp[i] = rng.uniform(40.0, 58.0)
            wifi_rssi[i] = rng.uniform(-89.0, -72.0)
            gw_rtt[i] = rng.uniform(75.0, 220.0)
            cdn_ttfb[i] = rng.uniform(450.0, 960.0)
            ttfb_surge[i] = rng.uniform(160.0, 520.0)
            buffer_ms[i] = rng.uniform(1500.0, 7200.0)
            buf_drain[i] = rng.uniform(750.0, 2300.0)
            drop_rate[i] = rng.uniform(0.0, 2.0)
            labels[i] = [0.0, 1.0]

        elif r == 5:  # WAN CDN / Edge Latency Spike (strong local Wi-Fi, draining buffer) -> [0, 1]
            mem_avail[i] = rng.uniform(460, 780)
            mem_psi[i] = rng.uniform(0.0, 1.0)
            pss_slope[i] = rng.uniform(0.0, 2.4)
            cpu_pct[i] = rng.uniform(14.0, 55.0)
            soc_temp[i] = rng.uniform(40.0, 57.0)
            wifi_rssi[i] = rng.uniform(-59.0, -37.0)
            gw_rtt[i] = rng.uniform(3.0, 24.0)
            cdn_ttfb[i] = rng.uniform(540.0, 1150.0)
            ttfb_surge[i] = rng.uniform(220.0, 640.0)
            buffer_ms[i] = rng.uniform(1400.0, 6800.0)
            buf_drain[i] = rng.uniform(800.0, 2200.0)
            drop_rate[i] = rng.uniform(0.0, 2.0)
            labels[i] = [0.0, 1.0]

        elif r == 6:  # App / Native Memory Leak + Linux PSI Thrash -> [1, 0]
            # Includes OEM pagecache-lie cases where MemAvailable is ~290MB while PSI some avg10 is 12%!
            if rng.random() < 0.7:
                mem_avail[i] = rng.uniform(75.0, 235.0)
                mem_psi[i] = rng.uniform(3.5, 19.0)
            else:
                mem_avail[i] = rng.uniform(235.0, 330.0)
                mem_psi[i] = rng.uniform(9.5, 22.0)
            pss_slope[i] = rng.uniform(8.8, 24.0)
            cpu_pct[i] = rng.uniform(22.0, 70.0)
            soc_temp[i] = rng.uniform(43.0, 61.0)
            wifi_rssi[i] = rng.uniform(-60.0, -39.0)
            gw_rtt[i] = rng.uniform(3.0, 24.0)
            cdn_ttfb[i] = rng.uniform(30.0, 165.0)
            buffer_ms[i] = rng.uniform(13000.0, 48000.0)
            drop_rate[i] = rng.uniform(0.0, 2.2)
            labels[i] = [1.0, 0.0]

        elif r == 7:  # HDMI / HDCP 2.2 Sink Link Drop (Non-Linear Separation: x3=1, dropRate~0) -> [1, 0]
            mem_avail[i] = rng.uniform(470.0, 790.0)
            mem_psi[i] = rng.uniform(0.0, 0.8)
            pss_slope[i] = rng.uniform(0.0, 2.2)
            cpu_pct[i] = rng.uniform(10.0, 46.0)
            soc_temp[i] = rng.uniform(40.0, 56.0)
            hdcp_flt[i] = 1.0
            wifi_rssi[i] = rng.uniform(-60.0, -38.0)
            gw_rtt[i] = rng.uniform(3.0, 22.0)
            cdn_ttfb[i] = rng.uniform(28.0, 155.0)
            buffer_ms[i] = rng.uniform(14000.0, 46000.0)
            drop_rate[i] = rng.uniform(0.0, 1.0)
            labels[i] = [1.0, 0.0]

        elif r == 8:  # Closed-Cabinet SoC Thermal Throttling + Codec2 Frame Drops -> [1, 1]
            mem_avail[i] = rng.uniform(430.0, 740.0)
            mem_psi[i] = rng.uniform(0.0, 1.8)
            pss_slope[i] = rng.uniform(0.0, 3.4)
            cpu_pct[i] = rng.uniform(64.0, 98.0)
            soc_temp[i] = rng.uniform(79.0, 92.0)
            therm_st[i] = rng.choice([3.0, 4.0])
            wifi_rssi[i] = rng.uniform(-61.0, -39.0)
            gw_rtt[i] = rng.uniform(3.0, 24.0)
            cdn_ttfb[i] = rng.uniform(35.0, 210.0)
            buffer_ms[i] = rng.uniform(4500.0, 20000.0)
            drop_rate[i] = rng.uniform(6.5, 19.0)
            labels[i] = [1.0, 1.0]

        else:  # Compound Memory Pressure + Network Stall Trajectory -> [1, 1]
            mem_avail[i] = rng.uniform(85.0, 225.0)
            mem_psi[i] = rng.uniform(5.0, 18.0)
            pss_slope[i] = rng.uniform(9.5, 22.0)
            cpu_pct[i] = rng.uniform(42.0, 88.0)
            soc_temp[i] = rng.uniform(52.0, 74.0)
            wifi_rssi[i] = rng.uniform(-86.0, -70.0)
            gw_rtt[i] = rng.uniform(70.0, 195.0)
            cdn_ttfb[i] = rng.uniform(500.0, 980.0)
            ttfb_surge[i] = rng.uniform(180.0, 480.0)
            buffer_ms[i] = rng.uniform(1400.0, 6200.0)
            buf_drain[i] = rng.uniform(700.0, 2100.0)
            drop_rate[i] = rng.uniform(2.5, 12.0)
            labels[i] = [1.0, 1.0]

    X = normalize_features(
        mem_avail, mem_psi, pss_slope, cpu_pct, soc_temp, therm_st, hdcp_flt,
        wifi_rssi, gw_rtt, cdn_ttfb, ttfb_surge, buffer_ms, buf_drain, drop_rate
    )
    # 5% realistic living-room boundary/sensor noise
    noise_mask = rng.random(n_samples) < 0.05
    X[noise_mask] = np.clip(
        X[noise_mask] + rng.normal(0.0, 0.16, size=X[noise_mask].shape).astype(np.float32),
        0.0, 1.0,
    )
    return X, labels


def sigmoid(z: np.ndarray) -> np.ndarray:
    return 1.0 / (1.0 + np.exp(-np.clip(z, -20.0, 20.0)))


def roc_auc_score_np(y_true: np.ndarray, y_prob: np.ndarray) -> float:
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
    """Bit-exact replica of C++17 Int8TinyMlScorer::evaluate integer NEON pipeline."""
    x_quant = np.round(np.clip(X_float, 0.0, 1.0) * 127.0).astype(np.int32)
    acc1 = x_quant @ kW1.astype(np.int32).T + kB1.astype(np.int32)
    relu1 = np.minimum(127, np.maximum(0, acc1) >> 7).astype(np.int32)
    out_acc = relu1 @ kW2.astype(np.int32).T + kB2.astype(np.int32)
    return sigmoid(out_acc.astype(np.float32) / 8192.0)


def static_threshold_baseline(X_float: np.ndarray) -> np.ndarray:
    """
    Naive single-feature static threshold rules (representing traditional non-ML player/OS checks):
      - Head 0 triggers if memScarcity > 0.55 OR pssSlope > 0.35 (4.2 MB/min) OR platformStress > 0.70
      - Head 1 triggers if bufDepletion > 0.35 (buffer < 7.8s) OR ttfb > 0.65 OR platformStress > 0.70
    Fails on post-seek low buffer refills, cold-launch ABR PSS climbs, and HDCP->ABR cross-bleed!
    """
    h0 = ((X_float[:, 0] > 0.55) | (X_float[:, 1] > 0.35) | (X_float[:, 3] > 0.70)).astype(np.float32)
    h1 = ((X_float[:, 6] > 0.35) | (X_float[:, 5] > 0.65) | (X_float[:, 3] > 0.70)).astype(np.float32)
    return np.stack([h0, h1], axis=1)


def compute_binary_metrics(yt: np.ndarray, yp: np.ndarray) -> dict:
    pred = (yp >= 0.75).astype(np.float32)
    tp = float(np.sum((pred == 1) & (yt == 1)))
    fp = float(np.sum((pred == 1) & (yt == 0)))
    fn = float(np.sum((pred == 0) & (yt == 1)))
    tn = float(np.sum((pred == 0) & (yt == 0)))
    prec = tp / max(1.0, tp + fp)
    rec = tp / max(1.0, tp + fn)
    f1 = 2 * prec * rec / max(1e-6, prec + rec)
    acc = (tp + tn) / len(yt)
    fpr = fp / max(1.0, fp + tn)
    auc = roc_auc_score_np(yt, yp)
    return {
        "roc_auc": round(auc, 5),
        "accuracy_at_075": round(acc, 5),
        "precision_at_075": round(prec, 5),
        "recall_at_075": round(rec, 5),
        "f1_at_075": round(f1, 5),
        "false_positive_rate": round(fpr, 5),
    }


def train_qat_mlp() -> dict:
    X, Y = generate_dynamical_stb_trajectories(n_samples=20000, seed=2026)
    n_train = 16000
    X_train, Y_train = X[:n_train], Y[:n_train]
    X_test, Y_test = X[n_train:], Y[n_train:]

    rng = np.random.default_rng(1337)
    W1 = rng.normal(0.0, 0.35, size=(16, 8)).astype(np.float32)
    b1 = np.full((16,), -0.10, dtype=np.float32)
    W2 = rng.normal(0.0, 0.55, size=(2, 16)).astype(np.float32)
    b2 = np.full((2,), -2.1, dtype=np.float32)

    mW1, vW1 = np.zeros_like(W1), np.zeros_like(W1)
    mb1, vb1 = np.zeros_like(b1), np.zeros_like(b1)
    mW2, vW2 = np.zeros_like(W2), np.zeros_like(W2)
    mb2, vb2 = np.zeros_like(b2), np.zeros_like(b2)

    lr = 0.014
    beta1, beta2, eps = 0.9, 0.999, 1e-8
    batch_size = 256
    epochs = 110
    step = 0
    s_w1 = 128.0
    s_w2 = 8192.0 / 127.0
    loss_history = []

    for epoch in range(1, epochs + 1):
        perm = rng.permutation(n_train)
        epoch_loss = 0.0
        n_batches = 0
        cur_lr = lr * (0.55 if epoch > 80 else 1.0)

        for start in range(0, n_train, batch_size):
            step += 1
            idx = perm[start : start + batch_size]
            xb = X_train[idx]
            yb = Y_train[idx]
            bs = float(len(xb))

            xq = np.round(xb * 127.0) / 127.0
            W1_q = np.clip(np.round(W1 * s_w1), -127.0, 127.0) / s_w1
            b1_q = np.round(b1 * (128.0 * 127.0)) / (128.0 * 127.0)
            W2_q = np.clip(np.round(W2 * s_w2), -127.0, 127.0) / s_w2
            b2_q = np.round(b2 * 8192.0) / 8192.0

            z1 = xq @ W1_q.T + b1_q
            h_raw = np.clip(z1, 0.0, 1.0)
            hq = np.round(h_raw * 127.0) / 127.0
            logits = hq @ W2_q.T + b2_q
            probs = sigmoid(logits)

            loss = -np.mean(yb * np.log(probs + 1e-7) + (1.0 - yb) * np.log(1.0 - probs + 1e-7))
            epoch_loss += float(loss)
            n_batches += 1

            d_logits = (probs - yb) / bs
            dW2 = d_logits.T @ hq
            db2 = np.sum(d_logits, axis=0)

            dh = d_logits @ W2_q
            dz1 = dh * ((z1 > 0.0) & (z1 < 1.0)).astype(np.float32)
            dW1 = dz1.T @ xq
            db1 = np.sum(dz1, axis=0)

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
                param -= cur_lr * m_hat / (np.sqrt(v_hat) + eps)

            W1[:] = np.clip(W1, -127.0 / s_w1, 127.0 / s_w1)
            W2[:] = np.clip(W2, -127.0 / s_w2, 127.0 / s_w2)

        if epoch in (1, 20, 45, 80, epochs):
            loss_history.append({"epoch": epoch, "bce_loss": round(epoch_loss / n_batches, 5)})

    kW1 = np.clip(np.round(W1 * s_w1), -127, 127).astype(np.int8)
    kB1 = np.round(b1 * (128.0 * 127.0)).astype(np.int32)
    kW2 = np.clip(np.round(W2 * s_w2), -127, 127).astype(np.int8)
    kB2 = np.round(b2 * 8192.0).astype(np.int32)

    z1_fp32 = np.clip(X_test @ W1.T + b1, 0.0, 1.0)
    probs_fp32 = sigmoid(z1_fp32 @ W2.T + b2)
    probs_int8 = cpp_int8_forward_batch(X_test, kW1, kB1, kW2, kB2)
    probs_rule = static_threshold_baseline(X_test)

    quant_mae = float(np.mean(np.abs(probs_fp32 - probs_int8)))
    quant_max_err = float(np.max(np.abs(probs_fp32 - probs_int8)))

    metrics = {}
    rule_comparison = {}
    for col, name in [(0, "system_anomaly"), (1, "abr_stall_risk_5s")]:
        metrics[name] = compute_binary_metrics(Y_test[:, col], probs_int8[:, col])
        rule_comparison[name] = compute_binary_metrics(Y_test[:, col], probs_rule[:, col])

    # Verify 6 canonical hardware + non-linear hard-negative probes
    def one_probe(
        mem_av, psi, slope, cpu, temp, th_st, hdcp, rssi, rtt, ttfb, surge, buf, drain, drops
    ):
        return normalize_features(
            np.array([mem_av]), np.array([psi]), np.array([slope]), np.array([cpu]),
            np.array([temp]), np.array([th_st]), np.array([hdcp]), np.array([rssi]),
            np.array([rtt]), np.array([ttfb]), np.array([surge]), np.array([buf]),
            np.array([drain]), np.array([drops]),
        )[0]

    probes_raw = np.array([
        one_probe(675.0, 0.1, 0.4, 30.0, 48.0, 0.0, 0.0, -48.0, 9.0, 44.0, 0.0, 24000.0, 0.0, 0.0),     # Nominal qurra
        one_probe(640.0, 0.2, 1.2, 42.0, 50.0, 0.0, 0.0, -46.0, 10.0, 52.0, 5.0, 3800.0, 0.0, 0.0),     # Post-seek fast refill (Hard Neg!)
        one_probe(650.0, 0.2, 0.5, 36.0, 49.0, 0.0, 0.0, -79.0, 165.0, 740.0, 420.0, 5200.0, 1400.0, 0.5), # Wi-Fi Jitter + Drain
        one_probe(145.0, 9.5, 14.5, 48.0, 52.0, 0.0, 0.0, -48.0, 11.0, 48.0, 0.0, 28000.0, 0.0, 0.5),   # RAM Leak + PSI
        one_probe(660.0, 0.1, 0.2, 24.0, 47.0, 0.0, 1.0, -47.0, 10.0, 45.0, 0.0, 26000.0, 0.0, 0.0),    # HDMI HDCP Fault (Head 0 ONLY!)
        one_probe(620.0, 0.5, 1.0, 82.0, 83.5, 4.0, 0.0, -48.0, 12.0, 85.0, 10.0, 9000.0, 200.0, 11.0), # Thermal 83.5C + Drops (BOTH Heads!)
    ])
    probe_scores = cpp_int8_forward_batch(probes_raw, kW1, kB1, kW2, kB2)
    probe_quants = np.round(np.clip(probes_raw, 0.0, 1.0) * 127.0).astype(int).tolist()
    probe_names = [
        "qurra_nominal",
        "post_seek_fast_refill_hard_neg",
        "wifi_jitter_draining",
        "memory_leak_psi_thrash",
        "hdmi_hdcp_sink_fault",
        "soc_thermal_83c_decode_overload",
    ]
    probe_report = {
        probe_names[i]: {
            "x_quant_int8": probe_quants[i],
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
        "static_rule_baseline_metrics": rule_comparison,
        "probe_verification": probe_report,
    }


def write_cpp_header(res: dict, header_path: Path) -> None:
    kW1, kB1, kW2, kB2 = res["kW1"], res["kB1"], res["kW2"], res["kB2"]
    m_anom = res["test_metrics"]["system_anomaly"]
    m_abr = res["test_metrics"]["abr_stall_risk_5s"]
    r_anom = res["static_rule_baseline_metrics"]["system_anomaly"]
    r_abr = res["static_rule_baseline_metrics"]["abr_stall_risk_5s"]

    lines = [
        "#pragma once",
        "// AUTO-GENERATED by ml-training/train_quantize_qoe_mlp.py (v0.2.0) -- DO NOT EDIT BY HAND.",
        "// QAT Trained (16,000 dynamical trajectories) & Evaluated on 4,000 held-out STB trajectories:",
        f"//   System Anomaly : QAT INT8 F1 = {m_anom['f1_at_075']} (FPR = {m_anom['false_positive_rate']}) vs Static Rule F1 = {r_anom['f1_at_075']} (FPR = {r_anom['false_positive_rate']})",
        f"//   5s ABR Stall   : QAT INT8 F1 = {m_abr['f1_at_075']} (FPR = {m_abr['false_positive_rate']}) vs Static Rule F1 = {r_abr['f1_at_075']} (FPR = {r_abr['false_positive_rate']})",
        f"//   FP32 vs. INT8 Mean Abs Quantization Error = {res['quant_mae']} (Zero C++ std::max overrides)",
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
    write_ota_binary(res, artifacts_dir / "urjatv_qoe_int8_v1.bin")
    write_ota_binary(res, artifacts_dir / "urjatv_qoe_int8_v2.bin")

    report = {
        "version": "0.2.0",
        "architecture": "8 -> 16 (ReLU1, INT8) -> 2 (Sigmoid, INT8) Cross-Layer Temporal MLP",
        "training_method": "Quantization-Aware Training (QAT) with Straight-Through Estimator (Adam, 110 epochs, zero C++ post-hoc overrides)",
        "train_samples": 16000,
        "test_samples": 4000,
        "ota_weight_blob_bytes": 236,
        "fp32_vs_int8_mae": res["quant_mae"],
        "fp32_vs_int8_max_abs_error": res["quant_max_err"],
        "loss_curve": res["loss_history"],
        "held_out_qat_int8_metrics": res["test_metrics"],
        "static_threshold_baseline_metrics": res["static_rule_baseline_metrics"],
        "hardware_probe_verification": res["probe_verification"],
    }
    report_path = artifacts_dir / "training_metrics_report.json"
    report_path.write_text(json.dumps(report, indent=2), encoding="utf-8")
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
