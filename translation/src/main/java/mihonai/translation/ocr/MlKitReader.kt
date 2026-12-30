package mihonai.translation.ocr

import android.content.Context
import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.sdkinternal.MlKitContext
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions

/**
 * Google ML Kit 的日文辨識。模型包在 App 裡，在手機上執行；它回傳使用統計的部分已經拿掉（見 AndroidManifest.xml）。
 * 橫排很準，直排常認錯字（見 [VerticalRereader]），幾乎讀不到狀聲詞。
 */
internal class MlKitReader(context: Context) : LineReader, AutoCloseable {

    private val recognizer = run {
        // 不讓它在每次開 App 時自動初始化，用到才做
        MlKitContext.initializeIfNeeded(context)
        TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
    }

    override fun read(image: Pixels): List<OcrLine> {
        val lines = PageReader.tiles(image.width, image.height).flatMap { (top, bottom) ->
            PageReader.shifted(readTile(image.rows(top, bottom)), { it.box }, image.height, top, bottom) { line, box ->
                OcrLine(line.text, box, line.confidence, line.vertical)
            }
        }
        return PageReader.removeDuplicates(lines) { it.box }
    }

    private fun readTile(tile: Pixels): List<OcrLine> {
        val bitmap = Bitmap.createBitmap(tile.argb, tile.width, tile.height, Bitmap.Config.ARGB_8888)
        // 在背景執行緒呼叫，直接等結果
        val result = Tasks.await(recognizer.process(InputImage.fromBitmap(bitmap, 0)))
        bitmap.recycle()
        return result.textBlocks.flatMap { it.lines }.mapNotNull { line ->
            val text = line.text.trim()
            val box = line.boundingBox ?: return@mapNotNull null
            if (text.isEmpty() || box.isEmpty) return@mapNotNull null
            val left = box.left.toFloat()
            val top = box.top.toFloat()
            val right = box.right.toFloat()
            val bottom = box.bottom.toFloat()
            OcrLine(
                // 日文字之間的空格是它自己加的
                text = if (text.any { it.code > 0x2E80 }) text.replace(" ", "") else text,
                box = TextBox(
                    floatArrayOf(left, right, right, left),
                    floatArrayOf(top, top, bottom, bottom),
                    line.confidence,
                ),
                confidence = line.confidence,
                vertical = text.length >= 2 && box.height() >= box.width() * 1.5f,
            )
        }
    }

    override fun close() = recognizer.close()
}
