package mihonai.translation

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import mihonai.translation.layout.Box
import mihonai.translation.layout.LooseLine
import mihonai.translation.layout.TextLayout
import mihonai.translation.layout.VerticalText
import mihonai.translation.text.OpenCC
import mihonai.translation.text.TaiwanTerms
import org.junit.jupiter.api.Test
import java.io.File

class TextTest {

    @Test
    fun `simplified output becomes taiwanese traditional chinese`() {
        val converter = OpenCC { File("src/main/assets/opencc/$it").inputStream() }
        fun convert(text: String) = TaiwanTerms.toTaiwan(converter.s2twp(text))

        convert("你这话是认真的吗？") shouldBe "你這話是認真的嗎？"
        convert("去便利店买软件") shouldBe "去便利商店買軟體"
        convert("头发发现后面") shouldBe "頭髮發現後面"
    }

    @Test
    fun `punctuation turns vertical and short numbers share a cell`() {
        VerticalText.cells("「走，12點。」…") shouldContainExactly
            listOf("﹁", "走", "︐", "12", "點", "︒", "﹂", "︙")
    }

    @Test
    fun `page numbers and stray marks are not translated`() {
        TranslationEngine.isWorthTranslating("12") shouldBe false
        TranslationEngine.isWorthTranslating("！？") shouldBe false
        TranslationEngine.isWorthTranslating("ッ") shouldBe false
        TranslationEngine.isWorthTranslating("嘘") shouldBe true
        TranslationEngine.isWorthTranslating("はい") shouldBe true
        // 韓文一個音節就可以是一句話；日文頁面上的照舊不翻
        TranslationEngine.isWorthTranslating("왜?", SourceLanguage.KOREAN) shouldBe true
        TranslationEngine.isWorthTranslating("ㅋ", SourceLanguage.KOREAN) shouldBe false
        TranslationEngine.isWorthTranslating("왜?") shouldBe false
        TranslationEngine.isWorthTranslating("A", SourceLanguage.ENGLISH) shouldBe false
        TranslationEngine.isWorthTranslating("NO!", SourceLanguage.ENGLISH) shouldBe true
    }

    @Test
    fun `vertical columns are balanced and never start with closing punctuation`() {
        fun columns(text: String, width: Float, height: Float): List<String> {
            val cells = VerticalText.cells(text)
            val grid = VerticalText.fit(cells, width, height, 10f, 10f)
            return cells.zip(VerticalText.positions(cells, grid.rows))
                .groupBy({ it.second.first }, { it.first })
                .values.map { it.joinToString("") }
        }

        columns("她昨天沒來學校", 30f, 64f) shouldContainExactly listOf("她昨天沒", "來學校")
        columns("我是說真的！走吧", 30f, 64f) shouldContainExactly listOf("我是說真", "的︕走吧")
        columns("你不知道嗎？", 30f, 42f) shouldContainExactly listOf("你不知", "道嗎︖")
        columns("快點走吧！對", 30f, 54f) shouldContainExactly listOf("快點走", "吧︕對")
    }

    @Test
    fun `short lines in the same horizontal bubble are one sentence`() {
        fun line(text: String, top: Int, width: Int) =
            LooseLine(text, Box(300 - width / 2, top, 300 + width / 2, top + 34), vertical = false, size = 34)

        val groups = TextLayout.arrangeLoose(
            listOf(
                line("明日の朝九時に", 100, 240),
                line("駅前で待ってるから、", 146, 340),
                line("絶対に遅れるなよ！", 192, 300),
                line("別の吹き出し", 400, 200),
            ),
        )

        groups.map { it.lines.size } shouldContainExactly listOf(3, 1)
    }
}
