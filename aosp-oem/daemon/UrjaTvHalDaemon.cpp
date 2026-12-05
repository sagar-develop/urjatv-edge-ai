#include "urjatv/SharedRingBuffer.h"
#include "urjatv/UrjaCoreEngine.h"

#include <aidl/vendor/urjalabs/tv/telemetry/BnTvTelemetry.h>
#include <android/binder_manager.h>
#include <android/binder_process.h>
#include <android/log.h>
#include <fcntl.h>
#include <linux/ashmem.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <thread>
#include <vector>

#define LOG_TAG "UrjaTvHalDaemon"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define ALOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace aidl::vendor::urjalabs::tv::telemetry {

namespace {
// Treble-clean shared memory allocation using /dev/ashmem ioctls (libc.so LL-NDK only;
// avoids app-only libandroid.so which is blocked inside Android's [vendor] linker namespace).
int createVendorReadLockedRegion(const char* name, size_t sizeBytes, void** outRwMapping) {
    *outRwMapping = nullptr;
    int fd = open("/dev/ashmem", O_RDWR | O_CLOEXEC);
    if (fd >= 0) {
        char nameBuf[ASHMEM_NAME_LEN] = {0};
        std::snprintf(nameBuf, sizeof(nameBuf), "%s", name);
        ioctl(fd, ASHMEM_SET_NAME, nameBuf);
        if (ioctl(fd, ASHMEM_SET_SIZE, sizeBytes) == 0) {
            void* addr = mmap(nullptr, sizeBytes, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
            if (addr != MAP_FAILED) {
                // Lock future remote client mmap() calls to PROT_READ while preserving daemon RW view!
                ioctl(fd, ASHMEM_SET_PROT_MASK, PROT_READ);
                *outRwMapping = addr;
                return fd;
            }
        }
        close(fd);
    }

#ifdef __NR_memfd_create
    // Fallback for pure memfd kernels without /dev/ashmem
    fd = static_cast<int>(syscall(__NR_memfd_create, name, 0x0001U /* MFD_CLOEXEC */));
    if (fd >= 0) {
        if (ftruncate(fd, static_cast<off_t>(sizeBytes)) == 0) {
            void* addr = mmap(nullptr, sizeBytes, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
            if (addr != MAP_FAILED) {
                *outRwMapping = addr;
                return fd;
            }
        }
        close(fd);
    }
#endif
    return -1;
}
} // namespace

class TvTelemetryHalService : public BnTvTelemetry {
public:
    TvTelemetryHalService() {
        void* addr = nullptr;
        shmFd_ = createVendorReadLockedRegion(
            "urjatv_telemetry_ring", sizeof(urjatv::SharedRingRegion), &addr);
        if (shmFd_ >= 0 && addr != nullptr) {
            ring_ = reinterpret_cast<urjatv::SharedRingRegion*>(addr);
            urjatv::initSharedRingRegion(ring_);
            ALOGI("Allocated Treble /vendor ashmem ring (fd=%d, bytes=%zu, pid=%d)",
                  shmFd_, sizeof(urjatv::SharedRingRegion), getpid());
        } else {
            ALOGE("Failed to allocate shared ring region in /vendor daemon!");
        }
        worker_ = std::thread([this]() { collectorLoop(); });
    }

    ~TvTelemetryHalService() override {
        running_.store(false);
        if (worker_.joinable()) worker_.join();
        if (ring_) munmap(ring_, sizeof(urjatv::SharedRingRegion));
        if (shmFd_ >= 0) close(shmFd_);
    }

    ndk::ScopedAStatus getSharedRingBufferFd(::ndk::ScopedFileDescriptor* _aidl_return) override {
        if (shmFd_ < 0) {
            return ndk::ScopedAStatus::fromServiceSpecificError(-1);
        }
        int dupFd = fcntl(shmFd_, F_DUPFD_CLOEXEC, 0);
        if (dupFd < 0) {
            return ndk::ScopedAStatus::fromServiceSpecificError(-2);
        }
        *_aidl_return = ::ndk::ScopedFileDescriptor(dupFd);
        return ndk::ScopedAStatus::ok();
    }

    ndk::ScopedAStatus registerAnomalyListener(
            const std::shared_ptr<ITvAnomalyListener>& listener) override {
        if (!listener) return ndk::ScopedAStatus::fromExceptionCode(EX_ILLEGAL_ARGUMENT);
        std::lock_guard<std::mutex> lock(listenerMutex_);
        listeners_.push_back(listener);
        return ndk::ScopedAStatus::ok();
    }

    ndk::ScopedAStatus setFaultSimulationMask(int32_t mask) override {
        if (ring_) {
            ring_->header.faultMask.store(mask, std::memory_order_release);
        }
        return ndk::ScopedAStatus::ok();
    }

    ndk::ScopedAStatus getDaemonPid(int32_t* _aidl_return) override {
        *_aidl_return = static_cast<int32_t>(getpid());
        return ndk::ScopedAStatus::ok();
    }

    ndk::ScopedAStatus pushPlayerContextMetrics(
            int32_t wifiRssiDbm, int32_t gatewayRttMs, int32_t cdnTtfbMs,
            int32_t bufferMs, int32_t droppedFrames, int32_t hdcpLevel,
            int32_t thermalStatus) override {
        wifiRssi_.store(wifiRssiDbm, std::memory_order_relaxed);
        gatewayRtt_.store(gatewayRttMs, std::memory_order_relaxed);
        cdnTtfb_.store(cdnTtfbMs, std::memory_order_relaxed);
        bufferMs_.store(bufferMs, std::memory_order_relaxed);
        droppedFrames_.store(droppedFrames, std::memory_order_relaxed);
        hdcpLevel_.store(hdcpLevel, std::memory_order_relaxed);
        thermalStatus_.store(thermalStatus, std::memory_order_relaxed);
        return ndk::ScopedAStatus::ok();
    }

private:
    int shmFd_ = -1;
    urjatv::SharedRingRegion* ring_ = nullptr;
    std::atomic<bool> running_{true};
    std::thread worker_;
    std::mutex listenerMutex_;
    std::vector<std::shared_ptr<ITvAnomalyListener>> listeners_;
    urjatv::LinuxKernelSampler sampler_;
    urjatv::Int8TinyMlScorer scorer_;

    std::atomic<int32_t> wifiRssi_{-52};
    std::atomic<int32_t> gatewayRtt_{6};
    std::atomic<int32_t> cdnTtfb_{38};
    std::atomic<int32_t> bufferMs_{12000};
    std::atomic<int32_t> droppedFrames_{0};
    std::atomic<int32_t> hdcpLevel_{6};
    std::atomic<int32_t> thermalStatus_{0};

    void collectorLoop() {
        nice(10); // Low-priority background thread (<2% CPU budget on 2GB STB)
        while (running_.load(std::memory_order_relaxed)) {
            urjatv::TelemetrySample sample{};
            sampler_.sampleKernelMetrics(sample);

            sample.wifiRssiDbm = wifiRssi_.load(std::memory_order_relaxed);
            sample.gatewayRttMs = gatewayRtt_.load(std::memory_order_relaxed);
            sample.cdnTtfbMs = cdnTtfb_.load(std::memory_order_relaxed);
            sample.bufferDurationMs = bufferMs_.load(std::memory_order_relaxed);
            sample.droppedVideoFrames = droppedFrames_.load(std::memory_order_relaxed);
            sample.hdcpConnectedLevel = hdcpLevel_.load(std::memory_order_relaxed);
            sample.thermalStatus = thermalStatus_.load(std::memory_order_relaxed);

            int32_t mask = ring_ ? ring_->header.faultMask.load(std::memory_order_acquire) : 0;
            scorer_.evaluate(sample, mask);

            if (ring_) {
                urjatv::writeSampleSeqLock(ring_, sample);
            }

            if (sample.anomalyScore >= 0.75f || sample.abrStallRisk5s >= 0.75f) {
                std::lock_guard<std::mutex> lock(listenerMutex_);
                for (auto it = listeners_.begin(); it != listeners_.end(); ) {
                    auto st = (*it)->onAnomalyDetected(
                        sample.rootCauseCode, sample.anomalyScore,
                        sample.abrStallRisk5s, sample.foregroundPid);
                    if (!st.isOk() && st.getStatus() == STATUS_DEAD_OBJECT) {
                        it = listeners_.erase(it);
                    } else {
                        ++it;
                    }
                }
            }
            std::this_thread::sleep_for(std::chrono::seconds(1));
        }
    }
};

} // namespace aidl::vendor::urjalabs::tv::telemetry

int main(int argc, char** argv) {
    // Support `--smoke-test` CLI flag for safe /data/local/tmp/ pre-vendor verification!
    if (argc > 1 && std::strcmp(argv[1], "--smoke-test") == 0) {
        urjatv::LinuxKernelSampler sampler;
        urjatv::Int8TinyMlScorer scorer;
        urjatv::TelemetrySample s{};
        sampler.sampleKernelMetrics(s);
        std::this_thread::sleep_for(std::chrono::milliseconds(250));
        sampler.sampleKernelMetrics(s);
        scorer.evaluate(s, 0);
        std::printf("SMOKE_OK pid=%d fgPid=%d memAvail=%dMB/%dMB pss=%dMB cpu=%.1f%% temp=%.2fC latency=%dus\n",
                    s.collectorPid, s.foregroundPid, s.memAvailableMb, s.memTotalMb,
                    s.appPssMb, s.cpuUsagePct, s.socTempCelsius, s.inferenceLatencyUs);
        return 0;
    }

    ABinderProcess_setThreadPoolMaxThreadCount(4);
    auto service = ndk::SharedRefBase::make<aidl::vendor::urjalabs::tv::telemetry::TvTelemetryHalService>();
    const std::string instance = std::string(
        aidl::vendor::urjalabs::tv::telemetry::ITvTelemetry::descriptor) + "/default";
    binder_status_t status = AServiceManager_addService(service->asBinder().get(), instance.c_str());
    if (status != STATUS_OK) {
        ALOGE("Failed to register %s with ServiceManager (status=%d)", instance.c_str(), status);
        return 1;
    }
    ALOGI("Registered %s (PID=%d)", instance.c_str(), getpid());
    ABinderProcess_joinThreadPool();
    return 0;
}
