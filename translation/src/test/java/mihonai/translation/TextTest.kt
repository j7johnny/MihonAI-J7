package mihonai.translation

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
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
    }
}
