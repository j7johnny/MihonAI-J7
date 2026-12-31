package mihonai.translation

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldStartWith
import mihonai.translation.layout.Box
import mihonai.translation.ocr.CutText
import mihonai.translation.ocr.LineReader
import mihonai.translation.ocr.OcrLine
import mihonai.translation.ocr.PageReader
import mihonai.translation.ocr.Pixels
import mihonai.translation.ocr.TextBlock
import mihonai.translation.ocr.TextBox
import mihonai.translation.render.PageEraser
import mihonai.translation.render.Seam
import mihonai.translation.vision.Patch
import org.junit.jupiter.api.Test

class SeamTest {

    private val white = 0xFFFFFFFF.toInt()
    private val black = 0xFF000000.toInt()
    private val red = 0xFFFF0000.toInt()
    private val blue = 0xFF0000FF.toInt()

    private fun image(width: Int, height: Int, color: (Int, Int) -> Int) =
        Pixels(width, height, IntArray(width * height) { color(it % width, it / width) })

    private fun Pixels.at(x: Int, y: Int) = argb[y * width + x]

    private fun Pixels.has(color: Int) = argb.any { it == color }

    private fun quad(box: Box) =
        listOf(box.left, box.top, box.right, box.top, box.right, box.bottom, box.left, box.bottom).map { it.toFloat() }

    private fun line(text: String, box: Box): OcrLine {
        val corners = quad(box)
        return OcrLine(
            text,
            TextBox(
                FloatArray(4) {
                    corners[it * 2]
                },
                FloatArray(4) { corners[it * 2 + 1] },
                1f,
            ),
            1f,
            true,
        )
    }

    /** 翻好的一塊，每個 box 是一行。 */
    private fun translated(vararg lines: Box) = TranslatedBlock(
        "原文",
        "譯文",
        Box(lines.minOf { it.left }, lines.minOf { it.top }, lines.maxOf { it.right }, lines.maxOf { it.bottom }),
        true,
        lines.map(::quad),
    )

    private fun translated(block: TextBlock) = TranslatedBlock(block.text, "譯文", block.box, true, block.corners)

    @Test
    fun `the band covers the cut text with some room and stops at a limit`() {
        val cut = Seam.Edge(800, 2000, listOf(Box(300, 1900, 400, 2000)), emptyList())
        val nothing = Seam.Edge(800, 3000, emptyList(), emptyList())

        Seam.isOpen(cut, nothing) shouldBe true
        Seam.isOpen(nothing, nothing) shouldBe false
        Seam.isOpen(cut, Seam.Edge(790, 3000, emptyList(), emptyList())) shouldBe false

        // 字佔 100 列，再多留寬度的六分之一；另一邊沒讀到字也取一樣多
        Seam.rows(cut, nothing) shouldBe (233 to 233)
        // 很矮的圖整張都要
        Seam.rows(cut, Seam.Edge(800, 90, emptyList(), emptyList())) shouldBe (233 to 90)
        // 最多到寬度的 1.5 倍
        val long = Seam.Edge(800, 3000, listOf(Box(300, 0, 400, 2500)), emptyList())
        Seam.rows(cut, long) shouldBe (1200 to 1200)
    }

    @Test
    fun `the band is the bottom of one image on top of the start of the next`() {
        val upper = image(30, 50) { x, y -> x + y * 100 }
        val lower = image(30, 40) { x, y -> -(x + y * 100) - 1 }

        val band = Seam.join(upper.rows(50 - 20, 50), lower.rows(0, 15))

        band.above shouldBe 20
        band.pixels.height shouldBe 35
        band.pixels.at(7, 0) shouldBe upper.at(7, 30)
        band.pixels.at(7, 19) shouldBe upper.at(7, 49)
        band.pixels.at(7, 20) shouldBe lower.at(7, 0)
        band.pixels.at(7, 34) shouldBe lower.at(7, 14)
    }

