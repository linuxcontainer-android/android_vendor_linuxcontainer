#pragma once

#include <functional>
#include <map>
#include <mutex>
#include <string>
#include <vector>

#include <org/linuxtabp11/linuxcontainer/BnLinuxContainerService.h>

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
    Status openTerminal(const std::string& name, const std::string& user, int32_t cols,
                        int32_t rows, TerminalSession* session) override;
    Status registerCallback(const sp<ILinuxContainerCallback>& callback) override;
    Status unregisterCallback(const sp<ILinuxContainerCallback>& callback) override;

  private:
    struct Container {
        ContainerState state = ContainerState::STOPPED;
        pid_t init_pid = -1;
    };

    Status CheckCaller();
    bool Exists(const std::string& name);
    std::string Image(const std::string& name) const;
    std::string MountPoint(const std::string& name) const;
    void SetState(const std::string& name, ContainerState state);  // mu_ held
    void Notify(const std::function<void(const sp<ILinuxContainerCallback>&)>& fn);
    void Reaper();

    const std::string dir_;
    const std::string self_exe_;
    std::mutex mu_;
    std::map<std::string, Container> containers_;
    std::map<pid_t, int> sessions_;  // attach process -> session id
    int next_session_ = 1;
    std::vector<sp<ILinuxContainerCallback>> callbacks_;
};

}  // namespace linuxcontainer
