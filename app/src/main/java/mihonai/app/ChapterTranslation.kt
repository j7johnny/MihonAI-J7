package mihonai.app

import android.content.Context
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkerParameters
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesTo
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.util.system.buildNotificationChannel
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.notify
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.app.di.appGraph
import mihon.core.metro.metroGraph
import mihonai.translation.HeatGovernor
import mihonai.translation.HeatLimits
import mihonai.translation.PageTranslation
import mihonai.translation.R
import mihonai.translation.SourceLanguage
import mihonai.translation.TranslationEngine
import mihonai.translation.llm.CloudException
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.interactor.GetChapter
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.manga.interactor.GetManga

/** 這裡需要、但 Mihon 的 AppGraph 沒有列出來的東西。由 Metro 自動併進去，不用修改上游的檔案。 */
@ContributesTo(AppScope::class)
interface ChapterTranslationGraph {
    val downloadProvider: DownloadProvider
    val getChapter: GetChapter
    val getChaptersByMangaId: GetChaptersByMangaId
    val getManga: GetManga
}

/**
 * 把已下載的章節整話先翻好。
 *
 * 結果和閱讀時共用同一份快取（用圖片內容當鑰匙），所以之後打開就直接是譯文。
 * 佇列存在手機裡：中途被系統停掉、重新開機，都會從沒翻完的那一頁接著做。
 */
class ChapterTranslation private constructor(private val context: Context) {

    /** [cooling]：太熱停下來了。這時 [celsius] 是電池現在幾度，[resumeAt] 是要降到幾度才繼續。 */
    data class Progress(
        val chapterId: Long,
        val title: String,
        val page: Int,
        val pages: Int,
        val cooling: Boolean,
        val celsius: Float? = null,
        val resumeAt: Float? = null,
    )

    private val preferences = context.getSharedPreferences("mihonai_chapters", Context.MODE_PRIVATE)
    private val engine get() = ReaderTranslation.engine

    /** 整話連續翻會讓手機很燙：照電池溫度放慢、休息，太熱就停下來等降溫。 */
    private val heat = HeatGovernor(
        limits = { engine.settings.heat.value.background },
        read = { engine.heat.read() },
        now = SystemClock::elapsedRealtime,
        sleep = { delay(it) },
    )

    private val _queue = MutableStateFlow(
        preferences.getString(KEY_QUEUE, "").orEmpty().split(',').mapNotNull { it.toLongOrNull() },
    )

    /** 等著翻的章節，第一個是正在翻的。 */
    val queue: StateFlow<List<Long>> = _queue.asStateFlow()

    private val _progress = MutableStateFlow<Progress?>(null)
    val progress: StateFlow<Progress?> = _progress.asStateFlow()

    /** 章節 → 用哪一組模型翻好的；有頁面失敗時前面加上 [FAILED]。 */
    private val _results = MutableStateFlow(
        preferences.all.mapNotNull { (key, value) ->
            key.removePrefix(KEY_RESULT).toLongOrNull()?.let { it to value.toString() }
        }.toMap(),
    )
    val results: StateFlow<Map<Long, String>> = _results.asStateFlow()

    /**
     * 要「重翻」的章節：別的設定翻好的頁不沿用，照現在的設定另外翻一份，舊的那份留著
     * （之後設定換到哪一組，看到的就是哪一組翻的）。和佇列一樣存在手機裡；整話翻完或被取消才拿掉。
     * 有頁面沒翻成功的留著：再按一次「翻譯」時，那幾頁才不會拿舊的那份來充數。
     */
    private val redoing = MutableStateFlow(
        preferences.getString(KEY_REDO, "").orEmpty().split(',').mapNotNull { it.toLongOrNull() }.toSet(),
    )

    /** [redo]：重翻，見 [redoing]。 */
    fun enqueue(chapterIds: Collection<Long>, redo: Boolean = false) {
        if (chapterIds.isEmpty()) return
        // 先記再進佇列：正在跑的那一邊一看到這一話，就已經知道要重翻
        if (redo) setRedo { it + chapterIds }
        setQueue { queue -> queue + chapterIds.filter { it !in queue } }
        // 接在正在執行的後面：剛好翻完最後一話時加進來的也不會漏掉
        start(ExistingWorkPolicy.APPEND_OR_REPLACE)
    }

