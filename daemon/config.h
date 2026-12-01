// SPDX-License-Identifier: Apache-2.0
#pragma once

#include <stdint.h>

#include <string>
#include <vector>

#include "cgroup.h"

namespace linuxcontainerd {

/* The settings of a container, kept next to its image (NAME.conf) */
struct Config {
    bool image_init = false;  // the init of the image, not the minimal one
    Limits limits;
    int owner = 0;                   // the Android user it belongs to
    int idmap = -1;                  // its range of host ids (IdmapBase), -1 until it has one
    std::string network = "shared";  // shared, isolated or private (ValidNetwork)
    std::string ports;               // forwarded ports: 8080:80,2222:22 (ParseForwards)
    std::vector<std::string> users;  // its users with a home, as last seen running
};

/* The settings in PATH, the defaults for what it does not say */
Config LoadConfig(const std::string& path);

bool SaveConfig(const std::string& path, const Config& config);

inline bool ValidNetwork(const std::string& n) {
    return n == "shared" || n == "isolated" || n == "private";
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
