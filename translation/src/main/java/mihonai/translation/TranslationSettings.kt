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

    private val _rereadVertical = MutableStateFlow(preferences.getBoolean(KEY_REREAD, true))

    /** 用 ML Kit 時，直排的字排成橫的再讀一次：慢一倍，但準很多。 */
    val rereadVertical: StateFlow<Boolean> = _rereadVertical.asStateFlow()

    private val _useNpu = MutableStateFlow(preferences.getBoolean(KEY_NPU, true))

    /** 可以的話用 NPU；不能用的手機會自動用 CPU。 */
    val useNpu: StateFlow<Boolean> = _useNpu.asStateFlow()

    private val _detectBubbles = MutableStateFlow(preferences.getBoolean(KEY_BUBBLES, true))

    /** 用模型找出對話框；關掉時照字的距離分段。 */
    val detectBubbles: StateFlow<Boolean> = _detectBubbles.asStateFlow()

    private val _skipArtwork = MutableStateFlow(preferences.getBoolean(KEY_SKIP_ARTWORK, false))

    /** 直接畫在圖上的字（狀聲詞）保留原圖，不翻。 */
    val skipArtwork: StateFlow<Boolean> = _skipArtwork.asStateFlow()

    private val _repairBackground = MutableStateFlow(preferences.getBoolean(KEY_REPAIR, true))

    /** 用模型補字後面的圖畫；關掉時只把四周的顏色往內擴散。 */
    val repairBackground: StateFlow<Boolean> = _repairBackground.asStateFlow()

    private val _peekButton = MutableStateFlow(preferences.getBoolean(KEY_PEEK, true))

    /** 閱讀時一直顯示「看原文」的小按鈕；關掉時只在選單打開時出現。 */
    val peekButton: StateFlow<Boolean> = _peekButton.asStateFlow()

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

    fun setRereadVertical(value: Boolean) {
        _rereadVertical.value = value
        preferences.edit().putBoolean(KEY_REREAD, value).apply()
    }

    fun setUseNpu(value: Boolean) {
        _useNpu.value = value
        preferences.edit().putBoolean(KEY_NPU, value).apply()
    }

    fun setDetectBubbles(value: Boolean) {
        _detectBubbles.value = value
        preferences.edit().putBoolean(KEY_BUBBLES, value).apply()
    }

    fun setSkipArtwork(value: Boolean) {
        _skipArtwork.value = value
        preferences.edit().putBoolean(KEY_SKIP_ARTWORK, value).apply()
    }

    fun setRepairBackground(value: Boolean) {
        _repairBackground.value = value
        preferences.edit().putBoolean(KEY_REPAIR, value).apply()
    }

    fun setPeekButton(value: Boolean) {
        _peekButton.value = value
        preferences.edit().putBoolean(KEY_PEEK, value).apply()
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
        const val KEY_REREAD = "reread_vertical"
        const val KEY_NPU = "npu"
        const val KEY_BUBBLES = "detect_bubbles"
        const val KEY_SKIP_ARTWORK = "skip_artwork"
        const val KEY_REPAIR = "repair_background"
        const val KEY_PEEK = "peek_button"
        const val KEY_DOWNLOADS = "translate_downloads"
        const val KEY_CHARGING = "only_charging"
        const val KEY_AHEAD = "pages_ahead"
    }
}
