// SPDX-License-Identifier: Apache-2.0
/*
 * Resource limits of the containers. Each container lives in a cgroup of its
 * own under /sys/fs/cgroup/linuxcontainer (the cgroup v2 tree of Android,
 * where the memory controller already is), NAME, which carries the limits:
 * its init is cloned straight (CLONE_INTO_CGROUP) into NAME/container, the
 * view of the container (which systemd may manage), its terminal sessions
 * into NAME/sessions. Every process of the container inherits one of them.
 * Default limits (each container may have its own):
 *  - memory.max, 40% of the RAM: past it the kernel reclaims, then kills
 *    inside the container, never in Android (no memory.high: its throttling
 *    stalls a program that keeps allocating, instead of ending it);
 *  - memory.swap.max, a quarter of the RAM: the zram of Android is shared;
 *  - pids.max: a fork bomb stays in the container.
 * The container sees its own cgroup as the root (a cgroup namespace).
 */
#include "cgroup.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include <chrono>
#include <cstdio>
#include <thread>

#include <android-base/file.h>
#include <android-base/logging.h>
#include <android-base/strings.h>

namespace linuxcontainerd {

using ::android::base::unique_fd;

namespace {

constexpr char kHostRoot[] = "/sys/fs/cgroup";
constexpr char kRoot[] = "/sys/fs/cgroup/linuxcontainer";
constexpr int kMemoryMaxPercent = 40;
constexpr int kSwapMaxPercent = 25;
constexpr int kPidsMax = 4096;

bool Write(const std::string& path, const std::string& value) {
    if (::android::base::WriteStringToFile(value, path)) return true;
    PLOG(ERROR) << "cgroup: write " << value << " to " << path;
    return false;
}

int64_t MemTotal() {
    std::string meminfo;
    if (!::android::base::ReadFileToString("/proc/meminfo", &meminfo)) return 0;
    unsigned long long kb = 0;
    if (sscanf(meminfo.c_str(), "MemTotal: %llu kB", &kb) != 1) return 0;
    return static_cast<int64_t>(kb) * 1024;
}

/* Removes a cgroup and the ones under it (systemd makes its own), deepest first */
void RemoveTree(const std::string& path) {
    if (DIR* dir = opendir(path.c_str())) {
        while (struct dirent* e = readdir(dir)) {
            if (e->d_type == DT_DIR && e->d_name[0] != '.') RemoveTree(path + "/" + e->d_name);
        }
        closedir(dir);
    }
    for (int i = 0; i < 50; i++) {
        if (rmdir(path.c_str()) == 0 || errno == ENOENT) return;
        if (errno != EBUSY) break;
        std::this_thread::sleep_for(std::chrono::milliseconds(20));
    }
    PLOG(WARNING) << "cgroup: rmdir " << path;
}

bool MakeDir(const std::string& path) {
    /* chmod: the umask of the service is 077, and the containers read their cgroup */
    if (mkdir(path.c_str(), 0755) < 0 || chmod(path.c_str(), 0755) < 0) {
        PLOG(ERROR) << "cgroup: mkdir " << path;
        return false;
    }
    return true;
}

std::string Path(const std::string& name) {
    return std::string(kRoot) + "/" + name;
}

}  // namespace

bool SetupCgroupRoot() {
    /* Android enables memory at the root; pids is ours (no limit outside) */
    std::string controllers;
    ::android::base::ReadFileToString(std::string(kHostRoot) + "/cgroup.controllers", &controllers);
    for (const char* c : {"memory", "pids"}) {
        if (controllers.find(c) == std::string::npos) {
            LOG(ERROR) << "cgroup: no " << c << " controller";
            return false;
        }
    }
    if (!Write(std::string(kHostRoot) + "/cgroup.subtree_control", "+memory +pids")) return false;
    /* chmod: the umask of the service is 077, and the containers read their cgroup */
    if ((mkdir(kRoot, 0755) < 0 && errno != EEXIST) || chmod(kRoot, 0755) < 0) {
        PLOG(ERROR) << "cgroup: mkdir " << kRoot;
        return false;
    }
    if (!Write(std::string(kRoot) + "/cgroup.subtree_control", "+memory +pids")) return false;

    /* Containers left by a previous daemon (killed, or the framework turned off) */
    if (DIR* dir = opendir(kRoot)) {
        while (struct dirent* e = readdir(dir)) {
            if (e->d_type == DT_DIR && e->d_name[0] != '.') RemoveCgroup(e->d_name);
        }
        closedir(dir);
    }
    return true;
}

Limits DefaultLimits() {
    int64_t mem = MemTotal();
    return Limits{mem / 100 * kMemoryMaxPercent, mem / 100 * kSwapMaxPercent, kPidsMax};
}

bool ApplyLimits(const std::string& name, const Limits& limits) {
    std::string path = Path(name);
    return Write(path + "/memory.max", std::to_string(limits.memory_max)) &&
           Write(path + "/memory.swap.max", std::to_string(limits.swap_max)) &&
           Write(path + "/pids.max", std::to_string(limits.pids_max));
}

unique_fd CreateCgroup(const std::string& name, const Limits& limits, uid_t owner) {
    std::string path = Path(name);
    struct stat st;
    if (stat(path.c_str(), &st) == 0) RemoveCgroup(name);
    if (!MakeDir(path)) return unique_fd();
    ApplyLimits(name, limits);
    /* Controllers for the children: the container may delegate them (systemd) */
    Write(path + "/cgroup.subtree_control", "+memory +pids");
    if (!MakeDir(path + "/container") || !MakeDir(path + "/sessions")) return unique_fd();
    /*
     * Delegated to the root of the container (its init manages the subtree,
     * as systemd does): the directory and the files that move processes and
     * enable controllers, as cgroups(7) says
     */
    for (const char* f : {"", "/cgroup.procs", "/cgroup.threads", "/cgroup.subtree_control"}) {
        if (chown((path + "/container" + f).c_str(), owner, owner) < 0)
            PLOG(WARNING) << "cgroup: chown " << path << "/container" << f;
    }
    unique_fd fd(open((path + "/container").c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC));
    if (fd < 0) PLOG(ERROR) << "cgroup: open " << path;
    return fd;
}

unique_fd OpenSessionCgroup(const std::string& name) {
    return unique_fd(open((Path(name) + "/sessions").c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC));
}

unique_fd OpenAttachCgroup(const std::string& name) {
    unique_fd fd(open((Path(name) + "/container/init.scope").c_str(),
                      O_RDONLY | O_DIRECTORY | O_CLOEXEC));
    if (fd >= 0) return fd;
    return unique_fd(open((Path(name) + "/container").c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC));
}

void RemoveCgroup(const std::string& name) {
    std::string path = Path(name);
    /* Kills the whole subtree; the killed processes leave as they are reaped */
    ::android::base::WriteStringToFile("1", path + "/cgroup.kill");
    RemoveTree(path);
}

}  // namespace linuxcontainerd
