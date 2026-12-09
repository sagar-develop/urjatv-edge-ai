#include "urjatv/SharedRingBuffer.h"
#include "urjatv/UrjaCoreEngine.h"

#include <android/binder_ibinder.h>
#include <android/binder_parcel.h>
#include <android/binder_status.h>
#include <android/log.h>
#include <android/sharedmem.h>
#include <dlfcn.h>
#include <jni.h>
#include <sys/mman.h>
#include <unistd.h>

#include <mutex>
#include <string>

#define LOG_TAG "UrjaJniBridge"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define ALOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace {

struct WriterContext {
    int shmFd = -1;
    urjatv::SharedRingRegion* ring = nullptr;
    urjatv::LinuxKernelSampler sampler;
    urjatv::Int8TinyMlScorer scorer;
    std::mutex mtx;
};

struct VendorHalClient {
    AIBinder* binder = nullptr;
    AIBinder_Class* clazz = nullptr;
    int32_t daemonPid = 0;
    std::mutex mtx;
};

WriterContext gWriter;
VendorHalClient gVendorHal;

constexpr const char* kVendorHalDescriptor = "vendor.urjalabs.tv.telemetry.ITvTelemetry";
constexpr const char* kVendorHalInstance = "vendor.urjalabs.tv.telemetry.ITvTelemetry/default";

constexpr transaction_code_t kTxnGetSharedRingBufferFd = FIRST_CALL_TRANSACTION + 0;
constexpr transaction_code_t kTxnSetFaultSimulationMask = FIRST_CALL_TRANSACTION + 2;
constexpr transaction_code_t kTxnGetDaemonPid = FIRST_CALL_TRANSACTION + 3;
constexpr transaction_code_t kTxnPushPlayerMetrics = FIRST_CALL_TRANSACTION + 4;

void* halClassOnCreate(void*) { return nullptr; }
void halClassOnDestroy(void*) {}
binder_status_t halClassOnTransact(AIBinder*, transaction_code_t, const AParcel*, AParcel*) {
    return STATUS_UNKNOWN_TRANSACTION;
}

using CheckServiceFn = AIBinder* (*)(const char*);

// Auto-discovers AOSP /vendor/bin/hw/urjatvd via libbinder_ndk AServiceManager_checkService.
// Returns duplicated read-only ashmem FD (>= 0) when OEM HAL is active, or -1 to trigger :urjatvd fallback.
jint nativeTryConnectVendorHal(JNIEnv* env, jclass, jintArray outDaemonPid) {
    std::lock_guard<std::mutex> lock(gVendorHal.mtx);

    void* lib = dlopen("libbinder_ndk.so", RTLD_NOW | RTLD_LOCAL);
    if (!lib) return -1;
    auto checkService = reinterpret_cast<CheckServiceFn>(dlsym(lib, "AServiceManager_checkService"));
    if (!checkService) return -1;

    if (!gVendorHal.clazz) {
        gVendorHal.clazz = AIBinder_Class_define(
            kVendorHalDescriptor, halClassOnCreate, halClassOnDestroy, halClassOnTransact);
    }
    if (!gVendorHal.clazz) return -1;

    if (gVendorHal.binder) {
        AIBinder_decStrong(gVendorHal.binder);
        gVendorHal.binder = nullptr;
    }

    AIBinder* binder = checkService(kVendorHalInstance);
    if (!binder) {
        return -1; // Retail non-OEM TV — caller falls back cleanly to :urjatvd
    }
    if (!AIBinder_associateClass(binder, gVendorHal.clazz)) {
        ALOGW("Failed to associate %s class on vendor binder", kVendorHalDescriptor);
        AIBinder_decStrong(binder);
        return -1;
    }

    // 1. Query OEM HAL Daemon PID
    int32_t halPid = 0;
    {
        AParcel* in = nullptr;
        AParcel* out = nullptr;
        AStatus* status = nullptr;
        if (AIBinder_prepareTransaction(binder, &in) == STATUS_OK &&
            AIBinder_transact(binder, kTxnGetDaemonPid, &in, &out, 0) == STATUS_OK &&
            AParcel_readStatusHeader(out, &status) == STATUS_OK &&
            AStatus_isOk(status)) {
            AParcel_readInt32(out, &halPid);
        }
        if (status) AStatus_delete(status);
        if (out) AParcel_delete(out);
    }

    // 2. Obtain duplicated read-only zero-copy ashmem ring FD from /vendor/bin/hw/urjatvd
    int ringFd = -1;
    {
        AParcel* in = nullptr;
        AParcel* out = nullptr;
        AStatus* status = nullptr;
        if (AIBinder_prepareTransaction(binder, &in) == STATUS_OK &&
            AIBinder_transact(binder, kTxnGetSharedRingBufferFd, &in, &out, 0) == STATUS_OK &&
            AParcel_readStatusHeader(out, &status) == STATUS_OK &&
            AStatus_isOk(status)) {
            AParcel_readParcelFileDescriptor(out, &ringFd);
        }
        if (status) AStatus_delete(status);
        if (out) AParcel_delete(out);
    }

    if (ringFd < 0) {
        AIBinder_decStrong(binder);
        return -1;
    }

    gVendorHal.binder = binder;
    gVendorHal.daemonPid = halPid;
    if (outDaemonPid && env->GetArrayLength(outDaemonPid) >= 1) {
        jint jpid = halPid;
        env->SetIntArrayRegion(outDaemonPid, 0, 1, &jpid);
    }
    ALOGI("Connected directly to OEM /vendor HAL %s (Daemon PID=%d, ashmem fd=%d)",
          kVendorHalInstance, halPid, ringFd);
    return ringFd;
}

