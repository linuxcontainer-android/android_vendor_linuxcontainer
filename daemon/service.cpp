// SPDX-License-Identifier: Apache-2.0
#include "service.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <sched.h>
#include <signal.h>
#include <sys/fsuid.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <stdio.h>
#include <termios.h>
#include <unistd.h>

#include <algorithm>
#include <cctype>
#include <chrono>
#include <cstring>
#include <thread>

#include <linux/openat2.h>
#include <linux/sched.h>

#include <android-base/file.h>
#include <android-base/strings.h>
#include <android-base/logging.h>
#include <android-base/properties.h>
#include <android-base/unique_fd.h>
#include <android/binder_manager.h>
#include <android/binder_ibinder.h>
#include <android/permission_manager.h>
#include <private/android_filesystem_config.h>

#include "cgroup.h"
#include "config.h"
#include "files.h"
#include "forward.h"
#include "runtime.h"

namespace linuxcontainerd {

using ::android::base::unique_fd;
using ::ndk::ScopedFileDescriptor;
using ::aidl::linuxcontainer::DiskUsage;
using ::aidl::linuxcontainer::ILinuxContainerService;
using ::aidl::linuxcontainer::Network;
using ::aidl::linuxcontainer::PortForward;

namespace {

constexpr char kPermission[] = "linuxcontainer.permission.MANAGE_LINUX_CONTAINERS";
/* The containers on or off: set by the service only (setEnabled) */
constexpr char kEnabledProperty[] = "persist.linuxcontainer.enabled";
/*
 * The version of the policy this service needs, and the one of the device
 * (linuxcontainer.mk, with the policy): an update of the APEX newer than the
 * policy of the firmware runs no container, rather than failing on denials
 */
constexpr int kPolicyVersion = 1;
constexpr char kPolicyVersionProperty[] = "ro.linuxcontainer.policy_version";
/* Kills every container (the cgroups of all of them) */
constexpr char kCgroupKill[] = "/sys/fs/cgroup/linuxcontainer/cgroup.kill";

/* The login shells of the containers find the Wayland display of Android with this */
constexpr char kDisplayProfile[] =
        "# Linux Container Framework: the Wayland display of Android\n"
        "export WAYLAND_DISPLAY=/run/lcf/wayland-0\n"
        "if [ -z \"$XDG_RUNTIME_DIR\" ]; then\n"
        "    XDG_RUNTIME_DIR=/tmp/runtime-$(id -u)\n"
        "    mkdir -p -m 0700 \"$XDG_RUNTIME_DIR\" && export XDG_RUNTIME_DIR\n"
        "fi\n";

/* Whether a container has a network namespace of its own (not Android's) */
bool OwnNetwork(const std::vector<unique_fd>& ns) {
    struct stat theirs, ours;
    return ns.size() > kNsNet && fstat(ns[kNsNet].get(), &theirs) == 0 &&
           stat("/proc/self/ns/net", &ours) == 0 && theirs.st_ino != ours.st_ino;
}

/*
 * The namespaces and the root of a running container as the FDS argument of
 * --attach (net: its own only); KEEP gets the descriptors the child needs
 */
std::string AttachFds(const std::vector<unique_fd>& ns, int root, std::vector<int>* keep) {
    std::string fds;
    for (size_t i = 0; i < ns.size(); i++) {
        int fd = i == kNsNet && !OwnNetwork(ns) ? -1 : ns[i].get();
        fds += std::to_string(fd) + ",";
        if (fd >= 0) keep->push_back(fd);
    }
    fds += std::to_string(root);
    keep->push_back(root);
    return fds;
}

/*
 * The calling thread acting on the files of a container as one of its ids
 * (setfsuid is per thread): what the service creates there is the container's,
 * and its tmpfs and idmapped image take no id they do not map
 */
class ScopedFsId {
  public:
    ScopedFsId(uid_t uid, gid_t gid)
        : old_gid_(static_cast<gid_t>(setfsgid(gid))), old_uid_(static_cast<uid_t>(setfsuid(uid))) {}
    ~ScopedFsId() {
        setfsuid(old_uid_);
        setfsgid(old_gid_);
    }

  private:
    gid_t old_gid_;
    uid_t old_uid_;
};

/* A listening socket at /run/lcf/NAME in the container whose root is INIT */
unique_fd BindDisplaySocket(int init, const char* name) {
    unique_fd run(OpenInContainer(init, "/run", O_PATH | O_DIRECTORY));
    if (run < 0) {
        PLOG(WARNING) << "display: /run";
        return {};
    }
    if (mkdirat(run.get(), "lcf", 0755) < 0 && errno != EEXIST) {
        PLOG(WARNING) << "display: /run/lcf";
        return {};
    }
    unique_fd dir(openat(run.get(), "lcf", O_PATH | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC));
    if (dir < 0) {
        PLOG(WARNING) << "display: /run/lcf";
        return {};
    }
    /* For every user of the container, whatever the umask of the daemon */
    fchmodat(run.get(), "lcf", 0755, AT_SYMLINK_NOFOLLOW);
    unlinkat(dir.get(), name, 0);
    /* bind() takes a path: the directory, as it is open */
    std::string path = "/proc/self/fd/" + std::to_string(dir.get()) + "/" + name;
    struct sockaddr_un addr = {};
    addr.sun_family = AF_UNIX;
    strlcpy(addr.sun_path, path.c_str(), sizeof(addr.sun_path));
    unique_fd fd(socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0));
    if (fd < 0 || bind(fd.get(), reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) < 0 ||
        fchmodat(dir.get(), name, 0666, 0) < 0 || listen(fd.get(), 16) < 0) {
        PLOG(WARNING) << "display: socket " << name;
        return {};
    }
    return fd;
}

/*
 * The Wayland display of a container: a socket at /run/lcf/wayland-0 in it
 * (/run is our tmpfs, which its init keeps), for any of its users, and the
 * profile that points its login shells to it
 */
unique_fd CreateDisplaySocket(int init) {
    unique_fd fd = BindDisplaySocket(init, "wayland-0");
    if (fd < 0) return {};

    unique_fd profile(OpenInContainer(init, "/etc/profile.d/lcf-display.sh",
                                      O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW, 0644));
    if (profile >= 0) {
        fchmod(profile.get(), 0644);
        if (write(profile.get(), kDisplayProfile, sizeof(kDisplayProfile) - 1) < 0)
            PLOG(WARNING) << "display: profile";
    }
    return fd;
}
constexpr auto kStartTimeout = std::chrono::seconds(15);
constexpr auto kStopTimeout = std::chrono::seconds(10);
/* The init of an image stops its services first */
constexpr auto kImageInitStopTimeout = std::chrono::seconds(30);
/* SIGRTMIN+3 of the C library of the container (glibc: SIGRTMIN is 34), halt for systemd */
constexpr int kSystemdHalt = 37;
constexpr int64_t kMinMemory = 128LL << 20;
constexpr int kMinPids = 64;
constexpr int64_t kMinSize = 256LL << 20;
constexpr int64_t kMaxSize = 1LL << 40;

Status Error(int code, const std::string& msg) {
    LOG(ERROR) << msg;
    return Status::fromServiceSpecificErrorWithMessage(code, msg.c_str());
}

/* Container names are directory names: no paths, no surprises */
bool ValidName(const std::string& name) {
    if (name.empty() || name.size() > 64 || name[0] == '.') return false;
    for (char c : name)
        if (!isalnum(static_cast<unsigned char>(c)) && c != '-' && c != '_' && c != '.')
            return false;
    return true;
}

/*
 * fork() for a child that only executes: clone3() with the given namespace
 * flags, into the cgroup CGROUP_FD (the one of the container), and no stack,
 * so the child of this multithreaded process runs no atfork handler. Between
 * clone and exec it only uses async-signal-safe calls.
 */
pid_t CloneAndExec(unsigned long ns_flags, int cgroup_fd, const char* exe, char* const argv[],
                   const std::vector<int>& keep_fds, int stdin_fd = -1, int stdout_fd = -1) {
    struct clone_args args = {};
    args.flags = ns_flags | (cgroup_fd >= 0 ? CLONE_INTO_CGROUP : 0);
    args.exit_signal = SIGCHLD;
    args.cgroup = static_cast<uint64_t>(cgroup_fd);
    pid_t pid = static_cast<pid_t>(syscall(__NR_clone3, &args, sizeof(args)));
    if (pid != 0) return pid;

    sigset_t all;
    sigemptyset(&all);
    sigprocmask(SIG_SETMASK, &all, nullptr);
    for (int fd : keep_fds) {
        int flags = fcntl(fd, F_GETFD);
        fcntl(fd, F_SETFD, flags & ~FD_CLOEXEC);
    }
    if (stdin_fd >= 0 && dup2(stdin_fd, 0) < 0) _exit(127);
    if (stdout_fd >= 0 && (dup2(stdout_fd, 1) < 0 || dup2(stdout_fd, 2) < 0)) _exit(127);
    static char* const kEnv[] = {const_cast<char*>("PATH=/system/bin"), nullptr};
    execve(exe, argv, kEnv);
    _exit(127);
}

}  // namespace

