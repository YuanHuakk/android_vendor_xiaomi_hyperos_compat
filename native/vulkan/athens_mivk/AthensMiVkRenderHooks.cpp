/* SPDX-License-Identifier: Apache-2.0 */
#include "AthensMiVkRenderHooks.h"

#include <dlfcn.h>

#include <array>
#include <atomic>
#include <cstddef>
#include <cstring>
#include <mutex>

namespace {

// Exact Athens 406 ARM64 ABI. The OEM's allocator, RefBase construction, and original virtual
// destruction remain in use. These are the only two member offsets this bridge reads or writes.
constexpr std::size_t kReadyOffset = 0x28;
constexpr std::size_t kRenderModuleSurfaceOffset = 0x268;
constexpr uint32_t kRgba1010102 = 0x2b;
constexpr VkExtent2D kVectorExtent{60, 27};

constexpr char kStockDestructor[] = "_ZN7android19MotionVectorSurfaceD1Ev";
constexpr char kStockBaseDestructor[] = "_ZN7android19MotionVectorSurfaceD2Ev";
constexpr uintptr_t kStockBaseDestructorOffset = 0x66f224;

extern "C" void StockBaseDestructor(void* surface) asm("_ZN7android19MotionVectorSurfaceD2Ev");

struct SurfaceState {
    void* object = nullptr;
    uint64_t generation = 0;
    bool configured = false;
};

std::atomic<const AthensMiVkRenderCallbacks*> gCallbacks{nullptr};
std::atomic<bool> gOemBound{false};
std::mutex gSurfaceMutex;
std::array<SurfaceState, 8> gSurfaces;
uint64_t gNextSurfaceGeneration = 1;

const AthensMiVkRenderCallbacks* ReadyCallbacks() {
    return gOemBound.load(std::memory_order_acquire) ? gCallbacks.load(std::memory_order_acquire)
                                                     : nullptr;
}

// JUMP_SLOT entries in 406 libmivk.so, plus the complete destructor in its vtable.
// `dlsym(oemHandle, ...)` can resolve the original even if libmivk was loaded before the bridge.
// Inspect the relocated pointers as well to verify that actual OEM call sites land in this DSO.
bool OemCallsUseBridge(const Dl_info& oem, const Dl_info& bridge) {
    struct Relocation {
        uintptr_t offset;
        const char* symbol;
    };
    constexpr Relocation kRelocations[] = {
            {0x828d58, "_ZN7android19MotionVectorSurface4initEjj"},
            {0x828d60, "_ZN7android19MotionVectorSurface10updateSizeEjj"},
            {0x828d68, "_ZN7android19MotionVectorSurface18queueGraphicBufferEi"},
            {0x828d70, "_ZN7android19MotionVectorSurface16getGraphicBufferEPNS_2spINS_13GraphicBufferEEE"},
            {0x8297e0, kStockDestructor},
            {0x818148, kStockDestructor},
            {0x8266f0, "_ZN7android10EMVMonitor12getEMVStatusEv"},
            {0x82a370, "_ZN6vulkan4mivk3app6module22MiVkYuanshenMIMVModule27scaleVkImageToGraphicBuffer"
                       "EP10VkDevice_TP18VkPhysicalDevice_TP9VkImage_T8VkFormatjjP17VkCommandBuffer_T"},
    };
    const auto base = reinterpret_cast<uintptr_t>(oem.dli_fbase);
    for (const auto& entry : kRelocations) {
        const auto* address = reinterpret_cast<const char*>(base + entry.offset);
        Dl_info slotInfo{};
        if (!dladdr(address + sizeof(void*) - 1, &slotInfo) || slotInfo.dli_fbase != oem.dli_fbase) {
            return false;
        }
        const void* target;
        std::memcpy(&target, address, sizeof(target));
        Dl_info targetInfo{};
        if (!target || !dladdr(target, &targetInfo) || targetInfo.dli_fbase != bridge.dli_fbase ||
            !targetInfo.dli_sname || std::strcmp(targetInfo.dli_sname, entry.symbol) != 0) {
            return false;
        }
    }
    return true;
}

} // namespace

