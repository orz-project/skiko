#include <jni.h>

#if defined(SK_BUILD_FOR_LINUX) && defined(SK_VULKAN)
#include <vulkan/vulkan.h>
#include <dlfcn.h>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <memory>
#include <vector>

namespace {
struct VulkanFixture {
    void* library = nullptr;
    VkInstance instance = VK_NULL_HANDLE;
    VkPhysicalDevice physicalDevice = VK_NULL_HANDLE;
    VkDevice device = VK_NULL_HANDLE;
    VkQueue queue = VK_NULL_HANDLE;
    uint32_t queueFamily = 0;
    VkImage images[2] = {};
    VkDeviceMemory memory[2] = {};
    VkSemaphore semaphores[3] = {};
    VkCommandPool commandPool = VK_NULL_HANDLE;
    VkFence completionFence = VK_NULL_HANDLE;
    int submits = 0;
    int matchingSubmits = 0;

    PFN_vkGetInstanceProcAddr getInstanceProc = nullptr;
    PFN_vkGetDeviceProcAddr getDeviceProc = nullptr;
    PFN_vkDestroyInstance destroyInstance = nullptr;
    PFN_vkDestroyDevice destroyDevice = nullptr;
    PFN_vkDeviceWaitIdle deviceWaitIdle = nullptr;
    PFN_vkDestroyImage destroyImage = nullptr;
    PFN_vkFreeMemory freeMemory = nullptr;
    PFN_vkDestroySemaphore destroySemaphore = nullptr;
    PFN_vkDestroyCommandPool destroyCommandPool = nullptr;
    PFN_vkDestroyFence destroyFence = nullptr;
    PFN_vkQueueSubmit queueSubmit = nullptr;
    PFN_vkCreateFence createFence = nullptr;
    PFN_vkWaitForFences waitForFences = nullptr;

