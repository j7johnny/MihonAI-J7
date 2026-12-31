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
import mihonai.translation.llm.CpuGenerator
import mihonai.translation.llm.LocalLlm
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
import mihonai.translation.npu.NpuStuckException
import mihonai.translation.npu.QnnCompiler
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
 * 整頁漫畫的地端翻譯：找字、讀字（ONNX Runtime）→ 翻譯（llama.cpp，CPU 或 NPU）→ 台灣用語（OpenCC）→ 畫回原圖。
 * 全部在手機上執行；圖片和文字不會離開裝置。
 */
class TranslationEngine(private val context: Context, scope: CoroutineScope) {

    val settings = TranslationSettings(context)
    val models = ModelManager(context, scope)

    val glossaries = GlossaryStore(context)

    val npu = Npu(context)
    val timings = Timings()

    private val converter = OpenCC(context.assets)
    private val renderer = PageRenderer()

    /*
     * 翻譯在 NPU 上時處理器是空的：一頁在翻譯，同時可以先讀下一頁的字、補上一頁的背景，所以各用各的鎖。
     * 需要兩把以上時照這個順序拿：repairing → translating → cpu。
     */

    /** 拿著才能用 [llm]。 */
    private val translating = Mutex()

    /** 會用滿處理器的工作一次只做一件，互搶只會更慢。拿著才能用 [reader]、[bubbles]、[inpainter]。 */
    private val cpu = Mutex()

    /** 同一頁的背景不要補兩次。 */
    private val repairing = Mutex()

    private var reader: LoadedReader? = null
    private var llm: LoadedLlm? = null
    private var bubbles: BubbleDetector? = null
    private var inpainter: MiGan? = null

    /** 讀好字、還沒翻的頁。讀者翻走又翻回來時也不用重讀。 */
    private val readings = LruCache<String, Reading>(READINGS)

    private class Reading(val width: Int, val height: Int, val blocks: List<TextBlock>)

    /** 這次開 App 在 NPU 上失敗過的模型，直接用 CPU。 */
    private val npuRejected: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val cacheDirectory get() = File(context.filesDir, "ai-translation").apply { mkdirs() }

    val isSupported: Boolean get() = LocalLlm.isSupported

    fun isReady(): Boolean =
        isSupported && models.isInstalled(settings.ocr.value) && models.isInstalled(settings.model.value)

    /** 圖片內容＋模型決定快取的鑰匙：同一張圖不管從哪個來源、哪個章節打開都不用重翻。 */
    fun key(image: ByteArray): String {
        val hash = MessageDigest.getInstance("SHA-256").digest(image).joinToString("") { "%02x".format(it) }
        return "$hash-$setup"
    }

    /** 目前的模型組合。換了就是不同的譯文，要重新翻。 */
    val setup: String get() {
        val ocr = settings.ocr.value
        // 預設的選擇不寫出來：之前翻好的快取才能繼續用
        val reader = if (ocr == ModelCatalog.mangaOcr) "" else "-${ocr.id}"
        val part = if (settings.skipArtwork.value) "-plain" else ""
        val again = if (rereadsVertical) "-reread" else ""
        return "${settings.model.value.id}$reader$again$part-v$CACHE_VERSION"
    }

    private val rereadsVertical get() = settings.rereadVertical.value && settings.ocr.value == ModelCatalog.mlKitOcr

    /** [key] 還符合現在的設定。做到一半改了設定的話，結果是新舊混合的，不能存。 */
    private fun isCurrent(key: String) = key.endsWith("-$setup")

