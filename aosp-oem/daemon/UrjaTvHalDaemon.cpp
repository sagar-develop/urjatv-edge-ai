#include "urjatv/SharedRingBuffer.h"
#include "urjatv/UrjaCoreEngine.h"

#include <aidl/vendor/urjalabs/tv/telemetry/BnTvTelemetry.h>
#include <android/binder_manager.h>
#include <android/binder_process.h>
#include <android/sharedmem.h>
#include <android/log.h>
#include <sys/mman.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <mutex>
#include <thread>
#include <vector>

#define LOG_TAG "UrjaTvHalDaemon"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define ALOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace aidl::vendor::urjalabs::tv::telemetry {

class TvTelemetryHalService : public BnTvTelemetry {
public:
    TvTelemetryHalService() {
        shmFd_ = ASharedMemory_create("urjatv_telemetry_ring", sizeof(urjatv::SharedRingRegion));
        if (shmFd_ >= 0) {
            void* addr = mmap(nullptr, sizeof(urjatv::SharedRingRegion),
                              PROT_READ | PROT_WRITE, MAP_SHARED, shmFd_, 0);
            if (addr != MAP_FAILED) {
                ring_ = reinterpret_cast<urjatv::SharedRingRegion*>(addr);
                urjatv::initSharedRingRegion(ring_);
                ASharedMemory_setProt(shmFd_, PROT_READ); // Enforce read-only mmap for remote clients!
            }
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
        int dupFd = dup(shmFd_);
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

private:
    int shmFd_ = -1;
    urjatv::SharedRingRegion* ring_ = nullptr;
    std::atomic<bool> running_{true};
    std::thread worker_;
    std::mutex listenerMutex_;
    std::vector<std::shared_ptr<ITvAnomalyListener>> listeners_;
    urjatv::LinuxKernelSampler sampler_;
    urjatv::Int8TinyMlScorer scorer_;

    void collectorLoop() {
        nice(10); // Low-priority background thread (<2% CPU budget)
        while (running_.load(std::memory_order_relaxed)) {
            urjatv::TelemetrySample sample{};
            sampler_.sampleKernelMetrics(sample);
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

int main() {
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
