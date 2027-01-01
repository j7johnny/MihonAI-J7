package mihonai.translation

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import mihonai.translation.llm.CloudConfig
import mihonai.translation.model.LlmSpec
import mihonai.translation.model.ModelCatalog
import mihonai.translation.model.OcrSpec
import mihonai.translation.npu.NpuPower

/**
 * 設定頁上改到一半、還沒套用的那些設定：換模型、換供電、調溫度都會讓正在做的工作重來或停下來，
 * 所以先改在這上面，按了套用才一起生效（見 [TranslationSettings.draft]、[TranslationSettings.apply]）。
 */
data class SettingsDraft(
    /** 每個語言各選各的翻譯模型和文字辨識。 */
    val models: Map<SourceLanguage, LlmSpec>,
    val ocrs: Map<SourceLanguage, OcrSpec>,
    /** NPU 的供電模式；null 是自動。 */
    val npuPower: NpuPower?,
    val heatMode: HeatMode,
    /** [heatMode] 是自訂時用的那一組；還沒自己調過是 null。 */
    val customHeat: HeatSettings?,
    val cloud: CloudConfig,
) {
    /** 套用之後生效的各個溫度。 */
    val heat: HeatSettings
        get() = when (heatMode) {
            HeatMode.STANDARD -> HeatSettings.STANDARD
            HeatMode.RELAXED -> HeatSettings.RELAXED
            HeatMode.CUSTOM -> customHeat ?: HeatSettings.STANDARD
        }

    /** 換一個語言的翻譯模型或文字辨識。 */
    fun with(language: SourceLanguage, model: LlmSpec) = copy(models = models + (language to model))

    fun with(language: SourceLanguage, ocr: OcrSpec) = copy(ocrs = ocrs + (language to ocr))

    /** 調自訂的一個溫度（見 [HeatSettings.with]）。 */
    fun with(item: HeatSettings.Item, value: Float) = copy(customHeat = (customHeat ?: heat).with(item, value))

    /** 第一次選自訂：從原本用的那一組數字開始調。調過之後換來換去，自己調的那一組都還在。 */
    fun with(mode: HeatMode) =
        copy(heatMode = mode, customHeat = customHeat ?: heat.takeIf { mode == HeatMode.CUSTOM })

    // 回到預設：只換掉那一類，其他改到一半的留著
    fun defaultModels() = copy(
        models = SourceLanguage.entries.associateWith(ModelCatalog::defaultLlm),
        ocrs = SourceLanguage.entries.associateWith(ModelCatalog::defaultOcr),
    )

    fun defaultPower() = copy(npuPower = null)

    fun defaultHeat() = copy(heatMode = HeatMode.STANDARD, customHeat = null)

    fun defaultCloud() = copy(cloud = CloudConfig())
}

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

    // 每個語言各選各的模型，互不影響。日文沿用原本的設定，其他語言另外存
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

    init {
        // 以前其他語言還沒選過時是跟著日文選的。現在各自獨立：把目前實際在用的記下來，之後改日文的不會連帶換掉它們
        val unset = SourceLanguage.entries.flatMap { language ->
            listOf(
                key(KEY_MODEL, language) to storedModel(language).id,
                key(KEY_OCR, language) to storedOcr(language).id,
            )
        }.filterNot { (key, _) -> preferences.contains(key) }
        if (unset.isNotEmpty()) {
            preferences.edit().apply { unset.forEach { (key, id) -> putString(key, id) } }.apply()
        }
    }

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

    private val _cloud = MutableStateFlow(
        CloudConfig(
            url = preferences.getString(KEY_CLOUD_URL, null).orEmpty(),
            // 沒存過就不去碰 Keystore
            key = preferences.getString(KEY_CLOUD_KEY, null)?.let(Secret::open).orEmpty(),
            model = preferences.getString(KEY_CLOUD_MODEL, null).orEmpty(),
        ),
    )

    /** 雲端 API 的位址、金鑰和模型名稱；選了 [ModelCatalog.cloud] 當翻譯模型時才會用到。 */
    val cloud: StateFlow<CloudConfig> = _cloud.asStateFlow()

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

    private val _minBattery = MutableStateFlow(preferences.getInt(KEY_MIN_BATTERY, DEFAULT_MIN_BATTERY))

    /** 沒在充電時，電量低於百分之幾就不翻下載的章節；0 是不看電量。 */
    val minBattery: StateFlow<Int> = _minBattery.asStateFlow()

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

    /** 現在生效的設定裡，要按套用才改的那些。 */
    fun draft() = SettingsDraft(
        models = models.mapValues { it.value.value },
        ocrs = ocrs.mapValues { it.value.value },
        npuPower = _npuPower.value,
        heatMode = _heatMode.value,
        customHeat = customHeat,
        cloud = _cloud.value,
    )

    /** 把 [draft] 整份存起來並生效。金鑰加密後才存；加密不了的話只留在記憶體裡，下次開 App 要重新輸入。 */
    fun apply(draft: SettingsDraft) {
        val cloud = draft.cloud.copy(
            url = draft.cloud.url.trim(),
            key = draft.cloud.key.trim(),
            model = draft.cloud.model.trim(),
        )
        val edit = preferences.edit()
        for (language in SourceLanguage.entries) {
            edit.putString(key(KEY_MODEL, language), draft.models.getValue(language).id)
            edit.putString(key(KEY_OCR, language), draft.ocrs.getValue(language).id)
        }
        edit.putString(KEY_NPU_POWER, draft.npuPower?.mode)
        edit.putString(KEY_HEAT_MODE, draft.heatMode.name).putString(KEY_HEAT_CUSTOM, draft.customHeat?.encode())
        edit.putString(KEY_CLOUD_URL, cloud.url).putString(KEY_CLOUD_MODEL, cloud.model)
        if (cloud.key != _cloud.value.key || !preferences.contains(KEY_CLOUD_KEY)) {
            edit.putString(KEY_CLOUD_KEY, cloud.key.takeIf { it.isNotEmpty() }?.let(Secret::seal))
        }
        edit.apply()
        // 雲端的設定先換：選了雲端 API 的語言一換過去就要拿到新的位址
        _cloud.value = cloud
        models.forEach { (language, model) -> model.value = storedModel(language) }
        ocrs.forEach { (language, ocr) -> ocr.value = storedOcr(language) }
        _npuPower.value = draft.npuPower
        customHeat = draft.customHeat?.tidy()
        _heatMode.value = draft.heatMode
        _heat.value = heat(draft.heatMode)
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

    fun setMinBattery(value: Int) {
        _minBattery.value = value.coerceIn(0, MAX_MIN_BATTERY)
        preferences.edit().putInt(KEY_MIN_BATTERY, _minBattery.value).apply()
    }

    fun setPagesAhead(value: Int) {
        _pagesAhead.value = value
        preferences.edit().putInt(KEY_AHEAD, value).apply()
    }

    companion object {
        /** 和多數手機的「電量不足」差不多：沒設定過的人，行為和以前一樣。 */
        const val DEFAULT_MIN_BATTERY = 20

        /** 最高能設到多少；再高就幾乎等於「只在充電時翻譯」。 */
        const val MAX_MIN_BATTERY = 80

        private fun key(name: String, language: SourceLanguage) =
            if (language == SourceLanguage.JAPANESE) name else "${name}_${language.code}"

        private const val KEY_ENABLED = "enabled"
        private const val KEY_LANGUAGE = "source_language"
        private const val KEY_REMINDED = "reminded_"
        private const val KEY_MODEL = "model"
        private const val KEY_OCR = "ocr"
        private const val KEY_REREAD = "reread_vertical"
        private const val KEY_NPU = "npu"
        private const val KEY_NPU_POWER = "npu_power"
        private const val KEY_HEAT_MODE = "heat_mode"
        private const val KEY_HEAT_CUSTOM = "heat_custom"
        private const val KEY_CLOUD_URL = "cloud_url"
        private const val KEY_CLOUD_KEY = "cloud_key"
        private const val KEY_CLOUD_MODEL = "cloud_model"
        private const val KEY_BUBBLES = "detect_bubbles"
        private const val KEY_SKIP_ARTWORK = "skip_artwork"
        private const val KEY_REPAIR = "repair_background"
        private const val KEY_PEEK = "peek_button"
        private const val KEY_DOWNLOADS = "translate_downloads"
        private const val KEY_CHARGING = "only_charging"
        private const val KEY_MIN_BATTERY = "min_battery"
        private const val KEY_AHEAD = "pages_ahead"
    }
}