    @Test
    fun `only the text cut by the seam is taken from the band`() {
        // 上一張圖 500 列、取最下面 100 列；下一張圖取最上面 100 列
        val upper = Seam.Edge(200, 500, listOf(Box(80, 460, 120, 500)), listOf(Box(10, 420, 50, 480)))
        val lower = Seam.Edge(200, 900, listOf(Box(80, 0, 120, 60)), listOf(Box(150, 20, 190, 90)))
        val across = line("被切開的", Box(80, 60, 120, 160))
        val left = line("上一張自己翻的", Box(10, 20, 50, 80))
        val right = line("下一張自己翻的", Box(150, 120, 190, 190))
        val blocks = listOf(TextBlock(listOf(left)), TextBlock(listOf(across)), TextBlock(listOf(right)))

        Seam.select(blocks, upper, lower, 100).map { it.text } shouldContainExactly listOf("被切開的")
        // 分段時把完整的一行和被切開的一行併成一塊：只拿掉完整的那一行
        Seam.select(listOf(TextBlock(listOf(across, right))), upper, lower, 100).map { it.text } shouldContainExactly
            listOf("被切開的")
    }

    @Test
    fun `what was drawn on the band is split at the seam and pasted onto each image`() {
        val before = image(100, 40) { x, y -> 0xFF000000.toInt() or (x + y) }
        val after = Pixels(100, 40, before.argb.copyOf())
        // 一塊跨過接縫（第 25 列），一塊只在下面，離得很遠
        for (y in 20 until 30) for (x in 10 until 20) after.argb[y * 100 + x] = red
        for (y in 30 until 35) for (x in 70 until 80) after.argb[y * 100 + x] = red

        val (upper, lower) = Seam.strips(before, after, above = 25, upperHeight = 200)

        fun area(patch: Patch) = Box(
            patch.left,
            patch.top,
            patch.left + patch.pixels.width,
            patch.top + patch.pixels.height,
        )
        upper.map(::area) shouldContainExactly listOf(Box(10, 195, 20, 200))
        lower.map(::area) shouldContainExactly listOf(Box(10, 0, 20, 5), Box(70, 5, 80, 10))

        // 貼回去之後，兩張圖靠接縫的地方就是畫好的那一帶
        val first = image(100, 200) { x, y -> if (y >= 175) before.at(x, y - 175) else white }
        val second = image(100, 60) { x, y -> if (y < 15) before.at(x, y + 25) else white }
        Seam.paste(first, upper)
        Seam.paste(second, lower)
        for (y in 0 until 40) {
            for (x in 0 until 100) {
                (if (y < 25) first.at(x, y + 175) else second.at(x, y - 25)) shouldBe after.at(x, y)
            }
        }
        first.at(15, 100) shouldBe white
    }

    @Test
    fun `the key of a seam depends on both images and their order`() {
        val a = "aaaa-model-v1"
        val b = "bbbb-model-v1"

        Seam.key(a, b) shouldBe Seam.key(a, b)
        Seam.key(a, b) shouldNotBe Seam.key(b, a)
        Seam.key(a, b) shouldNotBe Seam.key(a, "cccc-model-v1")
        // 不會和某一頁自己的結果撞在一起
        Seam.key(a, b) shouldStartWith "seam-"
    }

    /** 一長條：兩條直線當對話框的左右邊，中間直排八個字（每個 20 列高、隔 6 列），第四個字在第 300 列被切開。 */
    private fun strip(x: Int, y: Int) = when {
        x == 60 || x == 140 -> black
        x in 90..109 && y in 210 until 412 && (y - 210) % 26 < 20 -> black
        else -> white
    }

    private val upper get() = image(200, 300) { x, y -> strip(x, y) }
    private val lower get() = image(200, 300) { x, y -> strip(x, y + 300) }

