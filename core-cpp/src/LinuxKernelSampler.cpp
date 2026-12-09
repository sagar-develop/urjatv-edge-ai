#include "urjatv/UrjaCoreEngine.h"

#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <unistd.h>

namespace urjatv {

LinuxKernelSampler::LinuxKernelSampler() = default;

void LinuxKernelSampler::sampleKernelMetrics(TelemetrySample& out) {
    auto now = std::chrono::steady_clock::now().time_since_epoch();
    out.monotonicTimeMs = std::chrono::duration_cast<std::chrono::milliseconds>(now).count();
    out.collectorPid = static_cast<int32_t>(getpid());

    readMemInfo(out.memAvailableMb, out.memTotalMb);
    out.memoryPsiAvg10 = readMemoryPsiSomeAvg10();
    out.cpuUsagePct = readCpuUsagePct();
    out.foregroundPid = detectForegroundPid();
    out.appPssMb = readProcessPssMb(out.foregroundPid > 0 ? out.foregroundPid : out.collectorPid);
    out.socTempCelsius = readSocThermalCelsius();
    out.dmesgHdcpErrors = scanDmesgHdcpErrors();
}

void LinuxKernelSampler::readMemInfo(int32_t& memAvailMb, int32_t& memTotalMb) {
    memAvailMb = 512;
    memTotalMb = 2048;
    FILE* fp = std::fopen("/proc/meminfo", "r");
    if (!fp) return;

    char line[256];
    long totalKb = 0, availKb = 0;
    while (std::fgets(line, sizeof(line), fp)) {
        if (std::strncmp(line, "MemTotal:", 9) == 0) {
            std::sscanf(line + 9, "%ld", &totalKb);
        } else if (std::strncmp(line, "MemAvailable:", 13) == 0) {
            std::sscanf(line + 13, "%ld", &availKb);
        }
        if (totalKb > 0 && availKb > 0) break;
    }
    std::fclose(fp);
    if (totalKb > 0) memTotalMb = static_cast<int32_t>(totalKb / 1024);
    if (availKb > 0) memAvailMb = static_cast<int32_t>(availKb / 1024);
}

float LinuxKernelSampler::readMemoryPsiSomeAvg10() {
    FILE* fp = std::fopen("/proc/pressure/memory", "r");
    if (!fp) return 0.0f;

    char line[256];
    float avg10 = 0.0f;
    while (std::fgets(line, sizeof(line), fp)) {
        if (std::strncmp(line, "some ", 5) == 0) {
            const char* p = std::strstr(line + 5, "avg10=");
            if (p) {
                std::sscanf(p + 6, "%f", &avg10);
            }
            break;
        }
    }
    std::fclose(fp);
    if (avg10 < 0.0f) avg10 = 0.0f;
    if (avg10 > 100.0f) avg10 = 100.0f;
    return avg10;
}

float LinuxKernelSampler::readCpuUsagePct() {
    FILE* fp = std::fopen("/proc/stat", "r");
    if (!fp) return 12.5f;

    char cpuLabel[16];
    unsigned long long user = 0, nice = 0, system = 0, idle = 0, iowait = 0, irq = 0, softirq = 0, steal = 0;
    int matched = std::fscanf(fp, "%15s %llu %llu %llu %llu %llu %llu %llu %llu",
                              cpuLabel, &user, &nice, &system, &idle, &iowait, &irq, &softirq, &steal);
    std::fclose(fp);
    if (matched < 5) return 12.5f;

    uint64_t idleAll = idle + iowait;
    uint64_t total = user + nice + system + idleAll + irq + softirq + steal;

    uint64_t deltaTotal = total - prevTotalTicks_;
    uint64_t deltaIdle = idleAll - prevIdleTicks_;
    prevTotalTicks_ = total;
    prevIdleTicks_ = idleAll;

    if (deltaTotal == 0) return 8.0f;
    float busyPct = 100.0f * static_cast<float>(deltaTotal - deltaIdle) / static_cast<float>(deltaTotal);
    if (busyPct < 0.0f) busyPct = 0.0f;
    if (busyPct > 100.0f) busyPct = 100.0f;
    return busyPct;
}

int32_t LinuxKernelSampler::readProcessPssMb(int32_t targetPid) {
    char path[64];
    std::snprintf(path, sizeof(path), "/proc/%d/smaps_rollup", targetPid);
    FILE* fp = std::fopen(path, "r");
    if (!fp) {
        // Fallback to /proc/self/smaps_rollup under untrusted_app hidepid=2 sandbox
        fp = std::fopen("/proc/self/smaps_rollup", "r");
    }
    if (!fp) return 48;

    char line[256];
    long pssKb = 0;
    while (std::fgets(line, sizeof(line), fp)) {
        if (std::strncmp(line, "Pss:", 4) == 0) {
            std::sscanf(line + 4, "%ld", &pssKb);
            break;
        }
    }
    std::fclose(fp);
    return pssKb > 0 ? static_cast<int32_t>(pssKb / 1024) : 48;
}

int32_t LinuxKernelSampler::detectForegroundPid() {
    // 1. Fast O(1) path on Android OEM /vendor: ActivityManager places the active visible TV app
    //    into cpuset top-app/cgroup.procs (avoids scanning hundreds of kernel threads in /proc!).
    const char* kTopAppPaths[] = {
        "/dev/cpuset/top-app/cgroup.procs",
        "/sys/fs/cgroup/cpuset/top-app/cgroup.procs"
    };
    for (const char* cgPath : kTopAppPaths) {
        FILE* cg = std::fopen(cgPath, "r");
        if (!cg) continue;
        int candidatePid = 0;
        int bestPid = 0;
        while (std::fscanf(cg, "%d", &candidatePid) == 1) {
            if (candidatePid <= 100) continue;
            char cmdPath[64];
            std::snprintf(cmdPath, sizeof(cmdPath), "/proc/%d/cmdline", candidatePid);
            FILE* cf = std::fopen(cmdPath, "r");
            if (cf) {
                char cmd[128] = {0};
                size_t n = std::fread(cmd, 1, sizeof(cmd) - 1, cf);
                std::fclose(cf);
                // Match real Android app packages (e.g. com.google.android.youtube.tv), skip surfaceflinger
                if (n > 0 && cmd[0] != '/' && std::strchr(cmd, '.') != nullptr &&
                    std::strstr(cmd, "systemui") == nullptr) {
                    bestPid = candidatePid;
                }
            }
        }
        std::fclose(cg);
        if (bestPid > 0) return bestPid;
    }

    // 2. Fallback scan of /proc/<pid>/oom_score_adj == 0 filtering out kernel threads (empty cmdline)
    DIR* procDir = opendir("/proc");
    if (!procDir) return static_cast<int32_t>(getpid());

    int32_t fgPid = static_cast<int32_t>(getpid());
    struct dirent* entry = nullptr;
    while ((entry = readdir(procDir)) != nullptr) {
        if (entry->d_name[0] < '1' || entry->d_name[0] > '9') continue;
        int pid = std::atoi(entry->d_name);
        if (pid <= 300) continue;

        char oomPath[64];
        std::snprintf(oomPath, sizeof(oomPath), "/proc/%d/oom_score_adj", pid);
        FILE* fp = std::fopen(oomPath, "r");
        if (!fp) continue;
        int score = 1000;
        bool isFg = (std::fscanf(fp, "%d", &score) == 1 && score == 0);
        std::fclose(fp);
        if (!isFg) continue;

        char cmdPath[64];
        std::snprintf(cmdPath, sizeof(cmdPath), "/proc/%d/cmdline", pid);
        FILE* cf = std::fopen(cmdPath, "r");
        if (!cf) continue;
        char cmd[128] = {0};
        size_t n = std::fread(cmd, 1, sizeof(cmd) - 1, cf);
        std::fclose(cf);
        if (n > 0 && cmd[0] != '/' && std::strchr(cmd, '.') != nullptr &&
            std::strstr(cmd, "providers.") == nullptr && std::strstr(cmd, "systemui") == nullptr) {
            fgPid = pid;
            break;
        }
    }
    closedir(procDir);
    return fgPid;
}

float LinuxKernelSampler::readSocThermalCelsius() {
    for (int zone = 0; zone < 4; ++zone) {
        char path[64];
        std::snprintf(path, sizeof(path), "/sys/class/thermal/thermal_zone%d/temp", zone);
        FILE* fp = std::fopen(path, "r");
        if (!fp) continue;
        long rawTemp = 0;
        if (std::fscanf(fp, "%ld", &rawTemp) == 1 && rawTemp > 0) {
            std::fclose(fp);
            return rawTemp > 1000 ? (static_cast<float>(rawTemp) / 1000.0f) : static_cast<float>(rawTemp);
        }
        std::fclose(fp);
    }
    return 52.0f;
}

int32_t LinuxKernelSampler::scanDmesgHdcpErrors() {
    int fd = open("/dev/kmsg", O_RDONLY | O_NONBLOCK);
    if (fd < 0) return cachedDmesgHdcpErrors_;

    char buf[1024];
    for (int lines = 0; lines < 32; ++lines) {
        ssize_t n = read(fd, buf, sizeof(buf) - 1);
        if (n < 0) {
            if (errno == EPIPE) continue;
            break;
        }
        if (n == 0) break;
        buf[n] = '\0';
        if (std::strstr(buf, "hdcp") || std::strstr(buf, "HDCP") || std::strstr(buf, "edid")) {
            if (std::strstr(buf, "fail") || std::strstr(buf, "err")) {
                ++cachedDmesgHdcpErrors_;
            }
        }
    }
    close(fd);
    return cachedDmesgHdcpErrors_;
}

} // namespace urjatv
