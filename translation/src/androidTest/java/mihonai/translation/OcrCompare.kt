package mihonai.translation

import android.graphics.BitmapFactory
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import mihonai.translation.layout.Box
import mihonai.translation.model.ModelCatalog
import mihonai.translation.ocr.LineReader
import mihonai.translation.ocr.MlKitReader
import mihonai.translation.ocr.OcrLine
import mihonai.translation.ocr.OrtModel
import mihonai.translation.ocr.PaddleKeys
import mihonai.translation.ocr.PaddleOcr
import mihonai.translation.ocr.PaddleReader
import mihonai.translation.ocr.PageReader
import mihonai.translation.ocr.Pixels
import mihonai.translation.vision.BubbleDetector
import mihonai.translation.vision.Bubbles
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** 兩個引擎用 App 同一套程式（同樣的設定）讀同樣的頁面，把結果存成 JSON。 */
@RunWith(AndroidJUnit4::class)
class OcrCompare {

    @Test
    fun compare() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val input = File("/data/local/tmp/ocr")
        val output = File(context.filesDir, "ocr").apply { mkdirs() }
        val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
        val spec = ModelCatalog.mangaOcr.paddle!!
        fun model(name: String) = File(input, "models/$name")

        val detector = BubbleDetector(
            OrtModel(context.assets.open("vision/ascon-bubble-tiny-int8.onnx").use { it.readBytes() }, threads),
        )
        val paddle = PaddleReader(
            PaddleOcr(
                OrtModel(model(spec.detection.name), threads),
                OrtModel.recognition(model(spec.recognition.name), threads),
                PaddleKeys.load(spec.keys.name, model(spec.keys.name).readText()),
                spec.params,
            ),
        )
        val engines = mapOf("paddle" to paddle, "mlkit" to MlKitReader(context))

        for (file in File(input, "pages").listFiles()!!.sorted()) {
            val bitmap = BitmapFactory.decodeFile(file.path)
            val image = Pixels(
                bitmap.width,
                bitmap.height,
                IntArray(bitmap.width * bitmap.height).also {
                    bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                },
            )
            val bubbles = detector.detect(image)
            val page = JSONObject()
                .put("width", image.width)
                .put("height", image.height)
                .put("bubbles", bubbles.toJson())
            for ((name, reader) in engines) {
                val started = System.nanoTime()
                var lines = emptyList<OcrLine>()
                // 記下分段之前的每一行，才分得出是讀錯還是分錯
                val recording = LineReader { reader.read(it).also { read -> lines = read } }
                val blocks = PageReader(recording, { bubbles }).read(image)
                page.put(
                    name,
                    JSONObject()
                        .put("ms", (System.nanoTime() - started) / 1_000_000)
                        .put("lines", JSONArray(lines.map { it.toJson() }))
                        .put(
                            "blocks",
                            JSONArray(
                                blocks.map { block ->
                                    JSONObject()
                                        .put("text", block.text)
                                        .put("vertical", block.vertical)
                                        .put("box", block.box.toJson())
                                        .put("bubble", block.bubble?.toJson() ?: JSONObject.NULL)
                                        .put("lines", JSONArray(block.lines.map { it.toJson() }))
                                },
                            ),
                        ),
                )
            }
            File(output, "${file.nameWithoutExtension}.json").writeText(page.toString())
            Log.i("OcrCompare", "done ${file.name}")
        }
    }

    private fun OcrLine.toJson() = JSONObject()
        .put("text", text)
        .put("vertical", vertical)
        .put("confidence", confidence.toDouble())
        .put("xs", JSONArray(box.xs.map { it.toDouble() }))
        .put("ys", JSONArray(box.ys.map { it.toDouble() }))

    private fun Box.toJson() = JSONArray(listOf(left, top, right, bottom))

    private fun Bubbles.toJson() = JSONObject()
        .put("bubbles", JSONArray(bubbles.map { it.toJson() }))
        .put("texts", JSONArray(texts.map { it.toJson() }))
        .put("free", JSONArray(freeTexts.map { it.toJson() }))
}
