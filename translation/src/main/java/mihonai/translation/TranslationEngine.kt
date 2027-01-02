package mihonai.translation

import ai.onnxruntime.OrtException
import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import androidx.core.content.getSystemService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import mihonai.translation.llm.CloudConfig
import mihonai.translation.llm.CloudException
import mihonai.translation.llm.CloudGenerator
import mihonai.translation.llm.CpuGenerator
import mihonai.translation.llm.LocalLlm
import mihonai.translation.llm.PromptFormat
import mihonai.translation.llm.Term
import mihonai.translation.llm.TranslatedLine
import mihonai.translation.model.LlmSpec
import mihonai.translation.model.ModelCatalog
import mihonai.translation.model.ModelManager
import mihonai.translation.model.OcrSpec
import mihonai.translation.model.PaddleSpec
import mihonai.translation.npu.GenieXGenerator
import mihonai.translation.npu.Npu
import mihonai.translation.npu.NpuException
import mihonai.translation.npu.NpuOcr
import mihonai.translation.npu.NpuPlan
import mihonai.translation.npu.NpuPower
import mihonai.translation.npu.NpuStuckException
import mihonai.translation.npu.QnnCompiler
import mihonai.translation.ocr.CutText
import mihonai.translation.ocr.LineReader
import mihonai.translation.ocr.MlKitReader
import mihonai.translation.ocr.OrtModel
import mihonai.translation.ocr.PaddleKeys
import mihonai.translation.ocr.PaddleOcr
import mihonai.translation.ocr.PaddleReader
import mihonai.translation.ocr.PageReader
import mihonai.translation.ocr.Pixels
import mihonai.translation.ocr.TextBlock
import mihonai.translation.render.PageRenderer
import mihonai.translation.render.Seam
import mihonai.translation.text.OpenCC
import mihonai.translation.text.TaiwanTerms
import mihonai.translation.vision.BubbleDetector
import mihonai.translation.vision.Bubbles
import mihonai.translation.vision.MiGan
import mihonai.translation.vision.Patch
import mihonai.translation.vision.PatchFile
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** 這支手機的記憶體不夠載入選擇的模型。 */
class NotEnoughMemoryException : IllegalStateException("Not enough memory")

/**
 * 接在上面的那一張圖（條漫的上一張）：它的鑰匙和翻好的結果。一句話被切成兩張圖時，兩張接起來才讀得到完整的
 * （見 [TranslationEngine.join]）。圖要用到才解開，而且只要靠接縫的幾列：
 * [bottom] 解開它最下面幾列，[top] 解開下面那一張最上面幾列。每次都要是新解開的，用完會被回收。
 */
class PageAbove(
    val key: String,
    val translation: PageTranslation,
    val bottom: (rows: Int) -> Bitmap?,
    val top: (rows: Int) -> Bitmap?,
)

/**
 * 整頁漫畫的地端翻譯：找字、讀字（ONNX Runtime）→ 翻譯（llama.cpp，CPU 或 NPU）→ 台灣用語（OpenCC）→ 畫回原圖。
 * 全部在手機上執行；圖片和文字不會離開裝置。
 */
class TranslationEngine(private val context: Context, scope: CoroutineScope) {

    val settings = TranslationSettings(context)
    val models = ModelManager(context, scope)

    val glossaries = GlossaryStore(context)

    val npu = Npu(context)
    val timings = Timings()
    val heat = HeatSensor(context)

    /**
     * 沒有人在等現在這一次翻譯（整話翻譯、先翻後面的頁、條漫的接縫）：手機變熱的話，可以趁現在換成更省電的供電模式
     * （見 [NpuPower.reloads]）。拿著 [translating] 才能用。
     */
    private var patient: () -> Boolean = { false }

    /** 這次開 App 載不起來的供電模式（模型＋模式）：不要每一頁都卸掉重試一次。 */
    private val powerRejected: MutableSet<Pair<String, NpuPower>> = ConcurrentHashMap.newKeySet()

    private val converter = OpenCC(context.assets)
    private val renderer = PageRenderer()

    /*
     * 翻譯在 NPU 上時處理器是空的：一頁在翻譯，同時可以先讀下一頁的字、補上一頁的背景，所以各用各的鎖。
     * 需要兩把以上時照這個順序拿：repairing → translating → cpu。
     */

    /** 拿著才能用 [llm]。 */
    private val translating = Mutex()

    /** 會用滿處理器的工作一次只做一件，互搶只會更慢。拿著才能用 [readers]、[bubbles]、[inpainter]。 */
    private val cpu = Mutex()

    /** 同一頁的背景不要補兩次。 */
    private val repairing = Mutex()

    /**
     * 每個語言各一份載入好的文字辨識。換去讀別的語言時不關原本的：
     * 放在 NPU 上的那一份（只有日文會）關掉曾經讓 NPU 那一端中斷，其他的留著也省得來回重新載入。
     */
    private val readers = HashMap<SourceLanguage, LoadedReader>()
    private var llm: LoadedLlm? = null
    private var bubbles: BubbleDetector? = null
    private var inpainter: MiGan? = null

    /** 讀好字、還沒翻的頁。讀者翻走又翻回來時也不用重讀。 */
    private val readings = LruCache<String, Reading>(READINGS)

    /** [cut]：被圖片上緣、下緣切到的是哪幾塊（見 [CutText]）。它們照樣在 [blocks] 裡。 */
    private class Reading(val width: Int, val height: Int, val blocks: List<TextBlock>, val cut: CutText.Found)

    /** 和上一張圖接起來的那一帶（見 [Seam]），以及在上面讀到、被接縫切開的字。[key] 是存接縫的結果用的。 */
    private class Band(val key: String, val joined: Seam.Band, val blocks: List<TextBlock>)

    /** 這次開 App 在 NPU 上失敗過的模型，直接用 CPU。 */
    private val npuRejected: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val cacheDirectory get() = File(context.filesDir, "ai-translation").apply { mkdirs() }

    val isSupported: Boolean get() = LocalLlm.isSupported

    /** [language] 用的文字辨識和翻譯模型都裝好了。每個語言各選各的模型（見 [TranslationSettings.model]）。 */
    fun isReady(language: SourceLanguage): Boolean = isSupported &&
        models.isInstalled(settings.ocr(language).value) && isReady(settings.model(language).value)

    /** 翻譯模型下載好了；雲端 API 則是位址和模型名稱填好了。 */
    fun isReady(model: LlmSpec): Boolean =
        if (model.remote) settings.cloud.value.isComplete else models.isInstalled(model)

