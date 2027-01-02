package mihonai.translation

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import mihonai.translation.model.ModelCatalog
import mihonai.translation.npu.NpuPlan
import org.junit.jupiter.api.Test

class SourceLanguageTest {

    @Test
    fun `the language follows the source and anything unknown stays japanese`() {
        SourceLanguage.of("ko") shouldBe SourceLanguage.KOREAN
        SourceLanguage.of("en") shouldBe SourceLanguage.ENGLISH
        SourceLanguage.of("ja") shouldBe SourceLanguage.JAPANESE
        SourceLanguage.of("en-US") shouldBe SourceLanguage.ENGLISH
        SourceLanguage.of("KO") shouldBe SourceLanguage.KOREAN
        // 多國語言的擴充套件、本機檔案、沒有支援的語言：和只會翻日文的時候一樣
        for (code in listOf("all", "other", "zh", "zh-Hans", "es-419", "", null)) {
            SourceLanguage.of(code) shouldBe SourceLanguage.JAPANESE
        }
    }

    @Test
    fun `a page is only translated when it has the script of its language`() {
        SourceLanguage.JAPANESE.isIn("行くぞ") shouldBe true
        SourceLanguage.JAPANESE.isIn("ドドド") shouldBe true
        SourceLanguage.JAPANESE.isIn("我們走吧") shouldBe false
        SourceLanguage.KOREAN.isIn("어디 가?") shouldBe true
        SourceLanguage.KOREAN.isIn("ㅋㅋㅋ") shouldBe true
        SourceLanguage.KOREAN.isIn("我們走吧！OK") shouldBe false
        SourceLanguage.ENGLISH.isIn("Let's go") shouldBe true
        SourceLanguage.ENGLISH.isIn("我們走吧！12") shouldBe false
        SourceLanguage.ENGLISH.isIn("어디 가?") shouldBe false
    }

    @Test
    fun `only what looks like a sound effect is left untranslated`() {
        val japanese = SourceLanguage.JAPANESE
        for (sound in listOf("ドドドドド", "ガタッ", "シーン……", "ドガァァン", "ざわざわ", "ふふふ", "ぐっ", "じーっ", "ピピピピ！")) {
            japanese.isSoundEffect(sound) shouldBe true
        }
        // 拉長的狀聲詞再長也是狀聲詞：翻來覆去就那幾個假名，或片假名裡同一個假名連著三個以上
        for (sound in listOf(
            "ゴゴゴゴゴゴゴゴゴゴ",
            "ザワザワザワザワザワ",
            "ズガァァァァァァァァン",
            "うおおおおおおおおおお",
            "ぎゃあああああああああ！！",
            "ドドドドドドドドドォォォン",
        )) {
            japanese.isSoundEffect(sound) shouldBe true
        }
        // 片假名寫的話（外國人、機器人）沒有拉長，照常翻
        japanese.isSoundEffect("ワタシハニホンゴガワカリマセン") shouldBe false
        // 拉長尾音的一句話、重複幾次的一句話也照常翻
        for (speech in listOf(
            "そうなんですよねえええ",
            "たすけてえええええ",
            "やめてえええええええ",
            "ダレカタスケテェェェ！",
            "エドワードォォォォォ！！",
            "タスケテェェェェェ",
            "こわいこわいこわい",
            "コロスコロスコロス",
            "イイ、イイゾ、モットヤレ",
            "いたい、いたい、いたい！",
            "いたいいたいいたい",
        )) {
            japanese.isSoundEffect(speech) shouldBe false
        }
        // 畫在圖上的旁白和說明是話，要照常翻（實際被跳過的例子）
        for (speech in listOf(
            "身分は準男爵底辺・貧乏な名ばかり貴族だ",
            "最近上位の貴族にやりたかった司書の仕事を奪われもした……",
            "マジで！？",
            "おはよう",
            "ありがとうございました",
            "はい",
            "……",
            "第3話",
        )) {
            japanese.isSoundEffect(speech) shouldBe false
        }
        SourceLanguage.ENGLISH.isSoundEffect("RUMBLE") shouldBe true
        SourceLanguage.ENGLISH.isSoundEffect("THREE YEARS AGO") shouldBe false
        SourceLanguage.KOREAN.isSoundEffect("쿠구구구궁") shouldBe true
        SourceLanguage.KOREAN.isSoundEffect("잠깐만 기다려") shouldBe false
    }