LinuxContainerService::LinuxContainerService(std::string dir, std::string self_exe)
    : dir_(std::move(dir)),
      self_exe_(std::move(self_exe)),
      enabled_(::android::base::GetBoolProperty(kEnabledProperty, false)),
      policy_version_(::android::base::GetIntProperty(kPolicyVersionProperty, 0)) {
    if (policy_version_ < kPolicyVersion)
        LOG(ERROR) << "the policy of the device is version " << policy_version_ << ", "
                   << kPolicyVersion << " needed: no container will run";
}

/* The policy of the device as new as this service needs */
Status LinuxContainerService::CheckPolicy() {
    if (policy_version_ >= kPolicyVersion) return Status::ok();
    std::string message = "Linux containers need a firmware update: its SELinux policy is version " +
                          std::to_string(policy_version_) + ", version " +
                          std::to_string(kPolicyVersion) + " needed";
    return Status::fromExceptionCodeWithMessage(EX_UNSUPPORTED_OPERATION, message.c_str());
}

Status LinuxContainerService::CheckOn() {
    if (Status s = CheckCaller(); !s.isOk()) return s;
    if (Status s = CheckPolicy(); !s.isOk()) return s;
    if (!enabled_)
        return Status::fromExceptionCodeWithMessage(EX_ILLEGAL_STATE, "Linux containers are off");
    return Status::ok();
}

Status LinuxContainerService::isEnabled(bool* enabled) {
    if (Status s = CheckCaller(); !s.isOk()) return s;
    *enabled = enabled_;
    return Status::ok();
}

/*
 * On: the setting only. Off: every container stopped at once, as the device
 * shutting down would (their cgroups killed: the reaper sees them go).
 */
Status LinuxContainerService::setEnabled(bool enabled) {
    if (Status s = CheckCaller(); !s.isOk()) return s;
    if (enabled) {
        if (Status s = CheckPolicy(); !s.isOk()) return s;
    }
    if (!::android::base::SetProperty(kEnabledProperty, enabled ? "true" : "false"))
        return Status::fromExceptionCodeWithMessage(EX_ILLEGAL_STATE, "cannot save the setting");
    enabled_ = enabled;
    LOG(INFO) << "containers " << (enabled ? "on" : "off");
    if (!enabled && !::android::base::WriteStringToFile("1", kCgroupKill))
        PLOG(WARNING) << kCgroupKill;
    return Status::ok();
}

Status LinuxContainerService::CheckCaller() {
    uid_t uid = AIBinder_getCallingUid();
    if (uid == AID_ROOT) return Status::ok();
    int32_t result = PERMISSION_MANAGER_PERMISSION_DENIED;
    if (APermissionManager_checkPermission(kPermission, AIBinder_getCallingPid(), uid, &result) ==
                PERMISSION_MANAGER_STATUS_OK &&
        result == PERMISSION_MANAGER_PERMISSION_GRANTED)
        return Status::ok();
    return Status::fromExceptionCodeWithMessage(
            EX_SECURITY, ("uid " + std::to_string(uid) + " lacks " + kPermission).c_str());
}

/* The root filesystem of a container: an ext4 image */
std::string LinuxContainerService::Image(const std::string& name) const {
    return dir_ + "/" + name + ".img";
}

/* Its settings, next to its image */
std::string LinuxContainerService::ConfigPath(const std::string& name) const {
    return dir_ + "/" + name + ".conf";
}

/* The mount points of the images, next to them (labeled apart: see the policy) */
std::string LinuxContainerService::MountDir() const {
    return dir_ + "/mnt";
}

/* Where its init mounts the image, in its own mount namespace only */
std::string LinuxContainerService::MountPoint(const std::string& name) const {
    return MountDir() + "/" + name;
}

bool LinuxContainerService::Exists(const std::string& name) {
    struct stat st;
    return ValidName(name) && stat(Image(name).c_str(), &st) == 0 && S_ISREG(st.st_mode);
}

void LinuxContainerService::SetState(const std::string& name, ContainerState state) {
    containers_[name].state = state;
    LOG(INFO) << name << ": " << toString(state);
    /*
     * A lazy service: it ends when no one uses it, but not with containers
     * running (their sessions and displays are its)
     */
    bool active = false;
    for (const auto& [n, c] : containers_) {
        if (c.state == ContainerState::STARTING || c.state == ContainerState::RUNNING ||
            c.state == ContainerState::STOPPING)
            active = true;
    }
    if (active != persist_) {
        persist_ = active;
        AServiceManager_forceLazyServicesPersist(active);
    }
    Notify([&](const std::shared_ptr<ILinuxContainerCallback>& cb) { cb->onStateChanged(name, state); },
           Owner(name));
}

void LinuxContainerService::Notify(
        const std::function<void(const std::shared_ptr<ILinuxContainerCallback>&)>& fn,
        int owner) {
    for (auto it = callbacks_.begin(); it != callbacks_.end();) {
        if (!AIBinder_isAlive(it->callback->asBinder().get())) {
            it = callbacks_.erase(it);
            continue;
        }
        if (owner < 0 || it->user < 0 || it->user == owner) fn(it->callback);
        ++it;
    }
}

