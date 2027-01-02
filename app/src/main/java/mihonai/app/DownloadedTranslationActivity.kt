package mihonai.app

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.components.AppBar
import eu.kanade.tachiyomi.ui.base.activity.BaseActivity
import eu.kanade.tachiyomi.util.view.setComposeContent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import mihon.app.di.appGraph
import mihon.core.metro.metroGraph
import mihonai.translation.R
import mihonai.translation.SourceLanguage
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.presentation.core.components.material.Scaffold

/** 書庫裡已下載的章節：選要先翻好的。 */
class DownloadedTranslationActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        registerSecureActivity(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setComposeContent {
            Scaffold(
                topBar = {
                    AppBar(
                        title = stringResource(R.string.mihonai_downloads),
                        navigateUp = ::finish,
                        scrollBehavior = it,
                    )
                },
            ) { padding -> DownloadedChapters(padding) }
        }
    }

    companion object {
        fun newIntent(context: Context) = Intent(context, DownloadedTranslationActivity::class.java)

        fun pendingIntent(context: Context): PendingIntent =
            PendingIntent.getActivity(context, 0, newIntent(context), PendingIntent.FLAG_IMMUTABLE)
    }
}

/** 一部漫畫和它已下載的章節，照閱讀順序。[language]：原文的語言，決定用哪一組模型翻。 */
private class DownloadedManga(val manga: Manga, val chapters: List<Chapter>, val language: SourceLanguage)

private suspend fun loadDownloads(context: Context): List<DownloadedManga> = withContext(Dispatchers.IO) {
    val downloads = context.appGraph.downloadManager
    val getChapters = context.metroGraph<ChapterTranslationGraph>().getChaptersByMangaId
    val library = context.appGraph.getFavorites.await()
    val counts = downloads.getDownloadCounts(library)
    library.filter { (counts[it.id] ?: 0) > 0 }
        .map { manga ->
            val chapters = getChapters.await(manga.id)
            val downloaded = downloads.getDownloadedChapterIds(chapters, manga)
            DownloadedManga(
                manga,
                chapters.filter { it.id in downloaded }.sortedByDescending { it.sourceOrder },
                ReaderTranslation.language(manga),
            )
        }
        .filter { it.chapters.isNotEmpty() }
        .sortedBy { it.manga.title }
}

