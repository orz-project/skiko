#include <jni.h>
#include <memory>
#include <new>
#include <string>
#include <unordered_set>
#include <vector>
#include "SkColorSpace.h"
#include "SkImage.h"
#include "SkSurface.h"
#include "ganesh/GrBackendSurface.h"
#include "ganesh/GrDirectContext.h"
#include "include/gpu/ganesh/SkImageGanesh.h"
#include "include/gpu/ganesh/SkSurfaceGanesh.h"
#include "interop.hh"

#ifdef SK_DIRECT3D
#include "ganesh/d3d/GrD3DBackendSurface.h"
#include "ganesh/d3d/GrD3DTypes.h"
#endif

#ifdef SK_VULKAN
#include "include/gpu/ganesh/GrBackendSemaphore.h"
#include "include/gpu/ganesh/vk/GrVkBackendSemaphore.h"
#include "include/gpu/ganesh/vk/GrVkBackendSurface.h"
#include "include/gpu/ganesh/vk/GrVkDirectContext.h"
#include "include/gpu/ganesh/vk/GrVkTypes.h"
#include "include/gpu/vk/VulkanBackendContext.h"
#include "include/gpu/vk/VulkanExtensions.h"
#include "include/gpu/vk/VulkanMemoryAllocator.h"
#include "include/gpu/vk/VulkanMutableTextureState.h"
#include "VulkanMemoryAllocators.hh"
#endif

extern "C" JNIEXPORT jboolean JNICALL Java_org_jetbrains_skia_ZeroCopySkia_1jvmKt__1nBackendTextureIsValid
  (JNIEnv*, jclass, jlong backendTexturePtr) {
    auto* backendTexture = reinterpret_cast<GrBackendTexture*>(static_cast<uintptr_t>(backendTexturePtr));
    return (backendTexture && backendTexture->isValid()) ? JNI_TRUE : JNI_FALSE;
}

#ifdef SK_DIRECT3D
extern "C" JNIEXPORT jlong JNICALL Java_org_jetbrains_skia_ZeroCopySkia_1jvmKt__1nMakeDirect3DBackendTexture
  (JNIEnv*, jclass, jint width, jint height, jlong resourcePtr, jint dxgiFormat, jint resourceState, jint sampleCnt, jint levelCnt) {
    ID3D12Resource* resource = reinterpret_cast<ID3D12Resource*>(static_cast<uintptr_t>(resourcePtr));
    if (!resource || width <= 0 || height <= 0) {
        return 0;
    }
    GrD3DTextureResourceInfo texResInfo = {};
    texResInfo.fResource.retain(resource);
    texResInfo.fResourceState = static_cast<D3D12_RESOURCE_STATES>(resourceState);
    texResInfo.fFormat = static_cast<DXGI_FORMAT>(dxgiFormat);
    texResInfo.fSampleCount = static_cast<uint32_t>(sampleCnt);
    texResInfo.fLevelCount = static_cast<uint32_t>(levelCnt);
    GrBackendTexture obj = GrBackendTextures::MakeD3D(width, height, texResInfo);
    if (!obj.isValid()) {
        return 0;
    }
    return reinterpret_cast<jlong>(new GrBackendTexture(obj));
}

extern "C" JNIEXPORT jint JNICALL Java_org_jetbrains_skia_ZeroCopySkia_1jvmKt__1nGetDirect3DTextureResourceState
  (JNIEnv*, jclass, jlong backendTexturePtr) {
    auto* backendTexture = reinterpret_cast<GrBackendTexture*>(static_cast<uintptr_t>(backendTexturePtr));
    if (!backendTexture || !backendTexture->isValid() || backendTexture->backend() != GrBackendApi::kDirect3D) {
        return -1;
    }
    GrD3DTextureResourceInfo info = GrBackendTextures::GetD3DTextureResourceInfo(*backendTexture);
    return static_cast<jint>(info.fResourceState);
}

