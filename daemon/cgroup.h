#pragma once

#include <string>

#include <android-base/unique_fd.h>

namespace linuxcontainer {

/* The cgroup v2 tree of the containers: /sys/fs/cgroup/linuxcontainer, one child each */
bool SetupCgroupRoot();

/*
 * A new cgroup for the container NAME, with its limits (memory, processes); a
 * stale one, left by a previous daemon, is emptied and replaced. Returns the
 * fd of its directory, for clone3(CLONE_INTO_CGROUP), or -1.
 */
android::base::unique_fd CreateCgroup(const std::string& name);

/* The fd of the cgroup of a running container, or -1 */
android::base::unique_fd OpenCgroup(const std::string& name);

/* Kills whatever is left in the cgroup of NAME and removes it */
void RemoveCgroup(const std::string& name);

}  // namespace linuxcontainer
