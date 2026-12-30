package mihonai.translation

import io.kotest.matchers.collections.shouldContainExactly
import mihonai.translation.llm.Term
import org.junit.jupiter.api.Test

class GlossaryTest {

    @Test
    fun `only names on the page are used, longest first`() {
        val glossary = Glossary(listOf(Term("美咲", "美咲"), Term("美咲子", "小咲"), Term("健太", "阿健")))
        glossary.matching(listOf("美咲子、待って")).map { it.target } shouldContainExactly listOf("小咲", "美咲")
    }

    @Test
    fun `names are suggested from how people are addressed`() {
        Glossary.names(listOf("待ってよ、健太くん！", "ルーシーさんはどこ", "皆さん、こんにちは")) shouldContainExactly
            listOf("健太", "ルーシー")
        Glossary.names(listOf("キャロット！コンテストに", "ドドドド！", "巨大ゴージャスゾンビカナリアさん")) shouldContainExactly
            listOf("キャロット", "ゴージャスゾンビカナリア")
        Glossary(listOf(Term("健太", "阿健")), mapOf("健太" to 5, "美咲" to 2, "忽略" to -9))
            .suggestions shouldContainExactly listOf("美咲")
    }
}