extern "C" [[gnu::visibility("default")]] bool AthensMiVkInstallRenderCallbacks(
        const AthensMiVkRenderCallbacks* callbacks) {
    if (!callbacks || callbacks->version != kAthensMiVkRenderAbiVersion ||
        callbacks->size != sizeof(AthensMiVkRenderCallbacks) || !callbacks->isArmed ||
        !callbacks->record || !callbacks->retire) {
        return false;
    }
    const AthensMiVkRenderCallbacks* previous = nullptr;
    return gCallbacks.compare_exchange_strong(previous, callbacks, std::memory_order_acq_rel) ||
            previous == callbacks;
}

extern "C" [[gnu::visibility("default")]] int AthensMiVkProducerAbiVersion() {
    return gCallbacks.load(std::memory_order_acquire) ? kAthensMiVkRenderAbiVersion : 0;
}

extern "C" [[gnu::visibility("default")]] bool AthensMiVkProducerBindOem(void* oemHandle) {
    if (!oemHandle || AthensMiVkProducerAbiVersion() != kAthensMiVkRenderAbiVersion) return false;

    // D1 and D2 are the exact same implementation in 406. Linking D2 also keeps a strong dependency
    // on the OEM library, so the loader relocates the OEM PLT in the bridge's local load group.
    const auto stockD2 = reinterpret_cast<decltype(&StockBaseDestructor)>(
            dlsym(oemHandle, kStockBaseDestructor));
    const auto stockD1 = reinterpret_cast<decltype(&StockBaseDestructor)>(
            dlsym(oemHandle, kStockDestructor));
    if (!stockD2 || stockD2 != stockD1 || stockD2 != StockBaseDestructor) return false;

    Dl_info oem{};
    Dl_info bridge{};
    if (!dladdr(reinterpret_cast<const void*>(stockD2), &oem) ||
        !dladdr(reinterpret_cast<const void*>(&ReadyCallbacks), &bridge) ||
        reinterpret_cast<uintptr_t>(stockD2) - reinterpret_cast<uintptr_t>(oem.dli_fbase) !=
                kStockBaseDestructorOffset ||
        !OemCallsUseBridge(oem, bridge)) {
        return false;
    }

    gOemBound.store(true, std::memory_order_release);
    return true;
}

extern "C" [[gnu::visibility("default")]] PFN_vkVoidFunction AthensMiVkObserveDeviceProc(
        VkDevice device, const char* name, PFN_vkVoidFunction downstream) {
    const auto* callbacks = ReadyCallbacks();
    if (callbacks && callbacks->observeDeviceProc && device && name && downstream) {
        if (auto observed = callbacks->observeDeviceProc(callbacks->context, device, name,
                                                         downstream)) {
            return observed;
        }
    }
    return downstream;
}

extern "C" [[gnu::visibility("default")]] void SurfaceInit(void* object, uint32_t format,
                                                          uint32_t blastFormat)
        asm("_ZN7android19MotionVectorSurface4initEjj");
extern "C" void SurfaceInit(void* object, uint32_t format, uint32_t blastFormat) {
    if (!ReadyCallbacks() || !object || format != kRgba1010102 || blastFormat != kRgba1010102) {
        return;
    }

    std::lock_guard lock(gSurfaceMutex);
    for (const auto& surface : gSurfaces) {
        if (surface.object == object) return;
    }
    for (auto& surface : gSurfaces) {
        if (surface.object || gNextSurfaceGeneration == 0) continue;
        surface = {object, gNextSurfaceGeneration++, false};
        // The OEM constructor's call sites read this byte immediately after init returns. It is
        // set before publication once and stays untouched for the lifetime of the object.
        static_cast<unsigned char*>(object)[kReadyOffset] = 1;
        return;
    }
}

extern "C" [[gnu::visibility("default")]] void SurfaceUpdateSize(void* object, uint32_t width,
                                                                uint32_t height)
        asm("_ZN7android19MotionVectorSurface10updateSizeEjj");
