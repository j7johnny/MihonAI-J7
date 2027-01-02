package mihonai.translation

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import mihonai.translation.layout.Box
import mihonai.translation.ocr.OcrLine
import mihonai.translation.ocr.PageReader
import mihonai.translation.ocr.TextBlock
import mihonai.translation.ocr.TextBox
import mihonai.translation.vision.Bubbles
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

        PageReader.removeDuplicates(listOf(again, whole, other)) { it }.toSet() shouldBe setOf(whole, other)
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

    @Test
    fun `wrapped korean and english lines are joined the way each language is written`() {
        val a = box(0, 0, 100, 20)
        val b = box(0, 20, 100, 40)
        val c = box(0, 40, 100, 60)
        fun block(vararg lines: String) =
            TextBlock(lines.zip(listOf(a, b, c)) { text, box -> OcrLine(text, box, 1f, false) })

        // 韓文用空格分詞，換行的地方要補空格；當成日文讀的時候照舊直接相連
        val korean = block("어디", "가는", "거야?")
        korean.text(SourceLanguage.KOREAN) shouldBe "어디 가는 거야?"
        korean.text shouldBe "어디가는거야?"

        block("WELL…", "I GUESS").text(SourceLanguage.ENGLISH) shouldBe "WELL… I GUESS"
        // 行尾是連字號：不補空格，連字號留著。斷開的字、口吃、被打斷的話都不會黏錯
        val broken = block("THAT'S WON-", "DERFUL NEWS, IS-", "N'T IT?")
        broken.text(SourceLanguage.ENGLISH) shouldBe "THAT'S WON-DERFUL NEWS, IS-N'T IT?"
        broken.text shouldBe "THAT'S WON- DERFUL NEWS, IS- N'T IT?"
        block("NO WAY-", "HE'S ALIVE").text(SourceLanguage.ENGLISH) shouldBe "NO WAY-HE'S ALIVE"
        block("B-", "BUT WHY?").text(SourceLanguage.ENGLISH) shouldBe "B-BUT WHY?"
        block("WAIT--", "WHAT?").text(SourceLanguage.ENGLISH) shouldBe "WAIT--WHAT?"
        block("MY MOTHER-IN-", "LAW").text(SourceLanguage.ENGLISH) shouldBe "MY MOTHER-IN-LAW"
        block("SELF-", "DEFENSE", "-").text(SourceLanguage.ENGLISH) shouldBe "SELF-DEFENSE -"
        block("-", "WHAT?").text(SourceLanguage.ENGLISH) shouldBe "-WHAT?"
        // 連字號在行首不算
        block("WELL", "-KNOWN").text(SourceLanguage.ENGLISH) shouldBe "WELL -KNOWN"
        // 韓文的連字號不是斷字
        block("그-", "그게").text(SourceLanguage.KOREAN) shouldBe "그- 그게"
    }

    @Test
    fun `text is grouped by the bubble it is in`() {
        fun column(text: String, left: Int, top: Int = 100, bottom: Int = 300) =
            OcrLine(text, box(left, top, left + 30, bottom), 1f, true)
        // 兩個靠得很近的對話框；右邊那個的兩段隔得比較遠
        val lines = listOf(column("右一", 300), column("右二", 230), column("左一", 190), column("左二", 155))
        val right = Box(215, 80, 345, 320)
        val left = Box(140, 80, 225, 320)

        val blocks = PageReader.group(lines, Bubbles(listOf(right, left), listOf(Box(225, 95, 335, 305))))

        blocks.associate { it.text to it.bubble } shouldBe mapOf("右一右二" to right, "左一左二" to left)
    }

    @Test
    fun `pieces of one horizontal line are read left to right`() {
        fun piece(text: String, left: Int, top: Int, right: Int) =
            OcrLine(text, box(left, top, right, top + 32), 1f, false)
        // 韓文、英文的一行常被偵測成幾段，上緣差一兩個像素（這是實際讀到的位置）
        val lines = listOf(
            piece("밤을", 283, 35, 346),
            piece("이것만", 75, 36, 165),
            piece("있으면", 151, 36, 235),
            piece("새서 최고의 포션을 만들", 74, 69, 348),
            piece("준비는 다 됐어", 126, 106, 294),
            piece("오늘", 237, 38, 298),
        )
        val bubble = Box(50, 16, 379, 157)

        val blocks = PageReader.group(lines, Bubbles(listOf(bubble), listOf(Box(70, 30, 352, 145))))

        blocks.single().text(SourceLanguage.KOREAN) shouldBe "이것만 있으면 오늘 밤을 새서 최고의 포션을 만들 준비는 다 됐어"
    }

    @Test
    fun `a single character outside any bubble needs the detector to agree`() {
        val stray = OcrLine("分", box(500, 500, 540, 540), 1f, false)
        val sound = OcrLine("轟", box(800, 500, 900, 600), 1f, false)
        val narration = OcrLine("その頃", box(100, 900, 140, 1050), 1f, true)

        PageReader.group(
            listOf(stray, sound, narration),
            Bubbles(emptyList(), emptyList(), listOf(Box(790, 490, 910, 610))),
        )
            .map { it.text }.toSet() shouldBe setOf("轟", "その頃")
    }

    @Test
    fun `lines cut by a tile edge are left to the neighbouring tile`() {
        val found = listOf(box(0, 0, 20, 100), box(0, 300, 20, 400))
        PageReader.shifted(found, { it }, 1000, 200, 700) { _, moved -> moved }.map { it.top } shouldBe listOf(500f)
    }
}
