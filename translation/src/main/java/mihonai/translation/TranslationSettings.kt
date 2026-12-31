package mihonai.translation

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import mihonai.translation.model.LlmSpec
import mihonai.translation.model.ModelCatalog
import mihonai.translation.model.OcrSpec
import mihonai.translation.npu.NpuPower

/** 翻譯功能自己的設定，和 Mihon 的設定分開存放。 */
class TranslationSettings(context: Context) {

    private val preferences = context.getSharedPreferences("mihonai_translation", Context.MODE_PRIVATE)

    private val _enabled = MutableStateFlow(preferences.getBoolean(KEY_ENABLED, false))
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _sourceLanguage = MutableStateFlow(
        preferences.getString(KEY_LANGUAGE, null)?.let { code ->
            SourceLanguage.entries.firstOrNull { it.code == code }
        },
    )

    /** 原文的語言；null 是自動，照漫畫來源（擴充套件）標示的語言。 */
    val sourceLanguage: StateFlow<SourceLanguage?> = _sourceLanguage.asStateFlow()

    /** 一部漫畫的原文語言。[source]：它的來源標示的語言代碼。 */
    fun language(source: String?): SourceLanguage = _sourceLanguage.value ?: SourceLanguage.of(source)

    // 每個語言各選各的模型。日文沿用原本的設定；其他語言另外存，還沒選過時跟著日文選的（見 ModelCatalog.llm）
    private val models = SourceLanguage.entries.associateWith { MutableStateFlow(storedModel(it)) }
    private val ocrs = SourceLanguage.entries.associateWith { MutableStateFlow(storedOcr(it)) }

    private fun storedModel(language: SourceLanguage) = ModelCatalog.llm(
        preferences.getString(key(KEY_MODEL, language), null),
        language,
        ModelCatalog.llm(preferences.getString(KEY_MODEL, null).orEmpty()),
    )

    private fun storedOcr(language: SourceLanguage) = ModelCatalog.ocr(
        preferences.getString(key(KEY_OCR, language), null),
        language,
        ModelCatalog.ocr(preferences.getString(KEY_OCR, null).orEmpty()),
    )

    fun model(language: SourceLanguage): StateFlow<LlmSpec> = models.getValue(language)

    fun ocr(language: SourceLanguage): StateFlow<OcrSpec> = ocrs.getValue(language)

    private val _rereadVertical = MutableStateFlow(preferences.getBoolean(KEY_REREAD, true))

    /** 用 ML Kit 時，直排的字排成橫的再讀一次：慢一倍，但準很多。 */
    val rereadVertical: StateFlow<Boolean> = _rereadVertical.asStateFlow()

    private val _useNpu = MutableStateFlow(preferences.getBoolean(KEY_NPU, true))

    /** 可以的話用 NPU；不能用的手機會自動用 CPU。 */
    val useNpu: StateFlow<Boolean> = _useNpu.asStateFlow()

    private val _npuPower = MutableStateFlow(NpuPower.of(preferences.getString(KEY_NPU_POWER, null)))

    /** NPU 的供電模式；null 是自動，照手機的溫度決定（見 [NpuPower.auto]）。 */
    val npuPower: StateFlow<NpuPower?> = _npuPower.asStateFlow()

    private val _heatMode = MutableStateFlow(
        HeatMode.entries.firstOrNull { it.name == preferences.getString(KEY_HEAT_MODE, null) } ?: HeatMode.STANDARD,
    )

    /** 手機多熱才放慢、停下來，用哪一組溫度。 */
    val heatMode: StateFlow<HeatMode> = _heatMode.asStateFlow()

    /** 自己調的那一組；還沒調過是 null。 */
    private var customHeat = HeatSettings.decode(preferences.getString(KEY_HEAT_CUSTOM, null))

    private val _heat = MutableStateFlow(heat(_heatMode.value))

    /** 現在生效的各個溫度。 */
    val heat: StateFlow<HeatSettings> = _heat.asStateFlow()