    @Test
    fun `japanese pages keep the cache they already have`() {
        fun setup(
            model: String,
            ocr: String,
            language: SourceLanguage,
            reread: Boolean = false,
            plain: Boolean = false,
        ) =
            TranslationEngine.setup(model, ModelCatalog.ocr(ocr), reread, plain, language)

        // 加入其他語言之前的鑰匙，一個字都不能變：變了，升級後每一頁都要重翻
        setup("galtransl-v4-4b", "pp-ocrv6-manga", SourceLanguage.JAPANESE) shouldBe "galtransl-v4-4b-v1"
        setup("hy-mt3-1.8b", "pp-ocrv6-small", SourceLanguage.JAPANESE, plain = true) shouldBe
            "hy-mt3-1.8b-pp-ocrv6-small-plain-v1"
        setup("galtransl-v4-4b", "ml-kit", SourceLanguage.JAPANESE, reread = true) shouldBe
            "galtransl-v4-4b-ml-kit-reread-v1"
        setup("qwen3.5-4b", "ml-kit", SourceLanguage.JAPANESE, reread = true, plain = true) shouldBe
            "qwen3.5-4b-ml-kit-reread-plain-v1"

        // 同一組模型翻別的語言，接行和提示都不一樣，不能共用
        val keys = SourceLanguage.entries.map { setup("hy-mt3-1.8b", "pp-ocrv6-small", it) }
        keys shouldContainExactly listOf(
            "hy-mt3-1.8b-pp-ocrv6-small-v1",
            "hy-mt3-1.8b-pp-ocrv6-small-ko-v1",
            "hy-mt3-1.8b-pp-ocrv6-small-en-v1",
        )
    }

    @Test
    fun `a page another model already translated keeps that translation`() {
        val keys = listOf("now", "old", "older", "never")
        fun slot(saved: Map<String, Long>, unusable: Set<String> = emptySet()) =
            TranslationEngine.slot(keys, saved::get) { it !in unusable }

        // 現在的模型翻過就用現在的，不管別的有多新
        slot(mapOf("now" to 1, "old" to 9)) shouldBe "now"
        // 沒翻過：用別的模型最近翻的那一次
        slot(mapOf("old" to 5, "older" to 3)) shouldBe "old"
        slot(mapOf("old" to 3, "older" to 5)) shouldBe "older"
        // 那一次因為對照表改了用不上：再往前找，都不行就用現在的模型重翻
        slot(mapOf("old" to 5, "older" to 3), unusable = setOf("old")) shouldBe "older"
        slot(mapOf("old" to 5), unusable = setOf("old")) shouldBe "now"
        slot(emptyMap()) shouldBe "now"
    }

    @Test
    fun `a chapter can be translated again only where it shows another setup's pages`() {
        // 只有別的設定翻過：看到的是那一份，可以照現在的設定另外翻一份
        TranslationEngine.reuses("now", listOf("old")) shouldBe true
        TranslationEngine.reuses("now", listOf("old", "older")) shouldBe true
        // 現在的設定翻過了（舊的那份還留著也一樣），或根本沒翻過：沒有東西要重翻
        TranslationEngine.reuses("now", listOf("old", "now")) shouldBe false
        TranslationEngine.reuses("now", listOf("now")) shouldBe false
        TranslationEngine.reuses("now", emptyList()) shouldBe false
    }

