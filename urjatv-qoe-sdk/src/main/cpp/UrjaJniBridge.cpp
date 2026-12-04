#include "urjatv/SharedRingBuffer.h"
#include "urjatv/UrjaCoreEngine.h"

#include <android/log.h>
#include <android/sharedmem.h>
#include <jni.h>
#include <sys/mman.h>
#include <unistd.h>

#include <mutex>
#include <string>

#define LOG_TAG "UrjaJniBridge"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

namespace {

struct WriterContext {
    int shmFd = -1;
    urjatv::SharedRingRegion* ring = nullptr;
    urjatv::LinuxKernelSampler sampler;
    urjatv::Int8TinyMlScorer scorer;
    std::mutex mtx;
};

WriterContext gWriter;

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

    jfloat fBuf[5] = {
        s.pssSlopeMbPerMin,
        s.cpuUsagePct,
        s.socTempCelsius,
        s.anomalyScore,
        s.abrStallRisk5s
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
    env->SetFloatArrayRegion(outFloats, 0, 5, fBuf);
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
    {"nativeCreateSharedRingFd", "()I", reinterpret_cast<void*>(nativeCreateSharedRingFd)},
    {"nativeSampleAndScoreTick", "(IIIIIII)V", reinterpret_cast<void*>(nativeSampleAndScoreTick)},
    {"nativeSetFaultMask", "(I)V", reinterpret_cast<void*>(nativeSetFaultMask)},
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
