package mihonai.translation.model

import androidx.annotation.StringRes
import mihonai.translation.R
import mihonai.translation.SourceLanguage
import mihonai.translation.llm.PromptFormat
import mihonai.translation.ocr.PaddleParams

/**
 * 模型的一個檔案。[sha256] 用來確認下載或匯入的檔案完整、沒有被換過。
 * [url] 是空的代表沒有下載位置：這個檔案只能從檔案匯入（見 [ModelSpec.importOnly]）。
 */
data class ModelFile(val name: String, val url: String, val size: Long, val sha256: String)

sealed interface ModelSpec {
    val id: String
    val name: String
    val license: String
    val description: Int
    val files: List<ModelFile>
    val totalSize: Long get() = files.sumOf { it.size }

    /** 有檔案沒有下載位置：不能下載，只能自己把檔案放進手機再匯入（ModelManager.import）。 */
    val importOnly: Boolean get() = files.any { it.url.isEmpty() }

    /** 讀得懂（文字辨識）或會翻（翻譯模型）這個語言。 */
    fun supports(language: SourceLanguage): Boolean
}

data class OcrSpec(
    override val id: String,
    override val name: String,
    override val license: String,
    @StringRes override val description: Int,
    /** PP-OCR 的檔案；null 是包在 App 裡、不用下載的 ML Kit。 */
    val paddle: PaddleSpec?,
    /** 字表裡有哪些語言的字。 */
    val languages: Set<SourceLanguage> = setOf(SourceLanguage.JAPANESE, SourceLanguage.ENGLISH),
) : ModelSpec {
    override val files get() = paddle?.run { listOf(detection, recognition, keys) }.orEmpty()
    override fun supports(language: SourceLanguage) = language in languages
}

class PaddleSpec(
    val detection: ModelFile,
    val recognition: ModelFile,
    val keys: ModelFile,
    val params: PaddleParams,
)

data class LlmSpec(
    override val id: String,
    override val name: String,
    override val license: String,
    @StringRes override val description: Int,
    val file: ModelFile,
    val format: PromptFormat,
    /** 手機的總記憶體至少要這麼多才載入，避免系統直接把 App 關掉。 */
    val minimumRam: Long,
    /** 不在手機上跑、沒有檔案要下載的（雲端 API）。這時 [file] 是空的，不能拿來用。 */
    val remote: Boolean = false,
) : ModelSpec {
    override val files get() = if (remote) emptyList() else listOf(file)
    override fun supports(language: SourceLanguage) = format.supports(language)
}

/**
 * 可以下載的模型：jp-translator 裡所有和「看圖翻譯」有關、而且能完全在地端執行的都在這裡。
 * 沒有放的：語音辨識（用不到）。雲端服務只有一個 [cloud]，連到哪裡由使用者自己填。
 */
object ModelCatalog {

    private const val GIB = 1024L * 1024 * 1024

    // 網址都固定在某個 commit：模型作者之後更新檔案，也不會和這裡的 SHA-256 對不上
    private fun file(repository: String, commit: String, path: String, size: Long, sha256: String, name: String) =
        ModelFile(name, "https://huggingface.co/$repository/resolve/$commit/$path", size, sha256)

    private const val MANGA = "Kellenok/PP-OCRv6_manga"
    private const val MANGA_COMMIT = "d65838996a00ef6b1c73ca3a700d7a8c5fbbef8a"

    val mangaOcr = OcrSpec(
        id = "pp-ocrv6-manga",
        name = "PP-OCRv6 Manga",
        license = "Apache-2.0",
        description = R.string.mihonai_model_ocr_manga,
        paddle = PaddleSpec(
            detection = file(
                MANGA,
                MANGA_COMMIT,
                "det/manga_det.onnx",
                1_816_958,
                "97c434ae8deaad83513fb132b605d5085a3af8ffac2cb15e2aa096815c206172",
                "manga_det.onnx",
            ),
            recognition = file(
                MANGA,
                MANGA_COMMIT,
                "rec/manga_rec.onnx",
                21_334_702,
                "5288bd221a9a047c6b7d1ff56bb98de8c875fb613df98ebe8754946448bda540",
                "manga_rec.onnx",
            ),
            keys = file(
                MANGA,
                MANGA_COMMIT,
                "ppocrv6_dict.txt",
                76_327,
                "4f0f8971ecb95e3a4d278985d6eaac154413e81fda0b4c941db17389580e9e9b",
                "ppocrv6_dict.txt",
            ),
            params = PaddleParams.MANGA,
        ),
    )

