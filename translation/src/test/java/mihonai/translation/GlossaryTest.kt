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

    @Test
    fun `clearing starts over and pages translated before it are counted again`() {
        val old = Glossary(listOf(Term("健太", "阿健")), mapOf("美咲" to 2, "忽略" to -9), translated = true)
        val cleared = old.cleared(now = 1_000)
        cleared.terms shouldContainExactly emptyList()
        cleared.seen.keys shouldContainExactly emptyList()
        // 忽略過的字也回得來
        cleared.copy(seen = mapOf("忽略" to 1)).suggestions shouldContainExactly listOf("忽略")
        // 翻過這部漫畫這件事不變：下次打開照樣先載入模型
        listOf(cleared.translated, cleared.relearns(999), cleared.relearns(1_000), old.relearns(0)) shouldContainExactly
            listOf(true, true, false, false)
    }

    @Test
    fun `names are only guessed for japanese but written terms work in any language`() {
        // 韓文、英文頁面上夾著的日文狀聲詞、稱呼不拿來當建議
        Glossary.names(listOf("待ってよ、健太くん！", "キャロット！"), SourceLanguage.KOREAN) shouldContainExactly emptyList()
        Glossary.names(listOf("WAIT, KENTA-KUN!"), SourceLanguage.ENGLISH) shouldContainExactly emptyList()

        val glossary = Glossary(listOf(Term("JOHN", "約翰"), Term("민수", "敏秀"), Term("健太", "阿健")))
        glossary.matching(listOf("WAIT, JOHN!", "민수야, 어디 가?")).map { it.target } shouldContainExactly
            listOf("約翰", "敏秀")
    }

    @Test
    fun `english names are not found inside other words`() {
        val glossary = Glossary(listOf(Term("ED", "艾德"), Term("ANNA", "安娜")))
        val page = listOf("HE WANTED A BANANA", "ANNA'S HERE")
        glossary.matching(page, SourceLanguage.ENGLISH).map { it.target } shouldContainExactly listOf("安娜")
        // 日文、韓文照字面找，和以前一樣
        glossary.matching(page).map { it.target } shouldContainExactly listOf("安娜", "艾德")
        glossary.matching(page, SourceLanguage.KOREAN).map { it.target } shouldContainExactly listOf("安娜", "艾德")
    }
}