    /** 翻好的結果。[manga] 的對照表改過、而且這一頁用得到的話，當作還沒翻。 */
    fun cached(key: String, manga: Long?): PageTranslation? = try {
        cacheFile(key).takeIf { it.exists() }
            ?.let { json.decodeFromString<PageTranslation>(it.readText()) }
            ?.takeIf { page -> page.terms == terms(manga, page.blocks.map { it.source }) }
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun terms(manga: Long?, sources: List<String>): List<Term> =
        manga?.let { glossaries.get(it).value.matching(sources) }.orEmpty()

    /** 翻譯時處理器有空，可以先讀後面幾頁（見 [read]）。 */
    val canReadAhead: Boolean get() = wantsNpu(settings.model.value)

    /**
     * 先把一頁的字讀好，之後 [translate] 就不用等。
     * [decode] 需要圖片時才會呼叫；回傳 null 代表這張圖不能翻（例如動畫），這裡也回傳 false。
     */
    suspend fun read(key: String, timing: Timings.Record? = null, decode: () -> Bitmap?): Boolean =
        reading(key, timing, decode) != null

    private suspend fun reading(key: String, timing: Timings.Record?, decode: () -> Bitmap?): Reading? {
        // 選項改了，讀出來的分段會不同
        val id = "$key-${settings.detectBubbles.value}"
        readings[id]?.let { return it }
        return cpu.withLock {
            readings[id]?.let { return@withLock it }
            withContext(Dispatchers.Default) {
                val decoding = Timings.now()
                val bitmap = decode()
                timing?.update { decodeMs += Timings.now() - decoding }
                val pixels = bitmap?.toPixels() ?: return@withContext null
                val started = SystemClock.elapsedRealtime()
                val allBlocks = pageReader(timing).read(pixels)
                val ocrElapsed = Timings.now() - started
                val blocks = allBlocks.filterNot { settings.skipArtwork.value && renderer.isOnArtwork(pixels, it) }
                timing?.update {
                    width = pixels.width
                    height = pixels.height
                    this.blocks = blocks.size
                    ocrMs += ocrElapsed
                }
                Log.i(TAG, "${blocks.size} blocks: OCR ${SystemClock.elapsedRealtime() - started} ms")
                Reading(pixels.width, pixels.height, blocks).also { if (isCurrent(key)) readings.put(id, it) }
            }
        }
    }

    /**
     * 載入翻譯模型要好幾秒：第一頁還在讀字時就先開始。
     * 只對翻過的漫畫這樣做，本來就是中文的不需要翻譯模型，不要白白佔用記憶體。
     */
    suspend fun warmUp(manga: Long?, timing: Timings.Record? = null) {
        if (manga == null || !glossaries.get(manga).value.translated) return
        translating.withLock {
            withContext(Dispatchers.Default) {
                try {
                    llm(settings.model.value, timing)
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
     * 翻譯一頁並存進快取。同一時間只翻一頁。[decode] 和 [read] 的相同。
     * [manga]：用哪一部的人名對照表。[previous]：前一頁的結果，讓人名和語氣接得上。
     * 背景還沒補，之後再呼叫 [repair]。
     */
    suspend fun translate(
        key: String,
        manga: Long? = null,
        previous: PageTranslation? = null,
        timing: Timings.Record? = null,
        decode: () -> Bitmap?,
    ): PageTranslation? {
        cached(key, manga)?.let { return it }
        val reading = reading(key, timing, decode) ?: return null
        return translating.withLlmTiming(timing) {
            cached(key, manga)?.let { return@withLlmTiming it }
            withContext(Dispatchers.Default) {
                // 用語字典第一次載入要零點幾秒，趁模型在翻譯時準備好
                launch { converter.warmUp() }
                translate(key, reading, manga, previous, timing)
            }
        }
    }

    private suspend fun translate(
        key: String,
        reading: Reading,
        manga: Long?,
        previous: PageTranslation?,
        timing: Timings.Record?,
    ): PageTranslation {
        val spec = settings.model.value
        val started = SystemClock.elapsedRealtime()
        val hasKana = reading.blocks.any { block -> block.text.any(::isKana) }
        val wanted = if (spec.format.japaneseOnly && !hasKana) {
            emptyList()
        } else {
            reading.blocks.filter { isWorthTranslating(it.text) }
        }
        val terms = terms(manga, wanted.map { it.text })
        timing?.update {
            width = reading.width
            height = reading.height
            blocks = reading.blocks.size
            lines = wanted.size
            sourceChars = wanted.sumOf { it.text.length }
            model = spec.id
        }
        val targets = translate(spec, wanted.map { it.text }, previous, terms, timing)
        Log.i(TAG, "${wanted.size} blocks: LLM ${SystemClock.elapsedRealtime() - started} ms")
        // 模型照抄的（英文招牌、記號）不用重畫，保留原圖比較好看
        val changed = wanted.zip(targets).filter { (block, target) -> normalized(target) != normalized(block.text) }
        val translated = changed.map { (block, target) ->
            TranslatedBlock(
                source = block.text,
                target = toTaiwan(target, terms),
                raw = target,
                box = block.box,
                vertical = block.vertical,
                lines = block.corners,
                bubble = block.bubble,
            )
        }
        if (manga != null && translated.isNotEmpty()) glossaries.observe(manga, wanted.map { it.text })
        // 只記留下來的句子用到的對照，之後 [cached] 才比得出對照表有沒有改過
        val used = terms.filter { term -> translated.any { term.source in it.source } }
        return PageTranslation(reading.width, reading.height, translated, used).also {
            if (isCurrent(key)) save(key, it)
            timing?.update { pipelineEnd = Timings.now() }
        }
    }

    /** 簡轉繁會把人名裡的字也換掉（里奈 → 裡奈），換回對照表寫的。 */
    private fun toTaiwan(target: String, terms: List<Term>): String {
        val converted = TaiwanTerms.toTaiwan(converter.s2twp(target))
        return terms.fold(converted) { text, term ->
            text.replace(TaiwanTerms.toTaiwan(converter.s2twp(term.target)), term.target)
        }
    }

    private suspend fun translate(
        spec: LlmSpec,
        lines: List<String>,
        previous: PageTranslation?,
        terms: List<Term>,
        timing: Timings.Record?,
    ): List<String> {
        if (lines.isEmpty()) return emptyList()
        val history = previous?.blocks.orEmpty().map { TranslatedLine(it.source, it.raw) }
        return try {
            generate(spec, lines, history, terms, timing)
        } catch (e: NpuException) {
            // NPU 中途出錯：這個模型接下來都改用 CPU，這一頁重翻
            Log.w(TAG, "NPU failed, using CPU", e)
            npu.report("${spec.name}: ${e.message}")
            npuRejected += spec.id
            unloadLlm()
            generate(spec, lines, history, terms, timing)
        }
    }

    private suspend fun generate(
        spec: LlmSpec,
        lines: List<String>,
        history: List<TranslatedLine>,
        terms: List<Term>,
        timing: Timings.Record?,
    ): List<String> {
        val model = llm(spec, timing)
        val onNpu = llm?.onNpu == true
        suspend fun run(): List<String> {
            val started = Timings.now()
            timing?.update { backend = if (onNpu) "npu" else "cpu" }
            try {
                return model.translate(lines, history, terms, timing)
            } finally {
                timing?.update {
                    llmMs += Timings.now() - started
                    backend = if (npuRequests > 0 && !onNpu) {
                        "npu+cpu"
                    } else if (onNpu) {
                        "npu"
                    } else {
                        "cpu"
                    }
                }
            }
        }
        if (onNpu) return run()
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
    fun render(key: String, bitmap: Bitmap, translation: PageTranslation): Bitmap =
        renderer.render(bitmap.toPixels(), translation, patches(key).orEmpty())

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
        cacheDirectory.listFiles()?.forEach { it.delete() }
        readings.evictAll()
    }

    /** 放掉模型佔用的記憶體；下次翻譯時會再載入。 */
    suspend fun unload() {
        translating.withLock { unloadLlm() }
        cpu.withLock {
            // 文字辨識在 NPU 上時留著：佔的記憶體不多，而關閉 NPU 上的模型曾經讓 NPU 那一端中斷
            if (reader?.onNpu != true) unloadReader()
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

    private fun unloadReader() {
        reader?.close()
        reader = null
    }

    private fun wantsNpu(spec: LlmSpec) =
        settings.useNpu.value && npu.isUsable && spec.id !in npuRejected && NpuPlan.supportsFormat(spec.file.name)

    private fun usesNpu(spec: LlmSpec) = wantsNpu(spec) && npu.claim(Npu.User.TRANSLATION)

    private fun pageReader(timing: Timings.Record?): PageReader {
        val spec = settings.ocr.value
        // 翻譯花的時間比文字辨識多得多，而兩個不能一起放上 NPU（見 Npu.claim）：翻譯模型能用就讓給它
        val onNpu = settings.useNpu.value && npu.isUsable &&
            spec.paddle != null && !NpuPlan.supportsFormat(settings.model.value.file.name) &&
            npu.claim(Npu.User.OCR)
        val loaded = reader?.takeIf { it.id == spec.id && it.onNpu == onNpu } ?: run {
            unloadReader()
            LoadedReader(spec, onNpu).also { reader = it }
        }
        return PageReader(loaded.reader, rereadsVertical) {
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

    private fun llm(spec: LlmSpec, timing: Timings.Record?): LocalLlm {
        val onNpu = usesNpu(spec)
        if (!onNpu && wantsNpu(spec)) npu.report(context.getString(R.string.mihonai_npu_taken))
        llm?.let { if (it.id == spec.id && it.onNpu == onNpu) return it.llm }
        val started = Timings.now()
        try {
            return loadLlm(spec, onNpu)
        } finally {
            timing?.update { llmLoadMs += Timings.now() - started }
        }
    }

    private fun loadLlm(spec: LlmSpec, onNpu: Boolean): LocalLlm {
        unloadLlm()
        val memory = ActivityManager.MemoryInfo()
        context.getSystemService<ActivityManager>()!!.getMemoryInfo(memory)
        if (memory.totalMem < spec.minimumRam) throw NotEnoughMemoryException()
        val file = models.file(spec.file)
        if (onNpu) {
            try {
                val generator = GenieXGenerator.load(context, npu, file, LocalLlm.CONTEXT_SIZE)
                npu.active(spec.name)
                return LocalLlm(generator, spec.format).also { llm = LoadedLlm(spec.id, spec.name, true, it) }
            } catch (e: NpuException) {
                Log.w(TAG, "Cannot use the NPU for ${spec.name}", e)
                npu.report("${spec.name}: ${e.message}")
                npuRejected += spec.id
            }
        }
        // 卡在 NPU 上的那一份釋放不掉，記憶體不夠再載入一份的話，整個 App 會被系統關掉
        if (npu.isHung && (NpuPlan.isBig(file.length()) || memory.availMem < file.length() + SPARE_MEMORY)) {
            throw NpuStuckException()
        }
        val generator = CpuGenerator.load(file, LocalLlm.CONTEXT_SIZE)
        return LocalLlm(generator, spec.format).also { llm = LoadedLlm(spec.id, spec.name, false, it) }
    }

    private fun save(key: String, translation: PageTranslation) {
        // 先寫暫存檔再改名：寫到一半被關掉也不會留下壞掉的快取
        val temporary = File(cacheDirectory, "$key.tmp")
        temporary.writeText(json.encodeToString(PageTranslation.serializer(), translation))
        temporary.renameTo(cacheFile(key))
    }

    private fun cacheFile(key: String) = File(cacheDirectory, "$key.json")

    private class LoadedLlm(val id: String, val name: String, val onNpu: Boolean, val llm: LocalLlm)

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

        internal fun isKana(c: Char) = c in '\u3041'..'\u3096' || c in '\u30A1'..'\u30FA'

        private fun normalized(text: String) = text.filter { it.isLetterOrDigit() }.lowercase()

        /** 頁碼、單獨的標點、只有一個假名的狀聲詞碎片不翻。 */
        internal fun isWorthTranslating(text: String): Boolean {
            val letters = text.filter { it.isLetter() }
            return letters.length >= 2 || letters.any { Character.isIdeographic(it.code) }
        }
    }
}