    /** 假的文字辨識：那一欄有筆畫的地方是一行字，每 20 列算一個字。只看得到半個字時就會讀錯。 */
    private val reader = PageReader(
        LineReader { image ->
            val rows = (0 until image.height).filter { y -> (90..109).any { x -> image.at(x, y) == black } }
            if (rows.isEmpty()) return@LineReader emptyList()
            val box = Box(86, rows.first() - 4, 114, rows.last() + 5).clip(image.width, image.height)
            listOf(line("字".repeat((rows.size + 10) / 20), box))
        },
    )

    /** 一張圖自己翻的結果，和以前一樣每一塊都翻，另外記下哪幾塊被切到。 */
    private fun page(image: Pixels): PageTranslation {
        val blocks = reader.read(image)
        val cut = CutText.find(image, blocks)
        val translated = blocks.map { translated(it) }
        return PageTranslation(image.width, image.height, translated, cutTop = cut.top, cutBottom = cut.bottom)
    }

    private fun band(first: Pixels, above: PageTranslation, second: Pixels, below: PageTranslation): Seam.Band {
        val (rowsAbove, rowsBelow) = Seam.rows(Seam.Edge.bottom(above), Seam.Edge.top(below))
        return Seam.join(first.rows(first.height - rowsAbove, first.height), second.rows(0, rowsBelow))
    }

    /** 畫一頁（譯文用藍色代替）：先貼接縫上的，再畫這一頁自己還要畫的。沒有接縫的檔案是 null。 */
    private fun draw(image: Pixels, page: PageTranslation, top: List<Patch>?, bottom: List<Patch>?) {
        Seam.paste(image, top.orEmpty() + bottom.orEmpty())
        for (block in Seam.own(page, top != null, bottom != null)) {
            PageEraser.paint(image, block.lines, white)
            for (y in block.box.top + 10 until block.box.bottom - 10) image.argb[y * image.width + 100] = blue
        }
    }

    @Test
    fun `two halves of one strip line up and two unrelated pages do not`() {
        val above = page(upper)
        val below = page(lower)
        Seam.continues(band(upper, above, lower, below)) shouldBe true

        // 一般漫畫相鄰的兩頁：上一頁最下面、下一頁最上面都有被頁緣切到的字，但位置各不相干
        val other = image(200, 300) { x, y -> if (x in 30..49 && y < 90 && (y + 6) % 26 < 20) black else white }
        Seam.continues(Seam.join(upper.rows(200, 300), other.rows(0, 100))) shouldBe false
        // 只有空白對空白，沒有東西可以證明
        val blank = image(200, 100) { _, _ -> white }
        Seam.continues(Seam.join(blank, blank)) shouldBe false
    }

    @Test
    fun `a sentence cut in two images is replaced on both by one translation`() {
        val first = upper
        val second = lower
        // 各自讀：都只看到半句，但和以前一樣照翻，只是記下被切到
        val above = page(first)
        val below = page(second)
        above.blocks.single().box shouldBe above.cutBottom.single()
        below.blocks.single().box shouldBe below.cutTop.single()

        // 接起來讀：完整的一句，只有一塊
        val band = band(first, above, second, below)
        val block = Seam.select(reader.read(band.pixels), Seam.Edge.bottom(above), Seam.Edge.top(below), band.above)
            .single()
        block.text shouldBe "字".repeat(8)
        val seam = listOf(translated(block))
        Seam.replaces(seam, above, below, band.above) shouldBe true

        // 抹掉原文、畫上譯文（這裡用一條跨過接縫的紅色代替），再切開貼回兩張圖
        val drawn = Pixels(band.pixels.width, band.pixels.height, band.pixels.argb.copyOf())
        PageEraser.paint(drawn, block.corners, white)
        for (y in band.above - 60 until band.above + 60) for (x in 95 until 105) drawn.argb[y * 200 + x] = red
        val (forUpper, forLower) = Seam.strips(band.pixels, drawn, band.above, 300)
        draw(first, above, top = null, bottom = forUpper)
        draw(second, below, top = forLower, bottom = null)

        for (image in listOf(first, second)) {
            // 原文兩張圖上都抹掉了，對話框的邊還在；各自翻的那半句沒有再畫上去
            (0 until 300).none { y -> (90..109).any { x -> image.at(x, y) == black } } shouldBe true
            (0 until 300).all { y -> image.at(60, y) == black && image.at(140, y) == black } shouldBe true
            image.has(blue) shouldBe false
        }
        // 譯文一半在上一張的最下面，一半在下一張的最上面
        (240 until 300).all { y -> first.at(100, y) == red } shouldBe true
        (0 until 60).all { y -> second.at(100, y) == red } shouldBe true
        first.at(100, 239) shouldBe white
        second.at(100, 60) shouldBe white
    }

