package mihonai.translation

import io.kotest.matchers.floats.plusOrMinus
import io.kotest.matchers.shouldBe
import mihonai.translation.ocr.ImageOps
import mihonai.translation.ocr.Pixels
import mihonai.translation.ocr.TextBox
import org.junit.jupiter.api.Test
import kotlin.random.Random

class ImageOpsTest {

    private val random = Random(1)
    private val image = Pixels(97, 61, IntArray(97 * 61) { random.nextInt() or (0xFF shl 24) })

    /** 取樣的定義：照位置在四個點之間內插（超出邊界用最邊緣的），取樣點之間平均。 */
    private fun sample(x: Float, y: Float, channel: Int): Float {
        val fx = x.coerceIn(0f, image.width - 1f)
        val fy = y.coerceIn(0f, image.height - 1f)
        fun at(px: Int, py: Int): Float {
            val color = image.argb[py.coerceAtMost(image.height - 1) * image.width + px.coerceAtMost(image.width - 1)]
            return ((color shr (channel * 8)) and 0xFF).toFloat()
        }
        val (x0, y0) = fx.toInt() to fy.toInt()
        val top = at(x0, y0) * (1 - (fx - x0)) + at(x0 + 1, y0) * (fx - x0)
        val bottom = at(x0, y0 + 1) * (1 - (fx - x0)) + at(x0 + 1, y0 + 1) * (fx - x0)
        return top * (1 - (fy - y0)) + bottom * (fy - y0)
    }

    private fun average(kx: Int, ky: Int, value: (Float, Float) -> Float): Float {
        var sum = 0f
        for (j in 0 until ky) for (i in 0 until kx) sum += value((i + 0.5f) / kx, (j + 0.5f) / ky)
        return sum / (kx * ky)
    }

    @Test
    fun `shrinks the whole page`() {
        // 橫的縮 3.03 倍（取 3 個點）、直的縮 1.45 倍（取 2 個點）
        val (w, h) = 32 to 42
        val out = FloatArray(3 * w * h)
        ImageOps.resizeNormalized(image, w, h, floatArrayOf(0.4f, 0.5f, 0.6f), floatArrayOf(0.2f, 0.3f, 0.4f), out)
        for (c in 0 until 3) {
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val color = average(3, 2) { i, j ->
                        sample((x + i) * image.width / w - 0.5f, (y + j) * image.height / h - 0.5f, c)
                    }
                    out[(c * h + y) * w + x] shouldBe
                        ((color / 255f - (0.4f + c * 0.1f)) / (0.2f + c * 0.1f) plusOrMinus 0.002f)
                }
            }
        }
    }

    @Test
    fun `cuts out a column and turns it into a row`() {
        // 直排的一欄：由上到下變成由左到右，由右到左變成由上到下
        val box = TextBox(floatArrayOf(20f, 40f, 40f, 20f), floatArrayOf(5f, 5f, 55f, 55f), 1f)
        val (w, h) = 50 to 20
        val full = 60
        val out = FloatArray(3 * full * h)
        ImageOps.cropNormalized(image, box, vertical = true, w, h, full, out, 0)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val color = sample(40f - (y + 0.5f) - 0.5f, 5f + x + 0.5f - 0.5f, 2)
                out[(2 * h + y) * full + x] shouldBe (color / 127.5f - 1f plusOrMinus 0.002f)
            }
            out[y * full + w] shouldBe 0f
        }
    }
}
