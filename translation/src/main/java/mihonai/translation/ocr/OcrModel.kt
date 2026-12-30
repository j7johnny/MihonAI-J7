package mihonai.translation.ocr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.system.Os
import android.util.Log
import java.io.File
import java.nio.FloatBuffer

/** 一張影像：ARGB 像素，一列一列由上到下。 */
class Pixels(val width: Int, val height: Int, val argb: IntArray) {
    init {
        require(width > 0 && height > 0 && argb.size >= width * height) { "Bad image size: ${width}x$height" }
    }

    /** 第 [top] 列到第 [bottom] 列（不含）；整張都要時不複製。 */
    fun rows(top: Int, bottom: Int): Pixels =
        if (top == 0 &&
            bottom == height
        ) {
            this
        } else {
            Pixels(width, bottom - top, argb.copyOfRange(top * width, bottom * width))
        }
}

/** 模型的輸出：[shape] 形狀的浮點數。 */
class Tensor(val shape: IntArray, val data: FloatArray)

/** 一個載入好的模型。影像與數字、數字與文字的轉換都在外面做，這裡只管「算」。 */
interface OcrModel : AutoCloseable {
    fun run(input: FloatArray, shape: IntArray): Tensor

    /** 只要最後一維的最大值：回傳的形狀是原本去掉最後一維再加上 2（位置、機率）。 */
    fun runArgmax(input: FloatArray, shape: IntArray): Tensor

    /** 可以同時執行幾次。 */
    val parallelRuns: Int get() = 1
}

internal object OnnxRuntime {
    /** 官方的 ONNX Runtime 預設會把使用統計傳給 Microsoft：載入之前先關掉（負責連網的類別也沒有打包進來）。 */
    val environment: OrtEnvironment by lazy {
        Os.setenv("ORT_DISABLE_TELEMETRY", "1", true)
        OrtEnvironment.getEnvironment().also { it.setTelemetry(false) }
    }
}

/** 等下一步時睡著，不要空轉：量起來一樣快，但不會和翻譯模型搶處理器，也比較省電。 */
internal fun OrtSession.SessionOptions.sleepWhenIdle() = addConfigEntry("session.intra_op.allow_spinning", "0")

/** 用 ONNX Runtime 在 CPU 上執行的模型。 */
class OrtModel private constructor(
    threads: Int,
    override val parallelRuns: Int,
    open: OrtEnvironment.(OrtSession.SessionOptions) -> OrtSession,
) : OcrModel {

    constructor(file: File, threads: Int) : this(threads, 1, { createSession(file.path, it) })
    constructor(model: ByteArray, threads: Int) : this(threads, 1, { createSession(model, it) })

    private val environment = OnnxRuntime.environment
    private val session = OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(threads)
        options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        options.sleepWhenIdle()
        environment.open(options)
    }
    private val inputName = session.inputNames.first()
    private val picksBest = BestOnly.INDEX in session.outputNames

    override fun run(input: FloatArray, shape: IntArray): Tensor = call(input, shape) { result ->
        val buffer = result.scores.floatBuffer
        Tensor(result.scores.shape, FloatArray(buffer.remaining()).also(buffer::get))
    }

    override fun runArgmax(input: FloatArray, shape: IntArray): Tensor = call(input, shape) { result ->
        if (picksBest) return@call BestOnly.read(result)
        val outShape = result.scores.shape
        val buffer = result.scores.floatBuffer
        val classes = outShape.last()
        val rows = buffer.remaining() / classes
        val row = FloatArray(classes)
        val out = FloatArray(rows * 2)
        for (i in 0 until rows) {
            buffer.get(row)
            var best = 0
            for (c in 1 until classes) if (row[c] > row[best]) best = c
            out[i * 2] = best.toFloat()
            out[i * 2 + 1] = row[best]
        }
        Tensor(outShape.copyOf().also { it[it.lastIndex] = 2 }, out)
    }

    private val OrtSession.Result.scores get() = this[0] as OnnxTensor
    private val OnnxTensor.shape get() = info.shape.map { it.toInt() }.toIntArray()

    private inline fun <T> call(input: FloatArray, shape: IntArray, read: (OrtSession.Result) -> T): T {
        val dims = LongArray(shape.size) { shape[it].toLong() }
        return OnnxTensor.createTensor(environment, FloatBuffer.wrap(input), dims).use { tensor ->
            session.run(mapOf(inputName to tensor)).use(read)
        }
    }

    override fun close() = session.close()

    companion object {
        /**
         * 讀字的模型。一行字很小，每個核心各讀一行，比幾個核心合算一行快得多，所以同時讀 [threads] 行。
         * 選最大的那一步也放進模型裡做，不用把每個字的分數都搬出來。只能用 [runArgmax]。
         */
        fun recognition(file: File, threads: Int) = OrtModel(1, threads) { createSession(simplified(file), it) }

        private fun simplified(file: File): ByteArray {
            val model = file.readBytes()
            return try {
                BestOnly.convert(model)
            } catch (e: RuntimeException) {
                Log.w("MihonAI", "Cannot simplify the model output", e)
                model
            }
        }
    }
}
