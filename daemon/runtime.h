// SPDX-License-Identifier: Apache-2.0
#pragma once

#include <stddef.h>

#include <vector>

namespace linuxcontainerd {

/*
 * The namespaces of a container, in the order its init hands them to the
 * service (as descriptors: their /proc files would take ptrace rights over
 * it) and a session enters them: its user namespace owns the others
 */
inline constexpr const char* kNamespaces[] = {"user", "cgroup", "ipc", "uts", "pid", "mnt", "net"};
enum : size_t { kNsUser, kNsCgroup, kNsIpc, kNsUts, kNsPid, kNsMnt, kNsNet, kNsCount };
constexpr size_t kMaxFds = 8;

/* Receives LEN bytes into DATA with up to MAX_FDS descriptors; empty on failure */
std::vector<int> RecvFds(int sock, void* data, size_t len, size_t max_fds);

/*
 * linuxcontainerd --init IMAGE MOUNTPOINT HOSTNAME SERVICE_FD INIT CONSOLE_FD
 * IDMAP_BASE CGROUP_FD NETWORK: the supervisor of a container, and its PID 1
 */
int RunContainerInit(int argc, char** argv);

/* What the init of a container is, as it reports it when ready */
enum InitKind : char {
    kInitMinimal = 1,  // the service's own
    kInitSystemd = 2,  // stops on SIGRTMIN+3
    kInitBusybox = 3,  // stops on SIGUSR2
    kInitOther = 4,    // OpenRC, sysvinit...: SIGTERM, then it is killed
};

/*
 * linuxcontainerd --attach FDS PTS USER [COMMAND]: a login session in a
 * container on its pseudo-terminal PTS, or the shell command COMMAND run by
 * USER.
 * linuxcontainerd --attach FDS - root PROGRAM [ARG...]: PROGRAM (a path in the
 * container) run by its root, without a terminal or a shell, on the standard
 * input and output it was given.
 * FDS: the namespaces of the container (kNamespaces, -1 for the network of
 * Android) and its root, as descriptors, comma separated.
 */
int RunAttach(int argc, char** argv);

/*
 * linuxcontainerd --extract IMAGE MOUNTPOINT: fills the image of a new
 * container with the root filesystem read as a tar archive from stdin
 */
int RunExtract(int argc, char** argv);

}  // namespace linuxcontainerd
