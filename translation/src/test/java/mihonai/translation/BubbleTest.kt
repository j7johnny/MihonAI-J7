package mihonai.translation

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.floats.shouldBeGreaterThan
import io.kotest.matchers.floats.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeInRange
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import mihonai.translation.layout.Box
import mihonai.translation.layout.BubbleText
import mihonai.translation.layout.VerticalText
import mihonai.translation.ocr.OcrModel
import mihonai.translation.ocr.Pixels
import mihonai.translation.ocr.Tensor
import mihonai.translation.vision.BackgroundRepair
import mihonai.translation.vision.BubbleDetector
import mihonai.translation.vision.BubbleShape
import org.junit.jupiter.api.Test
import kotlin.math.roundToInt

class BubbleTest {

    private val white = 0xFFFFFFFF.toInt()
    private val black = 0xFF000000.toInt()

    /** 白底上一個黑框的橢圓，中心 (150, 200)、半徑 100×150。[open]：下面沒有封口。 */
    private fun ellipse(open: Boolean = false) = Pixels(
        300,
        400,
        IntArray(300 * 400) {
            val x = (it % 300 - 150) / 100f
            val y = (it / 300 - 200) / 150f
            val outline = x * x + y * y in 0.94f..1f && !(open && y > 0.8f)
            if (outline) black else white
        },
    )
    private val text = Box(120, 130, 180, 270)

    @Test
    fun `the shape follows the outline of the bubble`() {
        val shape = BubbleShape.find(ellipse(), text, white, Box(50, 50, 250, 350), emptyList()).shouldNotBeNull()

        shape.centerX.toInt().shouldBeInRange(148..152)
        shape.centerY.toInt().shouldBeInRange(197..203)
        shape.contains(Box(100, 120, 200, 280)) shouldBe true
        // 外框的角落在橢圓外面
        shape.contains(Box(60, 60, 100, 100)) shouldBe false
    }

    @Test
    fun `an open bubble does not leak past the detected box`() {
        val shape = BubbleShape.find(ellipse(open = true), text, white, Box(50, 50, 250, 350), emptyList())
            .shouldNotBeNull()

        shape.bounds.bottom.shouldBeInRange(330..360)
        shape.contains(Box(0, 380, 20, 400)) shouldBe false
    }

    @Test
    fun `other text in the same bubble is left alone`() {
        val other = Box(120, 280, 180, 320)
        val shape = BubbleShape.find(ellipse(), text, white, Box(50, 50, 250, 350), listOf(other)).shouldNotBeNull()
        shape.contains(Box(130, 290, 170, 310)) shouldBe false
    }

    @Test
    fun `strokes missed next to the text are cleaned but the outline stays`() {
        val page = ellipse()
        fun spot(x: Int, y: Int) = (0..4).forEach { page.argb[(y + it) * 300 + x] = black }
        spot(115, 200)
        spot(80, 200) // 離原文遠的小圖案

        BubbleShape.find(page, text, white, Box(50, 50, 250, 350), emptyList())

        page.argb[202 * 300 + 115] shouldBe white
        page.argb[202 * 300 + 80] shouldBe black
        page.argb[200 * 300 + 51] shouldBe black
    }

    @Test
    fun `columns fit inside the outline and use more room than a rectangle would`() {
        val shape = BubbleShape.find(ellipse(), text, white, Box(50, 50, 250, 350), emptyList()).shouldNotBeNull()
        val cells = VerticalText.cells("你這傢伙到底在說什麼啊，我怎麼可能會知道那種事情！快點給我滾出去")

        val layout = BubbleText.fit(cells, shape, text, 8f, 60f).shouldNotBeNull()

        layout.columns.flatMap { it.cells } shouldContainExactly cells
        layout.columns.zipWithNext { a, b -> a.centerX shouldBeGreaterThan b.centerX }
        for (column in layout.columns) {
            shape.contains(
                Box(
                    (column.centerX - layout.size / 2).toInt(),
                    column.top.toInt(),
                    (column.centerX + layout.size / 2).toInt(),
                    (column.top + column.cells.size * layout.size * VerticalText.ADVANCE).toInt(),
                ),
            ) shouldBe true
        }
        // 只用原文的範圍（60×140）的話，字會小很多
        layout.size shouldBeGreaterThan BubbleText.fill(cells, text, 8f, 60f).size * 1.3f
    }

    @Test
    fun `short lines keep the original size and stay centred`() {
        val shape = BubbleShape.find(ellipse(), text, white, Box(50, 50, 250, 350), emptyList()).shouldNotBeNull()
        val layout = BubbleText.fit(VerticalText.cells("快逃！"), shape, text, 8f, 24f).shouldNotBeNull()

        layout.size shouldBe 24f
        layout.columns.single().centerX shouldBeLessThan 152f
    }

    @Test
    fun `detections are scaled back to the page and duplicates dropped`() {
        val model = object : OcrModel {
            override fun run(input: FloatArray, shape: IntArray): Tensor {
                shape.toList() shouldBe listOf(1, 3, 448, 448)
                // 白色的原圖是 255，補的地方是 114
                input[0].roundToInt() shouldBe 255
                input[447] shouldBe 114f
                return Tensor(
                    intArrayOf(1, 4, 8),
                    floatArrayOf(
                        100f, 100f, 40f, 80f, 0.9f, 0.9f, 0f, 0f,
                        102f, 101f, 40f, 80f, 0.9f, 0.7f, 0f, 0f,
                        100f, 100f, 20f, 40f, 0.9f, 0f, 0.9f, 0f,
                        200f, 300f, 20f, 40f, 0.3f, 0.9f, 0f, 0f,
                    ),
                )
            }

            override fun runArgmax(input: FloatArray, shape: IntArray) = error("unused")
            override fun close() = Unit
        }
        val page = Pixels(448, 896, IntArray(448 * 896) { white })

        val found = BubbleDetector(model).detect(page)

        found.bubbles shouldContainExactly listOf(Box(160, 120, 240, 280))
        found.texts shouldContainExactly listOf(Box(180, 160, 220, 240))
    }

    @Test
    fun `nearby spots are repaired together and smooth ones are skipped`() {
        val pieces = BackgroundRepair.pieces(
            listOf(Box(100, 100, 150, 300), Box(180, 120, 230, 320), Box(100, 1500, 150, 1700)),
            1200,
            1700,
        )
        pieces.size shouldBe 2
        pieces.first().width.shouldBeInRange(400..512)

        val smooth = Pixels(300, 300, IntArray(90_000) { white })
        val quad = listOf(100f, 100f, 200f, 100f, 200f, 200f, 100f, 200f)
        BackgroundRepair.repair(smooth, listOf(quad)) { _, _ -> error("unused") }.size shouldBe 0
    }
}
