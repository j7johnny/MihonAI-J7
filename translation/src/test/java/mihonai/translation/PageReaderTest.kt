package mihonai.translation

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import mihonai.translation.ocr.OcrLine
import mihonai.translation.ocr.PageReader
import mihonai.translation.ocr.TextBlock
import mihonai.translation.ocr.TextBox
import org.junit.jupiter.api.Test

class PageReaderTest {

    private fun box(left: Int, top: Int, right: Int, bottom: Int) = TextBox(
        floatArrayOf(left.toFloat(), right.toFloat(), right.toFloat(), left.toFloat()),
        floatArrayOf(top.toFloat(), top.toFloat(), bottom.toFloat(), bottom.toFloat()),
        1f,
    )

    private fun block(text: String, box: TextBox, vertical: Boolean = true) =
        TextBlock(listOf(OcrLine(text, box, 1f, vertical)))

    @Test
    fun `normal pages are read whole and long strips in overlapping tiles`() {
        PageReader.tiles(1200, 1700) shouldContainExactly listOf(0 to 1700)

        val tiles = PageReader.tiles(800, 10_000)
        tiles.first().first shouldBe 0
        tiles.last().second shouldBe 10_000
        tiles.zipWithNext { a, b -> (a.second - b.first) shouldBeGreaterThanOrEqual 400 }
    }

    @Test
    fun `boxes found twice in overlapping tiles are kept once`() {
        val whole = box(100, 100, 140, 400)
        val again = box(101, 102, 140, 398)
        val other = box(200, 100, 240, 400)

        PageReader.removeDuplicates(listOf(again, whole, other)).toSet() shouldBe setOf(whole, other)
    }

    @Test
    fun `vertical bubbles are ordered right to left within a row`() {
        val blocks = listOf(
            block("4", box(100, 900, 200, 1100)),
            block("2", box(100, 120, 200, 320)),
            block("1", box(800, 100, 900, 300)),
            block("3", box(700, 880, 800, 1100)),
        )

        PageReader.readingOrder(blocks).map { it.text } shouldContainExactly listOf("1", "2", "3", "4")
    }

    @Test
    fun `latin lines are joined with a space and japanese lines are not`() {
        val a = box(0, 0, 100, 20)
        val b = box(0, 20, 100, 40)
        fun join(first: String, second: String) =
            TextBlock(listOf(OcrLine(first, a, 1f, false), OcrLine(second, b, 1f, false))).text

        join("I am", "here") shouldBe "I am here"
        join("お前は", "誰だ") shouldBe "お前は誰だ"
    }
}
