package dev.capturekit.sample.viewer

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * A room as the server sends it (roomscan-recon server/products.py): Y-up metres, floor at 0, centred.
 * mesh.bin: "RSMH", u32 version, nv, nt, nv x (xyz f32, normal f32, rgba u8), nt x 3 u32.
 * cloud.bin: "RSPC", u32 version, n, n x (xyz f32, rgba u8).
 */
class RoomModel private constructor(val vertices: ByteBuffer, val count: Int, val indices: ByteBuffer?, val indexCount: Int, val radius: Float, val height: Float) {
    val isMesh: Boolean get() = indices != null

    companion object {
        const val MESH_STRIDE = 28
        const val CLOUD_STRIDE = 16
        private const val MAX_ITEMS = 3_000_000

        /** Reads either format. Throws [IOException] for anything malformed, so a broken download is never drawn. Blocking. */
        fun load(f: File): RoomModel = RandomAccessFile(f, "r").use { r ->
            val size = r.length()
            if (size < 12) throw IOException("file too short")
            val b = r.channel.map(FileChannel.MapMode.READ_ONLY, 0, size).order(ByteOrder.LITTLE_ENDIAN)
            val magic = ByteArray(4).also { b.get(it) }.decodeToString()
            if (b.int != 1) throw IOException("unknown version")
            val n = b.int
            if (n < 0 || n > MAX_ITEMS) throw IOException("bad count")
            when (magic) {
                "RSMH" -> {
                    if (size < 16) throw IOException("file too short")
                    val nt = b.int
                    if (nt < 0 || nt > MAX_ITEMS || size != 16L + n.toLong() * MESH_STRIDE + nt * 12L) throw IOException("wrong size")
                    val v = direct(b, 16, n * MESH_STRIDE)
                    val ix = direct(b, 16 + n * MESH_STRIDE, nt * 12)
                    for (i in 0 until nt * 3) { val k = ix.getInt(i * 4); if (k < 0 || k >= n) throw IOException("bad triangle") }
                    build(v, n, MESH_STRIDE, ix, nt * 3)
                }
                "RSPC" -> {
                    if (size != 12L + n.toLong() * CLOUD_STRIDE) throw IOException("wrong size")
                    build(direct(b, 12, n * CLOUD_STRIDE), n, CLOUD_STRIDE, null, 0)
                }
                else -> throw IOException("not a room model")
            }
        }

        private fun direct(src: ByteBuffer, at: Int, len: Int): ByteBuffer {
            val d = src.duplicate()
            d.position(at); d.limit(at + len)
            return ByteBuffer.allocateDirect(len).order(ByteOrder.nativeOrder()).put(d).also { it.rewind() }
        }

        private fun build(v: ByteBuffer, n: Int, stride: Int, ix: ByteBuffer?, ni: Int): RoomModel {
            var r = 0f; var h = 0f
            for (i in 0 until n) {
                val x = v.getFloat(i * stride); val y = v.getFloat(i * stride + 4); val z = v.getFloat(i * stride + 8)
                if (!x.isFinite() || !y.isFinite() || !z.isFinite()) throw IOException("bad vertex")
                r = maxOf(r, x * x + z * z); h = maxOf(h, y)
            }
            return RoomModel(v, n, ix, ni, kotlin.math.sqrt(r).coerceAtLeast(0.5f), h.coerceAtLeast(0.5f))
        }
    }
}