void nativeVendorHalSetFaultMask(JNIEnv*, jclass, jint mask) {
    std::lock_guard<std::mutex> lock(gVendorHal.mtx);
    if (!gVendorHal.binder) return;
    AParcel* in = nullptr;
    AParcel* out = nullptr;
    AStatus* status = nullptr;
    if (AIBinder_prepareTransaction(gVendorHal.binder, &in) == STATUS_OK) {
        AParcel_writeInt32(in, mask);
        if (AIBinder_transact(gVendorHal.binder, kTxnSetFaultSimulationMask, &in, &out, 0) == STATUS_OK) {
            AParcel_readStatusHeader(out, &status);
        }
    }
    if (status) AStatus_delete(status);
    if (out) AParcel_delete(out);
}

void nativeVendorHalPushMetrics(JNIEnv*, jclass,
                                jint wifiRssiDbm, jint gatewayRttMs, jint cdnTtfbMs,
                                jint bufferMs, jint droppedFrames, jint hdcpLevel, jint thermalStatus) {
    std::lock_guard<std::mutex> lock(gVendorHal.mtx);
    if (!gVendorHal.binder) return;
    AParcel* in = nullptr;
    AParcel* out = nullptr;
    AStatus* status = nullptr;
    if (AIBinder_prepareTransaction(gVendorHal.binder, &in) == STATUS_OK) {
        AParcel_writeInt32(in, wifiRssiDbm);
        AParcel_writeInt32(in, gatewayRttMs);
        AParcel_writeInt32(in, cdnTtfbMs);
        AParcel_writeInt32(in, bufferMs);
        AParcel_writeInt32(in, droppedFrames);
        AParcel_writeInt32(in, hdcpLevel);
        AParcel_writeInt32(in, thermalStatus);
        if (AIBinder_transact(gVendorHal.binder, kTxnPushPlayerMetrics, &in, &out, 0) == STATUS_OK) {
            AParcel_readStatusHeader(out, &status);
        }
    }
    if (status) AStatus_delete(status);
    if (out) AParcel_delete(out);
}

