@file:OptIn(InternalSkikoApi::class)

package org.jetbrains.skia

import org.jetbrains.skiko.InternalSkikoApi
import org.jetbrains.skia.impl.Native.Companion.NullPointer
import org.jetbrains.skia.impl.NativePointer
import org.jetbrains.skia.impl.Stats
import org.jetbrains.skia.impl.getPtr
import org.jetbrains.skia.impl.reachabilityBarrier
import org.jetbrains.skiko.RenderException

/**
 * Whether the underlying Skia `GrBackendTexture` is valid.
 */
val BackendTexture.isValid: Boolean
    get() = try {
        Stats.onNativeCall()
        _nBackendTextureIsValid(getPtr(this))
    } finally {
        reachabilityBarrier(this)
    }

/**
 * Wraps an existing D3D12 `ID3D12Resource*` as a Skia [BackendTexture].
 *
 * Skia retains a COM reference to [resourcePtr] for the lifetime of the [BackendTexture].
 * When used with [Image.borrowTextureFrom], Skia does NOT destroy the underlying resource.
 */
fun BackendTexture.Companion.makeDirect3D(
    width: Int,
    height: Int,
    resourcePtr: NativePointer,
    dxgiFormat: Int,
    resourceState: Int,
    sampleCnt: Int = 1,
    levelCnt: Int = 1,
): BackendTexture {
    require(width > 0) { "width must be positive" }
    require(height > 0) { "height must be positive" }
    require(resourcePtr != NullPointer) { "resourcePtr must not be null" }
    require(sampleCnt > 0) { "sampleCnt must be positive" }
    require(levelCnt > 0) { "levelCnt must be positive" }

    GaneshLibrary.load()
    Stats.onNativeCall()
    val ptr = _nMakeDirect3DBackendTexture(width, height, resourcePtr, dxgiFormat, resourceState, sampleCnt, levelCnt)
    if (ptr == NullPointer) throw RenderException("Can't create Direct3D BackendTexture")
    return BackendTexture(ptr)
}

/**
 * Returns the tracked `D3D12_RESOURCE_STATES` of a Direct3D [BackendTexture], or `-1` if unavailable.
 */
fun BackendTexture.getDirect3DResourceState(): Int = try {
    Stats.onNativeCall()
    _nGetDirect3DTextureResourceState(getPtr(this))
} finally {
    reachabilityBarrier(this)
}

/**
 * Notifies Skia that the external client or GPU transition changed the `D3D12_RESOURCE_STATES` of this [BackendTexture].
 */
fun BackendTexture.setDirect3DResourceState(resourceState: Int) {
    try {
        Stats.onNativeCall()
        _nSetDirect3DTextureResourceState(getPtr(this), resourceState)
    } finally {
        reachabilityBarrier(this)
    }
}

/**
 * Wraps an existing Vulkan `VkImage` as a Skia [BackendTexture].
 *
 * Caller must keep the underlying `VkImage` (and optional [memoryPtr]) alive until Skia
 * finishes GPU execution (signaled via `onRelease` of [Image.borrowTextureFrom]).
 */
fun BackendTexture.Companion.makeVulkan(
    width: Int,
    height: Int,
    imagePtr: NativePointer,
    imageTiling: Int,
    imageLayout: Int,
    format: Int,
    imageUsageFlags: Int,
    sampleCnt: Int = 1,
    levelCnt: Int = 1,
    currentQueueFamily: Int = -1,
    sharingMode: Int = 0,
    memoryPtr: NativePointer = NullPointer,
    memoryOffset: Long = 0L,
    memorySize: Long = 0L,
    memoryFlags: Int = 0,
): BackendTexture {
    require(width > 0) { "width must be positive" }
    require(height > 0) { "height must be positive" }
    require(imagePtr != NullPointer) { "imagePtr must not be null" }
    require(sampleCnt > 0) { "sampleCnt must be positive" }
    require(levelCnt > 0) { "levelCnt must be positive" }

    GaneshLibrary.load()
    Stats.onNativeCall()
    val ptr = _nMakeVulkanBackendTexture(
        width = width,
        height = height,
        imagePtr = imagePtr,
        imageTiling = imageTiling,
        imageLayout = imageLayout,
        format = format,
        imageUsageFlags = imageUsageFlags,
        sampleCnt = sampleCnt,
        levelCnt = levelCnt,
        currentQueueFamily = currentQueueFamily,
        sharingMode = sharingMode,
        memoryPtr = memoryPtr,
        memoryOffset = memoryOffset,
        memorySize = memorySize,
        memoryFlags = memoryFlags,
    )
    if (ptr == NullPointer) throw RenderException("Can't create Vulkan BackendTexture")
    return BackendTexture(ptr)
}

