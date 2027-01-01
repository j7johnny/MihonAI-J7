package mihonai.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.getSystemService
import eu.kanade.presentation.components.AppBar
import eu.kanade.tachiyomi.ui.base.activity.BaseActivity
import eu.kanade.tachiyomi.util.view.setComposeContent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.KeyboardArrowDown
import mihonai.translation.HeatMode
import mihonai.translation.HeatSettings
import mihonai.translation.NotEnoughMemoryException
import mihonai.translation.R
import mihonai.translation.SourceLanguage
import mihonai.translation.model.ModelCatalog
import mihonai.translation.model.ModelManager
import mihonai.translation.model.ModelSpec
import mihonai.translation.model.ModelState
import mihonai.translation.npu.NpuPower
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
        val language = SourceLanguage.entries.firstOrNull { it.code == intent.getStringExtra(EXTRA_LANGUAGE) }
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
                    TranslationSettings(language)
                }
            }
        }
    }

    companion object {
        private const val EXTRA_LANGUAGE = "language"

        /** [language]：一打開就列出這個語言的模型（例如從閱讀器來下載缺的模型）。 */
        fun newIntent(context: Context, language: SourceLanguage? = null): Intent =
            Intent(context, TranslationSettingsActivity::class.java).putExtra(EXTRA_LANGUAGE, language?.code)
    }
}

