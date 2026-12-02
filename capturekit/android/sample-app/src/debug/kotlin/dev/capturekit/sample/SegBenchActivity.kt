package dev.capturekit.sample

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.util.Log
import android.widget.TextView
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import dev.capturekit.segment.CameraSnapshot
import dev.capturekit.segment.InstanceTracker
import dev.capturekit.segment.RfDetrSegmenter
import dev.capturekit.segment.SegImage
import java.io.File

/**
 * Debug only: runs the segmentation model on every jpg in files/bench, writes "name.out.png" next to it and logs timings.
 * adb shell am start -n dev.capturekit.sample/.SegBenchActivity --es acc gpu|cpu --ei rot 0 [--es prec FP16|FP32]
 */
class SegBenchActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val tv = TextView(this).apply { text = "Running..."; setPadding(40, 200, 40, 40) }
        setContentView(tv)
        val accs = when (intent.getStringExtra("acc")) {
            "cpu" -> listOf(Accelerator.CPU)
            "gpu" -> listOf(Accelerator.GPU)
            else -> listOf(Accelerator.GPU, Accelerator.CPU)
        }
        val rot = intent.getIntExtra("rot", 0)
        val prec = intent.getStringExtra("prec")?.let { CompiledModel.GpuOptions.Precision.valueOf(it) }
        if (intent.getBooleanExtra("faces", false)) { Thread { faces(); runOnUiThread { tv.text = "Done" } }.start(); return }
        Thread {
            val dir = File(getExternalFilesDir(null), "bench")
            val seg = RfDetrSegmenter.open(this, accs, prec)
            Log.i(TAG, "segmenter: ${seg?.name} precision=$prec")
            if (seg != null) dir.listFiles { x -> x.name.endsWith(".jpg") }.orEmpty().sorted().forEach { run(seg, it, rot) }
            seg?.close()
            runOnUiThread { tv.text = "Done" }
            Log.i(TAG, "done")
        }.start()
    }

    private fun run(seg: RfDetrSegmenter, f: File, rot: Int) {
        val bmp = BitmapFactory.decodeFile(f.path)
        val img = toSegImage(bmp, rot)
        var found = seg.segment(img)
        repeat(5) { found = seg.segment(img); Log.i(TAG, "${f.name} run ${seg.lastMs} ms") }
        val cam = CameraSnapshot(1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 500.0, 500.0, img.w / 2.0, img.h / 2.0, img.w, img.h)
        val t0 = System.nanoTime()
        val masks = InstanceTracker().update(found.orEmpty(), cam, rot)
        Log.i(TAG, "${f.name} raster ${(System.nanoTime() - t0) / 1_000_000} ms: " + masks.joinToString { "${it.track.label} ${(it.score * 100).toInt()}%" })
        if (rot != 0) return
        val out = bmp.copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(out)
        val p = Paint(Paint.FILTER_BITMAP_FLAG)
        for (m in masks) {
            val b = m.tile.box
            val tile = Bitmap.createBitmap(m.tile.px, m.tile.w, m.tile.h, Bitmap.Config.ARGB_8888)
            c.drawBitmap(tile, null, RectF(b.x0 * out.width, b.y0 * out.height, b.x1 * out.width, b.y1 * out.height), p)
        }
        File(dir(), f.name + ".out.png").outputStream().use { out.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun dir() = File(getExternalFilesDir(null), "bench")

    private fun toSegImage(b: Bitmap, rot: Int): SegImage {
        val w = b.width / 2 * 2; val h = b.height / 2 * 2
        val px = IntArray(w * h); b.getPixels(px, 0, w, 0, 0, w, h)
        val y = ByteArray(w * h); val u = ByteArray(w * h / 4); val v = ByteArray(w * h / 4)
        for (j in 0 until h) for (i in 0 until w) {
            val c = px[j * w + i]; val r = c shr 16 and 255; val g = c shr 8 and 255; val bl = c and 255
            y[j * w + i] = (0.299 * r + 0.587 * g + 0.114 * bl).toInt().coerceIn(0, 255).toByte()
            if (j % 2 == 0 && i % 2 == 0) {
                u[j / 2 * (w / 2) + i / 2] = (-0.168736 * r - 0.331264 * g + 0.5 * bl + 128).toInt().coerceIn(0, 255).toByte()
                v[j / 2 * (w / 2) + i / 2] = (0.5 * r - 0.418688 * g - 0.081312 * bl + 128).toInt().coerceIn(0, 255).toByte()
            }
        }
        return SegImage(w, h, rot, y, w, u, v, w / 2, 1)
    }

    /** Face redaction check: PlatformFaceDetector on every jpg in files/faces at several working sizes. */
    private fun faces() {
        val dir = File(getExternalFilesDir(null), "faces")
        for (f in dir.listFiles { x -> x.name.endsWith(".jpg") }.orEmpty().sorted()) {
            val bmp = BitmapFactory.decodeFile(f.path)
            val w = bmp.width and 1.inv(); val h = bmp.height and 1.inv()
            val px = IntArray(w * h).also { bmp.getPixels(it, 0, w, 0, 0, w, h) }
            val nv21 = ByteArray(w * h * 3 / 2) { 0x80.toByte() }
            for (k in 0 until w * h) { val c = px[k]; nv21[k] = ((0.299 * (c shr 16 and 255) + 0.587 * (c shr 8 and 255) + 0.114 * (c and 255))).toInt().toByte() }
            for (side in intArrayOf(320, 480, 640)) {
                val t0 = System.nanoTime()
                val found = dev.capturekit.capture.PlatformFaceDetector(longSide = side).detect(nv21.copyOf(), w, h)
                Log.i(TAG, "faces ${f.name} side=$side ${(System.nanoTime() - t0) / 1_000_000} ms: $found")
            }
        }
        Log.i(TAG, "faces done")
    }

    private companion object { const val TAG = "CKBench" }
}
