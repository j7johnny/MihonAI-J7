package mihonai.translation

import androidx.annotation.StringRes

/**
 * 原文的語言。譯文一律是台灣的繁體中文。
 * [code]：語言代碼，Mihon 的來源和模型的提示用的是同一套。[english]：寫進英文提示的名稱。
 * [label]：顯示給使用者看的名稱。[batchChars]：一次交給翻譯模型的原文最多幾個字。
 */
enum class SourceLanguage(
    val code: String,
    val english: String,
    @StringRes val label: Int,
    val batchChars: Int = 400,
) {
    JAPANESE("ja", "Japanese", R.string.mihonai_language_ja),
    KOREAN("ko", "Korean", R.string.mihonai_language_ko),

    // 英文一句話的字母數是日文的好幾倍：照日文的上限一次只放得進三四句，模型就看不到前後文
    ENGLISH("en", "English", R.string.mihonai_language_en, batchChars = 1200),
    ;

    /** [text] 裡有這個語言的字。整頁都沒有的話（例如本來就是中文）不用翻。 */
    fun isIn(text: String): Boolean = text.any {
        when (this) {
            JAPANESE -> it in '\u3041'..'\u3096' || it in '\u30A1'..'\u30FA'
            // 音節，以及單獨的字母（ㅋㅋㅋ）
            KOREAN -> it in '\uAC00'..'\uD7A3' || it in '\u3131'..'\u318E' || it in '\u1100'..'\u11FF'
            ENGLISH -> it in 'A'..'Z' || it in 'a'..'z'
        }
    }

    /**
     * [text] 看起來是狀聲詞（ドドド、ガタッ、ざわざわ）而不是一句話。只用來決定畫在圖上的字要不要留著不翻，
     * 所以寧可少認：有漢字的、長的都當成話（畫在圖上的旁白、說明要照常翻）。
     * 韓文、英文沒有這麼好認，只看是不是沒有空格的短短一個詞。
     */
    fun isSoundEffect(text: String): Boolean {
        if (this != JAPANESE) return text.none { it.isWhitespace() } && text.count { it.isLetter() } in 1..SOUND_LETTERS
        if (text.any { it in '\u4E00'..'\u9FFF' || it in '\u3400'..'\u4DBF' }) return false
        val kana = text.filter { it in '\u3041'..'\u3096' || it in '\u30A1'..'\u30FA' }
        if (kana.isEmpty() || kana.length > SOUND_LETTERS) return false
        // 全是片假名的多半是效果音
        if (kana.all { it in '\u30A1'..'\u30FA' }) return true
        // 平假名：同一段重複（ざわざわ、ふふふ），或很短又用促音、長音收尾（ぐっ、じーっ）
        val ending = text.trimEnd { !it.isLetter() }.lastOrNull()
        return REPEATED.containsMatchIn(kana) || (kana.length <= 3 && (ending == 'っ' || ending == 'ー'))
    }

    /** 一塊字裡的幾行接成一句。 */
    fun join(lines: List<String>): String = lines.fold("") { joined, line ->
        val last = joined.lastOrNull()
        val first = line.firstOrNull()
        when {
            last == null || first == null -> joined + line
            // 日文、中文直接相連；夾在裡面的英文換行處要補空格
            this == JAPANESE -> if (last.isLatin() && first.isLatin()) "$joined $line" else joined + line
            // 英文一個字排不下時用連字號斷開（WON- / DERFUL）：不補空格，連字號留著。
            // 分不出它是斷字還是話被打斷（NO WAY- / HE'S ALIVE），拿掉的話兩個字會黏在一起
            this == ENGLISH && last == '-' -> joined + line
            // 韓文、英文用空格分詞，換行的地方就是詞和詞之間
            else -> "$joined $line"
        }
    }

    /**
     * 對照表的 [term] 有沒有出現在 [text] 裡。英文要是完整的字：ED 不算出現在 WANTED 裡。
     * 日文、韓文的名字後面直接接助詞，照字面找。
     */
    fun has(text: String, term: String): Boolean = if (this ==
        ENGLISH
    ) {
        word(term).containsMatchIn(text)
    } else {
        term in text
    }

    /** 把 [text] 裡的 [term] 換成 [target]，認定的方式和 [has] 相同。 */
    fun replace(text: String, term: String, target: String): String =
        if (this == ENGLISH) word(term).replace(text, Regex.escapeReplacement(target)) else text.replace(term, target)

    private fun word(term: String) = Regex("(?<![\\p{L}\\p{N}])${Regex.escape(term)}(?![\\p{L}\\p{N}])")

    /**
     * 譯文最多給幾個 token。只是上限，翻完就停；給太多會擠掉提示能用的長度。
     * 英文大約四個字母一個 token，譯成中文更短；每一行另外留編號和換行的份，全是短句的頁才不會被截斷。
     */
    fun maxTokens(lines: List<String>): Int {
        val chars = lines.sumOf { it.length }
        return if (this == ENGLISH) chars / 2 + lines.size * 6 + 32 else chars * 2 + 32
    }

    private fun Char.isLatin() = code < 0x250 && !isWhitespace()

    companion object {
        /** 狀聲詞最多這麼多個字母（假名）；更長的當成一句話。 */
        private const val SOUND_LETTERS = 8

        /** 一兩個假名連著重複（ざわざわ、ふふふ）。 */
        private val REPEATED = Regex("(.{1,2})\\1")

        /**
         * 來源（擴充套件）標示的語言 → 原文的語言。
         * 其他的（多國語言的 "all"、本機檔案的 "other"、中文…）都當作日文，和只會翻日文的時候一樣。
         */
        fun of(code: String?): SourceLanguage {
            val language = code?.substringBefore('-')?.lowercase()
            return entries.firstOrNull { it.code == language } ?: JAPANESE
        }
    }
}
