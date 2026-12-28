package org.jetbrains.skiko

import org.jetbrains.skia.BackendTexture
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Color
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.DirectContext
import org.jetbrains.skia.gpu.ganesh.flushAndSubmit
import org.jetbrains.skia.Image
import org.jetbrains.skia.PixelGeometry
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import org.jetbrains.skia.SurfaceOrigin
import org.jetbrains.skia.SurfaceProps
import org.jetbrains.skia.borrowTextureFrom
import org.jetbrains.skia.getDirect3DResourceState
import org.jetbrains.skia.makeDirect3D
import org.jetbrains.skia.makeFromBackendRenderTarget
import org.jetbrains.skia.setDirect3DResourceState
import org.jetbrains.skiko.gpu.D3D12HostContext
import org.jetbrains.skiko.gpu.GpuFrameContext
import org.jetbrains.skiko.gpu.GpuHostContext
import org.jetbrains.skiko.gpu.GpuHostLifecycleListener
import org.jetbrains.skiko.gpu.GpuInteropLifetime
import org.jetbrains.skiko.gpu.GpuScenePlaybackHook
import org.jetbrains.skiko.gpu.SkikoZeroCopyCapabilities
import org.jetbrains.skiko.gpu.runDirectGpuScene
import org.jetbrains.skiko.graphicapi.DirectXOffscreenContext
import org.jetbrains.skiko.graphicapi.DxgiFormat
import org.jetbrains.skiko.graphicapi.InternalDirectXApi
import org.jetbrains.skiko.renderer.RenderApiFallbackManager
import org.junit.Assume.assumeTrue
import java.awt.GraphicsEnvironment
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.JFrame
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ZeroCopyHostInteropTest {
    @Test
    fun `zero-copy capabilities and SkiaLayer hooks register cleanly`() {
        assertTrue(SkikoZeroCopyCapabilities.SUPPORTS_D3D12_HOST_CONTEXT)
        assertTrue(SkikoZeroCopyCapabilities.SUPPORTS_BORROWED_TEXTURES)
        assertTrue(SkikoZeroCopyCapabilities.SUPPORTS_DIRECT_GPU_SCENE_PLAYBACK)
        assertTrue(SkikoZeroCopyCapabilities.SUPPORTS_VULKAN_MULTI_SIGNAL_SUBMIT)
        assertTrue(SkikoZeroCopyCapabilities.skikoVersion.isNotEmpty())

        val layer = SkiaLayer()
        val hook = object : GpuScenePlaybackHook {
            override fun onBeforeSceneDraw(frame: GpuFrameContext) {}
            override fun onBeforeSceneSubmit(frame: GpuFrameContext) {}
        }
        val listener = object : GpuHostLifecycleListener {
            override fun onHostContextReady(context: GpuHostContext) {}
            override fun onHostContextDisposing(deviceGeneration: Long) {}
        }

        layer.gpuScenePlaybackHook = hook
        assertSame(hook, layer.gpuScenePlaybackHook)
        layer.addGpuHostLifecycleListener(listener)
        layer.removeGpuHostLifecycleListener(listener)
        layer.gpuScenePlaybackHook = null
    }

    @Test
    fun `disposing during a direct scene aborts the frame before flush and submit`() {
        org.junit.Assume.assumeFalse(GraphicsEnvironment.isHeadless())
        SwingUtilities.invokeAndWait {
            val window = JFrame()
            val layer = SkiaLayer(renderApi = GraphicsApi.SOFTWARE_COMPAT)
            try {
                window.add(layer)
                window.pack()
                val events = mutableListOf<String>()
                val hook = object : GpuScenePlaybackHook {
                    override fun onBeforeSceneSubmit(frame: GpuFrameContext) {
                        events += "beforeSubmit"
                    }

                    override fun onSceneSubmitFailed(frame: GpuFrameContext) {
                        frame.canvas.clear(Color.BLACK)
                        events += "cancelled"
                    }
                }
                layer.renderDelegate = SkikoRenderDelegate { canvas, _, _, _ ->
                    events += "draw"
                    layer.dispose()
                    canvas.clear(Color.RED)
                }
                Surface.makeRasterN32Premul(16, 16).use { surface ->
                    assertFailsWith<CancellationException> {
                        layer.renderDirectGpuScene(
                            hook = hook,
                            hostContext = object : GpuHostContext {
                                override val graphicsApi = GraphicsApi.DIRECT3D
                                override val deviceGeneration = 1L
                                override val directContext get() = error("No GPU context")
                            },
                            surface = surface,
                            canvas = surface.canvas,
                            widthPx = 16,
                            heightPx = 16,
                            flush = { events += "flush" },
                            submit = { events += "submit" },
                        )
                    }
                }
                assertEquals(listOf("draw", "cancelled"), events)
                assertNull(layer.frameDriver)
            } finally {
                window.dispose()
            }
        }
    }

    @Test
    fun `gpu interop lifetime defers disposal until last lease closes`() {
        val disposedCount = AtomicInteger(0)
        val lifetime = GpuInteropLifetime { disposedCount.incrementAndGet() }

        val lease1 = lifetime.acquire()
        val lease2 = lifetime.acquire()
        assertTrue(lease1 != null && lease2 != null)

        lifetime.retire()
        assertEquals(0, disposedCount.get())
        assertNull(lifetime.acquire())

        lease1.close()
        assertEquals(0, disposedCount.get())

        lease2.close()
        lease2.close() // idempotent
        assertEquals(1, disposedCount.get())
    }

    @Test
    fun `runDirectGpuScene orders beforeSubmit before submit and notifies failure`() {
        val context = DirectXOffscreenContextOrNull()
        val surface = Surface.makeRasterN32Premul(16, 16)
        try {
            val fakeHost = object : GpuHostContext {
                override val graphicsApi: GraphicsApi = GraphicsApi.DIRECT3D
                override val deviceGeneration: Long = 1L
                override val directContext
                    get() = throw UnsupportedOperationException("not used")
            }
            val frame = GpuFrameContext(
                hostContext = fakeHost,
                canvas = surface.canvas,
                surface = surface,
                widthPx = 16,
                heightPx = 16,
                nanoTime = 100L,
                frameNumber = 1L,
            )
            val events = mutableListOf<String>()
            var afterSubmitFailure: IllegalStateException? = null
            val hook = object : GpuScenePlaybackHook {
                override fun onBeforeSceneDraw(frame: GpuFrameContext) {
                    events += "beforeDraw"
                }

                override fun onDirectSceneRender(frame: GpuFrameContext, renderScene: (Canvas) -> Unit) {
                    events += "directRender"
                    renderScene(frame.canvas)
                }

                override fun onBeforeSceneSubmit(frame: GpuFrameContext) {
                    events += "beforeSubmit"
                }

                override fun onAfterSceneSubmit(frame: GpuFrameContext) {
                    events += "afterSubmit"
                    afterSubmitFailure?.let { throw it }
                }

                override fun onSceneSubmitFailed(frame: GpuFrameContext) {
                    events += "submitFailed"
                }
            }

            runDirectGpuScene(
                hook = hook,
                frame = frame,
                draw = {
                    hook.onBeforeSceneDraw(frame)
                    hook.onDirectSceneRender(frame) { events += "scene" }
                },
                submit = { events += "submit" },
            )
            assertEquals(listOf("beforeDraw", "directRender", "scene", "beforeSubmit", "submit", "afterSubmit"), events)

            events.clear()
            assertFailsWith<IllegalStateException> {
                runDirectGpuScene(
                    hook = hook,
                    frame = frame,
                    draw = { events += "draw" },
                    submit = { error("boom") },
                )
            }
            assertEquals(listOf("draw", "beforeSubmit", "submitFailed"), events)

            events.clear()
            val failure = IllegalStateException("Post-submit callback failed")
            afterSubmitFailure = failure
            assertSame(failure, assertFailsWith<IllegalStateException> {
                runDirectGpuScene(
                    hook = hook,
                    frame = frame,
                    draw = { events += "draw" },
                    submit = { events += "submit" },
                )
            })
            assertEquals(listOf("draw", "beforeSubmit", "submit", "afterSubmit"), events)
        } finally {
            surface.close()
            context?.close()
        }
    }

    @Test
    fun `windows D3D12 shared texture can be reopened and borrowed`() {
        assumeTrue(hostOs == OS.Windows)
        val adapter = InternalDirectXApi.chooseAdapter(GpuPriority.Integrated)
        assumeTrue(adapter != 0L)
        val device = InternalDirectXApi.createDirectXOffscreenDevice(adapter)
        assumeTrue(device != 0L)
        try {
            val devicePtr = InternalDirectXApi.getDirectXDevice(device)
            val queuePtr = InternalDirectXApi.getDirectXCommandQueue(device)
            DirectContext.makeDirect3D(adapter, devicePtr, queuePtr).use { context ->
                val host = D3D12HostContext(1L, context, adapter, devicePtr, queuePtr)
                try {
                    val format = DxgiFormat.B8G8R8A8_UNORM.value
                    val (allocatedResource, reopenedResource) = checkNotNull(host.createSharedTexture(16, 16, format) {
                        host.openSharedTexture(it).also { resource -> assertTrue(resource != 0L) }
                    })
                    try {
                        BackendTexture.makeDirect3D(16, 16, reopenedResource, format, resourceState = 0).use { texture ->
                            assertEquals(0, texture.getDirect3DResourceState())
                            Image.borrowTextureFrom(
                                context,
                                texture,
                                SurfaceOrigin.TOP_LEFT,
                                ColorType.BGRA_8888,
                                ColorAlphaType.PREMUL,
                            ).use { image ->
                                assertEquals(16, image.width)
                                assertEquals(16, image.height)
                            }
                        }
                    } finally {
                        host.releaseNativeObject(reopenedResource)
                        host.releaseNativeObject(allocatedResource)
                    }
                } finally {
                    host.retireNativeState()
                }
            }
        } finally {
            InternalDirectXApi.disposeDevice(device)
        }
    }

    @Test
    fun `windows D3D12 offscreen context borrows real texture and runs onRelease`() {
        if (hostOs != OS.Windows) return
        val context = try {
            DirectXOffscreenContext()
        } catch (e: RenderException) {
            return
        }
        try {
            val src = context.Texture(desiredWidth = 64, desiredHeight = 64)
            val dst = context.Texture(desiredWidth = 64, desiredHeight = 64)
            val released = AtomicBoolean(false)
            try {
                val srcSurface = Surface.makeFromBackendRenderTarget(
                    context = context.directContext,
                    rt = src.backendRenderTarget,
                    origin = SurfaceOrigin.TOP_LEFT,
                    colorType = ColorType.BGRA_8888,
                    colorSpace = ColorSpace.sRGB,
                    surfaceProps = SurfaceProps(pixelGeometry = PixelGeometry.UNKNOWN),
                ) ?: throw RenderException("Cannot create source D3D12 surface")
                try {
                    srcSurface.canvas.clear(Color.RED)
                    srcSurface.flushAndSubmit(syncCpu = true)
                } finally {
                    srcSurface.close()
                }

                val texField = src.javaClass.getDeclaredField("texture").apply { isAccessible = true }
                val nativeTexHandle = texField.getLong(src)
                val d3dResourcePtr = InternalDirectXApi.getDirectXTextureResource(nativeTexHandle)

                val borrowedBackend = BackendTexture.makeDirect3D(
                    width = src.actualWidth,
                    height = src.actualHeight,
                    resourcePtr = d3dResourcePtr,
                    dxgiFormat = DxgiFormat.B8G8R8A8_UNORM.value,
                    resourceState = 4, // D3D12_RESOURCE_STATE_RENDER_TARGET
                )
                assertEquals(4, borrowedBackend.getDirect3DResourceState())
                val borrowedImage = Image.borrowTextureFrom(
                    context = context.directContext,
                    backendTexture = borrowedBackend,
                    origin = SurfaceOrigin.TOP_LEFT,
                    colorType = ColorType.BGRA_8888,
                    alphaType = ColorAlphaType.PREMUL,
                    onRelease = { released.set(true) },
                )

                val dstSurface = Surface.makeFromBackendRenderTarget(
                    context = context.directContext,
                    rt = dst.backendRenderTarget,
                    origin = SurfaceOrigin.TOP_LEFT,
                    colorType = ColorType.BGRA_8888,
                    colorSpace = ColorSpace.sRGB,
                    surfaceProps = SurfaceProps(pixelGeometry = PixelGeometry.UNKNOWN),
                ) ?: throw RenderException("Cannot create destination D3D12 surface")
                try {
                    dstSurface.canvas.clear(Color.BLACK)
                    dstSurface.canvas.drawImageRect(
                        borrowedImage,
                        Rect.makeWH(dst.actualWidth.toFloat(), dst.actualHeight.toFloat()),
                    )
                    dstSurface.flushAndSubmit(syncCpu = true)
                    dst.waitForCompletion()
                    borrowedBackend.setDirect3DResourceState(0)
                    assertEquals(0, borrowedBackend.getDirect3DResourceState())
                } finally {
                    dstSurface.close()
                    borrowedImage.close()
                    borrowedBackend.close()
                }

                context.directContext.submit(syncCpu = true)
                assertTrue(released.get(), "Expected D3D12 Image.borrowTextureFrom onRelease callback to run")

                val bytes = ByteArray(dst.actualWidth * dst.actualHeight * 4)
                dst.readPixels(bytes)
                assertEquals(listOf(0, 0, -1, -1), bytes.take(4).map { it.toInt() })
            } finally {
                src.close()
                dst.close()
            }
        } finally {
            context.close()
        }
    }

    @Test
    fun `device lost render exception recreates current renderApi once before falling back`() {
        val attempts = mutableListOf<GraphicsApi>()
        val manager = RenderApiFallbackManager<GraphicsApi>(
            defaultRenderApi = SkikoProperties.fallbackRenderApiQueue(null).first(),
            factory = { api, _ ->
                attempts += api
                api
            },
        )
        manager.findNextWorkingRenderApi()
        val initialApi = manager.renderApi
        assertEquals(listOf(initialApi), attempts)

        // Recreation puts the same renderApi back at the front of the queue once
        manager.findNextWorkingRenderApi(recreation = true)
        assertEquals(initialApi, manager.renderApi)
        assertEquals(listOf(initialApi, initialApi), attempts)

        // Without recreation, fallback advances to the next API
        val queue = SkikoProperties.fallbackRenderApiQueue(initialApi)
        if (queue.size > 1) {
            manager.findNextWorkingRenderApi(recreation = false)
            assertEquals(queue[1], manager.renderApi)
        }
    }

    private fun DirectXOffscreenContextOrNull(): DirectXOffscreenContext? =
        if (hostOs == OS.Windows) {
            try {
                DirectXOffscreenContext()
            } catch (_: RenderException) {
                null
            }
        } else {
            null
        }
}
