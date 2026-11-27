#pragma once

#include <stdint.h>

#include <string>

#include <android-base/unique_fd.h>

namespace linuxcontainerd {

/* The resource limits of a container */
struct Limits {
    int64_t memory_max;  // bytes
    int64_t swap_max;    // bytes
    int64_t pids_max;
};

/* The defaults: shares of the RAM of the device */
Limits DefaultLimits();

/* The cgroup v2 tree of the containers: /sys/fs/cgroup/linuxcontainer, one child each */
bool SetupCgroupRoot();

/*
 * New cgroups for the container NAME (a stale one, left by a previous daemon,
 * is emptied and replaced): NAME with its limits, and inside it "container",
 * where its init lives (the root of the container's view, which systemd
 * manages), and "sessions", for the terminal sessions, out of that view.
 * Returns the fd of "container", for clone3(CLONE_INTO_CGROUP), or -1.
 */
android::base::unique_fd CreateCgroup(const std::string& name, const Limits& limits);

/* Changes the limits of NAME, running or not */
bool ApplyLimits(const std::string& name, const Limits& limits);

/* The fd of the cgroup for the sessions of a running container, or -1 */
android::base::unique_fd OpenSessionCgroup(const std::string& name);

/* Kills whatever is left in the cgroups of NAME and removes them */
void RemoveCgroup(const std::string& name);

}  // namespace linuxcontainerd
