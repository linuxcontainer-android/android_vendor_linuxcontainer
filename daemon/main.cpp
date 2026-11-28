/*
 * linuxcontainerd: the Linux container service (ILinuxContainerService,
 * "linuxcontainer" in servicemanager). The same binary is the PID 1 of each
 * container (--init) and the entry point of terminal sessions (--attach).
 */
#include <limits.h>
#include <signal.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include <android-base/logging.h>
#include <android/binder_manager.h>
#include <android/binder_process.h>

#include "cgroup.h"
#include "dns.h"
#include "runtime.h"
#include "service.h"

namespace {

constexpr char kServiceName[] = "linuxcontainer";
constexpr char kDefaultDir[] = "/data/linuxcontainer";

}  // namespace

int main(int argc, char** argv) {
    if (argc > 1 && strcmp(argv[1], "--init") == 0)
        return linuxcontainerd::RunContainerInit(argc, argv);
    if (argc > 1 && strcmp(argv[1], "--attach") == 0)
        return linuxcontainerd::RunAttach(argc, argv);
    if (argc > 1 && strcmp(argv[1], "--extract") == 0)
        return linuxcontainerd::RunExtract(argc, argv);

    android::base::InitLogging(argv, android::base::LogdLogger(android::base::SYSTEM));

    /* Containers and sessions are children: their SIGCHLD goes to the reaper */
    sigset_t set;
    sigemptyset(&set);
    sigaddset(&set, SIGCHLD);
    sigprocmask(SIG_BLOCK, &set, nullptr);
    signal(SIGPIPE, SIG_IGN);

    char exe[PATH_MAX];
    ssize_t n = readlink("/proc/self/exe", exe, sizeof(exe) - 1);
    if (n <= 0) PLOG(FATAL) << "readlink /proc/self/exe";
    exe[n] = '\0';

    const char* dir = getenv("LINUXCONTAINER_DIR");
    auto service = ndk::SharedRefBase::make<linuxcontainerd::LinuxContainerService>(
            dir ? dir : kDefaultDir, exe);
    if (!linuxcontainerd::SetupCgroupRoot()) LOG(FATAL) << "no cgroups for the containers";
    service->StartReaper();
    linuxcontainerd::StartDnsProxy();

    ABinderProcess_setThreadPoolMaxThreadCount(4);
    binder_exception_t status = AServiceManager_addService(service->asBinder().get(), kServiceName);
    if (status != EX_NONE) LOG(FATAL) << "addService failed: " << status;
    LOG(INFO) << "running, containers in " << (dir ? dir : kDefaultDir);

    ABinderProcess_startThreadPool();
    ABinderProcess_joinThreadPool();
    return 0;
}
