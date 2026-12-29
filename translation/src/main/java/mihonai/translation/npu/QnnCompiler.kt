package mihonai.translation.npu

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.os.Build
import android.util.Log
import mihonai.translation.ocr.OcrModel
import mihonai.translation.ocr.OnnxRuntime
import mihonai.translation.ocr.Tensor
import java.io.File
import java.nio.FloatBuffer

/** ONNX Runtime 的 QNN 執行方式：模型以 16 位元浮點數跑在 NPU 上。 */
internal class QnnCompiler(private val context: Context) : NpuCompiler {

    private val environment get() = OnnxRuntime.environment

    override val version: String by lazy {
        val app = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        // 系統更新可能換掉 NPU 的驅動程式，所以也算進去
        "${environment.version}-$app-${Integer.toHexString(Build.FINGERPRINT.hashCode())}"
    }

    override fun open(saved: File): OcrModel =
        QnnModel(options().use { environment.createSession(saved.path, it) })

    override fun compile(model: File, shape: IntArray, saveTo: File, bestOnly: Boolean): OcrModel {
        val source = if (bestOnly) withBestOnly(model, saveTo.parentFile!!) else model
        val session = options().use { options ->
            // 模型裡「可以變的大小」各有各的名字，先用 CPU 打開一次才知道叫什麼
            dimensionNames(source).forEachIndexed { i, name ->
                if (!name.isNullOrEmpty()) options.setSymbolicDimensionValue(name, shape[i].toLong())
            }
            options.addConfigEntry("ep.context_enable", "1")
            options.addConfigEntry("ep.context_file_path", saveTo.path)
            environment.createSession(source.path, options)
        }
        if (source != model) source.delete()
        return QnnModel(session)
    }

    private fun options() = OrtSession.SessionOptions().apply {
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        // 有任何一部分放不上 NPU 就算失敗：在兩邊搬來搬去比全部用 CPU 還慢
        addConfigEntry("session.disable_cpu_ep_fallback", "1")
        addQnn(
            mapOf(
                "backend_path" to "${context.applicationInfo.nativeLibraryDir}/libQnnHtp.so",
                "htp_performance_mode" to "burst",
                "enable_htp_fp16_precision" to "1",
                "htp_graph_finalization_optimization_mode" to "3",
            ),
        )
    }

    private fun dimensionNames(model: File): Array<String?> = OrtSession.SessionOptions().use { options ->
        options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT)
        environment.createSession(model.path, options).use { session ->
            (session.inputInfo.values.first().info as TensorInfo).dimensionNames
        }
    }

    private fun withBestOnly(model: File, directory: File): File = try {
        File(directory, "best.onnx").also { BestOnly.convert(model, it) }
    } catch (e: RuntimeException) {
        Log.w("MihonAI-NPU", "Cannot simplify the model output", e)
        model
    }

    private class QnnModel(private val session: OrtSession) : OcrModel {
        private val inputName = session.inputNames.first()
        private val picksBest = BestOnly.INDEX in session.outputNames

        override fun run(input: FloatArray, shape: IntArray): Tensor = call(input, shape) { result ->
            val output = result[0] as OnnxTensor
            val buffer = output.floatBuffer
            Tensor(output.info.shape.toInts(), FloatArray(buffer.remaining()).also(buffer::get))
        }

        override fun runArgmax(input: FloatArray, shape: IntArray): Tensor {
            if (!picksBest) {
                val full = run(input, shape)
                val classes = full.shape.last()
                val out = FloatArray(full.data.size / classes * 2)
                for (row in 0 until out.size / 2) {
                    val best = (0 until classes).maxBy { full.data[row * classes + it] }
                    out[row * 2] = best.toFloat()
                    out[row * 2 + 1] = full.data[row * classes + best]
                }
                return Tensor(full.shape.dropLast(1).toIntArray() + 2, out)
            }
            return call(input, shape) { result ->
                val index = result.get(BestOnly.INDEX).get() as OnnxTensor
                val which = index.longBuffer
                val probability = (result.get(BestOnly.PROB).get() as OnnxTensor).floatBuffer
                val out = FloatArray(which.remaining() * 2) {
                    if (it % 2 == 0) which.get(it / 2).toFloat() else probability.get(it / 2)
                }
                Tensor(index.info.shape.toInts() + 2, out)
            }
        }

        private fun <T> call(input: FloatArray, shape: IntArray, read: (OrtSession.Result) -> T): T {
            val dims = LongArray(shape.size) { shape[it].toLong() }
            return OnnxTensor.createTensor(OnnxRuntime.environment, FloatBuffer.wrap(input), dims).use { tensor ->
                session.run(mapOf(inputName to tensor)).use(read)
            }
        }

        private fun LongArray.toInts() = IntArray(size) { this[it].toInt() }

        override fun close() = session.close()
    }
}
