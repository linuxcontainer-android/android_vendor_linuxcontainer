// SPDX-License-Identifier: Apache-2.0
#pragma once

#include <stdint.h>

#include <algorithm>
#include <cctype>
#include <string>
#include <vector>

#include <aidl/linuxcontainer/Network.h>
#include <android/binder_enums.h>

#include "cgroup.h"
#include "forward.h"

namespace linuxcontainerd {

/* The settings of a container, kept next to its image (NAME.conf) */
struct Config {
    bool image_init = false;  // the init of the image, not the minimal one
    Limits limits;
    int owner = 0;                   // the Android user it belongs to
    int idmap = -1;                  // its range of host ids (IdmapBase), -1 until it has one
    ::aidl::linuxcontainer::Network network = ::aidl::linuxcontainer::Network::SHARED;
    std::vector<Forward> forwards;   // its forwarded ports, with a network of its own
    std::vector<std::string> users;  // its users with a home, as last seen running
};

/* The settings in PATH, the defaults for what it does not say */
Config LoadConfig(const std::string& path);

bool SaveConfig(const std::string& path, const Config& config);

/* A network by its name in the settings and on the command lines: "shared", "isolated", "private" */
inline std::string NetworkName(::aidl::linuxcontainer::Network network) {
    std::string name = ::aidl::linuxcontainer::toString(network);
    std::transform(name.begin(), name.end(), name.begin(),
                   [](unsigned char c) { return std::tolower(c); });
    return name;
}

inline bool ParseNetwork(const std::string& name, ::aidl::linuxcontainer::Network* network) {
    for (::aidl::linuxcontainer::Network n : ndk::enum_range<::aidl::linuxcontainer::Network>()) {
        if (NetworkName(n) == name) {
            *network = n;
            return true;
        }
    }
    return false;
}

/*
 * The ids of the host the ids 0-65535 of a container are: from 2000000000, a
 * block of 100000 for each container. As a multiple of 100000, an id keeps the
 * "app id" (id % 100000) it had: what the network rules of Android go by.
 */
constexpr uint32_t kIdmapFirst = 2000000000u;
constexpr uint32_t kIdmapStride = 100000u;
constexpr uint32_t kIdmapSize = 65536u;
constexpr int kIdmapSlots = 20000;
inline uint32_t IdmapBase(int slot) {
    return kIdmapFirst + static_cast<uint32_t>(slot) * kIdmapStride;
}

}  // namespace linuxcontainerd
