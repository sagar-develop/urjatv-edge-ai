package com.urjalabs.tv.edgeai.internal

internal object UrjaNativeBridge {
    init {
        System.loadLibrary("urjatv_jni")
    }

    @JvmStatic external fun nativeTryConnectVendorHal(outDaemonPid: IntArray): Int
    @JvmStatic external fun nativeVendorHalSetFaultMask(mask: Int)
    @JvmStatic external fun nativeVendorHalPushMetrics(
        wifiRssiDbm: Int,
        gatewayRttMs: Int,
        cdnTtfbMs: Int,
        bufferMs: Int,
        droppedFrames: Int,
        hdcpLevel: Int,
        thermalStatus: Int
    )
    @JvmStatic external fun nativeCreateSharedRingFd(): Int
    @JvmStatic external fun nativeSampleAndScoreTick(
        wifiRssiDbm: Int,
        gatewayRttMs: Int,
        cdnTtfbMs: Int,
        bufferMs: Int,
        droppedFrames: Int,
        hdcpLevel: Int,
        thermalStatus: Int
    )
    @JvmStatic external fun nativeSetFaultMask(mask: Int)
    @JvmStatic external fun nativeLoadCustomWeights(weightsBlob: ByteArray): Boolean
    @JvmStatic external fun nativeMapReadOnlyRing(fd: Int): Long
    @JvmStatic external fun nativeUnmapRing(handle: Long)
    @JvmStatic external fun nativeReadSeqLockSnapshot(handle: Long, outFloats: FloatArray, outLongs: LongArray): Boolean
    @JvmStatic external fun nativeEncodeOtlpProtobuf(handle: Long, deviceId: String): ByteArray?
    @JvmStatic external fun nativeEncodeOtlpJson(handle: Long, deviceId: String): String
}
