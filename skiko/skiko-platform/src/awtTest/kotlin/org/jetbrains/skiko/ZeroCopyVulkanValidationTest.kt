package org.jetbrains.skiko

import java.awt.GraphicsEnvironment
import java.util.concurrent.atomic.AtomicInteger
import org.jetbrains.skia.BackendRenderTarget
import org.jetbrains.skia.BackendTexture
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Color
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.DirectContext
import org.jetbrains.skia.Image
import org.jetbrains.skia.Surface
import org.jetbrains.skia.SurfaceOrigin
import org.jetbrains.skia.borrowTextureFrom
import org.jetbrains.skia.checkGpuAsyncWorkCompletion
import org.jetbrains.skia.GaneshLibrary
import org.jetbrains.skia.flushAndSubmitGpuSurface
import org.jetbrains.skia.flushAndSubmitWithVulkanSignals
import org.jetbrains.skia.flushSurfaceForPresent
import org.jetbrains.skia.makeFromBackendRenderTarget
import org.jetbrains.skia.makeVulkan
import org.jetbrains.skia.makeVulkanWithExtensions
import org.jetbrains.skia.setVulkanTextureState
import org.jetbrains.skia.waitVulkanSemaphores
import org.jetbrains.skiko.graphicapi.OpenGLOffscreenContext
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalSkikoApi::class, InternalSkikoApi::class)
class ZeroCopyVulkanValidationTest {
    @Test
    fun `Vulkan borrowed drawing combines producer wait and two release signals in one submit`() {
        assumeTrue("The Vulkan test fixture uses the Linux loader", hostOs == OS.Linux)
        PlatformLibrary.load()
        GaneshLibrary.load()
        val fixture = try {
            createVulkanFixture()
        } catch (_: UnsatisfiedLinkError) {
            // Native test helpers are excluded when deploy.release=true.
            assumeTrue("Requires a native build with includeTestHelpers enabled", false)
            null
        }
        assumeTrue("No Vulkan 1.1 graphics device is available", fixture != null)
        checkNotNull(fixture)
        val handle = fixture[0]
        val queueFamily = fixture[5].toInt()
        val rgbaFormat = 37 // VK_FORMAT_R8G8B8A8_UNORM
        val imageUsage = 0x17 // TRANSFER_SRC | TRANSFER_DST | SAMPLED | COLOR_ATTACHMENT
        val generalLayout = 1 // VK_IMAGE_LAYOUT_GENERAL
        val released = AtomicInteger()
        val finished = AtomicInteger()
        try {
            DirectContext.makeVulkanWithExtensions(
                instancePtr = fixture[1],
                physicalDevicePtr = fixture[2],
                devicePtr = fixture[3],
                queuePtr = fixture[4],
                graphicsQueueIndex = queueFamily,
                instanceProcAddr = fixture[6],
                deviceProcAddr = fixture[7],
                apiVersion = fixture[8].toInt(),
                instanceExtensions = emptyArray(),
                deviceExtensions = emptyArray(),
            ).use { context ->
                BackendTexture.makeVulkan(
                    width = 4,
                    height = 4,
                    imagePtr = fixture[9],
                    imageTiling = 0,
                    imageLayout = generalLayout,
                    format = rgbaFormat,
                    imageUsageFlags = imageUsage,
                    currentQueueFamily = queueFamily,
                ).use { texture ->
                    BackendRenderTarget.makeVulkan(
                        width = 4,
                        height = 4,
                        imagePtr = fixture[10],
                        imageTiling = 0,
                        imageLayout = 0,
                        format = rgbaFormat,
                        imageUsageFlags = imageUsage,
                        sampleCnt = 1,
                        levelCnt = 1,
                    ).use { target ->
                        checkNotNull(Surface.makeFromBackendRenderTarget(
                            context, target, SurfaceOrigin.TOP_LEFT, ColorType.RGBA_8888, null,
                        )).use { surface ->
                            val before = vulkanSubmitCounts(handle)
                            assertTrue(context.waitVulkanSemaphores(longArrayOf(fixture[11])))
                            Image.borrowTextureFrom(
                                context, texture, SurfaceOrigin.TOP_LEFT, ColorType.RGBA_8888,
                                ColorAlphaType.OPAQUE, onRelease = { released.incrementAndGet() },
                            ).use { image ->
                                surface.canvas.drawImage(image, 0f, 0f)
                                // This is an offscreen target. Its layout must stay suitable for readback.
                                context.flush(surface)
                                assertTrue(context.setVulkanTextureState(texture, generalLayout, queueFamily))
                                assertEquals(before.toList(), vulkanSubmitCounts(handle).toList())
                                assertTrue(context.flushAndSubmitWithVulkanSignals(
                                    signalSemaphorePtrs = longArrayOf(fixture[12], fixture[13]),
                                    transitionToPresent = false,
                                ) { finished.incrementAndGet() })
                                val after = vulkanSubmitCounts(handle)
                                assertEquals(1, after[0] - before[0], "Expected one vkQueueSubmit")
                                assertEquals(1, after[1] - before[1], "Expected the wait and both signals in one submit")
                            }
                            consumeVulkanSignals(handle)
                            context.checkGpuAsyncWorkCompletion()
                            assertEquals(1, finished.get(), "Expected one GPU completion callback")
                            assertEquals(1, released.get(), "Expected one borrowed image release")
                            Bitmap().use { bitmap ->
                                assertTrue(bitmap.allocN32Pixels(4, 4))
                                assertTrue(surface.readPixels(bitmap, 0, 0))
                                assertEquals(Color.GREEN, bitmap.getColor(2, 2))
                            }
                        }
                    }
                }
            }
        } finally {
            closeVulkanFixture(handle)
        }
    }

