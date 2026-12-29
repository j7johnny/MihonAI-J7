package mihonai.translation.llm

/**
 * 每個模型訓練時用的提示格式，以及官方建議的取樣參數。
 * 一頁的對話框一起翻（一行一個），模型看得到前後文，人稱和語氣才會一致，也比一句一句翻快。
 */
enum class PromptFormat(
    val temperature: Float,
    val topK: Int,
    val topP: Float,
    val repeatPenalty: Float,
    /** 只會翻日文的模型遇到沒有假名的頁面（例如本來就是中文）會直接跳過。 */
    val japaneseOnly: Boolean,
) {
    /** SakuraLLM GalTransl：漫畫、視覺小說專用，日文 → 簡體中文（之後由 OpenCC 轉成台灣用語）。 */
    GALTRANSL(temperature = 0.3f, topK = 20, topP = 0.8f, repeatPenalty = 1.05f, japaneseOnly = true) {
        override fun prompt(lines: List<String>, history: List<String>) = buildString {
            append("<|im_start|>system\n")
            append("你是一个视觉小说翻译模型，可以通顺地使用给定的术语表以指定的风格将日文翻译成简体中文，")
            append("并联系上下文正确使用人称代词，注意不要混淆使役态和被动态的主语和宾语，")
            append("不要擅自添加原文中没有的特殊符号，也不要擅自增加或减少换行。")
            append("<|im_end|>\n<|im_start|>user\n")
            if (history.isNotEmpty()) append("历史翻译：").append(history.joinToString("\n")).append('\n')
            append("参考以下术语表（可为空，格式为src->dst #备注）：\n\n")
            append("根据以上术语表的对应关系和备注，结合历史剧情和上下文，将下面的文本从日文翻译成简体中文：\n")
            append(lines.joinToString("\n"))
            append("<|im_end|>\n<|im_start|>assistant\n")
        }

        override fun parse(output: String) = output.trim().lines().map { it.trim() }.filter { it.isNotEmpty() }
    },

    /** 騰訊 Hy-MT3 1.8B：較小較快，原文不限日文。 */
    HY_MT3(temperature = 0.7f, topK = 20, topP = 0.6f, repeatPenalty = 1.05f, japaneseOnly = false) {
        override fun prompt(lines: List<String>, history: List<String>) = buildString {
            append("<｜hy_begin▁of▁sentence｜><｜hy_User｜>")
            if (lines.size == 1) {
                append("将以下文本翻译为繁体中文，注意只需要输出翻译后的结果，不要额外解释：\n\n").append(lines[0])
            } else {
                append("将以下字幕逐行翻译为繁体中文，保持行数和编号不变，只输出翻译后的结果：\n\n")
                append(lines.withIndex().joinToString("\n") { (i, line) -> "${i + 1}. $line" })
            }
            append("<｜hy_Assistant｜>")
        }

        override fun parse(output: String) = output.trim().lines()
            .map { it.trim().replace(NUMBER, "") }
            .filter { it.isNotEmpty() }
    },
    ;

    abstract fun prompt(lines: List<String>, history: List<String>): String

    /** 模型的輸出 → 一行一句。行數和原文不同時，呼叫端會改成一句一句翻。 */
    abstract fun parse(output: String): List<String>

    private companion object {
        val NUMBER = Regex("^\\d+\\s*[.．、:：]\\s*")
    }
}
