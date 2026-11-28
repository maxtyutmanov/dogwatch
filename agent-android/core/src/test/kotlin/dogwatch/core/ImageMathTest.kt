package dogwatch.core

import dogwatch.core.camera.CameraMath
import dogwatch.core.camera.Yuv
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class YuvTest {
    /** 4x2 image: Y = 0..7, one chroma row with 2 samples: U = 100,101 and V = 200,201. */
    private fun nv21(): ByteArray = byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 200.toByte(), 100, 201.toByte(), 101)

    @Test
    fun convertsStridedPlanesToNv21() {
        // Y rows padded to stride 6; U/V interleaved in one buffer as on most phones (pixel stride 2).
        val y = ByteBuffer.wrap(byteArrayOf(0, 1, 2, 3, -1, -1, 4, 5, 6, 7))
        val uv = byteArrayOf(100, 200.toByte(), 101, 201.toByte())
        val u = ByteBuffer.wrap(uv)
        val v = ByteBuffer.wrap(uv, 1, 3).slice()
        val out = Yuv.toNv21(4, 2, y, 6, 1, u, 8, 2, v, 8, 2)
        assertContentEquals(nv21(), out)
        assertEquals(0, y.position(), "buffers must not be consumed")
    }

    @Test
    fun convertsPlanarI420Layout() {
        val y = ByteBuffer.wrap(byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7))
        val u = ByteBuffer.wrap(byteArrayOf(100, 101))
        val v = ByteBuffer.wrap(byteArrayOf(200.toByte(), 201.toByte()))
        assertContentEquals(nv21(), Yuv.toNv21(4, 2, y, 4, 1, u, 2, 1, v, 2, 1))
    }

    @Test
    fun rotatesClockwise() {
        // 4x2 luma:      rotated 90° CW (2x4):
        //   0 1 2 3        4 0
        //   4 5 6 7        5 1
        //                  6 2
        //                  7 3
        val r = Yuv.rotateNv21(nv21(), 4, 2, 90)
        assertEquals(2, r.width)
        assertEquals(4, r.height)
        assertContentEquals(byteArrayOf(4, 0, 5, 1, 6, 2, 7, 3), r.data.copyOfRange(0, 8))
        // Chroma grid 2x1 -> 1x2: (V0,U0) stays first, (V1,U1) goes below it.
        assertContentEquals(byteArrayOf(200.toByte(), 100, 201.toByte(), 101), r.data.copyOfRange(8, 12))

        val r180 = Yuv.rotateNv21(nv21(), 4, 2, 180)
        assertContentEquals(byteArrayOf(7, 6, 5, 4, 3, 2, 1, 0), r180.data.copyOfRange(0, 8))

        val r270 = Yuv.rotateNv21(nv21(), 4, 2, 270)
        assertContentEquals(byteArrayOf(3, 7, 2, 6, 1, 5, 0, 4), r270.data.copyOfRange(0, 8))
    }

    @Test
    fun fourQuarterTurnsAreIdentity() {
        val w = 6
        val h = 4
        val src = ByteArray(w * h * 3 / 2) { it.toByte() }
        var img = Yuv.Image(src, w, h)
        repeat(4) { img = Yuv.rotateNv21(img.data, img.width, img.height, 90) }
        assertEquals(w, img.width)
        assertContentEquals(src, img.data)
        assertContentEquals(src, Yuv.rotateNv21(src, w, h, 0).data)
        assertContentEquals(src, Yuv.rotateNv21(src, w, h, 360).data)
    }
}

class CameraMathTest {
    private fun s(w: Int, h: Int) = CameraMath.Size(w, h)

    @Test
    fun choosesSmallestMatchingSize() {
        val sizes = listOf(s(1920, 1080), s(1280, 720), s(1440, 1080), s(800, 600), s(640, 480), s(320, 240))
        assertEquals(s(640, 480), CameraMath.chooseSize(sizes, 640, 480))
        assertEquals(s(1280, 720), CameraMath.chooseSize(sizes, 1280, 720))
        // No 16:9 size: falls back to any aspect.
        assertEquals(s(1440, 1080), CameraMath.chooseSize(listOf(s(1440, 1080), s(640, 480)), 1280, 720))
        // Nothing big enough: the biggest available.
        assertEquals(s(320, 240), CameraMath.chooseSize(listOf(s(320, 240), s(176, 144)), 640, 480))
    }

    @Test
    fun choosesFpsRangeFavouringLongExposure() {
        val ranges = listOf(15..15, 7..30, 15..30, 30..30, 10..15)
        assertEquals(10..15, CameraMath.chooseFpsRange(ranges, 8))
        assertEquals(10..15, CameraMath.chooseFpsRange(ranges, 12))
        assertEquals(7..30, CameraMath.chooseFpsRange(ranges, 20))
        assertEquals(15..30, CameraMath.chooseFpsRange(listOf(15..30), 60))
        assertEquals(null, CameraMath.chooseFpsRange(emptyList(), 10))
    }
}