extern "C" JNIEXPORT void JNICALL Java_org_jetbrains_skia_ZeroCopySkia_1jvmKt__1nSetDirect3DTextureResourceState
  (JNIEnv*, jclass, jlong backendTexturePtr, jint resourceState) {
    auto* backendTexture = reinterpret_cast<GrBackendTexture*>(static_cast<uintptr_t>(backendTexturePtr));
    if (!backendTexture || !backendTexture->isValid() || backendTexture->backend() != GrBackendApi::kDirect3D) {
        return;
    }
    GrBackendTextures::SetD3DResourceState(backendTexture, static_cast<GrD3DResourceStateEnum>(resourceState));
}
#else
extern "C" JNIEXPORT jlong JNICALL Java_org_jetbrains_skia_ZeroCopySkia_1jvmKt__1nMakeDirect3DBackendTexture
  (JNIEnv*, jclass, jint, jint, jlong, jint, jint, jint, jint) {
    return 0;
}

extern "C" JNIEXPORT jint JNICALL Java_org_jetbrains_skia_ZeroCopySkia_1jvmKt__1nGetDirect3DTextureResourceState
  (JNIEnv*, jclass, jlong) {
    return -1;
}

extern "C" JNIEXPORT void JNICALL Java_org_jetbrains_skia_ZeroCopySkia_1jvmKt__1nSetDirect3DTextureResourceState
  (JNIEnv*, jclass, jlong, jint) {
}
#endif // SK_DIRECT3D

#ifdef SK_VULKAN
extern "C" JNIEXPORT jlong JNICALL Java_org_jetbrains_skia_ZeroCopySkia_1jvmKt__1nMakeVulkanBackendTexture
  (JNIEnv*, jclass,
   jint width, jint height, jlong imagePtr, jint imageTiling, jint imageLayout,
   jint format, jint imageUsageFlags, jint sampleCnt, jint levelCnt,
   jint currentQueueFamily, jint sharingMode,
   jlong memoryPtr, jlong memoryOffset, jlong memorySize, jint memoryFlags) {
    VkImage image = reinterpret_cast<VkImage>(static_cast<uintptr_t>(imagePtr));
    if (image == VK_NULL_HANDLE || width <= 0 || height <= 0) {
        return 0;
    }
    GrVkImageInfo vkInfo = {};
    vkInfo.fImage = image;
    if (memoryPtr != 0) {
        vkInfo.fAlloc.fMemory = reinterpret_cast<VkDeviceMemory>(static_cast<uintptr_t>(memoryPtr));
        vkInfo.fAlloc.fOffset = static_cast<VkDeviceSize>(memoryOffset);
        vkInfo.fAlloc.fSize = static_cast<VkDeviceSize>(memorySize);
        vkInfo.fAlloc.fFlags = static_cast<uint32_t>(memoryFlags);
    }
    vkInfo.fImageTiling = static_cast<VkImageTiling>(imageTiling);
    vkInfo.fImageLayout = static_cast<VkImageLayout>(imageLayout);
    vkInfo.fFormat = static_cast<VkFormat>(format);
    vkInfo.fImageUsageFlags = static_cast<VkImageUsageFlags>(imageUsageFlags);
    vkInfo.fSampleCount = static_cast<uint32_t>(sampleCnt);
    vkInfo.fLevelCount = static_cast<uint32_t>(levelCnt);
    vkInfo.fCurrentQueueFamily = static_cast<uint32_t>(currentQueueFamily);
    vkInfo.fSharingMode = static_cast<VkSharingMode>(sharingMode);

    GrBackendTexture obj = GrBackendTextures::MakeVk(width, height, vkInfo);
    if (!obj.isValid()) {
        return 0;
    }
    return reinterpret_cast<jlong>(new GrBackendTexture(obj));
}
#else
extern "C" JNIEXPORT jlong JNICALL Java_org_jetbrains_skia_ZeroCopySkia_1jvmKt__1nMakeVulkanBackendTexture
  (JNIEnv*, jclass, jint, jint, jlong, jint, jint, jint, jint, jint, jint, jint, jint, jlong, jlong, jlong, jint) {
    return 0;
}
#endif // SK_VULKAN

