/*
 * Processes of linuxcontainerd that run in the namespaces of a container. The
 * daemon (multithreaded, Binder) only clones and executes itself again: these
 * modes start single-threaded, where mounts, pivot_root and setns are safe.
 *
 *   linuxcontainerd --init ROOTFS HOSTNAME READY_FD
 *       PID 1 of a new container, cloned in new mount, PID, UTS and IPC
 *       namespaces: sets up the root filesystem, pivots into it, reports on
 *       READY_FD and reaps processes until SIGTERM.
 *   linuxcontainerd --attach INIT_PID PTS USER
 *       Enters the namespaces of the container of INIT_PID and starts a login
 *       session for USER on /dev/pts/PTS of the container; exits with it.
 */
#include "runtime.h"

#include <errno.h>
#include <stdarg.h>
#include <fcntl.h>
#include <grp.h>
#include <sched.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mount.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <termios.h>
#include <time.h>
#include <unistd.h>

#include <linux/capability.h>

#include <string>

namespace linuxcontainer {

namespace {

void Log(const char* fmt, ...) __attribute__((format(printf, 1, 2)));
void Log(const char* fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    fprintf(stderr, "linuxcontainerd: ");
    vfprintf(stderr, fmt, ap);
    fprintf(stderr, "\n");
    va_end(ap);
}

bool MountOrLog(const char* src, const std::string& dst, const char* type,
                unsigned long flags, const char* data = nullptr) {
    if (mount(src, dst.c_str(), type, flags, data) == 0) return true;
    Log("mount %s on %s: %s", src ? src : "(none)", dst.c_str(), strerror(errno));
    return false;
}

void WriteFile(const std::string& path, const std::string& content) {
    int fd = open(path.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0) {
        Log("open %s: %s", path.c_str(), strerror(errno));
        return;
    }
    if (write(fd, content.data(), content.size()) < 0) Log("write %s: %s", path.c_str(), strerror(errno));
    close(fd);
}

/* A device node of the host, bound on an empty file of the container's /dev */
bool BindDevice(const std::string& dev, const char* name) {
    std::string dst = dev + "/" + name;
    int fd = open(dst.c_str(), O_WRONLY | O_CREAT | O_CLOEXEC, 0666);
    if (fd >= 0) close(fd);
    return MountOrLog((std::string("/dev/") + name).c_str(), dst, nullptr, MS_BIND);
}

/*
 * Capabilities a container process must not have: they act on the host as a
 * whole (kernel modules, clock, reboot, raw I/O, MAC policy, kexec, BPF...).
 */
void DropHostCapabilities() {
    static const int kDrop[] = {
            CAP_SYS_MODULE, CAP_SYS_RAWIO,  CAP_SYS_TIME,   CAP_SYS_BOOT,
            CAP_MAC_ADMIN,  CAP_MAC_OVERRIDE, CAP_SYSLOG,   CAP_WAKE_ALARM,
            CAP_BLOCK_SUSPEND, CAP_AUDIT_CONTROL, CAP_SYS_PACCT, CAP_BPF,
            CAP_PERFMON,    CAP_LINUX_IMMUTABLE,
    };
    for (int cap : kDrop) prctl(PR_CAPBSET_DROP, cap, 0, 0, 0);
}

bool SetupRootfs(const std::string& root, const std::string& hostname) {
    /* Nothing of what follows may leak back into the namespace of Android */
    if (!MountOrLog(nullptr, "/", nullptr, MS_REC | MS_PRIVATE)) return false;
    /*
     * pivot_root needs the root to be a mount point; /data is nosuid, and the
     * container needs setuid programs (su, sudo): on this bind only
     */
    if (!MountOrLog(root.c_str(), root, nullptr, MS_BIND | MS_REC)) return false;
    if (!MountOrLog(nullptr, root, nullptr, MS_BIND | MS_REMOUNT | MS_NODEV)) return false;

    const unsigned long kNoExec = MS_NOSUID | MS_NODEV | MS_NOEXEC;
    MountOrLog("proc", root + "/proc", "proc", kNoExec);
    MountOrLog("sysfs", root + "/sys", "sysfs", kNoExec | MS_RDONLY);
    MountOrLog("cgroup2", root + "/sys/fs/cgroup", "cgroup2", kNoExec);

    const std::string dev = root + "/dev";
    if (!MountOrLog("tmpfs", dev, "tmpfs", MS_NOSUID | MS_NOEXEC, "mode=755,size=65536k"))
        return false;
    for (const char* name : {"null", "zero", "full", "random", "urandom", "tty"})
        BindDevice(dev, name);
    mkdir((dev + "/pts").c_str(), 0755);
    mkdir((dev + "/shm").c_str(), 01777);
    if (!MountOrLog("devpts", dev + "/pts", "devpts", MS_NOSUID | MS_NOEXEC,
                    "newinstance,ptmxmode=0666,mode=620,gid=5"))
        return false;
    symlink("pts/ptmx", (dev + "/ptmx").c_str());
    symlink("/proc/self/fd", (dev + "/fd").c_str());
    symlink("/proc/self/fd/0", (dev + "/stdin").c_str());
    symlink("/proc/self/fd/1", (dev + "/stdout").c_str());
    symlink("/proc/self/fd/2", (dev + "/stderr").c_str());
    MountOrLog("tmpfs", dev + "/shm", "tmpfs", MS_NOSUID | MS_NODEV, "mode=1777");
    MountOrLog("tmpfs", root + "/run", "tmpfs", MS_NOSUID | MS_NODEV, "mode=755");
    MountOrLog("tmpfs", root + "/tmp", "tmpfs", MS_NOSUID | MS_NODEV, "mode=1777");

    /* The network is the one of Android, which has no resolv.conf to share */
    WriteFile(root + "/etc/resolv.conf", "nameserver 1.1.1.1\nnameserver 9.9.9.9\n");
    WriteFile(root + "/etc/hostname", hostname + "\n");
    WriteFile(root + "/etc/hosts",
              "127.0.0.1\tlocalhost\n127.0.1.1\t" + hostname + "\n::1\t\tlocalhost ip6-localhost\n");
    sethostname(hostname.c_str(), hostname.size());

    /* pivot_root, not chroot: setns() into this namespace lands in the rootfs */
    if (chdir(root.c_str()) < 0) return false;
    mkdir(".oldroot", 0700);
    if (syscall(SYS_pivot_root, ".", ".oldroot") < 0) {
        Log("pivot_root: %s", strerror(errno));
        return false;
    }
    chdir("/");
    if (umount2("/.oldroot", MNT_DETACH) < 0) Log("umount oldroot: %s", strerror(errno));
    rmdir("/.oldroot");
    return true;
}

void NoopHandler(int) {}

/* Reaps every process; on SIGTERM ends them all, then itself */
[[noreturn]] void InitLoop() {
    sigset_t set;
    sigemptyset(&set);
    sigaddset(&set, SIGCHLD);
    sigaddset(&set, SIGTERM);
    sigaddset(&set, SIGINT);
    /*
     * The init of a PID namespace gets from its parent namespace only the
     * signals it has a handler for: install one, then take them synchronously
     */
    struct sigaction sa = {};
    sa.sa_handler = NoopHandler;
    sigaction(SIGCHLD, &sa, nullptr);
    sigaction(SIGTERM, &sa, nullptr);
    sigaction(SIGINT, &sa, nullptr);
    sigprocmask(SIG_BLOCK, &set, nullptr);

    for (;;) {
        siginfo_t info;
        if (sigwaitinfo(&set, &info) < 0) continue;
        while (waitpid(-1, nullptr, WNOHANG) > 0) {
        }
        if (info.si_signo == SIGCHLD) continue;

        kill(-1, SIGTERM);
        for (int i = 0; i < 50; i++) {
            while (waitpid(-1, nullptr, WNOHANG) > 0) {
            }
            if (kill(-1, 0) < 0 && errno == ESRCH) break;
            usleep(100 * 1000);
        }
        kill(-1, SIGKILL);
        while (waitpid(-1, nullptr, 0) > 0) {
        }
        _exit(0);
    }
}

}  // namespace

int RunContainerInit(int argc, char** argv) {
    if (argc != 5) {
        Log("usage: --init ROOTFS HOSTNAME READY_FD");
        return 2;
    }
    const std::string root = argv[2];
    const std::string hostname = argv[3];
    int ready_fd = atoi(argv[4]);

    if (getpid() != 1) {
        Log("--init must run as PID 1 of a new PID namespace");
        return 2;
    }
    if (!SetupRootfs(root, hostname)) return 1;
    DropHostCapabilities();

    /* Its stdio was the daemon's: nothing more to say there */
    int null = open("/dev/null", O_RDWR | O_CLOEXEC);
    if (null >= 0) {
        dup2(null, 0);
        dup2(null, 1);
        dup2(null, 2);
        close(null);
    }
    char ok = 1;
    write(ready_fd, &ok, 1);
    close(ready_fd);
    InitLoop();
}

int RunAttach(int argc, char** argv) {
    if (argc != 5) {
        Log("usage: --attach INIT_PID PTS USER");
        return 2;
    }
    const std::string pid = argv[2];
    const std::string pts = std::string("/dev/pts/") + argv[3];
    const std::string user = argv[4];

    /* Open all the namespaces first: /proc changes once in the mount namespace */
    static const char* const kNs[] = {"ipc", "uts", "pid", "mnt"};
    int fds[4];
    for (int i = 0; i < 4; i++) {
        fds[i] = open(("/proc/" + pid + "/ns/" + kNs[i]).c_str(), O_RDONLY | O_CLOEXEC);
        if (fds[i] < 0) {
            Log("open ns %s: %s", kNs[i], strerror(errno));
            return 1;
        }
    }
    /*
     * setns() of the mount namespace leaves the root at the one the namespace
     * was created with: the root of the container is the one the init pivoted
     * into, reached through its /proc/PID/root (as nsenter -r does)
     */
    int root = open(("/proc/" + pid + "/root").c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (root < 0) {
        Log("open root: %s", strerror(errno));
        return 1;
    }
    for (int i = 0; i < 4; i++) {
        if (setns(fds[i], 0) < 0) {
            Log("setns %s: %s", kNs[i], strerror(errno));
            return 1;
        }
        close(fds[i]);
    }
    if (fchdir(root) < 0 || chroot(".") < 0 || chdir("/") < 0) {
        Log("enter root: %s", strerror(errno));
        return 1;
    }
    close(root);

    /* The new PID namespace applies to the children */
    pid_t child = fork();
    if (child < 0) return 1;
    if (child == 0) {
        setsid();
        int tty = open(pts.c_str(), O_RDWR);
        if (tty < 0) {
            Log("open %s: %s", pts.c_str(), strerror(errno));
            _exit(1);
        }
        ioctl(tty, TIOCSCTTY, 0);
        dup2(tty, 0);
        dup2(tty, 1);
        dup2(tty, 2);
        if (tty > 2) close(tty);
        DropHostCapabilities();

        clearenv();
        setenv("TERM", "xterm-256color", 1);
        setenv("LANG", "C.UTF-8", 1);
        setenv("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin", 1);
        if (user == "root") {
            setenv("HOME", "/root", 1);
            execl("/bin/bash", "-bash", nullptr);
        } else {
            /* su of the container: the login environment of the user */
            execl("/bin/su", "su", "-l", user.c_str(), nullptr);
        }
        execl("/bin/sh", "-sh", nullptr);
        _exit(127);
    }

    int status;
    while (waitpid(child, &status, 0) < 0 && errno == EINTR) {
    }
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    return 128 + WTERMSIG(status);
}

}  // namespace linuxcontainer
