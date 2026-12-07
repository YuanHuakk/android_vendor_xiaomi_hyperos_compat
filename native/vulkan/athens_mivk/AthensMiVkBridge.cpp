/*
 * Copyright (C) 2026 The Android Open Source Project
 * SPDX-License-Identifier: Apache-2.0
 */

#include <dlfcn.h>
#include <vulkan/vulkan_core.h>

#include <cstddef>
#include <cstring>

// The strong factory reference keeps the OEM ELF in this bridge's local dependency group.
// Loading the OEM independently would bind its PLT before the render replacements are in scope.
extern "C" void* createInstance();
extern "C" int AthensMiVkProducerAbiVersion() __attribute__((weak));
extern "C" bool AthensMiVkProducerBindOem(void* oemHandle) __attribute__((weak));
extern "C" PFN_vkVoidFunction AthensMiVkObserveDeviceProc(VkDevice device, const char* name,
                                                        PFN_vkVoidFunction downstream)
        __attribute__((weak));

namespace {

constexpr int kBridgeAbiVersion = 1;
constexpr size_t kIsEnabledVtableOffset = 0x18;
constexpr char kOemLibrary[] = "libmivk.so";
constexpr char kIsEnabledSymbol[] = "_ZN6vulkan12MiVkStubImpl9isEnabledEv";

using OemFactory = void* (*)();
using OemIsEnabled = bool (*)(void*);

struct OemApi {
    void* handle;
    OemFactory factory;
    OemIsEnabled isEnabled;
    PFN_vkGetInstanceProcAddr getInstanceProcAddr;
    PFN_vkGetDeviceProcAddr getDeviceProcAddr;
    PFN_vkEnumerateInstanceLayerProperties enumerateInstanceLayers;
    PFN_vkEnumerateInstanceExtensionProperties enumerateInstanceExtensions;
    PFN_vkEnumerateDeviceLayerProperties enumerateDeviceLayers;
    PFN_vkEnumerateDeviceExtensionProperties enumerateDeviceExtensions;

    bool complete() const {
        return handle && factory && isEnabled && getInstanceProcAddr && getDeviceProcAddr &&
                enumerateInstanceLayers && enumerateInstanceExtensions && enumerateDeviceLayers &&
                enumerateDeviceExtensions;
    }
};

template <typename Function>
Function resolve(void* handle, const char* name) {
    return reinterpret_cast<Function>(dlsym(handle, name));
}

OemApi resolveOemApi() {
    Dl_info factoryOwner{};
    if (dladdr(reinterpret_cast<const void*>(createInstance), &factoryOwner) == 0 ||
        !factoryOwner.dli_fname) {
        return {};
    }
    const char* slash = std::strrchr(factoryOwner.dli_fname, '/');
    const char* basename = slash ? slash + 1 : factoryOwner.dli_fname;
    if (std::strcmp(basename, kOemLibrary) != 0) return {};

    // This must resolve the dependency already bound with the bridge. Its handle also permits
    // the producer replacements to look up the original implementations without recursion.
    void* handle = dlopen(factoryOwner.dli_fname, RTLD_NOW | RTLD_LOCAL | RTLD_NOLOAD);
    if (!handle) return {};
    OemApi api{
            handle,
            resolve<OemFactory>(handle, "createInstance"),
            resolve<OemIsEnabled>(handle, kIsEnabledSymbol),
            resolve<PFN_vkGetInstanceProcAddr>(handle, "MiVkGetInstanceProcAddr"),
            resolve<PFN_vkGetDeviceProcAddr>(handle, "MiVkGetDeviceProcAddr"),
            resolve<PFN_vkEnumerateInstanceLayerProperties>(handle,
                                                         "MiVkEnumerateInstanceLayerProperties"),
            resolve<PFN_vkEnumerateInstanceExtensionProperties>(
                    handle, "MiVkEnumerateInstanceExtensionProperties"),
            resolve<PFN_vkEnumerateDeviceLayerProperties>(handle,
                                                       "MiVkEnumerateDeviceLayerProperties"),
            resolve<PFN_vkEnumerateDeviceExtensionProperties>(
                    handle, "MiVkEnumerateDeviceExtensionProperties"),
    };
    if (api.complete() && api.factory == createInstance) return api;
    dlclose(handle);
    return {};
}

const OemApi& getOemApi() {
    static const OemApi api = resolveOemApi();
    return api;
}

bool startOem(const OemApi& api) {
    if (!api.complete() || !AthensMiVkProducerBindOem(api.handle)) return false;

    // The factory returns a stock process-lifetime object. HyperOS Vulkan dispatches its
    // isEnabled() virtual at address-point +0x18. Verify that slot before calling it.
    void* instance = api.factory();
    if (!instance) return false;
    const std::byte* vtable = nullptr;
    std::memcpy(&vtable, instance, sizeof(vtable));
    if (!vtable) return false;
    OemIsEnabled isEnabled = nullptr;
    std::memcpy(&isEnabled, vtable + kIsEnabledVtableOffset, sizeof(isEnabled));
    return isEnabled == api.isEnabled && isEnabled(instance);
}

const OemApi* getEnabledApi() {
    if (!AthensMiVkProducerAbiVersion || !AthensMiVkProducerBindOem ||
        AthensMiVkProducerAbiVersion() != kBridgeAbiVersion) {
        return nullptr;
    }
    const OemApi& api = getOemApi();
    static const bool enabled = startOem(api);
    return enabled ? &api : nullptr;
}

VkResult enumerateUnavailable(uint32_t* count, const char* layerName = nullptr) {
    if (!count) return VK_ERROR_INITIALIZATION_FAILED;
    *count = 0;
    return layerName ? VK_ERROR_LAYER_NOT_PRESENT : VK_SUCCESS;
}

VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL getBridgeDeviceProcAddr(VkDevice device, const char* name) {
    const OemApi* api = getEnabledApi();
    if (!api || !name) return nullptr;
    const auto downstream = api->getDeviceProcAddr(device, name);
    if (!downstream) return nullptr;
    if (std::strcmp(name, "vkGetDeviceProcAddr") == 0) {
        return reinterpret_cast<PFN_vkVoidFunction>(getBridgeDeviceProcAddr);
    }
    return AthensMiVkObserveDeviceProc ? AthensMiVkObserveDeviceProc(device, name, downstream)
                                      : downstream;
}

VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL getBridgeInstanceProcAddr(VkInstance instance,
                                                                  const char* name) {
    const OemApi* api = getEnabledApi();
    if (!api || !name) return nullptr;
    const auto downstream = api->getInstanceProcAddr(instance, name);
    if (!downstream) return nullptr;
    if (std::strcmp(name, "vkGetInstanceProcAddr") == 0) {
        return reinterpret_cast<PFN_vkVoidFunction>(getBridgeInstanceProcAddr);
    }
    if (std::strcmp(name, "vkGetDeviceProcAddr") == 0) {
        return reinterpret_cast<PFN_vkVoidFunction>(getBridgeDeviceProcAddr);
    }
    return downstream;
}

} // namespace