namespace {
struct JavaRunnable {
    JavaVM* vm;
    jobject object;
    jmethodID run;
};

JavaRunnable* retainRunnable(JNIEnv* env, jobject runnable) {
    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK || !vm) return nullptr;
    jclass type = env->GetObjectClass(runnable);
    if (!type) return nullptr;
    jmethodID run = env->GetMethodID(type, "run", "()V");
    env->DeleteLocalRef(type);
    if (!run) return nullptr;
    jobject global = env->NewGlobalRef(runnable);
    if (!global) return nullptr;
    auto* callback = new (std::nothrow) JavaRunnable{vm, global, run};
    if (!callback) env->DeleteGlobalRef(global);
    return callback;
}

void runAndReleaseRunnable(void* rawCtx) {
    std::unique_ptr<JavaRunnable> callback(static_cast<JavaRunnable*>(rawCtx));
    JNIEnv* env = nullptr;
    const jint status = callback->vm->GetEnv(reinterpret_cast<void**>(&env), SKIKO_JNI_VERSION);
    const bool attached = status == JNI_EDETACHED;
    if (attached && callback->vm->AttachCurrentThread(AS_JNI_ENV_PTR(&env), nullptr) != JNI_OK) {
        return;
    }
    if (!env) return;

    jthrowable pendingException = env->ExceptionOccurred();
    if (pendingException) env->ExceptionClear();
    env->CallVoidMethod(callback->object, callback->run);
    if (env->ExceptionCheck()) env->ExceptionDescribe();
    env->DeleteGlobalRef(callback->object);
    if (pendingException) {
        env->Throw(pendingException);
        env->DeleteLocalRef(pendingException);
    }
    if (attached) callback->vm->DetachCurrentThread();
}
} // namespace

extern "C" JNIEXPORT jlong JNICALL Java_org_jetbrains_skia_ZeroCopySkia_1jvmKt__1nBorrowTextureFrom
  (JNIEnv* env, jclass, jlong contextPtr, jlong backendTexturePtr, jint surfaceOrigin, jint colorType, jint alphaType, jlong colorSpacePtr, jobject releaseRunnable) {
    auto context = sk_ref_sp(reinterpret_cast<GrDirectContext*>(static_cast<uintptr_t>(contextPtr)));
    auto* backendTexture = reinterpret_cast<GrBackendTexture*>(static_cast<uintptr_t>(backendTexturePtr));
    auto* colorSpace = reinterpret_cast<SkColorSpace*>(static_cast<uintptr_t>(colorSpacePtr));
    JavaRunnable* callback = releaseRunnable ? retainRunnable(env, releaseRunnable) : nullptr;
    if (releaseRunnable && !callback) return 0;
    if (!context || !backendTexture || !backendTexture->isValid() ||
        backendTexture->backend() != context->backend() || context->abandoned()) {
        if (callback) runAndReleaseRunnable(callback);
        return 0;
    }

    sk_sp<SkImage> image = SkImages::BorrowTextureFrom(
        context.get(),
        *backendTexture,
        static_cast<GrSurfaceOrigin>(surfaceOrigin),
        static_cast<SkColorType>(colorType),
        static_cast<SkAlphaType>(alphaType),
        sk_ref_sp<SkColorSpace>(colorSpace),
        callback ? &runAndReleaseRunnable : nullptr,
        callback
    );
    return reinterpret_cast<jlong>(image.release());
}

