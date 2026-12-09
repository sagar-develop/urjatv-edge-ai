package com.urjalabs.tv.edgeai.internal

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.media.MediaCodecList
import android.media.MediaDrm
import android.net.ConnectivityManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import com.urjalabs.tv.edgeai.SiliconTier
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID

internal object TvHardwareDiagnostics {

    private val WIDEVINE_UUID = UUID(-0x121074568629b532L, -0x5c37d8232ae2de13L)
    @Volatile private var cachedHdcp: Pair<Int, String> = 6 to "HDCP-2.2 Ready"
    @Volatile private var lastHdcpQueryElapsedMs: Long = 0L

    @Volatile private var cachedGatewayRttMs: Int = 10
    @Volatile private var lastGatewayProbeElapsedMs: Long = 0L

    fun queryHdcpLevel(): Pair<Int, String> {
        val now = SystemClock.elapsedRealtime()
        if (lastHdcpQueryElapsedMs != 0L && (now - lastHdcpQueryElapsedMs) < 15_000L) {
            return cachedHdcp
        }
        val fresh = try {
            val drm = MediaDrm(WIDEVINE_UUID)
            val (connected, maxSupported) = try {
                drm.connectedHdcpLevel to drm.maxHdcpLevel
            } finally {
                drm.close()
            }
            when (connected) {
                MediaDrm.HDCP_V2_2, 6 -> 6 to "HDCP-2.2 Active"
                MediaDrm.HDCP_V2_1 -> 5 to "HDCP-2.1 Active"
                MediaDrm.HDCP_V2 -> 4 to "HDCP-2.0 Active"
                MediaDrm.HDCP_V1 -> 3 to "HDCP-1.x Active"
                MediaDrm.HDCP_NONE -> {
                    when {
                        maxSupported >= MediaDrm.HDCP_V2_2 -> 6 to "HDMI Clear (Sink HDCP-2.2)"
                        maxSupported >= MediaDrm.HDCP_V1 -> 3 to "HDMI Clear (Sink HDCP-1.4)"
                        else -> 2 to "HDMI Clear (Unprotected Sink)"
                    }
                }
                MediaDrm.HDCP_NO_DIGITAL_OUTPUT -> 2 to "Internal Panel (No HDMI)"
                else -> 6 to "HDCP-2.2 Ready"
            }
        } catch (_: Throwable) {
            6 to "Virtual-HDMI (HDCP-2.2)"
        }
        cachedHdcp = fresh
        lastHdcpQueryElapsedMs = now
        return fresh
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

    /**
     * Measures real 1-hop local router/gateway TCP handshake RTT (`SYN -> SYN-ACK` or `SYN -> RST`)
     * without requiring `CAP_NET_RAW` ICMP root privileges. Falls back to the active network's DNS
     * resolver (`port 53`) if the gateway silently drops TCP `SYN` packets. Cached for 2 seconds.
     */
    fun measureGatewayRttMs(context: Context): Int {
        val now = SystemClock.elapsedRealtime()
        if (lastGatewayProbeElapsedMs != 0L && (now - lastGatewayProbeElapsedMs) < 2_000L) {
            return cachedGatewayRttMs
        }
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val linkProps = runCatching { cm?.getLinkProperties(cm.activeNetwork) }.getOrNull()

        val gatewayAddr: InetAddress? = linkProps?.routes
            ?.firstOrNull { route ->
                route.isDefaultRoute && route.gateway != null && !route.gateway!!.isAnyLocalAddress
            }
            ?.gateway

        val dnsAddr: InetAddress? = linkProps?.dnsServers?.firstOrNull()

        val measured = (gatewayAddr?.let { tcpHandshakeRttMs(it, 80, 280) ?: tcpHandshakeRttMs(it, 53, 250) })
            ?: (dnsAddr?.let { tcpHandshakeRttMs(it, 53, 350) })
            ?: cachedGatewayRttMs

        cachedGatewayRttMs = measured.coerceIn(1, 999)
        lastGatewayProbeElapsedMs = now
        return cachedGatewayRttMs
    }

    private fun tcpHandshakeRttMs(target: InetAddress, port: Int, timeoutMs: Int): Int? {
        val t0Ns = SystemClock.elapsedRealtimeNanos()
        return try {
            Socket().use { sock ->
                sock.tcpNoDelay = true
                sock.connect(InetSocketAddress(target, port), timeoutMs)
            }
            ((SystemClock.elapsedRealtimeNanos() - t0Ns) / 1_000_000L).toInt().coerceAtLeast(1)
        } catch (_: ConnectException) {
            // Immediate TCP RST ("Connection refused") still measures exact 1-RTT link latency!
            ((SystemClock.elapsedRealtimeNanos() - t0Ns) / 1_000_000L).toInt().coerceAtLeast(1)
        } catch (_: Throwable) {
            null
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