/*
 * Containers belong to the Android user who creates them, as apps do: the
 * others do not see them. Root and the shell (lcctl) see all.
 */
int LinuxContainerService::CallerUser() {
    uid_t uid = AIBinder_getCallingUid();
    if (uid == AID_ROOT || uid == AID_SHELL) return -1;
    return static_cast<int>(uid / AID_USER_OFFSET);
}

int LinuxContainerService::Owner(const std::string& name) {
    return LoadConfig(ConfigPath(name)).owner;
}

uint32_t LinuxContainerService::Idmap(const std::string& name) {
    Config config = LoadConfig(ConfigPath(name));
    if (config.idmap < 0) {
        /* The first slot no other container has */
        std::set<int> taken;
        if (std::unique_ptr<DIR, decltype(&closedir)> d(opendir(dir_.c_str()), closedir); d) {
            while (struct dirent* e = readdir(d.get())) {
                std::string file = e->d_name;
                if (file.size() <= 5 || file.compare(file.size() - 5, 5, ".conf") != 0) continue;
                int slot = LoadConfig(dir_ + "/" + file).idmap;
                if (slot >= 0) taken.insert(slot);
            }
        }
        int slot = 0;
        while (taken.count(slot)) slot++;
        config.idmap = slot;
        if (!SaveConfig(ConfigPath(name), config)) LOG(ERROR) << name << ": cannot save its idmap";
        LOG(INFO) << name << ": host ids from " << IdmapBase(slot);
    }
    return IdmapBase(config.idmap);
}

bool LinuxContainerService::Visible(const std::string& name) {
    int user = CallerUser();
    return user < 0 || Owner(name) == user;
}

Status LinuxContainerService::listContainers(std::vector<std::string>* names) {
    if (Status s = CheckCaller(); !s.isOk()) return s;
    names->clear();
    if (!enabled_) return Status::ok();
    std::unique_ptr<DIR, decltype(&closedir)> d(opendir(dir_.c_str()), closedir);
    if (!d) return Status::ok();
    while (struct dirent* e = readdir(d.get())) {
        std::string file = e->d_name;
        if (file.size() <= 4 || file.compare(file.size() - 4, 4, ".img") != 0) continue;
        std::string name = file.substr(0, file.size() - 4);
        if (Exists(name) && Visible(name)) names->push_back(name);
    }
    return Status::ok();
}

Status LinuxContainerService::getState(const std::string& name, ContainerState* state) {
    if (Status s = CheckOn(); !s.isOk()) return s;
    if (!Exists(name) || !Visible(name))
        return Error(ILinuxContainerService::ERROR_NO_SUCH_CONTAINER, "no container " + name);
    std::lock_guard<std::mutex> l(mu_);
    *state = containers_[name].state;
    return Status::ok();
}

Status LinuxContainerService::start(const std::string& name) {
    if (Status s = CheckOn(); !s.isOk()) return s;
    if (!Exists(name) || !Visible(name))
        return Error(ILinuxContainerService::ERROR_NO_SUCH_CONTAINER, "no container " + name);

    std::lock_guard<std::mutex> l(mu_);
    if (creating_.count(name))
        return Error(ILinuxContainerService::ERROR_INVALID_STATE, name + " is being resized");
    Container& c = containers_[name];
    if (c.state == ContainerState::RUNNING) return Status::ok();
    if (c.state != ContainerState::STOPPED && c.state != ContainerState::ERROR)
        return Error(ILinuxContainerService::ERROR_INVALID_STATE,
                     name + " is " + toString(c.state));
    SetState(name, ContainerState::STARTING);

    /* From the supervisor and the init: the PID, the namespaces, the root, ready */
    int ready[2];
    if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, ready) < 0) {
        SetState(name, ContainerState::ERROR);
        return Error(ILinuxContainerService::ERROR_START_FAILED, "socketpair failed");
    }
    unique_fd ready_rd(ready[0]), ready_wr(ready[1]);

    std::string image = Image(name), mount_point = MountPoint(name);
    mkdir(MountDir().c_str(), 0700);
    Config config = LoadConfig(ConfigPath(name));
    uint32_t base = Idmap(name);
    unique_fd cgroup = CreateCgroup(name, config.limits, base);
    unique_fd supervisor_cgroup = OpenSessionCgroup(name);
    if (cgroup < 0 || supervisor_cgroup < 0) {
        SetState(name, ContainerState::ERROR);
        return Error(ILinuxContainerService::ERROR_START_FAILED, name + ": no cgroup");
    }
    /* The console of the container (stdout and stderr of its init), to logcat */
    int console[2];
    if (pipe2(console, O_CLOEXEC) < 0) {
        SetState(name, ContainerState::ERROR);
        return Error(ILinuxContainerService::ERROR_START_FAILED, "pipe failed");
    }
    unique_fd console_rd(console[0]), console_wr(console[1]);
    std::string fd_arg = std::to_string(ready_wr.get());
    std::string init_arg = config.image_init ? "image" : "minimal";
    std::string console_arg = std::to_string(console_wr.get());
    std::string base_arg = std::to_string(base);
    std::string cgroup_arg = std::to_string(cgroup.get());
    std::string net_arg = NetworkName(config.network);
    char* const argv[] = {const_cast<char*>("linuxcontainerd"), const_cast<char*>("--init"),
                          image.data(), mount_point.data(), const_cast<char*>(name.c_str()),
                          fd_arg.data(), init_arg.data(), console_arg.data(), base_arg.data(),
                          cgroup_arg.data(), net_arg.data(), nullptr};
    /* The supervisor (root of Android) with the sessions: the container gets its own cgroup */
    pid_t pid = CloneAndExec(0, supervisor_cgroup.get(), self_exe_.c_str(), argv,
                             {ready_wr.get(), console_wr.get(), cgroup.get()});
    if (pid < 0) {
        RemoveCgroup(name);
        SetState(name, ContainerState::ERROR);
        return Error(ILinuxContainerService::ERROR_START_FAILED,
                     std::string("clone: ") + strerror(errno));
    }
    ready_wr.reset();
    console_wr.reset();
    std::thread([name, fd = console_rd.release()] {
        FILE* f = fdopen(fd, "r");
        char* line = nullptr;
        size_t len = 0;
        ssize_t n;
        while ((n = getline(&line, &len, f)) > 0) {
            if (line[n - 1] == '\n') line[n - 1] = 0;
            LOG(INFO) << name << "| " << line;
        }
        free(line);
        fclose(f);
    }).detach();
    c.supervisor_pid = pid;
    c.idmap_base = base;

    /*
     * The supervisor reports the PID of the init (as Android sees it), the init
     * reports once the rootfs is set up: a byte that says which init runs
     * (InitKind). Either may exit instead.
     */
    auto read_ready = [&](void* buf, size_t len, size_t max_fds) {
        struct pollfd pfd = {ready_rd.get(), POLLIN, 0};
        if (poll(&pfd, 1, std::chrono::milliseconds(kStartTimeout).count()) <= 0) return false;
        std::vector<int> fds = RecvFds(ready_rd.get(), buf, len, max_fds);
        if (fds.size() != max_fds) {
            for (int fd : fds) close(fd);
            return false;
        }
        for (int fd : fds) (max_fds == 1 ? c.root : c.ns.emplace_back()).reset(fd);
        return true;
    };
    pid_t init = -1;
    char ok = 0;
    c.ns.clear();
    c.root.reset();
    bool started = read_ready(&init, sizeof(init), kNsCount) && init > 0;
    if (started) {
        c.init_pid = init;
        started = read_ready(&ok, 1, 1) && ok >= kInitMinimal && ok <= kInitOther;
    }
    if (!started) {
        kill(pid, SIGKILL);
        if (init > 0) kill(init, SIGKILL);
        SetState(name, ContainerState::ERROR);
        return Error(ILinuxContainerService::ERROR_START_FAILED,
                     name + ": the container init failed (see logcat)");
    }
    c.init_kind = ok;
    {
        ScopedFsId as_root(base, base);
        c.display = CreateDisplaySocket(c.root.get());
        c.desktop_display = BindDisplaySocket(c.root.get(), "wayland-desktop");
    }
    /* Its forwarded ports, with a network of its own */
    if (config.network != Network::SHARED && !config.forwards.empty())
        forwarder_.Start(name, c.ns[kNsNet].get(), config.forwards);
    SetState(name, ContainerState::RUNNING);
    return Status::ok();
}