    /** [language] 是送到雲端翻的：手機上只做文字辨識和補背景，翻譯本身不會讓手機變熱。 */
    fun usesCloud(language: SourceLanguage): Boolean = settings.model(language).value.remote

    /** 用 [config] 實際翻一句，確認位址、金鑰、模型名稱都對。回傳譯文；不行會丟出 CloudException。 */
    suspend fun testCloud(config: CloudConfig): String =
        LocalLlm(CloudGenerator(config), PromptFormat.CLOUD).translate(listOf("こんにちは")).single()
            .ifBlank { throw CloudException("The server answered with nothing") }

    /** 翻好的頁存在哪裡、有哪些（給整理的畫面用，也用來找一張圖以前翻過的結果）。 */
    val store by lazy { TranslationStore(cacheDirectory) }

    /**
     * 圖片內容＋設定決定快取的鑰匙：同一張圖不管從哪個來源、哪個章節打開都不用重翻。
     * 照現在的設定沒翻過這張圖、但以前用別的設定翻過的話（換了翻譯模型、文字辨識、要不要翻畫面上的字），
     * 用最近那一次的鑰匙：改設定只影響之後翻的頁，翻好的頁（譯文、補好的背景、接縫）照樣看得到。
     * 要照新的設定重翻，就到「已翻譯的內容」把舊的刪掉，或用 [fresh] 另外翻一份。原文的語言不一樣的不算，那是另一種翻法。
     * [manga] 的對照表改過、舊的那份用不上了，就照現在的設定重翻。
     * 舊的那份一個字都沒翻的也不沿用：只翻日文的模型碰到整頁沒有假名會整頁跳過，換模型常常就是為了翻那些頁。
     * [fresh]：不沿用，一定是現在的設定的鑰匙（整話翻譯的「重翻」）。照它翻出來的是另外一份，舊的那份留著；
     * 之後設定換到哪一組，看到的就是哪一組翻的。
     */
    fun key(image: ByteArray, language: SourceLanguage, manga: Long? = null, fresh: Boolean = false): String {
        val hash = MessageDigest.getInstance("SHA-256").digest(image).joinToString("") { "%02x".format(it) }
        val current = "$hash-${setup(language)}"
        if (fresh) return current
        return slot(
            listOf(current) + store.keys(hash).filter { it != current && isCurrent(it, language) },
            savedAt = { key -> cacheFile(key).takeIf { it.exists() }?.lastModified() },
            usable = { cached(it, manga, language)?.blocks?.isNotEmpty() == true },
        )
    }

    /** 原文是 [language] 時目前的設定組合：翻出來的頁記在這個名字底下。 */
    fun setup(language: SourceLanguage): String = setup(
        settings.model(language).value.id,
        settings.ocr(language).value,
        rereadsVertical(language),
        settings.skipArtwork.value,
        language,
    )

    /**
     * 整話翻譯記下的是 [setup] 這一組時，那一話算不算翻好了、不用再排：同一個語言翻的都算（翻好的頁會沿用，見 [key]）。
     * 例外：原文當成日文、當時用只翻日文的模型、現在換成也翻其他語言的模型。那些話裡整頁被跳過的頁要再看一次
     * （翻過的頁照樣沿用，再排一次很快）。
     */
    fun isFinished(setup: String, language: SourceLanguage): Boolean {
        val info = SetupInfo.parse(setup)?.takeIf { it.language == language && it.version == CACHE_VERSION }
            ?: return false
        val then = ModelCatalog.translators.firstOrNull { it.id == info.model }?.format?.japaneseOnly ?: false
        return language != SourceLanguage.JAPANESE || !then || settings.model(language).value.format.japaneseOnly
    }

    /**
     * [hashes] 這幾張圖（一話看過的）裡，有沒有照現在的設定沒翻過、沿用別的設定翻的那一份的（見 [key]）。
     * 有的話那一話可以「重翻」：照現在的設定另外翻一份。
     */
    fun reusesOtherSetup(hashes: Collection<String>, language: SourceLanguage): Boolean {
        val setup = setup(language)
        return hashes.any { hash -> reuses("$hash-$setup", store.keys(hash).filter { isCurrent(it, language) }) }
    }

