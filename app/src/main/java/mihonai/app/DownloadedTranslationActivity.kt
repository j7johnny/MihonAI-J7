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

/** 一部漫畫和它已下載的章節，照閱讀順序。 */
private class DownloadedManga(val manga: Manga, val chapters: List<Chapter>)

private suspend fun loadDownloads(context: Context): List<DownloadedManga> = withContext(Dispatchers.IO) {
    val downloads = context.appGraph.downloadManager
    val getChapters = context.metroGraph<ChapterTranslationGraph>().getChaptersByMangaId
    val library = context.appGraph.getFavorites.await()
    val counts = downloads.getDownloadCounts(library)
    library.filter { (counts[it.id] ?: 0) > 0 }
        .map { manga ->
            val chapters = getChapters.await(manga.id)
            val downloaded = downloads.getDownloadedChapterIds(chapters, manga)
            DownloadedManga(manga, chapters.filter { it.id in downloaded }.sortedByDescending { it.sourceOrder })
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

    val setup = engine.setup
    fun isDone(chapter: Chapter) = results[chapter.id] == setup

    fun enqueue(chapters: List<Chapter>) {
        if (engine.isReady()) {
            translation.enqueue(chapters.filterNot(::isDone).map { it.id })
        } else {
            Toast.makeText(context, R.string.mihonai_not_ready, Toast.LENGTH_LONG).show()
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
                    supportingContent = current?.let {
                        {
                            Column {
                                Text(it.describe(context, queue.size))
                                LinearProgressIndicator(
                                    progress = { it.page.toFloat() / it.pages },
                                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                                )
                            }
                        }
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
                        modifier = Modifier.clickable { enqueue(loaded.flatMap { it.chapters }) },
                        colors = ListItemDefaults.colors(
                            headlineColor = MaterialTheme.colorScheme.primary,
                        ),
                    )
                }
                for (item in loaded) {
                    item(key = "manga-${item.manga.id}") {
                        val done = item.chapters.count(::isDone)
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
                                    onClick = { enqueue(item.chapters) },
                                    enabled = done < item.chapters.size,
                                ) { Text(stringResource(R.string.mihonai_downloads_start)) }
                            },
                        )
                    }
                    if (expanded == item.manga.id) {
                        items(item.chapters, key = { "chapter-${it.id}" }) { chapter ->
                            ListItem(
                                modifier = Modifier.padding(start = 16.dp),
                                headlineContent = { Text(chapter.name) },
                                supportingContent = if (results[chapter.id] == ChapterTranslation.FAILED + setup) {
                                    { Text(stringResource(R.string.mihonai_downloads_failed)) }
                                } else {
                                    null
                                },
                                trailingContent = {
                                    when {
                                        chapter.id == progress?.chapterId ->
                                            CircularProgressIndicator(modifier = Modifier.padding(8.dp))
                                        chapter.id in queue ->
                                            TextButton(onClick = { translation.cancel(chapter.id) }) {
                                                Text(stringResource(R.string.mihonai_downloads_queued))
                                            }
                                        isDone(chapter) -> Text(stringResource(R.string.mihonai_downloads_done))
                                        else -> TextButton(onClick = { enqueue(listOf(chapter)) }) {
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
