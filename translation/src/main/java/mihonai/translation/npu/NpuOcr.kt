package mihonai.translation.npu

import android.util.Log
import mihonai.translation.ocr.OcrModel
import mihonai.translation.ocr.PaddleOcr
import mihonai.translation.ocr.Tensor
import java.io.File

/** 把文字辨識模型編譯成 NPU 的程式。NPU 上的輸入大小是固定的，每種大小要各編一次。 */
internal interface NpuCompiler {
    /** 編譯好的存檔要和這個一樣才能用（App、推論程式或手機系統更新後要重新編譯）。 */
    val version: String

    /** [bestOnly]：只會用到 [OcrModel.runArgmax]，選最大的那一步也放到 NPU 上做，不用把整份分數傳回來。 */
    fun compile(model: File, shape: IntArray, saveTo: File, bestOnly: Boolean): OcrModel

    fun open(saved: File): OcrModel
}

/**
 * 文字辨識放到 NPU 上算。[detection]、[recognition] 用起來和 CPU 的一樣，裡面自己決定用哪個。
 *
 * 第一次遇到一種大小時在手機上編譯（一種約 1～6 秒），和 CPU 的結果對過一致才採用，並存起來，下次開 App 直接載入。
 * 所以大小的種類要少：找字的整頁補白到幾種固定的畫布，讀字補到幾種固定的寬度。
 */
