package mihonai.translation

import android.graphics.BitmapFactory
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import mihonai.translation.ocr.MlKitReader
import mihonai.translation.ocr.Pixels
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** 用 App 的 ML Kit 讀資料夾裡的每一張圖（已經裁好、排好的），把每一行存成 JSON。 */
@RunWith(AndroidJUnit4::class)
class MlKitRead {

    @Test
    fun read() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val result = JSONObject()
        val reader = MlKitReader(context)
        val files = File("/data/local/tmp/ocr/crops").listFiles()!!.filter { it.extension == "png" }.sorted()
        for ((i, file) in files.withIndex()) {
            val bitmap = BitmapFactory.decodeFile(file.path)
            val argb = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(argb, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            val started = System.nanoTime()
            val lines = reader.read(Pixels(bitmap.width, bitmap.height, argb))
            val ms = (System.nanoTime() - started) / 1_000_000
            result.put(
                file.nameWithoutExtension,
                JSONObject().put("ms", ms).put(
                    "lines",
                    JSONArray(
                        lines.map {
                            JSONObject().put("text", it.text).put("vertical", it.vertical)
                                .put("box", JSONArray(listOf(it.box.left, it.box.top, it.box.right, it.box.bottom).map(Float::toDouble)))
                        },
                    ),
                ),
            )
            if (i % 25 == 0) Log.i("MlKitRead", "$i/${files.size} $ms ms")
        }
        File(context.filesDir, "ocr").apply { mkdirs() }.resolve("mlkit.json").writeText(result.toString())
    }
}
