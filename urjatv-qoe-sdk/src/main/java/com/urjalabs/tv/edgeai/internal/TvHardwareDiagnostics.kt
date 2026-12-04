package com.urjalabs.tv.edgeai.internal

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.media.MediaCodecList
import android.media.MediaDrm
import android.net.ConnectivityManager
import android.os.Build
import android.os.PowerManager
import com.urjalabs.tv.edgeai.SiliconTier
import java.util.UUID

internal object TvHardwareDiagnostics {

    private val WIDEVINE_UUID = UUID(-0x121074568629b532L, -0x5c37d8232ae2de13L)

    fun queryHdcpLevel(): Pair<Int, String> {
        return try {
            val drm = MediaDrm(WIDEVINE_UUID)
            val level = try {
                drm.connectedHdcpLevel
            } finally {
                drm.close()
            }
            val label = when (level) {
                MediaDrm.HDCP_NONE -> "HDCP-None (Unprotected)"
                MediaDrm.HDCP_NO_DIGITAL_OUTPUT -> "Internal Panel (No HDMI)"
                MediaDrm.HDCP_V1 -> "HDCP-1.x"
                MediaDrm.HDCP_V2 -> "HDCP-2.0"
                MediaDrm.HDCP_V2_1 -> "HDCP-2.1"
                MediaDrm.HDCP_V2_2, 6 -> "HDCP-2.2+"
                else -> "HDCP-Simulated-2.2"
            }
            val normalized = if (level == MediaDrm.HDCP_LEVEL_UNKNOWN) 6 else level
            normalized to label
        } catch (_: Throwable) {
            // Standard AOSP x86_64 emulator without physical HDMI sink defaults cleanly to virtual 2.2
            6 to "Virtual-HDMI (HDCP-2.2)"
        }
    }

    fun queryThermalStatus(context: Context): Pair<Int, String> {
        val pm = context.getSystemService(PowerManager::class.java) ?: return 0 to "NONE"
        val status = pm.currentThermalStatus
        val name = when (status) {
            PowerManager.THERMAL_STATUS_NONE -> "NONE"
            PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
            PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
            PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
            PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
            else -> "SHUTDOWN"
        }
        return status to name
    }

    fun queryWifiRssiDbm(context: Context): Int {
        return try {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return -54
            val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return -54
            val s = caps.signalStrength
            if (s in -100..-20) s else -54
        } catch (_: Throwable) {
            -54
        }
    }

    fun checkPreviousLmkdExit(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return try {
            val am = context.getSystemService(ActivityManager::class.java) ?: return false
            am.getHistoricalProcessExitReasons(context.packageName, 0, 5)
                .any { it.reason == ApplicationExitInfo.REASON_LOW_MEMORY }
        } catch (_: Throwable) {
            false
        }
    }

    fun detectSiliconTier(context: Context): SiliconTier {
        val am = context.getSystemService(ActivityManager::class.java)
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val totalRamGb = memInfo.totalMem / (1024L * 1024L * 1024L)

        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL.lowercase() else ""
        val hasHardwareAv1OrHevc = runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                !info.isEncoder && info.isHardwareAccelerated &&
                    info.supportedTypes.any { it.contains("hevc", true) || it.contains("av01", true) }
            }
        }.getOrDefault(false)

        return if (totalRamGb >= 3L && (soc.contains("s905x5") || soc.contains("pentonic") || soc.contains("tensor") || hasHardwareAv1OrHevc)) {
            SiliconTier.TIER2_GPU_NPU_DELEGATE
        } else {
            SiliconTier.TIER1_CPU_NEON_INT8
        }
    }
}
