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
     * 行數對不回來有多常發生、是多了還是少了，以及加上編號能不能對回來。只量，不判定對錯；結果寫進 result.md。
     * `MIHONAI_LAB_LINES` 有設才跑。
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "MIHONAI_LAB_LINES", matches = ".+")
    fun `measures how often the number of lines comes back wrong`() {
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
        result.writeText("### ${spec.name}：行數\n\n| 頁 | 種子 | 行數 | 原樣回來 | 加編號回來 | 加編號對得回 |\n|---|---|---|---|---|---|\n")
        val details = StringBuilder()
        var plainRight = 0
        var numberedRight = 0
        var runs = 0
        for ((index, page) in tricky.withIndex()) {
            for (seed in 1..2) {
                val tokens = SourceLanguage.JAPANESE.maxTokens(page)
                val plain = complete(model, spec.format.prompt(page, history), tokens, spec.format, seed)
                val plainLines = plain.lines().map { it.trim() }.filter { it.isNotEmpty() }
                val numbered =
                    complete(model, spec.format.prompt(page, history, numbers = true), tokens, spec.format, seed)
                val numberedLines = numbered.lines().map { it.trim() }.filter { it.isNotEmpty() }
                val parsed = spec.format.parse(numbered, page.size, numbers = true)
                runs++
                if (plainLines.size == page.size) plainRight++
                if (parsed != null) numberedRight++
                result.appendText(
                    "| ${index + 1} | $seed | ${page.size} | ${plainLines.size} | ${numberedLines.size} | ${parsed != null} |\n",
                )
                if (plainLines.size != page.size || parsed == null) {
                    details.append("\n#### 第 ${index + 1} 頁、種子 $seed\n\n原文：\n\n```\n${page.joinToString("\n")}\n```\n")
                    details.append("\n原樣：\n\n```\n$plain\n```\n\n加編號：\n\n```\n$numbered\n```\n")
                }
            }
        }
        result.appendText("\n$runs 次裡，原樣對得回 $plainRight 次，加編號對得回 $numberedRight 次\n$details")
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
