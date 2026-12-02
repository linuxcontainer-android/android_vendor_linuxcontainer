// SPDX-License-Identifier: Apache-2.0
/*
 * Processes of linuxcontainerd that run in the namespaces of a container. The
 * daemon (multithreaded, Binder) only clones and executes itself again: these
 * modes start single-threaded, where mounts, pivot_root and setns are safe.
 *
 *   linuxcontainerd --init IMAGE MOUNTPOINT HOSTNAME READY_FD INIT CONSOLE_FD
 *                      IDMAP_BASE CGROUP_FD NETWORK
 *       The supervisor of a new container (root of Android): clones its PID 1
 *       in a new user namespace (ids 0-65535 are IDMAP_BASE... of the host)
 *       owning new mount, PID, UTS, IPC, cgroup (and network) namespaces,
 *       mounts the ext4 image of its root filesystem in its mount namespace,
 *       idmapped (what a container cannot do), reports the PID on READY_FD and
 *       waits for it. The PID 1, root of its user namespace only, sets up the
 *       rest, pivots into the image, reports on READY_FD and reaps processes
 *       until SIGTERM.
 *   linuxcontainerd --attach INIT_PID PTS USER
 *       Enters the namespaces of the container of INIT_PID and starts a login
 *       session for USER on /dev/pts/PTS of the container; exits with it.
 */
#include "runtime.h"

#include "config.h"
#include "net.h"

#include <errno.h>
#include <stdarg.h>
#include <fcntl.h>
#include <grp.h>
#include <sched.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <sys/fsuid.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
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
#include <linux/mount.h>
#include <linux/sched.h>

#include <string>
#include <vector>

