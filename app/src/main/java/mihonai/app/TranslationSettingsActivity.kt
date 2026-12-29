package mihonai.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import logcat.LogPriority
import mihonai.translation.NotEnoughMemoryException
import mihonai.translation.R
import mihonai.translation.model.ModelCatalog
import mihonai.translation.model.ModelManager
import mihonai.translation.model.ModelSpec
import mihonai.translation.model.ModelState
import mihonai.translation.npu.NpuState
import mihonai.translation.npu.NpuStuckException
import tachiyomi.core.common.util.system.logcat
import tachiyomi.presentation.core.components.material.Scaffold
import java.io.IOException
import kotlin.math.roundToInt

/** AI 翻譯的設定頁。自成一個 Activity，不依賴上游設定頁的導覽方式。 */
class TranslationSettingsActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        registerSecureActivity(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setComposeContent {
            Scaffold(
                topBar = {
                    AppBar(
                        title = stringResource(R.string.mihonai_title),
                        navigateUp = ::finish,
                        scrollBehavior = it,
                    )
                },
            ) { padding ->
                Column(modifier = Modifier.verticalScroll(rememberScrollState()).padding(padding)) {
                    TranslationSettings()
                }
            }
        }
    }

    companion object {
        fun newIntent(context: Context) = Intent(context, TranslationSettingsActivity::class.java)
    }
}

