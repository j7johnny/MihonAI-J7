package mihonai.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import eu.kanade.presentation.components.AppBar
import eu.kanade.tachiyomi.ui.base.activity.BaseActivity
import eu.kanade.tachiyomi.util.view.setComposeContent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mihon.app.di.appGraph
import mihon.core.metro.metroGraph
import mihonai.translation.R
import mihonai.translation.llm.Term
import tachiyomi.domain.manga.model.Manga
import tachiyomi.presentation.core.components.material.Scaffold

/** 每部漫畫的人名對照表：新增、修改、刪除。沒有指定漫畫時先選一部。 */
class GlossaryActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        registerSecureActivity(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val requested = intent.getLongExtra(EXTRA_MANGA, NONE).takeIf { it != NONE }
        setComposeContent {
            var selected by rememberSaveable { mutableStateOf(requested) }
            val library by produceState<List<Manga>?>(null) { value = loadManga(this@GlossaryActivity, requested) }
            val manga = library?.firstOrNull { it.id == selected }
            // 從清單點進來的，返回時先回到清單
            BackHandler(enabled = requested == null && selected != null) { selected = null }
            Scaffold(
                topBar = {
                    AppBar(
                        title = stringResource(R.string.mihonai_names),
                        subtitle = manga?.title,
                        navigateUp = onBackPressedDispatcher::onBackPressed,
                        scrollBehavior = it,
                    )
                },
            ) { padding ->
                val id = selected
                if (id != null) Names(id, padding) else MangaList(library, padding) { selected = it }
            }
        }
    }

    companion object {
        private const val EXTRA_MANGA = "manga"
        private const val NONE = -1L

        fun newIntent(context: Context, manga: Long = NONE) =
            Intent(context, GlossaryActivity::class.java).putExtra(EXTRA_MANGA, manga)
    }
}

/** 書庫裡的漫畫，加上 [requested] 和不在書庫、但有對照表的。 */
private suspend fun loadManga(context: Context, requested: Long?): List<Manga> = withContext(Dispatchers.IO) {
    val library = context.appGraph.getFavorites.await()
    val getManga = context.metroGraph<ChapterTranslationGraph>().getManga
    val others =
        (ReaderTranslation.engine.glossaries.all() + listOfNotNull(requested)).toSet() - library.map { it.id }.toSet()
    (library + others.mapNotNull { getManga.await(it) }).sortedBy { it.title }
}

@Composable
private fun MangaList(library: List<Manga>?, padding: PaddingValues, onSelect: (Long) -> Unit) {
    val glossaries = ReaderTranslation.engine.glossaries
    LazyColumn(contentPadding = padding) {
        when {
            library == null -> item { CircularProgressIndicator(modifier = Modifier.padding(24.dp)) }
            library.isEmpty() -> item {
                Text(stringResource(R.string.mihonai_names_no_manga), modifier = Modifier.padding(24.dp))
            }
            else -> items(library, key = { it.id }) { manga ->
                val glossary by remember { glossaries.get(manga.id) }.collectAsState()
                ListItem(
                    modifier = Modifier.clickable { onSelect(manga.id) },
                    headlineContent = { Text(manga.title) },
                    supportingContent = { Text(stringResource(R.string.mihonai_names_count, glossary.terms.size)) },
                )
            }
        }
    }
}

/** 正在編輯的一項。[old] 是修改前的原文，新增時是 null。 */
private class Editing(val old: String?, val source: String, val target: String)

