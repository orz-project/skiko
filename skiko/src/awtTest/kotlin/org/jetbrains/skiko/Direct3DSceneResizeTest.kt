package org.jetbrains.skiko

import org.jetbrains.skia.Color
import org.jetbrains.skiko.gpu.D3D12HostContext
import org.jetbrains.skiko.gpu.GpuFrameContext
import org.jetbrains.skiko.gpu.GpuScenePlaybackHook
import org.junit.Assume.assumeTrue
import java.awt.Dimension
import java.awt.GraphicsEnvironment
import javax.swing.JFrame
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class Direct3DSceneResizeTest {
    @Test
    fun `direct screenshots redraw before present and preserve later frames`() {
        assumeTrue(hostOs == OS.Windows && !GraphicsEnvironment.isHeadless())
        var direct3DAvailable = false
        SwingUtilities.invokeAndWait {
            // Decorated Windows frames clamp these small sizes to the system minimum width.
            val window = JFrame().apply { isUndecorated = true }
            val layer = SkiaLayer(renderApi = GraphicsApi.DIRECT3D)
            var color = Color.RED
            var renderCount = 0
            layer.gpuScenePlaybackHook = object : GpuScenePlaybackHook {
                override fun onAfterSceneSubmit(frame: GpuFrameContext) {
                    assertNull(layer.screenshot(), "A screenshot in a scene callback must not recurse")
                }
            }
            layer.renderDelegate = SkikoRenderDelegate { canvas, _, _, _ ->
                assertNull(layer.screenshot(), "A screenshot in the draw callback must not read an incomplete frame")
                renderCount++
                canvas.clear(color)
            }
            try {
                layer.preferredSize = Dimension(64, 48)
                window.add(layer)
                window.pack()
                window.isVisible = true
                assertEquals(layer.preferredSize, layer.size)
                layer.renderImmediately()
                val host = layer.gpuHostContext as? D3D12HostContext
                if (host?.hasPresentedFrame != true) return@invokeAndWait
                direct3DAvailable = true

                color = Color.GREEN
                val previousRenderCount = renderCount
                checkNotNull(layer.screenshot()).use { bitmap ->
                    assertTrue(renderCount > previousRenderCount)
                    assertEquals(Color.GREEN, bitmap.getColor(bitmap.width / 2, bitmap.height / 2))
                }
                layer.preferredSize = Dimension(96, 72)
                window.pack()
                assertEquals(layer.preferredSize, layer.size)
                color = Color.BLUE
                checkNotNull(layer.screenshot()).use { bitmap ->
                    assertEquals((layer.width * layer.contentScale).toInt(), bitmap.width)
                    assertEquals((layer.height * layer.contentScale).toInt(), bitmap.height)
                    assertEquals(Color.BLUE, bitmap.getColor(bitmap.width / 2, bitmap.height / 2))
                }
                layer.renderImmediately()
                assertEquals(GraphicsApi.DIRECT3D, layer.renderApi)
                assertSame(host, layer.gpuHostContext)
            } finally {
                layer.dispose()
                window.dispose()
            }
        }
        assumeTrue(direct3DAvailable)
    }

    @Test
    fun `resize keeps the host after an asynchronous scene submit`() {
        assumeTrue(hostOs == OS.Windows && !GraphicsEnvironment.isHeadless())
        var direct3DAvailable = false
        SwingUtilities.invokeAndWait {
            // Decorated Windows frames clamp these small sizes to the system minimum width.
            val window = JFrame().apply { isUndecorated = true }
            val layer = SkiaLayer(renderApi = GraphicsApi.DIRECT3D)
            var lastSubmittedSize = Dimension()
            layer.gpuScenePlaybackHook = object : GpuScenePlaybackHook {
                override fun onAfterSceneSubmit(frame: GpuFrameContext) {
                    lastSubmittedSize = Dimension(frame.widthPx, frame.heightPx)
                }
            }
            layer.renderDelegate = SkikoRenderDelegate { canvas, _, _, _ -> canvas.clear(Color.RED) }

            try {
                layer.preferredSize = Dimension(64, 48)
                window.add(layer)
                window.pack()
                window.isVisible = true
                assertEquals(layer.preferredSize, layer.size)
                layer.renderImmediately()

                val firstHost = layer.gpuHostContext as? D3D12HostContext
                if (firstHost?.hasPresentedFrame != true) return@invokeAndWait
                direct3DAvailable = true
                val firstSize = lastSubmittedSize

                layer.preferredSize = Dimension(96, 72)
                window.pack()
                assertEquals(layer.preferredSize, layer.size)
                layer.renderImmediately()

                assertEquals(GraphicsApi.DIRECT3D, layer.renderApi)
                assertSame(firstHost, layer.gpuHostContext)
                assertTrue(lastSubmittedSize.width > firstSize.width)
                assertTrue(lastSubmittedSize.height > firstSize.height)
                assertEquals(
                    Dimension(
                        (layer.width * layer.contentScale).toInt(),
                        (layer.height * layer.contentScale).toInt()
                    ),
                    lastSubmittedSize
                )
            } finally {
                layer.dispose()
                window.dispose()
            }
        }
        assumeTrue(direct3DAvailable)
    }
}