#define ATHENS_MIVK_EXPORT extern "C" __attribute__((visibility("default")))

ATHENS_MIVK_EXPORT int AthensMiVkBridgeVersion() {
    return getEnabledApi() ? kBridgeAbiVersion : 0;
}

// Shell probes may verify the load group and exports without starting the OEM factory.
ATHENS_MIVK_EXPORT int AthensMiVkBridgeProbe() {
    return getOemApi().complete() ? kBridgeAbiVersion : 0;
}

ATHENS_MIVK_EXPORT VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL
vkGetInstanceProcAddr(VkInstance instance, const char* name) {
    return getBridgeInstanceProcAddr(instance, name);
}

ATHENS_MIVK_EXPORT VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL
vkGetDeviceProcAddr(VkDevice device, const char* name) {
    return getBridgeDeviceProcAddr(device, name);
}

ATHENS_MIVK_EXPORT VKAPI_ATTR VkResult VKAPI_CALL
vkEnumerateInstanceLayerProperties(uint32_t* count, VkLayerProperties* properties) {
    const OemApi* api = getEnabledApi();
    return api ? api->enumerateInstanceLayers(count, properties) : enumerateUnavailable(count);
}

ATHENS_MIVK_EXPORT VKAPI_ATTR VkResult VKAPI_CALL
vkEnumerateInstanceExtensionProperties(const char* layerName, uint32_t* count,
                                       VkExtensionProperties* properties) {
    const OemApi* api = getEnabledApi();
    return api ? api->enumerateInstanceExtensions(layerName, count, properties)
               : enumerateUnavailable(count, layerName);
}

ATHENS_MIVK_EXPORT VKAPI_ATTR VkResult VKAPI_CALL
vkEnumerateDeviceLayerProperties(VkPhysicalDevice device, uint32_t* count,
                                 VkLayerProperties* properties) {
    const OemApi* api = getEnabledApi();
    return api ? api->enumerateDeviceLayers(device, count, properties) : enumerateUnavailable(count);
}

ATHENS_MIVK_EXPORT VKAPI_ATTR VkResult VKAPI_CALL
vkEnumerateDeviceExtensionProperties(VkPhysicalDevice device, const char* layerName, uint32_t* count,
                                     VkExtensionProperties* properties) {
    const OemApi* api = getEnabledApi();
    return api ? api->enumerateDeviceExtensions(device, layerName, count, properties)
               : enumerateUnavailable(count, layerName);
}
