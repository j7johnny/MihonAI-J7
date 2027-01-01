package mihonai.translation

import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.doubles.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import mihonai.translation.llm.LocalLlm
import mihonai.translation.llm.PromptFormat
import mihonai.translation.llm.Term
import mihonai.translation.llm.TextGenerator
import mihonai.translation.llm.TranslatedLine
import mihonai.translation.model.ModelCatalog
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.File
import java.security.MessageDigest

/**
 * 用真正的模型翻一頁台詞（`.github/workflows/mihonai-models.yml`）；平常的測試不會執行。
 * `MIHONAI_LAB_LANGUAGE` 設成 `ko` 或 `en` 就改翻韓文、英文的台詞（沒設是日文）。
 */
@EnabledIfEnvironmentVariable(named = "MIHONAI_LAB_MODEL", matches = ".+")
class ModelLabTest {

    private val directory = File(System.getenv("MIHONAI_LAB_DIRECTORY").orEmpty())
    private val llama = File(System.getenv("MIHONAI_LAB_LLAMA").orEmpty(), "llama-completion")

    private val language = SourceLanguage.of(System.getenv("MIHONAI_LAB_LANGUAGE"))

    /** 同樣的兩頁，各語言的說法。英文照漫畫的習慣全部大寫。 */
    private val korean = listOf(
        listOf("야, 진심으로 하는 말이야?", "당연하지. 내가 누군 줄 알아?", "넌 항상 그런 식이구나…", "가자, 미사키!"),
        listOf(
            "잠깐만 기다려, 켄타!",
            "여긴 나한테 맡기고 먼저 가",
            "그럴 수 있을 리가 없잖아!",
            "쿠구구구궁",
            "설마… 그 녀석이 살아 있었다니",
            "3년 전 그날, 분명히 죽었을 텐데",
            "흥, 여전히 시끄러운 녀석들이군",
            "오빠, 배고파~",
        ),
    )
    private val english = listOf(
        listOf("HEY, ARE YOU SERIOUS?", "OF COURSE. WHO DO YOU THINK I AM?", "YOU'RE ALWAYS LIKE THIS…", "LET'S GO!"),
        listOf(
            "WAIT A SECOND, KENTA!",
            "LEAVE THIS TO ME AND GO ON AHEAD",
            "THERE'S NO WAY I COULD DO THAT!",
            "RUMBLE RUMBLE",
            "IT CAN'T BE… HE WAS ALIVE ALL THIS TIME?",
            "THREE YEARS AGO, ON THAT DAY, HE SHOULD HAVE DIED",
            "HMPH, AS NOISY AS EVER, THIS BUNCH",
            "BIG BROTHER, I'M HUNGRY~",
        ),
    )
    private val japanese = listOf(
        listOf("おい、本気で言ってるのか？", "当たり前だろ。俺を誰だと思ってる", "お前はいつもそうだな…", "行くぞ、美咲！"),
        listOf(
            "ちょっと待ってよ、健太くん！",
            "ここは俺に任せて先に行け",
            "そんなことできるわけないでしょ！",
            "ドドドドド",
            "まさか…あいつが生きていたなんて",
            "三年前のあの日、確かに死んだはずだ",
            "ふん、相変わらず騒がしい連中だ",
            "お兄ちゃん、お腹すいた～",
        ),
    )

    @Test
    @DisabledIfEnvironmentVariable(named = "MIHONAI_LAB_LINES", matches = "lines|numbering|numbering-real|retry")
    fun `translates a page line by line`(): Unit = runBlocking {
        val spec = ModelCatalog.llms.single { it.id == System.getenv("MIHONAI_LAB_MODEL") }
        // 只會日翻中的模型不用試其他語言
        assumeTrue(spec.supports(language))
        val model = File(directory, spec.file.name)
        ProcessBuilder("curl", "-sSfL", "-o", model.path, spec.file.url).inheritIO().start().waitFor() shouldBe 0
        model.length() shouldBe spec.file.size
        sha256(model) shouldBe spec.file.sha256

        var calls = 0
        val generator = object : TextGenerator {
            override suspend fun generate(prompt: String, maxTokens: Int, format: PromptFormat): String {
                calls++
                return complete(model, prompt, maxTokens, format)
            }

            override fun close() = Unit
        }
        val result = File(directory, "result.md")
        result.writeText("### ${spec.name}\n\n| 原文 | 譯文 |\n|---|---|\n")
        // 模型自己不會這樣翻，出現了就是對照表有用
        val name = when (language) {
            SourceLanguage.JAPANESE -> "健太"
            SourceLanguage.KOREAN -> "켄타"
            SourceLanguage.ENGLISH -> "KENTA"
        }
        val terms = listOf(Term(name, "阿健"))
        val pages = when (language) {
            SourceLanguage.JAPANESE -> japanese
            SourceLanguage.KOREAN -> korean
            SourceLanguage.ENGLISH -> english
        }
        var previous = emptyList<TranslatedLine>()
        val targets = pages.flatMap { page ->
            val lines = LocalLlm(generator, spec.format).translate(page, previous, terms, language)
            previous = page.zip(lines, ::TranslatedLine)
            previous.forEach { result.appendText("| ${it.source} | ${it.target.replace("|", "\\|")} |\n") }
            lines
        }
        result.appendText("\n${pages.size} 頁呼叫模型 $calls 次（一次翻完一頁就是 ${pages.size} 次）\n")

        targets.size shouldBe pages.sumOf { it.size }
        targets shouldNotContain ""
        targets.any { "阿健" in it } shouldBe true
        // 沒有照抄原文
        val copied = { line: String ->
            if (language == SourceLanguage.JAPANESE) line.any { it in 'ぁ'..'ん' } else language.isIn(line)
        }
        targets.count { !copied(it) } / targets.size.toDouble() shouldBeGreaterThan 0.8
    }

