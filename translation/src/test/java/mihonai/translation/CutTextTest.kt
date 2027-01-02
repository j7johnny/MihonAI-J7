package mihonai.translation

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import mihonai.translation.layout.Box
import mihonai.translation.ocr.CutText
import mihonai.translation.ocr.OcrLine
import mihonai.translation.ocr.Pixels
import mihonai.translation.ocr.TextBlock
import mihonai.translation.ocr.TextBox
import org.junit.jupiter.api.Test

class CutTextTest {

    private val white = 0xFFFFFFFF.toInt()
    private val black = 0xFF000000.toInt()
    private val width = 200
    private val height = 300

    private fun image(color: (Int, Int) -> Int) =
        Pixels(width, height, IntArray(width * height) { color(it % width, it / width) })

    /** 直排的一欄字：x 90～109，每個字 20 像素高、隔 6 像素，從 [from] 排到 [to]（超出圖片的就是被切掉）。 */
    private fun isGlyph(x: Int, y: Int, from: Int, to: Int) = x in 90..109 && y in from until to && (y - from) % 26 < 20

    /** 偵測框比字大一圈，而且不會超出圖片。 */
    private fun column(from: Int, to: Int, bubble: Box? = null): TextBlock {
        val box = Box(86, from - 4, 114, to + 4).clip(width, height)
        val corners = TextBox(
            floatArrayOf(box.left.toFloat(), box.right.toFloat(), box.right.toFloat(), box.left.toFloat()),
            floatArrayOf(box.top.toFloat(), box.top.toFloat(), box.bottom.toFloat(), box.bottom.toFloat()),
            1f,
        )
        return TextBlock(listOf(OcrLine("字", corners, 1f, true)), bubble)
    }

    private fun CutText.Found.isEmpty() = top.isEmpty() && bottom.isEmpty()

    @Test
    fun `text running into the bottom edge is reported`() {
        // 最後一個字只看得到上面 8 列
        val page = image { x, y -> if (isGlyph(x, y, 110, 400) || isGlyph(x, y, 20, 66)) black else white }

        val found = CutText.find(page, listOf(column(20, 66), column(110, 400)))

        found.bottom shouldContainExactly listOf(Box(86, 106, 114, 300))
        found.top.shouldBeEmpty()
    }

    @Test
    fun `text running into the top edge is reported`() {
        val page = image { x, y -> if (isGlyph(x, y, -10, 120)) black else white }

        val found = CutText.find(page, listOf(column(-10, 120)))

        found.top shouldContainExactly listOf(Box(86, 0, 114, 124))
        found.bottom.shouldBeEmpty()
    }

    @Test
    fun `text close to the edge but not touching it is not`() {
        // 最後一個字在第 297 列結束，偵測框大一圈所以貼到邊緣
        val page = image { x, y -> if (isGlyph(x, y, 200, 298)) black else white }

        CutText.find(page, listOf(column(200, 298))).isEmpty() shouldBe true
    }

    @Test
    fun `a frame drawn along the edge is not mistaken for a stroke`() {
        // 旁白框的下邊剛好是圖片的最後兩列，字離它很近
        val page = image { x, y -> if (isGlyph(x, y, 200, 296) || y >= 298) black else white }
        val block = column(200, 296, bubble = Box(60, 180, 140, 300))

        CutText.find(page, listOf(block)).isEmpty() shouldBe true
    }

    @Test
    fun `a panel border running off the page next to the text is not a stroke`() {
        // 一般漫畫：格線在偵測框裡、字的旁邊，一路畫到頁緣
        val page = image { x, y -> if (isGlyph(x, y, 200, 296) || x in 111..112) black else white }

        CutText.find(page, listOf(column(200, 296))).isEmpty() shouldBe true
    }

    @Test
    fun `a scan shadow along part of the edge is not a stroke`() {
        // 掃描的黑邊只蓋到頁緣的左半邊，從旁邊伸進這一行的範圍
        val page = image { x, y -> if (isGlyph(x, y, 200, 296) || (y >= 297 && x < 100)) black else white }

        CutText.find(page, listOf(column(200, 296))).isEmpty() shouldBe true
    }

    @Test
    fun `a bubble open at the edge marks text that ends between two characters`() {
        // 字是完整的（切在兩個字中間），但對話框到邊緣都沒有封口：下一張圖可能還有後半句
        val open = image { x, y -> if (isGlyph(x, y, 200, 295) || x == 60 || x == 140) black else white }
        val bubble = Box(60, 150, 140, 300)
        val block = column(200, 295, bubble)

        CutText.find(open, listOf(block)).bottom shouldContainExactly listOf(block.box)

        // 中間有框線擋著：對話框在這張圖裡就結束了
        val closed = image { x, y -> if (isGlyph(x, y, 200, 286) || x == 60 || x == 140 || y == 295) black else white }
        CutText.find(closed, listOf(column(200, 286, bubble))).isEmpty() shouldBe true

        // 離邊緣還有一段距離：只是對話框下面的空白被切掉
        val roomy = image { x, y -> if (isGlyph(x, y, 150, 228) || x == 60 || x == 140) black else white }
        CutText.find(roomy, listOf(column(150, 228, bubble))).isEmpty() shouldBe true
    }

