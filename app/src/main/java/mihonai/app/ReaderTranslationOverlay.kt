package mihonai.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.awaitCancellation
import mihonai.translation.R

/** 閱讀器上的翻譯按鈕與進度。點一下開關翻譯，長按打開設定。 */
@Composable
fun ReaderTranslationOverlay(menuVisible: Boolean, pages: List<ReaderPage>?, currentPage: Int) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val engine = ReaderTranslation.engine
    val enabled by engine.settings.enabled.collectAsState()
    val model by engine.settings.model.collectAsState()
    val pagesAhead by engine.settings.pagesAhead.collectAsState()
    val status by ReaderTranslation.status.collectAsState()

    DisposableEffect(Unit) {
        onDispose { ReaderTranslation.release() }
    }
    LaunchedEffect(enabled, model, pagesAhead, pages, currentPage) {
        if (!enabled || pages == null) return@LaunchedEffect
        // 只在閱讀器看得到的時候翻，切到別的 App 就暫停
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (!engine.isReady()) return@repeatOnLifecycle
            ReaderTranslation.focus(pages, currentPage - 1)
            try {
                awaitCancellation()
            } finally {
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) ReaderTranslation.pause()
            }
        }
    }

    val translating = enabled && status is ReaderTranslation.Status.Translating
    val failed = (status as? ReaderTranslation.Status.Failed)?.takeIf { enabled }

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
            val description = stringResource(R.string.mihonai_toggle)
            Surface(
                modifier = Modifier
                    .clip(CircleShape)
                    .combinedClickable(
                        onClick = {
                            if (!enabled && !engine.isReady()) {
                                context.startActivity(TranslationSettingsActivity.newIntent(context))
                            } else {
                                engine.settings.setEnabled(!enabled)
                                ReaderTranslation.onSettingsChanged()
                            }
                        },
                        onLongClick = { context.startActivity(TranslationSettingsActivity.newIntent(context)) },
                    )
                    .semantics { contentDescription = description },
                shape = CircleShape,
                color = if (enabled) {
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
                ) {
                    if (translating) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    val current = status
                    Text(
                        text = when {
                            failed != null -> failureText(failed.error)
                            translating && current is ReaderTranslation.Status.Translating ->
                                stringResource(R.string.mihonai_translating, current.pageNumber)
                            enabled -> stringResource(R.string.mihonai_on)
                            else -> stringResource(R.string.mihonai_off)
                        },
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }
    }
}
