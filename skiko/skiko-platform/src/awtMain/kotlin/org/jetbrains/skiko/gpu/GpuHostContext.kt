package org.jetbrains.skiko.gpu

import org.jetbrains.skia.DirectContext
import org.jetbrains.skiko.GraphicsApi
import org.jetbrains.skiko.PlatformLibrary
import org.jetbrains.skiko.RenderException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Retains native host state until all cross-API producers and imported resources retire,
 * without blocking the UI/EDT thread during host disposal or device recreation.
 */
class GpuInteropLifetime(private val dispose: () -> Unit) {
    // Positive counts include the host's reference. Negative counts represent leases after retirement.
    private val references = AtomicInteger(1)

    fun acquire(): AutoCloseable? {
        val lease = object : AutoCloseable {
            private val closed = AtomicBoolean(false)

            override fun close() {
                if (closed.compareAndSet(false, true)) release()
            }
        }
        while (true) {
            val count = references.get()
            if (count <= 0) return null
            check(count < Int.MAX_VALUE) { "Too many GPU interop leases" }
            if (references.compareAndSet(count, count + 1)) return lease
        }
    }

    fun retire() {
        while (true) {
            val count = references.get()
            if (count <= 0) return
            if (references.compareAndSet(count, 1 - count)) {
                if (count == 1) dispose()
                return
            }
        }
    }

    private fun release() {
        while (true) {
            val count = references.get()
            val remaining = if (count > 0) count - 1 else count + 1
            if (references.compareAndSet(count, remaining)) {
                if (remaining == 0) dispose()
                return
            }
        }
    }
}

/**
 * Render failure caused by a lost or reset GPU device that warrants a single recreation attempt.
 */
internal class DeviceLostRenderException(
    message: String,
    cause: Throwable? = null,
) : RenderException(message, cause)

/**
 * Open host GPU context exposed by a Skiko rendering surface (e.g. [D3D12HostContext] on Windows
 * or an application-provided Vulkan window host on Linux).
 */
interface GpuHostContext {
    val graphicsApi: GraphicsApi
    val deviceGeneration: Long
    val directContext: DirectContext
}

/**
 * Native Windows D3D12 host context and cross-API synchronization primitives.
 *
 * Independently retains COM references to the underlying DXGI adapter, D3D12 device, and
 * command queue via [GpuInteropLifetime] so external D3D11 producers (such as libmpv) can
 * hold leases safely across device loss or window disposal. The lease covers the COM objects only.
 * The [directContext] belongs to the renderer and must only be used on its render thread while active.
 */
