package com.urjalabs.tv.edgeai.ipc;

import android.os.ParcelFileDescriptor;

interface IUrjaTelemetryDaemon {
    ParcelFileDescriptor getSharedRingBufferFd();
    int getDaemonPid();
    void setFaultMask(int mask);
    void pushAppContextMetrics(int wifiRssiDbm, int gatewayRttMs, int cdnTtfbMs, int bufferMs, int droppedFrames, int hdcpLevel, int thermalStatus);
}