extern "C" JNIEXPORT jlong JNICALL Java_org_jetbrains_skia_ZeroCopySkia_1jvmKt__1nMakeSurfaceFromBackendRenderTargetColorType
  (JNIEnv* env, jclass, jlong contextPtr, jlong rtPtr, jint surfaceOrigin, jint colorType, jlong colorSpacePtr, jintArray surfacePropsInts) {
    auto* context = reinterpret_cast<GrDirectContext*>(static_cast<uintptr_t>(contextPtr));
    auto* backendRenderTarget = reinterpret_cast<GrBackendRenderTarget*>(static_cast<uintptr_t>(rtPtr));
    if (!context || !backendRenderTarget) {
        return 0;
    }
    sk_sp<SkColorSpace> colorSpace = sk_ref_sp<SkColorSpace>(reinterpret_cast<SkColorSpace*>(static_cast<uintptr_t>(colorSpacePtr)));
    std::unique_ptr<SkSurfaceProps> surfaceProps = skija::SurfaceProps::toSkSurfaceProps(env, surfacePropsInts);
    sk_sp<SkSurface> surface = SkSurfaces::WrapBackendRenderTarget(
        static_cast<GrRecordingContext*>(context),
        *backendRenderTarget,
        static_cast<GrSurfaceOrigin>(surfaceOrigin),
        static_cast<SkColorType>(colorType),
        colorSpace,
        surfaceProps.get(),
        nullptr,
        nullptr
    );
    return reinterpret_cast<jlong>(surface.release());
}