    /**
     * [keys] 這幾頁讀到、而且翻了的原文，一頁一組。給人匯出去比較翻譯方式用（見「已翻譯的內容」的複製原文）。
     * 模型照抄沒翻的（招牌、記號）和被跳過的狀聲詞不在裡面。
     */
    fun sourceLines(keys: Collection<String>): List<List<String>> = keys.mapNotNull { key ->
        try {
            json.decodeFromString<PageTranslation>(cacheFile(key).readText()).blocks.map { it.source }
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }.filter { it.isNotEmpty() }

    /** 刪掉 [keys] 這幾頁翻好的結果，下次看到會重翻。 */
    fun deleteTranslations(keys: Collection<String>) {
        store.delete(keys)
        readings.evictAll()
    }

    /**
     * 「不翻狀聲詞」開著時，這一塊字留著原圖不翻：要直接畫在圖上、而且看起來是狀聲詞。
     * 以前只看是不是畫在圖上，畫在圖上的旁白和說明也跟著被跳過。
     */
    private fun leavesAlone(pixels: Pixels, block: TextBlock, language: SourceLanguage) =
        settings.skipArtwork.value && language.isSoundEffect(block.text(language)) &&
            renderer.isOnArtwork(pixels, block)

    private fun rereadsVertical(language: SourceLanguage) =
        settings.rereadVertical.value && settings.ocr(language).value == ModelCatalog.mlKitOcr

    /**
     * [key] 是這個語言、這一版翻的：可以沿用，也可以把結果存在它底下（見 [key]）。
     * 翻到一半換了原文的語言的話對不上，那種結果不存。
     */
    private fun isCurrent(key: String, language: SourceLanguage) =
        SetupInfo.parse(TranslationStore.setup(key))?.let { it.language == language && it.version == CACHE_VERSION } ==
            true

    /** 翻好的結果。[manga] 的對照表改過、而且這一頁用得到的話，當作還沒翻。[language] 要和算 [key] 時用的一樣。 */
    fun cached(key: String, manga: Long?, language: SourceLanguage): PageTranslation? = try {
        val file = cacheFile(key)
        file.takeIf { it.exists() }
            ?.let { json.decodeFromString<PageTranslation>(it.readText()) }
            ?.takeIf { page -> page.terms == terms(manga, page.blocks.map { it.source }, language) }
            ?.also { relearn(file, it, manga, language) }
    } catch (_: IllegalArgumentException) {
        null
    }

    /**
     * 人名對照表清空重來之後，之前翻好的頁再看到時，把上面的名字重新算進建議（見 [Glossary.relearns]）。
     * 把檔案的時間改成現在，當作算過了：每一頁只算一次。
     */
    private fun relearn(file: File, page: PageTranslation, manga: Long?, language: SourceLanguage) {
        if (manga == null || glossaries.get(manga).value.cleared == 0L) return
        synchronized(glossaries) {
            if (!glossaries.get(manga).value.relearns(file.lastModified())) return
            if (!file.setLastModified(System.currentTimeMillis())) return
            glossaries.observe(manga, page.blocks.map { it.source }, language)
        }
    }

    /** 學到的狀聲詞存的是模型的寫法：轉成畫上去的樣子，給編輯頁顯示。用語字典第一次載入要零點幾秒，不要在主執行緒呼叫。 */
    fun shown(sound: String): String = toTaiwan(sound, emptyList())

    /** 字典裡的狀聲詞。[raw] 是給下一頁當前文用的（模型的寫法），[target] 是畫上去的。 */
    private class Sound(val raw: String, val target: String)

    /**
     * [block]（字是 [text]）整塊就是字典裡的狀聲詞時，它的譯文：先查內建的，再查這部漫畫學到的（見 [SoundEffects]）。
     * 人名對照表裡有的字不查：那是名字，照對照表交給模型翻。
     */
    private fun sound(block: TextBlock, text: String, glossary: Glossary?, simplified: Boolean): Sound? {
        val key = SoundEffects.key(text) ?: return null
        if (glossary?.matching(listOf(text))?.isNotEmpty() == true) return null
        // 字典的譯文沒有標點：原文結尾的驚嘆號、問號接回去
        val marks = SoundEffects.marks(text)
        SoundEffects.common(text)?.let { common ->
            return Sound((if (simplified) converter.t2s(common) else common) + marks, common + marks)
        }
        val learned = glossary?.sound(key)?.takeIf { isDrawnSound(block, key) } ?: return null
        return Sound(learned + marks, toTaiwan(learned, emptyList()) + marks)
    }

    /**
     * 模型把 [block]（字是 [source]）翻成 [target]：是狀聲詞、譯文也像樣的話，回傳要記進這部漫畫的字典的那一筆。
     * 用到人名對照（[terms]）的不學：那個譯法是對照表給的，對照表改了它不能留著。
     */
    private fun learnable(block: TextBlock, source: String, target: String, terms: List<Term>): Pair<String, String>? {
        val key = SoundEffects.key(source) ?: return null
        if (!isDrawnSound(block, key) || terms.any { it.source in source }) return null
        return SoundEffects.learnable(key, target)?.let { key to it }
    }

    /**
     * 自動學的狀聲詞只認對話框外面、樣子像狀聲詞的字：對話框裡的是台詞和名字，同樣的字意思要看前後文。
     * 沒有開對話框偵測就分不出來，那時不學也不用。
     */
    private fun isDrawnSound(block: TextBlock, key: String): Boolean =
        settings.detectBubbles.value && block.bubble == null && SoundEffects.isSound(key)

    private fun terms(manga: Long?, sources: List<String>, language: SourceLanguage): List<Term> =
        manga?.let { glossaries.get(it).value.matching(sources, language) }.orEmpty()

    /** 翻譯時處理器有空，可以先讀後面幾頁（見 [read]）。 */
    fun canReadAhead(language: SourceLanguage): Boolean =
        settings.model(language).value.let { it.remote || wantsNpu(it, language) }

    /**
     * 先把一頁的字讀好，之後 [translate] 就不用等。[language] 要和算 [key] 時用的一樣。
     * [decode] 需要圖片時才會呼叫；回傳 null 代表這張圖不能翻（例如動畫），這裡也回傳 false。
     */
    suspend fun read(
        key: String,
        language: SourceLanguage,
        timing: Timings.Record? = null,
        decode: () -> Bitmap?,
    ): Boolean = reading(key, language, timing, decode) != null

    private suspend fun reading(
        key: String,
        language: SourceLanguage,
        timing: Timings.Record?,
        decode: () -> Bitmap?,
    ): Reading? {
        // 選項改了，讀出來的東西會不同。鑰匙可能是沿用舊設定的（見 key），所以現在的設定另外寫進去
        val id = "$key-${settings.detectBubbles.value}-${setup(language)}"
        readings[id]?.let { return it }
        return cpu.withLock {
            readings[id]?.let { return@withLock it }
            withContext(Dispatchers.Default) {
                val decoding = Timings.now()
                val bitmap = decode()
                timing?.update { decodeMs += Timings.now() - decoding }
                val pixels = bitmap?.toPixels() ?: return@withContext null
                val started = SystemClock.elapsedRealtime()
                val allBlocks = pageReader(language, timing).read(pixels)
                val ocrElapsed = Timings.now() - started
                val blocks = allBlocks.filterNot { leavesAlone(pixels, it, language) }
                timing?.update {
                    width = pixels.width
                    height = pixels.height
                    this.blocks = blocks.size
                    ocrMs += ocrElapsed
                }
                Log.i(TAG, "${blocks.size} blocks: OCR ${SystemClock.elapsedRealtime() - started} ms")
                Reading(pixels.width, pixels.height, blocks, CutText.find(pixels, blocks))
                    .also { if (isCurrent(key, language)) readings.put(id, it) }
            }
        }
    }

    /**
     * 載入翻譯模型要好幾秒：第一頁還在讀字時就先開始。
     * 只對翻過的漫畫這樣做，本來就是中文的不需要翻譯模型，不要白白佔用記憶體。
     */
    suspend fun warmUp(manga: Long?, language: SourceLanguage, timing: Timings.Record? = null) {
        if (manga == null || !glossaries.get(manga).value.translated) return
        translating.withLock {
            withContext(Dispatchers.Default) {
                try {
                    llm(settings.model(language).value, language, timing)
                } catch (e: IOException) {
                    Log.w(TAG, "Cannot load the model yet", e)
                } catch (e: IllegalStateException) {
                    // 記憶體不足之類的問題，真的要翻譯時會再遇到一次，由那邊告訴使用者
                    Log.w(TAG, "Cannot load the model yet", e)
                }
            }
        }
    }

    /**
     * 翻譯一頁並存進快取。同一時間只翻一頁。[language]、[decode] 和 [read] 的相同。
     * [manga]：用哪一部的人名對照表。[previous]：前面幾頁的結果（舊的在前，最多 [HISTORY_PAGES] 頁），讓人名和語氣接得上。
     * 背景還沒補，之後再呼叫 [repair]。[patient]：沒有人在等這一頁（不是讀者眼前的那一頁）；
     * 要用的時候才問，開始翻之前讀者可能剛好翻到這一頁。
     */
    suspend fun translate(
        key: String,
        language: SourceLanguage,
        manga: Long? = null,
        previous: List<PageTranslation> = emptyList(),
        timing: Timings.Record? = null,
        patient: () -> Boolean = { false },
        decode: () -> Bitmap?,
    ): PageTranslation? {
        cached(key, manga, language)?.let { return it }
        val reading = reading(key, language, timing, decode) ?: return null
        return translating.withLlmTiming(timing) {
            cached(key, manga, language)?.let { return@withLlmTiming it }
            withContext(Dispatchers.Default) {
                // 用語字典第一次載入要零點幾秒，趁模型在翻譯時準備好
                launch { converter.warmUp() }
                timing?.update {
                    width = reading.width
                    height = reading.height
                    blocks = reading.blocks.size
                }
                val (blocks, terms) = patiently(patient) {
                    translate(reading.blocks, language, manga, previous, timing)
                }
                // 被圖片邊緣切到的字照樣翻，只是多記下是哪幾塊
                PageTranslation(reading.width, reading.height, blocks, terms, reading.cut.top, reading.cut.bottom)
                    .also {
                        if (isCurrent(key, language)) save(key, it)
                        timing?.update { pipelineEnd = Timings.now() }
                    }
            }
        }
    }

    /** 回傳翻出來的句子，和它們用到的人名對照。 */
    private suspend fun translate(
        blocks: List<TextBlock>,
        language: SourceLanguage,
        manga: Long?,
        previous: List<PageTranslation>,
        timing: Timings.Record?,
        learns: Boolean = true,
    ): Pair<List<TranslatedBlock>, List<Term>> {
        val spec = settings.model(language).value
        val started = SystemClock.elapsedRealtime()
        // 每一塊字的幾行接成一句，怎麼接要看語言
        val text = blocks.associateWith { it.text(language) }
        val wanted = if (skips(language, spec.format.japaneseOnly, text.values)) {
            emptyList()
        } else {
            blocks.filter { isWorthTranslating(text.getValue(it), language) }
        }
        // 整塊就是字典裡的狀聲詞：直接用字典的，不送模型（見 SoundEffects）。
        // 雲端的模型看得懂前後文，翻得比字典好，照常全部交給它
        val dictionary = language == SourceLanguage.JAPANESE && !spec.remote
        val glossary = manga?.let { glossaries.get(it).value }
        val known = wanted.map { block ->
            if (dictionary) sound(block, text.getValue(block), glossary, spec.format.simplifiedOutput) else null
        }
        val asked = wanted.filterIndexed { index, _ -> known[index] == null }
        val sources = asked.map(text::getValue)
        val terms = terms(manga, sources, language)
        timing?.update {
            lines = asked.size
            sounds = wanted.size - asked.size
            sourceChars = sources.sumOf { it.length }
            model = spec.id
        }
        val targets = translate(spec, language, sources, previous, terms, timing)
        Log.i(TAG, "${asked.size} blocks: LLM ${SystemClock.elapsedRealtime() - started} ms")
        // 模型照抄的（英文招牌、記號）不用重畫，保留原圖比較好看
        val answered = asked.zip(targets)
            .filter { (block, target) -> normalized(target) != normalized(text.getValue(block)) }
        val answers = answered.iterator()
        var answer = if (answers.hasNext()) answers.next() else null
        // 照原本的順序排回去：畫的順序、下一頁拿來當前文的順序都是這個
        val translated = wanted.mapIndexedNotNull { index, block ->
            val sound = known[index]
            val reply = answer?.takeIf { it.first === block }?.second
            if (reply != null) answer = if (answers.hasNext()) answers.next() else null
            val raw = sound?.raw ?: reply ?: return@mapIndexedNotNull null
            TranslatedBlock(
                source = text.getValue(block),
                target = sound?.target ?: toTaiwan(raw, terms),
                raw = raw,
                box = block.box,
                vertical = block.vertical,
                lines = block.corners,
                bubble = block.bubble,
            )
        }
        if (manga != null && translated.isNotEmpty()) {
            glossaries.observe(manga, sources, language)
            if (dictionary && learns) {
                glossaries.learn(
                    manga,
                    answered.mapNotNull { (block, target) -> learnable(block, text.getValue(block), target, terms) },
                )
            }
        }
        // 只記留下來的句子用到的對照，之後 [cached] 才比得出對照表有沒有改過
        val used = terms.filter { term -> translated.any { language.has(it.source, term.source) } }
        return translated to used
    }

    /**
     * 條漫：[page]（鑰匙是 [key]）和上一張圖 [above] 之間被切開的字，兩張各自只讀得到半句。
     * 把兩張靠接縫的地方接起來再讀、再翻一次，另外存起來；之後 [render] 兩張圖時，用它取代各自翻的那半句。
     * 沒有這種字、兩張圖接不起來、或試過了，就什麼都不做：兩張圖維持各翻各的，和沒有這個功能時一樣。
     * [language] 要和算兩張圖的鑰匙時用的一樣。
     */
    suspend fun join(
        above: PageAbove,
        key: String,
        language: SourceLanguage,
        page: PageTranslation,
        manga: Long? = null,
    ) {
        val band = band(above, key, language, page, manga) ?: return
        translating.withLock {
            if (cached(band.key, manga, language) != null) return@withLock
            withContext(Dispatchers.Default) {
                // 這句話是從上一張圖開始的，所以前文也是上一張的。不算進哪一頁的速度紀錄，另外加總
                val started = Timings.now()
                val (blocks, terms) = patiently({ true }) {
                    // 接縫上的字可能還是不完整的，也可能不會被採用：不拿來學狀聲詞
                    translate(band.blocks, language, manga, listOf(above.translation), timing = null, learns = false)
                }
                val seam = PageTranslation(band.joined.pixels.width, band.joined.pixels.height, blocks, terms)
                val replaces = Seam.replaces(blocks, above.translation, page, band.joined.above)
                saveSeam(above, key, language, page, band, seam.takeIf { replaces })
                timings.seamTranslated(Timings.now() - started)
            }
        }
    }

    /**
     * 把上一張圖的最下面和這一張的最上面接起來讀一次，挑出被接縫切開的字。沒有東西要接、或試過了回傳 null；
     * 看過圖才知道接不起來的（不是同一條切出來的、讀不到那句話）也是，並且記下來不用再試。
     */
    private suspend fun band(
        above: PageAbove,
        key: String,
        language: SourceLanguage,
        page: PageTranslation,
        manga: Long?,
    ): Band? {
        val upper = Seam.Edge.bottom(above.translation)
        val lower = Seam.Edge.top(page)
        val seam = Seam.key(above.key, key)
        if (!Seam.isOpen(upper, lower) || cached(seam, manga, language) != null) return null
        return cpu.withLock {
            withContext(Dispatchers.Default) {
                val started = SystemClock.elapsedRealtime()
                val (rowsAbove, rowsBelow) = Seam.rows(upper, lower)
                val first = above.bottom(rowsAbove)?.pixels(upper.width, rowsAbove) ?: return@withContext null
                val second = above.top(rowsBelow)?.pixels(lower.width, rowsBelow) ?: return@withContext null
                val joined = Seam.join(first, second)
                // 一般漫畫相鄰的兩頁對不起來：不用讀
                val blocks = if (Seam.continues(joined)) {
                    val read = pageReader(language, timing = null).read(joined.pixels)
                        .filterNot { leavesAlone(joined.pixels, it, language) }
                    // 這一帶自己的上下緣也可能切到字，那種還是不完整的
                    val cut = CutText.find(joined.pixels, read).let { it.top + it.bottom }
                    Seam.select(read.filterNot { it.box in cut }, upper, lower, joined.above)
                } else {
                    emptyList()
                }
                Log.i(TAG, "${blocks.size} blocks across a seam: OCR ${SystemClock.elapsedRealtime() - started} ms")
                timings.seamRead(SystemClock.elapsedRealtime() - started)
                val band = Band(seam, joined, blocks)
                if (blocks.isEmpty()) saveSeam(above, key, language, page, band, null)
                band.takeIf { blocks.isNotEmpty() }
            }
        }
    }

    /**
     * [result] 是接縫上翻出來的句子：畫在接起來的那一帶上，改到的地方從接縫切開，上半存給上一張圖、下半存給這一張，
     * 各自顯示時貼上，取代那張圖自己翻的半句（見 [render]）。字後面是圖畫的只用簡單的補法。
     * null 是沒有東西可以換（接不起來、讀不到、或換上去會漏掉一行）：照樣記下試過了，兩張圖維持原樣。
     */
    private fun saveSeam(
        above: PageAbove,
        key: String,
        language: SourceLanguage,
        page: PageTranslation,
        band: Band,
        result: PageTranslation?,
    ) {
        if (!isCurrent(above.key, language) || !isCurrent(key, language)) return
        val before = band.joined.pixels
        val strips = result?.let {
            val drawn = renderer.render(Pixels(before.width, before.height, before.argb.copyOf()), it)
            val after = drawn.toPixels().also { drawn.recycle() }
            Seam.strips(before, after, band.joined.above, above.translation.height)
        }

        // 有檔案就代表那一邊被切到的半句由接縫上的取代：那一邊有半句時，就算一個點都沒改到也要留一個空的
        fun write(file: File, patches: List<Patch>?, replaces: Boolean) {
            if (patches == null || (patches.isEmpty() && !replaces)) file.delete() else PatchFile.write(file, patches)
        }
        try {
            val upper = above.translation
            write(stripFile(above.key, top = false), strips?.first, upper.blocks.any { it.box in upper.cutBottom })
            write(stripFile(key, top = true), strips?.second, page.blocks.any { it.box in page.cutTop })
            // 最後才記下試過了：中途被關掉的話下次重做
            save(band.key, result ?: PageTranslation(before.width, before.height, emptyList()))
        } catch (e: IOException) {
            Log.w(TAG, "Cannot save the seam", e)
        }
    }

    /** 這一頁靠上緣（或下緣）的接縫換上的譯文：和補好的背景一樣是幾塊圖。 */
    private fun stripFile(key: String, top: Boolean) = File(cacheDirectory, if (top) "$key.top" else "$key.bottom")

    /** 沒有換上的是 null。 */
    private fun strip(key: String, top: Boolean): List<Patch>? = try {
        PatchFile.read(stripFile(key, top))
    } catch (e: IOException) {
        Log.w(TAG, "Cannot read the seam", e)
        null
    }

    /**
     * 畫這一頁時用到、但後來才會有的東西（接縫上的譯文、補好的背景）現在的狀態；都沒有是 0。
     * 畫的時候記下這個數字，之後不一樣了就是該重畫。
     */
    fun version(key: String): Long =
        listOf(stripFile(key, true), stripFile(key, false), patchFile(key)).sumOf { it.lastModified() }

    /**
     * 簡轉繁會把人名裡的字也換掉（里奈 → 裡奈），換回對照表寫的。
     * 譯名是轉成簡體才給模型的（見 [prompted]），它照抄的簡體轉回來也可能和表上的不一樣，一起換。
     */
    private fun toTaiwan(target: String, terms: List<Term>): String {
        fun convert(text: String) = TaiwanTerms.toTaiwan(converter.s2twp(text))
        return terms.fold(convert(target)) { text, term ->
            setOf(convert(term.target), convert(converter.t2s(term.target))).fold(text) { changed, written ->
                changed.replace(written, term.target)
            }
        }
    }

    /** 給模型看的對照表：輸出簡體的模型，譯名先轉成簡體（存進結果、顯示給使用者的仍然是表上寫的）。 */
    private fun prompted(terms: List<Term>, format: PromptFormat): List<Term> =
        if (format.simplifiedOutput) terms.map { it.copy(target = converter.t2s(it.target)) } else terms

    private suspend fun translate(
        spec: LlmSpec,
        language: SourceLanguage,
        lines: List<String>,
        previous: List<PageTranslation>,
        terms: List<Term>,
        timing: Timings.Record?,
    ): List<String> {
        if (lines.isEmpty()) return emptyList()
        val history = previous.takeLast(HISTORY_PAGES).flatMap { page ->
            page.blocks.map { TranslatedLine(it.source, it.raw) }
        }
        val shown = prompted(terms, spec.format)
        return try {
            generate(spec, language, lines, history, shown, timing)
        } catch (e: NpuException) {
            // NPU 中途出錯：這個模型接下來都改用 CPU，這一頁重翻
            Log.w(TAG, "NPU failed, using CPU", e)
            npu.report("${spec.name}: ${e.message}")
            npuRejected += spec.id
            unloadLlm()
            generate(spec, language, lines, history, shown, timing)
        }
    }

    private suspend fun generate(
        spec: LlmSpec,
        language: SourceLanguage,
        lines: List<String>,
        history: List<TranslatedLine>,
        terms: List<Term>,
        timing: Timings.Record?,
    ): List<String> {
        val model = llm(spec, language, timing)
        val onNpu = llm?.onNpu == true
        suspend fun run(): List<String> {
            val started = Timings.now()
            // 在 NPU 上出錯、改用 CPU 重翻時，留著 NPU 那一次的供電模式
            val power = llm?.power?.mode
            timing?.update {
                backend = if (onNpu) {
                    "npu"
                } else if (spec.remote) {
                    "cloud"
                } else {
                    "cpu"
                }
                if (power != null) this.power = power
            }
            try {
                return model.translate(lines, history, terms, language, timing)
            } finally {
                val celsius = timing?.let { heat.batteryC() }
                timing?.update {
                    llmMs += Timings.now() - started
                    batteryC = celsius
                    backend = if (npuRequests > 0 && !onNpu) {
                        "npu+cpu"
                    } else if (onNpu) {
                        "npu"
                    } else if (spec.remote) {
                        "cloud"
                    } else {
                        "cpu"
                    }
                }
            }
        }
        // 在 NPU 上或送到雲端翻的時候處理器是空的：不佔著它，文字辨識和補背景可以同時做
        if (onNpu || spec.remote) return run()
        return cpu.withLlmTiming(timing) { run() }
    }

    private suspend inline fun <T> Mutex.withLlmTiming(timing: Timings.Record?, action: () -> T): T {
        val waiting = Timings.now()
        var acquired = false
        try {
            return withLock {
                acquired = true
                timing?.update { llmWaitMs += Timings.now() - waiting }
                action()
            }
        } finally {
            if (!acquired) timing?.update { llmWaitMs += Timings.now() - waiting }
        }
    }

    /** 背景還沒補好時先用簡單的補法，不讓讀者等。 */
    fun render(key: String, bitmap: Bitmap, translation: PageTranslation): Bitmap {
        val pixels = bitmap.toPixels()
        // 被切成兩張圖的句子接起來翻好了（見 [join]）：貼上去，這一頁自己翻的那半句就不畫
        val top = strip(key, top = true)
        val bottom = strip(key, top = false)
        Seam.paste(pixels, top.orEmpty() + bottom.orEmpty())
        val own = translation.copy(blocks = Seam.own(translation, top != null, bottom != null))
        return renderer.render(pixels, own, patches(key).orEmpty())
    }

    private fun patchFile(key: String) = File(cacheDirectory, "$key.patches")

    private fun patches(key: String): List<Patch>? = try {
        if (settings.repairBackground.value) PatchFile.read(patchFile(key)) else null
    } catch (e: IOException) {
        Log.w(TAG, "Cannot read the background", e)
        null
    }

    /** 翻好了，但背景還沒補（例如補到一半翻走，或之前關掉這個功能）。 */
    fun needsRepair(key: String, page: PageTranslation): Boolean =
        settings.repairBackground.value && page.blocks.isNotEmpty() && !patchFile(key).exists()

    /** 補好 [page] 的背景並存起來（別的地方先補好了就直接用）。回傳有沒有補了什麼。[decode] 和 [read] 的相同。 */
    suspend fun repair(
        key: String,
        page: PageTranslation,
        timing: Timings.Record? = null,
        decode: () -> Bitmap?,
    ): Boolean = repairing.withLock {
        if (!needsRepair(key, page)) return@withLock !patches(key).isNullOrEmpty()
        withContext(Dispatchers.Default) {
            val started = SystemClock.elapsedRealtime()
            try {
                val pixels = decode()?.toPixels() ?: return@withContext false
                // 一塊要一兩秒：讀者翻走了就停在這裡，有更急的工作（讀字）也能插進來
                val patches = renderer.holes(pixels, page).map { hole ->
                    cpu.withLock { Patch(hole.left, hole.top, inpainter().fill(hole.image, hole.mask)) }
                }
                PatchFile.write(patchFile(key), patches)
                timing?.update { this.patches = patches.size }
                Log.i(TAG, "${patches.size} patches: ${SystemClock.elapsedRealtime() - started} ms")
                patches.isNotEmpty()
            } catch (e: OrtException) {
                Log.w(TAG, "Cannot repair the background", e)
                false
            } catch (e: IOException) {
                Log.w(TAG, "Cannot save the background", e)
                false
            } finally {
                timing?.update { repairMs = (repairMs ?: 0) + Timings.now() - started }
            }
        }
    }

    private fun inpainter() = inpainter ?: MiGan(asset("migan_fp16.onnx"), THREADS).also { inpainter = it }

    private fun asset(name: String) = context.assets.open("vision/$name").use { it.readBytes() }

    fun clearCache() {
        store.clear()
        readings.evictAll()
    }

    /** 放掉模型佔用的記憶體；下次翻譯時會再載入。 */
    suspend fun unload() {
        translating.withLock { unloadLlm() }
        cpu.withLock {
            // 文字辨識在 NPU 上時留著：佔的記憶體不多，而關閉 NPU 上的模型曾經讓 NPU 那一端中斷
            readers.entries.filterNot { it.value.onNpu }.forEach { unloadReader(it.key) }
            bubbles?.close()
            bubbles = null
            inpainter?.close()
            inpainter = null
        }
        repairing.withLock { trimPatches() }
    }

    /** 補好的背景是圖片，看得多了會佔不少空間：太多時刪掉最舊的，再看到那一頁時重補。譯文都留著。 */
    private fun trimPatches() {
        var total = 0L
        cacheDirectory.listFiles { file -> file.extension == "patches" }.orEmpty()
            .sortedByDescending { it.lastModified() }
            .forEach { file ->
                total += file.length()
                if (total > MAX_PATCHES_BYTES) file.delete()
            }
    }

    private fun unloadLlm() {
        llm?.let {
            it.llm.close()
            if (it.onNpu) npu.inactive(it.name)
        }
        llm = null
    }

    private fun unloadReader(language: SourceLanguage) {
        readers.remove(language)?.close()
    }

    /** NPU 現在是給日文的文字辨識用的（見 [NpuPlan.ocrOwnsNpu]）。 */
    private val ocrOwnsNpu get() = NpuPlan.ocrOwnsNpu(
        japaneseReady = isReady(SourceLanguage.JAPANESE),
        enabled = settings.useNpu.value && npu.isUsable,
        paddle = settings.ocr(SourceLanguage.JAPANESE).value.paddle != null,
        japaneseModel = settings.model(SourceLanguage.JAPANESE).value.file.name,
    )

    private fun wantsNpu(spec: LlmSpec, language: SourceLanguage) =
        !spec.remote && settings.useNpu.value && npu.isUsable && spec.id !in npuRejected &&
            NpuPlan.supportsFormat(spec.file.name) &&
            // NPU 給了日文的文字辨識時，其他語言的翻譯不去搶，用 CPU
            (language == SourceLanguage.JAPANESE || !ocrOwnsNpu)

    private fun usesNpu(spec: LlmSpec, language: SourceLanguage) =
        wantsNpu(spec, language) && npu.claim(Npu.User.TRANSLATION)

    private fun pageReader(language: SourceLanguage, timing: Timings.Record?): PageReader {
        val spec = settings.ocr(language).value
        // 翻譯花的時間比文字辨識多得多，而兩個不能一起放上 NPU（見 Npu.claim）：翻譯模型能用就讓給它。
        // 韓文、英文的文字辨識都用 CPU
        val onNpu = language == SourceLanguage.JAPANESE && ocrOwnsNpu && npu.claim(Npu.User.OCR)
        val loaded = readers[language]?.takeIf { it.id == spec.id && it.onNpu == onNpu } ?: run {
            unloadReader(language)
            LoadedReader(spec, onNpu).also { readers[language] = it }
        }
        return PageReader(loaded.reader, rereadsVertical(language)) {
            val started = Timings.now()
            findBubbles(it).also { timing?.update { bubbleMs += Timings.now() - started } }
        }
    }

    private fun findBubbles(image: Pixels): Bubbles? {
        if (!settings.detectBubbles.value) return null
        return try {
            val detector = bubbles
                ?: BubbleDetector(OrtModel(asset("ascon-bubble-tiny-int8.onnx"), THREADS)).also { bubbles = it }
            detector.detect(image)
        } catch (e: OrtException) {
            Log.w(TAG, "Cannot look for bubbles", e)
            null
        }
    }

    private fun llm(spec: LlmSpec, language: SourceLanguage, timing: Timings.Record?): LocalLlm {
        if (spec.remote) return cloudLlm(spec)
        val onNpu = usesNpu(spec, language)
        if (!onNpu && wantsNpu(spec, language)) npu.report(context.getString(R.string.mihonai_npu_taken))
        val loaded = llm?.takeIf { it.id == spec.id && it.onNpu == onNpu }
        // 供電模式只在載入時決定，要換就得卸掉重新載入
        val chosen = settings.npuPower.value
        val power = if (onNpu) chosen ?: autoPower(spec) else null
        val before = loaded?.power
        val keeps = before == null || power == null || (spec.id to power) in powerRejected ||
            !NpuPower.reloads(before, power, chosen != null, patient)
        if (loaded != null && keeps) return loaded.llm
        val started = Timings.now()
        try {
            return loadLlm(spec, power, before)
        } finally {
            timing?.update { llmLoadMs += Timings.now() - started }
        }
    }

    /** 雲端 API 不用載入；設定改了就換一個。手機上原本載入的模型先放掉，記憶體留給文字辨識和補背景。 */
    private fun cloudLlm(spec: LlmSpec): LocalLlm {
        val config = settings.cloud.value
        llm?.takeIf { it.cloud == config }?.let { return it.llm }
        unloadLlm()
        return LocalLlm(CloudGenerator(config), spec.format).also {
            llm =
                LoadedLlm(spec.id, spec.name, null, it, config)
        }
    }

    /** 供電選自動時現在該用哪一種：大模型固定一種，其他看電池溫度。 */
    private fun autoPower(spec: LlmSpec): NpuPower {
        val big = NpuPlan.isBig(models.file(spec.file).length())
        val limits = settings.heat.value
        return NpuPower.auto(if (big) null else heat.batteryC(), big, limits.balancedAt, limits.saverAt)
    }

    /** 這一段裡的翻譯有沒有人在等（見 [patient]）。 */
    private inline fun <T> patiently(noinline value: () -> Boolean, action: () -> T): T {
        patient = value
        try {
            return action()
        } finally {
            patient = { false }
        }
    }

    /**
     * [power]：放上 NPU 時用的供電模式；null 是用 CPU。
     * [before]：只是為了換供電模式而重新載入時，原本用的那一種：新的載不起來就照原本的，不要因此整個改用 CPU。
     */
    private fun loadLlm(spec: LlmSpec, power: NpuPower?, before: NpuPower? = null): LocalLlm {
        unloadLlm()
        val memory = ActivityManager.MemoryInfo()
        context.getSystemService<ActivityManager>()!!.getMemoryInfo(memory)
        if (memory.totalMem < spec.minimumRam) throw NotEnoughMemoryException()
        val file = models.file(spec.file)
        if (power != null) {
            val errors = ArrayList<String>()
            // 要的那一種載不起來，就試原本用的、再試全速（加入供電模式之前一直用的），都不行才改用 CPU：
            // 大模型在 CPU 上慢到不能用，不能因為一種模式不行就整個放棄 NPU
            val attempts = listOfNotNull(power, before, NpuPower.FULL).distinct()
                .filterNot { (spec.id to it) in powerRejected }.ifEmpty { listOf(NpuPower.FULL) }
            for (each in attempts) {
                try {
                    val generator = GenieXGenerator.load(context, npu, file, LocalLlm.CONTEXT_SIZE, each)
                    npu.active(spec.name)
                    Log.i(TAG, "${spec.name} on the NPU: ${each.mode}")
                    // 換了一種才載起來的也要讓人知道
                    if (errors.isNotEmpty()) {
                        npu.report(
                            "${spec.name}: ${errors.joinToString("; ")}; using ${each.mode}",
                        )
                    }
                    return LocalLlm(generator, spec.format).also { llm = LoadedLlm(spec.id, spec.name, each, it) }
                } catch (e: NpuException) {
                    Log.w(TAG, "Cannot use the NPU for ${spec.name} (${each.mode})", e)
                    powerRejected += spec.id to each
                    errors += "${each.mode}: ${e.message}"
                    // 卡住了再試也沒有用
                    if (npu.isHung) break
                }
            }
            npu.report("${spec.name}: ${errors.joinToString("; ")}")
            npuRejected += spec.id
        }
        // 卡在 NPU 上的那一份釋放不掉，記憶體不夠再載入一份的話，整個 App 會被系統關掉
        if (npu.isHung && (NpuPlan.isBig(file.length()) || memory.availMem < file.length() + SPARE_MEMORY)) {
            throw NpuStuckException()
        }
        val generator = CpuGenerator.load(file, LocalLlm.CONTEXT_SIZE)
        return LocalLlm(generator, spec.format).also { llm = LoadedLlm(spec.id, spec.name, null, it) }
    }

    private fun save(key: String, translation: PageTranslation) {
        // 先寫暫存檔再改名：寫到一半被關掉也不會留下壞掉的快取
        val temporary = File(cacheDirectory, "$key.tmp")
        temporary.writeText(json.encodeToString(PageTranslation.serializer(), translation))
        if (temporary.renameTo(cacheFile(key))) store.saved(key)
    }

    private fun cacheFile(key: String) = File(cacheDirectory, "$key.json")

    /** [power]：在 NPU 上的話是載入時用的供電模式；null 是在 CPU 上。[cloud]：是雲端 API 的話，當時的設定。 */
    private class LoadedLlm(
        val id: String,
        val name: String,
        val power: NpuPower?,
        val llm: LocalLlm,
        val cloud: CloudConfig? = null,
    ) {
        val onNpu get() = power != null
    }

    private inner class LoadedReader(spec: OcrSpec, val onNpu: Boolean) : AutoCloseable {
        val id = spec.id
        private val parts = ArrayList<AutoCloseable>()
        val reader: LineReader = spec.paddle?.let { paddle(spec.id, it) } ?: keep(MlKitReader(context))

        private fun <T : AutoCloseable> keep(part: T): T = part.also(parts::add)

        private fun paddle(id: String, spec: PaddleSpec): LineReader {
            val detection = keep(OrtModel(models.file(spec.detection), THREADS))
            val recognition = keep(OrtModel.recognition(models.file(spec.recognition), THREADS))
            val npuOcr = if (onNpu) {
                val directory = File(context.filesDir, "ai-npu")
                val files = models.file(spec.detection) to models.file(spec.recognition)
                NpuOcr(npu, QnnCompiler(context), directory, id, files.first, files.second, detection, recognition)
            } else {
                null
            }
            npuOcr?.let(::keep)
            return PaddleReader(
                PaddleOcr(
                    npuOcr?.detection ?: detection,
                    npuOcr?.recognition ?: recognition,
                    PaddleKeys.load(spec.keys.name, models.file(spec.keys).readText()),
                    spec.params,
                ),
            )
        }

        // 後開的先關
        override fun close() = parts.asReversed().forEach { it.close() }
    }

    companion object {
        private const val TAG = "MihonAI"

        /** 前文最多用前面幾頁的（實際帶幾句看 PromptFormat.historyLines）。 */
        const val HISTORY_PAGES = 4
        private val THREADS = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
        private const val SPARE_MEMORY = 700_000_000L
        private const val READINGS = 16
        private const val MAX_PATCHES_BYTES = 300_000_000L

        /** 辨識、分段或提示的做法改變、舊結果不該再用時加一。 */
        private const val CACHE_VERSION = 1

        private val json = Json { ignoreUnknownKeys = true }

        private fun Bitmap.toPixels(): Pixels {
            val pixels = IntArray(width * height)
            getPixels(pixels, 0, width, 0, 0, width, height)
            return Pixels(width, height, pixels)
        }

        /** 見 [TranslationEngine.setup]。 */
        internal fun setup(
            model: String,
            ocr: OcrSpec,
            reread: Boolean,
            plain: Boolean,
            language: SourceLanguage,
        ): String {
            // 預設的選擇不寫出來：之前翻好的快取才能繼續用
            val reader = if (ocr == ModelCatalog.mangaOcr) "" else "-${ocr.id}"
            val part = if (plain) "-plain" else ""
            val again = if (reread) "-reread" else ""
            // 日文也不寫。同一組模型翻別的語言時，接行的方式和提示都不一樣，要分開存
            val source = if (language == SourceLanguage.JAPANESE) "" else "-${language.code}"
            return "$model$reader$again$part$source-v$CACHE_VERSION"
        }

        /**
         * 見 [TranslationEngine.key]。[keys] 的第一把是現在的設定，其餘只差在翻譯模型。
         * 現在的翻過就用現在的；不然用其他裡面最近存的、而且還 [usable] 的那一把；都沒有就是現在的（等一下要翻）。
         * [savedAt]：那把鑰匙的結果是什麼時候存的，沒有是 null。
         */
        internal fun slot(keys: List<String>, savedAt: (String) -> Long?, usable: (String) -> Boolean): String {
            val current = keys.first()
            if (savedAt(current) != null) return current
            return keys.drop(1).mapNotNull { key -> savedAt(key)?.let { key to it } }
                .sortedByDescending { it.second }
                .firstOrNull { usable(it.first) }?.first ?: current
        }

        /** 見 [reusesOtherSetup]。[keys]：一張圖用同一個語言翻過的每一把鑰匙；[current] 是現在的設定的那一把。 */
        internal fun reuses(current: String, keys: List<String>): Boolean = keys.isNotEmpty() && current !in keys

        /** 大小對的話取出像素。不管對不對都回收：條漫的一張圖可以有上百 MB。 */
        private fun Bitmap.pixels(width: Int, height: Int): Pixels? =
            (if (this.width == width && this.height == height) toPixels() else null).also { recycle() }

        private fun normalized(text: String) = text.filter { it.isLetterOrDigit() }.lowercase()

        /**
         * 整頁（[texts]）都沒有原文的字，例如本來就是中文：不用翻。
         * 日文配上也會翻其他語言的模型時照舊整頁都翻：一直都是這樣，
         * 來源沒有標示語言、被當成日文的韓文和英文漫畫也才翻得到。
         */
        internal fun skips(language: SourceLanguage, japaneseOnly: Boolean, texts: Collection<String>): Boolean =
            (language != SourceLanguage.JAPANESE || japaneseOnly) && texts.none(language::isIn)

        /** 頁碼、單獨的標點、只有一個假名的狀聲詞碎片不翻。韓文一個音節就可以是一句話（네、왜？）。 */
        internal fun isWorthTranslating(text: String, language: SourceLanguage = SourceLanguage.JAPANESE): Boolean {
            val letters = text.filter { it.isLetter() }
            return letters.length >= 2 || letters.any {
                Character.isIdeographic(it.code) || (language == SourceLanguage.KOREAN && it in '\uAC00'..'\uD7A3')
            }
        }
    }
}
