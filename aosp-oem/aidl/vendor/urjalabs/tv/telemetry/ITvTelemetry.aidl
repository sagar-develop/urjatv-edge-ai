package vendor.urjalabs.tv.telemetry;

import android.os.ParcelFileDescriptor;
import vendor.urjalabs.tv.telemetry.ITvAnomalyListener;

@VintfStability
interface ITvTelemetry {
    /** Returns a duplicated zero-copy ashmem FD mapped to SharedRingRegion (60-slot SeqLock ring). */
    ParcelFileDescriptor getSharedRingBufferFd();

    /** Registers a non-blocking oneway callback notified only when anomalyScore >= 0.75. */
    void registerAnomalyListener(in ITvAnomalyListener listener);

    /** Sets live fault-injection bitmask (0 = normal, 1 = wifi, 2 = leak, 4 = hdcp, 8 = thermal). */
    void setFaultSimulationMask(int mask);
}
