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

#include <array>
#include <cstddef>
#include <cstdint>
#include <span>

namespace android::athens {

inline constexpr size_t kMotionVectorColumns = 60;
inline constexpr size_t kMotionVectorRows = 27;
inline constexpr size_t kMotionVectorWordCount = 1644;
inline constexpr uint32_t kMaxMotionVectorDimension = 4096;

using MotionVectorPayload = std::array<float, kMotionVectorWordCount>;

enum class MotionVectorFormat : uint8_t { Rgba8888, Rgba1010102, Rgba1010102XHigh };

struct MotionVectorImage {
    std::span<const std::byte> bytes;
    uint32_t width;
    uint32_t height;
    size_t rowBytes;
    MotionVectorFormat format;
};

const MotionVectorPayload& idleMotionVectorPayload();
bool encodeMotionVectors(const MotionVectorImage& image, uint32_t scaleWidth, uint32_t scaleHeight,
                         MotionVectorPayload& payload);

} // namespace android::athens
