package mihonai.app

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.os.SystemClock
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
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.app.di.appGraph
import mihon.core.metro.metroGraph
import mihonai.translation.HeatGovernor
import mihonai.translation.HeatLimits
import mihonai.translation.PageAbove
import mihonai.translation.PageTranslation
import mihonai.translation.SourceLanguage
import mihonai.translation.Timings
import mihonai.translation.TranslationEngine
import okio.Buffer
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.decoder.ImageDecoder
import tachiyomi.domain.manga.model.Manga
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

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

    private val context get() = Injekt.get<Application>()

    val engine by lazy { TranslationEngine(context, scope) }

    /** 漫畫 → 它的來源（擴充套件）標示的語言代碼。不會變，查過就記著。 */
    private val sourceLanguages = ConcurrentHashMap<Long, String>()

    private val _reading = MutableStateFlow<SourceLanguage?>(null)

    /** 閱讀器正在翻的語言；沒有在翻是 null。 */
    val reading: StateFlow<SourceLanguage?> = _reading.asStateFlow()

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

    /** 檢視器拿到的那一版是照哪個狀態畫的（[TranslationEngine.version]）。 */
    private val versions: MutableMap<ReaderPage, Long> = Collections.synchronizedMap(WeakHashMap())

    /** 剛畫好的幾頁：看完原文回來時不用重畫。前面是畫的時候的譯文和狀態，不一樣了就要重畫。 */
    private val drawn = object : LruCache<String, Pair<Any, ByteArray>>(DRAWN_BYTES) {
        override fun sizeOf(key: String, value: Pair<Any, ByteArray>) = value.second.size
    }
    private val finished = pageSet()
    private val failed = pageSet()

    /** 字已經讀好（或正在讀），等著翻譯的頁。 */
    private val prepared = pageSet()

    /** 譯文已經可以看，但字後面的圖畫還沒補的頁。 */
    private val unrepaired = pageSet()

    /** 改設定之前就換上譯文、畫面上還是舊譯文的頁。 */
    private val stale = pageSet()

    /** 有字被圖片上緣、下緣切到的頁（條漫的一句話常被切成兩張圖）。 */
    private val cutTop = pageSet()
    private val cutBottom = pageSet()

    /** 和上一頁都翻好了、兩頁之間有被切開的字還沒接的頁（見 [join]）。 */
    private val unjoined = pageSet()

    /** 上面幾個集合改變時加一，讓等著的工作重看一次有沒有事做。 */
    private val progress = MutableStateFlow(0)

    private fun pageSet(): MutableSet<ReaderPage> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

    // 重試沿用同一筆紀錄，不把頁面留在報告裡。
    private class Measurement(val timing: Timings.Record) {
        var started: Long? = null
        var waited = 0L
        var handed = false
        var done = false
        var completed = false
        var repairPending = false
    }

    private val heat = HeatGovernor(
        limits = { engine.settings.heat.value.reading },
        read = { engine.heat.read() },
        now = SystemClock::elapsedRealtime,
        sleep = { delay(it) },
    )

    private val measurements = WeakHashMap<ReaderPage, Measurement>()
    private val backgroundTimings = WeakHashMap<ReaderPage, Timings.Record>()

    private fun measurement(page: ReaderPage): Measurement =
        measurements[page.base]?.takeIf { it.timing.current() }
            ?: Measurement(engine.timings.record()).also { measurements[page.base] = it }

    private fun backgroundTiming(page: ReaderPage): Timings.Record = synchronized(backgroundTimings) {
        backgroundTimings[page]?.takeIf { it.current() }
            ?: engine.timings.record(background = true).also { backgroundTimings[page] = it }
    }

    private fun changeWindow(pages: List<ReaderPage>) = synchronized(measurements) {
        val old = window.value
        val front = pages.firstOrNull()?.base
        old.firstOrNull()?.base?.takeIf { it !== front }?.let { page ->
            measurements[page]?.let { entry ->
                entry.started?.let { started ->
                    entry.waited += Timings.now() - started
                    entry.timing.update { abandoned = true }
                    entry.timing.publish(logNow = false)
                }
                entry.started = null
            }
        }
        old.filter { page -> pages.none { it.base === page.base } }.forEach { page ->
            measurements[page.base]?.let { entry ->
                if (entry.done || entry.handed || entry.completed) entry.timing.publish()
            }
        }
        window.value = pages
        pages.firstOrNull()?.let(::frontLoaded)
    }

    private fun frontLoaded(page: ReaderPage): Unit = synchronized(measurements) {
        val front = window.value.firstOrNull()
        if (front == null || front.base !== page.base || !front.isLoaded || !engine.settings.enabled.value) {
            return@synchronized
        }
        val entry = measurement(page)
        if (entry.done || entry.started != null) return@synchronized
        val now = Timings.now()
        engine.timings.startReading(now)
        entry.started = now
        if (entry.handed) delivered(entry, now)
    }

    private fun delivered(entry: Measurement, now: Long) {
        val started = entry.started ?: return
        entry.timing.update {
            ahead = pipelineEnd?.let { it <= started } == true && !abandoned
            cached = pipelineStart == null && !abandoned
            waitMs = if (ahead || cached) 0 else entry.waited + now - started
        }
        entry.started = null
        entry.done = true
        entry.timing.delivered(now)
        entry.timing.publish(logNow = !entry.repairPending)
    }

    private fun measuring(page: ReaderPage, key: String): Measurement = synchronized(measurements) {
        frontLoaded(page)
        measurement(page).also { it.timing.update { this.key = key.take(12) } }
    }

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
                val language = language(page.mangaId)
                val key = engine.key(bytes, language, page.mangaId)
                versions[page] = engine.version(key)
                engine.cached(key, page.mangaId, language)?.let { translation ->
                    val entry = measuring(page, key)
                    // 交給檢視器過了，這次是補好背景或接縫換上譯文後再拿一次：不再算進這一頁
                    val timing = entry.timing.takeUnless { synchronized(measurements) { entry.handed } }
                    timing?.describe(translation, language)
                    draw(key, bytes, translation, timing)?.also { image ->
                        timing?.update { outputBytes = image.size }
                        synchronized(measurements) {
                            entry.handed = true
                            if (window.value.firstOrNull()?.base === page.base) delivered(entry, Timings.now())
                        }
                    }
                }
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

    private suspend fun sourceLanguage(manga: Manga): String =
        sourceLanguages.getOrPut(manga.id) { context.appGraph.sourceManager.getOrStub(manga.source).lang }

    /** [manga] 的原文語言：設定裡指定的；沒指定就照來源標示的。翻譯模組不認得 Mihon 的來源，所以在這裡查。 */
    suspend fun language(manga: Manga): SourceLanguage = engine.settings.language(sourceLanguage(manga))

    /** 只知道漫畫編號時用。沒查過的要讀資料庫，不要在主執行緒呼叫。 */
    private fun language(mangaId: Long?): SourceLanguage {
        engine.settings.sourceLanguage.value?.let { return it }
        val code = mangaId?.let { id ->
            sourceLanguages[id] ?: runBlocking {
                context.metroGraph<ChapterTranslationGraph>().getManga.await(id)?.let { sourceLanguage(it) }
            }
        }
        return engine.settings.language(code)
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

    /** 畫面上是 [pages] 的第 [index] 頁：先翻它，再往後翻幾頁。[language]：這部漫畫的原文語言。 */
    fun focus(pages: List<ReaderPage>, index: Int, language: SourceLanguage) {
        _reading.value = language
        isReaderOpen = true
        unloadJob?.cancel()
        failed.clear()
        changeWindow(pages.drop(index.coerceAtLeast(0)).take(1 + engine.settings.pagesAhead.value))
        if (worker?.isActive != true) worker = scope.launch { work() }
    }

    fun pause() {
        changeWindow(emptyList())
        _reading.value = null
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
     * 等到閱讀器沒有在用別的翻譯模型。閱讀器在翻另一個語言、兩邊的模型又不同時，
     * 輪流翻的話每翻一頁都要重新載入模型：讓閱讀器先，看完再接著翻。
     */
    suspend fun awaitSameModel(language: SourceLanguage) {
        val model = engine.settings.model(language).value
        reading.first { it == null || engine.settings.model(it).value == model }
    }

    /**
     * 開關、換模型或清除快取之後呼叫。關閉時把顯示中的譯文換回原圖；
     * 其他情況把它們當成還沒換過，下一次 [focus] 翻好後就會重新顯示。
     */
    fun onSettingsChanged() {
        synchronized(measurements) { measurements.clear() }
        finished.clear()
        failed.clear()
        prepared.clear()
        unrepaired.clear()
        listOf(cutTop, cutBottom, unjoined).forEach { it.clear() }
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
        launch {
            window.flatMapLatest { pages ->
                val front = pages.firstOrNull()
                front?.statusFlow?.map { front } ?: flowOf(null)
            }.filterNotNull().collect(::frontLoaded)
        }
        launch { each({ it !in finished && it !in failed }, ::process) }
        launch { each({ it in unrepaired }, ::repair) }
        launch { each({ it in unjoined }, ::join) }
        launch {
            val wanted = { page: ReaderPage ->
                page !in prepared && page !in finished && page !in failed &&
                    engine.canReadAhead(language(page.mangaId))
            }
            each(wanted) { page ->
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
            val entry = image?.let { measuring(page, it.key) }
            val translation = image?.let {
                cached(it, page.mangaId) ?: run {
                    val cooling = SystemClock.elapsedRealtime()
                    cool(page)
                    val started = SystemClock.elapsedRealtime()
                    entry!!.timing.update { restMs += started - cooling }
                    try {
                        // 讀者隨時可能翻到這一頁：要用的時候才看它是不是眼前的
                        translate(it, page.mangaId, previous(page), entry!!.timing, patient = { !isFront(page) }) {
                            _status.value = Status.Translating(page.number)
                        }
                    } finally {
                        // 送到雲端翻的頁不用為它休息（見 ChapterTranslation）
                        heat.worked(if (engine.usesCloud(it.language)) 0 else SystemClock.elapsedRealtime() - started)
                    }
                }
            }
            finished += page
            _status.value = Status.Idle
            if (image != null && translation != null) {
                entry?.timing?.describe(translation, image.language)
                noteSeams(page, translation)
                // 記下這一話有這張圖，「已翻譯的內容」才能照漫畫、照章節整理
                page.mangaId?.let { manga -> engine.store.note(page.chapter.chapter.id, manga, image.key) }
            }
            if (image == null || translation == null || translation.blocks.isEmpty()) {
                synchronized(measurements) {
                    val empty = entry ?: measurement(page)
                    empty.started = null
                    empty.done = true
                    if (translation != null) empty.timing.publish()
                }
                // 改了設定之後變成沒有東西要翻：把舊譯文換回原圖
                val old = synchronized(stale) { stale.filter { it.base === page } }
                withContext(NonCancellable) { old.forEach { reload(it) } }
                return
            }
            val needsRepair = engine.needsRepair(image.key, translation)
            val measured = checkNotNull(entry)
            synchronized(measurements) {
                measured.repairPending = needsRepair
                measured.completed = true
                measured.timing.publish(logNow = window.value.none { it.base === page.base })
            }
            if (needsRepair) unrepaired += page
            show(page, image, translation, measured.timing) { !it }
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

    /**
     * 手機熱了：先翻後面幾頁的工作照電池溫度放慢、休息，太熱就停下來等降溫（見 [HeatGovernor]）。
     * 眼前這一頁照翻，讀者在等；休息到一半讀者翻到這一頁，也馬上翻。
     */
    private suspend fun cool(page: ReaderPage) {
        if (isFront(page)) return
        coroutineScope {
            val resting = launch { heat.rest() }
            val arriving = launch {
                window.first { isFront(page, it) }
                resting.cancel()
            }
            resting.join()
            arriving.cancel()
        }
    }

    /** 讀者眼前的就是這一頁。 */
    private fun isFront(page: ReaderPage, pages: List<ReaderPage> = window.value) =
        pages.firstOrNull()?.base === page.base

    /** 記下這一頁有沒有被切到的字；隔壁那一頁也翻好了、中間有這種字，就排進 [unjoined]。平常什麼都不會排。 */
    private fun noteSeams(page: ReaderPage, translation: PageTranslation) {
        if (translation.cutTop.isNotEmpty()) cutTop += page
        if (translation.cutBottom.isNotEmpty()) cutBottom += page
        val before = beside(page, -1)
        if (before != null && before in finished && (page in cutTop || before in cutBottom)) unjoined += page
        val after = beside(page, 1)
        if (after != null && after in finished && (page in cutBottom || after in cutTop)) unjoined += after
    }

    /** 同一話裡的上一頁（[offset] 是 -1）或下一頁（1）。 */
    private fun beside(page: ReaderPage, offset: Int): ReaderPage? = try {
        page.chapter.pages?.getOrNull(page.index + offset)
    } catch (_: UninitializedPropertyAccessException) {
        null
    }

    /**
     * [page] 和上一頁之間被切開的字接起來翻；接得起來的話，兩頁都換上（見 [TranslationEngine.join]）。
     * 讀者翻走而沒做完的留在 [unjoined] 裡，翻回來時再做。
     */
    private suspend fun join(page: ReaderPage) {
        attempt(page) {
            val before = beside(page, -1) ?: return@attempt
            val image = image(page) ?: return@attempt
            val translation = cached(image, page.mangaId) ?: return@attempt
            // 上一頁的圖只用來算鑰匙，不留著
            val key = image(before)?.key ?: return@attempt
            val above = engine.cached(key, before.mangaId, image.language) ?: return@attempt
            engine.join(above(before, key, above, image.bytes), image.key, image.language, translation, page.mangaId)
            // 存好之後才被中斷也沒關係：再做一次時會發現畫面上的還是舊的
            withContext(NonCancellable) {
                mend(before, key, above)
                mend(page, image.key, translation)
            }
        }
        unjoined -= page
        progress.update { it + 1 }
    }

    /**
     * 上一頁 [page] 和下面那一頁（圖是 [below]）的接縫要用的東西。
     * 上一頁的圖要用到才讀，而且兩張都只解開靠接縫的那幾列。
     */
    private fun above(page: ReaderPage, key: String, translation: PageTranslation, below: ByteArray) = PageAbove(
        key,
        translation,
        bottom = { rows -> bytes(page)?.let { decodeRows(it, translation.height - rows, translation.height) } },
        top = { rows -> decodeRows(below, 0, rows) },
    )

    /** 畫面上的那一版是接縫換上譯文之前（或之後又改了）畫的：重畫。 */
    private suspend fun mend(page: ReaderPage, key: String, translation: PageTranslation) {
        val version = engine.version(key)
        val outdated = synchronized(shown) {
            shown.keys.any { it.base === page && (versions[it] ?: 0L) != version }
        }
        if (outdated) image(page)?.let { show(page, it, translation, timing = null) { true } }
    }

    private suspend fun repair(page: ReaderPage) {
        attempt(page) {
            val image = image(page) ?: return@attempt
            val translation = cached(image, page.mangaId) ?: return@attempt
            val entry = synchronized(measurements) { measurements[page.base] }
            if (engine.repair(image.key, translation, entry?.timing) { decode(image.bytes) }) {
                // 畫好的是簡單補過的，換成補好的
                drawn.remove(image.key)
                show(page, image, translation, entry?.timing) { true }
            }
            synchronized(measurements) {
                if (entry != null) {
                    entry.repairPending = false
                    if (entry.done) entry.timing.publish()
                }
            }
        }
        // 讀者翻走而沒補完的不會到這裡：翻回來時再補
        unrepaired -= page
        progress.update { it + 1 }
    }

    private suspend fun read(page: ReaderPage) = attempt(page) {
        val image = image(page) ?: return@attempt
        if (cached(image, page.mangaId) == null) read(image, measuring(page, image.key).timing)
    }

    private fun cached(image: Image, manga: Long?) = engine.cached(image.key, manga, image.language)

    private suspend fun read(image: Image, timing: Timings.Record): Boolean {
        timing.beginPipeline(image.key)
        return engine.read(image.key, image.language, timing) { decodeStill(image.bytes) }
    }

    /** 失敗了也不影響閱讀的工作：只留紀錄。 */
    private suspend fun attempt(page: ReaderPage, block: suspend () -> Unit) = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        logcat(LogPriority.WARN, e) { "Page ${page.number}" }
    }

    /**
     * 前面幾頁的結果（舊的在前），讓人名和語氣接得上。只拿緊接在前面、已經翻好的：
     * 中間有一頁還沒翻好就到那裡為止，不跳過去拿更前面的。
     */
    private suspend fun previous(page: ReaderPage): List<PageTranslation> {
        val pages = page.chapter.pages ?: return emptyList()
        val found = ArrayList<PageTranslation>()
        for (back in 1..TranslationEngine.HISTORY_PAGES) {
            val before = pages.getOrNull(page.index - back)?.takeIf { it in finished } ?: break
            found += image(before)?.let { cached(it, before.mangaId) } ?: break
        }
        return found.asReversed()
    }

    /** 讓檢視器換上譯文。[replace]：現在顯示的是不是譯文 → 要不要換。 */
    private suspend fun show(
        page: ReaderPage,
        image: Image,
        translation: PageTranslation,
        timing: Timings.Record?,
        replace: (Boolean) -> Boolean,
    ) {
        val pages = synchronized(shown) { shown.filter { it.key.base === page && replace(it.value) }.keys.toList() }
        if (pages.isEmpty() || page in _peeking.value) return
        // 讀者剛好在這時翻走也要做完：這一頁不會再處理一次，停在一半就會一直是原圖或讀取中
        withContext(NonCancellable) {
            // 先畫好再換，讀者就不會看到讀取中的圈圈
            val version = engine.version(image.key)
            draw(image.key, image.bytes, translation, timing)
            pages.forEach {
                // 檢視器要過一下才會來拿圖：先記下，不然緊接著的 [mend] 會以為畫面上還是舊的
                versions[it] = version
                reload(it)
            }
        }
    }

    /** 原圖、它的原文語言和在快取裡的鑰匙。 */
    private class Image(val key: String, val bytes: ByteArray, val language: SourceLanguage)

    /**
     * [manga]：不在閱讀器裡的頁不知道自己是哪一部漫畫的，要由呼叫端給。
     * [fresh]：不沿用別的設定翻好的那一份（見 [TranslationEngine.key]）。
     */
    private suspend fun image(page: ReaderPage, manga: Long? = page.mangaId, fresh: Boolean = false): Image? =
        withContext(Dispatchers.IO) {
            val bytes = bytes(page) ?: return@withContext null
            val language = language(manga)
            Image(engine.key(bytes, language, manga, fresh), bytes, language)
        }

    private fun bytes(page: ReaderPage): ByteArray? {
        val stream = page.stream ?: return null
        return ((stream as? TranslatedStream)?.original ?: stream)().use { it.readBytes() }
    }

    private suspend fun translate(
        image: Image,
        manga: Long?,
        previous: List<PageTranslation>,
        timing: Timings.Record,
        patient: () -> Boolean,
        onStart: () -> Unit,
    ): PageTranslation? {
        cached(image, manga)?.let { return it }
        timing.beginPipeline(image.key)
        onStart()
        return coroutineScope {
            launch { engine.warmUp(manga, image.language, timing) }
            engine.translate(image.key, image.language, manga, previous, timing, patient) {
                decodeStill(image.bytes)
            }
        }
    }

    /**
     * 不在閱讀器裡的頁（整話翻譯）。沒有東西可翻（例如動畫圖片）時回傳 null。
     * 背景另外用 [repairInBackground] 補，不用等它補完才翻下一頁。
     * [fresh]：重翻。別的設定翻好的那一份不沿用，照現在的設定另外翻一份；翻好之後其他地方拿到的就是新的這一份。
     */
    suspend fun translateInBackground(
        page: ReaderPage,
        manga: Long,
        chapter: Long,
        previous: List<PageTranslation>,
        fresh: Boolean = false,
    ): PageTranslation? =
        image(page, manga, fresh)?.let { image ->
            val timing = backgroundTiming(page)
            translate(image, manga, previous, timing, patient = { true }) {}?.also {
                engine.store.note(chapter, manga, image.key)
                var worked = false
                timing.update { worked = pipelineStart != null }
                if (!worked) {
                    // 早就翻好的頁什麼都沒做：不佔速度紀錄的位置
                    synchronized(backgroundTimings) { backgroundTimings.remove(page) }
                    return@also
                }
                timing.update { key = image.key.take(12) }
                timing.describe(it, image.language)
                timing.publish(logNow = !engine.needsRepair(image.key, it))
            }
        }

    /**
     * 整話翻譯：[page] 和緊鄰的上一頁 [above] 之間被切開的字接起來翻（條漫的一句話常被切成兩張圖）。
     * 兩頁都沒有這種字時什麼都不做。
     */
    suspend fun joinInBackground(
        above: ReaderPage,
        previous: PageTranslation,
        page: ReaderPage,
        translation: PageTranslation,
        manga: Long,
    ) {
        if (previous.cutBottom.isEmpty() && translation.cutTop.isEmpty()) return
        // 閱讀器正在用別的翻譯模型時，不要為了接縫把它換掉
        awaitSameModel(language(manga))
        attempt(page) {
            val image = image(page, manga) ?: return@attempt
            val key = image(above, manga)?.key ?: return@attempt
            // 翻到一半換了模型或語言的話，手上兩頁的結果是用舊設定翻的：照現在的鑰匙重新拿，拿不到就不接
            val lower = cached(image, manga) ?: return@attempt
            val upper = engine.cached(key, manga, image.language) ?: return@attempt
            engine.join(above(above, key, upper, image.bytes), image.key, image.language, lower, manga)
        }
    }

    /** 整話翻譯在翻 [page] 之前，為了降溫休息了多久：記進這一頁的速度紀錄。 */
    fun restedInBackground(page: ReaderPage, ms: Long) {
        if (ms > 0) backgroundTiming(page).update { restMs += ms }
    }

    /** [fresh] 要和之後翻這一頁時一樣（見 [translateInBackground]）：讀好的字是照鑰匙記的。 */
    suspend fun readInBackground(page: ReaderPage, manga: Long, fresh: Boolean = false) {
        if (!engine.canReadAhead(language(manga))) return
        val image = image(page, manga, fresh) ?: return
        if (cached(image, manga) == null) read(image, backgroundTiming(page))
    }

    suspend fun repairInBackground(page: ReaderPage, manga: Long, translation: PageTranslation) {
        val timing = synchronized(backgroundTimings) { backgroundTimings[page] }
        try {
            if (!engine.settings.repairBackground.value) return
            val image = image(page, manga) ?: return
            engine.repair(image.key, translation, timing) { decode(image.bytes) }
        } finally {
            timing?.publish()
        }
    }

    private suspend fun reload(page: ReaderPage) = withContext(Dispatchers.Main) {
        if (page.status != Page.State.Ready) return@withContext
        page.status = Page.State.LoadPage
        // StateFlow 會略過來不及看到的中間值，所以要等檢視器看到狀態變了再改回來
        delay(RELOAD_DELAY_MS)
        if (page.status == Page.State.LoadPage) page.status = Page.State.Ready
    }

    private fun Timings.Record.beginPipeline(imageKey: String) = update {
        key = imageKey.take(12)
        if (pipelineStart == null) pipelineStart = Timings.now()
    }

    private fun Timings.Record.describe(translation: PageTranslation, language: SourceLanguage) = update {
        width = translation.width
        height = translation.height
        if (pipelineStart == null) blocks = translation.blocks.size
        if (model == "-") model = engine.settings.model(language).value.id
    }

    private fun draw(
        key: String,
        bytes: ByteArray,
        translation: PageTranslation,
        timing: Timings.Record?,
    ): ByteArray? {
        // 畫到一半才補好背景、接縫才換上譯文的話，這一張記的還是舊的狀態，下次就會重畫
        val version = engine.version(key)
        if (translation.blocks.isEmpty() && version == 0L) return null
        drawn[key]?.let { (drawnFrom, image) -> if (drawnFrom == translation to version) return image }
        val decoding = Timings.now()
        val bitmap = decode(bytes)
        timing?.update { decodeMs += Timings.now() - decoding }
        if (bitmap == null) return null
        if (bitmap.width != translation.width || bitmap.height != translation.height) return null
        val output = ByteArrayOutputStream(bytes.size)
        val rendering = Timings.now()
        val rendered = engine.render(key, bitmap, translation)
        val encoding = Timings.now()
        rendered.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)
        return output.toByteArray().also { result ->
            timing?.update {
                renderMs += encoding - rendering
                encodeMs += Timings.now() - encoding
                outputBytes = result.size
            }
            drawn.put(key, (translation to version) to result)
        }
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

    /**
     * 只解開第 [top] 列到第 [bottom] 列：條漫的一張圖很長，接縫只需要靠邊的一小段。
     * 系統不能只解開一部分的格式，就整張解開再裁。
     */
    private fun decodeRows(bytes: ByteArray, top: Int, bottom: Int): Bitmap? {
        val region = try {
            @Suppress("DEPRECATION") // 新的寫法要 Android 12
            BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)
        } catch (_: IOException) {
            null
        }
        if (region != null) {
            try {
                if (bottom > region.height) return null
                region.decodeRegion(Rect(0, top, region.width, bottom), null)?.let { return it }
            } finally {
                region.recycle()
            }
        }
        val whole = decodeStill(bytes) ?: return null
        if (bottom > whole.height) return null
        return Bitmap.createBitmap(whole, 0, top, whole.width, bottom - top).also { if (it !== whole) whole.recycle() }
    }

    private const val MAX_PIXELS = 40_000_000L
    private const val DRAWN_BYTES = 16 * 1024 * 1024
    private const val JPEG_QUALITY = 95
    private const val RELOAD_DELAY_MS = 50L
    private const val UNLOAD_DELAY_MS = 60_000L
    private const val IDLE_CHECK_MS = 500L
}
