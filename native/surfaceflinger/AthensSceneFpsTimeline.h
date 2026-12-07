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

#include <algorithm>
#include <format>
#include <limits>
#include <string>

#include <ui/FrameStats.h>
#include <utils/Timers.h>

namespace android {

// Appends estimated legacy latency rows for Scene. The caller emits the display period header.
// FrameStats remains unchanged, and a rejected projection leaves the original dump untouched.
inline bool appendAthensSceneFpsTimeline(const FrameStats& stats, nsecs_t startedMonotonicNs,
                                         nsecs_t panelPeriodNs, unsigned ratio,
                                         std::string& result) {
    constexpr unsigned kMaxRatio = 4;
    constexpr size_t kMaxSourceRows = 4096;
    constexpr nsecs_t kMaxPanelJitterNs = 1'000'000;
    constexpr auto kPendingTime = std::numeric_limits<nsecs_t>::max();

    const size_t count = stats.actualPresentTimesNano.size();
    const nsecs_t now = systemTime(SYSTEM_TIME_MONOTONIC);
    if (count < 2 || count > kMaxSourceRows || stats.desiredPresentTimesNano.size() != count ||
        stats.frameReadyTimesNano.size() != count || startedMonotonicNs <= 0 ||
        startedMonotonicNs > now || ratio < 2 || ratio > kMaxRatio || panelPeriodNs <= 0 ||
        panelPeriodNs > kPendingTime / (2 * ratio)) {
        return false;
    }

    const nsecs_t maxInputGap = 2 * ratio * panelPeriodNs;
    const nsecs_t minOutputStep = panelPeriodNs - std::min(panelPeriodNs / 4, kMaxPanelJitterNs);
    std::string rows;
    bool projected = false;
    nsecs_t lastObserved = 0;
    nsecs_t previous = 0;
    for (size_t i = 0; i < count; ++i) {
        const nsecs_t actual = stats.actualPresentTimesNano[i];
        if (actual > 0 && actual != kPendingTime) {
            if (actual < lastObserved || actual > now) return false;
            lastObserved = actual;

            if (previous >= startedMonotonicNs && previous < actual) {
                const nsecs_t gap = actual - previous;
                const nsecs_t steps = std::min<nsecs_t>(ratio, gap / minOutputStep);
                if (gap <= maxInputGap && steps >= 2) {
                    // Only the two observed endpoints determine the estimates, so overlapping
                    // dumps report the same timestamps. Estimated rows have no producer timing.
                    const nsecs_t step = gap / steps;
                    for (nsecs_t j = 1; j < steps; ++j) {
                        const nsecs_t estimate = previous + j * step;
                        rows.append(std::format("{}\t{}\t{}\n", estimate, estimate, estimate));
                    }
                    projected = true;
                }
            }
        }
        rows.append(std::format("{}\t{}\t{}\n", stats.desiredPresentTimesNano[i], actual,
                                stats.frameReadyTimesNano[i]));
        previous = actual;
    }

    if (!projected) return false;
    rows.push_back('\n');
    result.append(rows);
    return true;
}

} // namespace android