    /** 漫畫裡常見、容易讓模型把行數弄錯的頁：一句話拆在好幾個對話框、很短的應聲、狀聲詞。 */
    private val tricky = listOf(
        listOf("あのさ", "昨日のことなんだけど", "別に怒ってるわけじゃ", "ないんだけどね", "ただ……", "ちゃんと説明してほしいなって", "思って"),
        listOf("え？", "あ", "うそ", "……", "ちょっ", "待って", "ガタッ", "えええええ！？"),
        listOf("くらえ！", "奥義", "紅蓮", "爆炎斬！！", "ぐあああああ", "馬鹿な……", "この俺が", "こんな小僧に……！"),
        listOf(
            "あれから三年の月日が流れ、王国はかつての平和を取り戻したかのように見えた",
            "だが",
            "それは偽りの平和に過ぎなかった",
            "北の砦から届いた一通の手紙が",
            "すべてを変えることになる",
            "陛下！",
            "大変です！",
        ),
        listOf(
            "美咲ちゃん、おはよー", "おはよう", "今日の小テスト、勉強した？", "え、今日だっけ", "やばい",
            "完全に忘れてた", "ノート見せて！", "しょうがないなあ", "ありがと〜！", "神！",
        ),
        listOf("第3話", "再会", "午前7時30分", "ピピピピ", "んー……", "あと5分", "お兄ちゃん！遅刻するよ！", "はっ！？", "やっべ！！"),
        listOf("俺が言いたいのは", "つまり", "お前のことが", "その", "す", "好きだって", "ことだよ！！", "……えっ"),
        listOf("はい", "うん", "そう"),
    )