    val smallOcr = OcrSpec(
        id = "pp-ocrv6-small",
        name = "PP-OCRv6 small",
        license = "Apache-2.0",
        description = R.string.mihonai_model_ocr_small,
        paddle = PaddleSpec(
            detection = file(
                "PaddlePaddle/PP-OCRv6_small_det_onnx",
                "28fe5895c24fd108c19eb3e8479f4ab385fbfc62",
                "inference.onnx",
                9_880_512,
                "d73e0058b7a8086bbd57f3d10b8bcd4ff95363f67e06e2762b5e814fe9c9410e",
                "ppocrv6_small_det.onnx",
            ),
            recognition = file(
                "PaddlePaddle/PP-OCRv6_small_rec_onnx",
                "b8f84f0b80c529de40b4fbb3544b84fa7233a513",
                "inference.onnx",
                21_159_378,
                "5435fd747c9e0efe15a96d0b378d5bd157e9492ed8fd80edf08f30d02fa24634",
                "ppocrv6_small_rec.onnx",
            ),
            keys = file(
                "PaddlePaddle/PP-OCRv6_small_rec_onnx",
                "b8f84f0b80c529de40b4fbb3544b84fa7233a513",
                "inference.yml",
                150_579,
                "ab078671bb49f06228eadccd34f1bb501e157f7a047095ffb943ba81512c77d1",
                "ppocrv6_small_rec.yml",
            ),
            params = PaddleParams.STOCK,
        ),
    )

    /**
     * PaddleOCR 的韓文辨識：字表有 11,172 個韓文音節、英文字母和數字，沒有日文和漢字。
     * 找字用 PaddleOCR 自己拿來配它的 PP-OCRv5 mobile。檔案不和別的模型共用：下載、刪除才不會互相影響。
     */
    val koreanOcr = OcrSpec(
        id = "pp-ocrv5-korean",
        name = "PP-OCRv5 Korean",
        license = "Apache-2.0",
        description = R.string.mihonai_model_ocr_korean,
        paddle = PaddleSpec(
            detection = file(
                "PaddlePaddle/PP-OCRv5_mobile_det_onnx",
                "e6f4fa85f00e168c862bc462aebca69eef9b3d3d",
                "inference.onnx",
                4_826_518,
                "a431985659dc921974177a95adcfbb90fd9e51989a5e04d70d0b75f597b6e61d",
                "ppocrv5_mobile_det.onnx",
            ),
            recognition = file(
                "PaddlePaddle/korean_PP-OCRv5_mobile_rec_onnx",
                "5c6f574b8e2230adf4287b33e736d71b9fabd28e",
                "inference.onnx",
                13_418_787,
                "92f0b7785e64fc9090106a241cf4c1eb97472824558272751b88a2a4476d3a08",
                "ppocrv5_korean_rec.onnx",
            ),
            keys = file(
                "PaddlePaddle/korean_PP-OCRv5_mobile_rec_onnx",
                "5c6f574b8e2230adf4287b33e736d71b9fabd28e",
                "inference.yml",
                96_039,
                "f757fa1c40e99edcf27e9cce879b93eb2a51fa46f5ef39095689b8c37dd75998",
                "ppocrv5_korean_rec.yml",
            ),
            params = PaddleParams.V5,
        ),
        languages = setOf(SourceLanguage.KOREAN),
    )

    val mlKitOcr = OcrSpec(
        id = "ml-kit",
        name = "Google ML Kit",
        license = "ML Kit Terms",
        description = R.string.mihonai_model_ocr_mlkit,
        paddle = null,
        // App 裡只包了日文的辨識器
        languages = setOf(SourceLanguage.JAPANESE),
    )

    val ocrs = listOf(mangaOcr, smallOcr, koreanOcr, mlKitOcr)

    private val galTransl = LlmSpec(
        id = "galtransl-v4-4b",
        name = "GalTransl v4 4B",
        license = "CC BY-NC-SA 4.0",
        description = R.string.mihonai_model_galtransl4,
        file = file(
            "SakuraLLM/GalTransl-v4-4B-2601",
            "d56c8770a37d93b2bd408a13ddd24d55c53f8578",
            "Galtransl-v4-4B-2601-Q5_K_S.gguf",
            2_823_707_232,
            "2458cd336abc86d91f37df1a4375d59b96d32012fe6382c8265e640e84cea204",
            "Galtransl-v4-4B-2601-Q5_K_S.gguf",
        ),
        format = PromptFormat.GALTRANSL,
        minimumRam = 5 * GIB,
    )