Status LinuxContainerService::openDisplay(const std::string& name, ScopedFileDescriptor* fd) {
    return OpenDisplaySocket(name, false, fd);
}

Status LinuxContainerService::openDesktopDisplay(const std::string& name,
                                                 ScopedFileDescriptor* fd) {
    return OpenDisplaySocket(name, true, fd);
}

Status LinuxContainerService::OpenDisplaySocket(const std::string& name, bool desktop,
                                                ScopedFileDescriptor* fd) {
    if (Status s = CheckOn(); !s.isOk()) return s;
    if (!Exists(name) || !Visible(name))
        return Error(ILinuxContainerService::ERROR_NO_SUCH_CONTAINER, "no container " + name);
    std::lock_guard<std::mutex> l(mu_);
    Container& c = containers_[name];
    if (c.state != ContainerState::RUNNING)
        return Error(ILinuxContainerService::ERROR_INVALID_STATE, name + " is not running");
    const unique_fd& socket = desktop ? c.desktop_display : c.display;
    if (socket < 0)
        return Error(ILinuxContainerService::ERROR_START_FAILED, name + ": no display socket");
    unique_fd dup(fcntl(socket.get(), F_DUPFD_CLOEXEC, 0));
    if (dup < 0) return Error(ILinuxContainerService::ERROR_START_FAILED, "dup failed");
    *fd = ScopedFileDescriptor(dup.release());
    return Status::ok();
}

Status LinuxContainerService::stop(const std::string& name) {
    if (Status s = CheckOn(); !s.isOk()) return s;
    if (!Exists(name) || !Visible(name))
        return Error(ILinuxContainerService::ERROR_NO_SUCH_CONTAINER, "no container " + name);

    pid_t pid;
    char kind;
    {
        std::lock_guard<std::mutex> l(mu_);
        Container& c = containers_[name];
        if (c.state != ContainerState::RUNNING) return Status::ok();
        pid = c.init_pid;
        kind = c.init_kind;
        SetState(name, ContainerState::STOPPING);
    }
    /* Each init has its signal to power off: systemd SIGRTMIN+3, BusyBox SIGUSR2 */
    kill(pid, kind == kInitSystemd ? kSystemdHalt : kind == kInitBusybox ? SIGUSR2 : SIGTERM);

    /* The reaper sets STOPPED when the init exits; after a while, force it */
    auto deadline = std::chrono::steady_clock::now() +
                    (kind == kInitMinimal ? kStopTimeout : kImageInitStopTimeout);
    for (;;) {
        {
            std::lock_guard<std::mutex> l(mu_);
            if (containers_[name].state == ContainerState::STOPPED) return Status::ok();
        }
        if (std::chrono::steady_clock::now() > deadline) {
            kill(pid, SIGKILL);
            deadline += kStopTimeout;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(100));
    }
}

int LinuxContainerService::RunAndWait(char* const argv[], int stdin_fd) {
    std::unique_lock<std::mutex> l(mu_);
    pid_t pid = CloneAndExec(0, -1, argv[0], argv, {}, stdin_fd);
    if (pid < 0) {
        PLOG(ERROR) << "clone " << argv[0];
        return -1;
    }
    /* Held mu_ since the clone: the reaper sees the helper among helpers_ */
    helpers_.insert(pid);
    helper_cv_.wait(l, [&] { return helper_status_.count(pid) != 0; });
    int status = helper_status_[pid];
    helper_status_.erase(pid);
    return status;
}

Status LinuxContainerService::createContainer(const std::string& name,
                                              const ScopedFileDescriptor& rootfs,
                                              int64_t sizeBytes) {
    if (Status s = CheckOn(); !s.isOk()) return s;
    if (!ValidName(name))
        return Error(ILinuxContainerService::ERROR_CREATE_FAILED, "invalid name " + name);
    if (sizeBytes < kMinSize || sizeBytes > kMaxSize)
        return Error(ILinuxContainerService::ERROR_CREATE_FAILED, "invalid size");
    {
        std::lock_guard<std::mutex> l(mu_);
        if (Exists(name) || creating_.count(name))
            return Error(ILinuxContainerService::ERROR_EXISTS, name + " exists");
        creating_.insert(name);
    }
    auto done = [&] {
        std::lock_guard<std::mutex> l(mu_);
        creating_.erase(name);
    };

    /* Built aside, under a name no one lists, and renamed when complete */
    std::string tmp = dir_ + "/." + name + ".img.new";
    unlink(tmp.c_str());
    auto fail = [&](const std::string& msg) {
        unlink(tmp.c_str());
        done();
        return Error(ILinuxContainerService::ERROR_CREATE_FAILED, name + ": " + msg);
    };
    {
        unique_fd fd(open(tmp.c_str(), O_RDWR | O_CREAT | O_EXCL | O_CLOEXEC, 0600));
        if (fd < 0 || ftruncate(fd.get(), sizeBytes) < 0)
            return fail(std::string("image: ") + strerror(errno));
    }
    std::string label = name.substr(0, 16);
    char* const mkfs[] = {const_cast<char*>("/system/bin/mke2fs"), const_cast<char*>("-q"),
                          const_cast<char*>("-t"), const_cast<char*>("ext4"),
                          const_cast<char*>("-L"), label.data(), tmp.data(), nullptr};
    if (RunAndWait(mkfs, -1) != 0) return fail("mke2fs failed");

    mkdir(MountDir().c_str(), 0700);
    std::string mount_point = MountDir() + "/.create-" + name;
    char* const extract[] = {const_cast<char*>(self_exe_.c_str()), const_cast<char*>("--extract"),
                             tmp.data(), mount_point.data(), nullptr};
    int status = RunAndWait(extract, rootfs.get());
    rmdir(mount_point.c_str());
    if (status != 0) return fail("extracting the root filesystem failed (see logcat)");

    /* Its owner: the Android user creating it (the first one for root and the shell) */
    Config config = LoadConfig(ConfigPath(name));
    config.owner = std::max(CallerUser(), 0);
    if (!SaveConfig(ConfigPath(name), config)) return fail("cannot save its settings");
    if (rename(tmp.c_str(), Image(name).c_str()) < 0) {
        unlink(ConfigPath(name).c_str());
        return fail(std::string("rename: ") + strerror(errno));
    }
    done();
    LOG(INFO) << name << ": created";
    return Status::ok();
}