    fun cancel(chapterId: Long) {
        setQueue { it - chapterId }
        setRedo { it - chapterId }
    }

    fun cancelAll() {
        setQueue { emptyList() }
        setRedo { emptySet() }
    }

    fun forgetResults() {
        preferences.edit { _results.value.keys.forEach { remove("$KEY_RESULT$it") } }
        _results.value = emptyMap()
    }

    /** 對照表改過：這部漫畫的章節可以再翻一次（沒有用到的頁會直接沿用）。 */
    suspend fun forgetResults(mangaId: Long) {
        val chapters = context.metroGraph<ChapterTranslationGraph>().getChaptersByMangaId.await(mangaId).map { it.id }
        preferences.edit { chapters.forEach { remove("$KEY_RESULT$it") } }
        _results.update { it - chapters.toSet() }
    }

    /** 設定（例如「只在充電時」、最低電量）改變後，照新的條件重新排程。電量太低而停下來時也是走這裡。 */
    fun reschedule() {
        if (_queue.value.isNotEmpty()) start(ExistingWorkPolicy.REPLACE)
    }

    /** 沒在充電，而且電量低於設定的下限：先不翻，等接上充電器。 */
    fun isBatteryLow() = engine.heat.tooLow(engine.settings.minBattery.value)

    private fun start(policy: ExistingWorkPolicy) {
        // 電量太低時也是等充電：沒插電的話電量只會更低
        val waiting = isBatteryLow()
        val constraints = Constraints.Builder()
            .setRequiresCharging(engine.settings.onlyCharging.value || waiting)
            .setRequiresBatteryNotLow(true)
            .build()
        val request = OneTimeWorkRequestBuilder<ChapterTranslationWorker>()
            .setConstraints(constraints)
            .setInputData(Data.Builder().putBoolean(ChapterTranslationWorker.KEY_WAITING, waiting).build())
            .build()
        context.workManager.enqueueUniqueWork(WORK_NAME, policy, request)
    }

    private fun setQueue(change: (List<Long>) -> List<Long>) {
        _queue.update(change)
        preferences.edit { putString(KEY_QUEUE, _queue.value.joinToString(",")) }
    }

    private fun setRedo(change: (Set<Long>) -> Set<Long>) {
        if (change(redoing.value) == redoing.value) return
        redoing.update(change)
        preferences.edit { putString(KEY_REDO, redoing.value.joinToString(",")) }
    }

    private fun setResult(chapterId: Long, result: String) {
        _results.update { it + (chapterId to result) }
        preferences.edit { putString("$KEY_RESULT$chapterId", result) }
    }