    /**
     * 行數對不回來時要多問模型幾次（見 LocalLlm.translateBatch）：用容易出錯的頁實際翻，記下每一頁問了幾次、翻成什麼。
     * 只量，不判定對錯；結果寫進 result.md。`MIHONAI_LAB_LINES` 有設才跑。
     * 2027-01 用 GalTransl v4 4B 量到：照原樣 16 次裡 5 次行數不對（都是少了），每行加編號 16 次都對得回來。
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "MIHONAI_LAB_LINES", matches = "lines")
    fun `measures how many requests a tricky page takes`(): Unit = runBlocking {
        val spec = ModelCatalog.llms.single { it.id == System.getenv("MIHONAI_LAB_MODEL") }
        val model = File(directory, spec.file.name)
        ProcessBuilder("curl", "-sSfL", "-o", model.path, spec.file.url).inheritIO().start().waitFor() shouldBe 0
        model.length() shouldBe spec.file.size

        val history = listOf(
            TranslatedLine("今日はいい天気だね", "今天天气真好呢"),
            TranslatedLine("そうだね、散歩でも行こうか", "是啊，要不要去散个步"),
            TranslatedLine("いいね！", "好啊！"),
        )
        val result = File(directory, "result.md")
        result.writeText("### ${spec.name}：每頁問幾次\n\n| 頁 | 種子 | 行數 | 問了幾次 |\n|---|---|---|---|\n")
        val details = StringBuilder()
        var total = 0
        var runs = 0
        for ((index, page) in tricky.withIndex()) {
            for (seed in 1..2) {
                var calls = 0
                val generator = object : TextGenerator {
                    override suspend fun generate(prompt: String, maxTokens: Int, format: PromptFormat): String {
                        calls++
                        return complete(model, prompt, maxTokens, format, seed)
                    }

                    override fun close() = Unit
                }
                val lines = LocalLlm(generator, spec.format).translate(page, history)
                runs++
                total += calls
                result.appendText("| ${index + 1} | $seed | ${page.size} | $calls |\n")
                if (calls > 1) {
                    details.append("\n#### 第 ${index + 1} 頁、種子 $seed（$calls 次）\n\n| 原文 | 譯文 |\n|---|---|\n")
                    page.zip(lines).forEach { (source, target) -> details.append("| $source | $target |\n") }
                }
            }
        }
        result.appendText("\n$runs 頁一共問了 $total 次（每頁一次就是 $runs 次）\n$details")
    }

    /**
     * 同一批台詞（[LabCorpus]）用兩種方式各翻一次，並排寫進 result.md，給人比品質：
     * 「現在」是 App 的做法（第一次照原樣，行數不對才加編號）；「編號」是一開始每行就加編號。
     * 每一話各自帶著前一頁的譯文當前文，和實際閱讀時一樣。`MIHONAI_LAB_LINES=numbering` 翻自己寫的三話，
     * `numbering-real` 翻真實漫畫的那一話。
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "MIHONAI_LAB_LINES", matches = "numbering|numbering-real")
    fun `compares numbering every line from the start`(): Unit = runBlocking {
        val spec = ModelCatalog.llms.single { it.id == System.getenv("MIHONAI_LAB_MODEL") }
        val model = File(directory, spec.file.name)
        ProcessBuilder("curl", "-sSfL", "-o", model.path, spec.file.url).inheritIO().start().waitFor() shouldBe 0
        model.length() shouldBe spec.file.size

        var calls = 0
        var characters = 0
        val generator = object : TextGenerator {
            override suspend fun generate(prompt: String, maxTokens: Int, format: PromptFormat): String {
                calls++
                // 和 NPU 上一樣固定種子
                return complete(model, prompt, maxTokens, format).also { characters += it.length }
            }

            override fun close() = Unit
        }
        val llm = LocalLlm(generator, spec.format)

        /** 一開始就加編號；沒有編號的那幾句各自單獨翻。 */
        suspend fun numbered(page: List<String>, history: List<TranslatedLine>, terms: List<Term>): List<String> {
            if (page.size == 1) return llm.translate(page, history, terms)
            val tokens = SourceLanguage.JAPANESE.maxTokens(page) + page.size * 4
            val output = generator.generate(
                spec.format.prompt(page, history.takeLast(6), terms, numbers = true),
                tokens,
                spec.format,
            )
            val lines = spec.format.parseNumbered(output, page.size)
            return page.indices.map { lines[it] ?: llm.translate(listOf(page[it]), history, terms).single() }
        }