Status LinuxContainerService::getDiskUsage(const std::string& name, DiskUsage* usage) {
    if (Status s = CheckOn(); !s.isOk()) return s;
    if (!Exists(name) || !Visible(name))
        return Error(ILinuxContainerService::ERROR_NO_SUCH_CONTAINER, "no container " + name);
    struct stat st;
    if (stat(Image(name).c_str(), &st) < 0)
        return Error(ILinuxContainerService::ERROR_NO_SUCH_CONTAINER, name + ": " + strerror(errno));
    /* The image is sparse: the blocks it has are what it takes */
    usage->usedBytes = static_cast<int64_t>(st.st_blocks) * 512;
    usage->sizeBytes = st.st_size;
    return Status::ok();
}

/*
 * The filesystem checked (resize2fs wants it), then made larger (the image
 * first) or smaller (the image last). The image stays sparse.
 */
Status LinuxContainerService::resizeContainer(const std::string& name, int64_t sizeBytes) {
    if (Status s = CheckOn(); !s.isOk()) return s;
    if (!Exists(name) || !Visible(name))
        return Error(ILinuxContainerService::ERROR_NO_SUCH_CONTAINER, "no container " + name);
    if (sizeBytes < kMinSize || sizeBytes > kMaxSize)
        return Error(ILinuxContainerService::ERROR_RESIZE_FAILED, "invalid size");
    sizeBytes &= ~int64_t{4095};
    {
        std::lock_guard<std::mutex> l(mu_);
        ContainerState state = containers_[name].state;
        if (state != ContainerState::STOPPED && state != ContainerState::ERROR)
            return Error(ILinuxContainerService::ERROR_INVALID_STATE,
                         name + " is " + toString(state) + ": stop it first");
        if (creating_.count(name))
            return Error(ILinuxContainerService::ERROR_INVALID_STATE, name + " is busy");
        creating_.insert(name);
    }
    auto done = [&] {
        std::lock_guard<std::mutex> l(mu_);
        creating_.erase(name);
    };
    auto fail = [&](const std::string& msg) {
        done();
        return Error(ILinuxContainerService::ERROR_RESIZE_FAILED, name + ": " + msg);
    };
    std::string image = Image(name);
    struct stat st;
    if (stat(image.c_str(), &st) < 0) return fail(strerror(errno));
    if (sizeBytes == st.st_size) {
        done();
        return Status::ok();
    }

    /* -p: repairs what is safe to; 1 is "errors corrected" */
    char* const fsck[] = {const_cast<char*>("/system/bin/e2fsck"), const_cast<char*>("-f"),
                          const_cast<char*>("-p"), image.data(), nullptr};
    int status = RunAndWait(fsck, -1);
    if (status != 0 && !(WIFEXITED(status) && WEXITSTATUS(status) == 1))
        return fail("the filesystem has errors e2fsck cannot fix by itself");

    std::string size = std::to_string(sizeBytes / 1024) + "K";
    char* const resize[] = {const_cast<char*>("/system/bin/resize2fs"), image.data(), size.data(),
                            nullptr};
    if (sizeBytes > st.st_size) {
        if (truncate(image.c_str(), sizeBytes) < 0) return fail(strerror(errno));
        if (RunAndWait(resize, -1) != 0) {
            truncate(image.c_str(), st.st_size);
            return fail("resize2fs failed");
        }
    } else {
        if (RunAndWait(resize, -1) != 0)
            return fail("its files do not fit in " + std::to_string(sizeBytes >> 20) + " MB");
        if (truncate(image.c_str(), sizeBytes) < 0) return fail(strerror(errno));
    }
    done();
    LOG(INFO) << name << ": resized from " << (st.st_size >> 20) << " to " << (sizeBytes >> 20)
              << " MB";
    return Status::ok();
}

Status LinuxContainerService::deleteContainer(const std::string& name) {
    if (Status s = CheckOn(); !s.isOk()) return s;
    if (!Exists(name) || !Visible(name))
        return Error(ILinuxContainerService::ERROR_NO_SUCH_CONTAINER, "no container " + name);
    std::lock_guard<std::mutex> l(mu_);
    ContainerState state = containers_[name].state;
    if (state != ContainerState::STOPPED && state != ContainerState::ERROR)
        return Error(ILinuxContainerService::ERROR_INVALID_STATE, name + " is " + toString(state));
    if (creating_.count(name))
        return Error(ILinuxContainerService::ERROR_INVALID_STATE, name + " is busy");
    if (unlink(Image(name).c_str()) < 0)
        return Error(ILinuxContainerService::ERROR_INVALID_STATE,
                     name + ": " + strerror(errno));
    unlink(ConfigPath(name).c_str());
    containers_.erase(name);
    LOG(INFO) << name << ": deleted";
    return Status::ok();
}

Status LinuxContainerService::WithFiles(const std::string& name, const std::string& user,
                                        const std::function<int(UserFiles&)>& fn) {
    if (Status s = CheckOn(); !s.isOk()) return s;
    if (!Exists(name) || !Visible(name))
        return Error(ILinuxContainerService::ERROR_NO_SUCH_CONTAINER, "no container " + name);
    if (!ValidUser(user))
        return Error(ILinuxContainerService::ERROR_FILE, "invalid user " + user);
    unique_fd root;
    uint32_t base;
    {
        std::lock_guard<std::mutex> l(mu_);
        Container& c = containers_[name];
        if (c.state != ContainerState::RUNNING)
            return Error(ILinuxContainerService::ERROR_INVALID_STATE, name + " is not running");
        /* The root of the container, as its init sees it */
        root.reset(fcntl(c.root.get(), F_DUPFD_CLOEXEC, 0));
        base = c.idmap_base;
    }
    uid_t uid;
    gid_t gid;
    if (root < 0 || !LookupUser(root.get(), user, &uid, &gid))
        return Error(ILinuxContainerService::ERROR_FILE, name + ": no user " + user);
    /* The ids of the container are base... on the host */
    UserFiles files(root.get(), base + uid, base + gid);
    if (!files.ok())
        return Error(ILinuxContainerService::ERROR_FILE, name + ": cannot act as " + user);
    if (int err = fn(files)) {
        return Status::fromServiceSpecificErrorWithMessage(ILinuxContainerService::ERROR_FILE,
                                                strerror(err));
    }
    return Status::ok();
}

namespace {

::aidl::linuxcontainer::FileEntry ToEntry(const FileInfo& info) {
    ::aidl::linuxcontainer::FileEntry e;
    e.name = info.name;
    e.directory = info.directory;
    e.size = info.size;
    e.mtimeMillis = info.mtime_ms;
    e.writable = info.writable;
    return e;
}

}  // namespace

