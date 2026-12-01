// SPDX-License-Identifier: Apache-2.0
/*
 * DNS of the containers: they share the network of Android, which has no
 * resolv.conf, and the servers of the network may be the only reachable ones
 * (networks that block DNS to the outside). The daemon answers on 127.0.0.53
 * (the nameserver of the containers) and passes each query to the resolver of
 * Android for the default network (android_res_nsend): the servers, private
 * DNS and network changes are the ones of Android.
 */
#include "dns.h"

#include <arpa/inet.h>
#include <errno.h>
#include <netinet/in.h>
#include <poll.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

#include <chrono>
#include <map>
#include <thread>
#include <vector>

#include <android-base/logging.h>
#include <android/multinetwork.h>

namespace linuxcontainerd {

namespace {

constexpr char kAddress[] = "127.0.0.53";
constexpr int kMaxPending = 64;
constexpr auto kQueryTimeout = std::chrono::seconds(10);

struct Pending {
    struct sockaddr_storage client;
    socklen_t client_len;
    std::chrono::steady_clock::time_point deadline;
};

void Serve(int sock) {
    std::map<int, Pending> pending;  // resolver fd -> client
    std::vector<uint8_t> buf(65536);
    for (;;) {
        std::vector<struct pollfd> fds;
        fds.push_back({sock, POLLIN, 0});
        for (const auto& [fd, p] : pending) fds.push_back({fd, POLLIN, 0});
        if (poll(fds.data(), fds.size(), 1000) < 0 && errno != EINTR) {
            PLOG(ERROR) << "dns: poll";
            return;
        }

        auto now = std::chrono::steady_clock::now();
        for (size_t i = 1; i < fds.size(); i++) {
            int fd = fds[i].fd;
            Pending& p = pending[fd];
            if (fds[i].revents & (POLLIN | POLLERR | POLLHUP)) {
                int rcode = 0;
                int n = android_res_nresult(fd, &rcode, buf.data(), buf.size());
                if (n > 0)
                    sendto(sock, buf.data(), n, 0,
                           reinterpret_cast<const struct sockaddr*>(&p.client), p.client_len);
                pending.erase(fd);
            } else if (now > p.deadline) {
                android_res_cancel(fd);
                pending.erase(fd);
            }
        }

        if (!(fds[0].revents & POLLIN)) continue;
        Pending p;
        p.client_len = sizeof(p.client);
        ssize_t n = recvfrom(sock, buf.data(), buf.size(), 0,
                             reinterpret_cast<struct sockaddr*>(&p.client), &p.client_len);
        if (n <= 0 || pending.size() >= kMaxPending) continue;
        int fd = android_res_nsend(NETWORK_UNSPECIFIED, buf.data(), n, 0);
        if (fd < 0) {
            LOG(WARNING) << "dns: android_res_nsend: " << strerror(-fd);
            continue;
        }
        p.deadline = now + kQueryTimeout;
        pending[fd] = p;
    }
}

}  // namespace

void StartDnsProxy() {
    int sock = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    struct sockaddr_in addr = {};
    addr.sin_family = AF_INET;
    addr.sin_port = htons(53);
    inet_pton(AF_INET, kAddress, &addr.sin_addr);
    /*
     * SO_REUSEADDR: the DNS of Android's tethering (dnsmasq, which has it too)
     * listens on 0.0.0.0:53, which this address would otherwise keep it from
     */
    int one = 1;
    if (sock >= 0) setsockopt(sock, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    if (sock < 0 || bind(sock, reinterpret_cast<struct sockaddr*>(&addr), sizeof(addr)) < 0) {
        PLOG(ERROR) << "dns: cannot listen on " << kAddress << ":53";
        if (sock >= 0) close(sock);
        return;
    }
    LOG(INFO) << "dns: forwarding " << kAddress << ":53 to the resolver of Android";
    std::thread(Serve, sock).detach();
}

}  // namespace linuxcontainerd
