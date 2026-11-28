#pragma once

#include <string>
#include <vector>

#include "cgroup.h"

namespace linuxcontainerd {

/* The settings of a container, kept next to its image (NAME.conf) */
struct Config {
    bool image_init = false;  // the init of the image, not the minimal one
    Limits limits;
    int owner = 0;                   // the Android user it belongs to
    std::vector<std::string> users;  // its users with a home, as last seen running
};

/* The settings in PATH, the defaults for what it does not say */
Config LoadConfig(const std::string& path);

bool SaveConfig(const std::string& path, const Config& config);

}  // namespace linuxcontainerd