    /** 由 [ChapterTranslationWorker] 呼叫：一話一話翻到佇列空了為止。 */
    internal suspend fun run() {
        ReaderTranslation.isBackgroundActive = true
        try {
            while (true) {
                val chapterId = _queue.value.firstOrNull() ?: break
                // 每個語言各有各的模型組合；還不知道是哪個語言就出錯的話，記在日文的
                var setup = engine.setup(SourceLanguage.JAPANESE)
                val complete = try {
                    translateChapter(chapterId) { setup = engine.setup(it) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: CloudException) {
                    // 雲端連不上或被拒絕：後面每一頁都會一樣。這一話留在佇列裡，等一下再從這一頁接著做
                    logcat(LogPriority.WARN, e) { "The cloud API failed; chapter $chapterId stays queued" }
                    throw e
                } catch (e: BatteryLowException) {
                    // 這一話留在佇列裡，接上充電器後從這一頁接著做
                    throw e
                } catch (e: Exception) {
                    logcat(LogPriority.ERROR, e) { "Failed to translate chapter $chapterId" }
                    false
                }
                // 翻到一半被使用者取消的不算
                if (chapterId in _queue.value) {
                    if (complete != null) setResult(chapterId, if (complete) setup else "$FAILED$setup")
                    setQueue { it - chapterId }
                    // 有頁面沒翻成功的還記著要重翻（見 [redoing]）
                    if (complete != false) setRedo { it - chapterId }
                }
            }
        } finally {
            _progress.value = null
            ReaderTranslation.isBackgroundActive = false
        }
    }

    /** 回傳是不是每一頁都成功；章節已經不在了回傳 null。一知道原文的語言就告訴 [onLanguage]。 */
    private suspend fun translateChapter(chapterId: Long, onLanguage: (SourceLanguage) -> Unit): Boolean? {
        val graph = context.metroGraph<ChapterTranslationGraph>()
        val chapter = graph.getChapter.await(chapterId) ?: return null
        val manga = graph.getManga.await(chapter.mangaId) ?: return null
        val source = context.appGraph.sourceManager.getOrStub(manga.source)
        val downloads = context.appGraph.downloadManager
        if (!downloads.isChapterDownloadedOnDisk(chapter.name, chapter.scanlator, chapter.url, manga.title, source)) {
            return null
        }
        // 順便讓 ReaderTranslation 記住這部漫畫的語言
        val language = ReaderTranslation.language(manga).also(onLanguage)
        // 這個語言的模型不在了（例如排進佇列之後才刪掉）：記成沒翻成功，下載之後可以再翻
        if (!engine.isReady(language)) return false

        val loader = DownloadPageLoader(ReaderChapter(chapter), manga, source, downloads, graph.downloadProvider)
        try {
            val pages = loader.getPages()
            return translate(chapterId, manga.id, language, "${manga.title} - ${chapter.name}", pages)
        } finally {
            loader.recycle()
        }
    }

    /** 一頁在翻譯時，同時讀下一頁的字、補前面幾頁的背景（見 [ReaderTranslation.readInBackground]）。 */
    private suspend fun translate(
        chapterId: Long,
        manga: Long,
        language: SourceLanguage,
        title: String,
        pages: List<ReaderPage>,
    ): Boolean? =
        coroutineScope {
            var previous: PageTranslation? = null
            // previous 是哪一頁的
            var translated: ReaderPage? = null
            // 當前文用的前面幾頁（舊的在前）。沒翻成功的頁不放，也不因為它就把更前面的丟掉
            val recent = ArrayDeque<PageTranslation>()
            var complete = true
            val repairs = ArrayDeque<Job>()

            suspend fun attempt(page: ReaderPage, block: suspend () -> Unit) = try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: CloudException) {
                // 不是這一頁的問題，不要一頁一頁試下去（見 run）
                throw e
            } catch (e: Throwable) {
                // 包括很大的圖讓記憶體不夠：略過這一頁，其他頁繼續
                logcat(LogPriority.ERROR, e) { "Failed to translate page ${page.number} of $title" }
                complete = false
            }

            for ((index, page) in pages.withIndex()) {
                if (isBatteryLow()) {
                    // 翻好的頁把背景補完再停：接著做的時候這幾頁不會再碰
                    repairs.joinAll()
                    throw BatteryLowException()
                }
                val progress = Progress(chapterId, title, index + 1, pages.size, cooling = false)
                _progress.value = progress
                var rested = 0L
                // 開始之前要等的事。等到一半這一話被取消，就不用等了
                coroutineScope {
                    val waiting = launch {
                        do {
                            // 手機熱了先休息
                            rested += heat.rest {
                                _progress.value = progress.copy(
                                    cooling = true,
                                    celsius = heat.state.batteryC,
                                    resumeAt = engine.settings.heat.value.background.resume,
                                )
                            }
                            _progress.value = progress
                            // 正在看漫畫的話，先把那邊眼前的頁翻完；那邊用的是別的翻譯模型就等到看完。
                            // 休息完才看：休息的那段時間讀者可能打開了閱讀器
                            ReaderTranslation.awaitSameModel(language)
                            ReaderTranslation.awaitIdle()
                            // 等閱讀器等了很久，那邊可能把手機用熱了：太熱就再休息一次
                        } while (heat.isStopped())
                    }
                    val removed = launch {
                        _queue.first { chapterId !in it }
                        waiting.cancel()
                    }
                    waiting.join()
                    removed.cancel()
                }
                _progress.value = progress
                if (chapterId !in _queue.value) {
                    coroutineContext.cancelChildren()
                    return@coroutineScope null
                }
                ReaderTranslation.restedInBackground(page, rested)
                val started = SystemClock.elapsedRealtime()

                // 每一頁都看一次：正在翻的這一話也可能翻到一半才被要求重翻
                val fresh = chapterId in redoing.value
                val next = pages.getOrNull(index + 1)
                val reading = launch {
                    try {
                        if (next != null) ReaderTranslation.readInBackground(next, manga, fresh)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        // 輪到那一頁時會再讀一次
                        logcat(LogPriority.WARN, e) { "Failed to read page ${next?.number} of $title" }
                    }
                }
                attempt(page) {
                    val before = previous
                    val above = translated
                    val translation =
                        ReaderTranslation.translateInBackground(page, manga, chapterId, recent.toList(), fresh)
                    previous = translation
                    if (translation != null) {
                        recent += translation
                        if (recent.size > TranslationEngine.HISTORY_PAGES) recent.removeFirst()
                    }
                    translated = page
                    if (translation != null) {
                        // 先排好補背景：接縫要等很久或被取消時，這一頁的速度紀錄才收得了尾
                        repairs += launch {
                            attempt(page) { ReaderTranslation.repairInBackground(page, manga, translation) }
                        }
                        // 條漫被切成兩張圖的字：上一頁緊鄰（中間沒有失敗的頁）才接得起來
                        if (before != null && above != null && above === pages.getOrNull(index - 1)) {
                            ReaderTranslation.joinInBackground(above, before, page, translation, manga)
                        }
                    }
                }
                reading.join()
                // 補背景跟不上時等一下，不要越積越多
                while (repairs.size > MAX_REPAIRS) repairs.removeFirst().join()
                // 越熱，做完之後休息越久；最後一頁欠的留到下一話
                // 送到雲端翻的頁，時間大多在等回應，手機沒在算：不用為它休息（太熱時照樣會停）
                heat.worked(if (engine.usesCloud(language)) 0 else SystemClock.elapsedRealtime() - started)
            }
            repairs.joinAll()
            complete
        }