    @Test
    fun `each language has its own models and never one that cannot handle it`() {
        // 日文的預設和以前一樣
        ModelCatalog.llm("").id shouldBe "galtransl-v4-4b"
        ModelCatalog.ocr("") shouldBe ModelCatalog.mangaOcr
        ModelCatalog.llm("sakura-14b-v2", SourceLanguage.JAPANESE).id shouldBe "sakura-14b-v2"
        ModelCatalog.ocr("ml-kit", SourceLanguage.JAPANESE) shouldBe ModelCatalog.mlKitOcr

        ModelCatalog.llm("", SourceLanguage.KOREAN).id shouldBe "hy-mt3-1.8b"
        ModelCatalog.llm("", SourceLanguage.ENGLISH).id shouldBe "hy-mt3-1.8b"
        ModelCatalog.ocr("", SourceLanguage.KOREAN) shouldBe ModelCatalog.koreanOcr
        ModelCatalog.ocr("", SourceLanguage.ENGLISH) shouldBe ModelCatalog.smallOcr
        ModelCatalog.koreanOcr.files.map { it.name } shouldContainExactly
            listOf("ppocrv5_mobile_det.onnx", "ppocrv5_korean_rec.onnx", "ppocrv5_korean_rec.yml")
        ModelCatalog.llm("plamo-3-translate-2b", SourceLanguage.KOREAN).id shouldBe "plamo-3-translate-2b"

        // 只會日翻中的模型、App 裡只有日文辨識器的 ML Kit、沒有韓文字的字表：選不到，存著也不會用
        ModelCatalog.llm("galtransl-v4-4b", SourceLanguage.ENGLISH).id shouldBe "hy-mt3-1.8b"
        ModelCatalog.ocr("ml-kit", SourceLanguage.KOREAN) shouldBe ModelCatalog.koreanOcr
        ModelCatalog.ocr("ml-kit", SourceLanguage.ENGLISH) shouldBe ModelCatalog.smallOcr
        ModelCatalog.ocr("pp-ocrv6-manga", SourceLanguage.KOREAN) shouldBe ModelCatalog.koreanOcr
        ModelCatalog.ocr("pp-ocrv5-korean", SourceLanguage.JAPANESE) shouldBe ModelCatalog.mangaOcr
        for (language in listOf(SourceLanguage.KOREAN, SourceLanguage.ENGLISH)) {
            val offered = ModelCatalog.llms.filter { it.supports(language) }.map { it.id }
            offered.size shouldBe ModelCatalog.llms.size - 5
            val japaneseOnly = listOf(
                "galtransl-v4-4b",
                "galtransl-v4-4b-j7",
                "galtransl-7b-v3.7",
                "sakura-14b-v2",
                "sakura-14b-v2-npu",
            )
            for (each in japaneseOnly) {
                offered shouldNotContain each
            }
        }
        ModelCatalog.ocrs.filter { it.supports(SourceLanguage.KOREAN) } shouldContainExactly
            listOf(ModelCatalog.koreanOcr)
        ModelCatalog.ocrs.filter { it.supports(SourceLanguage.JAPANESE) } shouldNotContain ModelCatalog.koreanOcr
    }

    @Test
    fun `a language that was never configured follows the japanese choice when that can handle it`() {
        fun llm(id: String?, language: SourceLanguage, japanese: String) =
            ModelCatalog.llm(id, language, ModelCatalog.llm(japanese)).id
        fun ocr(id: String?, language: SourceLanguage, japanese: String) =
            ModelCatalog.ocr(id, language, ModelCatalog.ocr(japanese)).id

        // 升級前就用 Hy-MT3＋PP-OCRv6 Manga 看英文漫畫的人：英文繼續用同一組，不用重新下載
        llm(null, SourceLanguage.ENGLISH, "hy-mt3-1.8b") shouldBe "hy-mt3-1.8b"
        llm(null, SourceLanguage.KOREAN, "qwen3.5-4b") shouldBe "qwen3.5-4b"
        ocr(null, SourceLanguage.ENGLISH, "pp-ocrv6-manga") shouldBe "pp-ocrv6-manga"
        // 日文選的不會這個語言：用這個語言的預設
        llm(null, SourceLanguage.ENGLISH, "galtransl-v4-4b") shouldBe "hy-mt3-1.8b"
        llm(null, SourceLanguage.KOREAN, "sakura-14b-v2") shouldBe "hy-mt3-1.8b"
        ocr(null, SourceLanguage.KOREAN, "pp-ocrv6-manga") shouldBe "pp-ocrv5-korean"
        ocr(null, SourceLanguage.ENGLISH, "ml-kit") shouldBe "pp-ocrv6-small"
        // 選過就照選的，和日文無關
        llm("plamo-3-translate-2b", SourceLanguage.ENGLISH, "hy-mt3-1.8b") shouldBe "plamo-3-translate-2b"
        ocr("pp-ocrv6-small", SourceLanguage.ENGLISH, "pp-ocrv6-manga") shouldBe "pp-ocrv6-small"
        llm("galtransl-v4-4b", SourceLanguage.ENGLISH, "qwen3.5-4b") shouldBe "hy-mt3-1.8b"
        // 日文自己：和以前一樣
        llm(null, SourceLanguage.JAPANESE, "") shouldBe "galtransl-v4-4b"
        llm("hy-mt3-7b", SourceLanguage.JAPANESE, "hy-mt3-7b") shouldBe "hy-mt3-7b"
        ocr(null, SourceLanguage.JAPANESE, "") shouldBe "pp-ocrv6-manga"
        ocr("ml-kit", SourceLanguage.JAPANESE, "ml-kit") shouldBe "ml-kit"
    }

