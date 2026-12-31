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
) : AutoCloseable by generator {

    /**
     * 逐句翻譯，回傳和 [lines] 一樣多句。[previous]：前一頁的句子，讓人名和語氣接得上。
     * [source]：原文的語言。同一個載入好的模型可以輪流翻不同語言的漫畫。
     */
    suspend fun translate(
        lines: List<String>,
        previous: List<TranslatedLine> = emptyList(),
        terms: List<Term> = emptyList(),
        source: SourceLanguage = SourceLanguage.JAPANESE,
        timing: Timings.Record? = null,
    ): List<String> {
        val done = previous.takeLast(HISTORY_LINES).toMutableList()
        val out = ArrayList<String>(lines.size)
        for (batch in batches(lines, format.linesTogether, source.batchChars)) {
            val targets = translateBatch(batch, done, terms, source, timing, retry = false)
            out += targets
            batch.zip(targets) { source, target -> done += TranslatedLine(source, target) }
        }
        return out
    }

    /**
     * 模型偶爾會把兩句合併，行數就對不回原本的對話框：切成兩半各自重翻。
     * 不直接改成一句一句：句子太短時，模型常把前文當成要翻的內容（見 [translateLine]），也沒有上下文可以參考。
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
        val together = format.parse(generate(lines, history, terms, source, timing, retry), lines.size)
        if (together?.size == lines.size) return together
        val (first, second) = lines.chunked((lines.size + 1) / 2)
        val done = translateBatch(first, history, terms, source, timing, retry = true)
        val after = history + first.zip(done, ::TranslatedLine)
        return done + translateBatch(second, after, terms, source, timing, retry = true)
    }

    /** 只有一句時，輸出好幾行或長得不合理，就是把前文也翻了一次：不給前文再翻。 */
    private suspend fun translateLine(
        line: String,
        history: List<TranslatedLine>,
        terms: List<Term>,
        source: SourceLanguage,
        timing: Timings.Record?,
        retry: Boolean,
    ): String {
        val target = format.parse(generate(listOf(line), history, terms, source, timing, retry), 1).orEmpty()
        val repeatsHistory = target.size > 1 || target.sumOf { it.length } > line.length * 2 + 8
        if (history.isEmpty() || !repeatsHistory) return target.joinToString("")
        val withoutHistory = generate(listOf(line), emptyList(), terms, source, timing, retry = true)
        return format.parse(withoutHistory, 1)?.joinToString("").orEmpty()
    }

    private suspend fun generate(
        lines: List<String>,
        history: List<TranslatedLine>,
        terms: List<Term>,
        source: SourceLanguage,
        timing: Timings.Record?,
        retry: Boolean,
    ): String {
        val maxTokens = source.maxTokens(lines).coerceAtMost(MAX_OUTPUT_TOKENS)
        val prompt = format.prompt(lines, history.takeLast(HISTORY_LINES), terms, source)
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
        private const val HISTORY_LINES = 6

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
