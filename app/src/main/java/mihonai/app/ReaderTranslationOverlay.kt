package mihonai.app

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.viewer.webtoon.WebtoonViewer
import kotlinx.coroutines.awaitCancellation
import mihonai.translation.R
import mihonai.translation.SourceLanguage
import kotlin.math.abs

/** 閱讀器上的翻譯按鈕與進度。點一下開關翻譯，長按打開設定；旁邊是「看原文」和「人名」。 */
@Composable
fun ReaderTranslationOverlay(state: ReaderViewModel.State) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val engine = ReaderTranslation.engine
    val enabled by engine.settings.enabled.collectAsState()
    val chosenLanguage by engine.settings.sourceLanguage.collectAsState()
    val pagesAhead by engine.settings.pagesAhead.collectAsState()
    val peekButton by engine.settings.peekButton.collectAsState()
    val status by ReaderTranslation.status.collectAsState()
    val peeking by ReaderTranslation.peeking.collectAsState()
    val shownChanges by ReaderTranslation.shownChanges.collectAsState()

    val menuVisible = state.menuVisible
    val pages = state.currentChapter?.pages
    // 快看完一話時，下一話的前幾頁也先翻
    val nextPages = state.viewerChapters?.nextChapter?.pages
    val currentPage = state.currentPage
    val page = pages?.getOrNull(currentPage - 1)
    // 條漫一次看得到好幾頁，前後各一頁一起換
    val nearby = if (state.viewer is WebtoonViewer) 1 else 0

    val manga = state.manga
    // 這部漫畫的原文語言，決定用哪一組模型。來源標示的語言要查，查到之前是 null
    val language by produceState<SourceLanguage?>(null, manga, chosenLanguage) {
        value = manga?.let { ReaderTranslation.language(it) }
    }
    // 這個語言用的模型還沒下載
    var missing by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose { ReaderTranslation.release() }
    }
    LaunchedEffect(enabled, language, pagesAhead, pages, nextPages, currentPage) {
        val source = language
        if (!enabled || pages == null || source == null) return@LaunchedEffect
        // 只在閱讀器看得到的時候翻，切到別的 App 就暫停
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            missing = !engine.isReady(source)
            if (missing) {
                // 不翻，寫在按鈕上。另外提醒一次，每個語言就這麼一次：也有人就是要直接看原文
                if (engine.settings.remindOnce(source)) {
                    val message = context.getString(R.string.mihonai_not_ready, context.getString(source.label))
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                }
                return@repeatOnLifecycle
            }
            ReaderTranslation.focus(pages + nextPages.orEmpty(), currentPage - 1, source)
            try {
                awaitCancellation()
            } finally {
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) ReaderTranslation.pause()
            }
        }
    }
    LaunchedEffect(page) {
        // 翻到別頁就回到譯文
        if (page !in ReaderTranslation.peeking.value) ReaderTranslation.endPeek()
    }

    val translating = enabled && status is ReaderTranslation.Status.Translating
    val failed = (status as? ReaderTranslation.Status.Failed)?.takeIf { enabled }
    val isPeeking = peeking.isNotEmpty()
    val canPeek = remember(page, enabled, isPeeking, shownChanges) {
        enabled && page != null && ReaderTranslation.canPeek(page)
    }

    fun togglePeek() {
        if (isPeeking) {
            ReaderTranslation.endPeek()
        } else if (pages != null) {
            ReaderTranslation.peek(pages.filterIndexed { i, _ -> abs(i - (currentPage - 1)) <= nearby })
        }
    }

    Box(modifier = Modifier.fillMaxSize().statusBarsPadding()) {
        AnimatedVisibility(
            visible = menuVisible || translating || failed != null,
            modifier = Modifier
                .align(Alignment.TopEnd)
                // 選單打開時讓出頂端工具列的高度
                .padding(top = if (menuVisible) 100.dp else 12.dp, end = 12.dp),
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (menuVisible && manga != null) {
                    Pill(
                        description = stringResource(R.string.mihonai_names),
                        onClick = { context.startActivity(GlossaryActivity.newIntent(context, manga.id)) },
                    ) { PillText(stringResource(R.string.mihonai_names_short)) }
                }
                if (menuVisible && canPeek) {
                    val label = stringResource(if (isPeeking) R.string.mihonai_peek_back else R.string.mihonai_peek)
                    Pill(description = label, highlighted = isPeeking, onClick = ::togglePeek) { PillText(label) }
                }
                Pill(
                    description = stringResource(R.string.mihonai_toggle),
                    highlighted = enabled,
                    onClick = {
                        val source = language ?: SourceLanguage.JAPANESE
                        if (!enabled && !engine.isReady(source)) {
                            context.startActivity(TranslationSettingsActivity.newIntent(context, source))
                        } else {
                            engine.settings.setEnabled(!enabled)
                            ReaderTranslation.onSettingsChanged()
                        }
                    },
                    onLongClick = {
                        // 缺模型時直接打開那個語言的模型清單
                        val source = language.takeIf { enabled && missing }
                        context.startActivity(TranslationSettingsActivity.newIntent(context, source))
                    },
                ) {
                    if (translating) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    val current = status
                    val source = language
                    PillText(
                        when {
                            failed != null -> failureText(failed.error)
                            translating && current is ReaderTranslation.Status.Translating ->
                                stringResource(R.string.mihonai_translating, current.pageNumber)
                            enabled && missing && source != null ->
                                stringResource(R.string.mihonai_missing, stringResource(source.label))
                            enabled -> stringResource(R.string.mihonai_on)
                            else -> stringResource(R.string.mihonai_off)
                        },
                    )
                }
            }
        }
        // 不用叫出選單就能看原文：拇指按得到、又不太擋畫面的地方
        AnimatedVisibility(
            visible = canPeek && peekButton && !menuVisible,
            modifier = Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(12.dp),
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            val description = stringResource(if (isPeeking) R.string.mihonai_peek_back else R.string.mihonai_peek)
            Surface(
                onClick = ::togglePeek,
                modifier = Modifier.size(40.dp).alpha(0.65f).semantics { contentDescription = description },
                shape = CircleShape,
                color = if (isPeeking) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                },
            ) {
                Box(contentAlignment = Alignment.Center) {
                    PillText(
                        stringResource(
                            if (isPeeking) R.string.mihonai_peek_back_short else R.string.mihonai_peek_short,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun Pill(
    description: String,
    onClick: () -> Unit,
    highlighted: Boolean = false,
    onLongClick: (() -> Unit)? = null,
    content: @Composable RowScope.() -> Unit,
) {
    Surface(
        modifier = Modifier
            .clip(CircleShape)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .semantics { contentDescription = description },
        shape = CircleShape,
        color = if (highlighted) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        shadowElevation = 3.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = content,
        )
    }
}

@Composable
private fun PillText(text: String) = Text(text = text, style = MaterialTheme.typography.labelLarge)