    /**
     * [galTransl] 向 Sakura 14B 學習（蒸餾）後的版本，自己微調的（見 MIHONAI.md 的「J7 蒸餾版」）。
     * 格式、大小、提示和原版相同，只有代號和檔案不一樣，所以翻好的頁和原版分開存。
     * 檔案還沒有放在任何網路位置，網址是空的：只能從檔案匯入。之後有了下載位置，把網址填上就能下載。
     */
    private val galTranslJ7 = LlmSpec(
        id = "galtransl-v4-4b-j7",
        name = "GalTransl v4 4B J7 蒸餾版",
        license = "CC BY-NC-SA 4.0",
        description = R.string.mihonai_model_galtransl4_j7,
        file = ModelFile(
            name = "galtransl4b-distill5-x-e1-Q5_K_S.gguf",
            url = "",
            size = 2_823_714_656,
            sha256 = "6436b9c61047149fdf3dcc2f67e325c2e3c75e7ff4c3ffa80691dc846d17ae27",
        ),
        format = PromptFormat.GALTRANSL,
        minimumRam = 5 * GIB,
    )

    private val hyMt3 = LlmSpec(
        id = "hy-mt3-1.8b",
        name = "Hy-MT3 1.8B",
        license = "Apache-2.0",
        description = R.string.mihonai_model_hymt3,
        file = file(
            "tencent/Hy-MT3-1.8B-GGUF",
            "02969629feae5b30a9c084179517a5de188f8862",
            "Hy-MT3-1.8B-Q4_K_M.gguf",
            1_348_432_160,
            "bae6e591103654ff43ef0de7d1492f6e6df1f955505f6bb2cc52e86fc399a942",
            "Hy-MT3-1.8B-Q4_K_M.gguf",
        ),
        format = PromptFormat.HY_MT3,
        minimumRam = 3 * GIB,
    )

    private val plamoSmall = LlmSpec(
        id = "plamo-3-translate-0.8b",
        name = "PLaMo 3 Translate 0.8B",
        license = "PLaMo Community License",
        description = R.string.mihonai_model_plamo_small,
        file = file(
            "pfnet/plamo-3-translate-0.8b-GGUF",
            "437115d67f543bcf630eac1cdc0735f8cdee4b2e",
            "plamo-3-translate-0.8b-Q4_K_M.gguf",
            573_126_848,
            "70891ec70dc7ab4205745a38307867c2881b99239f20327927633abfe4bc9ec6",
            "plamo-3-translate-0.8b-Q4_K_M.gguf",
        ),
        format = PromptFormat.PLAMO,
        minimumRam = 2 * GIB,
    )

    private val plamo = LlmSpec(
        id = "plamo-3-translate-2b",
        name = "PLaMo 3 Translate 2B",
        license = "PLaMo Community License",
        description = R.string.mihonai_model_plamo,
        file = file(
            "pfnet/plamo-3-translate-2b-GGUF",
            "784723518cc5a92bdca184a79b4b9934c9543b2d",
            "plamo-3-translate-2b-Q4_0.gguf",
            1_698_577_120,
            "429b7934c88332262b4cca9fd5de36eb02e00f42dcd08ceb511a23e7ee4abafb",
            "plamo-3-translate-2b-Q4_0.gguf",
        ),
        format = PromptFormat.PLAMO,
        minimumRam = 3 * GIB,
    )

    private val indexSmall = LlmSpec(
        id = "index-translate-2b",
        name = "Index-Translate 2B",
        license = "Apache-2.0",
        description = R.string.mihonai_model_index_small,
        file = file(
            "IndexTeam/Index-Translate-2B-GGUF",
            "3a0eca6ce931d88d00614d427ab3ed8ff0743902",
            "Index-Translate-2B.Q4_K_M.gguf",
            1_312_164_352,
            "044b313d29342bd3b2c77cbb64023ca0d209bd9b3247763f9d162767ef2d746a",
            "Index-Translate-2B.Q4_K_M.gguf",
        ),
        format = PromptFormat.INDEX_TRANSLATE,
        minimumRam = 3 * GIB,
    )

    private val translateGemma = LlmSpec(
        id = "translategemma-4b",
        name = "TranslateGemma 4B",
        license = "Gemma",
        description = R.string.mihonai_model_translategemma,
        file = file(
            "mradermacher/translategemma-4b-it-GGUF",
            "d37868f759d2f817a43d28dd80cf9f982ffa62fd",
            "translategemma-4b-it.Q4_K_M.gguf",
            2_489_909_760,
            "81200d03e843d2ec1ece6eeafe7d13cb6e5211e1fcd336ade55790b683a08330",
            "translategemma-4b-it.Q4_K_M.gguf",
        ),
        format = PromptFormat.TRANSLATE_GEMMA,
        minimumRam = 5 * GIB,
    )

