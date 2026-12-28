package org.jetbrains.skiko.renderer

import kotlinx.coroutines.withContext
import org.jetbrains.skia.*
import org.jetbrains.skia.gpu.ganesh.flushAndSubmit
import org.jetbrains.skia.gpu.ganesh.makeFromBackendRenderTarget
import org.jetbrains.skiko.*
import org.jetbrains.skiko.gpu.D3D12HostContext
import org.jetbrains.skiko.gpu.DeviceLostRenderException
import org.jetbrains.skiko.gpu.GpuScenePlaybackHook
import org.jetbrains.skiko.gpu.isD3D12DeviceRemoved
import org.jetbrains.skiko.graphicapi.DxgiFormat
import org.jetbrains.skiko.internal.Logger
import java.awt.EventQueue

internal class Direct3DRenderer(
    layer: SkiaLayer,
    analytics: SkiaLayerAnalytics,
    private val properties: SkiaLayerProperties
) : AwtRenderer(layer, analytics, GraphicsApi.DIRECT3D) {

    private val drawLock = Any()
    private var drawingFrame = false
    private var capturingScreenshot = false
    private var capturedBitmap: Bitmap? = null
    private var pendingPresentVsync: Boolean? = null
    private var isSwapChainInitialized = false

    // Native LiveResizeState, 0 if the hook isn't installed.
    private var liveResizeHandle: Long = 0L
    private val liveResizeInstalled: Boolean
        get() = liveResizeHandle != 0L

    private var device: Long = 0L
        get() {
            if (field == 0L) {
                throw RenderException("DirectX12 device is not initialized or already disposed")
            }
            return field
        }

    private var adapter = 0L
    val adapterName: String
    val adapterMemorySize: Long

    init {
        adapter = chooseAdapter(properties.adapterPriority.ordinal)
        if (adapter == 0L) {
            throw RenderException("Failed to choose DirectX12 adapter.")
        }
        adapterName = getAdapterName(adapter)
        adapterMemorySize = getAdapterMemorySize(adapter)
        onDeviceChosen(adapterName)
        device = createDirectXDevice(adapter, layer.contentHandle, layer.transparency)
            .takeIf { it != 0L } ?: throw RenderException("Failed to create DirectX12 device.")

        if (layer.fillsWindow && SkikoProperties.direct3DSynchronousLiveResize) {
            liveResizeHandle = installLiveResizeHook(layer.windowHandle, layer.contentHandle)
        }
    }

    override val renderInfo: String
        get() = renderInfoHeader(layer.renderApi) +
                "Video card: $adapterName\n" +
                "Total VRAM: ${adapterMemorySize / 1024 / 1024} MB\n"

    override val presentsOnResize: Boolean get() = true
    override val supportsDirectGpuScenePlayback: Boolean get() = true

    override fun screenshot(): Bitmap? = synchronized(drawLock) {
        if (isDisposed || drawingFrame || capturingScreenshot) return null
        capturingScreenshot = true
        try {
            // FLIP_DISCARD does not preserve pixels after Present. Capture a fresh frame before presenting it.
            layer.renderImmediately()
            capturedBitmap.also { capturedBitmap = null }
        } finally {
            capturingScreenshot = false
            capturedBitmap?.close()
            capturedBitmap = null
        }
    }

    private val deviceGeneration = nextDeviceGeneration()
    private val hostContextLock = Any()
    @Volatile
    override var gpuHostContext: D3D12HostContext? = null
        private set

    private var context: DirectContext? = null
    private val bufferCount = 2
    private val renderTargets: Array<BackendRenderTarget?> = arrayOfNulls(bufferCount)
    private val surfaces: Array<Surface?> = arrayOfNulls(bufferCount)
    private var surface: Surface? = null
    private var canvas: Canvas? = null
    private var currentWidth = 0
    private var currentHeight = 0

    init {
        onContextInit()
    }

    override fun releaseResources() {
        var failure: Throwable? = null
        fun dispose(action: () -> Unit) {
            try {
                action()
            } catch (caught: Throwable) {
                val first = failure
                if (first == null) failure = caught
                else if (first !== caught) first.addSuppressed(caught)
            }
        }
        val currentHost = synchronized(hostContextLock) {
            gpuHostContext.also { gpuHostContext = null }
        }
        if (currentHost != null) {
            dispose { layer.notifyGpuHostContextDisposing(deviceGeneration) }
            dispose { currentHost.retireNativeState() }
        }

        // The swap chain must be destroyed before another renderer can present to this HWND.
        synchronized(drawLock) {
            pendingPresentVsync = null
            if (liveResizeInstalled) {
                dispose { uninstallLiveResizeHook(liveResizeHandle) }
                liveResizeHandle = 0L
            }
            dispose { if (!isDeviceRemoved()) waitForQueueIdle(device) }
            dispose { if (isDeviceRemoved()) context?.abandon() }
            dispose { disposeSurfaces() }
            dispose { context?.close() }
            context = null
            dispose { disposeDevice(device) }
            device = 0L
        }
        failure?.let { throw it }
    }

    // An async EDT present would race the synchronous render on the toolkit thread.
    override fun requestPlatformDrivenFrame() = postLiveResizeRender(liveResizeHandle)

    override suspend fun LayerDrawScope.renderFrame(immediate: Boolean) {
        val hook = layer.pendingDirectSceneHook
        val withVsync = if (immediate) SkikoProperties.windowsWaitForVsyncOnRedrawImmediately else properties.isVsyncEnabled
        if (hook != null) {
            // Compose draws on the EDT. Present may wait for vsync, so scheduled frames present off the EDT.
            synchronized(drawLock) {
                if (!drawFrame(hook)) return
                pendingPresentVsync = withVsync
                if (immediate) presentPendingFrame()
            }
            if (!immediate) withContext(dispatcherToBlockOn) {
                synchronized(drawLock) { presentPendingFrame() }
            }
        } else if (immediate) {
            drawAndSwap(withVsync)
        } else {
            withContext(dispatcherToBlockOn) {
                drawAndSwap(withVsync)
            }
        }
    }

    private fun LayerDrawScope.drawAndSwap(
        withVsync: Boolean,
        waitForComposition: Boolean = false,
        hook: GpuScenePlaybackHook? = null,
    ) {
        synchronized(drawLock) {
            if (!drawFrame(hook)) return
            if (waitForComposition) {
                waitForComposition()
            }
            swap(withVsync)
        }
    }

    private fun presentPendingFrame() {
        val withVsync = pendingPresentVsync ?: return
        pendingPresentVsync = null
        if (!isDisposed) swap(withVsync)
    }

    private fun LayerDrawScope.drawFrame(hook: GpuScenePlaybackHook?): Boolean {
        if (isDisposed || drawingFrame) return false
        drawingFrame = true
        try {
            if (isDeviceRemoved()) {
                throw DeviceLostRenderException("Direct3D device removed before drawing")
            }
            // A synchronous redraw can run before the worker picks up a scheduled present.
            presentPendingFrame()
            ensureContext()
            if (isDisposed) return false
            initSurface()
            renderScene(hook)
            if (capturingScreenshot && !isDisposed) {
                capturedBitmap = captureSurface()
            }
            return !isDisposed
        } catch (e: RenderException) {
            if (!isDisposed && e !is DeviceLostRenderException && isDeviceRemoved()) {
                throw DeviceLostRenderException("Direct3D device removed while drawing the frame", e)
            }
            throw e
        } finally {
            drawingFrame = false
        }
    }

    private fun renderScene(hook: GpuScenePlaybackHook?) {
        if (hook != null) {
            val hostCtx = checkNotNull(gpuHostContext)
            val activeSurface = checkNotNull(surface)
            layer.renderDirectGpuScene(
                hook = hook,
                hostContext = hostCtx,
                surface = activeSurface,
                canvas = checkNotNull(canvas),
                widthPx = currentWidth.coerceAtLeast(1),
                heightPx = currentHeight.coerceAtLeast(1),
                flush = {
                    if (!hostCtx.directContext.flushSurfaceForPresent(activeSurface)) {
                        throw RenderException("Failed to flush a Direct3D GPU scene")
                    }
                },
                submit = {
                    val submitted = hostCtx.directContext.submitGpuWork()
                    if (isDeviceRemoved()) {
                        throw DeviceLostRenderException("Direct3D device removed during GPU scene submit")
                    }
                    if (!submitted) {
                        throw RenderException("Failed to submit a Direct3D GPU scene")
                    }
                },
            )
            return
        }
        canvas?.runRestoringState {
            clear(Color.TRANSPARENT)
            layer.draw(this)
        }
        flushFrame()
    }

    private fun ensureContext() {
        if (context == null) {
            try {
                val d3dDevicePtr = getDirectXDevice(device)
                val queuePtr = getDirectXCommandQueue(device)
                val newContext = DirectContext.makeDirect3D(
                    adapter,
                    d3dDevicePtr,
                    queuePtr
                )
                context = newContext
                val hostCtx = D3D12HostContext(
                    deviceGeneration = deviceGeneration,
                    directContext = newContext,
                    adapterPtr = adapter,
                    devicePtr = d3dDevicePtr,
                    commandQueuePtr = queuePtr,
                )
                val published = synchronized(hostContextLock) {
                    if (isDisposed) {
                        false
                    } else {
                        gpuHostContext = hostCtx
                        true
                    }
                }
                if (!published) {
                    hostCtx.retireNativeState()
                    return
                }
                onContextInitialized(newContext, layer.properties.gpuResourceCacheLimit) { renderInfo }
                if (EventQueue.isDispatchThread()) {
                    layer.notifyGpuHostContextReady(hostCtx)
                } else {
                    EventQueue.invokeLater { layer.notifyGpuHostContextReady(hostCtx) }
                }
            } catch (e: Exception) {
                throw RenderException("Cannot initialize the Skia Direct3D context", e)
            }
        }
    }

    private fun LayerDrawScope.initSurface() {
        val context = context ?: return

        // Direct3D can't work with zero size.
        // Don't rewrite code to skipping, as we need the whole pipeline in zero case too
        // (drawing -> flushing -> swapping -> waiting for vsync)
        val width = scaledLayerWidth.coerceAtLeast(1)
        val height = scaledLayerHeight.coerceAtLeast(1)

        if (width != currentWidth || height != currentHeight || surface == null) {
            disposeSurfaces()

            if (isSwapChainInitialized) {
                // Ganesh's submitted command lists retain the old back buffers until recycled.
                context.flush().submit(syncCpu = true)
                resizeBuffers(device, width, height)
            } else {
                initFence(device)
                initSwapChain(
                    device = device,
                    width = width,
                    height = height,
                    transparency = layer.transparency,
                    preferNoneScaling = liveResizeInstalled
                )
                isSwapChainInitialized = true
            }
            val surfaceProps = SurfaceProps(pixelGeometry = pixelGeometry)
            for (backBufferIndex in 0 until bufferCount) {
                val renderTarget = BackendRenderTarget.makeDirect3D(
                    width = width,
                    height = height,
                    texturePtr = getDirectXBackBuffer(device, backBufferIndex),
                    format = DxgiFormat.R8G8B8A8_UNORM.value,
                    sampleCnt = 1,
                    levelCnt = 1
                )
                renderTargets[backBufferIndex] = renderTarget
                surfaces[backBufferIndex] = Surface.makeFromBackendRenderTarget(
                    context,
                    renderTarget,
                    SurfaceOrigin.TOP_LEFT,
                    SurfaceColorFormat.RGBA_8888,
                    ColorSpace.sRGB,
                    surfaceProps
                ) ?: throw RenderException("Cannot create surface")
            }

            currentWidth = width
            currentHeight = height
        }
        val backBufferIndex = getBufferIndex(device)
        surface = surfaces[backBufferIndex]
        canvas = surface!!.canvas
    }

    private fun flushFrame() {
        val surface = surface ?: return
        surface.flushAndSubmit(syncCpu = true)
    }

    private fun captureSurface(): Bitmap? {
        val surface = surface ?: return null
        val context = context ?: return null
        if (isDeviceRemoved()) throw DeviceLostRenderException("Direct3D device removed before screenshot")
        val bitmap = Bitmap()
        try {
            val info = ImageInfo(ColorInfo(ColorType.BGRA_8888, ColorAlphaType.PREMUL, ColorSpace.sRGB), currentWidth, currentHeight)
            if (!bitmap.allocPixels(info)) {
                bitmap.close()
                return null
            }
            val pixelsRead = try {
                surface.readPixels(bitmap, 0, 0)
            } finally {
                // Readback transitions the swap-chain resource away from PRESENT.
                val flushed = context.flushSurfaceForPresent(surface)
                val submitted = flushed && context.submitGpuWork()
                if (isDeviceRemoved()) throw DeviceLostRenderException("Direct3D device removed during screenshot")
                if (!submitted) throw RenderException("Failed to restore the Direct3D surface after screenshot")
            }
            if (!pixelsRead) {
                bitmap.close()
                return null
            }
            bitmap.setImmutable()
            return bitmap
        } catch (failure: Throwable) {
            bitmap.close()
            throw failure
        }
    }

    private fun disposeSurfaces() {
        for (bufferIndex in 0 until bufferCount) {
            surfaces[bufferIndex]?.close()
            surfaces[bufferIndex] = null
            renderTargets[bufferIndex]?.close()
            renderTargets[bufferIndex] = null
        }
        surface = null
        canvas = null
    }

    private fun isDeviceRemoved(): Boolean = isD3D12DeviceRemoved(getDirectXDevice(device))

    private fun swap(withVsync: Boolean) {
        if (!isSwapChainInitialized) {
            return
        }
        try {
            swap(device, withVsync)
        } catch (e: RenderException) {
            if (isDeviceRemoved()) {
                throw DeviceLostRenderException("Direct3D device removed during swap", e)
            }
            throw e
        }
        if (isDeviceRemoved()) {
            throw DeviceLostRenderException("Direct3D device removed after swap")
        }
        gpuHostContext?.markPresented()
    }

    // Called from native code
    @Suppress("unused")
    private fun isAdapterSupported(name: String) = isVideoCardSupported(GraphicsApi.DIRECT3D, hostOs, name)

    /**
     * Called from native code when a live-resize session starts.
     */
    @Suppress("unused")
    private fun onLiveResizeStarted() {
        liveResizeListener?.onLiveResizeStarted()
    }

    /**
     * Called from native code when the live-resize session ends.
     */
    @Suppress("unused")
    private fun onLiveResizeEnded() {
        WinApiEdtInvoker.invokeAndWaitWhilePumping {
            if (isDisposed) return@invokeAndWaitWhilePumping
            javax.swing.SwingUtilities.getWindowAncestor(layer)?.let {
                it.invalidate()
                it.validate()
            }
            liveResizeListener?.onLiveResizeEnded()
        }
    }

    /**
     * Called from native code to draw a frame during live resize.
     *
     * [isResizeFrame] specifies whether this frame actually resizes the window (there could be non-resizing
     * frames during a live resize).
     */
    @Suppress("unused")
    private fun drawFrameWhileLiveResizing(width: Int, height: Int, isResizeFrame: Boolean) {
        WinApiEdtInvoker.invokeAndWaitWhilePumping {
            if (isDisposed) return@invokeAndWaitWhilePumping
            liveResizeListener?.onLiveResizeFrame(width, height, isResizeFrame)
        }
    }

    override fun LayerDrawScope.renderPlatformDrivenFrame(isResizeFrame: Boolean) {
        if (isDisposed) return // may be disposed in user code, during `update`
        drawAndSwap(
            withVsync = !isResizeFrame,
            waitForComposition = isResizeFrame,
            hook = layer.pendingDirectSceneHook,
        )
    }

    private external fun chooseAdapter(adapterPriority: Int): Long
    private external fun createDirectXDevice(adapter: Long, contentHandle: Long, transparency: Boolean): Long
    private external fun getDirectXDevice(device: Long): Long
    private external fun getDirectXCommandQueue(device: Long): Long
    private external fun getDirectXBackBuffer(device: Long, backBufferIndex: Int): Long
    private external fun resizeBuffers(device: Long, width: Int, height: Int)
    private external fun swap(device: Long, isVsyncEnabled: Boolean)
    private external fun waitForQueueIdle(device: Long)
    private external fun disposeDevice(device: Long)
    private external fun getBufferIndex(device: Long): Int
    private external fun initSwapChain(device: Long, width: Int, height: Int, transparency: Boolean, preferNoneScaling: Boolean)
    private external fun initFence(device: Long)
    private external fun getAdapterName(adapter: Long): String
    private external fun getAdapterMemorySize(adapter: Long): Long

    private external fun installLiveResizeHook(window: Long, content: Long): Long
    private external fun uninstallLiveResizeHook(handle: Long)
    private external fun postLiveResizeRender(handle: Long)
    private external fun waitForComposition()

}
