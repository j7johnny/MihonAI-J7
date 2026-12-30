package mihonai.app

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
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

    /** [shown] 每次改變就加一，讓畫面知道要重看 [canPeek]。 */
    private val _shownChanges = MutableStateFlow(0)
    val shownChanges: StateFlow<Int> = _shownChanges.asStateFlow()

    /** 暫時改看原文的頁。 */
    private val _peeking = MutableStateFlow<Set<ReaderPage>>(emptySet())
    val peeking: StateFlow<Set<ReaderPage>> = _peeking.asStateFlow()

    /** 剛畫好的幾頁：看完原文回來時不用重畫。 */
    private val drawn = object : LruCache<String, Pair<PageTranslation, ByteArray>>(DRAWN_BYTES) {
        override fun sizeOf(key: String, value: Pair<PageTranslation, ByteArray>) = value.second.size
    }
    private val finished = pageSet()
    private val failed = pageSet()

    /** 字已經讀好（或正在讀），等著翻譯的頁。 */
    private val prepared = pageSet()

    /** 譯文已經可以看，但字後面的圖畫還沒補的頁。 */
    private val unrepaired = pageSet()

    /** 改設定之前就換上譯文、畫面上還是舊譯文的頁。 */
    private val stale = pageSet()

    /** 上面幾個集合改變時加一，讓等著的工作重看一次有沒有事做。 */
    private val progress = MutableStateFlow(0)

    private fun pageSet(): MutableSet<ReaderPage> =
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
            setShown(page, false)
            stale -= page
            if (!engine.settings.enabled.value || page.base in _peeking.value) return original()
            val bytes = original().use { it.readBytes() }
            val translated = try {
                val key = engine.key(bytes)
                engine.cached(key, page.mangaId)?.let { draw(key, bytes, it) }
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e)
                null
            }
            if (translated != null) setShown(page, true)
            return (translated ?: bytes).inputStream()
        }
    }

    /** 跨頁拆成兩半時，後半頁算在原本那一頁。 */
    private val ReaderPage.base: ReaderPage get() = (this as? InsertPage)?.parent ?: this

    private val ReaderPage.mangaId: Long?
        get() = try {
            chapter.chapter.mangaId
        } catch (_: UninitializedPropertyAccessException) {
            null
        }

    private fun setShown(page: ReaderPage, translated: Boolean) {
        if (shown.put(page, translated) != translated) _shownChanges.update { it + 1 }
    }

    private fun isShown(page: ReaderPage) = synchronized(shown) { shown.any { it.value && it.key.base === page } }

    /** [page] 現在顯示的是譯文，或正在暫時看原文。 */
    fun canPeek(page: ReaderPage) = page in _peeking.value || isShown(page)

    /** 暫時把 [pages] 換回原圖。不影響翻譯的開關，也不用重翻。 */
    fun peek(pages: Collection<ReaderPage>) {
        val targets = pages.filter(::isShown).toSet()
        if (targets.isEmpty()) return
        _peeking.value = targets
        reloadAll(targets)
    }

    fun endPeek() {
        val pages = _peeking.value
        if (pages.isEmpty()) return
        _peeking.value = emptySet()
        reloadAll(pages)
    }

    private fun reloadAll(pages: Set<ReaderPage>) {
        val targets = synchronized(shown) { shown.keys.filter { it.base in pages } }
        targets.forEach { scope.launch { reload(it) } }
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
        _peeking.value = emptySet()
        drawn.evictAll()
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
        prepared.clear()
        unrepaired.clear()
        drawn.evictAll()
        _peeking.value = emptySet()
        _status.value = Status.Idle
        val translated = synchronized(shown) {
            shown.filterValues { it }.keys.toList().onEach { shown[it] = false }
        }
        stale += translated
        _shownChanges.update { it + 1 }
        if (engine.settings.enabled.value) return
        pause()
        scope.launch { translated.forEach { reload(it) } }
    }

    /**
     * 眼前的頁一翻好就顯示，字後面的圖畫之後再補。
     * 翻譯在 NPU 上時處理器有空：同時先讀後面幾頁的字，輪到它們時就只剩翻譯。
     */
    private suspend fun work() = coroutineScope {
        launch { each({ it !in finished && it !in failed }, ::process) }
        launch { each({ it in unrepaired }, ::repair) }
        launch {
            each({ engine.canReadAhead && it !in prepared && it !in finished && it !in failed }) { page ->
                prepared += page
                try {
                    read(page)
                } catch (e: CancellationException) {
                    prepared -= page
                    throw e
                }
            }
        }
    }

    /**
     * 一直挑 [window] 裡第一個 [wanted]、而且圖片已經載入的頁來做。
     * 讀者翻走、不需要那一頁了，或眼前的頁也在等，就放下手上的先做眼前的。
     */
    private suspend fun each(wanted: (ReaderPage) -> Boolean, action: suspend (ReaderPage) -> Unit) {
        val next = combine(window, progress) { pages, _ -> pages.filter(wanted) }
            .flatMapLatest { pages -> combine(pages.map { it.statusFlow }) { pages.firstOrNull { it.isLoaded } } }
            .filterNotNull()
        while (true) {
            val page = next.first()
            coroutineScope {
                val job = launch { action(page) }
                val watcher = launch {
                    window
                        // 眼前的頁也可能是現在才載入好的
                        .flatMapLatest { pages -> pages.firstOrNull()?.statusFlow?.map { pages } ?: flowOf(pages) }
                        .first { pages ->
                            page !in pages || pages.first().let { it !== page && it.isLoaded && wanted(it) }
                        }
                    job.cancel()
                }
                job.join()
                watcher.cancel()
            }
        }
    }

    private val ReaderPage.isLoaded get() = status == Page.State.Ready || status is Page.State.Error

    private suspend fun process(page: ReaderPage) {
        try {
            if (page.status is Page.State.Error) {
                failed += page
                return
            }
            prepared += page
            val image = image(page)
            val translation = image?.let {
                engine.cached(it.key, page.mangaId) ?: translate(it, page.mangaId, previous(page)) {
                    _status.value = Status.Translating(page.number)
                }
            }
            finished += page
            _status.value = Status.Idle
            if (image == null || translation == null || translation.blocks.isEmpty()) {
                // 改了設定之後變成沒有東西要翻：把舊譯文換回原圖
                val old = synchronized(stale) { stale.filter { it.base === page } }
                withContext(NonCancellable) { old.forEach { reload(it) } }
                return
            }
            if (engine.needsRepair(image.key, translation)) unrepaired += page
            show(page, image, translation) { !it }
        } catch (e: CancellationException) {
            _status.value = Status.Idle
            throw e
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "Failed to translate page ${page.number}" }
            failed += page
            _status.value = Status.Failed(e)
        } finally {
            progress.update { it + 1 }
        }
    }

    private suspend fun repair(page: ReaderPage) {
        attempt(page) {
            val image = image(page) ?: return@attempt
            val translation = engine.cached(image.key, page.mangaId) ?: return@attempt
            if (engine.repair(image.key, translation) { decode(image.bytes) }) {
                // 畫好的是簡單補過的，換成補好的
                drawn.remove(image.key)
                show(page, image, translation) { true }
            }
        }
        // 讀者翻走而沒補完的不會到這裡：翻回來時再補
        unrepaired -= page
        progress.update { it + 1 }
    }

    private suspend fun read(page: ReaderPage) = attempt(page) {
        val image = image(page) ?: return@attempt
        if (engine.cached(image.key, page.mangaId) == null) engine.read(image.key) { decodeStill(image.bytes) }
    }

    /** 失敗了也不影響閱讀的工作：只留紀錄。 */
    private suspend fun attempt(page: ReaderPage, block: suspend () -> Unit) = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        logcat(LogPriority.WARN, e) { "Page ${page.number}" }
    }

    /** 前一頁的結果（翻好了才有），讓人名和語氣接得上。 */
    private suspend fun previous(page: ReaderPage): PageTranslation? {
        val before = page.chapter.pages?.getOrNull(page.index - 1)?.takeIf { it in finished } ?: return null
        return image(before)?.let { engine.cached(it.key, before.mangaId) }
    }

    /** 讓檢視器換上譯文。[replace]：現在顯示的是不是譯文 → 要不要換。 */
    private suspend fun show(
        page: ReaderPage,
        image: Image,
        translation: PageTranslation,
        replace: (Boolean) -> Boolean,
    ) {
        val pages = synchronized(shown) { shown.filter { it.key.base === page && replace(it.value) }.keys.toList() }
        if (pages.isEmpty() || page in _peeking.value) return
        // 讀者剛好在這時翻走也要做完：這一頁不會再處理一次，停在一半就會一直是原圖或讀取中
        withContext(NonCancellable) {
            // 先畫好再換，讀者就不會看到讀取中的圈圈
            draw(image.key, image.bytes, translation)
            pages.forEach { reload(it) }
        }
    }

    /** 原圖和它在快取裡的鑰匙。 */
    private class Image(val key: String, val bytes: ByteArray)

    private suspend fun image(page: ReaderPage): Image? = withContext(Dispatchers.IO) {
        val stream = page.stream ?: return@withContext null
        val bytes = ((stream as? TranslatedStream)?.original ?: stream)().use { it.readBytes() }
        Image(engine.key(bytes), bytes)
    }

    private suspend fun translate(
        image: Image,
        manga: Long?,
        previous: PageTranslation?,
        onStart: () -> Unit,
    ): PageTranslation? {
        engine.cached(image.key, manga)?.let { return it }
        onStart()
        return coroutineScope {
            launch { engine.warmUp(manga) }
            engine.translate(image.key, manga, previous) { decodeStill(image.bytes) }
        }
    }

    /**
     * 不在閱讀器裡的頁（整話翻譯）。沒有東西可翻（例如動畫圖片）時回傳 null。
     * 背景另外用 [repairInBackground] 補，不用等它補完才翻下一頁。
     */
    suspend fun translateInBackground(page: ReaderPage, manga: Long, previous: PageTranslation?): PageTranslation? =
        image(page)?.let { translate(it, manga, previous) {} }

    suspend fun readInBackground(page: ReaderPage, manga: Long) {
        if (!engine.canReadAhead) return
        val image = image(page) ?: return
        if (engine.cached(image.key, manga) == null) engine.read(image.key) { decodeStill(image.bytes) }
    }

    suspend fun repairInBackground(page: ReaderPage, translation: PageTranslation) {
        if (!engine.settings.repairBackground.value) return
        val image = image(page) ?: return
        engine.repair(image.key, translation) { decode(image.bytes) }
    }

    private suspend fun reload(page: ReaderPage) = withContext(Dispatchers.Main) {
        if (page.status != Page.State.Ready) return@withContext
        page.status = Page.State.LoadPage
        // StateFlow 會略過來不及看到的中間值，所以要等檢視器看到狀態變了再改回來
        delay(RELOAD_DELAY_MS)
        if (page.status == Page.State.LoadPage) page.status = Page.State.Ready
    }

    private fun draw(key: String, bytes: ByteArray, translation: PageTranslation): ByteArray? {
        if (translation.blocks.isEmpty()) return null
        drawn[key]?.let { (drawnFrom, image) -> if (drawnFrom == translation) return image }
        val bitmap = decode(bytes) ?: return null
        if (bitmap.width != translation.width || bitmap.height != translation.height) return null
        val output = ByteArrayOutputStream(bytes.size)
        engine.render(key, bitmap, translation).compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)
        return output.toByteArray().also { drawn.put(key, translation to it) }
    }

    /** 會動的圖片不翻。 */
    private fun decodeStill(bytes: ByteArray): Bitmap? =
        if (ImageUtil.isAnimatedAndSupported(Buffer().write(bytes))) null else decode(bytes)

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
    private const val DRAWN_BYTES = 16 * 1024 * 1024
    private const val JPEG_QUALITY = 95
    private const val RELOAD_DELAY_MS = 50L
    private const val UNLOAD_DELAY_MS = 60_000L
    private const val IDLE_CHECK_MS = 500L
}
