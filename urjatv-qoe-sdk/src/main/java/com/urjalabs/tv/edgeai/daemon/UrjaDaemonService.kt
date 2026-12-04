package com.urjalabs.tv.edgeai.daemon

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import com.urjalabs.tv.edgeai.internal.UrjaNativeBridge
import com.urjalabs.tv.edgeai.ipc.IUrjaTelemetryDaemon
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Out-of-process collector service (`android:process=":urjatvd"`).
 * Mirrors `/vendor/bin/hw/urjatvd` on stock non-AOSP TV devices so zero-copy ashmem (`mmap` + SeqLock)
 * and crash isolation operate across two genuinely separate Linux PIDs.
 */
class UrjaDaemonService : Service() {

    private var scheduler: ScheduledExecutorService? = null
    private val wifiRssi = AtomicInteger(-52)
    private val gatewayRtt = AtomicInteger(5)
    private val cdnTtfb = AtomicInteger(38)
    private val bufferMs = AtomicInteger(12000)
    private val droppedFrames = AtomicInteger(0)
    private val hdcpLevel = AtomicInteger(6) // HDCP_V2_2
    private val thermalStatus = AtomicInteger(0)

    private val binder = object : IUrjaTelemetryDaemon.Stub() {
        override fun getSharedRingBufferFd(): ParcelFileDescriptor? {
            val dupFd = UrjaNativeBridge.nativeCreateSharedRingFd()
            return if (dupFd >= 0) ParcelFileDescriptor.adoptFd(dupFd) else null
        }

        override fun getDaemonPid(): Int = Process.myPid()

        override fun setFaultMask(mask: Int) {
            UrjaNativeBridge.nativeSetFaultMask(mask)
        }

        override fun pushAppContextMetrics(
            wifiRssiDbm: Int,
            gatewayRttMs: Int,
            cdnTtfbMs: Int,
            bufMs: Int,
            drops: Int,
            hdcp: Int,
            thermal: Int
        ) {
            wifiRssi.set(wifiRssiDbm)
            gatewayRtt.set(gatewayRttMs)
            cdnTtfb.set(cdnTtfbMs)
            bufferMs.set(bufMs)
            droppedFrames.set(drops)
            hdcpLevel.set(hdcp)
            thermalStatus.set(thermal)
        }
    }

    override fun onCreate() {
        super.onCreate()
        // Ensure ashmem ring region is allocated before any client maps it
        val initDupFd = UrjaNativeBridge.nativeCreateSharedRingFd()
        if (initDupFd >= 0) {
            ParcelFileDescriptor.adoptFd(initDupFd).close()
        }

        scheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "urjatvd-1hz-sampler").apply {
                priority = Thread.MIN_PRIORITY + 2
                isDaemon = true
            }
        }.also { exec ->
            exec.scheduleAtFixedRate({
                UrjaNativeBridge.nativeSampleAndScoreTick(
                    wifiRssi.get(),
                    gatewayRtt.get(),
                    cdnTtfb.get(),
                    bufferMs.get(),
                    droppedFrames.get(),
                    hdcpLevel.get(),
                    thermalStatus.get()
                )
            }, 0L, 1000L, TimeUnit.MILLISECONDS)
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        scheduler?.shutdownNow()
        super.onDestroy()
    }
}