    /** 沒翻完的接著做，並留意新下載好的章節。 */
    private fun observe(scope: CoroutineScope) {
        if (_queue.value.isNotEmpty()) start(ExistingWorkPolicy.KEEP)
        context.appGraph.downloadManager.statusFlow()
            .filter { it.status == Download.State.DOWNLOADED }
            .onEach {
                // 這個來源的語言用的模型還沒下載就不排：排了也只會整話失敗
                val ready = engine.isReady(engine.settings.language(it.source.lang))
                if (engine.settings.translateDownloads.value && ready) enqueue(listOf(it.chapter.id))
            }
            .launchIn(scope)
    }

    companion object {
        const val FAILED = "!"
        private const val WORK_NAME = "MihonAIChapterTranslation"
        private const val KEY_QUEUE = "queue"
        private const val KEY_REDO = "redo"
        private const val KEY_RESULT = "chapter_"
        private const val MAX_REPAIRS = 2

        @Volatile
        private var instance: ChapterTranslation? = null

        fun get(context: Context): ChapterTranslation = instance ?: synchronized(this) {
            instance ?: ChapterTranslation(context.applicationContext).also { instance = it }
        }

        /** App 啟動時呼叫。 */
        fun start(context: Context, scope: CoroutineScope) = get(context).observe(scope)
    }
}

/** 電量低於設定的下限：整話翻譯停在這一頁，等接上充電器。 */
internal class BatteryLowException : Exception()

/** 在背景執行 [ChapterTranslation]，並用通知顯示進度。 */
class ChapterTranslationWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {

    private val translation = ChapterTranslation.get(context)