Status LinuxContainerService::listFiles(
        const std::string& name, const std::string& user, const std::string& path,
        std::vector<::aidl::linuxcontainer::FileEntry>* entries) {
    return WithFiles(name, user, [&](UserFiles& files) {
        std::vector<FileInfo> infos;
        int err = files.List(path, &infos);
        for (const FileInfo& i : infos) entries->push_back(ToEntry(i));
        return err;
    });
}

Status LinuxContainerService::statFile(const std::string& name, const std::string& user,
                                       const std::string& path,
                                       ::aidl::linuxcontainer::FileEntry* entry) {
    return WithFiles(name, user, [&](UserFiles& files) {
        FileInfo info;
        int err = files.Stat(path, &info);
        if (!err) *entry = ToEntry(info);
        return err;
    });
}

Status LinuxContainerService::openFile(const std::string& name, const std::string& user,
                                       const std::string& path, const std::string& mode,
                                       ScopedFileDescriptor* fd) {
    int flags;
    if (mode == "r") flags = O_RDONLY;
    else if (mode == "w" || mode == "wt") flags = O_WRONLY | O_CREAT | O_TRUNC;
    else if (mode == "wa") flags = O_WRONLY | O_CREAT | O_APPEND;
    else if (mode == "rw") flags = O_RDWR | O_CREAT;
    else if (mode == "rwt") flags = O_RDWR | O_CREAT | O_TRUNC;
    else return Error(ILinuxContainerService::ERROR_FILE, "invalid mode " + mode);
    return WithFiles(name, user, [&](UserFiles& files) {
        unique_fd out;
        int err = files.Open(path, flags, &out);
        if (!err) *fd = ScopedFileDescriptor(out.release());
        return err;
    });
}

Status LinuxContainerService::createFile(const std::string& name, const std::string& user,
                                         const std::string& path, bool directory) {
    return WithFiles(name, user,
                     [&](UserFiles& files) { return files.Create(path, directory); });
}

Status LinuxContainerService::deleteFile(const std::string& name, const std::string& user,
                                         const std::string& path) {
    return WithFiles(name, user, [&](UserFiles& files) { return files.Delete(path); });
}

Status LinuxContainerService::renameFile(const std::string& name, const std::string& user,
                                         const std::string& from, const std::string& to) {
    return WithFiles(name, user, [&](UserFiles& files) { return files.Rename(from, to); });
}

Status LinuxContainerService::getConfig(
        const std::string& name, ::aidl::linuxcontainer::ContainerConfig* out) {
    if (Status s = CheckOn(); !s.isOk()) return s;
    if (!Exists(name) || !Visible(name))
        return Error(ILinuxContainerService::ERROR_NO_SUCH_CONTAINER, "no container " + name);
    Config config = LoadConfig(ConfigPath(name));
    out->imageInit = config.image_init;
    out->memoryMaxBytes = config.limits.memory_max;
    out->swapMaxBytes = config.limits.swap_max;
    out->pidsMax = static_cast<int32_t>(config.limits.pids_max);
    out->network = config.network;
    out->ports.clear();
    for (const Forward& f : config.forwards)
        out->ports.push_back({.hostPort = f.host, .containerPort = f.container});
    return Status::ok();
}

Status LinuxContainerService::setConfig(
        const std::string& name, const ::aidl::linuxcontainer::ContainerConfig& in) {
    if (Status s = CheckOn(); !s.isOk()) return s;
    if (!Exists(name) || !Visible(name))
        return Error(ILinuxContainerService::ERROR_NO_SUCH_CONTAINER, "no container " + name);
    Limits all = DefaultLimits();
    /* All the RAM is the most: DefaultLimits is 40% of it */
    int64_t ram = all.memory_max / 40 * 100;
    if (in.memoryMaxBytes < kMinMemory || in.memoryMaxBytes > ram || in.swapMaxBytes < 0 ||
        in.swapMaxBytes > ram || in.pidsMax < kMinPids)
        return Error(ILinuxContainerService::ERROR_INVALID_STATE, name + ": invalid limits");
    Config config = LoadConfig(ConfigPath(name));  // its owner and users stay
    config.image_init = in.imageInit;
    config.limits = Limits{in.memoryMaxBytes, in.swapMaxBytes, in.pidsMax};
    /* An enum of AIDL carries any value of its type */
    auto networks = ndk::enum_range<Network>();
    if (std::find(networks.begin(), networks.end(), in.network) == networks.end())
        return Error(ILinuxContainerService::ERROR_INVALID_STATE, name + ": invalid network");
    config.network = in.network;
    config.forwards.clear();
    for (const PortForward& p : in.ports) {
        if (p.hostPort < 1 || p.hostPort > 65535 || p.containerPort < 1 || p.containerPort > 65535)
            return Error(ILinuxContainerService::ERROR_INVALID_STATE, name + ": invalid port");
        config.forwards.push_back(
                {static_cast<uint16_t>(p.hostPort), static_cast<uint16_t>(p.containerPort)});
    }
    if (!SaveConfig(ConfigPath(name), config))
        return Error(ILinuxContainerService::ERROR_INVALID_STATE, name + ": cannot save");
    std::lock_guard<std::mutex> l(mu_);
    if (containers_[name].state == ContainerState::RUNNING) ApplyLimits(name, config.limits);
    LOG(INFO) << name << ": init " << (config.image_init ? "image" : "minimal") << ", memory "
              << config.limits.memory_max << ", swap " << config.limits.swap_max << ", pids "
              << config.limits.pids_max;
    return Status::ok();
}

Status LinuxContainerService::openTerminal(const std::string& name, const std::string& user,
                                           const std::optional<std::string>& command,
                                           int32_t cols, int32_t rows,
                                           TerminalSession* session) {
    if (Status s = CheckOn(); !s.isOk()) return s;
    if (!Exists(name) || !Visible(name))
        return Error(ILinuxContainerService::ERROR_NO_SUCH_CONTAINER, "no container " + name);
    if (!ValidUser(user))
        return Error(ILinuxContainerService::ERROR_TERMINAL_FAILED, "invalid user " + user);

    std::lock_guard<std::mutex> l(mu_);
    Container& c = containers_[name];
    if (c.state != ContainerState::RUNNING)
        return Error(ILinuxContainerService::ERROR_INVALID_STATE, name + " is not running");

    /* The pseudo-terminal lives in the devpts instance of the container */
    int master_fd;
    {
        /* Its terminal is the root's of the container (as its devpts maps it) */
        ScopedFsId as_root(c.idmap_base, c.idmap_base);
        master_fd = OpenInContainer(c.root.get(), "/dev/pts/ptmx", O_RDWR | O_NOCTTY);
    }
    if (master_fd < 0)
        return Error(ILinuxContainerService::ERROR_TERMINAL_FAILED,
                     std::string("open /dev/pts/ptmx: ") + strerror(-master_fd));
    unique_fd master(master_fd);
    int unlock = 0, ptn = -1;
    if (ioctl(master.get(), TIOCSPTLCK, &unlock) < 0 || ioctl(master.get(), TIOCGPTN, &ptn) < 0)
        return Error(ILinuxContainerService::ERROR_TERMINAL_FAILED, "pty setup failed");
    struct winsize ws = {};
    ws.ws_col = static_cast<unsigned short>(cols > 0 ? cols : 80);
    ws.ws_row = static_cast<unsigned short>(rows > 0 ? rows : 24);
    ioctl(master.get(), TIOCSWINSZ, &ws);

    std::vector<int> keep;
    std::string fds_arg = AttachFds(c.ns, c.root.get(), &keep);
    std::string pts_arg = std::to_string(ptn);
    std::string user_arg = user;
    std::string command_arg = command.value_or("");
    char* const argv[] = {const_cast<char*>("linuxcontainerd"), const_cast<char*>("--attach"),
                          fds_arg.data(), pts_arg.data(), user_arg.data(),
                          command ? command_arg.data() : nullptr, nullptr};
    unique_fd cgroup = OpenAttachCgroup(name);
    if (cgroup < 0)
        return Error(ILinuxContainerService::ERROR_TERMINAL_FAILED, name + ": no cgroup");
    pid_t pid = CloneAndExec(0, cgroup.get(), self_exe_.c_str(), argv, keep);
    if (pid < 0)
        return Error(ILinuxContainerService::ERROR_TERMINAL_FAILED,
                     std::string("fork: ") + strerror(errno));

    int id = next_session_++;
    sessions_[pid] = id;
    session->id = id;
    session->pty = ScopedFileDescriptor(master.release());
    LOG(INFO) << name << ": session " << id << " for " << user << " on pts " << ptn;
    return Status::ok();
}

