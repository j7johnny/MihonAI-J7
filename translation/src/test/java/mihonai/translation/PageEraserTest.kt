package mihonai.translation

import io.kotest.matchers.ints.shouldBeInRange
import io.kotest.matchers.shouldBe
import mihonai.translation.layout.Box
import mihonai.translation.ocr.Pixels
import mihonai.translation.render.PageEraser
import mihonai.translation.vision.Patch
import org.junit.jupiter.api.Test

class PageEraserTest {

    private val white = 0xFFFFFFFF.toInt()
    private val black = 0xFF000000.toInt()

    private fun image(width: Int, height: Int, color: (Int, Int) -> Int) =
        Pixels(width, height, IntArray(width * height) { color(it % width, it / width) })

    private fun quad(b: Box) = listOf(b.left, b.top, b.right, b.top, b.right, b.bottom, b.left, b.bottom)
        .map { it.toFloat() }

    @Test
    fun `text in a plain bubble is replaced with the bubble colour`() {
        val line = Box(40, 30, 60, 90)
        val page = image(100, 120) { x, y -> if (x in 45..54 && y in 28..84) black else white }

        // 筆畫超出偵測框兩個像素，也要抹乾淨
        PageEraser.isFlat(page, listOf(quad(line)), white) shouldBe true
        PageEraser.paint(page, listOf(quad(line)), white)
        page.argb.all { it == white } shouldBe true
    }

    @Test
    fun `text over artwork is filled from its surroundings`() {
        // 由左到右漸層的背景上有黑字
        fun gray(x: Int) = 0xFF000000.toInt() or ((x * 2) * 0x010101)
        val line = Box(40, 30, 60, 90)
        val page = image(120, 120) { x, y -> if (x in 45..54 && y in 35..84) black else gray(x) }

        PageEraser.isFlat(page, listOf(quad(line)), gray(5)) shouldBe false
        PageEraser.repair(page, listOf(quad(line)), emptyList())
        (page.argb[60 * 120 + 50] and 0xFF).shouldBeInRange(85..115)
        page.argb[10 * 120 + 10] shouldBe gray(10)
    }

    @Test
    fun `repaired artwork is pasted only where the text was`() {
        val red = 0xFFFF0000.toInt()
        val page = image(120, 120) { _, _ -> white }
        val patch = Patch(20, 10, image(80, 100) { _, _ -> red })

        PageEraser.repair(page, listOf(quad(Box(40, 30, 60, 90))), listOf(patch))
        page.argb[60 * 120 + 50] shouldBe red
        page.argb[60 * 120 + 30] shouldBe white
    }
}
