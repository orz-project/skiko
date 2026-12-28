package org.jetbrains.skia

import org.jetbrains.skia.impl.Native.Companion.NullPointer
import org.jetbrains.skiko.InternalSkikoApi
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@OptIn(InternalSkikoApi::class)
class ZeroCopyGpuInteropTest {
    private companion object {
        init {
            GaneshLibrary.load()
        }
    }

    @Test
    fun `makeDirect3D validates dimensions and handles`() {
        assertFailsWith<IllegalArgumentException> {
            BackendTexture.makeDirect3D(
                width = 0,
                height = 64,
                resourcePtr = 1L,
                dxgiFormat = 87,
                resourceState = 0,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            BackendTexture.makeDirect3D(
                width = 64,
                height = 64,
                resourcePtr = NullPointer,
                dxgiFormat = 87,
                resourceState = 0,
            )
        }
    }

    @Test
    fun `makeVulkan validates dimensions and handles`() {
        assertFailsWith<IllegalArgumentException> {
            BackendTexture.makeVulkan(
                width = 64,
                height = -1,
                imagePtr = 1L,
                imageTiling = 0,
                imageLayout = 0,
                format = 37,
                imageUsageFlags = 4,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            BackendTexture.makeVulkan(
                width = 64,
                height = 64,
                imagePtr = NullPointer,
                imageTiling = 0,
                imageLayout = 0,
                format = 37,
                imageUsageFlags = 4,
            )
        }
    }

    @Test
    fun `makeVulkan creates valid backend texture wrapper`() {
        BackendTexture.makeVulkan(
            width = 128,
            height = 72,
            imagePtr = 0x1000L,
            imageTiling = 0,
            imageLayout = 0,
            format = 37,
            imageUsageFlags = 5,
        ).use { texture ->
            assertTrue(texture.isValid)
        }
    }
}