    private val qwen = LlmSpec(
        id = "qwen3.5-4b",
        name = "Qwen3.5 4B",
        license = "Apache-2.0",
        description = R.string.mihonai_model_qwen,
        file = file(
            "unsloth/Qwen3.5-4B-GGUF",
            "e87f176479d0855a907a41277aca2f8ee7a09523",
            "Qwen3.5-4B-Q4_K_M.gguf",
            2_740_937_888,
            "00fe7986ff5f6b463e62455821146049db6f9313603938a70800d1fb69ef11a4",
            "Qwen3.5-4B-Q4_K_M.gguf",
        ),
        format = PromptFormat.QWEN,
        minimumRam = 5 * GIB,
    )

    private val gemma = LlmSpec(
        id = "gemma-4-e4b",
        name = "Gemma 4 E4B",
        license = "Apache-2.0",
        description = R.string.mihonai_model_gemma,
        file = file(
            "google/gemma-4-E4B-it-qat-q4_0-gguf",
            "4b4a2c1d584be7264f87aac328a1bc739ce81b6c",
            "gemma-4-E4B_q4_0-it.gguf",
            5_154_941_280,
            "676c35070db6dbe52f93e9c864ee0fba4eddea94b9c875d9cb10daff453fbaee",
            "gemma-4-E4B_q4_0-it.gguf",
        ),
        format = PromptFormat.GEMMA,
        minimumRam = 10 * GIB,
    )

    private val hyMt3Big = LlmSpec(
        id = "hy-mt3-7b",
        name = "Hy-MT3 7B",
        license = "Apache-2.0",
        description = R.string.mihonai_model_hymt3_big,
        file = file(
            "tencent/Hy-MT3-7B-GGUF",
            "4447cb3fa166b0a9b7219fe942a7fa979ac46423",
            "Hy-MT3-7B-Q4_K_M.gguf",
            5_145_531_232,
            "e08a5098918c6615e1a84fbe714637237bfdc832e17761bdde4bb65878eb17c9",
            "Hy-MT3-7B-Q4_K_M.gguf",
        ),
        format = PromptFormat.HY_MT3_7B,
        minimumRam = 10 * GIB,
    )

    private val indexBig = LlmSpec(
        id = "index-translate-9b",
        name = "Index-Translate 9B",
        license = "Apache-2.0",
        description = R.string.mihonai_model_index_big,
        file = file(
            "IndexTeam/Index-Translate-9B-GGUF",
            "645939fbab839a656f1bc39975a872bc8ad749f8",
            "Index-Translate-9B.Q4_K_M.gguf",
            5_780_090_304,
            "9cc6758b0007f4cbf42ea3400768cbff91ae74ef8d640e467158348426d33713",
            "Index-Translate-9B.Q4_K_M.gguf",
        ),
        format = PromptFormat.INDEX_TRANSLATE,
        minimumRam = 10 * GIB,
    )

    private val galTranslBig = LlmSpec(
        id = "galtransl-7b-v3.7",
        name = "GalTransl 7B v3.7",
        license = "CC BY-NC-SA 4.0",
        description = R.string.mihonai_model_galtransl7,
        file = file(
            "SakuraLLM/Sakura-GalTransl-7B-v3.7",
            "759d76b1745f4428308de6564c5ab710d4358b2e",
            "Sakura-Galtransl-7B-v3.7-IQ4_XS.gguf",
            4_250_296_192,
            "8f515bf4769f279a7fcf43e57446455a9d4de7f65b1bc9eddee76717e1ff7919",
            "Sakura-Galtransl-7B-v3.7-IQ4_XS.gguf",
        ),
        format = PromptFormat.GALTRANSL,
        minimumRam = 7 * GIB,
    )

    private val sakura = LlmSpec(
        id = "sakura-14b-v2",
        name = "Sakura 14B v2.0 beta1",
        license = "CC BY-NC-SA 4.0",
        description = R.string.mihonai_model_sakura,
        file = file(
            "SakuraLLM/Sakura-14B-Qwen3-v2.0beta1-GGUF",
            "9f7a7de1a1d6a7cba69c8cbc9b8c781b3fe49a7b",
            "sakura-14b-qwen3-v2.0beta1-iq4xs.gguf",
            8_180_360_480,
            "5598266d5de45630227c9dff0d231a43378485863e9513cc5719dbb2722b5bf0",
            "sakura-14b-qwen3-v2.0beta1-iq4xs.gguf",
        ),
        format = PromptFormat.SAKURA,
        minimumRam = 14 * GIB,
    )

