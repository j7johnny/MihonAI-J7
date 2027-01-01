package mihonai.translation.llm

import mihonai.translation.SourceLanguage

/** [PromptFormat.CLOUD] 的提示裡，系統訊息和使用者訊息之間的記號。原文裡的會先清掉。 */
internal const val CLOUD_SPLIT = "\u0000"

/**
 * 每個模型訓練時用的提示格式，以及官方建議的取樣參數（照 jp-translator 實測過的設定）。
 * 一頁的對話框一起翻（一行一個），模型看得到前後文，人稱和語氣才會一致，也比一句一句翻快。
 *
 * 提示裡不寫開頭標記（BOS）：需要的模型由 llama.cpp 依模型檔的設定自己加。
 */
enum class PromptFormat(
    val temperature: Float,
    val topK: Int,
    val topP: Float,
    val repeatPenalty: Float,
    /** 只會翻日文的模型遇到沒有假名的頁面（例如本來就是中文）會直接跳過，也不能選來翻其他語言。 */
    val japaneseOnly: Boolean = false,
    /** 一次最多翻幾行。 */
    val linesTogether: Int = 12,
    /** 每行加上編號：不是專門一行對一行訓練的模型，有編號才不會漏行。 */
    val numbered: Boolean = false,
    /** 提示格式裡有放對照表的地方。沒有的話，先把原文裡的名字換成譯名再翻。 */
    private val hasGlossary: Boolean = true,
    /**
     * 前文最多帶幾句（從最近的往回算，可以跨好幾頁）。實測 GalTransl 和 Sakura 從 6 句加到 24 句（大約前四頁），
     * 譯文明顯變好、嚴重錯誤少三到四成；其他格式沒有測過，維持 6 句。
     */
    val historyLines: Int = 6,
    /**
     * 模型輸出的是簡體中文（之後才轉成台灣用語）。對照表的譯名要先轉成簡體再給它：
     * 看到繁體的譯名，它有時不照用（表上寫「瑪麗亞」卻翻成「玛利亚」）。
     */
    val simplifiedOutput: Boolean = false,
) {
    /** SakuraLLM GalTransl：漫畫、視覺小說專用，日文 → 簡體中文（之後由 OpenCC 轉成台灣用語）。 */
    GALTRANSL(
        temperature = 0.3f,
        topK = 20,
        topP = 0.8f,
        repeatPenalty = 1.05f,
        japaneseOnly = true,
        historyLines = 24,
        simplifiedOutput = true,
    ) {
        override fun compose(
            text: String,
            history: List<TranslatedLine>,
            terms: List<Term>,
            single: Boolean,
            source: SourceLanguage,
        ) = buildString {
            append("<|im_start|>system\n")
            append("你是一个视觉小说翻译模型，可以通顺地使用给定的术语表以指定的风格将日文翻译成简体中文，")
            append("并联系上下文正确使用人称代词，注意不要混淆使役态和被动态的主语和宾语，")
            append("不要擅自添加原文中没有的特殊符号，也不要擅自增加或减少换行。")
            append("<|im_end|>\n<|im_start|>user\n")
            if (history.isNotEmpty()) append("历史翻译：").append(history.joinToString("\n") { it.target }).append('\n')
            append("参考以下术语表（可为空，格式为src->dst #备注）：\n")
            terms.forEach { append("${it.source}->${it.target}\n") }
            append('\n')
            append("根据以上术语表的对应关系和备注，结合历史剧情和上下文，将下面的文本从日文翻译成简体中文：\n")
            append(text)
            append("<|im_end|>\n<|im_start|>assistant\n")
        }
    },

    /** SakuraLLM Sakura v2：輕小說的日翻中。前文要做成上一輪對話，模型才知道那不用翻。 */
    SAKURA(
        temperature = 0.3f,
        topK = 20,
        topP = 0.8f,
        repeatPenalty = 1.05f,
        japaneseOnly = true,
        historyLines = 24,
        simplifiedOutput = true,
    ) {
        override fun compose(
            text: String,
            history: List<TranslatedLine>,
            terms: List<Term>,
            single: Boolean,
            source: SourceLanguage,
        ) = buildString {
            val ask = "将下面的日文文本翻译成中文："
            if (history.isNotEmpty()) {
                append("<|im_start|>user\n$ask").append(history.joinToString("\n") { it.source })
                append("<|im_end|>\n<|im_start|>assistant\n").append(history.joinToString("\n") { it.target })
                append("<|im_end|>\n")
            }
            append("<|im_start|>user\n")
            if (terms.isEmpty()) {
                append(ask)
            } else {
                append("根据以下术语表（可以为空）：\n")
                terms.forEach { append("${it.source}->${it.target}\n") }
                append("将下面的日文文本根据对应关系和备注翻译成中文：")
            }
            append("$text<|im_end|>\n<|im_start|>assistant\n")
        }
    },

    /** 騰訊 Hy-MT3 1.8B。 */
    HY_MT3(temperature = 0.7f, topK = 20, topP = 0.6f, repeatPenalty = 1.05f, numbered = true) {
        override fun compose(
            text: String,
            history: List<TranslatedLine>,
            terms: List<Term>,
            single: Boolean,
            source: SourceLanguage,
        ) =
            "<｜hy_begin▁of▁sentence｜><｜hy_User｜>${hunyuan(text, history, terms, single)}<｜hy_Assistant｜>"
    },

    /** 騰訊 Hy-MT3 7B：指令相同，但對話標記換了一套。 */
    HY_MT3_7B(temperature = 0.7f, topK = 20, topP = 0.6f, repeatPenalty = 1.05f, numbered = true) {
        override fun compose(
            text: String,
            history: List<TranslatedLine>,
            terms: List<Term>,
            single: Boolean,
            source: SourceLanguage,
        ) =
            "${hunyuan(text, history, terms, single)}<|extra_0|>"
    },

    /** Preferred Networks PLaMo 3 Translate（PFML3 格式）。語言代碼照模型說明的表：ja、ko、en、zh-hant。 */
    PLAMO(temperature = 0f, topK = 1, topP = 1f, repeatPenalty = 1f, hasGlossary = false) {
        override fun compose(
            text: String,
            history: List<TranslatedLine>,
            terms: List<Term>,
            single: Boolean,
            source: SourceLanguage,
        ) = buildString {
            append("<|plamo:tag|>dataset<|plamo:msg|>translation")
            if (history.isNotEmpty()) {
                append("<|plamo:tag|>context<|plamo:msg|>").append(history.joinToString("\n") { it.source })
            }
            append("<|plamo:tag|>input<|plamo:key|>lang<|plamo:val|>${source.code}<|plamo:msg|>").append(text)
            append("<|plamo:tag|>output<|plamo:key|>lang<|plamo:val|>zh-hant<|plamo:msg|>")
        }
    },

    /** Bilibili Index-Translate：ChatML、不思考。沒有放前文的格式。 */
    INDEX_TRANSLATE(temperature = 0f, topK = 1, topP = 1f, repeatPenalty = 1f, hasGlossary = false) {
        override fun compose(
            text: String,
            history: List<TranslatedLine>,
            terms: List<Term>,
            single: Boolean,
            source: SourceLanguage,
        ) =
            "<|im_start|>user\n请将以下文本翻译为中文，直接输出翻译结果，不要进行任何解释。\n\n$text<|im_end|>\n" +
                "<|im_start|>assistant\n<think>\n\n</think>\n\n"
    },

    /** Google TranslateGemma。沒有放前文的格式。原文的語言寫成「英文名稱 (代碼)」。 */
    TRANSLATE_GEMMA(temperature = 0.3f, topK = 64, topP = 0.95f, repeatPenalty = 1f, hasGlossary = false) {
        override fun compose(
            text: String,
            history: List<TranslatedLine>,
            terms: List<Term>,
            single: Boolean,
            source: SourceLanguage,
        ) =
            "<start_of_turn>user\n" +
                "You are a professional ${source.english} (${source.code}) to Chinese (zh-TW) translator. " +
                "Your goal is to accurately convey the meaning and nuances of the original ${source.english} text " +
                "while adhering to Chinese grammar, vocabulary, and cultural sensitivities.\n" +
                "Produce only the Chinese translation, without any additional explanations or commentary. " +
                "Please translate the following ${source.english} text into Chinese:\n\n\n" +
                "$text<end_of_turn>\n<start_of_turn>model\n"
    },

    /** Google Gemma 4（一般聊天模型）。 */
    GEMMA(temperature = 0.4f, topK = 20, topP = 0.8f, repeatPenalty = 1.05f, numbered = true) {
        override fun compose(
            text: String,
            history: List<TranslatedLine>,
            terms: List<Term>,
            single: Boolean,
            source: SourceLanguage,
        ) =
            "<|turn>system\n${chatSystem(history, terms, single)}<turn|>\n<|turn>user\n$text<turn|>\n<|turn>model\n"
    },

    /** 阿里巴巴 Qwen3.5（一般聊天模型）：ChatML、不思考。 */
    QWEN(temperature = 0.4f, topK = 20, topP = 0.8f, repeatPenalty = 1.05f, numbered = true) {
        override fun compose(
            text: String,
            history: List<TranslatedLine>,
            terms: List<Term>,
            single: Boolean,
            source: SourceLanguage,
        ) =
            "<|im_start|>system\n${chatSystem(history, terms, single)}<|im_end|>\n<|im_start|>user\n$text<|im_end|>\n" +
                "<|im_start|>assistant\n<think>\n\n</think>\n\n"
    },

    /**
     * 雲端 API（見 CloudGenerator）：對話的標記由伺服器自己加，這裡只給系統訊息和使用者訊息，中間用 [CLOUD_SPLIT] 隔開。
     * 取樣參數只用得到 temperature。
     */
    CLOUD(temperature = 0.3f, topK = 0, topP = 1f, repeatPenalty = 1f, numbered = true) {
        override fun compose(
            text: String,
            history: List<TranslatedLine>,
            terms: List<Term>,
            single: Boolean,
            source: SourceLanguage,
        ) =
            // 前文是模型之前的輸出，裡面也不能有分隔的記號
            chatSystem(history, terms, single).replace(CLOUD_SPLIT, "") + CLOUD_SPLIT + text
    },
    ;

    fun supports(source: SourceLanguage): Boolean = source == SourceLanguage.JAPANESE || !japaneseOnly

    protected abstract fun compose(
        text: String,
        history: List<TranslatedLine>,
        terms: List<Term>,
        single: Boolean,
        source: SourceLanguage,
    ): String

    /**
     * [source] 是原文的語言；只有提示裡要寫明語言的格式用得到。
     * [numbers]：每行前面加編號。平常照這個格式自己的習慣；行數對不回來要重翻時可以硬加（見 LocalLlm.translateBatch）。
     */
    fun prompt(
        lines: List<String>,
        history: List<TranslatedLine>,
        terms: List<Term> = emptyList(),
        source: SourceLanguage = SourceLanguage.JAPANESE,
        numbers: Boolean = numbered,
    ): String {
        // 原文裡就算出現像特殊標記的字，也不能變成模型的指令
        val clean = lines.map { it.replace(MARKER, "").replace(CLOUD_SPLIT, "") }.map { line ->
            if (hasGlossary) line else terms.fold(line) { text, term -> source.replace(text, term.source, term.target) }
        }
        val used = terms.filter { term -> lines.any { source.has(it, term.source) } }
            .map { Term(it.source.replace(MARKER, ""), it.target.replace(MARKER, "")) }
        val text = if (numbers && lines.size > 1) {
            clean.withIndex().joinToString("\n") { (i, line) -> "${i + 1}. $line" }
        } else {
            clean.joinToString("\n")
        }
        return compose(text, history, used, lines.size == 1, source)
    }

    /** 模型的輸出 → 一行一句。對不回 [count] 句時回傳 null，呼叫端會重翻。[numbers] 要和 [prompt] 的一樣。 */
    fun parse(output: String, count: Int, numbers: Boolean = numbered): List<String>? {
        val lines = output.replace(MARKER, "").lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (count == 1) return lines.takeIf { it.isNotEmpty() }
        if (numbers) return parseNumbered(output, count).map { it ?: return null }
        return lines.takeIf { it.size == count }
    }

    /**
     * 有編號的輸出照編號對回 [count] 句；沒有那個編號（被合併、漏掉）或是空的是 null。
     * 有編號就知道是哪一句，少幾句也不用整批重來。
     */
    fun parseNumbered(output: String, count: Int): List<String?> {
        val byNumber = output.replace(MARKER, "").lines().mapNotNull { text ->
            val line = text.trim()
            NUMBER.find(line)?.let { it.groupValues[1].toInt() to line.substring(it.range.last + 1).trim() }
        }.toMap()
        return List(count) { byNumber[it + 1]?.takeIf(String::isNotEmpty) }
    }

    protected companion object {
        val NUMBER = Regex("^(\\d{1,2})\\s*[.．、:：]\\s*")
        val MARKER = Regex("<[|｜][^<>]*[|｜]?>|<[^<>|]*\\|>|</?think>|<(start|end)_of_turn>")

        fun hunyuan(text: String, history: List<TranslatedLine>, terms: List<Term>, single: Boolean): String {
            // 官方的「術語干預」格式
            val glossary = if (terms.isEmpty()) {
                ""
            } else {
                "参考下面的翻译：\n" + terms.joinToString("\n") { "${it.source} 翻译成 ${it.target}" } + "\n\n"
            }
            if (history.isEmpty()) {
                return glossary + if (single) {
                    "将以下文本翻译为繁体中文，注意只需要输出翻译后的结果，不要额外解释：\n\n$text"
                } else {
                    "将以下字幕逐行翻译为繁体中文，保持行数和编号不变，只输出翻译后的结果：\n\n$text"
                }
            }
            val ask = if (single) "文本翻译成繁体中文" else "字幕逐行翻译成繁体中文，保持行数和编号不变"
            return glossary + history.joinToString("\n") { it.source } +
                "\n参考上面的信息，把下面的$ask，注意不需要翻译上文，也不要额外解释：\n$text"
        }

        // 小模型看到中文指示常把日文照抄回來；英文指示、使用者訊息只放原文最穩定
        fun chatSystem(history: List<TranslatedLine>, terms: List<Term>, single: Boolean) = buildString {
            append("You are a professional manga translator. Translate the user's text into Traditional Chinese ")
            append("as used in Taiwan (never Simplified characters). Keep the tone of the original. ")
            append("Reply with the translation only: no quotes, notes, romanization or alternatives. ")
            append("The text was read by OCR and may contain errors; translate the most plausible meaning.")
            if (!single) {
                append(" Each numbered line is one speech bubble. ")
                append("Translate every line and keep the same numbers, one line each.")
            }
            if (terms.isNotEmpty()) {
                append("\n\nAlways translate these names exactly as given:\n")
                append(terms.joinToString("\n") { "${it.source} → ${it.target}" })
            }
            if (history.isNotEmpty()) {
                append("\n\nEarlier lines (for context only, do not translate):\n")
                append(history.joinToString("\n") { "${it.source} → ${it.target}" })
            }
        }
    }
}
