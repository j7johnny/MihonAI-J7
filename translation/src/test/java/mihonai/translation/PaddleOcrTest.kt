package mihonai.translation

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import mihonai.translation.ocr.OcrModel
import mihonai.translation.ocr.PaddleOcr
import mihonai.translation.ocr.Pixels
import mihonai.translation.ocr.Tensor
import mihonai.translation.ocr.TextBox
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit

class PaddleOcrTest {

    private val page = Pixels(400, 400, IntArray(400 * 400) { -1 })

    private fun box(left: Float, top: Float, width: Float, height: Float) = TextBox(
        floatArrayOf(left, left + width, left + width, left),
        floatArrayOf(top, top, top + height, top + height),
        1f,
    )

    /** 讀出來的「字」是輸入的寬度。 */
    private open class Widths : OcrModel {
        override val parallelRuns = 2
        override fun run(input: FloatArray, shape: IntArray) = error("unused")
        override fun runArgmax(input: FloatArray, shape: IntArray) =
            Tensor(intArrayOf(1, 1, 2), floatArrayOf(shape[3].toFloat(), 1f))

        override fun close() = Unit
    }

    private fun read(model: OcrModel) = PaddleOcr(model, model, List(1000) { "<${it + 1}>" })
        .read(page, listOf(box(10f, 200f, 96f, 48f), box(10f, 10f, 48f, 48f), box(300f, 10f, 48f, 192f)))

    @Test
    fun `lines are read at the same time and returned from top to bottom`() {
        val together = CyclicBarrier(2)
        var waited = 0
        val model = object : Widths() {
            override fun runArgmax(input: FloatArray, shape: IntArray): Tensor {
                // 前兩行要同時在讀才過得去
                if (synchronized(together) { waited++ } < 2) together.await(5, TimeUnit.SECONDS)
                return super.runArgmax(input, shape)
            }
        }

        val lines = read(model)

        // 寬度剛好，沒有補白；直排的轉成橫的
        lines.map { it.text } shouldBe listOf("<48>", "<192>", "<96>")
        lines.map { it.vertical } shouldBe listOf(false, true, false)
    }

    @Test
    fun `a failing line fails the page with the original error`() {
        val model = object : Widths() {
            override fun runArgmax(input: FloatArray, shape: IntArray): Tensor = throw IOException("broken")
        }
        shouldThrow<IOException> { read(model) }.message shouldBe "broken"
    }
}
