package vendor.urjalabs.tv.telemetry;

import vendor.urjalabs.tv.telemetry.ITvAnomalyListener;

@VintfStability
interface ITvTelemetry {
    /** Returns a duplicated zero-copy ashmem FD mapped to SharedRingRegion (60-slot SeqLock ring). */
    ParcelFileDescriptor getSharedRingBufferFd();

    /** Registers a non-blocking oneway callback notified only when anomalyScore >= 0.75. */
    void registerAnomalyListener(in ITvAnomalyListener listener);

    /** Sets live fault-injection bitmask (0 = normal, 1 = wifi, 2 = leak, 4 = hdcp, 8 = thermal). */
    void setFaultSimulationMask(int mask);

    /** Returns the Linux PID of /vendor/bin/hw/urjatvd for diagnostics verification. */
    int getDaemonPid();

    /** Optional live player pipeline context (ExoPlayer/Media3 buffer, TTFB, drops, HDCP, Wi-Fi). */
    void pushPlayerContextMetrics(int wifiRssiDbm, int gatewayRttMs, int cdnTtfbMs, int bufferMs, int droppedFrames, int hdcpLevel, int thermalStatus);
}
