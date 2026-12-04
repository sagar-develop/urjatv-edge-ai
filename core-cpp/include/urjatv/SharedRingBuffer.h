#pragma once
#include "urjatv/TelemetryTypes.h"
#include <atomic>
#include <cstring>

namespace urjatv {

constexpr uint32_t kUrjaShmMagic = 0x55524A41; // "URJA"
constexpr uint32_t kUrjaRingCapacity = 60;     // 60 seconds rolling window

struct SharedRingHeader {
    uint32_t magic;
    uint32_t capacity;
    std::atomic<uint64_t> seqCounter;   // SeqLock: odd = writing, even = consistent
    std::atomic<uint32_t> latestSlot;   // 0 .. 59
    std::atomic<int32_t>  faultMask;    // Fault-injection bitmask for live testing
    uint8_t reserved[36];               // Pad header to exact 64-byte cache line
};

static_assert(sizeof(SharedRingHeader) == 64, "SharedRingHeader must be 64-byte cache-line aligned");

struct SharedRingRegion {
    SharedRingHeader header;
    TelemetrySample slots[kUrjaRingCapacity];
};

inline void initSharedRingRegion(SharedRingRegion* region) {
    if (!region) return;
    if (region->header.magic != kUrjaShmMagic) {
        std::memset(region, 0, sizeof(SharedRingRegion));
        region->header.magic = kUrjaShmMagic;
        region->header.capacity = kUrjaRingCapacity;
        region->header.seqCounter.store(0, std::memory_order_release);
        region->header.latestSlot.store(0, std::memory_order_release);
        region->header.faultMask.store(0, std::memory_order_release);
    }
}

inline void writeSampleSeqLock(SharedRingRegion* region, const TelemetrySample& sample) {
    if (!region) return;
    // Step 1: Increment seqCounter to ODD (signals active write in progress)
    uint64_t seq = region->header.seqCounter.load(std::memory_order_relaxed);
    region->header.seqCounter.store(seq + 1, std::memory_order_release);
    std::atomic_thread_fence(std::memory_order_acq_rel);

    uint32_t nextSlot = (region->header.latestSlot.load(std::memory_order_relaxed) + 1) % kUrjaRingCapacity;
    region->slots[nextSlot] = sample;
    region->header.latestSlot.store(nextSlot, std::memory_order_release);

    // Step 2: Increment seqCounter to EVEN (signals clean completed snapshot)
    std::atomic_thread_fence(std::memory_order_acq_rel);
    region->header.seqCounter.store(seq + 2, std::memory_order_release);
}

inline bool readLatestSampleSeqLock(const SharedRingRegion* region, TelemetrySample* outSample, uint64_t* outSeq = nullptr) {
    if (!region || region->header.magic != kUrjaShmMagic || !outSample) return false;
    for (int attempt = 0; attempt < 8; ++attempt) {
        uint64_t s1 = region->header.seqCounter.load(std::memory_order_acquire);
        if ((s1 & 1ULL) != 0ULL || s1 == 0ULL) {
            continue; // Writer mid-update or empty
        }
        uint32_t slot = region->header.latestSlot.load(std::memory_order_acquire) % kUrjaRingCapacity;
        TelemetrySample copy = region->slots[slot];
        std::atomic_thread_fence(std::memory_order_acquire);
        uint64_t s2 = region->header.seqCounter.load(std::memory_order_acquire);
        if (s1 == s2) {
            *outSample = copy;
            if (outSeq) *outSeq = s2;
            return true;
        }
    }
    return false;
}

} // namespace urjatv