namespace linuxcontainerd {

using ::aidl::linuxcontainer::Network;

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

/* The DNS of the shared network: linuxcontainerd's, on 127.0.0.53 */
constexpr char kResolvConf[] = "nameserver 127.0.0.53\noptions edns0 trust-ad\n";
constexpr char kOurResolvLink[] = "../run/linuxcontainer/resolv.conf";

std::string ReadSmallFile(const std::string& path) {
    int fd = open(path.c_str(), O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) return "";
    char buf[512];
    ssize_t n = read(fd, buf, sizeof(buf));
    close(fd);
    return n > 0 ? std::string(buf, n) : "";
}

void MakeDirs(const std::string& path) {
    for (size_t i = 1; (i = path.find('/', i)) != std::string::npos; i++)
        mkdir(path.substr(0, i).c_str(), 0755);
    mkdir(path.c_str(), 0755);
}

/*
 * The network of Android, which has no resolv.conf to share: linuxcontainerd
 * answers DNS on 127.0.0.53 through the resolver of Android. The image keeps
 * its own resolv.conf: ours is in /run, over it (a file of the image) or where
 * its link leads (into /run, as for systemd-resolved). A network of its own
 * has its DNS from DHCP, as the image does it.
 *
 * Ours left in the image (written there by earlier versions, or linked to for
 * want of a resolv.conf) is taken back: what manages it in the image has its
 * link again, or makes it.
 */
void SetupResolvConf(const std::string& root, Network network) {
    const std::string path = root + "/etc/resolv.conf";
    struct stat st;
    bool exists = lstat(path.c_str(), &st) == 0;
    char link[256];
    ssize_t n = exists && S_ISLNK(st.st_mode) ? readlink(path.c_str(), link, sizeof(link) - 1) : -1;
    bool ours = (exists && S_ISREG(st.st_mode) && ReadSmallFile(path) == kResolvConf) ||
                (n > 0 && std::string(link, n) == kOurResolvLink);
    if (ours) {
        unlink(path.c_str());
        exists = false;
        /* What manages it in the image: systemd-resolved, netconfig (openSUSE) */
        const std::pair<const char*, const char*> managers[] = {
                {"/usr/lib/systemd/systemd-resolved", "../run/systemd/resolve/stub-resolv.conf"},
                {"/lib/systemd/systemd-resolved", "../run/systemd/resolve/stub-resolv.conf"},
                {"/usr/sbin/netconfig", "../run/netconfig/resolv.conf"},
                {"/sbin/netconfig", "../run/netconfig/resolv.conf"},
        };
        for (const auto& [manager, target] : managers) {
            if (access((root + manager).c_str(), F_OK) == 0) {
                exists = symlink(target, path.c_str()) == 0;
                lstat(path.c_str(), &st);
                break;
            }
        }
    }
    if (network != Network::SHARED) return;

    if (exists && S_ISLNK(st.st_mode)) {
        char target[256];
        ssize_t n = readlink(path.c_str(), target, sizeof(target) - 1);
        std::string to(target, n > 0 ? n : 0);
        if (to.starts_with("/run/")) to = to.substr(5);
        else if (to.starts_with("../run/")) to = to.substr(7);
        else to.clear();
        /* Into /run, a tmpfs just made: ours is written where the link leads */
        if (!to.empty() && to.find("..") == std::string::npos) {
            size_t slash = to.find_last_of('/');
            if (slash != std::string::npos) MakeDirs(root + "/run/" + to.substr(0, slash));
            WriteFile(root + "/run/" + to, kResolvConf);
            return;
        }
        exists = false;
    }
    const std::string file = root + "/run/linuxcontainer/resolv.conf";
    MakeDirs(root + "/run/linuxcontainer");
    WriteFile(file, kResolvConf);
    if (exists && S_ISREG(st.st_mode)) {
        MountOrLog(file.c_str(), path, nullptr, MS_BIND);
        return;
    }
    /* No resolv.conf in the image, or a link out of /run: ours is linked to */
    unlink(path.c_str());
    if (symlink(kOurResolvLink, path.c_str()) < 0)
        Log("symlink %s: %s", path.c_str(), strerror(errno));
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

/*
 * The rest of the root filesystem, by the PID 1 itself, root of its user
 * namespace: ROOT is the image the supervisor mounted (the current
 * directory, "."), sysfs on it already
 */
bool SetupRootfs(const std::string& root, const std::string& hostname, bool image_init,
                 Network network, int* console_master) {
    const unsigned long kNoExec = MS_NOSUID | MS_NODEV | MS_NOEXEC;
    MountOrLog("proc", root + "/proc", "proc", kNoExec);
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
    /*
     * POSIX shared memory (shm_open: wlroots, for one, shares its buffers with
     * the compositor of the Terminal as files of /dev/shm): with a type of its
     * own, which the app may read, as it reads memfds. Without the type in the
     * policy (an older one), with the labels of a tmpfs.
     */
    if (!SelinuxEnabled() ||
        mount("tmpfs", (dev + "/shm").c_str(), "tmpfs", MS_NOSUID | MS_NODEV,
              "mode=1777,context=u:object_r:linuxcontainer_shm:s0") < 0)
        MountOrLog("tmpfs", dev + "/shm", "tmpfs", MS_NOSUID | MS_NODEV, "mode=1777");
    MountOrLog("tmpfs", root + "/run", "tmpfs", MS_NOSUID | MS_NODEV, "mode=755");
    /*
     * The sandboxing of the services of systemd that mounts over the files of
     * /proc (/proc/kmsg, /proc/sys...): Android allows such mounts to its init
     * only, and the service would not start at all (226/NAMESPACE). The rest
     * of their sandboxing stays. A drop-in for every service, in /run.
     */
    for (const char* dir : {"/run/systemd", "/run/systemd/system", "/run/systemd/system/service.d"})
        mkdir((root + dir).c_str(), 0755);
    WriteFile(root + "/run/systemd/system/service.d/10-linuxcontainer.conf",
              "# Linux Container Framework: no mounts over /proc (see linuxcontainerd)\n"
              "[Service]\n"
              "ProtectKernelLogs=no\n"
              "ProtectKernelTunables=no\n"
              "ProtectHostname=no\n");
    /*
     * netplan (Ubuntu) has udev reload its rules once it has written the
     * configuration of systemd-networkd; a container has no udev.
     */
    mkdir((root + "/run/systemd/system/netplan-configure.service.d").c_str(), 0755);
    WriteFile(root + "/run/systemd/system/netplan-configure.service.d/10-linuxcontainer.conf",
              "# Linux Container Framework: no udev in a container\n"
              "[Service]\n"
              "ExecStartPost=\n");
    MountOrLog("tmpfs", root + "/tmp", "tmpfs", MS_NOSUID | MS_NODEV, "mode=1777");

    SetupResolvConf(root, network);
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
static void ExecImageInit(const std::string& init, char kind, Network network) {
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
    /* configfs and debugfs: the kernel's, which an unprivileged container cannot mount */
#define LC_MASK_KERNEL_FS "systemd.mask=sys-kernel-config.mount", "systemd.mask=sys-kernel-debug.mount"
    if (kind == kInitSystemd && network == Network::PRIVATE) {
        /* Its own network: networkd (DHCP on eth0) and resolved, as anywhere */
        execl(init.c_str(), init.c_str(), "--log-target=console", LC_MASK_KERNEL_FS,
              "systemd.mask=console-getty.service", nullptr);
    } else if (kind == kInitSystemd) {
        execl(init.c_str(), init.c_str(), "--log-target=console", LC_MASK_KERNEL_FS,
              "systemd.mask=systemd-networkd.service", "systemd.mask=systemd-networkd.socket",
              "systemd.mask=systemd-networkd-wait-online.service",
              /* wicked (openSUSE) would wait for an eth0 there is not, without end */
              "systemd.mask=wicked.service", "systemd.mask=wickedd.service",
              "systemd.mask=wickedd-nanny.service", "systemd.mask=wickedd-auto4.service",
              "systemd.mask=wickedd-dhcp4.service", "systemd.mask=wickedd-dhcp6.service",
              "systemd.mask=NetworkManager.service",
              "systemd.mask=NetworkManager-wait-online.service",
              /* The DNS of the containers is the service's, on 127.0.0.53 */
              "systemd.mask=systemd-resolved.service",
              "systemd.mask=console-getty.service", nullptr);
    } else {
        execl(init.c_str(), "init", nullptr);
    }
    Log("exec %s: %s", init.c_str(), strerror(errno));
}

namespace {

/* Sends LEN bytes of DATA with the descriptors FDS (SCM_RIGHTS) */
bool SendFds(int sock, const void* data, size_t len, const std::vector<int>& fds) {
    struct iovec iov = {const_cast<void*>(data), len};
    char control[CMSG_SPACE(sizeof(int) * kMaxFds)] = {};
    struct msghdr msg = {};
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = control;
    msg.msg_controllen = CMSG_SPACE(sizeof(int) * fds.size());
    struct cmsghdr* cmsg = CMSG_FIRSTHDR(&msg);
    cmsg->cmsg_level = SOL_SOCKET;
    cmsg->cmsg_type = SCM_RIGHTS;
    cmsg->cmsg_len = CMSG_LEN(sizeof(int) * fds.size());
    memcpy(CMSG_DATA(cmsg), fds.data(), sizeof(int) * fds.size());
    return sendmsg(sock, &msg, MSG_NOSIGNAL) == static_cast<ssize_t>(len);
}

/* The ids 0-65535 of the user namespace of PID are BASE... of the host */
bool WriteIdMaps(pid_t pid, uint32_t base) {
    std::string map = "0 " + std::to_string(base) + " " + std::to_string(kIdmapSize) + "\n";
    for (const char* file : {"uid_map", "gid_map"}) {
        std::string path = "/proc/" + std::to_string(pid) + "/" + file;
        int fd = open(path.c_str(), O_WRONLY | O_CLOEXEC);
        if (fd < 0 || write(fd, map.data(), map.size()) != static_cast<ssize_t>(map.size())) {
            Log("%s: %s", path.c_str(), strerror(errno));
            if (fd >= 0) close(fd);
            return false;
        }
        close(fd);
    }
    return true;
}

/*
 * What only the root of Android can do, in the mount namespace of the new
 * container (MNT, its user namespace USER): its image mounted on ROOT,
 * idmapped (its files, owned by 0-65535 on disk, are the container's ids),
 * and sysfs, which belongs to a network namespace (the container's own, NET,
 * or Android's). The namespaces come as descriptors from the container itself:
 * their /proc files would take ptrace rights over it.
 */
bool PrepareRoot(int user, int mnt, int net, const std::string& image, const std::string& root) {
    if (setns(mnt, CLONE_NEWNS) < 0 || (net >= 0 && setns(net, CLONE_NEWNET) < 0)) {
        Log("setns: %s", strerror(errno));
        return false;
    }
    /* Copied from Android's into a namespace of a less privileged user: slaves already */
    if (!MountOrLog(nullptr, "/", nullptr, MS_REC | MS_PRIVATE)) return false;
    if (!MountImage(image, root)) return false;

    int tree = static_cast<int>(syscall(__NR_open_tree, AT_FDCWD, root.c_str(),
                                        OPEN_TREE_CLONE | OPEN_TREE_CLOEXEC));
    struct mount_attr attr = {};
    attr.attr_set = MOUNT_ATTR_IDMAP;
    attr.userns_fd = static_cast<__u64>(user);
    if (tree < 0 || syscall(__NR_mount_setattr, tree, "", AT_EMPTY_PATH, &attr, sizeof(attr)) < 0) {
        Log("idmapped mount of %s: %s", root.c_str(), strerror(errno));
        return false;
    }
    if (umount2(root.c_str(), MNT_DETACH) < 0 ||
        syscall(__NR_move_mount, tree, "", AT_FDCWD, root.c_str(), MOVE_MOUNT_F_EMPTY_PATH) < 0) {
        Log("move the idmapped mount on %s: %s", root.c_str(), strerror(errno));
        return false;
    }
    close(tree);
    return MountOrLog("sysfs", root + "/sys", "sysfs",
                      MS_NOSUID | MS_NODEV | MS_NOEXEC | MS_RDONLY);
}

/* The PID 1 of the container, once the supervisor is done with its root */
[[noreturn]] void ContainerMain(const std::string& root, const std::string& hostname,
                                int service_fd, bool image_init, int console_fd,
                                Network network) {
    /*
     * Into its root while still the root of Android, whose directories lead
     * there; then the root of its own user namespace, for good
     */
    if (chdir(root.c_str()) < 0) {
        Log("chdir %s: %s", root.c_str(), strerror(errno));
        _exit(1);
    }
    if (setgroups(0, nullptr) < 0 || setresgid(0, 0, 0) < 0 || setresuid(0, 0, 0) < 0) {
        Log("root of the user namespace: %s", strerror(errno));
        _exit(1);
    }
    /* Gone with its supervisor (set after the change of ids, which clears it) */
    prctl(PR_SET_PDEATHSIG, SIGKILL);
    /*
     * The usual umask, not the service's (077, from init): what it makes in
     * /run (/run/systemd) is for every user of the container
     */
    umask(022);
    /* The system call: bionic caches the PID, which clone3() does not update */
    if (syscall(SYS_getpid) != 1) {
        Log("the init must run as PID 1 of a new PID namespace");
        _exit(2);
    }
    /*
     * Its capabilities stay whole: they are the ones of its user namespace,
     * over its own namespaces and files; those over the system (modules, the
     * clock, BPF, raw I/O...) the kernel checks in Android's, where it has none.
     * The init keeps -1000: an OOM in the container kills its programs, not the
     * container.
     */
    int console_master = -1;
    if (!SetupRootfs(".", hostname, image_init, network, &console_master)) _exit(1);
    /* A network of its own: its loopback, which it is the administrator of */
    if (network != Network::SHARED && !LoopbackUp()) Log("loopback: %s", strerror(errno));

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
    /*
     * Ready: the byte says which init runs, how the service will stop it; its
     * root goes with it (the service reaches the files of the container there)
     */
    char kind = kInitMinimal;
    std::string init = image_init ? FindImageInit(&kind) : "";
    if (init.empty()) kind = kInitMinimal;
    int root_fd = open("/", O_PATH | O_DIRECTORY | O_CLOEXEC);
    SendFds(service_fd, &kind, 1, {root_fd});
    close(root_fd);
    close(service_fd);
    /* If the image's init cannot start, the minimal one keeps the container up */
    if (!init.empty()) ExecImageInit(init, kind, network);
    InitLoop();
}

}  // namespace

std::vector<int> RecvFds(int sock, void* data, size_t len, size_t max_fds) {
    struct iovec iov = {data, len};
    char control[CMSG_SPACE(sizeof(int) * kMaxFds)] = {};
    struct msghdr msg = {};
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = control;
    msg.msg_controllen = CMSG_SPACE(sizeof(int) * max_fds);
    ssize_t n;
    while ((n = recvmsg(sock, &msg, MSG_CMSG_CLOEXEC)) < 0 && errno == EINTR) {
    }
    std::vector<int> fds;
    if (n != static_cast<ssize_t>(len)) return fds;
    for (struct cmsghdr* c = CMSG_FIRSTHDR(&msg); c; c = CMSG_NXTHDR(&msg, c)) {
        if (c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_RIGHTS) continue;
        size_t count = (c->cmsg_len - CMSG_LEN(0)) / sizeof(int);
        const int* p = reinterpret_cast<const int*>(CMSG_DATA(c));
        fds.insert(fds.end(), p, p + count);
    }
    return fds;
}

int RunContainerInit(int argc, char** argv) {
    if (argc != 11) {
        Log("usage: --init IMAGE MOUNTPOINT HOSTNAME SERVICE_FD minimal|image CONSOLE_FD "
            "IDMAP_BASE CGROUP_FD shared|isolated|private");
        return 2;
    }
    const std::string image = argv[2];
    const std::string root = argv[3];
    const std::string hostname = argv[4];
    int service_fd = atoi(argv[5]);
    const bool image_init = strcmp(argv[6], "minimal") != 0;
    int console_fd = atoi(argv[7]);
    uint32_t base = static_cast<uint32_t>(strtoul(argv[8], nullptr, 10));
    int cgroup_fd = atoi(argv[9]);
    Network network;
    if (!ParseNetwork(argv[10], &network)) {
        Log("invalid network %s", argv[10]);
        return 2;
    }
    const bool own_net = network != Network::SHARED;
    if (base < kIdmapFirst) {
        Log("invalid idmap base %s", argv[8]);
        return 2;
    }

    /* From the container to its supervisor: its namespaces */
    int ns_sock[2];
    int go[2];
    if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, ns_sock) < 0 ||
        pipe2(go, O_CLOEXEC) < 0)
        return 1;
    struct clone_args args = {};
    args.flags = CLONE_NEWUSER | CLONE_NEWNS | CLONE_NEWPID | CLONE_NEWUTS | CLONE_NEWIPC |
                 CLONE_NEWCGROUP | CLONE_INTO_CGROUP | (own_net ? CLONE_NEWNET : 0);
    args.exit_signal = SIGCHLD;
    args.cgroup = static_cast<uint64_t>(cgroup_fd);
    pid_t pid = static_cast<pid_t>(syscall(__NR_clone3, &args, sizeof(args)));
    if (pid < 0) {
        Log("clone: %s", strerror(errno));
        return 1;
    }
    if (pid == 0) {
        close(ns_sock[0]);
        close(go[1]);
        /* Its own namespace files: no rights over another process needed */
        std::vector<int> ns;
        for (const char* n : kNamespaces) {
            int fd = open((std::string("/proc/self/ns/") + n).c_str(), O_RDONLY | O_CLOEXEC);
            if (fd < 0) _exit(1);
            ns.push_back(fd);
        }
        if (!SendFds(ns_sock[1], "n", 1, ns)) _exit(1);
        for (int fd : ns) close(fd);
        close(ns_sock[1]);
        char go_byte;
        if (read(go[0], &go_byte, 1) != 1) _exit(1);
        close(go[0]);
        ContainerMain(root, hostname, service_fd, image_init, console_fd, network);
    }
    close(ns_sock[1]);
    close(go[0]);
    close(cgroup_fd);
    close(console_fd);
    auto fail = [&] {
        kill(pid, SIGKILL);
        waitpid(pid, nullptr, 0);
        return 1;
    };
    char tag;
    std::vector<int> ns = RecvFds(ns_sock[0], &tag, 1, kNsCount);
    close(ns_sock[0]);
    if (ns.size() != kNsCount) {
        Log("namespaces of the container: %s", strerror(errno));
        return fail();
    }
    if (!WriteIdMaps(pid, base)) return fail();
    /*
     * A private network: its link to Android's bridge, while the supervisor is
     * still in Android's network namespace (PrepareRoot leaves it)
     */
    if (network == Network::PRIVATE &&
        !CreateContainerLink("lcv" + std::to_string((base - kIdmapFirst) / kIdmapStride),
                             ns[kNsNet]))
        return fail();
    if (!PrepareRoot(ns[kNsUser], ns[kNsMnt], own_net ? ns[kNsNet] : -1, image, root))
        return fail();
    /* Its PID and namespaces for the service, then it goes on (and says when it is ready) */
    if (!SendFds(service_fd, &pid, sizeof(pid), ns) || write(go[1], "g", 1) != 1) return fail();
    for (int fd : ns) close(fd);
    close(go[1]);
    close(service_fd);
    prctl(PR_SET_NAME, "lc-supervisor");
    int status;
    while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {
    }
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    return 128 + WTERMSIG(status);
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
    if (argc < 5) {
        Log("usage: --attach FDS PTS USER [COMMAND] | --attach FDS - root PROGRAM [ARG...]");
        return 2;
    }
    std::vector<int> fds;
    const std::string list = argv[2];
    for (size_t pos = 0; pos <= list.size();) {
        size_t comma = list.find(',', pos);
        if (comma == std::string::npos) comma = list.size();
        fds.push_back(atoi(list.substr(pos, comma - pos).c_str()));
        pos = comma + 1;
    }
    /* "-": no terminal, the standard input and output the service gave, and a program */
    const bool terminal = strcmp(argv[3], "-") != 0;
    if (!terminal && (strcmp(argv[4], "root") != 0 || argc < 6)) {
        Log("--attach without a terminal: root and a program only");
        return 2;
    }
    const std::string pts = std::string("/dev/pts/") + argv[3];
    const std::string user = argv[4];
    const char* command = argc > 5 ? argv[5] : nullptr;
    if (fds.size() != kNsCount + 1) {
        Log("--attach: %zu descriptors", fds.size());
        return 2;
    }
    int root = fds[kNsCount];

    SetOomScoreAdj();
    /*
     * Its network first, if it has its own, while the root of Android (Android's
     * network is no namespace of the container's user); then its user
     * namespace, which owns the others
     */
    if (fds[kNsNet] >= 0 && setns(fds[kNsNet], CLONE_NEWNET) < 0) {
        Log("setns net: %s", strerror(errno));
        return 1;
    }
    for (size_t i = 0; i < kNsCount; i++) {
        if (i == kNsNet || fds[i] < 0) continue;
        if (setns(fds[i], 0) < 0) {
            Log("setns %s: %s", kNamespaces[i], strerror(errno));
            return 1;
        }
        close(fds[i]);
    }
    /*
     * setns() of the mount namespace leaves the root at the one the namespace
     * was created with: the root of the container is the one its init pivoted
     * into, which the service hands over (as nsenter -r does with /proc/PID/root)
     */
    if (fchdir(root) < 0 || chroot(".") < 0 || chdir("/") < 0) {
        Log("enter root: %s", strerror(errno));
        return 1;
    }
    close(root);

    /*
     * The terminal held open here too while the session runs: a program
     * that closes all of it for a moment (the login of util-linux does,
     * before vhangup) would otherwise leave the master reading EIO, as if
     * the session had ended, and its closing would hang the program up
     */
    int hold = terminal ? open(pts.c_str(), O_RDWR | O_NOCTTY | O_CLOEXEC) : -1;

    /* The new PID namespace applies to the children */
    pid_t child = fork();
    if (child < 0) return 1;
    if (child == 0) {
        if (hold >= 0) close(hold);
        setsid();
        if (terminal) {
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
        }
        /* The root of the container, whatever it then becomes */
        if (setgroups(0, nullptr) < 0 || setresgid(0, 0, 0) < 0 || setresuid(0, 0, 0) < 0) {
            Log("root of the container: %s", strerror(errno));
            _exit(1);
        }
    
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
        if (!terminal) {
            setenv("HOME", "/root", 1);
            execv(argv[5], &argv[5]);
            Log("exec %s: %s", argv[5], strerror(errno));
            _exit(127);
        }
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
    if (hold >= 0) close(hold);
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    return 128 + WTERMSIG(status);
}

}  // namespace linuxcontainerd
