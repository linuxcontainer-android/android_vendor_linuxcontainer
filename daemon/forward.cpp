// SPDX-License-Identifier: Apache-2.0
#include "forward.h"

#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <poll.h>
#include <sched.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

#include <atomic>
#include <thread>

#include <android-base/logging.h>
#include <android-base/parseint.h>
#include <android-base/strings.h>
#include <android-base/unique_fd.h>

namespace linuxcontainerd {

using ::android::base::unique_fd;

bool ParseForwards(const std::string& text, std::vector<Forward>* forwards) {
    forwards->clear();
    for (std::string item : ::android::base::Split(text, ",")) {
        item = ::android::base::Trim(item);
        if (item.empty()) continue;
        std::vector<std::string> ports = ::android::base::Split(item, ":");
        Forward f;
        if (ports.size() != 2 || !::android::base::ParseUint(ports[0], &f.host) ||
            !::android::base::ParseUint(ports[1], &f.container) || f.host == 0 ||
            f.container == 0)
            return false;
        forwards->push_back(f);
    }
    return true;
}

std::string FormatForwards(const std::vector<Forward>& forwards) {
    std::string s;
    for (const Forward& f : forwards) {
        if (!s.empty()) s += ",";
        s += std::to_string(f.host) + ":" + std::to_string(f.container);
    }
    return s;
}

struct PortForwarder::Listener {
    unique_fd sock;
    unique_fd netns;  // of the container
    Forward forward;
    std::string name;
    std::atomic<bool> stopped{false};
};

namespace {

/* A TCP socket in the network namespace NETNS, made by this thread entering it */
unique_fd SocketIn(int netns) {
    unique_fd ours(open("/proc/thread-self/ns/net", O_RDONLY | O_CLOEXEC));
    if (ours < 0 || setns(netns, CLONE_NEWNET) < 0) return {};
    unique_fd s(socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0));
    if (setns(ours.get(), CLONE_NEWNET) < 0) PLOG(FATAL) << "forward: back to Android's network";
    return s;
}

/* Copies both ways until either side is done */
void Relay(unique_fd a, unique_fd b) {
    char buf[16384];
    struct pollfd fds[2] = {{a.get(), POLLIN, 0}, {b.get(), POLLIN, 0}};
    bool open[2] = {true, true};
    while (open[0] || open[1]) {
        for (int i = 0; i < 2; i++) fds[i].events = open[i] ? POLLIN : 0;
        if (poll(fds, 2, -1) < 0) {
            if (errno == EINTR) continue;
            return;
        }
        for (int i = 0; i < 2; i++) {
            if (!open[i] || !(fds[i].revents & (POLLIN | POLLHUP | POLLERR))) continue;
            ssize_t n = read(fds[i].fd, buf, sizeof(buf));
            int to = fds[1 - i].fd;
            if (n <= 0) {
                /* Its side is done: the other learns it, and may still answer */
                open[i] = false;
                shutdown(to, SHUT_WR);
                continue;
            }
            for (ssize_t off = 0; off < n;) {
                ssize_t w = write(to, buf + off, n - off);
                if (w <= 0) return;
                off += w;
            }
        }
    }
}

}  // namespace

void PortForwarder::Start(const std::string& name, int netns_fd,
                          const std::vector<Forward>& forwards) {
    Stop(name);
    std::lock_guard<std::mutex> l(mu_);
    for (const Forward& f : forwards) {
        auto listener = std::make_shared<Listener>();
        listener->forward = f;
        listener->name = name;
        listener->netns.reset(fcntl(netns_fd, F_DUPFD_CLOEXEC, 0));
        /* IPv6 and IPv4 (mapped) on every address of Android */
        listener->sock.reset(socket(AF_INET6, SOCK_STREAM | SOCK_CLOEXEC, 0));
        int zero = 0, one = 1;
        setsockopt(listener->sock.get(), IPPROTO_IPV6, IPV6_V6ONLY, &zero, sizeof(zero));
        setsockopt(listener->sock.get(), SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
        sockaddr_in6 addr = {};
        addr.sin6_family = AF_INET6;
        addr.sin6_addr = in6addr_any;
        addr.sin6_port = htons(f.host);
        if (listener->netns < 0 || listener->sock < 0 ||
            bind(listener->sock.get(), reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) < 0 ||
            listen(listener->sock.get(), 16) < 0) {
            PLOG(ERROR) << name << ": cannot forward port " << f.host;
            continue;
        }
        LOG(INFO) << name << ": port " << f.host << " forwarded to its port " << f.container;
        std::thread([listener] {
            for (;;) {
                unique_fd client(accept4(listener->sock.get(), nullptr, nullptr, SOCK_CLOEXEC));
                if (listener->stopped) return;
                if (client < 0) {
                    if (errno == EINTR || errno == ECONNABORTED) continue;
                    return;
                }
                std::thread([listener, c = std::move(client)]() mutable {
                    unique_fd server = SocketIn(listener->netns.get());
                    sockaddr_in to = {};
                    to.sin_family = AF_INET;
                    to.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
                    to.sin_port = htons(listener->forward.container);
                    if (server < 0 ||
                        connect(server.get(), reinterpret_cast<sockaddr*>(&to), sizeof(to)) < 0)
                        return;
                    Relay(std::move(c), std::move(server));
                }).detach();
            }
        }).detach();
        listeners_[name].push_back(listener);
    }
}

void PortForwarder::Stop(const std::string& name) {
    std::lock_guard<std::mutex> l(mu_);
    auto it = listeners_.find(name);
    if (it == listeners_.end()) return;
    for (auto& listener : it->second) {
        listener->stopped = true;
        /* accept() returns: the thread sees it stopped */
        shutdown(listener->sock.get(), SHUT_RDWR);
    }
    listeners_.erase(it);
}

}  // namespace linuxcontainerd
