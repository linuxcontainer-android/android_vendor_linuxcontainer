#pragma once

#include <string>

#include "cgroup.h"

namespace linuxcontainerd {

/* The settings of a container, kept next to its image (NAME.conf) */
struct Config {
    bool image_init = false;  // the init of the image, not the minimal one
    Limits limits;
};

/* The settings in PATH, the defaults for what it does not say */
Config LoadConfig(const std::string& path);

bool SaveConfig(const std::string& path, const Config& config);

}  // namespace linuxcontainerd
