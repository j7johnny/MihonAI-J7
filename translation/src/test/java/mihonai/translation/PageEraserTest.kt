package mihonai.translation

import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeInRange
import io.kotest.matchers.shouldBe
import mihonai.translation.layout.Box
import mihonai.translation.ocr.Pixels
import mihonai.translation.render.PageEraser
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
        PageEraser.erase(page, listOf(quad(line)), white) shouldBe true
        page.argb.all { it == white } shouldBe true
    }

    @Test
    fun `text over artwork is filled from its surroundings`() {
        // 由左到右漸層的背景上有黑字
        fun gray(x: Int) = 0xFF000000.toInt() or ((x * 2) * 0x010101)
        val line = Box(40, 30, 60, 90)
        val page = image(120, 120) { x, y -> if (x in 45..54 && y in 35..84) black else gray(x) }

        PageEraser.erase(page, listOf(quad(line)), gray(5)) shouldBe false
        (page.argb[60 * 120 + 50] and 0xFF).shouldBeInRange(85..115)
        page.argb[10 * 120 + 10] shouldBe gray(10)
    }

    @Test
    fun `text area grows inside the bubble but not across its outline or into other text`() {
        val border = Box(20, 20, 180, 180)
        val page = image(200, 200) { x, y ->
            val inside = x in border.left + 2 until border.right - 2 && y in border.top + 2 until border.bottom - 2
            val outside = x < border.left || x >= border.right || y < border.top || y >= border.bottom
            if (inside || outside) white else black
        }
        val text = Box(60, 60, 140, 140)
        val area = PageEraser.grow(page, text, white, listOf(Box(145, 60, 170, 140)))

        area.left.shouldBeInRange(22..30)
        area.right.shouldBeInRange(140..145)
        area.width shouldBeGreaterThan text.width
    }
}
