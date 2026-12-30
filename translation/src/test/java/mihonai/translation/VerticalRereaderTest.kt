package mihonai.translation

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import mihonai.translation.layout.Box
import mihonai.translation.ocr.LineReader
import mihonai.translation.ocr.OcrLine
import mihonai.translation.ocr.PageReader
import mihonai.translation.ocr.Pixels
import mihonai.translation.ocr.TextBox
import mihonai.translation.ocr.VerticalRereader
import mihonai.translation.vision.Bubbles
import org.junit.jupiter.api.Test
import kotlin.math.cos
import kotlin.math.sin

class VerticalRereaderTest {

    private val black = 0xFF000000.toInt()
    private val page = Pixels(400, 400, IntArray(400 * 400) { -1 })

    private fun fill(left: Int, top: Int, width: Int, height: Int) {
        for (y in top until top + height) for (x in left until left + width) page.argb[y * 400 + x] = black
    }

    /** 一欄方塊字：每個字 20×20，字距 24。 */
    private fun column(left: Int, top: Int, count: Int) = repeat(count) { fill(left, top + it * 24, 20, 20) }

    private fun line(text: String, left: Int, top: Int, right: Int, bottom: Int, vertical: Boolean = true) = OcrLine(
        text,
        TextBox(
            floatArrayOf(left.toFloat(), right.toFloat(), right.toFloat(), left.toFloat()),
            floatArrayOf(top.toFloat(), top.toFloat(), bottom.toFloat(), bottom.toFloat()),
            1f,
        ),
        1f,
        vertical,
    )

    private val OcrLine.area get() = listOf(box.left, box.top, box.right, box.bottom).map { it.toInt() }

    /** 假的辨識：一行有幾個方塊就回傳幾個「字」，前面加上是第幾行。[skip] 的那幾行讀不出來。 */
    private class CountingReader(private val skip: Set<Int> = emptySet()) : LineReader {
        val sheets = ArrayList<Pixels>()

        override fun read(image: Pixels): List<OcrLine> {
            sheets += image
            return (0 until (image.height - 48) / 74).filter { it !in skip }.mapNotNull { row ->
                val y = 24 + row * 74 + 24
                val dark = (0 until image.width).map { image.argb[y * image.width + it] and 0xFF < 128 }
                val count = dark.zipWithNext().count { (a, b) -> !a && b }
                if (count == 0) return@mapNotNull null
                val box = TextBox(
                    floatArrayOf(24f, 200f, 200f, 24f),
                    floatArrayOf(y - 20f, y - 20f, y + 20f, y + 20f),
                    1f,
                )
                OcrLine("$row" + "字".repeat(count), box, 0.9f, false)
            }
        }
    }

    @Test
    fun `columns are laid out as rows from right to left and put back where they were`() {
        column(200, 100, 4)
        column(160, 100, 3)
        val first = listOf(line("四個錯字", 198, 98, 222, 194), line("三個錯", 158, 98, 182, 170))
        val reader = CountingReader()

        val lines = VerticalRereader(reader).read(page, first, Bubbles(emptyList(), listOf(Box(155, 95, 225, 200))))

        reader.sheets shouldHaveSize 1
        lines.map { it.text } shouldContainExactly listOf("0字字字字", "1字字字")
        lines.map { it.area } shouldContainExactly listOf(listOf(200, 100, 220, 192), listOf(160, 100, 180, 168))
        lines.all { it.vertical } shouldBe true
    }

    @Test
    fun `a column that is not read again keeps the first result`() {
        column(200, 100, 4)
        column(160, 100, 3)
        val first = listOf(line("右邊", 198, 98, 222, 194), line("左邊", 158, 98, 182, 170))

        val lines = VerticalRereader(CountingReader(skip = setOf(1)))
            .read(page, first, Bubbles(emptyList(), listOf(Box(155, 95, 225, 200))))

        lines.map { it.text } shouldContainExactlyInAnyOrder listOf("0字字字字", "左邊")
    }

    @Test
    fun `a column just outside the area found is not kept twice`() {
        column(200, 100, 4)
        // 第一次讀到的範圍比較寬，大半在找到的範圍外面
        val first = listOf(line("四個錯字", 178, 98, 242, 194))

        val lines = VerticalRereader(CountingReader())
            .read(page, first, Bubbles(emptyList(), listOf(Box(195, 95, 225, 200))))

        lines.map { it.text } shouldContainExactly listOf("0字字字字")
    }

    @Test
    fun `the outline of a bubble is not read`() {
        column(200, 120, 3)
        val bubble = Box(150, 60, 270, 260)
        for (degree in 0 until 720) {
            val angle = Math.toRadians(degree / 2.0)
            fill((209 + 58 * cos(angle)).toInt(), (159 + 98 * sin(angle)).toInt(), 2, 2)
        }

        val lines = VerticalRereader(CountingReader()).read(page, emptyList(), Bubbles(listOf(bubble), emptyList()))

        lines.map { it.text } shouldContainExactly listOf("0字字字")
    }

    @Test
    fun `furigana is not read but is covered together with its column`() {
        column(200, 100, 4)
        repeat(6) { fill(224, 100 + it * 12, 8, 8) }
        val first = listOf(line("注音旁邊", 198, 98, 222, 194))

        val lines = VerticalRereader(CountingReader())
            .read(page, first, Bubbles(emptyList(), listOf(Box(195, 95, 235, 200))))

        lines.map { it.text } shouldContainExactly listOf("0字字字字")
        lines.single().area shouldBe listOf(200, 100, 232, 192)
    }

    @Test
    fun `horizontal text is left alone`() {
        for (row in 0 until 2) repeat(5) { fill(100 + it * 24, 100 + row * 40, 20, 20) }
        val first = listOf(line("橫排的字", 98, 98, 220, 122, false), line("也是橫排", 98, 138, 220, 162, false))
        val reader = CountingReader()

        val lines = VerticalRereader(reader).read(page, first, Bubbles(emptyList(), listOf(Box(95, 95, 225, 165))))

        lines shouldBe first
        reader.sheets.shouldBeEmpty()
    }

    @Test
    fun `without bubbles the page is read only once`() {
        column(200, 100, 4)
        var reads = 0
        val reader = LineReader {
            reads++
            listOf(line("直排的字", 198, 98, 222, 194))
        }

        PageReader(reader, rereadVertical = true).read(page).single().text shouldBe "直排的字"

        reads shouldBe 1
    }
}
