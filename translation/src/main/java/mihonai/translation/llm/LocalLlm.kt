package mihonai.translation.llm

import kotlinx.serialization.Serializable
import mihonai.translation.SourceLanguage
import mihonai.translation.Timings

/** 一句原文和它的譯文。 */
data class TranslatedLine(val source: String, val target: String)

/** 人名對照：原文的 [source] 一律翻成 [target]。 */
@Serializable
data class Term(val source: String, val target: String)

/** 載入好的翻譯模型。不是執行緒安全的，呼叫端要一次只翻一頁。 */
internal class LocalLlm(
    private val generator: TextGenerator,
    private val format: PromptFormat,
    /** 行數對不回來時先加編號重翻（見 [translateBatch]）。false 是以前的做法，直接切半；只有比較兩種做法的實驗用。 */
    private val numbersOnRetry: Boolean = true,
) : AutoCloseable by generator {

    /**
     * 逐句翻譯，回傳和 [lines] 一樣多句。[previous]：前面幾頁的句子（舊的在前），讓人名和語氣接得上；
     * 用得到多少看 [PromptFormat.historyLines]。
     * [source]：原文的語言。同一個載入好的模型可以輪流翻不同語言的漫畫。
     */
    suspend fun translate(
        lines: List<String>,
        previous: List<TranslatedLine> = emptyList(),
        terms: List<Term> = emptyList(),
        source: SourceLanguage = SourceLanguage.JAPANESE,
        timing: Timings.Record? = null,
    ): List<String> {
        val done = recent(previous).toMutableList()
        val out = ArrayList<String>(lines.size)
        for (batch in batches(lines, format.linesTogether, source.batchChars)) {
            val targets = translateBatch(batch, done, terms, source, timing, retry = false)
            out += targets
            batch.zip(targets) { source, target -> done += TranslatedLine(source, target) }
        }
        return out
    }

    /**
     * 模型偶爾會把兩句合併、或漏掉最後一句，行數就對不回原本的對話框。用 GalTransl 實測，漫畫的台詞大約三成的頁會這樣
     * （一句話拆在好幾個對話框時最常發生），每行加上編號就全部對得回來。所以：
     *  1. 第一次照這個模型平常的格式翻。行數對的（大多數）到此為止，譯文和以前一樣。
     *  2. 對不回來：每行加上編號再翻一次，照編號對回去；本來就有編號的格式直接用第一次的輸出。
     *     只有少數幾句沒有編號時，那幾句各自單獨翻。
     *  3. 加了編號還是有一半以上對不回來（這個模型不理編號）：才像以前那樣切成兩半各自重翻。
     * 以前是直接切半，一批 8 句最壞要 15 次請求。不直接改成一句一句：句子太短時，模型常把前文當成要翻的內容
     * （見 [translateLine]），也沒有上下文可以參考。
     */
    private suspend fun translateBatch(
        lines: List<String>,
        history: List<TranslatedLine>,
        terms: List<Term>,
        source: SourceLanguage,
        timing: Timings.Record?,
        retry: Boolean,
    ): List<String> {
        if (lines.size == 1) return listOf(translateLine(lines.single(), history, terms, source, timing, retry))
        val output = generate(lines, history, terms, source, timing, retry)
        format.parse(output, lines.size)?.takeIf { it.size == lines.size }?.let { return it }

        val again = if (!numbersOnRetry) {
            // 沒有編號可以對：下面會判定對不回來，直接切半
            ""
        } else if (format.numbered) {
            output
        } else {
            generate(
                lines,
                history,
                terms,
                source,
                timing,
                retry = true,
                numbers = true,
            )
        }
        val numbered = format.parseNumbered(again, lines.size)
        if (numbered.count { it == null } * 2 <= lines.size) {
            return lines.indices.map {
                numbered[it] ?: translateLine(lines[it], history, terms, source, timing, retry = true)
            }
        }

        val (first, second) = lines.chunked((lines.size + 1) / 2)
        val done = translateBatch(first, history, terms, source, timing, retry = true)
        val after = history + first.zip(done, ::TranslatedLine)
        return done + translateBatch(second, after, terms, source, timing, retry = true)
    }

    /**
     * 只有一句時，輸出好幾行或長得不合理，就是把前文也翻了一次：不給前文再翻。
     * 不給前文還是長得不合理的（很短的狀聲詞，模型有時把提示裡的指示唸一遍當成譯文）：當作翻不出來，回傳原文。
     * 呼叫端看到譯文和原文一樣，就留著原圖不動那一塊，比畫上一句不相干的話好。
     */
    private suspend fun translateLine(
        line: String,
        history: List<TranslatedLine>,
        terms: List<Term>,
        source: SourceLanguage,
        timing: Timings.Record?,
        retry: Boolean,
    ): String {
        fun tooLong(lines: List<String>) = lines.sumOf { it.length } > line.length * 2 + 8
        val target = format.parse(generate(listOf(line), history, terms, source, timing, retry), 1).orEmpty()
        if (target.size <= 1 && !tooLong(target)) return target.joinToString("")
        val alone = if (history.isEmpty()) {
            target
        } else {
            format.parse(generate(listOf(line), emptyList(), terms, source, timing, retry = true), 1).orEmpty()
        }
        return if (tooLong(alone)) line else alone.joinToString("")
    }

    /** 最近的幾句前文：最多 [PromptFormat.historyLines] 句，合起來（原文加譯文）不超過 [HISTORY_CHARS] 個字。 */
    private fun recent(history: List<TranslatedLine>): List<TranslatedLine> {
        var chars = 0
        return history.takeLast(format.historyLines).takeLastWhile {
            chars += it.source.length + it.target.length
            chars <= HISTORY_CHARS
        }
    }

    private suspend fun generate(
        lines: List<String>,
        history: List<TranslatedLine>,
        terms: List<Term>,
        source: SourceLanguage,
        timing: Timings.Record?,
        retry: Boolean,
        numbers: Boolean = format.numbered,
    ): String {
        // 硬加的編號也要算進去，全是短句的頁才不會被截斷
        val extra = if (numbers && !format.numbered) lines.size * NUMBER_TOKENS else 0
        val maxTokens = (source.maxTokens(lines) + extra).coerceAtMost(MAX_OUTPUT_TOKENS)
        val prompt = format.prompt(lines, recent(history), terms, source, numbers)
        timing?.update {
            requests++
            if (retry) retries++
            promptChars += prompt.length
            if (backend == "npu") npuRequests++
        }
        try {
            return generator.generate(prompt, maxTokens, format)
        } finally {
            generator.lastStats?.let { stats ->
                timing?.update {
                    promptTokens += stats.promptTokens
                    reusedTokens += stats.reusedTokens
                    if (stats.estimated) {
                        estimatedTokens += stats.generatedTokens
                        npuRequestMs += stats.requestMs
                    } else {
                        generatedTokens += stats.generatedTokens
                    }
                    promptDecodeMs += stats.promptDecodeMs
                    if (firstTokenMs == null) firstTokenMs = stats.firstTokenMs
                    generationMs += stats.generationMs
                }
            }
        }
    }

    companion object {
        const val CONTEXT_SIZE = 3072
        private const val MAX_OUTPUT_TOKENS = 1024

        /** 一行的編號（「12. 」）大約幾個 token。 */
        private const val NUMBER_TOKENS = 4

        /** 前文的字數上限：句子都很長的頁（整頁旁白）才碰得到，免得提示把模型能看的長度用完。 */
        private const val HISTORY_CHARS = 1200

        /** 這支手機的處理器能不能執行（需要 64 位元）。 */
        val isSupported: Boolean get() = LlamaNative.isAvailable

        /** 一次翻幾句：最多 [maxLines] 句、[maxChars] 個字（見 [SourceLanguage.batchChars]）。 */
        internal fun batches(
            lines: List<String>,
            maxLines: Int,
            maxChars: Int = SourceLanguage.JAPANESE.batchChars,
        ): List<List<String>> {
            val out = ArrayList<MutableList<String>>()
            var chars = 0
            for (line in lines) {
                if (out.isEmpty() || out.last().size >= maxLines || chars + line.length > maxChars) {
                    out += mutableListOf<String>()
                    chars = 0
                }
                out.last() += line
                chars += line.length
            }
            return out
        }
    }
}