jint nativeCreateSharedRingFd(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(gWriter.mtx);
    if (gWriter.shmFd >= 0 && gWriter.ring != nullptr) {
        return dup(gWriter.shmFd);
    }
    int fd = ASharedMemory_create("urjatv_telemetry_ring", sizeof(urjatv::SharedRingRegion));
    if (fd < 0) return -1;

    void* addr = mmap(nullptr, sizeof(urjatv::SharedRingRegion),
                      PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (addr == MAP_FAILED) {
        close(fd);
        return -1;
    }
    gWriter.shmFd = fd;
    gWriter.ring = reinterpret_cast<urjatv::SharedRingRegion*>(addr);
    urjatv::initSharedRingRegion(gWriter.ring);
    // Lock remote duplicated FDs to PROT_READ while keeping writer's existing RW mapping alive!
    ASharedMemory_setProt(fd, PROT_READ);
    ALOGI("Initialized zero-copy ashmem SeqLock ring (fd=%d, pid=%d, bytes=%zu)",
          fd, getpid(), sizeof(urjatv::SharedRingRegion));
    return dup(fd);
}

void nativeSampleAndScoreTick(JNIEnv*, jclass,
                              jint wifiRssiDbm, jint gatewayRttMs, jint cdnTtfbMs,
                              jint bufferMs, jint droppedFrames, jint hdcpLevel, jint thermalStatus) {
    std::lock_guard<std::mutex> lock(gWriter.mtx);
    if (!gWriter.ring) return;

    urjatv::TelemetrySample s{};
    gWriter.sampler.sampleKernelMetrics(s);
    s.wifiRssiDbm = wifiRssiDbm;
    s.gatewayRttMs = gatewayRttMs;
    s.cdnTtfbMs = cdnTtfbMs;
    s.bufferDurationMs = bufferMs;
    s.droppedVideoFrames = droppedFrames;
    s.hdcpConnectedLevel = hdcpLevel;
    s.thermalStatus = thermalStatus;
    if (thermalStatus >= 3 && s.socTempCelsius < 75.0f) {
        s.socTempCelsius = 79.5f;
    }

    int32_t mask = gWriter.ring->header.faultMask.load(std::memory_order_acquire);
    gWriter.scorer.evaluate(s, mask);
    urjatv::writeSampleSeqLock(gWriter.ring, s);
}

void nativeSetFaultMask(JNIEnv*, jclass, jint mask) {
    std::lock_guard<std::mutex> lock(gWriter.mtx);
    if (gWriter.ring) {
        gWriter.ring->header.faultMask.store(mask, std::memory_order_release);
    }
}

jboolean nativeLoadCustomWeights(JNIEnv* env, jclass, jbyteArray jBlob) {
    if (!jBlob) return JNI_FALSE;
    const jsize len = env->GetArrayLength(jBlob);
    std::vector<uint8_t> buf(static_cast<size_t>(len));
    env->GetByteArrayRegion(jBlob, 0, len, reinterpret_cast<jbyte*>(buf.data()));
    std::lock_guard<std::mutex> lock(gWriter.mtx);
    return gWriter.scorer.loadWeightsBlob(buf.data(), buf.size()) ? JNI_TRUE : JNI_FALSE;
}

jlong nativeMapReadOnlyRing(JNIEnv*, jclass, jint fd) {
    if (fd < 0) return 0;
    void* addr = mmap(nullptr, sizeof(urjatv::SharedRingRegion), PROT_READ, MAP_SHARED, fd, 0);
    if (addr == MAP_FAILED) return 0;
    return reinterpret_cast<jlong>(addr);
}

void nativeUnmapRing(JNIEnv*, jclass, jlong handle) {
    if (handle != 0) {
        munmap(reinterpret_cast<void*>(handle), sizeof(urjatv::SharedRingRegion));
    }
}

jboolean nativeReadSeqLockSnapshot(JNIEnv* env, jclass, jlong handle, jfloatArray outFloats, jlongArray outLongs) {
    if (handle == 0 || !outFloats || !outLongs) return JNI_FALSE;
    const auto* ring = reinterpret_cast<const urjatv::SharedRingRegion*>(handle);
    urjatv::TelemetrySample s{};
    uint64_t seq = 0;
    if (!urjatv::readLatestSampleSeqLock(ring, &s, &seq)) {
        return JNI_FALSE;
    }

    jfloat fBuf[6] = {
        s.pssSlopeMbPerMin,
        s.cpuUsagePct,
        s.socTempCelsius,
        s.anomalyScore,
        s.abrStallRisk5s,
        s.memoryPsiAvg10
    };
    jlong lBuf[15] = {
        static_cast<jlong>(seq),
        s.monotonicTimeMs,
        s.collectorPid,
        s.foregroundPid,
        s.memAvailableMb,
        s.memTotalMb,
        s.appPssMb,
        s.thermalStatus,
        s.wifiRssiDbm,
        s.gatewayRttMs,
        s.cdnTtfbMs,
        s.bufferDurationMs,
        s.droppedVideoFrames,
        s.hdcpConnectedLevel,
        (static_cast<jlong>(s.rootCauseCode) << 32) | (static_cast<uint32_t>(s.inferenceLatencyUs) & 0xFFFF) |
            (static_cast<jlong>(s.suppressedCount & 0xFFFF) << 16)
    };
    env->SetFloatArrayRegion(outFloats, 0, 6, fBuf);
    env->SetLongArrayRegion(outLongs, 0, 15, lBuf);
    return JNI_TRUE;
}

jbyteArray nativeEncodeOtlpProtobuf(JNIEnv* env, jclass, jlong handle, jstring jDeviceId) {
    if (handle == 0 || !jDeviceId) return nullptr;
    const auto* ring = reinterpret_cast<const urjatv::SharedRingRegion*>(handle);
    urjatv::TelemetrySample s{};
    if (!urjatv::readLatestSampleSeqLock(ring, &s, nullptr)) return nullptr;

    const char* cDev = env->GetStringUTFChars(jDeviceId, nullptr);
    std::string deviceId(cDev ? cDev : "STB-UNKNOWN");
    if (cDev) env->ReleaseStringUTFChars(jDeviceId, cDev);

    std::vector<uint8_t> proto = urjatv::OtlpWireEncoder::encodeMetricsProtobuf(deviceId, s);
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(proto.size()));
    if (arr && !proto.empty()) {
        env->SetByteArrayRegion(arr, 0, static_cast<jsize>(proto.size()),
                                reinterpret_cast<const jbyte*>(proto.data()));
    }
    return arr;
}