        val result = File(directory, "result.md")
        result.writeText("### ${spec.name}：一開始就加編號\n\n")
        val rows = StringBuilder("| 話 | 頁 | 行 | 原文 | 現在 | 編號 |\n|---|---|---|---|---|---|\n")
        val totals = IntArray(4)
        // numbering-real：只翻真實漫畫的那一話；numbering：只翻自己寫的。
        // MIHONAI_LAB_CORPUS 指到一個檔案的話改翻那裡面的（見 LabCorpus.read），MIHONAI_LAB_PAGES 是每一話最多幾頁
        val real = System.getenv("MIHONAI_LAB_LINES") == "numbering-real"
        val chapters = System.getenv("MIHONAI_LAB_CORPUS")?.takeIf { it.isNotEmpty() }?.let {
            LabCorpus.read(File(it), System.getenv("MIHONAI_LAB_PAGES")?.toIntOrNull() ?: Int.MAX_VALUE)
        } ?: LabCorpus.chapters.filter { it.real == real }
        for (chapter in chapters) {
            var current = emptyList<TranslatedLine>()
            var other = emptyList<TranslatedLine>()
            for ((index, page) in chapter.pages.withIndex()) {
                calls = 0
                characters = 0
                val now = llm.translate(page, current, chapter.terms)
                totals[0] += calls
                totals[1] += characters
                calls = 0
                characters = 0
                val numbers = numbered(page, other, chapter.terms)
                totals[2] += calls
                totals[3] += characters
                current = page.zip(now, ::TranslatedLine)
                other = page.zip(numbers, ::TranslatedLine)
                for (line in page.indices) {
                    fun cell(text: String) = text.replace("|", "｜").replace("\n", " ")
                    rows.append(
                        "| ${chapter.title} | ${index + 1} | ${line + 1} | ${cell(
                            page[line],
                        )} | ${cell(now[line])} | ${cell(numbers[line])} |\n",
                    )
                }
            }
        }
        val pages = chapters.sumOf { it.pages.size }
        result.appendText("$pages 頁。現在的做法問了 ${totals[0]} 次、模型一共輸出 ${totals[1]} 個字；")
        result.appendText("一開始就加編號問了 ${totals[2]} 次、輸出 ${totals[3]} 個字。\n\n$rows")
    }

    /**
     * 行數對不回來的頁，兩種重翻的做法各翻一次，並排寫進 result.md 給人比品質：
     * 「編號」是 App 現在的做法（每行加編號再翻一次），「切半」是以前的做法（切成兩半各自重翻，不對再切）。
     * 第一次就對的頁兩邊一樣，不列出來。台詞是 [LabCorpus] 全部，加上 `MIHONAI_LAB_CORPUS` 指到的檔案。
     * `MIHONAI_LAB_LINES=retry` 才跑。
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "MIHONAI_LAB_LINES", matches = "retry")
    fun `compares asking again with numbers against halving`(): Unit = runBlocking {
        val spec = ModelCatalog.llms.single { it.id == System.getenv("MIHONAI_LAB_MODEL") }
        val model = File(directory, spec.file.name)
        ProcessBuilder("curl", "-sSfL", "-o", model.path, spec.file.url).inheritIO().start().waitFor() shouldBe 0
        model.length() shouldBe spec.file.size

        var calls = 0
        var characters = 0
        val generator = object : TextGenerator {
            override suspend fun generate(prompt: String, maxTokens: Int, format: PromptFormat): String {
                calls++
                return complete(model, prompt, maxTokens, format).also { characters += it.length }
            }

            override fun close() = Unit
        }
        val numbers = LocalLlm(generator, spec.format)
        val halving = LocalLlm(generator, spec.format, numbersOnRetry = false)
        val chapters = LabCorpus.chapters + System.getenv("MIHONAI_LAB_CORPUS")?.takeIf { it.isNotEmpty() }
            ?.let { LabCorpus.read(File(it)) }.orEmpty()

        val rows = StringBuilder("| 話 | 頁 | 行 | 原文 | 編號 | 切半 |\n|---|---|---|---|---|---|\n")
        // 編號問了幾次、輸出幾個字；切半問了幾次、輸出幾個字
        val totals = IntArray(4)
        var pages = 0
        var failed = 0
        for (chapter in chapters) {
            var history = emptyList<TranslatedLine>()
            for ((index, page) in chapter.pages.withIndex()) {
                pages++
                calls = 0
                characters = 0
                val now = numbers.translate(page, history, chapter.terms)
                val once = LocalLlm.batches(page, spec.format.linesTogether).size
                if (page.size > 1 && calls > once) {
                    failed++
                    totals[0] += calls
                    totals[1] += characters
                    calls = 0
                    characters = 0
                    val old = halving.translate(page, history, chapter.terms)
                    totals[2] += calls
                    totals[3] += characters
                    for (line in page.indices) {
                        fun cell(text: String) = text.replace("|", "｜").replace("\n", " ")
                        rows.append("| ${chapter.title} | ${index + 1} | ${line + 1} | ${cell(page[line])} | ")
                        rows.append("${cell(now[line])} | ${cell(old[line])} |\n")
                    }
                }
                history = page.zip(now, ::TranslatedLine)
            }
        }
        val result = File(directory, "result.md")
        result.writeText("### ${spec.name}：行數對不回來時怎麼重翻\n\n")
        result.appendText("$pages 頁裡有 $failed 頁行數對不回來。這些頁加編號重翻一共問了 ${totals[0]} 次、輸出 ${totals[1]} 個字；")
        result.appendText("切半問了 ${totals[2]} 次、輸出 ${totals[3]} 個字（都包含第一次沒對上的那一次）。\n\n$rows")
    }

    private fun complete(model: File, prompt: String, maxTokens: Int, format: PromptFormat, seed: Int = 42): String {
        val input = File(directory, "prompt.txt").apply { writeText(prompt + "\n") } // -f 會去掉最後一個換行
        val process = ProcessBuilder(
            llama.path, "-m", model.path, "-f", input.path, "-n", "$maxTokens", "-c", "${LocalLlm.CONTEXT_SIZE}",
            "--temp", "${format.temperature}", "--top-k", "${format.topK}", "--top-p", "${format.topP}",
            "--min-p", "0", "--repeat-penalty", "${format.repeatPenalty}", "--seed", "$seed",
            "--no-display-prompt", "-no-cnv", "--simple-io",
        ).redirectError(File(directory, "llama.log")).start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        process.waitFor() shouldBe 0
        return output.replace("[end of text]", "")
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(1 shl 20)
        file.inputStream().use { input ->
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
