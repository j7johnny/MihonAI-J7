package mihonai.app

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihonai.translation.PageTranslation
import mihonai.translation.TranslationEngine
import okio.Buffer
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.decoder.ImageDecoder
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Collections
import java.util.WeakHashMap

/**
 * 閱讀器和翻譯引擎之間的接點。
 *
 * 所有檢視器（翻頁、條漫，以及上游之後新增的）都是從 [ReaderPage.stream] 拿圖片，所以只在那裡把圖換掉
 * （見 [wrap]），不修改任何檢視器；翻好之後讓頁面的狀態重走一次 Ready，檢視器就會自己重新讀圖。
 */
object ReaderTranslation {

    sealed interface Status {
        data object Idle : Status
        data class Translating(val pageNumber: Int) : Status
        data class Failed(val error: Throwable) : Status
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val engine by lazy { TranslationEngine(Injekt.get<Application>(), scope) }

    private val _status = MutableStateFlow<Status>(Status.Idle)
    val status: StateFlow<Status> = _status.asStateFlow()

    /** 要翻的頁，照先後順序；空的代表暫停。 */
    private val window = MutableStateFlow<List<ReaderPage>>(emptyList())

    /** 檢視器目前拿到的是不是譯文版。 */
    private val shown: MutableMap<ReaderPage, Boolean> = Collections.synchronizedMap(WeakHashMap())
    private val finished: MutableSet<ReaderPage> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))
    private val failed: MutableSet<ReaderPage> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

    private var worker: Job? = null
    private var unloadJob: Job? = null
    private var isReaderOpen = false

    /** 正在整話翻譯（見 [ChapterTranslation]）：這時不要放掉模型。 */
    @Volatile
    var isBackgroundActive = false
        set(value) {
            field = value
            if (!value && !isReaderOpen) scheduleUnload()
        }

    /** 由 [ReaderPage.stream] 呼叫。 */
    fun wrap(page: ReaderPage, stream: (() -> InputStream)?): (() -> InputStream)? = when (stream) {
        null -> null
        is TranslatedStream -> TranslatedStream(page, stream.original)
        else -> TranslatedStream(page, stream)
    }

    private class TranslatedStream(
        private val page: ReaderPage,
        val original: () -> InputStream,
    ) : () -> InputStream {
        override fun invoke(): InputStream {
            shown[page] = false
            if (!engine.settings.enabled.value) return original()
            val bytes = original().use { it.readBytes() }
            val translated = try {
                engine.cached(engine.key(bytes))?.let { draw(bytes, it) }
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e)
                null
            }
            if (translated != null) shown[page] = true
            return (translated ?: bytes).inputStream()
        }
    }

    /** 畫面上是 [pages] 的第 [index] 頁：先翻它，再往後翻幾頁。 */
    fun focus(pages: List<ReaderPage>, index: Int) {
        isReaderOpen = true
        unloadJob?.cancel()
        failed.clear()
        window.value = pages.drop(index.coerceAtLeast(0)).take(1 + engine.settings.pagesAhead.value)
        if (worker?.isActive != true) worker = scope.launch { work() }
    }

    fun pause() {
        window.value = emptyList()
    }

    /** 離開閱讀器：一分鐘內沒有回來就放掉模型佔用的記憶體。 */
    fun release() {
        pause()
        isReaderOpen = false
        scheduleUnload()
    }

    private fun scheduleUnload() {
        unloadJob?.cancel()
        unloadJob = scope.launch {
            delay(UNLOAD_DELAY_MS)
            if (!isBackgroundActive) engine.unload()
        }
    }

    /** 等到閱讀器眼前的頁都翻好了。還沒載入好的頁不用等。 */
    suspend fun awaitIdle() {
        while (window.value.any { it !in finished && it !in failed && it.status == Page.State.Ready }) {
            delay(IDLE_CHECK_MS)
        }
    }

    /**
     * 開關、換模型或清除快取之後呼叫。關閉時把顯示中的譯文換回原圖；
     * 其他情況把它們當成還沒換過，下一次 [focus] 翻好後就會重新顯示。
     */
    fun onSettingsChanged() {
        finished.clear()
        failed.clear()
        _status.value = Status.Idle
        val translated = synchronized(shown) {
            shown.filterValues { it }.keys.toList().onEach { shown[it] = false }
        }
        if (engine.settings.enabled.value) return
        pause()
        scope.launch { translated.forEach { reload(it) } }
    }

    private suspend fun work() {
        fun next(pages: List<ReaderPage>) = pages.firstOrNull { it !in finished && it !in failed }
        while (true) {
            val page = next(window.first { next(it) != null }) ?: continue
            coroutineScope {
                val job = launch { process(page) }
                // 讀者已經翻走、不需要這一頁了：放棄，先翻眼前的
                val watcher = launch {
                    window.first { page !in it }
                    job.cancel()
                }
                job.join()
                watcher.cancel()
            }
        }
    }

    private suspend fun process(page: ReaderPage) {
        try {
            if (page.statusFlow.first { it is Page.State.Ready || it is Page.State.Error } is Page.State.Error) {
                failed += page
                return
            }
            val translated = translate(page)
            finished += page
            _status.value = Status.Idle
            if (translated) {
                val pages = synchronized(shown) {
                    shown.filter { (it.key === page || (it.key as? InsertPage)?.parent === page) && !it.value }
                        .keys.toList()
                }
                pages.forEach { reload(it) }
            }
        } catch (e: CancellationException) {
            _status.value = Status.Idle
            throw e
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "Failed to translate page ${page.number}" }
            failed += page
            _status.value = Status.Failed(e)
        }
    }

    /** 回傳這一頁有沒有譯文可以顯示。 */
    private suspend fun translate(page: ReaderPage): Boolean = translate(page, null) {
        _status.value = Status.Translating(page.number)
    }?.blocks.orEmpty().isNotEmpty()

    /** 不在閱讀器裡的頁（整話翻譯）。沒有東西可翻（例如動畫圖片）時回傳 null。 */
    suspend fun translateInBackground(page: ReaderPage, previous: PageTranslation?): PageTranslation? =
        translate(page, previous) {}

    private suspend fun translate(page: ReaderPage, previous: PageTranslation?, onStart: () -> Unit): PageTranslation? {
        val stream = page.stream ?: return null
        val bytes = withContext(Dispatchers.IO) {
            ((stream as? TranslatedStream)?.original ?: stream)().use { it.readBytes() }
        }
        val key = engine.key(bytes)
        engine.cached(key)?.let { return it }
        if (ImageUtil.isAnimatedAndSupported(Buffer().write(bytes))) return null
        val bitmap = decode(bytes) ?: return null
        onStart()
        return engine.translate(key, bitmap, previous)
    }

    private suspend fun reload(page: ReaderPage) = withContext(Dispatchers.Main) {
        if (page.status != Page.State.Ready) return@withContext
        page.status = Page.State.LoadPage
        // StateFlow 會略過來不及看到的中間值，所以要等檢視器看到狀態變了再改回來
        delay(RELOAD_DELAY_MS)
        if (page.status == Page.State.LoadPage) page.status = Page.State.Ready
    }

    private fun draw(bytes: ByteArray, translation: PageTranslation): ByteArray? {
        if (translation.blocks.isEmpty()) return null
        val bitmap = decode(bytes) ?: return null
        if (bitmap.width != translation.width || bitmap.height != translation.height) return null
        val output = ByteArrayOutputStream(bytes.size)
        engine.render(bitmap, translation).compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)
        return output.toByteArray()
    }

    private fun decode(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth.toLong() * bounds.outHeight > MAX_PIXELS) return null
        // 系統不認得的格式（JPEG XL 等）交給 Mihon 的解碼器
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: ImageDecoder.newInstance(bytes.inputStream())?.let { decoder ->
                try {
                    decoder.takeIf { it.width.toLong() * it.height <= MAX_PIXELS }?.decode()
                } finally {
                    decoder.recycle()
                }
            }
    }

    private const val MAX_PIXELS = 40_000_000L
    private const val JPEG_QUALITY = 95
    private const val RELOAD_DELAY_MS = 50L
    private const val UNLOAD_DELAY_MS = 60_000L
    private const val IDLE_CHECK_MS = 500L
}