extern "C" JNIEXPORT jboolean JNICALL Java_org_jetbrains_skia_ZeroCopySkia_1jvmKt__1nFlushSurfaceForPresent
  (JNIEnv*, jclass, jlong contextPtr, jlong surfacePtr) {
    auto context = sk_ref_sp(reinterpret_cast<GrDirectContext*>(static_cast<uintptr_t>(contextPtr)));
    auto surface = sk_ref_sp(reinterpret_cast<SkSurface*>(static_cast<uintptr_t>(surfacePtr)));
    if (!context || !surface || surface->recordingContext() != context.get()) return JNI_FALSE;
    const auto result = context->flush(surface.get(), SkSurfaces::BackendSurfaceAccess::kPresent, GrFlushInfo());
    return result.fSuccess ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL Java_org_jetbrains_skia_ZeroCopySkia_1jvmKt__1nFlushAndSubmitGpuSurface
  (JNIEnv*, jclass, jlong contextPtr, jlong surfacePtr) {
    auto context = sk_ref_sp(reinterpret_cast<GrDirectContext*>(static_cast<uintptr_t>(contextPtr)));
    auto surface = sk_ref_sp(reinterpret_cast<SkSurface*>(static_cast<uintptr_t>(surfacePtr)));
    if (!context || !surface || surface->recordingContext() != context.get()) return JNI_FALSE;
    const auto result = context->flush(surface.get(), SkSurfaces::BackendSurfaceAccess::kPresent, GrFlushInfo());
    return (result.fSuccess && context->submit(GrSyncCpu::kNo)) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL Java_org_jetbrains_skia_ZeroCopySkia_1jvmKt__1nSubmitGpuWork
  (JNIEnv*, jclass, jlong contextPtr) {
    auto context = sk_ref_sp(reinterpret_cast<GrDirectContext*>(static_cast<uintptr_t>(contextPtr)));
    if (!context) return JNI_FALSE;
    return context->submit(GrSyncCpu::kNo) ? JNI_TRUE : JNI_FALSE;
}

#ifdef SK_VULKAN
namespace {
bool readVulkanSemaphores(JNIEnv* env, jlongArray pointers, std::vector<GrBackendSemaphore>* semaphores) {
    if (!pointers) return false;
    const jsize count = env->GetArrayLength(pointers);
    if (env->ExceptionCheck()) return false;
    std::vector<jlong> raw(static_cast<size_t>(count));
    if (count > 0) {
        env->GetLongArrayRegion(pointers, 0, count, raw.data());
        if (env->ExceptionCheck()) return false;
    }
    std::unordered_set<uintptr_t> seen;
    seen.reserve(static_cast<size_t>(count));
    semaphores->reserve(static_cast<size_t>(count));
    for (const jlong value : raw) {
        const uintptr_t handle = static_cast<uintptr_t>(value);
        if (handle == 0 || !seen.insert(handle).second) return false;
        semaphores->push_back(GrBackendSemaphores::MakeVk(reinterpret_cast<VkSemaphore>(handle)));
    }
    return true;
}

bool flushAndSubmitVulkanWork(
    GrDirectContext* context,
    SkSurface* surface,
    std::vector<GrBackendSemaphore>& signalSems,
    bool syncCpu,
    bool transitionToPresent,
    GrGpuFinishedProc finishedProc = nullptr,
    GrGpuFinishedContext finishedContext = nullptr) {
    GrFlushInfo flushInfo;
    flushInfo.fFinishedProc = finishedProc;
    flushInfo.fFinishedContext = finishedContext;
    if (!signalSems.empty()) {
        flushInfo.fNumSemaphores = signalSems.size();
        flushInfo.fSignalSemaphores = signalSems.data();
    }

    GrDirectContext::FlushResult flushResult;
    if (surface) {
        if (transitionToPresent) {
            flushResult = context->flush(surface, SkSurfaces::BackendSurfaceAccess::kPresent, flushInfo);
        } else {
            flushResult = context->flush(surface, flushInfo, nullptr);
        }
    } else {
        flushResult = context->flush(flushInfo);
    }

    const bool submitted = context->submit(syncCpu ? GrSyncCpu::kYes : GrSyncCpu::kNo);
    const bool semOk = signalSems.empty() || flushResult.fSubmitted == GrSemaphoresSubmitted::kYes;
    return flushResult.fSuccess && semOk && submitted;
}
} // namespace

extern "C" JNIEXPORT jlong JNICALL Java_org_jetbrains_skia_ZeroCopySkia_1jvmKt__1nMakeVulkanWithExtensions
  (JNIEnv* env, jclass,
   jlong instancePtr, jlong physicalDevicePtr, jlong devicePtr, jlong queuePtr,
   jint graphicsQueueIndex, jlong instanceProcAddr, jlong deviceProcAddr, jint apiVersion,
   jobjectArray instanceExtensions, jobjectArray deviceExtensions) {
    if (instancePtr == 0 || physicalDevicePtr == 0 || devicePtr == 0 || queuePtr == 0 ||
        instanceProcAddr == 0 || deviceProcAddr == 0 || graphicsQueueIndex < 0 ||
        !instanceExtensions || !deviceExtensions) {
        return 0;
    }
    skgpu::VulkanBackendContext backendContext = {};
    backendContext.fInstance       = reinterpret_cast<VkInstance>      (static_cast<uintptr_t>(instancePtr));
    backendContext.fPhysicalDevice = reinterpret_cast<VkPhysicalDevice>(static_cast<uintptr_t>(physicalDevicePtr));
    backendContext.fDevice         = reinterpret_cast<VkDevice>        (static_cast<uintptr_t>(devicePtr));
    backendContext.fQueue          = reinterpret_cast<VkQueue>         (static_cast<uintptr_t>(queuePtr));
    backendContext.fGraphicsQueueIndex = static_cast<uint32_t>(graphicsQueueIndex);
    backendContext.fGetProc = [instanceProcAddr, deviceProcAddr](const char* name, VkInstance instance, VkDevice device) -> PFN_vkVoidFunction {
        if (device != VK_NULL_HANDLE)
            return reinterpret_cast<PFN_vkGetDeviceProcAddr>  (static_cast<uintptr_t>(deviceProcAddr))  (device, name);
        return     reinterpret_cast<PFN_vkGetInstanceProcAddr>(static_cast<uintptr_t>(instanceProcAddr))(instance, name);
    };
    backendContext.fMaxAPIVersion = static_cast<uint32_t>(apiVersion);

    const auto readExtensions = [env](jobjectArray names) {
        std::vector<std::string> result;
        if (!names) return result;
        const jsize count = env->GetArrayLength(names);
        result.reserve(static_cast<size_t>(count));
        for (jsize i = 0; i < count; ++i) {
            auto name = static_cast<jstring>(env->GetObjectArrayElement(names, i));
            if (env->ExceptionCheck()) return result;
            if (!name) continue;
            const char* text = env->GetStringUTFChars(name, nullptr);
            if (env->ExceptionCheck()) {
                env->DeleteLocalRef(name);
                return result;
            }
            if (text) {
                result.emplace_back(text);
                env->ReleaseStringUTFChars(name, text);
            }
            env->DeleteLocalRef(name);
        }
        return result;
    };
    const auto instanceNames = readExtensions(instanceExtensions);
    if (env->ExceptionCheck()) return 0;
    const auto deviceNames = readExtensions(deviceExtensions);
    if (env->ExceptionCheck()) return 0;
    std::vector<const char*> instancePointers;
    std::vector<const char*> devicePointers;
    instancePointers.reserve(instanceNames.size());
    devicePointers.reserve(deviceNames.size());
    for (const auto& name : instanceNames) instancePointers.push_back(name.c_str());
    for (const auto& name : deviceNames) devicePointers.push_back(name.c_str());

    skgpu::VulkanExtensions extensions;
    extensions.init(backendContext.fGetProc, backendContext.fInstance, backendContext.fPhysicalDevice,
                    static_cast<uint32_t>(instancePointers.size()), instancePointers.data(),
                    static_cast<uint32_t>(devicePointers.size()), devicePointers.data());
    backendContext.fVkExtensions = &extensions;
    backendContext.fMemoryAllocator =
        skgpu::VulkanMemoryAllocators::Make(backendContext, skgpu::ThreadSafe::kYes);

    sk_sp<GrDirectContext> directContext = GrDirectContexts::MakeVulkan(backendContext);
    return reinterpret_cast<jlong>(directContext.release());
}

extern "C" JNIEXPORT jboolean JNICALL Java_org_jetbrains_skia_ZeroCopySkia_1jvmKt__1nWaitVulkanSemaphores
  (JNIEnv* env, jclass, jlong contextPtr, jlongArray semaphorePtrs, jboolean deleteSemaphoresAfterWait) {
    auto context = sk_ref_sp(reinterpret_cast<GrDirectContext*>(static_cast<uintptr_t>(contextPtr)));
    if (!context || context->backend() != GrBackendApi::kVulkan || context->abandoned()) {
        return JNI_FALSE;
    }
    std::vector<GrBackendSemaphore> sems;
    if (!readVulkanSemaphores(env, semaphorePtrs, &sems)) return JNI_FALSE;
    if (sems.empty()) {
        return JNI_TRUE;
    }
    return context->wait(static_cast<int>(sems.size()), sems.data(), deleteSemaphoresAfterWait == JNI_TRUE)
        ? JNI_TRUE
        : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL Java_org_jetbrains_skia_ZeroCopySkia_1jvmKt__1nSetVulkanTextureState
  (JNIEnv*, jclass, jlong contextPtr, jlong texturePtr, jint imageLayout, jint queueFamilyIndex) {
    auto context = sk_ref_sp(reinterpret_cast<GrDirectContext*>(static_cast<uintptr_t>(contextPtr)));
    auto* texture = reinterpret_cast<GrBackendTexture*>(static_cast<uintptr_t>(texturePtr));
    if (!context || context->backend() != GrBackendApi::kVulkan || !texture ||
        !texture->isValid() || texture->backend() != GrBackendApi::kVulkan) {
        return JNI_FALSE;
    }
    const auto state = skgpu::MutableTextureStates::MakeVulkan(
        static_cast<VkImageLayout>(imageLayout),
        static_cast<uint32_t>(queueFamilyIndex)
    );
    return context->setBackendTextureState(*texture, state) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL Java_org_jetbrains_skia_ZeroCopySkia_1jvmKt__1nFlushAndSubmitWithVulkanSignals
  (JNIEnv* env, jclass, jlong contextPtr, jlong surfacePtr, jlongArray signalSemaphorePtrs, jboolean syncCpu, jboolean transitionToPresent) {
    auto context = sk_ref_sp(reinterpret_cast<GrDirectContext*>(static_cast<uintptr_t>(contextPtr)));
    auto surface = sk_ref_sp(reinterpret_cast<SkSurface*>(static_cast<uintptr_t>(surfacePtr)));
    if (!context || context->backend() != GrBackendApi::kVulkan ||
        (surface && surface->recordingContext() != context.get())) {
        return JNI_FALSE;
    }

    std::vector<GrBackendSemaphore> signalSems;
    if (!readVulkanSemaphores(env, signalSemaphorePtrs, &signalSems)) return JNI_FALSE;

    return flushAndSubmitVulkanWork(
        context.get(),
        surface.get(),
        signalSems,
        syncCpu == JNI_TRUE,
        transitionToPresent == JNI_TRUE)
        ? JNI_TRUE
        : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL Java_org_jetbrains_skia_ZeroCopySkia_1jvmKt__1nFlushAndSubmitWithVulkanSignalsAndCallback
  (JNIEnv* env, jclass, jlong contextPtr, jlong surfacePtr, jlongArray signalSemaphorePtrs,
   jboolean syncCpu, jboolean transitionToPresent, jobject onFinished) {
    // A synchronous callback can close the Java wrappers before Skia returns.
    auto context = sk_ref_sp(reinterpret_cast<GrDirectContext*>(static_cast<uintptr_t>(contextPtr)));
    auto surface = sk_ref_sp(reinterpret_cast<SkSurface*>(static_cast<uintptr_t>(surfacePtr)));
    if (!context || context->backend() != GrBackendApi::kVulkan || !onFinished ||
        (surface && surface->recordingContext() != context.get())) {
        return JNI_FALSE;
    }

    std::vector<GrBackendSemaphore> signalSems;
    if (!readVulkanSemaphores(env, signalSemaphorePtrs, &signalSems)) return JNI_FALSE;

    JavaRunnable* callback = retainRunnable(env, onFinished);
    if (!callback) return JNI_FALSE;

    return flushAndSubmitVulkanWork(
        context.get(),
        surface.get(),
        signalSems,
        syncCpu == JNI_TRUE,
        transitionToPresent == JNI_TRUE,
        &runAndReleaseRunnable,
        callback)
        ? JNI_TRUE
        : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL Java_org_jetbrains_skia_ZeroCopySkia_1jvmKt__1nCheckGpuAsyncWorkCompletion
  (JNIEnv*, jclass, jlong contextPtr) {
    auto context = sk_ref_sp(reinterpret_cast<GrDirectContext*>(static_cast<uintptr_t>(contextPtr)));
    if (context) context->checkAsyncWorkCompletion();
}
#else
extern "C" JNIEXPORT jlong JNICALL Java_org_jetbrains_skia_ZeroCopySkia_1jvmKt__1nMakeVulkanWithExtensions
  (JNIEnv*, jclass, jlong, jlong, jlong, jlong, jint, jlong, jlong, jint, jobjectArray, jobjectArray) {
    return 0;
}

extern "C" JNIEXPORT jboolean JNICALL Java_org_jetbrains_skia_ZeroCopySkia_1jvmKt__1nWaitVulkanSemaphores
  (JNIEnv*, jclass, jlong, jlongArray, jboolean) {
    return JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL Java_org_jetbrains_skia_ZeroCopySkia_1jvmKt__1nSetVulkanTextureState
  (JNIEnv*, jclass, jlong, jlong, jint, jint) {
    return JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL Java_org_jetbrains_skia_ZeroCopySkia_1jvmKt__1nFlushAndSubmitWithVulkanSignals
  (JNIEnv*, jclass, jlong, jlong, jlongArray, jboolean, jboolean) {
    return JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL Java_org_jetbrains_skia_ZeroCopySkia_1jvmKt__1nFlushAndSubmitWithVulkanSignalsAndCallback
  (JNIEnv*, jclass, jlong, jlong, jlongArray, jboolean, jboolean, jobject) {
    return JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL Java_org_jetbrains_skia_ZeroCopySkia_1jvmKt__1nCheckGpuAsyncWorkCompletion
  (JNIEnv*, jclass, jlong) {
}
#endif // SK_VULKAN
