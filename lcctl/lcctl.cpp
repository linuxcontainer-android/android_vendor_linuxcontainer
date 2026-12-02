// SPDX-License-Identifier: Apache-2.0
/*
 * lcctl: command line client of linuxcontainerd, for tests from the adb shell.
 *   lcctl list
 *   lcctl state NAME | start NAME | stop NAME
 *   lcctl shell NAME [USER]     login session on a pseudo-terminal, as a
 *                               terminal app would do it
 */
#include <errno.h>
#include <poll.h>
#include <signal.h>
#include <stdio.h>
#include <string.h>
#include <sys/ioctl.h>
#include <termios.h>
#include <unistd.h>

#include <string>
#include <vector>

#include <android-base/unique_fd.h>
#include <aidl/linuxcontainer/ILinuxContainerService.h>
#include <android/binder_manager.h>
#include <android/binder_process.h>

#include "config.h"

using Status = ::ndk::ScopedAStatus;
using ::aidl::linuxcontainer::ContainerState;
using ::aidl::linuxcontainer::ILinuxContainerService;
using ::aidl::linuxcontainer::TerminalSession;
template <typename T>
using sp = std::shared_ptr<T>;

namespace {

volatile sig_atomic_t g_winch = 0;
void OnWinch(int) { g_winch = 1; }

int Check(const Status& s) {
    if (s.isOk()) return 0;
    fprintf(stderr, "lcctl: %s\n", s.getDescription().c_str());
    return 1;
}

void CopyWinsize(int pty) {
    struct winsize ws;
    if (ioctl(STDIN_FILENO, TIOCGWINSZ, &ws) == 0) ioctl(pty, TIOCSWINSZ, &ws);
}

/* Bridges this terminal to the pseudo-terminal until the session ends */
int Shell(const sp<ILinuxContainerService>& svc, const std::string& name,
          const std::string& user) {
    struct winsize ws = {24, 80, 0, 0};
    bool tty = isatty(STDIN_FILENO);
    if (tty) ioctl(STDIN_FILENO, TIOCGWINSZ, &ws);

    TerminalSession session;
    if (int r = Check(svc->openTerminal(name, user, std::nullopt, ws.ws_col, ws.ws_row, &session))) return r;
    int pty = session.pty.get();

    struct termios saved;
    if (tty) {
        tcgetattr(STDIN_FILENO, &saved);
        struct termios raw = saved;
        cfmakeraw(&raw);
        tcsetattr(STDIN_FILENO, TCSANOW, &raw);
        signal(SIGWINCH, OnWinch);
    }

    char buf[8192];
    /* At the end of the input the session goes on until it closes the terminal */
    bool input = true;
    for (;;) {
        if (g_winch) {
            g_winch = 0;
            CopyWinsize(pty);
        }
        struct pollfd fds[2] = {{input ? STDIN_FILENO : -1, POLLIN, 0}, {pty, POLLIN, 0}};
        if (poll(fds, 2, -1) < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (fds[1].revents & (POLLIN | POLLHUP | POLLERR)) {
            ssize_t n = read(pty, buf, sizeof(buf));
            if (n <= 0) break; /* EIO: the session closed the terminal */
            if (write(STDOUT_FILENO, buf, n) < 0) break;
        }
        if (fds[0].revents & (POLLIN | POLLHUP)) {
            ssize_t n = read(STDIN_FILENO, buf, sizeof(buf));
            if (n <= 0)
                input = false;
            else if (write(pty, buf, n) < 0)
                break;
        }
    }
    if (tty) tcsetattr(STDIN_FILENO, TCSANOW, &saved);
    return 0;
}

void Usage() {
    fprintf(stderr,
            "usage: lcctl list\n"
            "       lcctl on|off|enabled\n"
            "       lcctl state|start|stop NAME\n"
            "       lcctl shell NAME [USER]\n"
            "       lcctl create NAME SIZE_MB < ROOTFS.tar\n"
            "       lcctl delete NAME\n"
            "       lcctl resize NAME SIZE_MB\n"
            "       lcctl network NAME shared|isolated|private\n"
            "       lcctl config NAME [minimal|image] [MEMORY_MB SWAP_MB PIDS]\n"
            "       lcctl ports NAME [HOST:CONTAINER...]\n"
            "       lcctl users NAME\n"
            "       lcctl useradd NAME USER [admin] < PASSWORD\n"
            "       lcctl passwd NAME USER < PASSWORD\n"
            "       lcctl admin NAME USER on|off\n"
            "       lcctl userdel NAME USER\n"
            "PASSWORD: a line of the standard input, none if empty\n");
}

/* A line of the standard input, without its newline */
std::string ReadLine() {
    std::string line;
    for (int c; (c = getchar()) != EOF && c != '\n';) line += static_cast<char>(c);
    return line;
}

}  // namespace

int main(int argc, char** argv) {
    if (argc < 2) {
        Usage();
        return 2;
    }
    ABinderProcess_startThreadPool();
    sp<ILinuxContainerService> svc = ILinuxContainerService::fromBinder(
            ndk::SpAIBinder(AServiceManager_waitForService("linuxcontainer")));
    if (!svc) {
        fprintf(stderr, "lcctl: linuxcontainer service not found\n");
        return 1;
    }

    std::string cmd = argv[1];
    if (cmd == "on" || cmd == "off") return Check(svc->setEnabled(cmd == "on"));
    if (cmd == "enabled") {
        bool on = false;
        if (int r = Check(svc->isEnabled(&on))) return r;
        printf("%s\n", on ? "on" : "off");
        return on ? 0 : 1;
    }
    if (cmd == "list") {
        std::vector<std::string> names;
        if (int r = Check(svc->listContainers(&names))) return r;
        for (const auto& n : names) {
            ContainerState st = ContainerState::STOPPED;
            svc->getState(n, &st);
            printf("%s\t%s\n", n.c_str(), toString(st).c_str());
        }
        return 0;
    }
    if (argc < 3) {
        Usage();
        return 2;
    }
    std::string name = argv[2];
    if (cmd == "state") {
        ContainerState st;
        if (int r = Check(svc->getState(name, &st))) return r;
        printf("%s\n", toString(st).c_str());
        return 0;
    }
    if (cmd == "start") return Check(svc->start(name));
    if (cmd == "stop") return Check(svc->stop(name));
    if (cmd == "shell") return Shell(svc, name, argc > 3 ? argv[3] : "root");
    if (cmd == "delete") return Check(svc->deleteContainer(name));
    if (cmd == "resize" && argc == 4)
        return Check(svc->resizeContainer(name, strtoll(argv[3], nullptr, 10) << 20));
    if (cmd == "config") {
        ::aidl::linuxcontainer::ContainerConfig config;
        if (int r = Check(svc->getConfig(name, &config))) return r;
        if (argc > 3) config.imageInit = std::string(argv[3]) != "minimal";
        if (argc > 6) {
            config.memoryMaxBytes = atoll(argv[4]) << 20;
            config.swapMaxBytes = atoll(argv[5]) << 20;
            config.pidsMax = atoi(argv[6]);
        }
        if (argc > 3) {
            if (int r = Check(svc->setConfig(name, config))) return r;
        }
        printf("init=%s memory=%lld MB swap=%lld MB pids=%d network=%s ports=",
               config.imageInit ? "image" : "minimal",
               static_cast<long long>(config.memoryMaxBytes >> 20),
               static_cast<long long>(config.swapMaxBytes >> 20), config.pidsMax,
               linuxcontainerd::NetworkName(config.network).c_str());
        for (size_t i = 0; i < config.ports.size(); i++)
            printf("%s%d:%d", i ? "," : "", config.ports[i].hostPort, config.ports[i].containerPort);
        ::aidl::linuxcontainer::DiskUsage usage;
        if (svc->getDiskUsage(name, &usage).isOk())
            printf(" disk=%lld/%lld MB", static_cast<long long>(usage.usedBytes >> 20),
                   static_cast<long long>(usage.sizeBytes >> 20));
        printf("\n");
        return 0;
    }
    if (cmd == "ports") {
        ::aidl::linuxcontainer::ContainerConfig config;
        if (int r = Check(svc->getConfig(name, &config))) return r;
        config.ports.clear();
        for (int i = 3; i < argc; i++) {
            ::aidl::linuxcontainer::PortForward p;
            if (sscanf(argv[i], "%d:%d", &p.hostPort, &p.containerPort) != 2) {
                Usage();
                return 2;
            }
            config.ports.push_back(p);
        }
        return Check(svc->setConfig(name, config));
    }
    if (cmd == "users") {
        std::vector<::aidl::linuxcontainer::ContainerUser> users;
        if (int r = Check(svc->getUsers(name, &users))) return r;
        for (const auto& u : users)
            printf("%s\t%s\t%s\n", u.name.c_str(), u.admin ? "admin" : "-",
                   toString(u.password).c_str());
        return 0;
    }
    if (cmd == "useradd" && (argc == 4 || argc == 5)) {
        bool admin = argc == 5 && !strcmp(argv[4], "admin");
        return Check(svc->addUser(name, argv[3], ReadLine(), admin));
    }
    if (cmd == "passwd" && argc == 4) return Check(svc->setUserPassword(name, argv[3], ReadLine()));
    if (cmd == "admin" && argc == 5)
        return Check(svc->setUserAdmin(name, argv[3], !strcmp(argv[4], "on")));
    if (cmd == "userdel" && argc == 4) return Check(svc->deleteUser(name, argv[3]));
    if (cmd == "network" && argc == 4) {
        ::aidl::linuxcontainer::ContainerConfig config;
        if (int r = Check(svc->getConfig(name, &config))) return r;
        if (!linuxcontainerd::ParseNetwork(argv[3], &config.network)) {
            Usage();
            return 2;
        }
        return Check(svc->setConfig(name, config));
    }
    if (cmd == "create" && argc == 4) {
        /* The root filesystem from stdin: a file, or a pipe (xz -dc ... |) */
        ndk::ScopedFileDescriptor rootfs(dup(STDIN_FILENO));
        return Check(svc->createContainer(name, rootfs, atoll(argv[3]) << 20));
    }
    Usage();
    return 2;
}