/**
 * Creates a GPU-backed [Image] by borrowing [backendTexture] associated with [context].
 *
 * Unlike [Image.adoptTextureFrom], Skia does NOT take ownership of the underlying GPU texture.
 * When Skia and the GPU finish referencing the texture (or immediately on failure per Skia's
 * `BorrowTextureFrom` contract), [onRelease] is invoked if non-null. Keep the callback limited
 * to releasing or scheduling the release of external resources because it can run inside Skia.
 */
fun Image.Companion.borrowTextureFrom(
    context: DirectContext,
    backendTexture: BackendTexture,
    origin: SurfaceOrigin,
    colorType: ColorType,
    alphaType: ColorAlphaType = ColorAlphaType.PREMUL,
    colorSpace: ColorSpace? = null,
    onRelease: (() -> Unit)? = null,
): Image {
    GaneshLibrary.load()
    val releaseRunnable = onRelease?.let { callback -> Runnable { callback() } }
    return try {
        Stats.onNativeCall()
        val ptr = _nBorrowTextureFrom(
            contextPtr = getPtr(context),
            backendTexturePtr = getPtr(backendTexture),
            surfaceOrigin = origin.ordinal,
            colorType = colorType.ordinal,
            alphaType = alphaType.ordinal,
            colorSpacePtr = getPtr(colorSpace),
            releaseRunnable = releaseRunnable,
        )
        if (ptr == NullPointer) throw RuntimeException("Failed to Image::borrowTextureFrom")
        Image(ptr)
    } finally {
        reachabilityBarrier(context)
        reachabilityBarrier(backendTexture)
        reachabilityBarrier(colorSpace)
    }
}

/**
 * Wraps a GPU-backed [BackendRenderTarget] as a [Surface] using an explicit [ColorType].
 */
fun Surface.Companion.makeFromBackendRenderTarget(
    context: DirectContext,
    rt: BackendRenderTarget,
    origin: SurfaceOrigin,
    colorType: ColorType,
    colorSpace: ColorSpace?,
    surfaceProps: SurfaceProps? = null,
): Surface? = try {
    Stats.onNativeCall()
    val ptr = _nMakeSurfaceFromBackendRenderTargetColorType(
        getPtr(context),
        getPtr(rt),
        origin.ordinal,
        colorType.ordinal,
        getPtr(colorSpace),
        surfaceProps?.packToIntArray(),
    )
    if (ptr == NullPointer) null else Surface(ptr, arrayOf(context, rt))
} finally {
    reachabilityBarrier(context)
    reachabilityBarrier(rt)
    reachabilityBarrier(colorSpace)
}

/**
 * Creates a Vulkan [DirectContext] with explicit enabled [instanceExtensions] and [deviceExtensions].
 */
fun DirectContext.Companion.makeVulkanWithExtensions(
    instancePtr: NativePointer,
    physicalDevicePtr: NativePointer,
    devicePtr: NativePointer,
    queuePtr: NativePointer,
    graphicsQueueIndex: Int,
    instanceProcAddr: NativePointer,
    deviceProcAddr: NativePointer,
    apiVersion: Int,
    instanceExtensions: Array<String>,
    deviceExtensions: Array<String>,
): DirectContext {
    require(instancePtr != NullPointer) { "instancePtr must not be null" }
    require(physicalDevicePtr != NullPointer) { "physicalDevicePtr must not be null" }
    require(devicePtr != NullPointer) { "devicePtr must not be null" }
    require(queuePtr != NullPointer) { "queuePtr must not be null" }
    require(graphicsQueueIndex >= 0) { "graphicsQueueIndex must be non-negative" }
    require(instanceProcAddr != NullPointer) { "instanceProcAddr must not be null" }
    require(deviceProcAddr != NullPointer) { "deviceProcAddr must not be null" }

    GaneshLibrary.load()
    Stats.onNativeCall()
    val ptr = _nMakeVulkanWithExtensions(
        instancePtr = instancePtr,
        physicalDevicePtr = physicalDevicePtr,
        devicePtr = devicePtr,
        queuePtr = queuePtr,
        graphicsQueueIndex = graphicsQueueIndex,
        instanceProcAddr = instanceProcAddr,
        deviceProcAddr = deviceProcAddr,
        apiVersion = apiVersion,
        instanceExtensions = instanceExtensions,
        deviceExtensions = deviceExtensions,
    )
    if (ptr == NullPointer) throw RenderException("Can't create Vulkan DirectContext")
    return DirectContext(ptr)
}

