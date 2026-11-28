/*
 * Processes of linuxcontainerd that run in the namespaces of a container. The
 * daemon (multithreaded, Binder) only clones and executes itself again: these
 * modes start single-threaded, where mounts, pivot_root and setns are safe.
 *
 *   linuxcontainerd --init IMAGE MOUNTPOINT HOSTNAME READY_FD
 *       PID 1 of a new container, cloned in new mount, PID, UTS and IPC
 *       namespaces: mounts the ext4 image of the root filesystem on
 *       MOUNTPOINT (in its own mount namespace only), sets it up, pivots into
 *       it, reports on READY_FD and reaps processes until SIGTERM.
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

#include <android/log.h>
#include <linux/capability.h>
#include <linux/loop.h>

#include <string>

namespace linuxcontainerd {

namespace {

void Log(const char* fmt, ...) __attribute__((format(printf, 1, 2)));
/* To logcat, and to stderr (the terminal, for the errors of a session) */
void Log(const char* fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    char msg[512];
    vsnprintf(msg, sizeof(msg), fmt, ap);
    va_end(ap);
    __android_log_write(ANDROID_LOG_ERROR, "linuxcontainerd", msg);
    fprintf(stderr, "linuxcontainerd: %s\n", msg);
}

bool MountOrLog(const char* src, const std::string& dst, const char* type,
                unsigned long flags, const char* data = nullptr) {
    if (mount(src, dst.c_str(), type, flags, data) == 0) return true;
    Log("mount %s on %s: %s", src ? src : "(none)", dst.c_str(), strerror(errno));
    return false;
}

void WriteFile(const std::string& path, const std::string& content) {
    /*
     * Replaced, not written through: in images made for systemd, resolv.conf
     * is a link into /run, which is empty here
     */
    unlink(path.c_str());
    int fd = open(path.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW | O_CLOEXEC, 0644);
    if (fd < 0) {
        Log("open %s: %s", path.c_str(), strerror(errno));
        return;
    }
    if (write(fd, content.data(), content.size()) < 0) Log("write %s: %s", path.c_str(), strerror(errno));
    /* Readable by everyone whatever the umask of the daemon (077 from init) */
    fchmod(fd, 0644);
    close(fd);
}

/*
 * SELinux without libselinux (not for an APEX): whether it is on, and the
 * domain of the process, which is what setcon() does
 */