    private fun heat(mode: HeatMode) = when (mode) {
        HeatMode.STANDARD -> HeatSettings.STANDARD
        HeatMode.RELAXED -> HeatSettings.RELAXED
        HeatMode.CUSTOM -> customHeat ?: HeatSettings.STANDARD
    }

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

    fun setSourceLanguage(value: SourceLanguage?) {
        _sourceLanguage.value = value
        preferences.edit().putString(KEY_LANGUAGE, value?.code).apply()
    }

    fun setModel(language: SourceLanguage, value: LlmSpec) {
        preferences.edit().putString(key(KEY_MODEL, language), value.id).apply()
        // 改的是日文時，還沒選過的語言也跟著換
        models.forEach { (each, model) -> model.value = storedModel(each) }
    }

    fun setOcr(language: SourceLanguage, value: OcrSpec) {
        preferences.edit().putString(key(KEY_OCR, language), value.id).apply()
        ocrs.forEach { (each, ocr) -> ocr.value = storedOcr(each) }
    }

    /**
     * 要不要提醒使用者「[language] 的模型還沒下載」。每個語言只有第一次回傳 true，之後永遠不再提醒：
     * 主要看日文、偶爾直接看英文或韓文原文的人，不該每次開 App 都被提醒一次。
     */
    fun remindOnce(language: SourceLanguage): Boolean {
        val key = "$KEY_REMINDED${language.code}"
        if (preferences.getBoolean(key, false)) return false
        preferences.edit().putBoolean(key, true).apply()
        return true
    }

    fun setRereadVertical(value: Boolean) {
        _rereadVertical.value = value
        preferences.edit().putBoolean(KEY_REREAD, value).apply()
    }

    fun setUseNpu(value: Boolean) {
        _useNpu.value = value
        preferences.edit().putBoolean(KEY_NPU, value).apply()
    }

    fun setNpuPower(value: NpuPower?) {
        _npuPower.value = value
        preferences.edit().putString(KEY_NPU_POWER, value?.mode).apply()
    }

    fun setHeatMode(value: HeatMode) {
        // 第一次選自訂：從現在用的那一組開始調
        if (value == HeatMode.CUSTOM && customHeat == null) customHeat = _heat.value
        _heatMode.value = value
        _heat.value = heat(value)
        preferences.edit().putString(KEY_HEAT_MODE, value.name).putString(KEY_HEAT_CUSTOM, customHeat?.encode()).apply()
    }

    /** 自訂時把 [item] 調成 [value]；太靠近的鄰居會一起被推開（見 [HeatSettings.with]）。 */
    fun setHeat(item: HeatSettings.Item, value: Float) {
        val changed = (customHeat ?: _heat.value).with(item, value)
        customHeat = changed
        if (_heatMode.value == HeatMode.CUSTOM) _heat.value = changed
        preferences.edit().putString(KEY_HEAT_CUSTOM, changed.encode()).apply()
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
        fun key(name: String, language: SourceLanguage) =
            if (language == SourceLanguage.JAPANESE) name else "${name}_${language.code}"

        const val KEY_ENABLED = "enabled"
        const val KEY_LANGUAGE = "source_language"
        const val KEY_REMINDED = "reminded_"
        const val KEY_MODEL = "model"
        const val KEY_OCR = "ocr"
        const val KEY_REREAD = "reread_vertical"
        const val KEY_NPU = "npu"
        const val KEY_NPU_POWER = "npu_power"
        const val KEY_HEAT_MODE = "heat_mode"
        const val KEY_HEAT_CUSTOM = "heat_custom"
        const val KEY_BUBBLES = "detect_bubbles"
        const val KEY_SKIP_ARTWORK = "skip_artwork"
        const val KEY_REPAIR = "repair_background"
        const val KEY_PEEK = "peek_button"
        const val KEY_DOWNLOADS = "translate_downloads"
        const val KEY_CHARGING = "only_charging"
        const val KEY_AHEAD = "pages_ahead"
    }
}