@Composable
private fun TranslationSettings(language: SourceLanguage?) {
    val engine = ReaderTranslation.engine
    val settings = engine.settings
    val enabled by settings.enabled.collectAsState()
    val sourceLanguage by settings.sourceLanguage.collectAsState()
    // 每個語言各選各的模型：下面的兩份清單現在是哪個語言的
    var editing by rememberSaveable { mutableStateOf(language ?: sourceLanguage ?: SourceLanguage.JAPANESE) }
    val rereadVertical by settings.rereadVertical.collectAsState()
    val useNpu by settings.useNpu.collectAsState()
    val npuPower by settings.npuPower.collectAsState()
    val npuState by engine.npu.state.collectAsState()
    val npuProblem by engine.npu.problem.collectAsState()
    val detectBubbles by settings.detectBubbles.collectAsState()
    val skipArtwork by settings.skipArtwork.collectAsState()
    val repairBackground by settings.repairBackground.collectAsState()
    val peekButton by settings.peekButton.collectAsState()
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
    var timingSummary by remember { mutableStateOf(engine.timings.summary()) }
    ListItem(
        modifier = Modifier.clickable {
            timingSummary = engine.timings.summary()
            val device = "device=${Build.MODEL} chip=${engine.npu.chip} sdk=${Build.VERSION.SDK_INT}\n" +
                SourceLanguage.entries.joinToString("") {
                    "${it.code}: model=${settings.model(it).value.id} ocr=${settings.ocr(it).value.id}\n"
                } +
                "sourceLanguage=${sourceLanguage?.code ?: "auto"} useNpu=$useNpu npuState=$npuState\n" +
                "npuPower=${npuPower?.mode ?: "auto"} batteryC=${engine.heat.batteryC() ?: "-"} " +
                "charging=${engine.heat.charging() ?: "-"}\n" +
                "heatMode=${settings.heatMode.value.name.lowercase()} " +
                HeatSettings.Item.entries.joinToString(" ") { "${it.name.lowercase()}=${settings.heat.value[it]}" } +
                "\n" +
                "npuProblem=${npuProblem ?: "-"}\n" +
                "pagesAhead=$pagesAhead detectBubbles=$detectBubbles " +
                "repairBackground=$repairBackground skipArtwork=$skipArtwork"
            val report = engine.timings.report(device)
            context.getSystemService<ClipboardManager>()!!
                .setPrimaryClip(ClipData.newPlainText(context.getString(R.string.mihonai_timings), report))
            toast(R.string.mihonai_timings_copied)
        },
        headlineContent = { Text(stringResource(R.string.mihonai_timings)) },
        supportingContent = {
            val summary = timingSummary
            Text(
                if (summary.pages == 0) {
                    stringResource(R.string.mihonai_timings_empty)
                } else {
                    stringResource(
                        R.string.mihonai_timings_summary,
                        summary.pages,
                        (100 * summary.zeroWaitShare).roundToInt(),
                        summary.medianMs?.let { "%.1f".format(it / 1000) } ?: "–",
                        summary.p90Ms?.let { "%.1f".format(it / 1000.0) } ?: "–",
                    )
                },
            )
        },
    )
    ListItem(
        modifier = Modifier.clickable {
            engine.timings.clear()
            timingSummary = engine.timings.summary()
        },
        headlineContent = { Text(stringResource(R.string.mihonai_timings_clear)) },
    )
    val npuSummary = when (val state = npuState) {
        NpuState.Unsupported -> stringResource(R.string.mihonai_npu_unsupported)
        NpuState.Idle -> stringResource(R.string.mihonai_npu_summary)
        is NpuState.Active -> stringResource(R.string.mihonai_npu_active, state.parts.joinToString("、"))
        is NpuState.Failed -> stringResource(R.string.mihonai_npu_failed, state.reason)
    }
    // 卡住的原因已經寫在 npuSummary 裡，不用再寫一次
    val problem = npuProblem.takeIf { npuState !is NpuState.Failed }
        ?.let { stringResource(R.string.mihonai_npu_problem, it) }
    val hasDiagnostics = npuState is NpuState.Failed || problem != null
    SwitchItem(
        R.string.mihonai_npu,
        listOfNotNull(npuSummary, problem, stringResource(R.string.mihonai_npu_tap).takeIf { hasDiagnostics })
            .joinToString("\n"),
        checked = useNpu && npuState != NpuState.Unsupported,
        enabled = npuState != NpuState.Unsupported,
        modifier = if (hasDiagnostics) {
            Modifier.clickable {
                val text = "${Build.MODEL} / ${engine.npu.chip} / Android ${Build.VERSION.SDK_INT} / " +
                    "${settings.model(editing).value.id}\n$npuState\n$npuProblem\n\n${engine.npu.log}"
                context.getSystemService<ClipboardManager>()!!.setPrimaryClip(ClipData.newPlainText("NPU", text))
                toast(R.string.mihonai_npu_copied)
            }
        } else {
            Modifier
        },
        onChange = settings::setUseNpu,
    )
    if (useNpu && npuState != NpuState.Unsupported) {
        ListItem(
            headlineContent = { Text(stringResource(R.string.mihonai_npu_power)) },
            supportingContent = {
                Column {
                    Text(stringResource(R.string.mihonai_npu_power_summary))
                    Choices(listOf(null) + NpuPower.entries, npuPower, { it.label }) {
                        // 下一頁翻譯時用新的模式重新載入模型，翻好的不受影響
                        settings.setNpuPower(it)
                    }
                }
            },
        )
    }

    Header(R.string.mihonai_header_heat)
    val heatMode by settings.heatMode.collectAsState()
    val heat by settings.heat.collectAsState()
    // 電池溫度約一分鐘才變一次
    val battery by produceState<Float?>(null) {
        while (true) {
            value = withContext(Dispatchers.IO) { engine.heat.batteryC() }
            delay(BATTERY_REFRESH_MS)
        }
    }
    val charging by produceState(false) {
        while (true) {
            value = withContext(Dispatchers.IO) { engine.heat.charging() } == true
            delay(BATTERY_REFRESH_MS)
        }
    }
    // 現在的溫度已經過了哪些界線：界線調得比手機平常的溫度還低（例如邊充電）時，翻譯會一直等，要看得出來
    // 整話翻譯停下來之後，要降到「繼續」的溫度才會動：還沒降到的這一段也是停著的
    val progress by remember { ChapterTranslation.get(context) }.progress.collectAsState()
    val cooling = progress?.cooling == true
    val warnings = battery?.let { now ->
        listOfNotNull(
            when {
                now >= heat.stop || (cooling && now > heat.resume) ->
                    stringResource(R.string.mihonai_heat_over_stop, degrees(heat.stop), degrees(heat.resume))
                now >= heat.slow -> stringResource(R.string.mihonai_heat_over_slow, degrees(heat.slow))
                else -> null
            },
            stringResource(R.string.mihonai_heat_over_read_stop, degrees(heat.readStop))
                .takeIf { now >= heat.readStop },
            stringResource(R.string.mihonai_heat_charging).takeIf { charging && now >= heat.slow },
        )
    }.orEmpty()
    ListItem(
        headlineContent = { Text(stringResource(R.string.mihonai_heat)) },
        supportingContent = {
            Column {
                Text(stringResource(R.string.mihonai_heat_summary, battery?.let(::degrees) ?: "–"))
                for (warning in warnings) {
                    Text(warning, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 4.dp))
                }
                Choices(HeatMode.entries, heatMode, { it.label }) { settings.setHeatMode(it) }
            }
        },
    )
    if (heatMode == HeatMode.CUSTOM) {
        for (item in HeatSettings.Item.entries) {
            ListItem(
                headlineContent = { Text(stringResource(item.title, degrees(heat[item]))) },
                supportingContent = {
                    Slider(
                        value = heat[item],
                        onValueChange = { settings.setHeat(item, it) },
                        valueRange = item.range,
                        // 半度一格
                        steps = ((item.range.endInclusive - item.range.start) * 2).roundToInt() - 1,
                    )
                },
            )
        }
    } else {
        ListItem(
            headlineContent = {
                Text(
                    text = stringResource(
                        R.string.mihonai_heat_values,
                        *HeatSettings.Item.entries.map { degrees(heat[it]) }.toTypedArray(),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
        )
    }

    Header(R.string.mihonai_header_language)
    ListItem(
        headlineContent = { Text(stringResource(R.string.mihonai_language)) },
        supportingContent = {
            Column {
                Text(stringResource(R.string.mihonai_language_summary))
                Choices(
                    options = listOf(null) + SourceLanguage.entries,
                    selected = sourceLanguage,
                    label = { it?.label ?: R.string.mihonai_language_auto },
                ) {
                    settings.setSourceLanguage(it)
                    // 指定了語言，多半接著就是要選它的模型
                    if (it != null) editing = it
                    ReaderTranslation.onSettingsChanged()
                }
            }
        },
    )

    // 每個語言各選各的模型：列出每個語言現在用的，點一個就在下面改它的
    Header(R.string.mihonai_header_models)
    for (language in SourceLanguage.entries) {
        key(language) {
            val itsOcr by settings.ocr(language).collectAsState()
            val itsModel by settings.model(language).collectAsState()
            val ready = states[itsOcr.id] == ModelState.Installed && states[itsModel.id] == ModelState.Installed
            ListItem(
                modifier = Modifier.selectable(editing == language, role = Role.RadioButton) { editing = language },
                leadingContent = { RadioButton(selected = editing == language, onClick = null) },
                headlineContent = { Text(stringResource(language.label)) },
                supportingContent = {
                    Text(
                        stringResource(R.string.mihonai_language_models_of, itsModel.name, itsOcr.name) +
                            if (ready) "" else "\n" + stringResource(R.string.mihonai_language_models_missing),
                    )
                },
            )
        }
    }

    // 換語言時整段重來，不然有一瞬間會拿上一個語言選的模型去配這個語言的清單
    key(editing) {
        val ocr by settings.ocr(editing).collectAsState()
        val model by settings.model(editing).collectAsState()

        Header(stringResource(R.string.mihonai_header_ocr_of, stringResource(editing.label)))
        ModelPicker(ModelCatalog.ocrs.filter { it.supports(editing) }, ocr, states, engine.models) {
            settings.setOcr(editing, it)
            ReaderTranslation.onSettingsChanged()
        }
        if (ocr == ModelCatalog.mlKitOcr) {
            SwitchItem(
                R.string.mihonai_reread,
                stringResource(
                    if (detectBubbles) R.string.mihonai_reread_summary else R.string.mihonai_reread_needs_bubbles,
                ),
                checked = rereadVertical && detectBubbles,
                enabled = detectBubbles,
            ) {
                settings.setRereadVertical(it)
                ReaderTranslation.onSettingsChanged()
            }
        }

        Header(stringResource(R.string.mihonai_header_llm_of, stringResource(editing.label)))
        ModelPicker(ModelCatalog.llms.filter { it.supports(editing) }, model, states, engine.models) {
            settings.setModel(editing, it)
            ReaderTranslation.onSettingsChanged()
        }
    }
    ListItem(
        modifier = Modifier.clickable { context.startActivity(GlossaryActivity.newIntent(context)) },
        headlineContent = { Text(stringResource(R.string.mihonai_names)) },
        supportingContent = { Text(stringResource(R.string.mihonai_names_summary)) },
    )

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

    Header(R.string.mihonai_header_page)
    SwitchItem(
        R.string.mihonai_bubbles,
        stringResource(R.string.mihonai_bubbles_summary),
        detectBubbles,
        onChange = settings::setDetectBubbles,
    )
    SwitchItem(R.string.mihonai_skip_artwork, stringResource(R.string.mihonai_skip_artwork_summary), skipArtwork) {
        settings.setSkipArtwork(it)
        ReaderTranslation.onSettingsChanged()
    }
    SwitchItem(R.string.mihonai_repair, stringResource(R.string.mihonai_repair_summary), repairBackground) {
        settings.setRepairBackground(it)
        ReaderTranslation.onSettingsChanged()
    }

    Header(R.string.mihonai_header_reading)
    SwitchItem(
        R.string.mihonai_peek_button,
        stringResource(R.string.mihonai_peek_button_summary),
        peekButton,
        onChange = settings::setPeekButton,
    )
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
private fun Header(title: Int) = Header(stringResource(title))

@Composable
private fun Header(title: String) {
    HorizontalDivider()
    Text(
        text = title,
        modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
    )
}

/** 一排選項，只能選一個。 */
@Composable
private fun <T> Choices(options: List<T>, selected: T, label: (T) -> Int, onSelect: (T) -> Unit) {
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (option in options) {
            FilterChip(
                selected = option == selected,
                onClick = { onSelect(option) },
                label = { Text(stringResource(label(option))) },
            )
        }
    }
}

private const val BATTERY_REFRESH_MS = 10_000L

/** 溫度寫成 37 或 37.5。 */
internal fun degrees(celsius: Float): String =
    if (celsius % 1f == 0f) celsius.toInt().toString() else "%.1f".format(celsius)

private val HeatMode.label: Int
    get() = when (this) {
        HeatMode.STANDARD -> R.string.mihonai_heat_standard
        HeatMode.RELAXED -> R.string.mihonai_heat_relaxed
        HeatMode.CUSTOM -> R.string.mihonai_heat_custom
    }

private val HeatSettings.Item.title: Int
    get() = when (this) {
        HeatSettings.Item.SLOW -> R.string.mihonai_heat_slow
        HeatSettings.Item.HALF -> R.string.mihonai_heat_half
        HeatSettings.Item.STOP -> R.string.mihonai_heat_stop
        HeatSettings.Item.RESUME -> R.string.mihonai_heat_resume
        HeatSettings.Item.READ_SLOW -> R.string.mihonai_heat_read_slow
        HeatSettings.Item.READ_STOP -> R.string.mihonai_heat_read_stop
        HeatSettings.Item.BALANCED_AT -> R.string.mihonai_heat_balanced
        HeatSettings.Item.SAVER_AT -> R.string.mihonai_heat_saver
    }

private val NpuPower?.label: Int
    get() = when (this) {
        null -> R.string.mihonai_npu_power_auto
        NpuPower.FULL -> R.string.mihonai_npu_power_full
        NpuPower.HIGH -> R.string.mihonai_npu_power_high
        NpuPower.BALANCED -> R.string.mihonai_npu_power_balanced
        NpuPower.SAVER -> R.string.mihonai_npu_power_saver
    }

/** 平常只顯示選擇中的模型，點右邊的箭頭才列出全部。 */
@Composable
private fun <T : ModelSpec> ModelPicker(
    specs: List<T>,
    selected: T,
    states: Map<String, ModelState>,
    models: ModelManager,
    onSelect: (T) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val others = specs.filter { it.id != selected.id }
    ModelItem(selected, states[selected.id], models, selected = true) { expanded = !expanded }
    // 只有一個可以選（例如韓文的文字辨識）
    if (others.isEmpty()) return
    AnimatedVisibility(expanded) {
        Column {
            for (spec in others) {
                ModelItem(spec, states[spec.id], models, selected = false) { onSelect(spec) }
            }
        }
    }
    TextButton(
        onClick = { expanded = !expanded },
        modifier = Modifier.padding(horizontal = 4.dp),
    ) {
        Icon(
            imageVector = MaterialSymbols.Rounded.KeyboardArrowDown,
            contentDescription = null,
            modifier = Modifier.rotate(if (expanded) 180f else 0f),
        )
        Text(
            if (expanded) {
                stringResource(R.string.mihonai_collapse)
            } else {
                stringResource(R.string.mihonai_expand) + " (${others.size})"
            },
        )
    }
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
                if (spec.files.isEmpty()) {
                    Text(stringResource(R.string.mihonai_built_in, spec.license))
                } else {
                    val size = Formatter.formatShortFileSize(context, spec.totalSize)
                    Text(stringResource(R.string.mihonai_model_info, size, spec.license))
                }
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
            if (spec.files.isEmpty()) return@ListItem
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
    modifier: Modifier = Modifier,
    onChange: (Boolean) -> Unit,
) {
    ListItem(
        modifier = modifier,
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