extern "C" void SurfaceUpdateSize(void* object, uint32_t width, uint32_t height) {
    if (!object) return;

    std::lock_guard lock(gSurfaceMutex);
    for (auto& surface : gSurfaces) {
        if (surface.object != object) continue;
        surface.configured = width == kVectorExtent.width && height == kVectorExtent.height;
        return;
    }
}

extern "C" [[gnu::visibility("default")]] void SurfaceDestroy(void* object)
        asm("_ZN7android19MotionVectorSurfaceD1Ev");
extern "C" void SurfaceDestroy(void* object) {
    uint64_t generation = 0;
    {
        std::lock_guard lock(gSurfaceMutex);
        for (auto& surface : gSurfaces) {
            if (surface.object != object) continue;
            generation = surface.generation;
            surface = {};
            break;
        }
    }
    if (generation != 0) {
        if (const auto* callbacks = ReadyCallbacks()) {
            callbacks->retire(callbacks->context, generation);
        }
    }
    StockBaseDestructor(object);
}

extern "C" [[gnu::visibility("default")]] int SurfaceGetBuffer(void*, void*)
        asm("_ZN7android19MotionVectorSurface16getGraphicBufferEPNS_2spINS_13GraphicBufferEEE");
extern "C" int SurfaceGetBuffer(void*, void*) {
    return -1;
}

extern "C" [[gnu::visibility("default")]] void SurfaceQueueBuffer(void*, int)
        asm("_ZN7android19MotionVectorSurface18queueGraphicBufferEi");
extern "C" void SurfaceQueueBuffer(void*, int) {}

extern "C" [[gnu::visibility("default")]] int GetEmvStatus(void*)
        asm("_ZN7android10EMVMonitor12getEMVStatusEv");
extern "C" int GetEmvStatus(void*) {
    const auto* callbacks = ReadyCallbacks();
    return callbacks && callbacks->isArmed(callbacks->context) ? 1 : 0;
}

extern "C" [[gnu::visibility("default")]] VkResult ScaleGameVector(
        void* module, VkDevice device, VkPhysicalDevice physicalDevice, VkImage image,
        VkFormat format, uint32_t width, uint32_t height, VkCommandBuffer commandBuffer)
        asm("_ZN6vulkan4mivk3app6module22MiVkYuanshenMIMVModule27scaleVkImageToGraphicBuffer"
            "EP10VkDevice_TP18VkPhysicalDevice_TP9VkImage_T8VkFormatjjP17VkCommandBuffer_T");
extern "C" VkResult ScaleGameVector(void* module, VkDevice, VkPhysicalDevice, VkImage image,
                                    VkFormat, uint32_t width, uint32_t height,
                                    VkCommandBuffer commandBuffer) {
    const auto* callbacks = ReadyCallbacks();
    if (!callbacks || !module || !image || !commandBuffer || !width || !height ||
        !callbacks->isArmed(callbacks->context)) {
        return VK_SUCCESS;
    }
    void* object;
    std::memcpy(&object, static_cast<const unsigned char*>(module) + kRenderModuleSurfaceOffset,
                sizeof(object));
    if (!object) return VK_SUCCESS;

    uint64_t generation = 0;
    {
        std::lock_guard lock(gSurfaceMutex);
        for (const auto& surface : gSurfaces) {
            if (surface.object == object && surface.configured) {
                generation = surface.generation;
                break;
            }
        }
    }
    if (generation == 0) return VK_SUCCESS;

    // 406 PostVkCmdEndRenderPass populates the source image, extent and command buffer. The
    // remaining ABI argument registers are scratch, and the original implementation ignores them.
    const AthensMiVkRenderInput input{commandBuffer, image, {width, height}, kVectorExtent,
                                     kRgba1010102, generation};
    // OEM handles VK_SUCCESS by continuing the original app render path. A skipped vector must
    // not affect the game's render pass or cause a repeated error log on its render thread.
    const VkResult result = callbacks->record(callbacks->context, &input);
    return result == VK_NOT_READY ? VK_SUCCESS : result;
}