internal class NpuOcr(
    private val npu: Npu,
    private val compiler: NpuCompiler,
    cacheDirectory: File,
    id: String,
    private val detectionFile: File,
    private val recognitionFile: File,
    private val cpuDetection: OcrModel,
    private val cpuRecognition: OcrModel,
) : AutoCloseable {

    private val directory = File(cacheDirectory, "$id-${compiler.version}")
    private val compiled = HashMap<String, OcrModel>()
    private val rejected = HashSet<String>()

    init {
        // 舊版本留下來的不能用了
        cacheDirectory.listFiles()?.filter { it != directory }?.forEach { it.deleteRecursively() }
    }

    val detection: OcrModel = object : OcrModel {
        override fun run(input: FloatArray, shape: IntArray): Tensor {
            val (_, _, height, width) = shape
            val canvas = CANVASES.firstOrNull { (w, h) -> width <= w && height <= h }
                ?: return cpuDetection.run(input, shape)
            val (canvasWidth, canvasHeight) = canvas
            val padded = pad(input, width, height, canvasWidth, canvasHeight, WHITE)
            val fixed = intArrayOf(1, 3, canvasHeight, canvasWidth)
            val model = model("det-${canvasWidth}x$canvasHeight", detectionFile, fixed, bestOnly = false) { candidate ->
                sameMap(cpuDetection.run(padded, fixed), candidate.run(padded, fixed))
            }
            val output = model?.let { attempt("det") { it.run(padded, fixed) } }
                ?: return cpuDetection.run(input, shape)
            return Tensor(intArrayOf(1, 1, height, width), crop(output.data, canvasWidth, width, height))
        }

        override fun runArgmax(input: FloatArray, shape: IntArray) = cpuDetection.runArgmax(input, shape)
        override fun close() = Unit
    }

    val recognition: OcrModel = object : OcrModel {
        /** 有一種寬度不能用，就全部改用 CPU：CPU 可以同時讀好幾行，NPU 一次只能讀一行，混著用反而慢。 */
        private val usesNpu get() = npu.isUsable && rejected.none { it.startsWith("rec-") }

        override val parallelRuns: Int get() = if (usesNpu) 1 else cpuRecognition.parallelRuns

        override fun run(input: FloatArray, shape: IntArray) = cpuRecognition.run(input, shape)

        override fun runArgmax(input: FloatArray, shape: IntArray): Tensor {
            val (_, _, height, width) = shape
            val fixedWidth = WIDTHS.firstOrNull { it >= width }
            // 放進夠寬的裡面最窄的那種
            if (fixedWidth == null || !usesNpu) return cpuRecognition.runArgmax(input, shape)
            val padded = pad(input, width, height, fixedWidth, height, BLANK)
            val fixed = intArrayOf(1, 3, height, fixedWidth)
            val model = model("rec-$fixedWidth", recognitionFile, fixed, bestOnly = true) { candidate ->
                sameText(cpuRecognition.runArgmax(padded, fixed), candidate.runArgmax(padded, fixed))
            }
            return model?.let { attempt("rec") { it.runArgmax(padded, fixed) } }
                ?: cpuRecognition.runArgmax(padded, fixed)
        }

        override fun close() = Unit
    }

    /** 不能用 NPU 時回傳 null。 */
    private fun model(
        key: String,
        source: File,
        shape: IntArray,
        bestOnly: Boolean,
        agreement: (OcrModel) -> Double,
    ): OcrModel? {
        if (!npu.isUsable || key in rejected) return null
        compiled[key]?.let { return it }
        val model = try {
            open(key) ?: compile(key, source, shape, bestOnly, agreement)
        } catch (e: NpuException) {
            Log.w(TAG, "$key: using CPU", e)
            npu.report(e.message.orEmpty())
            null
        }
        if (model != null) compiled[key] = model else rejected += key
        return model
    }

    private fun open(key: String): OcrModel? {
        val saved = File(directory, key)
        if (!saved.exists()) return null
        return try {
            npu.guarded("opening $key") {
                npu.run("opening $key", PREPARE_TIMEOUT_MS) { compiler.open(File(saved, FILE)) }
            }
        } catch (e: NpuException) {
            // 系統更新後可能不能用了：刪掉重新編譯
            saved.deleteRecursively()
            if (npu.isHung) throw e
            null
        }
    }

    private fun compile(
        key: String,
        source: File,
        shape: IntArray,
        bestOnly: Boolean,
        agreement: (OcrModel) -> Double,
    ): OcrModel? {
        val temporary = File(directory, "$key.tmp")
        temporary.deleteRecursively()
        temporary.mkdirs()
        try {
            return npu.guarded("compiling $key") {
                val started = System.nanoTime()
                val model = npu.run("compiling $key", PREPARE_TIMEOUT_MS) {
                    compiler.compile(source, shape, File(temporary, FILE), bestOnly)
                }
                val same = npu.run("checking $key", PREPARE_TIMEOUT_MS) { agreement(model) }
                Log.i(TAG, "$key: ${(System.nanoTime() - started) / 1_000_000} ms, agreement $same")
                if (same < MIN_AGREEMENT) {
                    model.close()
                    npu.report("$key: agreement ${(same * 100).toInt()}%")
                    return@guarded null
                }
                temporary.renameTo(File(directory, key))
                model
            }
        } finally {
            temporary.deleteRecursively()
        }
    }

    /** 執行失敗就整個改用 CPU：NPU 出過一次錯，接下來多半也不會好。 */
    private fun attempt(step: String, block: () -> Tensor): Tensor? {
        if (!npu.isUsable) return null
        return try {
            npu.run(step, RUN_TIMEOUT_MS, block).also { npu.active("OCR") }
        } catch (e: NpuException) {
            Log.w(TAG, "$step failed, using CPU", e)
            npu.fail(e.message.orEmpty())
            null
        }
    }

    override fun close() {
        if (!npu.isHung) compiled.values.forEach { it.close() }
        compiled.clear()
    }

    companion object {
        private const val TAG = "MihonAI-NPU"
        private const val FILE = "model.onnx"
        private const val PREPARE_TIMEOUT_MS = 60_000L
        private const val RUN_TIMEOUT_MS = 4_000L
        private const val MIN_AGREEMENT = 0.9

        /** 寬 × 高：直的一頁、橫的跨頁、其他。 */
        private val CANVASES = listOf(704 to 960, 960 to 704, 960 to 960)
        private val WIDTHS = listOf(160, 320, 640, 1280)

        private val BLANK = FloatArray(3)
        private val WHITE = FloatArray(3) { (1f - PaddleOcr.DET_MEAN[it]) / PaddleOcr.DET_STD[it] }

        /** 三個顏色的影像放在左上角，右邊和下面補上 [fill]。 */
        internal fun pad(input: FloatArray, w: Int, h: Int, newW: Int, newH: Int, fill: FloatArray): FloatArray {
            if (w == newW && h == newH) return input
            val out = FloatArray(3 * newW * newH)
            for (c in 0 until 3) {
                out.fill(fill[c], c * newW * newH, (c + 1) * newW * newH)
                for (y in 0 until h) {
                    input.copyInto(out, (c * newH + y) * newW, (c * h + y) * w, (c * h + y + 1) * w)
                }
            }
            return out
        }

        internal fun crop(data: FloatArray, fullWidth: Int, w: Int, h: Int): FloatArray {
            if (w == fullWidth && data.size == w * h) return data
            val out = FloatArray(w * h)
            for (y in 0 until h) data.copyInto(out, y * w, y * fullWidth, y * fullWidth + w)
            return out
        }

        /** 每一格選的字有多少一樣（0～1）。 */
        internal fun sameText(a: Tensor, b: Tensor): Double {
            if (a.data.size != b.data.size || a.data.isEmpty()) return 0.0
            val steps = a.data.indices step 2
            return steps.count { a.data[it] == b.data[it] } / steps.count().toDouble()
        }

        /** 兩張「這裡有字」的圖重疊多少（交集除以聯集）；幾乎沒有字算一樣。 */
        internal fun sameMap(a: Tensor, b: Tensor): Double {
            if (a.data.size != b.data.size) return 0.0
            var both = 0
            var any = 0
            for (i in a.data.indices) {
                val x = a.data[i] > 0.2f
                val y = b.data[i] > 0.2f
                if (x && y) both++
                if (x || y) any++
            }
            return if (any < a.data.size / 5000) 1.0 else both / any.toDouble()
        }
    }
}