Status LinuxContainerService::listUsers(const std::string& name,
                                         std::vector<std::string>* users) {
    if (Status s = CheckOn(); !s.isOk()) return s;
    if (!Exists(name) || !Visible(name))
        return Error(ILinuxContainerService::ERROR_NO_SUCH_CONTAINER, "no container " + name);
    unique_fd root;
    {
        std::lock_guard<std::mutex> l(mu_);
        Container& c = containers_[name];
        if (c.state == ContainerState::RUNNING) root.reset(fcntl(c.root.get(), F_DUPFD_CLOEXEC, 0));
    }
    Config config = LoadConfig(ConfigPath(name));
    {
        if (root >= 0) {
            std::vector<std::string> seen = ListUsers(root.get());
            /* Kept for when it is stopped */
            if (seen != config.users) {
                config.users = seen;
                SaveConfig(ConfigPath(name), config);
            }
        }
    }
    *users = config.users;
    return Status::ok();
}

Status LinuxContainerService::RunAsRoot(const std::string& name,
                                        const std::vector<std::string>& program,
                                        const std::string& input) {
    int in[2], out[2];
    if (pipe2(in, O_CLOEXEC) < 0) return Error(ILinuxContainerService::ERROR_USERS, "pipe failed");
    unique_fd in_rd(in[0]), in_wr(in[1]);
    if (pipe2(out, O_CLOEXEC) < 0) return Error(ILinuxContainerService::ERROR_USERS, "pipe failed");
    unique_fd out_rd(out[0]), out_wr(out[1]);
    pid_t pid;
    {
        std::lock_guard<std::mutex> l(mu_);
        Container& c = containers_[name];
        if (c.state != ContainerState::RUNNING)
            return Error(ILinuxContainerService::ERROR_INVALID_STATE, name + " is not running");
        unique_fd cgroup = OpenAttachCgroup(name);
        if (cgroup < 0) return Error(ILinuxContainerService::ERROR_USERS, name + ": no cgroup");
        std::vector<int> keep;
        std::vector<std::string> strings = {"linuxcontainerd", "--attach",
                                            AttachFds(c.ns, c.root.get(), &keep), "-", "root"};
        strings.insert(strings.end(), program.begin(), program.end());
        std::vector<char*> argv;
        for (std::string& arg : strings) argv.push_back(arg.data());
        argv.push_back(nullptr);
        pid = CloneAndExec(0, cgroup.get(), self_exe_.c_str(), argv.data(), keep, in_rd.get(),
                           out_wr.get());
        if (pid < 0)
            return Error(ILinuxContainerService::ERROR_USERS,
                         std::string("fork: ") + strerror(errno));
        /* Held mu_ since the clone: the reaper sees it among helpers_ */
        helpers_.insert(pid);
    }
    in_rd.reset();
    out_wr.reset();
    ::android::base::WriteFully(in_wr.get(), input.data(), input.size());
    in_wr.reset();
    std::string output;
    ::android::base::ReadFdToString(out_rd.get(), &output);
    int status;
    {
        std::unique_lock<std::mutex> l(mu_);
        helper_cv_.wait(l, [&] { return helper_status_.count(pid) != 0; });
        status = helper_status_[pid];
        helper_status_.erase(pid);
    }
    if (WIFEXITED(status) && WEXITSTATUS(status) == 0) return Status::ok();
    /* What it said last, or its status */
    std::string said = ::android::base::Trim(
            ::android::base::Split(::android::base::Trim(output), "\n").back());
    LOG(WARNING) << name << ": " << program[0] << ": status " << status << ": " << said;
    return Error(ILinuxContainerService::ERROR_USERS,
                 said.empty() ? program[0] + ": exit status " + std::to_string(WEXITSTATUS(status))
                              : said);
}

Status LinuxContainerService::UserRoot(const std::string& name, const std::string& user,
                                       bool root_ok, unique_fd* root) {
    if (Status s = CheckOn(); !s.isOk()) return s;
    if (!Exists(name) || !Visible(name))
        return Error(ILinuxContainerService::ERROR_NO_SUCH_CONTAINER, "no container " + name);
    if (!user.empty() && (!ValidUser(user) || (user == "root" && !root_ok)))
        return Error(ILinuxContainerService::ERROR_USERS, "invalid user " + user);
    std::lock_guard<std::mutex> l(mu_);
    Container& c = containers_[name];
    if (c.state != ContainerState::RUNNING)
        return Error(ILinuxContainerService::ERROR_INVALID_STATE, name + " is not running");
    root->reset(fcntl(c.root.get(), F_DUPFD_CLOEXEC, 0));
    return Status::ok();
}

namespace {

bool HasUser(int root_fd, const std::string& user) {
    std::vector<std::string> users = ListUsers(root_fd);
    return std::find(users.begin(), users.end(), user) != users.end();
}

bool IsAdmin(int root_fd, const std::string& user) {
    for (const AdminGroup& g : ReadAdminGroups(root_fd))
        if (std::find(g.members.begin(), g.members.end(), user) != g.members.end()) return true;
    return false;
}

/* The first of the programs NAMES the container has: its path and the name found */
std::pair<std::string, std::string> FindFirst(int root_fd, std::initializer_list<const char*> names) {
    for (const char* n : names)
        if (std::string path = FindProgram(root_fd, n); !path.empty()) return {path, n};
    return {};
}

Status Missing(const std::string& what) {
    return Error(ILinuxContainerService::ERROR_USERS, "the container has no " + what);
}

}  // namespace

/* The password of USER: chpasswd, or none (passwd -d) if empty */
Status LinuxContainerService::SetPassword(const std::string& name, int root_fd,
                                          const std::string& user, const std::string& password) {
    if (password.empty()) {
        std::string passwd = FindProgram(root_fd, "passwd");
        if (passwd.empty()) return Missing("passwd");
        return RunAsRoot(name, {passwd, "-d", user}, "");
    }
    std::string chpasswd = FindProgram(root_fd, "chpasswd");
    if (chpasswd.empty()) return Missing("chpasswd");
    return RunAsRoot(name, {chpasswd}, user + ":" + password + "\n");
}

