package mihonai.translation

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import androidx.core.content.getSystemService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import mihonai.translation.llm.LocalLlm
import mihonai.translation.model.LlmSpec
import mihonai.translation.model.ModelCatalog
import mihonai.translation.model.ModelManager
import mihonai.translation.ocr.OrtModel
import mihonai.translation.ocr.PaddleKeys
import mihonai.translation.ocr.PaddleOcr
import mihonai.translation.ocr.PaddleParams
import mihonai.translation.ocr.PageReader
import mihonai.translation.ocr.Pixels
import mihonai.translation.render.PageRenderer
import mihonai.translation.text.OpenCC
import mihonai.translation.text.TaiwanTerms
import java.io.File
import java.security.MessageDigest

/** 這支手機的記憶體不夠載入選擇的模型。 */
class NotEnoughMemoryException : IllegalStateException("Not enough memory")

/**
 * 整頁漫畫的地端翻譯：找字、讀字（ONNX Runtime）→ 翻譯（llama.cpp）→ 台灣用語（OpenCC）→ 畫回原圖。
 * 全部在手機上執行；圖片和文字不會離開裝置。
 */
class TranslationEngine(private val context: Context, scope: CoroutineScope) {

    val settings = TranslationSettings(context)
    val models = ModelManager(context, scope)

    private val converter = OpenCC(context.assets)
    private val renderer = PageRenderer()
    private val mutex = Mutex()
    private var reader: LoadedReader? = null
    private var llm: LoadedLlm? = null

    private val cacheDirectory get() = File(context.filesDir, "ai-translation").apply { mkdirs() }

    val isSupported: Boolean get() = LocalLlm.isSupported

    fun isReady(): Boolean =
        isSupported && models.isInstalled(ModelCatalog.ocr) && models.isInstalled(settings.model.value)

    /** 圖片內容＋模型決定快取的鑰匙：同一張圖不管從哪個來源、哪個章節打開都不用重翻。 */
    fun key(image: ByteArray): String {
        val hash = MessageDigest.getInstance("SHA-256").digest(image).joinToString("") { "%02x".format(it) }
        return "$hash-${settings.model.value.id}-v$CACHE_VERSION"
    }

    fun cached(key: String): PageTranslation? = try {
        cacheFile(key).takeIf { it.exists() }?.let { json.decodeFromString<PageTranslation>(it.readText()) }
    } catch (_: IllegalArgumentException) {
        null
    }

    /** 翻譯一頁並存進快取。同一時間只翻一頁。 */
    suspend fun translate(key: String, bitmap: Bitmap): PageTranslation = mutex.withLock {
        cached(key)?.let { return@withLock it }
        withContext(Dispatchers.Default) {
            val spec = settings.model.value
            val started = SystemClock.elapsedRealtime()
            val blocks = pageReader().read(bitmap.toPixels())
            val read = SystemClock.elapsedRealtime()
            val hasKana = blocks.any { block -> block.text.any(::isKana) }
            val wanted = if (spec.format.japaneseOnly && !hasKana) {
                emptyList()
            } else {
                blocks.filter { isWorthTranslating(it.text) }
            }
            val targets = if (wanted.isEmpty()) emptyList() else llm(spec).translate(wanted.map { it.text })
            Log.i(
                TAG,
                "${wanted.size} blocks: OCR ${read - started} ms, LLM ${SystemClock.elapsedRealtime() - read} ms",
            )
            val translated = wanted.zip(targets) { block, target ->
                TranslatedBlock(
                    source = block.text,
                    target = TaiwanTerms.toTaiwan(converter.s2twp(target)),
                    box = block.box,
                    vertical = block.vertical,
                    lines = block.lines.map { line ->
                        List(8) { if (it % 2 == 0) line.box.xs[it / 2] else line.box.ys[it / 2] }
                    },
                )
            }
            PageTranslation(bitmap.width, bitmap.height, translated).also { save(key, it) }
        }
    }

    fun render(bitmap: Bitmap, translation: PageTranslation): Bitmap =
        renderer.render(bitmap.toPixels(), translation)

    fun clearCache() {
        cacheDirectory.listFiles()?.forEach { it.delete() }
    }

    /** 放掉模型佔用的記憶體；下次翻譯時會再載入。 */
    suspend fun unload() = mutex.withLock {
        llm?.llm?.close()
        llm = null
        reader?.close()
        reader = null
    }

    private fun pageReader(): PageReader = (
        reader ?: run {
            val spec = ModelCatalog.ocr
            val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
            val detection = OrtModel(models.file(spec.detection), threads)
            val recognition = OrtModel(models.file(spec.recognition), threads)
            val keys = PaddleKeys.parseLines(models.file(spec.keys).readText())
            LoadedReader(detection, recognition, keys).also { reader = it }
        }
        ).reader

    private fun llm(spec: LlmSpec): LocalLlm {
        llm?.let { if (it.id == spec.id) return it.llm }
        llm?.llm?.close()
        llm = null
        val memory = ActivityManager.MemoryInfo()
        context.getSystemService<ActivityManager>()!!.getMemoryInfo(memory)
        if (memory.totalMem < spec.minimumRam) throw NotEnoughMemoryException()
        return LocalLlm.load(models.file(spec.file), spec.format).also { llm = LoadedLlm(spec.id, it) }
    }

    private fun save(key: String, translation: PageTranslation) {
        // 先寫暫存檔再改名：寫到一半被關掉也不會留下壞掉的快取
        val temporary = File(cacheDirectory, "$key.tmp")
        temporary.writeText(json.encodeToString(PageTranslation.serializer(), translation))
        temporary.renameTo(cacheFile(key))
    }

    private fun cacheFile(key: String) = File(cacheDirectory, "$key.json")

    private class LoadedLlm(val id: String, val llm: LocalLlm)

    private class LoadedReader(val detection: OrtModel, val recognition: OrtModel, keys: List<String>) : AutoCloseable {
        val reader = PageReader(PaddleOcr(detection, recognition, keys, PaddleParams.MANGA))

        override fun close() {
            detection.close()
            recognition.close()
        }
    }

    companion object {
        private const val TAG = "MihonAI"

        /** 辨識、分段或提示的做法改變、舊結果不該再用時加一。 */
        private const val CACHE_VERSION = 1

        private val json = Json { ignoreUnknownKeys = true }

        private fun Bitmap.toPixels(): Pixels {
            val pixels = IntArray(width * height)
            getPixels(pixels, 0, width, 0, 0, width, height)
            return Pixels(width, height, pixels)
        }

        internal fun isKana(c: Char) = c in '\u3041'..'\u3096' || c in '\u30A1'..'\u30FA'

        /** 頁碼、單獨的標點、只有一個假名的狀聲詞碎片不翻。 */
        internal fun isWorthTranslating(text: String): Boolean {
            val letters = text.filter { it.isLetter() }
            return letters.length >= 2 || letters.any { Character.isIdeographic(it.code) }
        }
    }
}
