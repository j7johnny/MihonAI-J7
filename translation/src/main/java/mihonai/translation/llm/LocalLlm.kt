package mihonai.translation.llm

import kotlinx.serialization.Serializable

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

    /** 逐句翻譯，回傳和 [lines] 一樣多句。[previous]：前一頁的句子，讓人名和語氣接得上。 */
    suspend fun translate(
        lines: List<String>,
        previous: List<TranslatedLine> = emptyList(),
        terms: List<Term> = emptyList(),
    ): List<String> {
        val done = previous.takeLast(HISTORY_LINES).toMutableList()
        val out = ArrayList<String>(lines.size)
        for (batch in batches(lines, format.linesTogether)) {
            val together = format.parse(generate(batch, done, terms), batch.size)
            val targets = if (together?.size == batch.size) {
                together
            } else {
                // 模型把句子合併或拆開了，對不回原本的對話框：改成一句一句翻
                batch.map { format.parse(generate(listOf(it), done, terms), 1)?.joinToString("").orEmpty() }
            }
            out += targets
            batch.zip(targets) { source, target -> done += TranslatedLine(source, target) }
        }
        return out
    }

    private suspend fun generate(lines: List<String>, history: List<TranslatedLine>, terms: List<Term>): String {
        val maxTokens = (lines.sumOf { it.length } * 2 + 32).coerceAtMost(MAX_OUTPUT_TOKENS)
        return generator.generate(format.prompt(lines, history.takeLast(HISTORY_LINES), terms), maxTokens, format)
    }

    companion object {
        const val CONTEXT_SIZE = 3072
        private const val MAX_OUTPUT_TOKENS = 1024
        private const val MAX_BATCH_CHARS = 400
        private const val HISTORY_LINES = 6

        /** 這支手機的處理器能不能執行（需要 64 位元）。 */
        val isSupported: Boolean get() = LlamaNative.isAvailable

        internal fun batches(lines: List<String>, maxLines: Int): List<List<String>> {
            val out = ArrayList<MutableList<String>>()
            var chars = 0
            for (line in lines) {
                if (out.isEmpty() || out.last().size >= maxLines || chars + line.length > MAX_BATCH_CHARS) {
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
