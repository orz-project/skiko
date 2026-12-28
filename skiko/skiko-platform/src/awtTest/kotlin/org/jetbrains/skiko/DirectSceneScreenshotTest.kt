package org.jetbrains.skiko

import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Color
import org.jetbrains.skia.Surface
import org.jetbrains.skiko.gpu.GpuHostContext
import org.jetbrains.skiko.gpu.GpuScenePlaybackHook
import org.jetbrains.skiko.renderer.AwtRenderer
import org.jetbrains.skiko.renderer.FrameDriver
import org.jetbrains.skiko.renderer.FrameProducer
import org.jetbrains.skiko.renderer.SingleFrameScheduler
import org.junit.Assume.assumeFalse
import java.awt.Dimension
import java.awt.EventQueue
import java.awt.GraphicsEnvironment
import javax.swing.JFrame
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DirectSceneScreenshotTest {
    @Test
    fun `direct screenshots from a background caller use the renderer and avoid a stale picture`() {
        assumeFalse(GraphicsEnvironment.isHeadless())
        lateinit var window: JFrame
        lateinit var layer: SkiaLayer
        var cleanup: () -> Unit = {}
        var captureCalls = 0
        val factory = RenderFactory { target, api, analytics, _ ->
            val renderer = object : AwtRenderer(target, analytics, api) {
                init {
                    onDeviceChosen("Screenshot test")
                    onContextInit()
                }

                override val renderInfo = ""
                override val supportsDirectGpuScenePlayback = true
                override suspend fun LayerDrawScope.renderFrame(immediate: Boolean) = Unit
                override fun releaseResources() = Unit
                override fun screenshot(): Bitmap {
                    assertTrue(EventQueue.isDispatchThread())
                    captureCalls++
                    return Bitmap().apply {
                        allocN32Pixels(1, 1)
                        erase(Color.GREEN)
                    }
                }
            }
            val producer = FrameProducer(target, renderer)
            FrameDriver(target, producer, SingleFrameScheduler(producer))
        }
        try {
            EventQueue.invokeAndWait {
                window = JFrame()
                cleanup = { window.dispose() }
                layer = SkiaLayer(properties = SkiaLayerProperties(renderApi = GraphicsApi.SOFTWARE_COMPAT), renderFactory = factory)
                cleanup = {
                    layer.dispose()
                    window.dispose()
                }
                layer.preferredSize = Dimension(16, 16)
                layer.renderDelegate = SkikoRenderDelegate { canvas, _, _, _ -> canvas.clear(Color.RED) }
                window.add(layer)
                window.pack()
                layer.renderImmediately()
                checkNotNull(layer.screenshot()).use { assertEquals(Color.RED, it.getColor(0, 0)) }
                layer.gpuScenePlaybackHook = object : GpuScenePlaybackHook {}
            }

            checkNotNull(layer.screenshot()).use { assertEquals(Color.GREEN, it.getColor(0, 0)) }
            EventQueue.invokeAndWait {
                assertEquals(1, captureCalls)
                layer.renderDelegate = SkikoRenderDelegate { _, _, _, _ -> assertNull(layer.screenshot()) }
                Surface.makeRasterN32Premul(16, 16).use { surface ->
                    layer.renderDirectGpuScene(
                        hook = checkNotNull(layer.gpuScenePlaybackHook),
                        hostContext = object : GpuHostContext {
                            override val graphicsApi = GraphicsApi.DIRECT3D
                            override val deviceGeneration = 1L
                            override val directContext get() = error("No GPU context is needed")
                        },
                        surface = surface,
                        canvas = surface.canvas,
                        widthPx = 16,
                        heightPx = 16,
                        flush = {},
                        submit = {},
                    )
                }
                assertEquals(1, captureCalls)
            }
        } finally {
            EventQueue.invokeAndWait {
                cleanup()
            }
        }
    }
}