/**
 * Enqueues a GPU-side wait on one or more Vulkan `VkSemaphore` handles before subsequent Skia
 * GPU commands execute on the context's queue. Handles must be distinct, nonzero binary semaphores
 * from this context's device. When [deleteSemaphoresAfterWait] is true, a successful call transfers
 * ownership to Skia. Otherwise keep them alive until Skia completes the wait or releases it during
 * context teardown.
 */
fun DirectContext.waitVulkanSemaphores(
    semaphorePtrs: LongArray,
    deleteSemaphoresAfterWait: Boolean = false,
): Boolean {
    if (semaphorePtrs.isEmpty()) return true
    validateVulkanSemaphores(semaphorePtrs)
    Stats.onNativeCall()
    return try {
        _nWaitVulkanSemaphores(getPtr(this), semaphorePtrs, deleteSemaphoresAfterWait)
    } finally {
        reachabilityBarrier(this)
    }
}

/**
 * Flushes pending drawing commands for [surface] before submission. On Vulkan this also records
 * the presentation transition. Submit with [submitGpuWork] or [flushAndSubmitWithVulkanSignals].
 */
fun DirectContext.flushSurfaceForPresent(surface: Surface): Boolean {
    Stats.onNativeCall()
    return try {
        _nFlushSurfaceForPresent(getPtr(this), getPtr(surface))
    } finally {
        reachabilityBarrier(this)
        reachabilityBarrier(surface)
    }
}

/**
 * Flushes and submits [surface] for presentation, reporting native submission success.
 */
fun DirectContext.flushAndSubmitGpuSurface(surface: Surface): Boolean {
    Stats.onNativeCall()
    return try {
        _nFlushAndSubmitGpuSurface(getPtr(this), getPtr(surface))
    } finally {
        reachabilityBarrier(this)
        reachabilityBarrier(surface)
    }
}

/** Submits all previously flushed GPU work without waiting for the CPU. */
fun DirectContext.submitGpuWork(): Boolean {
    Stats.onNativeCall()
    return try {
        _nSubmitGpuWork(getPtr(this))
    } finally {
        reachabilityBarrier(this)
    }
}

/**
 * Records a Vulkan [BackendTexture] layout and queue family ownership transition into the current
 * command buffer without triggering an implicit flush or submit.
 */
fun DirectContext.setVulkanTextureState(
    texture: BackendTexture,
    imageLayout: Int,
    queueFamilyIndex: Int,
): Boolean {
    Stats.onNativeCall()
    return try {
        _nSetVulkanTextureState(getPtr(this), getPtr(texture), imageLayout, queueFamilyIndex)
    } finally {
        reachabilityBarrier(this)
        reachabilityBarrier(texture)
    }
}

/**
 * Flushes pending Skia work, optionally transitions [surface] for presentation, and explicitly
 * submits once to the Vulkan queue. Skia may submit internally during large flushes.
 * [signalSemaphorePtrs] must contain distinct, nonzero binary semaphore handles from this
 * context's device. The caller owns them and must keep them alive until the GPU finishes using them.
 * A `false` result can still mean the queue accepted work and its signals. Use GPU completion or
 * context teardown to establish when the handles can be destroyed even if rendering failed.
 */
fun DirectContext.flushAndSubmitWithVulkanSignals(
    surface: Surface?,
    signalSemaphorePtrs: LongArray,
    syncCpu: Boolean = false,
    transitionToPresent: Boolean = false,
): Boolean {
    validateVulkanSemaphores(signalSemaphorePtrs)
    if (surface?.isClosed == true) return false
    Stats.onNativeCall()
    return try {
        _nFlushAndSubmitWithVulkanSignals(
            getPtr(this),
            getPtr(surface),
            signalSemaphorePtrs,
            syncCpu,
            transitionToPresent,
        )
    } finally {
        reachabilityBarrier(this)
        reachabilityBarrier(surface)
    }
}

/**
 * Flushes and submits Vulkan work using the same semaphore contract as the overload without
 * a callback. Skia invokes [onFinished] when the submitted work finishes or when it discards the
 * flush. It can run synchronously inside Skia and does not indicate submission success. Use
 * the callback to notify the owner of the external resources. Poll on the context's owning
 * thread with [checkGpuAsyncWorkCompletion] to process asynchronous notifications.
 * If the call fails before Skia registers the callback, it will not run. A failed frame must
 * retain the semaphores until its callback or until context teardown releases the pending work.
 */