    @Test
    fun `Vulkan semaphore batches reject invalid handles before registration`() = withOpenGlContext { context ->
        assertTrue(context.waitVulkanSemaphores(longArrayOf()))
        assertFailsWith<IllegalArgumentException> {
            context.waitVulkanSemaphores(longArrayOf(1L, 0L))
        }
        assertFailsWith<IllegalArgumentException> {
            context.waitVulkanSemaphores(longArrayOf(1L, 1L), deleteSemaphoresAfterWait = true)
        }
        assertFailsWith<IllegalArgumentException> {
            context.flushAndSubmitWithVulkanSignals(null, longArrayOf(0L))
        }
        assertFailsWith<IllegalArgumentException> {
            context.flushAndSubmitWithVulkanSignals(signalSemaphorePtrs = longArrayOf(1L, 1L)) {
                error("Invalid semaphore batch registered a completion callback")
            }
        }
    }

    @Test
    fun `unsupported backend and raster surfaces do not register Vulkan work`() = withOpenGlContext { context ->
        Surface.makeRasterN32Premul(1, 1).use { surface ->
            assertFalse(context.flushSurfaceForPresent(surface))
            assertFalse(context.flushAndSubmitGpuSurface(surface))
        }
        assertFalse(context.waitVulkanSemaphores(longArrayOf(1L)))
        var callbacks = 0
        assertFalse(context.flushAndSubmitWithVulkanSignals(signalSemaphorePtrs = longArrayOf()) { callbacks++ })
        context.checkGpuAsyncWorkCompletion()
        assertEquals(0, callbacks)
    }

    private fun withOpenGlContext(block: (DirectContext) -> Unit) {
        assumeTrue(hostOs == OS.Linux && !GraphicsEnvironment.isHeadless())
        OpenGLOffscreenContext().use { context ->
            context.withTexture(1, 1) { block(context.directContext) }
        }
    }

    private external fun createVulkanFixture(): LongArray?
    private external fun vulkanSubmitCounts(handle: Long): IntArray
    private external fun consumeVulkanSignals(handle: Long)
    private external fun closeVulkanFixture(handle: Long)
}