    @Test
    fun `a page without the script of its language is skipped`() {
        val chinese = listOf("我們走吧", "12")
        // 日文配上也會翻其他語言的模型：照舊整頁都翻
        TranslationEngine.skips(SourceLanguage.JAPANESE, japaneseOnly = false, chinese) shouldBe false
        TranslationEngine.skips(SourceLanguage.JAPANESE, japaneseOnly = true, chinese) shouldBe true
        TranslationEngine.skips(SourceLanguage.JAPANESE, japaneseOnly = true, chinese + "行くぞ") shouldBe false
        TranslationEngine.skips(SourceLanguage.KOREAN, japaneseOnly = false, chinese + "LET'S GO") shouldBe true
        TranslationEngine.skips(SourceLanguage.KOREAN, japaneseOnly = false, chinese + "가자") shouldBe false
        TranslationEngine.skips(SourceLanguage.ENGLISH, japaneseOnly = false, chinese + "가자") shouldBe true
        TranslationEngine.skips(SourceLanguage.ENGLISH, japaneseOnly = false, chinese + "LET'S GO") shouldBe false
        TranslationEngine.skips(SourceLanguage.ENGLISH, japaneseOnly = false, emptyList()) shouldBe true
    }

    @Test
    fun `the npu goes to japanese text recognition only when the japanese model cannot use it`() {
        val capable = "Hy-MT3-1.8B-Q4_K_M.gguf"
        val incapable = "Sakura-Galtransl-7B-v3.7-IQ4_XS.gguf"
        fun owns(ready: Boolean = true, enabled: Boolean = true, paddle: Boolean = true, model: String = incapable) =
            NpuPlan.ocrOwnsNpu(ready, enabled, paddle, model)

        owns() shouldBe true
        // 翻譯模型能上 NPU 就給翻譯：任何語言的翻譯都可以用，文字辨識一律用 CPU
        owns(model = capable) shouldBe false
        // ML Kit 不上 NPU、NPU 關掉或不能用、日文的模型還沒裝好：沒有人要跟翻譯搶
        owns(paddle = false) shouldBe false
        owns(enabled = false) shouldBe false
        owns(ready = false) shouldBe false
    }

    @Test
    fun `english leaves room for the prompt and japanese estimates are unchanged`() {
        val page = List(12) { "x".repeat(100) }
        SourceLanguage.JAPANESE.maxTokens(listOf("行くぞ")) shouldBe 3 * 2 + 32
        SourceLanguage.JAPANESE.maxTokens(page) shouldBe 1200 * 2 + 32
        SourceLanguage.KOREAN.maxTokens(page) shouldBe 1200 * 2 + 32
        // 一批 1200 個字母不再把 1024 個 token 全留給譯文
        SourceLanguage.ENGLISH.maxTokens(page) shouldBe 600 + 12 * 6 + 32
        // 全是短句的頁，每一行的編號和換行也要算進去
        SourceLanguage.ENGLISH.maxTokens(List(12) { "NO!" }) shouldBe 18 + 12 * 6 + 32
    }

    @Test
    fun `english names match whole words and japanese and korean names match anywhere`() {
        SourceLanguage.ENGLISH.has("WANTED: ED", "ED") shouldBe true
        SourceLanguage.ENGLISH.has("HE WANTED IT", "ED") shouldBe false
        SourceLanguage.ENGLISH.has("ED'S HERE. (ED!)", "ED") shouldBe true
        SourceLanguage.ENGLISH.has("MR. A.B. SMITH", "A.B.") shouldBe true
        SourceLanguage.ENGLISH.replace("ED WANTED ED'S $5", "ED", "艾德\$1") shouldBe "艾德\$1 WANTED 艾德\$1'S $5"
        // 名字後面直接接助詞
        SourceLanguage.KOREAN.has("민수야, 어디 가?", "민수") shouldBe true
        SourceLanguage.KOREAN.replace("민수가 왔어", "민수", "敏秀") shouldBe "敏秀가 왔어"
        SourceLanguage.JAPANESE.has("美咲子、待って", "美咲") shouldBe true
        SourceLanguage.JAPANESE.has("WANTED", "ED") shouldBe true
        SourceLanguage.JAPANESE.replace("WANTED", "ED", "艾德") shouldBe "WANT艾德"
    }
}
