package mihonai.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.format.DateFormat
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.getSystemService
import eu.kanade.presentation.components.AppBar
import eu.kanade.tachiyomi.ui.base.activity.BaseActivity
import eu.kanade.tachiyomi.util.view.setComposeContent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mihon.core.metro.metroGraph
import mihonai.translation.R
import mihonai.translation.SetupInfo
import mihonai.translation.TranslationStore
import mihonai.translation.model.ModelCatalog
import tachiyomi.presentation.core.components.material.Scaffold
import java.util.Date

/** 已翻譯的內容：看翻了多少、是用什麼設定翻的、是哪些漫畫的，挑一部分刪掉（之後會照現在的設定重翻）。 */
class TranslatedActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        registerSecureActivity(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setComposeContent {
            Scaffold(
                topBar = {
                    AppBar(
                        title = stringResource(R.string.mihonai_translated),
                        navigateUp = ::finish,
                        scrollBehavior = it,
                    )
                },
            ) { padding -> Translated(padding) }
        }
    }

    companion object {
        fun newIntent(context: Context) = Intent(context, TranslatedActivity::class.java)
    }
}

/** 一組可以一起刪掉的頁：[keys] 是它們的鑰匙。 */
private class Pages(val entries: List<TranslationStore.Entry>, val everything: Boolean = false) {
    val keys get() = entries.map { it.key }
    val bytes = entries.sumOf { it.bytes + it.repairBytes }
    val latest = entries.maxOfOrNull { it.savedAt } ?: 0

    /** 有幾張圖（同一張圖用不同設定翻過好幾次只算一張）。 */
    val images = entries.distinctBy { it.hash }.size
}

private class TranslatedChapter(val id: Long, val name: String, val pages: Pages)

private class TranslatedManga(val id: Long, val title: String?, val chapters: List<TranslatedChapter>) {
    val pages = Pages(chapters.flatMap { it.pages.entries }.distinctBy { it.key })
}

private class TranslatedLibrary(
    val all: Pages,
    /** 照翻的時候的設定分，最近用的排前面。 */
    val setups: List<Pair<String, Pages>>,
    val manga: List<TranslatedManga>,
    /** 不知道是哪一話的：加入這個畫面之前翻的，再看到那一頁就會歸到它的章節。 */
    val loose: Pages,
)

private suspend fun loadTranslated(context: Context): TranslatedLibrary = withContext(Dispatchers.IO) {
    val store = ReaderTranslation.engine.store
    val graph = context.metroGraph<ChapterTranslationGraph>()
    val entries = store.entries()
    val byHash = entries.groupBy { it.hash }
    val chapters = store.chapters().mapNotNull { (id, chapter) ->
        val pages = chapter.hashes.flatMap { byHash[it].orEmpty() }
        if (pages.isEmpty()) return@mapNotNull null
        // 章節已經從書庫移除的話查不到名字，仍然列出來才刪得掉
        val found = graph.getChapter.await(id)
        Triple(
            chapter.manga,
            found?.sourceOrder ?: Long.MAX_VALUE,
            TranslatedChapter(id, found?.name ?: "#$id", Pages(pages)),
        )
    }
    val manga = chapters.groupBy { it.first }.map { (id, list) ->
        TranslatedManga(id, graph.getManga.await(id)?.title, list.sortedByDescending { it.second }.map { it.third })
    }.sortedBy { it.title.orEmpty() }
    val known = store.chapters().values.flatMapTo(HashSet()) { it.hashes }
    TranslatedLibrary(
        all = Pages(entries, everything = true),
        setups = entries.groupBy { it.setup }.map { it.key to Pages(it.value) }.sortedByDescending { it.second.latest },
        manga = manga,
        loose = Pages(entries.filter { it.hash !in known }),
    )
}