@Composable
private fun DownloadedChapters(padding: PaddingValues) {
    val context = LocalContext.current
    val engine = ReaderTranslation.engine
    val translation = remember { ChapterTranslation.get(context) }
    val queue by translation.queue.collectAsState()
    val progress by translation.progress.collectAsState()
    val results by translation.results.collectAsState()
    val library by produceState<List<DownloadedManga>?>(null) {
        context.appGraph.downloadCache.changes.collectLatest { value = loadDownloads(context) }
    }
    var expanded by rememberSaveable { mutableStateOf<Long?>(null) }

    // 用別的設定翻好的也算翻好了：翻好的頁會沿用（見 TranslationEngine.key）
    fun isDone(item: DownloadedManga, chapter: Chapter) =
        results[chapter.id]?.takeUnless { it.startsWith(ChapterTranslation.FAILED) }
            ?.let { engine.isFinished(it, item.language) } == true

    /** 翻過，但有頁面沒翻成功。 */
    fun isFailed(item: DownloadedManga, chapter: Chapter) = results[chapter.id]
        ?.takeIf { it.startsWith(ChapterTranslation.FAILED) }
        ?.let { engine.isFinished(it.removePrefix(ChapterTranslation.FAILED), item.language) } == true

    // 每一話看過的圖裡，有沒有沿用別的設定翻的那一份（見 TranslationEngine.key）。沒記過看了哪些圖的章節不在裡面
    // 佇列一變（排進去、翻完一話）就重新查：重翻完那一話記下的設定可能和原來一樣，results 不會變
    val reused by produceState(emptyMap<Long, Boolean>(), library, results, queue) {
        value = withContext(Dispatchers.IO) {
            val seen = engine.store.chapters()
            library.orEmpty().flatMap { item ->
                item.chapters.mapNotNull { chapter ->
                    seen[chapter.id]?.let { chapter.id to engine.reusesOtherSetup(it.hashes, item.language) }
                }
            }.toMap()
        }
    }

    /**
     * 翻好了，但看到的是別的設定翻的：可以照現在的設定另外翻一份（舊的留著，設定換回去就看到舊的）。
     * 整話翻譯當時記下的設定和現在的不一樣也算：「哪一話有哪些圖」的紀錄可能不全
     * （有這份紀錄之前翻的章節，重翻到一半取消的話只記到翻過的那幾頁）。這樣偶爾會多出一個其實不用翻的「重翻」
     * （兩份都有、設定換回舊的那一組時），按了馬上就好。
     */
    fun canRedo(item: DownloadedManga, chapter: Chapter) = isDone(item, chapter) &&
        (reused[chapter.id] == true || results[chapter.id] != engine.setup(item.language))

    /**
     * [chapters]：每部漫畫要翻哪幾話。模型還沒下載的語言不排，並告訴使用者是哪個語言。
     * [redo]：翻好的也排，而且不沿用別的設定翻的那一份。
     */
    fun enqueue(
        items: List<DownloadedManga>,
        redo: Boolean = false,
        chapters: (DownloadedManga) -> List<Chapter> = { it.chapters },
    ) {
        val (ready, missing) = items.partition { engine.isReady(it.language) }
        translation.enqueue(
            ready.flatMap { item -> chapters(item).filter { redo || !isDone(item, it) }.map { it.id } },
            redo,
        )
        val languages = missing.map { context.getString(it.language.label) }.distinct()
        if (languages.isNotEmpty()) {
            val message = context.getString(R.string.mihonai_not_ready, languages.joinToString("、"))
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
    }

    LazyColumn(contentPadding = padding) {
        if (queue.isNotEmpty()) {
            item(key = "progress") {
                val current = progress
                ListItem(
                    headlineContent = {
                        Text(current?.title ?: stringResource(R.string.mihonai_downloads_waiting, queue.size))
                    },
                    supportingContent = when {
                        current != null -> {
                            {
                                Column {
                                    Text(current.describe(context, queue.size))
                                    LinearProgressIndicator(
                                        progress = { current.page.toFloat() / current.pages },
                                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                                    )
                                }
                            }
                        }
                        // 還沒開始、也不會開始：寫出在等什麼
                        translation.isBatteryLow() -> {
                            {
                                val minimum = engine.settings.minBattery.collectAsState().value
                                Text(stringResource(R.string.mihonai_downloads_battery_low, minimum))
                            }
                        }
                        else -> null
                    },
                    trailingContent = {
                        TextButton(onClick = translation::cancelAll) { Text(stringResource(R.string.mihonai_cancel)) }
                    },
                )
                HorizontalDivider()
            }
        }
        val loaded = library
        when {
            loaded == null -> item(key = "loading") {
                CircularProgressIndicator(modifier = Modifier.padding(24.dp))
            }
            loaded.isEmpty() -> item(key = "empty") {
                Text(stringResource(R.string.mihonai_downloads_empty), modifier = Modifier.padding(24.dp))
            }
            else -> {
                item(key = "all") {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.mihonai_downloads_all)) },
                        modifier = Modifier.clickable { enqueue(loaded) },
                        colors = ListItemDefaults.colors(
                            headlineColor = MaterialTheme.colorScheme.primary,
                        ),
                    )
                }
                for (item in loaded) {
                    item(key = "manga-${item.manga.id}") {
                        val done = item.chapters.count { isDone(item, it) }
                        ListItem(
                            modifier = Modifier.clickable {
                                expanded = item.manga.id.takeIf { it != expanded }
                            },
                            headlineContent = { Text(item.manga.title) },
                            supportingContent = {
                                Text(stringResource(R.string.mihonai_downloads_count, done, item.chapters.size))
                            },
                            trailingContent = {
                                TextButton(
                                    onClick = { enqueue(listOf(item)) },
                                    enabled = done < item.chapters.size,
                                ) { Text(stringResource(R.string.mihonai_downloads_start)) }
                            },
                        )
                    }
                    if (expanded == item.manga.id) {
                        items(item.chapters, key = { "chapter-${it.id}" }) { chapter ->
                            val waiting = chapter.id == progress?.chapterId || chapter.id in queue
                            val redo = !waiting && canRedo(item, chapter)
                            ListItem(
                                modifier = Modifier.padding(start = 16.dp),
                                headlineContent = { Text(chapter.name) },
                                supportingContent = when {
                                    isFailed(item, chapter) -> {
                                        { Text(stringResource(R.string.mihonai_downloads_failed)) }
                                    }
                                    redo -> {
                                        { Text(stringResource(R.string.mihonai_downloads_other_setup)) }
                                    }
                                    else -> null
                                },
                                trailingContent = {
                                    when {
                                        chapter.id == progress?.chapterId ->
                                            CircularProgressIndicator(modifier = Modifier.padding(8.dp))
                                        chapter.id in queue ->
                                            TextButton(onClick = { translation.cancel(chapter.id) }) {
                                                Text(stringResource(R.string.mihonai_downloads_queued))
                                            }
                                        redo -> TextButton(
                                            onClick = { enqueue(listOf(item), redo = true) { listOf(chapter) } },
                                        ) { Text(stringResource(R.string.mihonai_downloads_redo)) }
                                        isDone(item, chapter) ->
                                            Text(stringResource(R.string.mihonai_downloads_done))
                                        else -> TextButton(onClick = { enqueue(listOf(item)) { listOf(chapter) } }) {
                                            Text(stringResource(R.string.mihonai_downloads_start))
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}
