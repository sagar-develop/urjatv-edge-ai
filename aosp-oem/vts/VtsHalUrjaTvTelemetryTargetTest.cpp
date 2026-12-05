#include "urjatv/SharedRingBuffer.h"

#include <aidl/vendor/urjalabs/tv/telemetry/ITvTelemetry.h>
#include <android/binder_manager.h>
#include <gtest/gtest.h>
#include <sys/mman.h>
#include <unistd.h>

using aidl::vendor::urjalabs::tv::telemetry::ITvTelemetry;

class VtsHalUrjaTvTelemetryTest : public ::testing::Test {
protected:
    void SetUp() override {
        const std::string name = std::string(ITvTelemetry::descriptor) + "/default";
        ndk::SpAIBinder binder(AServiceManager_waitForService(name.c_str()));
        ASSERT_NE(binder.get(), nullptr) << "ServiceManager could not find " << name;
        hal_ = ITvTelemetry::fromBinder(binder);
        ASSERT_NE(hal_, nullptr);
    }
    std::shared_ptr<ITvTelemetry> hal_;
};

TEST_F(VtsHalUrjaTvTelemetryTest, ZeroCopyAshmemRingBufferReadOnlyAndValid) {
    int32_t halPid = 0;
    ASSERT_TRUE(hal_->getDaemonPid(&halPid).isOk());
    EXPECT_GT(halPid, 1);

    ndk::ScopedFileDescriptor fd;
    ASSERT_TRUE(hal_->getSharedRingBufferFd(&fd).isOk());
    ASSERT_GE(fd.get(), 0);

    // Client MUST NOT be allowed PROT_WRITE mapping (protects ring integrity!)
    void* badWriteMap = mmap(nullptr, sizeof(urjatv::SharedRingRegion),
                             PROT_READ | PROT_WRITE, MAP_SHARED, fd.get(), 0);
    EXPECT_EQ(badWriteMap, MAP_FAILED);

    void* roMap = mmap(nullptr, sizeof(urjatv::SharedRingRegion),
                       PROT_READ, MAP_SHARED, fd.get(), 0);
    ASSERT_NE(roMap, MAP_FAILED);

    auto* region = reinterpret_cast<const urjatv::SharedRingRegion*>(roMap);
    EXPECT_EQ(region->header.magic, urjatv::kUrjaShmMagic);
    EXPECT_EQ(region->header.capacity, urjatv::kUrjaRingCapacity);

    sleep(2); // Wait for at least one 1-Hz sample
    urjatv::TelemetrySample sample{};
    uint64_t seq = 0;
    ASSERT_TRUE(urjatv::readLatestSampleSeqLock(region, &sample, &seq));
    EXPECT_GT(sample.memTotalMb, 0);
    EXPECT_LT(sample.inferenceLatencyUs, 2000); // Must finish in < 2ms!

    munmap(roMap, sizeof(urjatv::SharedRingRegion));
}