@Composable
private fun TranslationSettings() {
    val engine = ReaderTranslation.engine
    val settings = engine.settings
    val enabled by settings.enabled.collectAsState()
    val model by settings.model.collectAsState()
    val ocr by settings.ocr.collectAsState()
    val useNpu by settings.useNpu.collectAsState()
    val npuState by engine.npu.state.collectAsState()
    val npuProblem by engine.npu.problem.collectAsState()
    val pagesAhead by settings.pagesAhead.collectAsState()
    val translateDownloads by settings.translateDownloads.collectAsState()
    val onlyCharging by settings.onlyCharging.collectAsState()
    val states by engine.models.states.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    if (!engine.isSupported) {
        Text(
            text = stringResource(R.string.mihonai_unsupported),
            modifier = Modifier.padding(16.dp),
            color = MaterialTheme.colorScheme.error,
        )
        return
    }

    fun toast(message: Int) = Toast.makeText(context, message, Toast.LENGTH_LONG).show()

    SwitchItem(R.string.mihonai_enable, stringResource(R.string.mihonai_enable_summary), enabled) {
        settings.setEnabled(it)
        ReaderTranslation.onSettingsChanged()
    }

    Header(R.string.mihonai_header_downloads)
    ListItem(
        modifier = Modifier.clickable { context.startActivity(DownloadedTranslationActivity.newIntent(context)) },
        headlineContent = { Text(stringResource(R.string.mihonai_downloads)) },
        supportingContent = { Text(stringResource(R.string.mihonai_downloads_summary)) },
    )
    SwitchItem(
        R.string.mihonai_downloads_auto,
        stringResource(R.string.mihonai_downloads_auto_summary),
        translateDownloads,
        onChange = settings::setTranslateDownloads,
    )
    SwitchItem(R.string.mihonai_downloads_charging, null, onlyCharging) {
        settings.setOnlyCharging(it)
        ChapterTranslation.get(context).reschedule()
    }

    Header(R.string.mihonai_header_speed)
    val npuSummary = when (val state = npuState) {
        NpuState.Unsupported -> stringResource(R.string.mihonai_npu_unsupported)
        NpuState.Idle -> stringResource(R.string.mihonai_npu_summary)
        is NpuState.Active -> stringResource(R.string.mihonai_npu_active, state.parts.joinToString("、"))
        is NpuState.Failed -> stringResource(R.string.mihonai_npu_failed, state.reason)
    }
    SwitchItem(
        R.string.mihonai_npu,
        listOfNotNull(npuSummary, npuProblem?.let { stringResource(R.string.mihonai_npu_problem, it) })
            .joinToString("\n"),
        checked = useNpu && npuState != NpuState.Unsupported,
        enabled = npuState != NpuState.Unsupported,
        onChange = settings::setUseNpu,
    )

    Header(R.string.mihonai_header_ocr)
    for (spec in ModelCatalog.ocrs) {
        ModelItem(spec, states[spec.id], engine.models, selected = ocr.id == spec.id) {
            settings.setOcr(spec)
            ReaderTranslation.onSettingsChanged()
        }
    }

    Header(R.string.mihonai_header_llm)
    for (spec in ModelCatalog.llms) {
        ModelItem(spec, states[spec.id], engine.models, selected = model.id == spec.id) {
            settings.setModel(spec)
            ReaderTranslation.onSettingsChanged()
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        toast(R.string.mihonai_importing)
        scope.launch {
            try {
                val imported = uris.map { engine.models.import(it) }
                toast(if (imported.all { it != null }) R.string.mihonai_imported else R.string.mihonai_import_unknown)
            } catch (e: IOException) {
                logcat(LogPriority.ERROR, e)
                toast(R.string.mihonai_import_failed)
            }
        }
    }
    ListItem(
        modifier = Modifier.clickable { picker.launch(arrayOf("*/*")) },
        headlineContent = { Text(stringResource(R.string.mihonai_import)) },
        supportingContent = { Text(stringResource(R.string.mihonai_import_summary)) },
    )

    Header(R.string.mihonai_header_reading)
    ListItem(
        headlineContent = { Text(stringResource(R.string.mihonai_ahead, pagesAhead)) },
        supportingContent = {
            Slider(
                value = pagesAhead.toFloat(),
                onValueChange = { settings.setPagesAhead(it.roundToInt()) },
                valueRange = 0f..10f,
                steps = 9,
            )
        },
    )
    ListItem(
        modifier = Modifier.clickable {
            scope.launch {
                withContext(Dispatchers.IO) { engine.clearCache() }
                ChapterTranslation.get(context).forgetResults()
                ReaderTranslation.onSettingsChanged()
                toast(R.string.mihonai_cache_cleared)
            }
        },
        headlineContent = { Text(stringResource(R.string.mihonai_clear_cache)) },
        supportingContent = { Text(stringResource(R.string.mihonai_clear_cache_summary)) },
    )

    Text(
        text = stringResource(R.string.mihonai_privacy),
        modifier = Modifier.padding(16.dp),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun Header(title: Int) {
    HorizontalDivider()
    Text(
        text = stringResource(title),
        modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
    )
}

@Composable
private fun ModelItem(
    spec: ModelSpec,
    state: ModelState?,
    models: ModelManager,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    val context = LocalContext.current
    var confirmDelete by remember { mutableStateOf(false) }
    ListItem(
        modifier = Modifier.clickable(onClick = onSelect),
        leadingContent = { RadioButton(selected = selected, onClick = onSelect) },
        headlineContent = { Text(spec.name) },
        supportingContent = {
            Column {
                Text(stringResource(spec.description))
                val size = Formatter.formatShortFileSize(context, spec.totalSize)
                Text(stringResource(R.string.mihonai_model_info, size, spec.license))
                when (state) {
                    is ModelState.Downloading -> LinearProgressIndicator(
                        progress = { state.bytes.toFloat() / state.total },
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    )
                    ModelState.Verifying -> Text(stringResource(R.string.mihonai_verifying))
                    is ModelState.Failed -> Text(
                        text = if (state.reason == ModelManager.REASON_SPACE) {
                            stringResource(R.string.mihonai_no_space)
                        } else {
                            stringResource(R.string.mihonai_download_failed, state.reason)
                        },
                        color = MaterialTheme.colorScheme.error,
                    )
                    else -> {}
                }
            }
        },
        trailingContent = {
            when (state) {
                ModelState.Installed -> TextButton(onClick = { confirmDelete = true }) {
                    Text(stringResource(R.string.mihonai_delete))
                }
                is ModelState.Downloading -> TextButton(onClick = { models.delete(spec) }) {
                    Text(stringResource(R.string.mihonai_cancel))
                }
                ModelState.Verifying -> {}
                else -> TextButton(onClick = { models.download(spec) }) {
                    Text(stringResource(R.string.mihonai_download))
                }
            }
        },
    )
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.mihonai_delete_confirm, spec.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDelete = false
                        models.delete(spec)
                    },
                ) { Text(stringResource(R.string.mihonai_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.mihonai_cancel)) }
            },
        )
    }
}

@Composable
private fun SwitchItem(
    title: Int,
    summary: String?,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    ListItem(
        headlineContent = { Text(stringResource(title)) },
        supportingContent = summary?.let { { Text(it) } },
        trailingContent = { Switch(checked = checked, onCheckedChange = onChange, enabled = enabled) },
    )
}

@Composable
internal fun failureText(error: Throwable): String = stringResource(
    when (error) {
        is NotEnoughMemoryException -> R.string.mihonai_no_memory
        is NpuStuckException -> R.string.mihonai_npu_stuck
        else -> R.string.mihonai_failed
    },
)