    private val sakuraNpu = LlmSpec(
        id = "sakura-14b-v2-npu",
        name = "Sakura 14B v2.0 beta1 NPU",
        license = "CC BY-NC-SA 4.0",
        description = R.string.mihonai_model_sakura_npu,
        file = file(
            "SakuraLLM/Sakura-14B-Qwen3-v2.0beta1-GGUF",
            "9f7a7de1a1d6a7cba69c8cbc9b8c781b3fe49a7b",
            "sakura-14b-qwen3-v2.0beta1-q4km.gguf",
            9_001_751_840,
            "29d1be99ba2ed38de296ec6979e398029bc6664a4f7c93c8142d6a0fcaeea98b",
            "sakura-14b-qwen3-v2.0beta1-q4km.gguf",
        ),
        format = PromptFormat.SAKURA,
        minimumRam = 14 * GIB,
    )

    /** 第一個是預設，它的蒸餾版接在後面；其他由小到大。 */
    val llms = listOf(
        galTransl,
        galTranslJ7,
        hyMt3,
        plamoSmall,
        plamo,
        indexSmall,
        translateGemma,
        qwen,
        gemma,
        hyMt3Big,
        indexBig,
        galTranslBig,
        sakura,
        sakuraNpu,
    )

    /**
     * 雲端 API：把讀到的文字送到使用者自己設定的伺服器翻（見 CloudGenerator）。不用下載、不佔記憶體，
     * 但文字會離開手機，所以不是預設，要使用者自己選、自己填位址和金鑰。
     */
    val cloud = LlmSpec(
        id = "cloud",
        name = "Cloud API",
        license = "",
        description = R.string.mihonai_model_cloud,
        file = ModelFile("", "", 0, ""),
        format = PromptFormat.CLOUD,
        minimumRam = 0,
        remote = true,
    )

    /** 可以選來翻譯的：手機上跑的 [llms]，加上 [cloud]。 */
    val translators = llms + cloud
    val all: List<ModelSpec> = ocrs + llms

    /** 內容的 SHA-256 是 [sha256] 的檔案是哪個模型的（從檔案匯入時靠它認檔案）；清單裡沒有就是 null。 */
    fun owner(sha256: String): ModelSpec? = all.firstOrNull { spec -> spec.files.any { it.sha256 == sha256 } }

    /** [id] 沒有這個模型、或它不會 [language] 時，用那個語言的預設。 */
    fun ocr(id: String, language: SourceLanguage = SourceLanguage.JAPANESE): OcrSpec =
        ocrs.firstOrNull { it.id == id && it.supports(language) } ?: when (language) {
            SourceLanguage.JAPANESE -> mangaOcr
            SourceLanguage.KOREAN -> koreanOcr
            SourceLanguage.ENGLISH -> smallOcr
        }

    fun llm(id: String, language: SourceLanguage = SourceLanguage.JAPANESE): LlmSpec =
        translators.firstOrNull { it.id == id && it.supports(language) } ?: defaultLlm(language)

    /** 還沒選過時，[language] 用哪個翻譯模型。 */
    fun defaultLlm(language: SourceLanguage): LlmSpec = if (language == SourceLanguage.JAPANESE) galTransl else hyMt3

    /** 還沒選過時，[language] 用哪個文字辨識。英文用日文那一個：它也讀得懂英文，不用多下載一個。 */
    fun defaultOcr(language: SourceLanguage): OcrSpec = ocr(null, language, mangaOcr)

    /**
     * [language] 用哪個文字辨識。[id]：使用者替這個語言選的；還沒選過（null）就跟著日文選的 [japanese]，
     * 它不會這個語言時才用這個語言的預設。這樣升級前就用同一組模型看英文漫畫的人，升級後不用重新設定。
     */
    fun ocr(id: String?, language: SourceLanguage, japanese: OcrSpec): OcrSpec =
        if (id != null) ocr(id, language) else japanese.takeIf { it.supports(language) } ?: ocr("", language)

    /** 翻譯模型的規則和 [ocr] 相同。 */
    fun llm(id: String?, language: SourceLanguage, japanese: LlmSpec): LlmSpec =
        if (id != null) llm(id, language) else japanese.takeIf { it.supports(language) } ?: llm("", language)
}