@Composable
private fun Translated(padding: PaddingValues) {
    val context = LocalContext.current
    val engine = ReaderTranslation.engine
    val scope = rememberCoroutineScope()
    var version by remember { mutableIntStateOf(0) }
    val loaded by produceState<TranslatedLibrary?>(null, version) { value = loadTranslated(context) }
    var expanded by rememberSaveable { mutableStateOf<Long?>(null) }
    // 要刪的那一組和它的名字：先問過才刪
    var deleting by remember { mutableStateOf<Pair<String, Pages>?>(null) }

    @Composable
    fun summary(pages: Pages) = stringResource(
        R.string.mihonai_translated_pages,
        pages.images,
        Formatter.formatShortFileSize(context, pages.bytes),
        DateFormat.getDateFormat(context).format(Date(pages.latest)),
    )

    val data = loaded
    LazyColumn(contentPadding = padding) {
        if (data == null) {
            item(key = "loading") { CircularProgressIndicator(modifier = Modifier.padding(24.dp)) }
            return@LazyColumn
        }
        item(key = "note") {
            Text(
                text = stringResource(R.string.mihonai_translated_note),
                modifier = Modifier.padding(16.dp),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (data.all.entries.isEmpty()) {
            item(key = "empty") { Text(stringResource(R.string.mihonai_translated_empty), Modifier.padding(16.dp)) }
            return@LazyColumn
        }
        item(key = "all") {
            val title = stringResource(R.string.mihonai_translated_all)
            ListItem(
                headlineContent = { Text(title) },
                supportingContent = { Text(summary(data.all)) },
                trailingContent = { DeleteButton { deleting = title to data.all } },
            )
        }

        item(key = "setups") { SectionHeader(R.string.mihonai_translated_by_setup) }
        items(data.setups, key = { "setup-${it.first}" }) { (setup, pages) ->
            val info = SetupInfo.parse(setup)
            val title = setupTitle(setup, info)
            val current = info != null && engine.setup(info.language) == setup
            ListItem(
                headlineContent = { Text(title) },
                supportingContent = {
                    Text(
                        listOfNotNull(
                            stringResource(R.string.mihonai_translated_current).takeIf { current },
                            info?.let { setupOptions(it) },
                            summary(pages),
                        ).joinToString("\n"),
                    )
                },
                trailingContent = { DeleteButton { deleting = title to pages } },
            )
        }

        item(key = "manga") { SectionHeader(R.string.mihonai_translated_by_manga) }
        for (manga in data.manga) {
            item(key = "manga-${manga.id}") {
                val title = manga.title ?: stringResource(R.string.mihonai_translated_removed)
                ListItem(
                    modifier = Modifier.clickable { expanded = manga.id.takeIf { it != expanded } },
                    headlineContent = { Text(title) },
                    supportingContent = {
                        Text(
                            stringResource(R.string.mihonai_translated_chapters, manga.chapters.size) + "\n" +
                                summary(manga.pages),
                        )
                    },
                    trailingContent = { DeleteButton { deleting = title to manga.pages } },
                )
            }
            if (expanded == manga.id) {
                items(manga.chapters, key = { "chapter-${it.id}" }) { chapter ->
                    ListItem(
                        modifier = Modifier.padding(start = 16.dp),
                        headlineContent = { Text(chapter.name) },
                        supportingContent = { Text(summary(chapter.pages)) },
                        trailingContent = {
                            Row {
                                // 把這一話讀到的原文複製出去（一頁一段、一行一個對話框），拿去比較翻譯方式用
                                TextButton(
                                    onClick = {
                                        scope.launch {
                                            val pages = withContext(Dispatchers.IO) {
                                                // 同一張圖翻過好幾次的只拿一份
                                                engine.sourceLines(
                                                    chapter.pages.entries.distinctBy {
                                                        it.hash
                                                    }.map { it.key },
                                                )
                                            }
                                            val text = pages.joinToString("\n\n") { it.joinToString("\n") }
                                            context.getSystemService<ClipboardManager>()!!
                                                .setPrimaryClip(ClipData.newPlainText(chapter.name, text))
                                            val message = context.getString(
                                                R.string.mihonai_translated_copied,
                                                pages.size,
                                            )
                                            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                ) { Text(stringResource(R.string.mihonai_translated_copy)) }
                                DeleteButton { deleting = chapter.name to chapter.pages }
                            }
                        },
                    )
                }
            }
        }
        if (data.loose.entries.isNotEmpty()) {
            item(key = "loose") {
                val title = stringResource(R.string.mihonai_translated_loose)
                ListItem(
                    headlineContent = { Text(title) },
                    supportingContent = {
                        Text(stringResource(R.string.mihonai_translated_loose_summary) + "\n" + summary(data.loose))
                    },
                    trailingContent = { DeleteButton { deleting = title to data.loose } },
                )
            }
        }
    }

    deleting?.let { (title, pages) ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.mihonai_translated_delete_confirm, title)) },
            text = { Text(stringResource(R.string.mihonai_translated_delete_summary, pages.images)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleting = null
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                // 整個清空時連接縫的紀錄、哪一話看過哪些圖也清掉
                                if (pages.everything) engine.clearCache() else engine.deleteTranslations(pages.keys)
                            }
                            // 刪掉的頁可能屬於任何一話：整話翻譯的「翻好了」都重新算
                            ChapterTranslation.get(context).forgetResults()
                            ReaderTranslation.onSettingsChanged()
                            version++
                        }
                    },
                ) { Text(stringResource(R.string.mihonai_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.mihonai_cancel)) }
            },
        )
    }
}

@Composable
private fun DeleteButton(onClick: () -> Unit) {
    TextButton(onClick = onClick) { Text(stringResource(R.string.mihonai_delete)) }
}

@Composable
private fun SectionHeader(title: Int) {
    HorizontalDivider()
    Text(
        text = stringResource(title),
        modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
    )
}

/** 「GalTransl v4 4B・日文」。認不得的（很舊的名字）照原樣寫。 */
@Composable
private fun setupTitle(setup: String, info: SetupInfo?): String {
    if (info == null) return setup
    val model = ModelCatalog.translators.firstOrNull { it.id == info.model }
    val name = when {
        model == null -> info.model
        model.remote -> stringResource(R.string.mihonai_cloud)
        else -> model.name
    }
    return "$name・${stringResource(info.language.label)}"
}

/** 翻的時候其他的選項：用哪個文字辨識、有沒有跳過畫面上的字。 */
@Composable
private fun setupOptions(info: SetupInfo): String = listOfNotNull(
    stringResource(R.string.mihonai_translated_ocr, info.ocr.name),
    stringResource(R.string.mihonai_translated_plain).takeIf { info.plain },
).joinToString("・")