/* Into the first group of the administrators the container has, or out of all of them */
Status LinuxContainerService::SetAdmin(const std::string& name, int root_fd,
                                       const std::string& user, bool admin) {
    std::vector<AdminGroup> groups = ReadAdminGroups(root_fd);
    if (admin) {
        if (groups.empty()) return Missing("group of administrators (sudo, wheel, admin)");
        if (IsAdmin(root_fd, user)) return Status::ok();
        auto [tool, kind] = FindFirst(root_fd, {"usermod", "addgroup"});
        if (tool.empty()) return Missing("usermod or addgroup");
        Status s = kind == "usermod" ? RunAsRoot(name, {tool, "-aG", groups[0].name, user}, "")
                                     : RunAsRoot(name, {tool, user, groups[0].name}, "");
        if (!s.isOk()) return s;
    } else {
        auto [tool, kind] = FindFirst(root_fd, {"gpasswd", "delgroup"});
        for (const AdminGroup& g : groups) {
            if (std::find(g.members.begin(), g.members.end(), user) == g.members.end()) continue;
            if (tool.empty()) return Missing("gpasswd or delgroup");
            Status s = kind == "gpasswd" ? RunAsRoot(name, {tool, "-d", user, g.name}, "")
                                         : RunAsRoot(name, {tool, user, g.name}, "");
            if (!s.isOk()) return s;
        }
    }
    if (IsAdmin(root_fd, user) != admin)
        return Error(ILinuxContainerService::ERROR_USERS, user + ": the groups did not change");
    return Status::ok();
}

Status LinuxContainerService::getUsers(const std::string& name,
                                        std::vector<::aidl::linuxcontainer::ContainerUser>* users) {
    unique_fd root;
    if (Status s = UserRoot(name, "", false, &root); !s.isOk()) return s;
    *users = ReadAccounts(root.get());
    return Status::ok();
}

/* With its home; the shell: bash if the container has it (useradd's default is often sh) */
Status LinuxContainerService::addUser(const std::string& name, const std::string& user,
                                       const std::string& password, bool admin) {
    unique_fd root;
    if (Status s = UserRoot(name, user, false, &root); !s.isOk()) return s;
    if (HasUser(root.get(), user))
        return Error(ILinuxContainerService::ERROR_USERS, user + " exists");
    auto [tool, kind] = FindFirst(root.get(), {"useradd", "adduser"});
    if (tool.empty()) return Missing("useradd or adduser");
    std::string shell = FindProgram(root.get(), "bash");
    if (shell.empty()) shell = "/bin/sh";
    Status s = kind == "useradd" ? RunAsRoot(name, {tool, "-m", "-s", shell, user}, "")
                                 : RunAsRoot(name, {tool, "-D", "-s", shell, user}, "");
    if (!s.isOk()) return s;
    if (!HasUser(root.get(), user))
        return Error(ILinuxContainerService::ERROR_USERS, user + " was not created");
    if (!password.empty()) {
        if (Status p = SetPassword(name, root.get(), user, password); !p.isOk()) return p;
    }
    return admin ? SetAdmin(name, root.get(), user, true) : Status::ok();
}

Status LinuxContainerService::setUserPassword(const std::string& name, const std::string& user,
                                               const std::string& password) {
    unique_fd root;
    if (Status s = UserRoot(name, user, true, &root); !s.isOk()) return s;
    return SetPassword(name, root.get(), user, password);
}

Status LinuxContainerService::setUserAdmin(const std::string& name, const std::string& user,
                                            bool admin) {
    unique_fd root;
    if (Status s = UserRoot(name, user, false, &root); !s.isOk()) return s;
    return SetAdmin(name, root.get(), user, admin);
}

/* Gone, with its home: what the tools say does not matter if it is gone (userdel warns of a mail spool) */
Status LinuxContainerService::deleteUser(const std::string& name, const std::string& user) {
    unique_fd root;
    if (Status s = UserRoot(name, user, false, &root); !s.isOk()) return s;
    auto [tool, kind] = FindFirst(root.get(), {"userdel", "deluser"});
    if (tool.empty()) return Missing("userdel or deluser");
    Status s = kind == "userdel" ? RunAsRoot(name, {tool, "-r", user}, "")
                                 : RunAsRoot(name, {tool, "--remove-home", user}, "");
    if (!HasUser(root.get(), user)) return Status::ok();
    return s.isOk() ? Error(ILinuxContainerService::ERROR_USERS, user + " was not deleted")
                    : std::move(s);
}

Status LinuxContainerService::registerCallback(const std::shared_ptr<ILinuxContainerCallback>& callback) {
    if (Status s = CheckCaller(); !s.isOk()) return s;
    std::lock_guard<std::mutex> l(mu_);
    callbacks_.push_back({callback, CallerUser()});
    return Status::ok();
}

Status LinuxContainerService::unregisterCallback(const std::shared_ptr<ILinuxContainerCallback>& callback) {
    if (Status s = CheckCaller(); !s.isOk()) return s;
    std::lock_guard<std::mutex> l(mu_);
    ndk::SpAIBinder binder = callback->asBinder();
    std::erase_if(callbacks_, [&](const Listener& l) {
        return l.callback->asBinder().get() == binder.get();
    });
    return Status::ok();
}

void LinuxContainerService::StartReaper() {
    std::thread([this] { Reaper(); }).detach();
}

/* SIGCHLD is blocked in every thread of the daemon: it is taken here */
void LinuxContainerService::Reaper() {
    sigset_t set;
    sigemptyset(&set);
    sigaddset(&set, SIGCHLD);
    for (;;) {
        siginfo_t info;
        if (sigwaitinfo(&set, &info) < 0) continue;
        int status;
        pid_t pid;
        while ((pid = waitpid(-1, &status, WNOHANG)) > 0) {
            std::lock_guard<std::mutex> l(mu_);
            if (helpers_.erase(pid)) {
                helper_status_[pid] = status;
                helper_cv_.notify_all();
                continue;
            }
            if (auto s = sessions_.find(pid); s != sessions_.end()) {
                int id = s->second;
                sessions_.erase(s);
                LOG(INFO) << "session " << id << " ended, status " << status;
                Notify([&](const std::shared_ptr<ILinuxContainerCallback>& cb) {
                    cb->onSessionEnded(id, status);
                });
                continue;
            }
            for (auto& [name, c] : containers_) {
                if (c.supervisor_pid != pid) continue;
                c.supervisor_pid = -1;
                c.init_pid = -1;
                forwarder_.Stop(name);
                c.ns.clear();
                c.root.reset();
                c.display.reset();
                c.desktop_display.reset();
                LOG(INFO) << name << ": init exited, status " << status;
                RemoveCgroup(name);
                if (c.state != ContainerState::STARTING)
                    SetState(name, ContainerState::STOPPED);
                break;
            }
        }
    }
}

}  // namespace linuxcontainerd