    @Test
    fun `without a seam both halves are drawn in place as before`() {
        val first = upper
        val second = lower
        draw(first, page(first), null, null)
        draw(second, page(second), null, null)

        for (image in listOf(first, second)) {
            (0 until 300).none { y -> (90..109).any { x -> image.at(x, y) == black } } shouldBe true
            image.has(blue) shouldBe true
        }
    }

    @Test
    fun `a neighbour saved before cut text was recorded keeps both pages as they are`() {
        // 上一張是舊的結果：它翻了自己那半句，但沒有記下被切到
        val above = page(upper).copy(cutBottom = emptyList())
        val below = page(lower)
        val band = band(upper, above, lower, below)

        // 接起來讀到的那一句和上一張自己翻的重疊：不接，不然上一張會畫兩次
        Seam.select(reader.read(band.pixels), Seam.Edge.bottom(above), Seam.Edge.top(below), band.above).shouldBeEmpty()

        // 兩張圖都照自己的畫，下一張的半句沒有因此不見
        Seam.own(above, top = false, bottom = false) shouldBe above.blocks
        Seam.own(below, top = false, bottom = false) shouldBe below.blocks
    }

    @Test
    fun `the seam is not used when it would leave a line of a page untouched`() {
        // 下一張自己翻的那一塊有兩行（上面那行被切到）；接縫上只翻出下面那一行
        val cut = translated(Box(80, 0, 120, 40), Box(80, 50, 120, 150))
        val below = PageTranslation(200, 400, listOf(cut), cutTop = listOf(cut.box))
        val above = PageTranslation(200, 400, emptyList())
        val second = translated(Box(80, 150, 120, 250))
        val both = translated(Box(80, 60, 120, 140), Box(80, 150, 120, 250))

        Seam.replaces(listOf(second), above, below, 100) shouldBe false
        Seam.replaces(listOf(both), above, below, 100) shouldBe true
        Seam.replaces(emptyList(), above, below, 100) shouldBe false

        // 另一個對話框的半句（上一張自己翻的）沒被蓋到：整個接縫都不換，兩張圖維持各翻各的
        val elsewhere = translated(Box(10, 340, 50, 400))
        val busy = PageTranslation(200, 400, listOf(elsewhere), cutBottom = listOf(elsewhere.box))
        Seam.replaces(listOf(both), busy, below, 100) shouldBe false
    }

    @Test
    fun `only the halves a seam replaced are skipped when a page is drawn`() {
        val top = translated(Box(80, 0, 120, 60))
        val middle = translated(Box(80, 150, 120, 250))
        val bottom = translated(Box(80, 340, 120, 400))
        val blocks = listOf(top, middle, bottom)
        val page = PageTranslation(200, 400, blocks, cutTop = listOf(top.box), cutBottom = listOf(bottom.box))

        Seam.own(page, top = false, bottom = false) shouldContainExactly listOf(top, middle, bottom)
        Seam.own(page, top = true, bottom = false) shouldContainExactly listOf(middle, bottom)
        Seam.own(page, top = true, bottom = true) shouldContainExactly listOf(middle)
    }
}