bool SelinuxEnabled() {
    /* A context of our own (selinuxfs is not ours to look at) */
    char buf[64] = {};
    int fd = open("/proc/self/attr/current", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    return n > 1;
}

int SetDomain(const char* context) {
    int fd = open("/proc/thread-self/attr/current", O_WRONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    ssize_t n = write(fd, context, strlen(context) + 1);  // with its NUL, as libselinux does
    int err = errno;
    close(fd);
    errno = err;
    return n < 0 ? -1 : 0;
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

/*
 * A loop device on the image, released by the kernel once the filesystem on
 * it is unmounted (when the mount namespace of the container goes away).
 * Returns its path and an open descriptor, to close after mounting it: with
 * autoclear, the last close before the mount would release it.
 */
std::string AttachLoop(const std::string& image, int* loop_fd) {
    int ctl = open("/dev/loop-control", O_RDWR | O_CLOEXEC);
    if (ctl < 0) {
        Log("open /dev/loop-control: %s", strerror(errno));
        return "";
    }
    int n = ioctl(ctl, LOOP_CTL_GET_FREE);
    close(ctl);
    if (n < 0) {
        Log("LOOP_CTL_GET_FREE: %s", strerror(errno));
        return "";
    }
    /* ueventd creates the node of a new loop device */
    std::string dev = "/dev/block/loop" + std::to_string(n);
    int loop = -1;
    for (int i = 0; i < 50 && loop < 0; i++) {
        loop = open(dev.c_str(), O_RDWR | O_CLOEXEC);
        if (loop < 0) usleep(20 * 1000);
    }
    int file = open(image.c_str(), O_RDWR | O_CLOEXEC);
    if (loop < 0 || file < 0) {
        Log("open %s / %s: %s", dev.c_str(), image.c_str(), strerror(errno));
        if (loop >= 0) close(loop);
        if (file >= 0) close(file);
        return "";
    }
    struct loop_config config = {};
    config.fd = static_cast<__u32>(file);
    /* No direct I/O: it fails on the inline-encrypted files of /data */
    config.info.lo_flags = LO_FLAGS_AUTOCLEAR;
    int rc = ioctl(loop, LOOP_CONFIGURE, &config);
    close(file);
    if (rc < 0) {
        Log("LOOP_CONFIGURE %s: %s", dev.c_str(), strerror(errno));
        close(loop);
        return "";
    }
    *loop_fd = loop;
    return dev;
}

/* Mounts the image of a container on ROOT (in a private mount namespace) */
bool MountImage(const std::string& image, const std::string& root) {
    /*
     * The root filesystem is an ext4 image: Android lets no system domain
     * execute files from /data, while the files of a filesystem mounted with
     * context= have the executable type of the containers
     */
    int loop_fd = -1;
    std::string loop = AttachLoop(image, &loop_fd);
    if (loop.empty()) return false;
    mkdir(root.c_str(), 0755);
    /*
     * A policy without the type (a daemon newer than the SELinux policy, in
     * development) refuses the option: then the files keep their own labels
     */
    static const char kContext[] = "context=u:object_r:linuxcontainer_file:s0";
    const unsigned long kFlags = MS_NODEV | MS_NOATIME;
    bool selinux = SelinuxEnabled();
    if (mount(loop.c_str(), root.c_str(), "ext4", kFlags, selinux ? kContext : nullptr) < 0) {
        if (!selinux || errno != EINVAL ||
            mount(loop.c_str(), root.c_str(), "ext4", kFlags, nullptr) < 0) {
            Log("mount %s on %s: %s", loop.c_str(), root.c_str(), strerror(errno));
            close(loop_fd);
            return false;
        }
        Log("linuxcontainer_file not in the SELinux policy: image mounted with its own labels");
    }
    close(loop_fd);
    return true;
}

/*
 * The console of the container, as LXC makes it: a pseudo-terminal of its
 * devpts, its other side bound on /dev/console (systemd writes there, and
 * reopens it). Returns the master side, or -1.
 */
int SetupConsole(const std::string& dev) {
    int master = open((dev + "/pts/ptmx").c_str(), O_RDWR | O_NOCTTY | O_CLOEXEC);
    int unlock = 0, n = -1;
    if (master < 0 || ioctl(master, TIOCSPTLCK, &unlock) < 0 || ioctl(master, TIOCGPTN, &n) < 0) {
        Log("console pty: %s", strerror(errno));
        if (master >= 0) close(master);
        return -1;
    }
    std::string console = dev + "/console";
    int fd = open(console.c_str(), O_WRONLY | O_CREAT | O_CLOEXEC, 0600);
    if (fd >= 0) close(fd);
    if (!MountOrLog((dev + "/pts/" + std::to_string(n)).c_str(), console, nullptr, MS_BIND)) {
        close(master);
        return -1;
    }
    return master;
}

/*
 * Copies the console to the init's output (a pipe to logcat), in a process
 * of its own: the init may become systemd, which closes its output
 */
void StartConsoleRelay(int master) {
    pid_t pid = fork();
    if (pid != 0) {
        close(master);
        return;
    }
    prctl(PR_SET_NAME, "console-relay");
    /* Its own hold on the console: the master reads EIO while nothing has it open */
    int keep = open("/dev/console", O_RDWR | O_NOCTTY | O_CLOEXEC);
    (void)keep;
    /* A process of the container like the others (systemd stops them all) */
    if (SelinuxEnabled() && SetDomain("u:r:linuxcontainer:s0") < 0 && errno != EINVAL)
        Log("console relay: setcon: %s", strerror(errno));
    char buf[4096];
    for (;;) {
        ssize_t n = read(master, buf, sizeof(buf));
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) _exit(0);
        /* The terminal turns \n into \r\n */
        ssize_t w = 0;
        for (ssize_t i = 0; i < n; i++)
            if (buf[i] != '\r') buf[w++] = buf[i];
        if (write(1, buf, w) < 0 && errno == EPIPE) _exit(0);
    }
}

bool SetupRootfs(const std::string& image, const std::string& root,
                 const std::string& hostname, bool image_init, int* console_master) {
    /* Nothing of what follows may leak back into the namespace of Android */
    if (!MountOrLog(nullptr, "/", nullptr, MS_REC | MS_PRIVATE)) return false;
    if (!MountImage(image, root)) return false;

    const unsigned long kNoExec = MS_NOSUID | MS_NODEV | MS_NOEXEC;
    MountOrLog("proc", root + "/proc", "proc", kNoExec);
    MountOrLog("sysfs", root + "/sys", "sysfs", kNoExec | MS_RDONLY);
    /*
     * The root of the container's view is its own cgroup, under the one with
     * its limits, which it cannot see. Read-only for the minimal init, which
     * makes no cgroups; writable for the init of the image (systemd, OpenRC),
     * which manages its subtree.
     */
    MountOrLog("cgroup2", root + "/sys/fs/cgroup", "cgroup2",
               kNoExec | (image_init ? 0 : MS_RDONLY));

    const std::string dev = root + "/dev";
    if (!MountOrLog("tmpfs", dev, "tmpfs", MS_NOSUID | MS_NOEXEC, "mode=755,size=65536k"))
        return false;
    for (const char* name : {"null", "zero", "full", "random", "urandom", "tty"})
        BindDevice(dev, name);
    /* The render node of the GPU: OpenGL and Vulkan of the container on the
     * hardware (its buffers go to the compositor of the Terminal as dmabufs) */
    mkdir((dev + "/dri").c_str(), 0755);
    chmod((dev + "/dri").c_str(), 0755);  // whatever the umask of the daemon
    BindDevice(dev, "dri/renderD128");
    mkdir((dev + "/pts").c_str(), 0755);
    mkdir((dev + "/shm").c_str(), 01777);
    if (!MountOrLog("devpts", dev + "/pts", "devpts", MS_NOSUID | MS_NOEXEC,
                    "newinstance,ptmxmode=0666,mode=620,gid=5"))
        return false;
    symlink("pts/ptmx", (dev + "/ptmx").c_str());
    *console_master = SetupConsole(dev);
    symlink("/proc/self/fd", (dev + "/fd").c_str());
    symlink("/proc/self/fd/0", (dev + "/stdin").c_str());
    symlink("/proc/self/fd/1", (dev + "/stdout").c_str());
    symlink("/proc/self/fd/2", (dev + "/stderr").c_str());
    MountOrLog("tmpfs", dev + "/shm", "tmpfs", MS_NOSUID | MS_NODEV, "mode=1777");
    MountOrLog("tmpfs", root + "/run", "tmpfs", MS_NOSUID | MS_NODEV, "mode=755");
    MountOrLog("tmpfs", root + "/tmp", "tmpfs", MS_NOSUID | MS_NODEV, "mode=1777");

    /*
     * The network is the one of Android, which has no resolv.conf to share:
     * linuxcontainerd answers DNS on 127.0.0.53 through the resolver of Android
     */
    WriteFile(root + "/etc/resolv.conf", "nameserver 127.0.0.53\noptions edns0 trust-ad\n");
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

/*
 * The daemon is a native service, never killed for memory (-1000): the
 * programs of a container go first, after the background apps of Android and
 * before the visible ones. Inside its cgroup the kernel kills within the
 * container anyway.
 */
static void SetOomScoreAdj() {
    int fd = open("/proc/self/oom_score_adj", O_WRONLY | O_CLOEXEC);
    if (fd < 0 || write(fd, "700", 3) != 3) Log("oom_score_adj: %s", strerror(errno));
    if (fd >= 0) close(fd);
}

/* The init of the image, and what it is */
static std::string FindImageInit(char* kind) {
    for (const char* init : {"/sbin/init", "/lib/systemd/systemd", "/usr/lib/systemd/systemd"}) {
        /*
         * stat, not access(X_OK): that would be an execute check of SELinux, and
         * this process is not yet in the domain that executes the container's files
         */
        struct stat st;
        if (stat(init, &st) != 0 || !S_ISREG(st.st_mode) || !(st.st_mode & 0111)) continue;
        char real[PATH_MAX];
        std::string target = realpath(init, real) ? real : init;
        if (target.find("systemd") != std::string::npos) *kind = kInitSystemd;
        else if (target.size() >= 7 && target.compare(target.size() - 7, 7, "busybox") == 0)
            *kind = kInitBusybox;
        else *kind = kInitOther;
        return init;
    }
    return "";
}

/*
 * The init of the image as PID 1 of the container (systemd, OpenRC,
 * BusyBox...), in the domain of the container's programs, told that it runs
 * in a container (container=, as LXC does). It manages its own cgroup subtree.
 */
static void ExecImageInit(const std::string& init, char kind) {
    if (SelinuxEnabled() && SetDomain("u:r:linuxcontainer:s0") < 0 && errno != EINVAL) {
        Log("setcon linuxcontainer: %s", strerror(errno));
        return;
    }
    umask(022);
    clearenv();
    setenv("container", "lxc", 1);
    setenv("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin", 1);
    setenv("LANG", "C.UTF-8", 1);
    sigset_t none;
    sigemptyset(&none);
    sigprocmask(SIG_SETMASK, &none, nullptr);
    /*
     * systemd: its messages to the console (logcat). Masked: what would
     * configure the network (Android's) and a login on the console (it is not
     * a terminal of the user). In a container systemd takes such options as
     * the kernel command line.
     */
    if (kind == kInitSystemd) {
        execl(init.c_str(), init.c_str(), "--log-target=console",
              "systemd.mask=systemd-networkd.service", "systemd.mask=systemd-networkd.socket",
              "systemd.mask=systemd-networkd-wait-online.service",
              "systemd.mask=console-getty.service", nullptr);
    } else {
        execl(init.c_str(), "init", nullptr);
    }
    Log("exec %s: %s", init.c_str(), strerror(errno));
}

int RunContainerInit(int argc, char** argv) {
    if (argc != 8) {
        Log("usage: --init IMAGE MOUNTPOINT HOSTNAME READY_FD minimal|image CONSOLE_FD");
        return 2;
    }
    int console_fd = atoi(argv[7]);
    const std::string image = argv[2];
    const std::string root = argv[3];
    const std::string hostname = argv[4];
    int ready_fd = atoi(argv[5]);
    const bool image_init = strcmp(argv[6], "minimal") != 0;

    if (getpid() != 1) {
        Log("--init must run as PID 1 of a new PID namespace");
        return 2;
    }
    /*
     * Born in the cgroup of the container: from here on it is the root of the
     * cgroup tree the container sees (and mounts at /sys/fs/cgroup)
     */
    if (unshare(CLONE_NEWCGROUP) < 0) {
        Log("unshare cgroup: %s", strerror(errno));
        return 1;
    }
    /* The init keeps -1000: an OOM in the container kills its programs, not the container */
    int console_master = -1;
    if (!SetupRootfs(image, root, hostname, image_init, &console_master)) return 1;
    DropHostCapabilities();

    /* Its stdio was the daemon's: input from nowhere, output to the console (logcat) */
    int null = open("/dev/null", O_RDWR | O_CLOEXEC);
    if (null >= 0) {
        dup2(null, 0);
        close(null);
    }
    dup2(console_fd, 1);
    dup2(console_fd, 2);
    close(console_fd);
    if (console_master >= 0) StartConsoleRelay(console_master);
    /* Ready: the byte says which init runs, how the service will stop it */
    char kind = kInitMinimal;
    std::string init = image_init ? FindImageInit(&kind) : "";
    if (init.empty()) kind = kInitMinimal;
    write(ready_fd, &kind, 1);
    close(ready_fd);
    /* If the image's init cannot start, the minimal one keeps the container up */
    if (!init.empty()) ExecImageInit(init, kind);
    InitLoop();
}

int RunExtract(int argc, char** argv) {
    if (argc != 4) {
        Log("usage: --extract IMAGE MOUNTPOINT < ROOTFS.tar");
        return 2;
    }
    const std::string image = argv[2];
    const std::string root = argv[3];
    if (!MountOrLog(nullptr, "/", nullptr, MS_REC | MS_PRIVATE)) return 1;
    if (!MountImage(image, root)) return 1;

    pid_t child = fork();
    if (child < 0) return 1;
    if (child == 0) {
        /* The modes and owners of the archive as they are (not those of Android's users) */
        umask(0);
        execl("/system/bin/toybox", "tar", "-x", "--numeric-owner", "-f", "-", "-C",
              root.c_str(), nullptr);
        _exit(127);
    }
    int status;
    while (waitpid(child, &status, 0) < 0 && errno == EINTR) {
    }
    sync();
    if (umount2(root.c_str(), 0) < 0) Log("umount %s: %s", root.c_str(), strerror(errno));
    if (!WIFEXITED(status) || WEXITSTATUS(status) != 0) {
        Log("tar: status %d", status);
        return 1;
    }
    return 0;
}

int RunAttach(int argc, char** argv) {
    if (argc != 5 && argc != 6) {
        Log("usage: --attach INIT_PID PTS USER [COMMAND]");
        return 2;
    }
    const std::string pid = argv[2];
    const std::string pts = std::string("/dev/pts/") + argv[3];
    const std::string user = argv[4];
    const char* command = argc == 6 ? argv[5] : nullptr;

    /* Open all the namespaces first: /proc changes once in the mount namespace */
    static const char* const kNs[] = {"cgroup", "ipc", "uts", "pid", "mnt"};
    constexpr int kNsCount = sizeof(kNs) / sizeof(kNs[0]);
    int fds[kNsCount];
    for (int i = 0; i < kNsCount; i++) {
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
    SetOomScoreAdj();
    for (int i = 0; i < kNsCount; i++) {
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

        /*
         * The programs of the container run in their own domain: Android lets
         * no domain be entered through them, so the session moves there now
         */
        if (SelinuxEnabled() && SetDomain("u:r:linuxcontainer:s0") < 0) {
            /* EINVAL: a policy without the domain, in development */
            if (errno != EINVAL) {
                Log("setcon linuxcontainer: %s", strerror(errno));
                _exit(1);
            }
            Log("linuxcontainer not in the SELinux policy: session in the daemon's domain");
        }

        /* The usual umask of a login, not the service's (077, from init) */
        umask(022);
        clearenv();
        setenv("TERM", "xterm-256color", 1);
        setenv("LANG", "C.UTF-8", 1);
        setenv("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin", 1);
        if (user == "root") {
            setenv("HOME", "/root", 1);
            if (command) execl("/bin/sh", "sh", "-c", command, nullptr);
            execl("/bin/bash", "-bash", nullptr);
        } else if (command) {
            execl("/bin/su", "su", "-l", user.c_str(), "-c", command, nullptr);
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

}  // namespace linuxcontainerd
