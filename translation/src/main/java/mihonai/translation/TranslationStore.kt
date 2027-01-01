package mihonai.translation

import mihonai.translation.model.ModelCatalog
import mihonai.translation.model.OcrSpec
import java.io.File
import java.io.IOException

/**
 * 一組設定的名字（見 TranslationEngine.setup）拆回各個部分：翻好的頁是用哪個模型、哪些選項翻的。
 * [model] 是翻譯模型的代號，可能是已經不在清單裡的舊模型。
 */
data class SetupInfo(
    val model: String,
    val ocr: OcrSpec,
    val reread: Boolean,
    val plain: Boolean,
    val language: SourceLanguage,
    val version: Int,
) {
    companion object {
        private val VERSION = Regex("-v(\\d+)$")

        /** 看不懂的（不是這個 App 存的名字）回傳 null。 */
        fun parse(setup: String): SetupInfo? {
            val match = VERSION.find(setup) ?: return null
            var rest = setup.substring(0, match.range.first)

            fun take(suffix: String): Boolean = rest.endsWith(suffix).also { if (it) rest = rest.removeSuffix(suffix) }
            // 和 setup() 寫的順序相反，從後面一段一段拿掉
            val language = SourceLanguage.entries.firstOrNull { it != SourceLanguage.JAPANESE && take("-${it.code}") }
                ?: SourceLanguage.JAPANESE
            val plain = take("-plain")
            val reread = take("-reread")
            val ocr = ModelCatalog.ocrs.firstOrNull { it != ModelCatalog.mangaOcr && take("-${it.id}") }
                ?: ModelCatalog.mangaOcr
            if (rest.isEmpty()) return null
            return SetupInfo(rest, ocr, reread, plain, language, match.groupValues[1].toInt())
        }
    }
}

/**
 * 翻好的頁存在哪裡、有哪些：查一張圖翻過哪幾次、列出來給人看、刪掉其中一部分。
 *
 * 一頁的名字（鑰匙）是「圖片的雜湊-設定」，檔案有譯文（.json）、補好的背景（.patches）和條漫接縫換上的字
 * （.top、.bottom）。圖片和章節沒有關係（同一張圖在哪裡看到都不用重翻），所以另外記一份「哪一話看過哪些圖」，
 * 才能照漫畫、照章節整理。
 */
class TranslationStore(private val directory: File) {

    /** 翻好的一頁。[bytes] 是譯文，[repairBytes] 是補好的背景和接縫。 */
    data class Entry(
        val key: String,
        val hash: String,
        val setup: String,
        val bytes: Long,
        val repairBytes: Long,
        val savedAt: Long,
    )

    /** 一話看過的圖。 */
    class Chapter(val manga: Long, val hashes: Set<String>)

    // 圖片的雜湊 → 它翻過的每一把鑰匙。第一次用到時掃一次資料夾，之後跟著存檔、刪除更新
    private var keys: HashMap<String, MutableSet<String>>? = null
    private var chapters: HashMap<Long, Pair<Long, LinkedHashSet<String>>>? = null

    private val log get() = File(directory, "chapters.log")

    private fun loaded(): HashMap<String, MutableSet<String>> =
        keys ?: HashMap<String, MutableSet<String>>().also { map ->
            directory.list()?.forEach { name ->
                if (name.endsWith(".json")) {
                    pageKey(name.removeSuffix(".json"))?.let {
                        map.getOrPut(hash(it), ::HashSet) +=
                            it
                    }
                }
            }
            keys = map
        }

    /** [hash] 這張圖翻過、現在還在的每一把鑰匙。 */
    @Synchronized
    fun keys(hash: String): List<String> = loaded()[hash]?.toList().orEmpty()

    /** 剛存了 [key] 的譯文。接縫的紀錄也存在同一個資料夾，那些不算一頁。 */
    @Synchronized
    fun saved(key: String) {
        pageKey(key)?.let { loaded().getOrPut(hash(it), ::HashSet) += it }
    }

