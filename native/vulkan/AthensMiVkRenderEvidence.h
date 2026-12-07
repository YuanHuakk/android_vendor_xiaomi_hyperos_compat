/* SPDX-License-Identifier: Apache-2.0 */
#pragma once

#include "AthensMotionVectorImage.h"
#include "AthensVulkanFrameWitness.h"

#include <optional>

namespace vulkan::athens {

struct RenderEvidence {
    AthensMotionVectorImage::Source source;
    AthensVulkanFrameWitness::Recording recording;
    uint32_t queueFamily;
};

// Install only for the device selected by the Athens MiVK layer.
PFN_vkVoidFunction WrapRenderEvidenceProc(VkDevice device,
                                          const char* name,
                                          PFN_vkVoidFunction next);
void ForgetRenderEvidenceDevice(VkDevice device);

// Valid only in the same thread during the OEM PostCmdEndRenderPass callback.
std::optional<RenderEvidence> GetRenderEvidence(VkDevice device,
                                                VkImage image,
                                                VkCommandBuffer commandBuffer,
                                                uint32_t width,
                                                uint32_t height);
bool DidRenderImage(VkCommandBuffer commandBuffer, VkImage image);
std::optional<AthensVulkanFrameWitness::Recording> GetClosedRecording(VkCommandBuffer commandBuffer);
bool StillRecording(VkCommandBuffer commandBuffer);
// A successful end keeps the generation alive. Reset/free/pool teardown remove
// it.
bool IsRecordingGeneration(VkCommandBuffer commandBuffer, uint64_t generation);

}  // namespace vulkan::athens