@Composable
private fun Names(manga: Long, padding: PaddingValues) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val glossaries = ReaderTranslation.engine.glossaries
    val glossary by remember(manga) { glossaries.get(manga) }.collectAsState()
    var editing by remember { mutableStateOf<Editing?>(null) }
    var clearing by remember { mutableStateOf(false) }

    // 自動學到的狀聲詞（見 SoundEffects）：存的是模型的寫法，轉成畫上去的樣子再列出來
    val sounds by produceState(emptyList<Pair<String, String>>(), glossary.sounds) {
        value = withContext(Dispatchers.Default) {
            glossary.learnedSounds.map { (key, sound) -> key to ReaderTranslation.engine.shown(sound) }
        }
    }

    fun change(edit: () -> Unit) {
        editing = null
        scope.launch {
            withContext(Dispatchers.IO) { edit() }
            ChapterTranslation.get(context).forgetResults(manga)
            ReaderTranslation.onSettingsChanged()
        }
    }

    LazyColumn(contentPadding = padding) {
        item(key = "add") {
            ListItem(
                modifier = Modifier.clickable { editing = Editing(null, "", "") },
                headlineContent = { Text(stringResource(R.string.mihonai_names_add)) },
                supportingContent = {
                    Text(
                        stringResource(
                            if (glossary.terms.isEmpty()) R.string.mihonai_names_empty else R.string.mihonai_names_note,
                        ),
                    )
                },
                colors = ListItemDefaults.colors(headlineColor = MaterialTheme.colorScheme.primary),
            )
            HorizontalDivider()
        }
        items(glossary.terms, key = { "term-${it.source}" }) { term ->
            ListItem(
                modifier = Modifier.clickable { editing = Editing(term.source, term.source, term.target) },
                headlineContent = { Text(term.target) },
                supportingContent = { Text(term.source) },
                trailingContent = {
                    TextButton(onClick = { change { glossaries.remove(manga, term.source) } }) {
                        Text(stringResource(R.string.mihonai_delete))
                    }
                },
            )
        }
        val suggestions = glossary.suggestions
        if (suggestions.isNotEmpty()) {
            item(key = "suggestions") {
                HorizontalDivider()
                Text(
                    text = stringResource(R.string.mihonai_names_suggestions),
                    modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            items(suggestions, key = { "suggestion-$it" }) { name ->
                ListItem(
                    modifier = Modifier.clickable { editing = Editing(null, name, "") },
                    headlineContent = { Text(name) },
                    trailingContent = {
                        TextButton(onClick = { scope.launch(Dispatchers.IO) { glossaries.dismiss(manga, name) } }) {
                            Text(stringResource(R.string.mihonai_names_ignore))
                        }
                    },
                )
            }
        }
        if (sounds.isNotEmpty()) {
            item(key = "sounds") {
                HorizontalDivider()
                Text(
                    text = stringResource(R.string.mihonai_sounds),
                    modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = stringResource(R.string.mihonai_sounds_note),
                    modifier = Modifier.padding(horizontal = 16.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            items(sounds, key = { "sound-${it.first}" }) { (key, sound) ->
                ListItem(
                    headlineContent = { Text(sound) },
                    supportingContent = { Text(key) },
                    trailingContent = {
                        TextButton(onClick = { scope.launch(Dispatchers.IO) { glossaries.forgetSound(manga, key) } }) {
                            Text(stringResource(R.string.mihonai_delete))
                        }
                    },
                )
            }
        }
        // 忽略過的字不會列出來，但也要能清掉
        if (glossary.terms.isNotEmpty() || glossary.seen.isNotEmpty()) {
            item(key = "clear") {
                HorizontalDivider()
                ListItem(
                    modifier = Modifier.clickable { clearing = true },
                    headlineContent = { Text(stringResource(R.string.mihonai_names_clear)) },
                    supportingContent = { Text(stringResource(R.string.mihonai_names_clear_note)) },
                    colors = ListItemDefaults.colors(headlineColor = MaterialTheme.colorScheme.error),
                )
            }
        }
    }

    editing?.let { item ->
        NameDialog(item, onDismiss = { editing = null }) { term ->
            change { glossaries.put(manga, term, item.old) }
        }
    }
    if (clearing) {
        AlertDialog(
            onDismissRequest = { clearing = false },
            title = { Text(stringResource(R.string.mihonai_names_clear_confirm)) },
            text = { Text(stringResource(R.string.mihonai_names_clear_summary)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        clearing = false
                        change { glossaries.clear(manga) }
                    },
                ) { Text(stringResource(R.string.mihonai_names_clear)) }
            },
            dismissButton = {
                TextButton(onClick = { clearing = false }) { Text(stringResource(R.string.mihonai_cancel)) }
            },
        )
    }
}

@Composable
private fun NameDialog(item: Editing, onDismiss: () -> Unit, onSave: (Term) -> Unit) {
    var source by remember { mutableStateOf(item.source) }
    var target by remember { mutableStateOf(item.target) }
    val term = Term(source.trim(), target.trim())
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.mihonai_names_edit)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = source,
                    onValueChange = { source = it },
                    label = { Text(stringResource(R.string.mihonai_names_source)) },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = target,
                    onValueChange = { target = it },
                    label = { Text(stringResource(R.string.mihonai_names_target)) },
                    singleLine = true,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(term) },
                enabled = term.source.isNotEmpty() && term.target.isNotEmpty(),
            ) { Text(stringResource(R.string.mihonai_names_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.mihonai_cancel)) }
        },
    )
}