jstring nativeEncodeOtlpJson(JNIEnv* env, jclass, jlong handle, jstring jDeviceId) {
    if (handle == 0 || !jDeviceId) return env->NewStringUTF("{}");
    const auto* ring = reinterpret_cast<const urjatv::SharedRingRegion*>(handle);
    urjatv::TelemetrySample s{};
    if (!urjatv::readLatestSampleSeqLock(ring, &s, nullptr)) return env->NewStringUTF("{}");

    const char* cDev = env->GetStringUTFChars(jDeviceId, nullptr);
    std::string deviceId(cDev ? cDev : "STB-UNKNOWN");
    if (cDev) env->ReleaseStringUTFChars(jDeviceId, cDev);

    std::string json = urjatv::OtlpWireEncoder::encodeDiagnosticJson(deviceId, s);
    return env->NewStringUTF(json.c_str());
}

static const JNINativeMethod kMethods[] = {
    {"nativeTryConnectVendorHal", "([I)I", reinterpret_cast<void*>(nativeTryConnectVendorHal)},
    {"nativeVendorHalSetFaultMask", "(I)V", reinterpret_cast<void*>(nativeVendorHalSetFaultMask)},
    {"nativeVendorHalPushMetrics", "(IIIIIII)V", reinterpret_cast<void*>(nativeVendorHalPushMetrics)},
    {"nativeCreateSharedRingFd", "()I", reinterpret_cast<void*>(nativeCreateSharedRingFd)},
    {"nativeSampleAndScoreTick", "(IIIIIII)V", reinterpret_cast<void*>(nativeSampleAndScoreTick)},
    {"nativeSetFaultMask", "(I)V", reinterpret_cast<void*>(nativeSetFaultMask)},
    {"nativeLoadCustomWeights", "([B)Z", reinterpret_cast<void*>(nativeLoadCustomWeights)},
    {"nativeMapReadOnlyRing", "(I)J", reinterpret_cast<void*>(nativeMapReadOnlyRing)},
    {"nativeUnmapRing", "(J)V", reinterpret_cast<void*>(nativeUnmapRing)},
    {"nativeReadSeqLockSnapshot", "(J[F[J)Z", reinterpret_cast<void*>(nativeReadSeqLockSnapshot)},
    {"nativeEncodeOtlpProtobuf", "(JLjava/lang/String;)[B", reinterpret_cast<void*>(nativeEncodeOtlpProtobuf)},
    {"nativeEncodeOtlpJson", "(JLjava/lang/String;)Ljava/lang/String;", reinterpret_cast<void*>(nativeEncodeOtlpJson)},
};

} // namespace

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK || !env) {
        return JNI_ERR;
    }
    jclass cls = env->FindClass("com/urjalabs/tv/edgeai/internal/UrjaNativeBridge");
    if (!cls) return JNI_ERR;
    if (env->RegisterNatives(cls, kMethods, sizeof(kMethods) / sizeof(kMethods[0])) != JNI_OK) {
        return JNI_ERR;
    }
    ALOGI("JNI_OnLoad RegisterNatives succeeded (%zu methods)", sizeof(kMethods) / sizeof(kMethods[0]));
    return JNI_VERSION_1_6;
}
