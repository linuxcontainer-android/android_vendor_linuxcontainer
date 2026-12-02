// SPDX-License-Identifier: Apache-2.0
#pragma once

#include <atomic>
#include <condition_variable>
#include <functional>
#include <map>
#include <mutex>
#include <optional>
#include <set>
#include <string>
#include <vector>

#include <aidl/linuxcontainer/BnLinuxContainerService.h>

#include "files.h"
#include "forward.h"

namespace linuxcontainerd {

using Status = ::ndk::ScopedAStatus;
using ::aidl::linuxcontainer::BnLinuxContainerService;
using ::aidl::linuxcontainer::ContainerState;
using ::aidl::linuxcontainer::ILinuxContainerCallback;
using ::aidl::linuxcontainer::TerminalSession;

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
                           const ::ndk::ScopedFileDescriptor& rootfs,
                           int64_t sizeBytes) override;
    Status deleteContainer(const std::string& name) override;
    Status getDiskUsage(const std::string& name, ::aidl::linuxcontainer::DiskUsage* usage) override;
    Status resizeContainer(const std::string& name, int64_t sizeBytes) override;
    Status listFiles(const std::string& name, const std::string& user, const std::string& path,
                     std::vector<::aidl::linuxcontainer::FileEntry>* entries) override;
    Status statFile(const std::string& name, const std::string& user, const std::string& path,
                    ::aidl::linuxcontainer::FileEntry* entry) override;
    Status openFile(const std::string& name, const std::string& user, const std::string& path,
                    const std::string& mode, ::ndk::ScopedFileDescriptor* fd) override;
    Status createFile(const std::string& name, const std::string& user, const std::string& path,
                      bool directory) override;
    Status deleteFile(const std::string& name, const std::string& user,
                      const std::string& path) override;
    Status renameFile(const std::string& name, const std::string& user, const std::string& from,
                      const std::string& to) override;
    Status getConfig(const std::string& name,
                     ::aidl::linuxcontainer::ContainerConfig* config) override;
    Status setConfig(const std::string& name,
                     const ::aidl::linuxcontainer::ContainerConfig& config) override;
    Status openTerminal(const std::string& name, const std::string& user,
                        const std::optional<std::string>& command, int32_t cols,
                        int32_t rows, TerminalSession* session) override;
    Status openDisplay(const std::string& name, ::ndk::ScopedFileDescriptor* fd) override;
    Status openDesktopDisplay(const std::string& name, ::ndk::ScopedFileDescriptor* fd) override;
    Status listUsers(const std::string& name, std::vector<std::string>* users) override;
    Status getUsers(const std::string& name,
                    std::vector<::aidl::linuxcontainer::ContainerUser>* users) override;
    Status addUser(const std::string& name, const std::string& user, const std::string& password,
                   bool admin) override;
    Status setUserPassword(const std::string& name, const std::string& user,
                           const std::string& password) override;
    Status setUserAdmin(const std::string& name, const std::string& user, bool admin) override;
    Status deleteUser(const std::string& name, const std::string& user) override;
    Status registerCallback(const std::shared_ptr<ILinuxContainerCallback>& callback) override;
    Status unregisterCallback(const std::shared_ptr<ILinuxContainerCallback>& callback) override;
    Status isEnabled(bool* enabled) override;
    Status setEnabled(bool enabled) override;

  private:
    Status OpenDisplaySocket(const std::string& name, bool desktop,
                             ::ndk::ScopedFileDescriptor* fd);
    struct Container {
        ContainerState state = ContainerState::STOPPED;
        pid_t init_pid = -1;        // its PID 1 (as Android sees it)
        pid_t supervisor_pid = -1;  // the child of the service that waits for it
        uint32_t idmap_base = 0;    // its ids on the host
        /* Its namespaces (kNamespaces; net -1: Android's) and root, from its init */
        std::vector<::android::base::unique_fd> ns;
        ::android::base::unique_fd root;
        char init_kind = 1;  // what its init is (InitKind): how it is stopped
        ::android::base::unique_fd display;  // listening socket of its Wayland display
        ::android::base::unique_fd desktop_display;  // and of the one for desktops
    };

    Status CheckCaller();
    Status CheckOn();  // CheckCaller, the policy, and the containers on
    /* The Android user of the caller; -1 for root and the shell, who see all */
    static int CallerUser();
    /* Whether the caller may see the container: its owner (or root, the shell) */
    bool Visible(const std::string& name);
    int Owner(const std::string& name);
    /* The range of host ids of a container, given one if it has none (mu_ held) */
    uint32_t Idmap(const std::string& name);
    Status CheckPolicy();
    bool Exists(const std::string& name);
    std::string Image(const std::string& name) const;
    std::string MountDir() const;
    std::string MountPoint(const std::string& name) const;
    std::string ConfigPath(const std::string& name) const;
    void SetState(const std::string& name, ContainerState state);  // mu_ held
    /* To the callbacks of OWNER (and of those who see all); -1: to all */
    void Notify(const std::function<void(const std::shared_ptr<ILinuxContainerCallback>&)>& fn,
                int owner = -1);
    void Reaper();
    /* Runs FN on the files of a running container, as USER; FN returns 0 or an errno */
    Status WithFiles(const std::string& name, const std::string& user,
                     const std::function<int(UserFiles&)>& fn);
    /* Runs a helper (mke2fs, --extract) and waits for it: the reaper reaps it */
    int RunAndWait(char* const argv[], int stdin_fd);
    /*
     * Runs PROGRAM (a path in the container, and its arguments) as root of a
     * running container, without a shell, INPUT on its standard input; its
     * error: the last line it wrote
     */
    Status RunAsRoot(const std::string& name, const std::vector<std::string>& program,
                     const std::string& input);
    /* The checks of the calls on users, and the root of the running container */
    Status UserRoot(const std::string& name, const std::string& user, bool root_ok,
                    android::base::unique_fd* root);
    Status SetPassword(const std::string& name, int root_fd, const std::string& user,
                       const std::string& password);
    Status SetAdmin(const std::string& name, int root_fd, const std::string& user, bool admin);

    const std::string dir_;
    const std::string self_exe_;
    std::mutex mu_;
    std::map<std::string, Container> containers_;
    std::map<pid_t, int> sessions_;  // attach process -> session id
    std::set<std::string> creating_;  // containers being created or resized
    std::set<pid_t> helpers_;        // helpers being waited for
    std::map<pid_t, int> helper_status_;
    std::condition_variable helper_cv_;
    int next_session_ = 1;
    struct Listener {
        std::shared_ptr<ILinuxContainerCallback> callback;
        int user;  // its Android user, -1: all
    };
    std::vector<Listener> callbacks_;
    PortForwarder forwarder_;
    std::atomic<bool> enabled_;
    const int policy_version_;
    bool persist_ = false;  // the service kept running: containers running
};

}  // namespace linuxcontainerd
