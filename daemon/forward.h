// SPDX-License-Identifier: Apache-2.0
#pragma once

#include <stdint.h>

#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

namespace linuxcontainerd {

/* A port of Android forwarded to one of a container (TCP) */
struct Forward {
    uint16_t host;
    uint16_t container;
};

/* "8080:80,2222:22" as forwards; false if malformed */
bool ParseForwards(const std::string& text, std::vector<Forward>* forwards);
std::string FormatForwards(const std::vector<Forward>& forwards);

/*
 * The forwarded ports of the containers with a network of their own: the
 * service listens on the ports of Android and connects each connection to
 * 127.0.0.1 of the container, in its network namespace (a socket made there
 * by a thread that enters it), copying both ways.
 */
class PortForwarder {
  public:
    /* NETNS_FD: the network namespace of the container (dup'ed) */
    void Start(const std::string& name, int netns_fd, const std::vector<Forward>& forwards);
    void Stop(const std::string& name);

  private:
    struct Listener;
    std::mutex mu_;
    std::map<std::string, std::vector<std::shared_ptr<Listener>>> listeners_;
};

}  // namespace linuxcontainerd
