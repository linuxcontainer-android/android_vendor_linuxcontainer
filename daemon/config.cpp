// SPDX-License-Identifier: Apache-2.0
/*
 * The settings of a container: a few "key=value" lines next to its image.
 *   init=minimal|image ("systemd" is read as image)
 *   memory_max=BYTES
 *   swap_max=BYTES
 *   pids_max=N
 *   owner=ANDROID_USER (0 if missing: containers made before there were owners)
 *   users=NAME,NAME... (its users with a home, as last seen running)
 *   idmap=SLOT (its range of host ids: IdmapBase)
 *   network=shared|isolated|private
 *   ports=HOST:CONTAINER,... (forwarded TCP ports)
 * A missing file or key means the default.
 */
#include "config.h"

#include <fcntl.h>
#include <unistd.h>

#include <android-base/file.h>
#include <android-base/logging.h>
#include <android-base/parseint.h>
#include <android-base/strings.h>

namespace linuxcontainerd {

Config LoadConfig(const std::string& path) {
    Config config;
    config.limits = DefaultLimits();
    std::string text;
    if (!::android::base::ReadFileToString(path, &text)) return config;
    for (const std::string& line : ::android::base::Split(text, "\n")) {
        size_t eq = line.find('=');
        if (eq == std::string::npos) continue;
        std::string key = ::android::base::Trim(line.substr(0, eq));
        std::string value = ::android::base::Trim(line.substr(eq + 1));
        int64_t n;
        if (key == "init") {
            config.image_init = value == "image" || value == "systemd";
        } else if (key == "memory_max" && ::android::base::ParseInt(value, &n) && n > 0) {
            config.limits.memory_max = n;
        } else if (key == "swap_max" && ::android::base::ParseInt(value, &n) && n >= 0) {
            config.limits.swap_max = n;
        } else if (key == "pids_max" && ::android::base::ParseInt(value, &n) && n > 0) {
            config.limits.pids_max = n;
        } else if (key == "owner" && ::android::base::ParseInt(value, &n) && n >= 0) {
            config.owner = static_cast<int>(n);
        } else if (key == "idmap" && ::android::base::ParseInt(value, &n) && n >= 0 &&
                   n < kIdmapSlots) {
            config.idmap = static_cast<int>(n);
        } else if (key == "network") {
            ParseNetwork(value, &config.network);
        } else if (key == "ports") {
            ParseForwards(value, &config.forwards);
        } else if (key == "users" && !value.empty()) {
            config.users = ::android::base::Split(value, ",");
        }
    }
    return config;
}

bool SaveConfig(const std::string& path, const Config& config) {
    std::string text = std::string("init=") + (config.image_init ? "image" : "minimal") + "\n" +
                       "memory_max=" + std::to_string(config.limits.memory_max) + "\n" +
                       "swap_max=" + std::to_string(config.limits.swap_max) + "\n" +
                       "pids_max=" + std::to_string(config.limits.pids_max) + "\n" +
                       "owner=" + std::to_string(config.owner) + "\n" +
                       (config.idmap >= 0 ? "idmap=" + std::to_string(config.idmap) + "\n" : "") +
                       "network=" + NetworkName(config.network) + "\n" +
                       "ports=" + FormatForwards(config.forwards) + "\n" +
                       "users=" + ::android::base::Join(config.users, ",") + "\n";
    /* Written aside and renamed: never half a file */
    std::string tmp = path + ".new";
    if (!::android::base::WriteStringToFile(text, tmp, 0600, getuid(), getgid()) ||
        rename(tmp.c_str(), path.c_str()) < 0) {
        PLOG(ERROR) << "save " << path;
        unlink(tmp.c_str());
        return false;
    }
    return true;
}

}  // namespace linuxcontainerd
