package mihonai.translation

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mihonai.translation.llm.Term
import java.io.File

/**
 * 一部漫畫的人名對照表。[seen]：翻譯時看到、可能是人名的字，以及看到幾次；給編輯頁當建議。
 * [translated]：翻過這部漫畫。[cleared]：整份清空重來的時間（見 [cleared]），沒有清過是 0。
 */
@Serializable
data class Glossary(
    val terms: List<Term> = emptyList(),
    val seen: Map<String, Int> = emptyMap(),
    val translated: Boolean = false,
    val cleared: Long = 0,
) {

    /** 整份重來：譯名、建議、不再建議的字都拿掉。[now] 是現在的時間（毫秒）。 */
    fun cleared(now: Long) = Glossary(translated = translated, cleared = now)

    /**
     * 清空之前（在 [translatedAt]）翻好的頁，當時看到的名字跟著清掉了：再看到這一頁時要重新算進建議。
     * 沒有這一步的話，翻好的頁不會再翻，清空之後建議就再也回不來。
     */
    fun relearns(translatedAt: Long) = translatedAt < cleared

    /** 還沒收進對照表的建議，常出現的在前。 */
    val suggestions: List<String>
        get() = seen.entries.filter { (name, count) -> count > 0 && terms.none { it.source == name } }
            .sortedByDescending { it.value }.map { it.key }.take(MAX_SUGGESTIONS)

    /** 這些原文用得到的對照。長的在前：「美咲子」不能先被「美咲」換掉。怎樣算出現要看語言（見 [SourceLanguage.has]）。 */
    fun matching(sources: List<String>, language: SourceLanguage = SourceLanguage.JAPANESE): List<Term> =
        terms.filter { term -> sources.any { language.has(it, term.source) } }
            .sortedByDescending { it.source.length }

    companion object {
        private const val MAX_SUGGESTIONS = 30

        /** 後面接著稱呼的多半是人名。 */
        private val NAME = Regex(
            "([一-龥々]{1,4}|(?<![ァ-ヴー])[ァ-ヴー]{2,14})(?:さん|ちゃん|くん|さま|君|様|殿|氏|先輩|先生|隊長|部長|社長)",
        )

        /** 片假名後面停頓或驚嘆，多半是在叫人。同一個音重複的是狀聲詞。 */
        private val CALLED = Regex("(?<![ァ-ヴー])([ァ-ヴー]{3,14})(?=[！!、…])")
        private val SOUND = Regex("(.{1,3})\\1+[ッー]*")
        private val NOT_NAMES = setOf("皆", "お客", "客", "神", "奥", "兄", "姉", "父", "母", "爺", "婆", "王", "姫", "諸", "貴")

        /** 只認得日文的稱呼和片假名，其他語言不猜（對照表仍然可以自己寫）。 */
        internal fun names(texts: List<String>, language: SourceLanguage = SourceLanguage.JAPANESE): List<String> {
            if (language != SourceLanguage.JAPANESE) return emptyList()
            return texts.flatMap { text ->
                (NAME.findAll(text) + CALLED.findAll(text)).map { it.groupValues[1] }.distinct()
            }.filter { it !in NOT_NAMES && !SOUND.matches(it) }
        }
    }
}

/** 每部漫畫一份對照表，存在手機裡。鑰匙由呼叫端決定（Mihon 的漫畫編號）。 */
class GlossaryStore(context: Context) {

    private val directory = File(context.filesDir, "ai-glossary")
    private val loaded = HashMap<Long, MutableStateFlow<Glossary>>()

    fun get(manga: Long): StateFlow<Glossary> = flow(manga).asStateFlow()

    /** 有寫過對照的漫畫。 */
    fun all(): List<Long> = directory.listFiles().orEmpty().mapNotNull { it.nameWithoutExtension.toLongOrNull() }
        .filter { get(it).value.terms.isNotEmpty() }

    /** 新增或修改。[old] 是修改前的原文。 */
    fun put(manga: Long, term: Term, old: String? = null) = change(manga) { glossary ->
        val rest = glossary.terms.filter { it.source != term.source || it.source == old }
        val index = rest.indexOfFirst { it.source == old }
        glossary.copy(terms = if (index >= 0) rest.toMutableList().also { it[index] = term } else rest + term)
    }

    fun remove(manga: Long, source: String) =
        change(manga) { glossary -> glossary.copy(terms = glossary.terms.filter { it.source != source }) }

    /** 整份清空重來（見 [Glossary.cleared]）。 */
    fun clear(manga: Long) = change(manga) { it.cleared(System.currentTimeMillis()) }

    /** 不要再建議這個字。 */
    fun dismiss(manga: Long, name: String) = change(manga) { it.copy(seen = it.seen + (name to IGNORED)) }

    internal fun observe(manga: Long, texts: List<String>, language: SourceLanguage) {
        val names = Glossary.names(texts, language)
        if (names.isEmpty() && get(manga).value.translated) return
        change(manga) { glossary ->
            val seen = names.fold(glossary.seen) { seen, name -> seen + (name to (seen[name] ?: 0) + 1) }
            glossary.copy(seen = seen, translated = true)
        }
    }

    @Synchronized
    private fun change(manga: Long, edit: (Glossary) -> Glossary) {
        val flow = flow(manga)
        flow.value = edit(flow.value)
        directory.mkdirs()
        val temporary = File(directory, "$manga.tmp")
        temporary.writeText(json.encodeToString(Glossary.serializer(), flow.value))
        temporary.renameTo(file(manga))
    }

    @Synchronized
    private fun flow(manga: Long) = loaded.getOrPut(manga) {
        val saved = try {
            file(manga).takeIf { it.exists() }?.let { json.decodeFromString<Glossary>(it.readText()) }
        } catch (_: IllegalArgumentException) {
            null
        }
        MutableStateFlow(saved ?: Glossary())
    }

    private fun file(manga: Long) = File(directory, "$manga.json")

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
        const val IGNORED = Int.MIN_VALUE / 2
    }
}