class D3D12HostContext internal constructor(
    override val deviceGeneration: Long,
    override val directContext: DirectContext,
    val adapterPtr: Long,
    val devicePtr: Long,
    val commandQueuePtr: Long,
) : GpuHostContext {
    override val graphicsApi: GraphicsApi = GraphicsApi.DIRECT3D
    val adapterLuidLow: Int
    val adapterLuidHigh: Int

    @Volatile
    internal var hasPresentedFrame = false
        private set

    private val interopLifetime: GpuInteropLifetime

    init {
        if (adapterPtr != 0L) nAddRefComObject(adapterPtr)
        if (devicePtr != 0L) nAddRefComObject(devicePtr)
        if (commandQueuePtr != 0L) nAddRefComObject(commandQueuePtr)
        adapterLuidLow = if (adapterPtr != 0L) nGetAdapterLuidLow(adapterPtr) else 0
        adapterLuidHigh = if (adapterPtr != 0L) nGetAdapterLuidHigh(adapterPtr) else 0
        interopLifetime = GpuInteropLifetime {
            if (commandQueuePtr != 0L) nReleaseComObject(commandQueuePtr)
            if (devicePtr != 0L) nReleaseComObject(devicePtr)
            if (adapterPtr != 0L) nReleaseComObject(adapterPtr)
        }
    }

    /**
     * Acquires a non-blocking lifetime lease keeping the D3D12 adapter, device, and command queue
     * COM objects alive until closed on the producer's cleanup path. Returns `null` once retired.
     */
    fun acquireInteropLease(): AutoCloseable? = interopLifetime.acquire()

    internal fun retireNativeState() = interopLifetime.retire()

    internal fun markPresented() {
        hasPresentedFrame = true
    }

    /** Checks whether the D3D12 device has entered a removed/reset TDR state. */
    fun isDeviceRemoved(): Boolean {
        val lease = acquireInteropLease() ?: return true
        return try {
            isD3D12DeviceRemoved(devicePtr)
        } finally {
            lease.close()
        }
    }

    /**
     * Opens an NT shared texture handle as an `ID3D12Resource*` with simultaneous access. Returns
     * zero if the handle cannot be opened or the texture cannot decay to `COMMON` after submission.
     * Release the returned pointer with [releaseNativeObject].
     */
    fun openSharedTexture(ntHandle: Long): Long {
        if (devicePtr == 0L || ntHandle == 0L) return 0L
        val lease = acquireInteropLease() ?: return 0L
        return try {
            nOpenSharedTexture(devicePtr, ntHandle)
        } finally {
            lease.close()
        }
    }

    /**
     * Creates a shared D3D12 renderable texture in `COMMON` and calls [openOnProducer] with its NT
     * handle. The handle is valid only during the callback. The texture allows simultaneous access
     * so that it returns to `COMMON` when execution on the D3D12 queue completes.
     *
     * Returns the owned `ID3D12Resource*` and the producer object returned by [openOnProducer],
     * or `null` if the allocation fails or the host has retired. Release the D3D12 pointer with
     * [releaseNativeObject]. If the callback throws, the D3D12 allocation is released automatically.
     */
    fun <T : Any> createSharedTexture(
        width: Int,
        height: Int,
        dxgiFormat: Int,
        openOnProducer: (ntHandle: Long) -> T,
    ): Pair<Long, T>? {
        require(width > 0 && height > 0) { "Texture dimensions must be positive" }
        if (devicePtr == 0L) return null
        val lease = acquireInteropLease() ?: return null
        return try {
            val handle = LongArray(1)
            val resource = nCreateSharedTexture(devicePtr, width, height, dxgiFormat, handle)
            if (resource == 0L) return null
            try {
                resource to openOnProducer(handle[0])
            } catch (failure: Throwable) {
                releaseNativeObject(resource)
                throw failure
            } finally {
                nCloseSharedHandle(handle[0])
            }
        } finally {
            lease.close()
        }
    }

    /** Opens a D3D11 shared fence NT handle as an `ID3D12Fence*` (caller must release via [releaseNativeObject]). */
    fun openSharedFence(ntHandle: Long): Long {
        if (devicePtr == 0L || ntHandle == 0L) return 0L
        val lease = acquireInteropLease() ?: return 0L
        return try {
            nOpenSharedFence(devicePtr, ntHandle)
        } finally {
            lease.close()
        }
    }

    /** Releases a COM object pointer from [createSharedTexture], [openSharedTexture], or [openSharedFence]. */
    fun releaseNativeObject(comPtr: Long) {
        if (comPtr != 0L) nReleaseComObject(comPtr)
    }

    /** Enqueues a GPU-side wait on D3D12's direct command queue until [fencePtr] reaches [value]. */
    fun queueWaitFence(fencePtr: Long, value: Long): Boolean {
        if (commandQueuePtr == 0L || fencePtr == 0L) return false
        val lease = acquireInteropLease() ?: return false
        return try {
            nQueueWaitFence(commandQueuePtr, fencePtr, value)
        } finally {
            lease.close()
        }
    }

    /** Enqueues a GPU-side signal on D3D12's direct command queue after previously submitted work completes. */
    fun queueSignalFence(fencePtr: Long, value: Long): Boolean {
        if (commandQueuePtr == 0L || fencePtr == 0L) return false
        val lease = acquireInteropLease() ?: return false
        return try {
            nQueueSignalFence(commandQueuePtr, fencePtr, value)
        } finally {
            lease.close()
        }
    }

    /** Queries the last completed value of [fencePtr]. */
    fun getFenceCompletedValue(fencePtr: Long): Long {
        if (fencePtr == 0L) return 0L
        return nGetFenceCompletedValue(fencePtr)
    }

    companion object {
        init {
            PlatformLibrary.load()
        }
    }
}

internal fun isD3D12DeviceRemoved(devicePtr: Long): Boolean = nIsDeviceRemoved(devicePtr)

private external fun nGetAdapterLuidLow(adapterPtr: Long): Int
private external fun nGetAdapterLuidHigh(adapterPtr: Long): Int
private external fun nAddRefComObject(comPtr: Long)
private external fun nIsDeviceRemoved(devicePtr: Long): Boolean
private external fun nOpenSharedTexture(devicePtr: Long, ntHandle: Long): Long
private external fun nCreateSharedTexture(devicePtr: Long, width: Int, height: Int, dxgiFormat: Int, ntHandleOut: LongArray): Long
private external fun nCloseSharedHandle(handle: Long)
private external fun nOpenSharedFence(devicePtr: Long, ntHandle: Long): Long
private external fun nReleaseComObject(comPtr: Long)
private external fun nQueueWaitFence(queuePtr: Long, fencePtr: Long, value: Long): Boolean
private external fun nQueueSignalFence(queuePtr: Long, fencePtr: Long, value: Long): Boolean
private external fun nGetFenceCompletedValue(fencePtr: Long): Long