    /** 每一頁翻好的結果，連佔多少空間。要掃整個資料夾，不要在主執行緒呼叫。 */
    fun entries(): List<Entry> {
        // 只在抄清單時鎖著：量每個檔案多大要一陣子，這段時間不要擋住翻譯
        val all = synchronized(this) { loaded().values.flatten() }
        val files = directory.listFiles().orEmpty().associateBy { it.name }
        return all.mapNotNull { key ->
            val translation = files["$key.json"] ?: return@mapNotNull null
            val repairs = PARTS.drop(1).sumOf { files["$key$it"]?.length() ?: 0 }
            Entry(
                key,
                hash(key),
                key.substring(HASH_CHARS + 1),
                translation.length(),
                repairs,
                translation.lastModified(),
            )
        }
    }

    private fun chapterLog(): HashMap<Long, Pair<Long, LinkedHashSet<String>>> = chapters ?: run {
        val map = HashMap<Long, Pair<Long, LinkedHashSet<String>>>()
        try {
            log.takeIf { it.exists() }?.forEachLine { line ->
                val parts = line.split(' ')
                val chapter = parts.getOrNull(0)?.toLongOrNull() ?: return@forEachLine
                val manga = parts.getOrNull(1)?.toLongOrNull() ?: return@forEachLine
                val hash = parts.getOrNull(2)?.takeIf { it.length == HASH_CHARS } ?: return@forEachLine
                map.getOrPut(chapter) { manga to LinkedHashSet() }.second += hash
            }
        } catch (_: IOException) {
            // 讀不到就當作沒記過：只影響整理的畫面，翻譯照常
        }
        map.also { chapters = it }
    }

    /** [chapter]（是 [manga] 的）看到了 [key] 這張圖。記過的不會重複記。 */
    @Synchronized
    fun note(chapter: Long, manga: Long, key: String) {
        val hash = pageKey(key)?.let(::hash) ?: return
        if (!chapterLog().getOrPut(chapter) { manga to LinkedHashSet() }.second.add(hash)) return
        try {
            log.appendText("$chapter $manga $hash\n")
        } catch (_: IOException) {
            // 這次開 App 還記得，只是沒存下來
        }
    }

    /** 每一話看過哪些圖。 */
    @Synchronized
    fun chapters(): Map<Long, Chapter> = chapterLog().mapValues { (_, value) ->
        Chapter(value.first, value.second.toSet())
    }

    /**
     * 刪掉 [keys] 這幾頁翻好的結果（連補好的背景）。下次看到那張圖會重翻。
     * 條漫的接縫是上下兩頁一起決定的，刪了其中一頁另一頁的就不對了，而且「試過了」的紀錄看不出是哪兩頁的：
     * 所以接縫的紀錄和每一頁換上的字全部清掉，再看到時重新接一次。
     */
    @Synchronized
    fun delete(keys: Collection<String>) {
        val index = loaded()
        directory.listFiles { file -> file.name.startsWith(SEAM) || file.extension in STRIPS }?.forEach { it.delete() }
        for (key in keys) {
            val page = pageKey(key) ?: continue
            PARTS.forEach { File(directory, "$page$it").delete() }
            index[hash(page)]?.let { set ->
                set -= page
                if (set.isEmpty()) index.remove(hash(page))
            }
        }
    }

    /** 全部刪掉，包括條漫接縫的紀錄和「哪一話看過哪些圖」。 */
    @Synchronized
    fun clear() {
        directory.listFiles()?.forEach { it.delete() }
        keys = HashMap()
        chapters = HashMap()
    }

    companion object {
        private const val HASH_CHARS = 64
        private val PARTS = listOf(".json", ".patches", ".top", ".bottom")
        private val STRIPS = setOf("top", "bottom")

        /** 接縫「試過了」的紀錄（見 Seam.key）。 */
        private const val SEAM = "seam-"
        private val PAGE = Regex("^[0-9a-f]{$HASH_CHARS}-.+$")

        /** 是一頁的鑰匙才回傳（條漫接縫的紀錄、其他檔案不是）。 */
        private fun pageKey(key: String): String? = key.takeIf(PAGE::matches)

        /** 鑰匙前面那一段：圖片內容的雜湊。 */
        fun hash(key: String): String = key.take(HASH_CHARS)

        /** 鑰匙後面那一段：翻的時候的設定。 */
        fun setup(key: String): String = key.drop(HASH_CHARS + 1)
    }
}
