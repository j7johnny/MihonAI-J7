package mihonai.translation

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import mihonai.translation.model.LlmSpec
import mihonai.translation.model.ModelCatalog
import mihonai.translation.model.OcrSpec

/** 翻譯功能自己的設定，和 Mihon 的設定分開存放。 */
class TranslationSettings(context: Context) {

    private val preferences = context.getSharedPreferences("mihonai_translation", Context.MODE_PRIVATE)

    private val _enabled = MutableStateFlow(preferences.getBoolean(KEY_ENABLED, false))
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _model = MutableStateFlow(ModelCatalog.llm(preferences.getString(KEY_MODEL, null).orEmpty()))
    val model: StateFlow<LlmSpec> = _model.asStateFlow()

    private val _ocr = MutableStateFlow(ModelCatalog.ocr(preferences.getString(KEY_OCR, null).orEmpty()))
    val ocr: StateFlow<OcrSpec> = _ocr.asStateFlow()

    private val _useNpu = MutableStateFlow(preferences.getBoolean(KEY_NPU, true))

    /** 可以的話用 NPU；不能用的手機會自動用 CPU。 */
    val useNpu: StateFlow<Boolean> = _useNpu.asStateFlow()

    private val _translateDownloads = MutableStateFlow(preferences.getBoolean(KEY_DOWNLOADS, false))

    /** 章節下載完就自動翻好。 */
    val translateDownloads: StateFlow<Boolean> = _translateDownloads.asStateFlow()

    private val _onlyCharging = MutableStateFlow(preferences.getBoolean(KEY_CHARGING, false))

    /** 只在充電時翻譯下載的章節。 */
    val onlyCharging: StateFlow<Boolean> = _onlyCharging.asStateFlow()

    private val _pagesAhead = MutableStateFlow(preferences.getInt(KEY_AHEAD, 2))

    /** 除了目前這頁，先翻好後面幾頁。 */
    val pagesAhead: StateFlow<Int> = _pagesAhead.asStateFlow()

    fun setEnabled(value: Boolean) {
        _enabled.value = value
        preferences.edit().putBoolean(KEY_ENABLED, value).apply()
    }

    fun setModel(value: LlmSpec) {
        _model.value = value
        preferences.edit().putString(KEY_MODEL, value.id).apply()
    }

    fun setOcr(value: OcrSpec) {
        _ocr.value = value
        preferences.edit().putString(KEY_OCR, value.id).apply()
    }

    fun setUseNpu(value: Boolean) {
        _useNpu.value = value
        preferences.edit().putBoolean(KEY_NPU, value).apply()
    }

    fun setTranslateDownloads(value: Boolean) {
        _translateDownloads.value = value
        preferences.edit().putBoolean(KEY_DOWNLOADS, value).apply()
    }

    fun setOnlyCharging(value: Boolean) {
        _onlyCharging.value = value
        preferences.edit().putBoolean(KEY_CHARGING, value).apply()
    }

    fun setPagesAhead(value: Int) {
        _pagesAhead.value = value
        preferences.edit().putInt(KEY_AHEAD, value).apply()
    }

    private companion object {
        const val KEY_ENABLED = "enabled"
        const val KEY_MODEL = "model"
        const val KEY_OCR = "ocr"
        const val KEY_NPU = "npu"
        const val KEY_DOWNLOADS = "translate_downloads"
        const val KEY_CHARGING = "only_charging"
        const val KEY_AHEAD = "pages_ahead"
    }
}