fun DirectContext.flushAndSubmitWithVulkanSignals(
    surface: Surface? = null,
    signalSemaphorePtrs: LongArray,
    syncCpu: Boolean = false,
    transitionToPresent: Boolean = true,
    onFinished: () -> Unit,
): Boolean {
    validateVulkanSemaphores(signalSemaphorePtrs)
    if (surface?.isClosed == true) return false
    Stats.onNativeCall()
    val callback = Runnable { onFinished() }
    return try {
        _nFlushAndSubmitWithVulkanSignalsAndCallback(
            getPtr(this),
            getPtr(surface),
            signalSemaphorePtrs,
            syncCpu,
            transitionToPresent,
            callback,
        )
    } finally {
        reachabilityBarrier(this)
        reachabilityBarrier(surface)
    }
}

private fun validateVulkanSemaphores(semaphorePtrs: LongArray) {
    require(semaphorePtrs.all { it != 0L }) { "Vulkan semaphore handles must not be null" }
    require(semaphorePtrs.toSet().size == semaphorePtrs.size) { "Vulkan semaphore handles must be unique" }
}

/** Runs completion callbacks for GPU work whose fences have signaled on the context's owning thread. */
fun DirectContext.checkGpuAsyncWorkCompletion() {
    Stats.onNativeCall()
    try {
        _nCheckGpuAsyncWorkCompletion(getPtr(this))
    } finally {
        reachabilityBarrier(this)
    }
}

private external fun _nBackendTextureIsValid(backendTexturePtr: NativePointer): Boolean

private external fun _nMakeDirect3DBackendTexture(
    width: Int,
    height: Int,
    resourcePtr: NativePointer,
    dxgiFormat: Int,
    resourceState: Int,
    sampleCnt: Int,
    levelCnt: Int,
): NativePointer

private external fun _nGetDirect3DTextureResourceState(backendTexturePtr: NativePointer): Int

private external fun _nSetDirect3DTextureResourceState(backendTexturePtr: NativePointer, resourceState: Int)

private external fun _nMakeVulkanBackendTexture(
    width: Int,
    height: Int,
    imagePtr: NativePointer,
    imageTiling: Int,
    imageLayout: Int,
    format: Int,
    imageUsageFlags: Int,
    sampleCnt: Int,
    levelCnt: Int,
    currentQueueFamily: Int,
    sharingMode: Int,
    memoryPtr: NativePointer,
    memoryOffset: Long,
    memorySize: Long,
    memoryFlags: Int,
): NativePointer

private external fun _nBorrowTextureFrom(
    contextPtr: NativePointer,
    backendTexturePtr: NativePointer,
    surfaceOrigin: Int,
    colorType: Int,
    alphaType: Int,
    colorSpacePtr: NativePointer,
    releaseRunnable: Runnable?,
): NativePointer

private external fun _nMakeSurfaceFromBackendRenderTargetColorType(
    contextPtr: NativePointer,
    rtPtr: NativePointer,
    surfaceOrigin: Int,
    colorType: Int,
    colorSpacePtr: NativePointer,
    surfacePropsInts: IntArray?,
): NativePointer

private external fun _nMakeVulkanWithExtensions(
    instancePtr: NativePointer,
    physicalDevicePtr: NativePointer,
    devicePtr: NativePointer,
    queuePtr: NativePointer,
    graphicsQueueIndex: Int,
    instanceProcAddr: NativePointer,
    deviceProcAddr: NativePointer,
    apiVersion: Int,
    instanceExtensions: Array<String>,
    deviceExtensions: Array<String>,
): NativePointer

private external fun _nWaitVulkanSemaphores(
    contextPtr: NativePointer,
    semaphorePtrs: LongArray,
    deleteSemaphoresAfterWait: Boolean,
): Boolean

private external fun _nFlushSurfaceForPresent(contextPtr: NativePointer, surfacePtr: NativePointer): Boolean

private external fun _nFlushAndSubmitGpuSurface(contextPtr: NativePointer, surfacePtr: NativePointer): Boolean

private external fun _nSubmitGpuWork(contextPtr: NativePointer): Boolean

private external fun _nSetVulkanTextureState(
    contextPtr: NativePointer,
    texturePtr: NativePointer,
    imageLayout: Int,
    queueFamilyIndex: Int,
): Boolean

private external fun _nFlushAndSubmitWithVulkanSignals(
    contextPtr: NativePointer,
    surfacePtr: NativePointer,
    signalSemaphorePtrs: LongArray,
    syncCpu: Boolean,
    transitionToPresent: Boolean,
): Boolean

private external fun _nFlushAndSubmitWithVulkanSignalsAndCallback(
    contextPtr: NativePointer,
    surfacePtr: NativePointer,
    signalSemaphorePtrs: LongArray,
    syncCpu: Boolean,
    transitionToPresent: Boolean,
    onFinished: Runnable,
): Boolean

private external fun _nCheckGpuAsyncWorkCompletion(contextPtr: NativePointer)
