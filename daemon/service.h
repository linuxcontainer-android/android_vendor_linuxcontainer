#pragma once

#include <condition_variable>
#include <functional>
#include <map>
#include <mutex>
#include <optional>
#include <set>
#include <string>
#include <vector>

#include <org/linuxtabp11/linuxcontainer/BnLinuxContainerService.h>

#include "files.h"

namespace linuxcontainer {

using ::android::binder::Status;
using ::android::sp;
using ::org::linuxtabp11::linuxcontainer::BnLinuxContainerService;
using ::org::linuxtabp11::linuxcontainer::ContainerState;
using ::org::linuxtabp11::linuxcontainer::ILinuxContainerCallback;
using ::org::linuxtabp11::linuxcontainer::TerminalSession;

class LinuxContainerService : public BnLinuxContainerService {
  public:
    /* dir: where the containers live, an ext4 image NAME.img each */
    LinuxContainerService(std::string dir, std::string self_exe);

    /* Starts the thread reaping the processes of the daemon (SIGCHLD blocked) */
    void StartReaper();

    Status listContainers(std::vector<std::string>* names) override;
    Status getState(const std::string& name, ContainerState* state) override;
    Status start(const std::string& name) override;
    Status stop(const std::string& name) override;
    Status createContainer(const std::string& name,
                           const ::android::os::ParcelFileDescriptor& rootfs,
                           int64_t sizeBytes) override;
    Status deleteContainer(const std::string& name) override;
    Status getDiskUsage(const std::string& name, std::vector<int64_t>* usage) override;
    Status listFiles(const std::string& name, const std::string& user, const std::string& path,
                     std::vector<::org::linuxtabp11::linuxcontainer::FileEntry>* entries) override;
    Status statFile(const std::string& name, const std::string& user, const std::string& path,
                    ::org::linuxtabp11::linuxcontainer::FileEntry* entry) override;
    Status openFile(const std::string& name, const std::string& user, const std::string& path,
                    const std::string& mode, ::android::os::ParcelFileDescriptor* fd) override;
    Status createFile(const std::string& name, const std::string& user, const std::string& path,
                      bool directory) override;
    Status deleteFile(const std::string& name, const std::string& user,
                      const std::string& path) override;
    Status renameFile(const std::string& name, const std::string& user, const std::string& from,
                      const std::string& to) override;
    Status getConfig(const std::string& name,
                     ::org::linuxtabp11::linuxcontainer::ContainerConfig* config) override;
    Status setConfig(const std::string& name,
                     const ::org::linuxtabp11::linuxcontainer::ContainerConfig& config) override;
    Status openTerminal(const std::string& name, const std::string& user,
                        const std::optional<std::string>& command, int32_t cols,
                        int32_t rows, TerminalSession* session) override;
    Status openDisplay(const std::string& name, ::android::os::ParcelFileDescriptor* fd) override;
    Status registerCallback(const sp<ILinuxContainerCallback>& callback) override;
    Status unregisterCallback(const sp<ILinuxContainerCallback>& callback) override;

  private:
    struct Container {
        ContainerState state = ContainerState::STOPPED;
        pid_t init_pid = -1;
        char init_kind = 1;  // what its init is (InitKind): how it is stopped
        ::android::base::unique_fd display;  // listening socket of its Wayland display
    };

    Status CheckCaller();
    bool Exists(const std::string& name);
    std::string Image(const std::string& name) const;
    std::string MountPoint(const std::string& name) const;
    std::string ConfigPath(const std::string& name) const;
    void SetState(const std::string& name, ContainerState state);  // mu_ held
    void Notify(const std::function<void(const sp<ILinuxContainerCallback>&)>& fn);
    void Reaper();
    /* Runs FN on the files of a running container, as USER; FN returns 0 or an errno */
    Status WithFiles(const std::string& name, const std::string& user,
                     const std::function<int(UserFiles&)>& fn);
    /* Runs a helper (mke2fs, --extract) and waits for it: the reaper reaps it */
    int RunAndWait(char* const argv[], int stdin_fd);

    const std::string dir_;
    const std::string self_exe_;
    std::mutex mu_;
    std::map<std::string, Container> containers_;
    std::map<pid_t, int> sessions_;  // attach process -> session id
    std::set<std::string> creating_;  // containers being created
    std::set<pid_t> helpers_;        // helpers being waited for
    std::map<pid_t, int> helper_status_;
    std::condition_variable helper_cv_;
    int next_session_ = 1;
    std::vector<sp<ILinuxContainerCallback>> callbacks_;
};

}  // namespace linuxcontainer