    override suspend fun doWork(): Result {
        if (translation.queue.value.isEmpty()) return Result.success()
        NotificationManagerCompat.from(applicationContext).createNotificationChannel(
            buildNotificationChannel(CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW) {
                setName(applicationContext.getString(R.string.mihonai_channel))
                setShowBadge(false)
            },
        )
        // 佇列裡可能有不同語言的漫畫：有任何一個語言能翻就開始，不能翻的章節會記成沒翻成功
        if (SourceLanguage.entries.none(ReaderTranslation.engine::isReady)) return Result.failure()
        // 這一個是不是因為電量太低、排成「充電時才做」的
        val waited = inputData.getBoolean(KEY_WAITING, false)
        if (translation.isBatteryLow()) {
            // 排進來之後電量才掉下去的：換成等充電。已經是等充電的還讀到沒插電（系統和我們讀到的不一樣）：
            // 不再換，交給系統晚一點再試，才不會換了又馬上開始、開始又換
            return if (waited) Result.retry() else waitForCharging()
        }
        if (waited) {
            // 接上充電器了：換回平常的排程再開始。不換的話，之後電量夠了拔掉充電器也會被系統停下來
            translation.reschedule()
            return Result.success()
        }
        NotificationManagerCompat.from(applicationContext).cancel(NOTIFICATION_STOPPED)
        setForegroundSafely()
        return withContext(Dispatchers.Default) {
            val updates = translation.progress
                .onEach { if (it != null) applicationContext.notify(NOTIFICATION, notification()) }
                .launchIn(this)
            try {
                translation.run()
            } catch (_: CloudException) {
                // 佇列還在：過一陣子再試（間隔會越拉越長）
                return@withContext Result.retry()
            } catch (_: BatteryLowException) {
                return@withContext waitForCharging()
            } finally {
                updates.cancel()
            }
            Result.success()
        }
    }

    /** 佇列還在：告訴使用者為什麼停了，換成「充電時才做」的排程（這一個工作會被它取代）。 */
    private fun waitForCharging(): Result {
        val minimum = ReaderTranslation.engine.settings.minBattery.value
        val stopped = applicationContext.notificationBuilder(CHANNEL) {
            setSmallIcon(android.R.drawable.ic_menu_edit)
            setContentTitle(applicationContext.getString(R.string.mihonai_channel))
            setContentText(applicationContext.getString(R.string.mihonai_downloads_battery_low, minimum))
            setContentIntent(DownloadedTranslationActivity.pendingIntent(applicationContext))
            setAutoCancel(true)
        }.build()
        applicationContext.notify(NOTIFICATION_STOPPED, stopped)
        translation.reschedule()
        return Result.success()
    }

    override suspend fun getForegroundInfo() = ForegroundInfo(
        NOTIFICATION,
        notification(),
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
    )

    private fun notification() = applicationContext.notificationBuilder(CHANNEL) {
        val progress = translation.progress.value
        setSmallIcon(android.R.drawable.ic_menu_edit)
        setContentTitle(progress?.title ?: applicationContext.getString(R.string.mihonai_channel))
        if (progress != null) {
            setContentText(progress.describe(applicationContext, translation.queue.value.size))
            setProgress(progress.pages, progress.page, false)
        }
        setContentIntent(DownloadedTranslationActivity.pendingIntent(applicationContext))
        setOngoing(true)
        setOnlyAlertOnce(true)
    }.build()

    companion object {
        /** 排程時電量太低，排成「充電時才做」的（見 [ChapterTranslation.isBatteryLow]）。 */
        const val KEY_WAITING = "waiting_for_charger"
        private const val CHANNEL = "mihonai_translation"
        private const val NOTIFICATION = -9001
        private const val NOTIFICATION_STOPPED = -9002
    }
}

internal fun ChapterTranslation.Progress.describe(context: Context, queued: Int): String = when {
    !cooling -> context.getString(R.string.mihonai_downloads_progress, page, pages, queued)
    // 是電池溫度讓它停的才寫得出要等到幾度；系統自己說過熱的時候電池可能還沒那麼熱
    celsius != null && resumeAt != null && celsius > resumeAt ->
        context.getString(R.string.mihonai_downloads_cooling_at, degrees(celsius), degrees(resumeAt))
    else -> context.getString(R.string.mihonai_downloads_cooling)
}
