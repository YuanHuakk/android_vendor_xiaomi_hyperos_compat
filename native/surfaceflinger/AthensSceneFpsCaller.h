/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

#pragma once

#include <android-base/file.h>
#include <private/android_filesystem_config.h>

#include <charconv>
#include <optional>
#include <string>
#include <string_view>
#include <sys/types.h>

namespace android {

namespace athens::scene_fps_caller {

struct ProcessIdentity {
    std::string name;
    pid_t parent = -1;
    uid_t effectiveUid = static_cast<uid_t>(-1);
};

template <typename Integer>
bool readNumber(std::string_view& fields, Integer& value) {
    const size_t start = fields.find_first_not_of(" \t");
    if (start == std::string_view::npos) return false;
    fields.remove_prefix(start);
    const char* end = fields.data() + fields.size();
    const auto [next, error] = std::from_chars(fields.data(), end, value);
    if (error != std::errc{} || (next != end && *next != '\t' && *next != ' ')) return false;
    fields.remove_prefix(next - fields.data());
    return true;
}

inline std::optional<ProcessIdentity> readIdentity(pid_t pid) {
    if (pid <= 1) return std::nullopt;
    std::string status;
    if (!base::ReadFileToString("/proc/" + std::to_string(pid) + "/status", &status)) {
        return std::nullopt;
    }

    ProcessIdentity identity;
    std::string_view remaining(status);
    while (!remaining.empty()) {
        const size_t newline = remaining.find('\n');
        if (newline == std::string_view::npos) break;
        const std::string_view line = remaining.substr(0, newline);
        remaining.remove_prefix(newline + 1);
        if (line.substr(0, 6) == "Name:\t") {
            identity.name = line.substr(6);
        } else if (line.substr(0, 6) == "PPid:\t") {
            std::string_view fields = line.substr(6);
            if (!readNumber(fields, identity.parent)) return std::nullopt;
        } else if (line.substr(0, 5) == "Uid:\t") {
            std::string_view fields = line.substr(5);
            uid_t realUid;
            if (!readNumber(fields, realUid) || !readNumber(fields, identity.effectiveUid)) {
                return std::nullopt;
            }
        }
    }
    if (identity.name.empty() || identity.parent < 0 ||
        identity.effectiveUid == static_cast<uid_t>(-1)) {
        return std::nullopt;
    }
    return identity;
}

} // namespace athens::scene_fps_caller

// Call after SurfaceFlinger has checked the caller's dump permission.
inline bool isAthensSceneFpsCaller(pid_t pid, uid_t uid) {
    if (uid != AID_ROOT && uid != AID_SHELL) return false;
    const auto caller = athens::scene_fps_caller::readIdentity(pid);
    if (!caller || caller->effectiveUid != uid) return false;
    if (caller->name == "scene-daemon") return true;
    if (caller->name != "dumpsys") return false;

    const auto parent = athens::scene_fps_caller::readIdentity(caller->parent);
    return parent && parent->name == "scene-daemon" && parent->effectiveUid == uid;
}

} // namespace android