    /** 橫排的一行字：x 64～135，一筆一筆直的，從第 [top] 列起 20 列高（超出圖片的就是被切掉）。 */
    private fun isWord(x: Int, y: Int, top: Int) = x in 64..135 && (x - 64) % 8 < 3 && y in top until top + 20

    /** 幾行偵測到的橫排字合成的一塊。 */
    private fun rows(vararg tops: Int) = TextBlock(
        tops.map { top ->
            val box = TextBox(
                floatArrayOf(60f, 140f, 140f, 60f),
                floatArrayOf(top - 4f, top - 4f, top + 24f, top + 24f),
                1f,
            )
            OcrLine("字", box, 1f, false)
        },
    )

    @Test
    fun `a line cut in half below complete lines marks the block`() {
        // 第三行只看得到上面 12 列，矮到偵測不到：前兩行看起來是完整的一句
        val page = image { x, y -> if (isWord(x, y, 234) || isWord(x, y, 260) || isWord(x, y, 288)) black else white }
        val block = rows(234, 260)

        CutText.find(page, listOf(block)).bottom shouldContainExactly listOf(block.box)

        // 上緣也一樣：第一行只剩下面 12 列
        val below = image { x, y -> if (isWord(x, y, -8) || isWord(x, y, 18) || isWord(x, y, 44)) black else white }
        val rest = rows(18, 44)
        CutText.find(below, listOf(rest)).top shouldContainExactly listOf(rest.box)

        // 隔了一整行以上的空白：下面那些筆畫不是這句話的下一行
        val far = image { x, y -> if (isWord(x, y, 200) || isWord(x, y, 226) || isWord(x, y, 288)) black else white }
        CutText.find(far, listOf(rows(200, 226))).isEmpty() shouldBe true
    }

    @Test
    fun `the outline of a bubble crossing the edge is not a cut line`() {
        // 對話框的下半被切掉，框線在字的下面穿過邊緣兩次
        val page = image { x, y ->
            if (isWord(x, y, 234) || isWord(x, y, 260) || (y >= 286 && (x in 70..72 || x in 128..130))) black else white
        }

        CutText.find(page, listOf(rows(234, 260))).isEmpty() shouldBe true
    }

    @Test
    fun `artwork below a bubble that closes on this page is not a cut line`() {
        // 對話框在第 288 列封口，再下面是圖畫的線條，一路畫到邊緣
        val page = image { x, y ->
            if (isWord(x, y, 234) || isWord(x, y, 260) || y == 288 || (y >= 292 && x % 6 < 2)) black else white
        }

        CutText.find(page, listOf(rows(234, 260))).isEmpty() shouldBe true
    }

    @Test
    fun `complete text in a bubble clipped by the page edge looks the same and is only marked`() {
        // 一般漫畫也有這種：對話框被頁緣切掉、字貼著頁緣。這裡分不出來，所以只是記下來；
        // 這一頁照樣翻（見 SeamTest：和隔壁那一頁對不起來就不會接）
        val page = image { x, y -> if (isGlyph(x, y, 6, 110) || x == 60 || x == 140) black else white }
        val block = column(6, 110, bubble = Box(60, 0, 140, 160))

        CutText.find(page, listOf(block)).top shouldContainExactly listOf(block.box)
    }

    @Test
    fun `text drawn over artwork is not examined`() {
        // 背景是一格一格的圖畫，分不出邊緣的點是不是筆畫
        val page = image { x, y -> if (isGlyph(x, y, 110, 400) || (x / 7 + y / 5) % 2 == 0) black else white }

        CutText.find(page, listOf(column(110, 400))).isEmpty() shouldBe true
    }

    @Test
    fun `an ordinary page has nothing cut`() {
        val page = image { x, y -> if (isGlyph(x, y, 40, 118) || isGlyph(x, y, 180, 258)) black else white }
        val blocks = listOf(column(40, 118), column(180, 258, bubble = Box(60, 160, 140, 280)))

        CutText.find(page, blocks).isEmpty() shouldBe true
    }

    @Test
    fun `a saved page is what it was before plus the cut text`() {
        val json = Json { ignoreUnknownKeys = true }
        val box = Box(86, 106, 114, 300)
        val block = TranslatedBlock("原文", "譯文", box, true, listOf(listOf(86f, 106f, 114f, 106f, 114f, 300f, 86f, 300f)))
        val before = PageTranslation(800, 1200, listOf(block))
        val saved = json.encodeToString(PageTranslation.serializer(), before)

        // 沒有被切到的字：存下來的內容和以前一模一樣，以前存的也照樣讀得回來
        saved.contains("cut") shouldBe false
        json.decodeFromString<PageTranslation>(saved) shouldBe before

        // 有的話：被切到的那一塊還在 blocks 裡，只是多記了它是哪一塊
        val now = before.copy(cutBottom = listOf(box))
        json.encodeToString(PageTranslation.serializer(), now) shouldBe
            saved.dropLast(1) + ",\"cutBottom\":[{\"left\":86,\"top\":106,\"right\":114,\"bottom\":300}]}"
        json.decodeFromString<PageTranslation>(json.encodeToString(PageTranslation.serializer(), now)) shouldBe now
    }
}