    ~VulkanFixture() {
        if (device) {
            if (deviceWaitIdle) deviceWaitIdle(device);
            if (completionFence) destroyFence(device, completionFence, nullptr);
            if (commandPool) destroyCommandPool(device, commandPool, nullptr);
            for (int i = 0; i < 2; ++i) {
                if (images[i]) destroyImage(device, images[i], nullptr);
                if (memory[i]) freeMemory(device, memory[i], nullptr);
            }
            for (VkSemaphore semaphore : semaphores) {
                if (semaphore) destroySemaphore(device, semaphore, nullptr);
            }
            destroyDevice(device, nullptr);
        }
        if (instance) destroyInstance(instance, nullptr);
        if (library) dlclose(library);
    }
};

// Ganesh and this fixture are confined to the test's calling thread. The proc-address API has
// no user-data argument, so the tracking functions resolve the current fixture on that thread.
thread_local VulkanFixture* activeFixture = nullptr;

VKAPI_ATTR VkResult VKAPI_CALL trackedQueueSubmit(
    VkQueue queue, uint32_t count, const VkSubmitInfo* infos, VkFence fence) {
    auto& fixture = *activeFixture;
    ++fixture.submits;
    for (uint32_t i = 0; i < count; ++i) {
        const VkSubmitInfo& info = infos[i];
        if (info.waitSemaphoreCount == 1 && info.pWaitSemaphores[0] == fixture.semaphores[0] &&
            info.signalSemaphoreCount == 2 &&
            ((info.pSignalSemaphores[0] == fixture.semaphores[1] &&
              info.pSignalSemaphores[1] == fixture.semaphores[2]) ||
             (info.pSignalSemaphores[0] == fixture.semaphores[2] &&
              info.pSignalSemaphores[1] == fixture.semaphores[1]))) {
            ++fixture.matchingSubmits;
        }
    }
    return fixture.queueSubmit(queue, count, infos, fence);
}

VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL trackedGetDeviceProc(VkDevice device, const char* name) {
    if (std::strcmp(name, "vkQueueSubmit") == 0) {
        return reinterpret_cast<PFN_vkVoidFunction>(&trackedQueueSubmit);
    }
    return activeFixture->getDeviceProc(device, name);
}

bool checkResult(JNIEnv* env, VkResult result, const char* operation) {
    if (result == VK_SUCCESS) return true;
    char message[192];
    std::snprintf(message, sizeof(message), "%s failed with VkResult %d", operation, result);
    jclass error = env->FindClass("java/lang/AssertionError");
    if (error) env->ThrowNew(error, message);
    return false;
}

bool prepareImages(JNIEnv* env, VulkanFixture& fixture) {
    const auto createImage = reinterpret_cast<PFN_vkCreateImage>(fixture.getDeviceProc(fixture.device, "vkCreateImage"));
    const auto getRequirements = reinterpret_cast<PFN_vkGetImageMemoryRequirements>(fixture.getDeviceProc(fixture.device, "vkGetImageMemoryRequirements"));
    const auto allocateMemory = reinterpret_cast<PFN_vkAllocateMemory>(fixture.getDeviceProc(fixture.device, "vkAllocateMemory"));
    const auto bindMemory = reinterpret_cast<PFN_vkBindImageMemory>(fixture.getDeviceProc(fixture.device, "vkBindImageMemory"));
    for (int i = 0; i < 2; ++i) {
        VkImageCreateInfo imageInfo{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
        imageInfo.imageType = VK_IMAGE_TYPE_2D;
        imageInfo.format = VK_FORMAT_R8G8B8A8_UNORM;
        imageInfo.extent = {4, 4, 1};
        imageInfo.mipLevels = imageInfo.arrayLayers = 1;
        imageInfo.samples = VK_SAMPLE_COUNT_1_BIT;
        imageInfo.tiling = VK_IMAGE_TILING_OPTIMAL;
        imageInfo.usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT |
                          VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
        if (!checkResult(env, createImage(fixture.device, &imageInfo, nullptr, &fixture.images[i]), "vkCreateImage")) return false;
        VkMemoryRequirements requirements{};
        getRequirements(fixture.device, fixture.images[i], &requirements);
        VkMemoryAllocateInfo allocation{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
        allocation.allocationSize = requirements.size;
        while (allocation.memoryTypeIndex < 32 &&
               !(requirements.memoryTypeBits & (1u << allocation.memoryTypeIndex))) {
            ++allocation.memoryTypeIndex;
        }
        if (allocation.memoryTypeIndex == 32) {
            checkResult(env, VK_ERROR_FEATURE_NOT_PRESENT, "No compatible image memory type");
            return false;
        }
        if (!checkResult(env, allocateMemory(fixture.device, &allocation, nullptr, &fixture.memory[i]), "vkAllocateMemory") ||
            !checkResult(env, bindMemory(fixture.device, fixture.images[i], fixture.memory[i], 0), "vkBindImageMemory")) return false;
    }
    return true;
}

bool primeProducer(JNIEnv* env, VulkanFixture& fixture) {
    const auto getProc = fixture.getDeviceProc;
    const auto device = fixture.device;
    VkCommandPoolCreateInfo poolInfo{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    poolInfo.queueFamilyIndex = fixture.queueFamily;
    auto createPool = reinterpret_cast<PFN_vkCreateCommandPool>(getProc(device, "vkCreateCommandPool"));
    if (!checkResult(env, createPool(device, &poolInfo, nullptr, &fixture.commandPool), "vkCreateCommandPool")) return false;
    VkCommandBufferAllocateInfo allocateInfo{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    allocateInfo.commandPool = fixture.commandPool;
    allocateInfo.commandBufferCount = 1;
    VkCommandBuffer commands = VK_NULL_HANDLE;
    auto allocate = reinterpret_cast<PFN_vkAllocateCommandBuffers>(getProc(device, "vkAllocateCommandBuffers"));
    if (!checkResult(env, allocate(device, &allocateInfo, &commands), "vkAllocateCommandBuffers")) return false;
    VkCommandBufferBeginInfo beginInfo{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    auto begin = reinterpret_cast<PFN_vkBeginCommandBuffer>(getProc(device, "vkBeginCommandBuffer"));
    if (!checkResult(env, begin(commands, &beginInfo), "vkBeginCommandBuffer")) return false;
    VkImageMemoryBarrier barrier{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
    barrier.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    barrier.newLayout = VK_IMAGE_LAYOUT_GENERAL;
    barrier.srcQueueFamilyIndex = barrier.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    barrier.image = fixture.images[0];
    barrier.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    auto pipelineBarrier = reinterpret_cast<PFN_vkCmdPipelineBarrier>(getProc(device, "vkCmdPipelineBarrier"));
    pipelineBarrier(commands, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    0, 0, nullptr, 0, nullptr, 1, &barrier);
    const VkClearColorValue green{{0.f, 1.f, 0.f, 1.f}};
    auto clearImage = reinterpret_cast<PFN_vkCmdClearColorImage>(getProc(device, "vkCmdClearColorImage"));
    clearImage(commands, fixture.images[0], VK_IMAGE_LAYOUT_GENERAL, &green, 1, &barrier.subresourceRange);
    auto end = reinterpret_cast<PFN_vkEndCommandBuffer>(getProc(device, "vkEndCommandBuffer"));
    if (!checkResult(env, end(commands), "vkEndCommandBuffer")) return false;
    VkSubmitInfo producerSubmit{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    producerSubmit.commandBufferCount = 1;
    producerSubmit.pCommandBuffers = &commands;
    producerSubmit.signalSemaphoreCount = 1;
    producerSubmit.pSignalSemaphores = fixture.semaphores;
    return checkResult(env, fixture.queueSubmit(fixture.queue, 1, &producerSubmit, VK_NULL_HANDLE), "vkQueueSubmit producer");
}
} // namespace

extern "C" JNIEXPORT jlongArray JNICALL
Java_org_jetbrains_skiko_ZeroCopyVulkanValidationTest_createVulkanFixture(JNIEnv* env, jobject) {
    if (activeFixture) return nullptr;
    auto fixture = std::make_unique<VulkanFixture>();
    fixture->library = dlopen("libvulkan.so.1", RTLD_NOW | RTLD_LOCAL);
    if (!fixture->library) return nullptr;
    fixture->getInstanceProc = reinterpret_cast<PFN_vkGetInstanceProcAddr>(dlsym(fixture->library, "vkGetInstanceProcAddr"));
    if (!fixture->getInstanceProc) return nullptr;
    auto createInstance = reinterpret_cast<PFN_vkCreateInstance>(fixture->getInstanceProc(VK_NULL_HANDLE, "vkCreateInstance"));
    if (!createInstance) return nullptr;
    VkApplicationInfo appInfo{VK_STRUCTURE_TYPE_APPLICATION_INFO};
    appInfo.apiVersion = VK_API_VERSION_1_1;
    VkInstanceCreateInfo instanceInfo{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    instanceInfo.pApplicationInfo = &appInfo;
    if (createInstance(&instanceInfo, nullptr, &fixture->instance) != VK_SUCCESS) return nullptr;
    const auto getInstanceProc = fixture->getInstanceProc;
    const auto instance = fixture->instance;
    fixture->destroyInstance = reinterpret_cast<PFN_vkDestroyInstance>(getInstanceProc(instance, "vkDestroyInstance"));
    auto enumerateDevices = reinterpret_cast<PFN_vkEnumeratePhysicalDevices>(getInstanceProc(instance, "vkEnumeratePhysicalDevices"));
    uint32_t count = 0;
    if (enumerateDevices(instance, &count, nullptr) != VK_SUCCESS || count == 0) return nullptr;
    std::vector<VkPhysicalDevice> devices(count);
    if (enumerateDevices(instance, &count, devices.data()) != VK_SUCCESS) return nullptr;
    auto getProperties = reinterpret_cast<PFN_vkGetPhysicalDeviceProperties>(getInstanceProc(instance, "vkGetPhysicalDeviceProperties"));
    auto getFormatProperties = reinterpret_cast<PFN_vkGetPhysicalDeviceFormatProperties>(getInstanceProc(instance, "vkGetPhysicalDeviceFormatProperties"));
    auto getFamilies = reinterpret_cast<PFN_vkGetPhysicalDeviceQueueFamilyProperties>(getInstanceProc(instance, "vkGetPhysicalDeviceQueueFamilyProperties"));
    for (VkPhysicalDevice candidate : devices) {
        VkPhysicalDeviceProperties properties{};
        getProperties(candidate, &properties);
        if (properties.apiVersion < VK_API_VERSION_1_1) continue;
        VkFormatProperties formatProperties{};
        getFormatProperties(candidate, VK_FORMAT_R8G8B8A8_UNORM, &formatProperties);
        const VkFormatFeatureFlags requiredFormatFeatures =
            VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT | VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT |
            VK_FORMAT_FEATURE_TRANSFER_SRC_BIT | VK_FORMAT_FEATURE_TRANSFER_DST_BIT;
        if ((formatProperties.optimalTilingFeatures & requiredFormatFeatures) != requiredFormatFeatures) continue;
        getFamilies(candidate, &count, nullptr);
        std::vector<VkQueueFamilyProperties> families(count);
        getFamilies(candidate, &count, families.data());
        for (uint32_t i = 0; i < count; ++i) {
            if (families[i].queueCount && (families[i].queueFlags & VK_QUEUE_GRAPHICS_BIT)) {
                fixture->physicalDevice = candidate;
                fixture->queueFamily = i;
                break;
            }
        }
        if (fixture->physicalDevice) break;
    }
    if (!fixture->physicalDevice) return nullptr;
    const float priority = 1.f;
    VkDeviceQueueCreateInfo queueInfo{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO};
    queueInfo.queueFamilyIndex = fixture->queueFamily;
    queueInfo.queueCount = 1;
    queueInfo.pQueuePriorities = &priority;
    VkDeviceCreateInfo deviceInfo{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO};
    deviceInfo.queueCreateInfoCount = 1;
    deviceInfo.pQueueCreateInfos = &queueInfo;
    auto createDevice = reinterpret_cast<PFN_vkCreateDevice>(getInstanceProc(instance, "vkCreateDevice"));
    if (createDevice(fixture->physicalDevice, &deviceInfo, nullptr, &fixture->device) != VK_SUCCESS) return nullptr;
    fixture->getDeviceProc = reinterpret_cast<PFN_vkGetDeviceProcAddr>(getInstanceProc(instance, "vkGetDeviceProcAddr"));
    const auto getDeviceProc = fixture->getDeviceProc;
    const auto device = fixture->device;
#define LOAD_DEVICE_PROC(field, name) fixture->field = reinterpret_cast<PFN_##name>(getDeviceProc(device, #name))
    LOAD_DEVICE_PROC(destroyDevice, vkDestroyDevice);
    LOAD_DEVICE_PROC(deviceWaitIdle, vkDeviceWaitIdle);
    LOAD_DEVICE_PROC(destroyImage, vkDestroyImage);
    LOAD_DEVICE_PROC(freeMemory, vkFreeMemory);
    LOAD_DEVICE_PROC(destroySemaphore, vkDestroySemaphore);
    LOAD_DEVICE_PROC(destroyCommandPool, vkDestroyCommandPool);
    LOAD_DEVICE_PROC(destroyFence, vkDestroyFence);
    LOAD_DEVICE_PROC(queueSubmit, vkQueueSubmit);
    LOAD_DEVICE_PROC(createFence, vkCreateFence);
    LOAD_DEVICE_PROC(waitForFences, vkWaitForFences);
#undef LOAD_DEVICE_PROC
    auto getQueue = reinterpret_cast<PFN_vkGetDeviceQueue>(getDeviceProc(device, "vkGetDeviceQueue"));
    getQueue(device, fixture->queueFamily, 0, &fixture->queue);
    VkSemaphoreCreateInfo semaphoreInfo{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    auto createSemaphore = reinterpret_cast<PFN_vkCreateSemaphore>(getDeviceProc(device, "vkCreateSemaphore"));
    for (auto& semaphore : fixture->semaphores) {
        if (!checkResult(env, createSemaphore(device, &semaphoreInfo, nullptr, &semaphore), "vkCreateSemaphore")) return nullptr;
    }
    if (!prepareImages(env, *fixture) || !primeProducer(env, *fixture)) return nullptr;
    jlong values[] = {
        reinterpret_cast<jlong>(fixture.get()),
        reinterpret_cast<jlong>(fixture->instance), reinterpret_cast<jlong>(fixture->physicalDevice),
        reinterpret_cast<jlong>(device), reinterpret_cast<jlong>(fixture->queue), fixture->queueFamily,
        reinterpret_cast<jlong>(getInstanceProc), reinterpret_cast<jlong>(&trackedGetDeviceProc), appInfo.apiVersion,
        reinterpret_cast<jlong>(fixture->images[0]), reinterpret_cast<jlong>(fixture->images[1]),
        reinterpret_cast<jlong>(fixture->semaphores[0]), reinterpret_cast<jlong>(fixture->semaphores[1]),
        reinterpret_cast<jlong>(fixture->semaphores[2])
    };
    const jsize size = sizeof(values) / sizeof(*values);
    jlongArray result = env->NewLongArray(size);
    if (!result) return nullptr;
    env->SetLongArrayRegion(result, 0, size, values);
    if (env->ExceptionCheck()) return nullptr;
    activeFixture = fixture.release();
    return result;
}

extern "C" JNIEXPORT jintArray JNICALL
Java_org_jetbrains_skiko_ZeroCopyVulkanValidationTest_vulkanSubmitCounts(JNIEnv* env, jobject, jlong handle) {
    auto* fixture = reinterpret_cast<VulkanFixture*>(handle);
    jint counts[] = {fixture->submits, fixture->matchingSubmits};
    jintArray result = env->NewIntArray(2);
    if (result) env->SetIntArrayRegion(result, 0, 2, counts);
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_org_jetbrains_skiko_ZeroCopyVulkanValidationTest_consumeVulkanSignals(JNIEnv* env, jobject, jlong handle) {
    auto& fixture = *reinterpret_cast<VulkanFixture*>(handle);
    VkPipelineStageFlags stages[] = {VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT};
    VkSubmitInfo consume{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    consume.waitSemaphoreCount = 2;
    consume.pWaitSemaphores = &fixture.semaphores[1];
    consume.pWaitDstStageMask = stages;
    VkFenceCreateInfo fenceInfo{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    if (!checkResult(env, fixture.createFence(fixture.device, &fenceInfo, nullptr, &fixture.completionFence), "vkCreateFence")) return;
    if (!checkResult(env, fixture.queueSubmit(fixture.queue, 1, &consume, fixture.completionFence), "vkQueueSubmit consumer")) return;
    checkResult(env, fixture.waitForFences(fixture.device, 1, &fixture.completionFence, VK_TRUE, 5000000000ULL), "vkWaitForFences");
}

extern "C" JNIEXPORT void JNICALL
Java_org_jetbrains_skiko_ZeroCopyVulkanValidationTest_closeVulkanFixture(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<VulkanFixture*>(handle);
    activeFixture = nullptr;
}
#else
extern "C" JNIEXPORT jlongArray JNICALL
Java_org_jetbrains_skiko_ZeroCopyVulkanValidationTest_createVulkanFixture(JNIEnv*, jobject) { return nullptr; }
extern "C" JNIEXPORT jintArray JNICALL
Java_org_jetbrains_skiko_ZeroCopyVulkanValidationTest_vulkanSubmitCounts(JNIEnv*, jobject, jlong) { return nullptr; }
extern "C" JNIEXPORT void JNICALL
Java_org_jetbrains_skiko_ZeroCopyVulkanValidationTest_consumeVulkanSignals(JNIEnv*, jobject, jlong) {}
extern "C" JNIEXPORT void JNICALL
Java_org_jetbrains_skiko_ZeroCopyVulkanValidationTest_closeVulkanFixture(JNIEnv*, jobject, jlong) {}
#endif
