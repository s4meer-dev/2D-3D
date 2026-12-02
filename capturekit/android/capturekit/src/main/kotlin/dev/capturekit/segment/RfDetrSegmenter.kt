package dev.capturekit.segment

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * RF-DETR-Seg Nano on LiteRT (ADR 0038; Apache-2.0, files from scripts/fetch_models.sh, gitignored): real instance masks
 * for every object, no prompts. Two graphs with a small host step between them ([InstanceDecoder]); GPU first, CPU if the
 * phone's GPU cannot run them. Tensors are told apart by their size (the converter's order is arbitrary).
 * Single-threaded: use on the segmentation thread only. Device runtime: not JVM-testable.
 */
class RfDetrSegmenter private constructor(
    private val env: Environment,
    private val a: CompiledModel,
    private val b: CompiledModel,
    consts: Consts,
    override val name: String,
) : Segmenter {
    class Consts(val clsPos: FloatArray, val posPatch: FloatArray, val queryFeat: FloatArray, val refEmbed: FloatArray)

    private val refEmbed = consts.refEmbed
    private val aIn: List<TensorBuffer> = a.createInputBuffers()
    private val aOut: List<TensorBuffer> = a.createOutputBuffers()
    private val bIn: List<TensorBuffer> = b.createInputBuffers()
    private val bOut: List<TensorBuffer> = b.createOutputBuffers()
    private val chw = FloatArray(IMAGE)
    private val ref = FloatArray(REF)
    private val aImage: Int
    private val bMemory: Int
    private val bRef: Int
    private var slow = false

    init {
        // Input slots by trial of the known sizes: writing a wrong-sized array fails, so each constant finds its slot.
        aImage = slots(aIn, mapOf(CLS to consts.clsPos, POS to consts.posPatch, IMAGE to chw)).getValue(IMAGE)
        val bs = slots(bIn, mapOf(QF to consts.queryFeat, REF to ref, MEMORY to FloatArray(MEMORY)))
        bMemory = bs.getValue(MEMORY); bRef = bs.getValue(REF)
    }

    /** size -> slot, after writing every array into the one slot whose byte size matches. */
    private fun slots(bufs: List<TensorBuffer>, arrays: Map<Int, FloatArray>): Map<Int, Int> {
        val out = HashMap<Int, Int>()
        for ((i, buf) in bufs.withIndex()) {
            val n = buf.readFloat().size
            val arr = arrays[n] ?: error("unexpected input of $n floats")
            buf.writeFloat(arr)
            out[n] = i
        }
        check(out.keys == arrays.keys) { "model inputs ${out.keys} do not match ${arrays.keys}" }
        return out
    }

    override fun segment(image: SegImage): List<Instance>? {
        val t0 = SystemClock.elapsedRealtime()
        image.toChw(SIDE, chw)
        aIn[aImage].writeFloat(chw)
        val t1 = SystemClock.elapsedRealtime()
        a.run(aIn, aOut)
        var cls: FloatArray? = null; var delta: FloatArray? = null; var memory: FloatArray? = null
        for (o in aOut) {
            val f = o.readFloat()
            when (f.size) { ENC_CLASS -> cls = f; ENC_DELTA -> delta = f; MEMORY -> memory = f }
        }
        if (cls == null || delta == null || memory == null) return null
        val t2 = SystemClock.elapsedRealtime()
        for (i in memory.indices) memory[i] *= 0.5f   // the graph outputs memory x 2 (model card)
        InstanceDecoder.referencePoints(cls, delta, refEmbed, ref)
        bIn[bMemory].writeFloat(memory)
        bIn[bRef].writeFloat(ref)
        b.run(bIn, bOut)
        var boxes: FloatArray? = null; var logits: FloatArray? = null; var masks: FloatArray? = null
        for (o in bOut) {
            val f = o.readFloat()
            when (f.size) { BOXES -> boxes = f; LOGITS -> logits = f; MASKS -> masks = f }
        }
        if (boxes == null || logits == null || masks == null) return null
        val t3 = SystemClock.elapsedRealtime()
        val found = InstanceDecoder.decode(boxes, logits, masks, accept = CocoLabels::known)
        val total = SystemClock.elapsedRealtime() - t0
        if (runs++ % 20 == 0L) Log.i(TAG, "segment $total ms (prep ${t1 - t0}, A ${t2 - t1}, B ${t3 - t2}) objects=${found.size} [$name]")
        lastMs = total
        return found
    }

    private var runs = 0L
    @Volatile var lastMs = 0L
        private set

    override fun close() {
        for (x in aIn + aOut + bIn + bOut) try { x.close() } catch (_: Throwable) {}
        for (m in listOf(a, b)) try { m.close() } catch (_: Throwable) {}
        try { env.close() } catch (_: Throwable) {}
    }

    companion object {
        private const val TAG = "CK/Segment"
        const val GRAPH_A = "rfdetrseg_graphA_fp16.tflite"
        const val GRAPH_B = "rfdetrseg_graphB_fp16.tflite"
        private const val C_CLS = "rfdetrseg_clspos.bin"
        private const val C_POS = "rfdetrseg_pospatch.bin"
        private const val C_QF = "rfdetrseg_query_feat.bin"
        private const val C_REF = "rfdetrseg_refpoint_embed.bin"
        const val SIDE = 312
        private const val HIDDEN = 256
        private const val IMAGE = 3 * SIDE * SIDE
        private const val CLS = 384
        private const val POS = InstanceDecoder.PROPOSALS * 384
        private const val QF = InstanceDecoder.QUERIES * HIDDEN
        private const val REF = InstanceDecoder.QUERIES * 4
        private const val MEMORY = InstanceDecoder.PROPOSALS * HIDDEN
        private const val ENC_CLASS = InstanceDecoder.PROPOSALS * InstanceDecoder.CLASSES
        private const val ENC_DELTA = InstanceDecoder.PROPOSALS * 4
        private const val BOXES = InstanceDecoder.QUERIES * 4
        private const val LOGITS = InstanceDecoder.QUERIES * InstanceDecoder.CLASSES
        private const val MASKS = InstanceDecoder.QUERIES * InstanceDecoder.MASK * InstanceDecoder.MASK

        /** True when all files are packaged (cheap: opens and closes the asset streams). Never throws. */
        fun available(context: Context): Boolean = listOf(GRAPH_A, GRAPH_B, C_CLS, C_POS, C_QF, C_REF).all {
            try { context.assets.open(it).close(); true } catch (_: Throwable) { false }
        }

        /** Loads both graphs, or null when a file is missing or no accelerator can run them. Seconds: worker thread only. */
        fun open(
            context: Context,
            accelerators: List<Accelerator> = listOf(Accelerator.GPU, Accelerator.CPU),
            precision: CompiledModel.GpuOptions.Precision? = null,
        ): RfDetrSegmenter? {
            if (!available(context)) return null
            val consts = try {
                Consts(floats(context, C_CLS, CLS), floats(context, C_POS, POS), floats(context, C_QF, QF), floats(context, C_REF, REF))
            } catch (t: Throwable) { Log.e(TAG, "model constants unreadable", t); return null }
            for (acc in accelerators) {
                val t0 = SystemClock.elapsedRealtime()
                val opened = ArrayList<AutoCloseable>()
                try {
                    val env = Environment.create().also { opened.add(it) }
                    val a = CompiledModel.create(context.assets, GRAPH_A, options(acc, precision), env).also { opened.add(it) }
                    val b = CompiledModel.create(context.assets, GRAPH_B, options(acc, precision), env).also { opened.add(it) }
                    val s = RfDetrSegmenter(env, a, b, consts, "rf-detr-seg-nano/${acc.name}")
                    Log.i(TAG, "segmenter ready on ${acc.name} in ${SystemClock.elapsedRealtime() - t0} ms")
                    return s
                } catch (t: Throwable) {
                    Log.w(TAG, "${acc.name} unavailable: ${t.javaClass.simpleName}: ${t.message}")
                    for (o in opened.asReversed()) try { o.close() } catch (_: Throwable) {}
                }
            }
            return null
        }

        private fun options(acc: Accelerator, precision: CompiledModel.GpuOptions.Precision?) = CompiledModel.Options(acc).apply {
            if (acc == Accelerator.GPU && precision != null) gpuOptions = CompiledModel.GpuOptions(precision = precision)
        }

        private fun floats(context: Context, asset: String, n: Int): FloatArray {
            val bytes = context.assets.open(asset).use { it.readBytes() }
            require(bytes.size == n * 4) { "$asset has ${bytes.size} bytes, expected ${n * 4}" }
            return FloatArray(n).also { ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(it) }
        }
    }
}
