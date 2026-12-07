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

#include <binder/IBinder.h>
#include <gui/BufferItemConsumer.h>
#include <utils/Timers.h>

#include <atomic>
#include <memory>
#include <optional>

namespace android {

inline constexpr int kAthensMotionVectorAcquiredBuffers = 2;

struct AthensMotionVectorQueue {
    sp<IBinder> producer;
    sp<BufferItemConsumer> consumer;
    std::shared_ptr<std::atomic_bool> revoked;
};

std::optional<AthensMotionVectorQueue> createAthensMotionVectorQueue(int32_t uid, int32_t pid,
                                                                   nsecs_t maximumDequeueTimeout);

} // namespace android
