package mihonai.translation.model

import mihonai.translation.llm.PromptFormat

/** 模型的一個檔案。[sha256] 用來確認下載或匯入的檔案完整、沒有被換過。 */
data class ModelFile(val name: String, val url: String, val size: Long, val sha256: String)

sealed interface ModelSpec {
    val id: String
    val name: String
    val license: String
    val files: List<ModelFile>
    val totalSize: Long get() = files.sumOf { it.size }
}

data class OcrSpec(
    override val id: String,
    override val name: String,
    override val license: String,
    val detection: ModelFile,
    val recognition: ModelFile,
    val keys: ModelFile,
) : ModelSpec {
    override val files get() = listOf(detection, recognition, keys)
}

data class LlmSpec(
    override val id: String,
    override val name: String,
    override val license: String,
    val file: ModelFile,
    val format: PromptFormat,
    /** 手機的總記憶體至少要這麼多才載入，避免系統直接把 App 關掉。 */
    val minimumRam: Long,
) : ModelSpec {
    override val files get() = listOf(file)
}

object ModelCatalog {

    private const val GIB = 1024L * 1024 * 1024

    // 網址都固定在某個 commit：模型作者之後更新檔案，也不會和這裡的 SHA-256 對不上
    private const val OCR_URL =
        "https://huggingface.co/Kellenok/PP-OCRv6_manga/resolve/d65838996a00ef6b1c73ca3a700d7a8c5fbbef8a"

    val ocr = OcrSpec(
        id = "pp-ocrv6-manga",
        name = "PP-OCRv6 Manga",
        license = "Apache-2.0",
        detection = ModelFile(
            name = "manga_det.onnx",
            url = "$OCR_URL/det/manga_det.onnx",
            size = 1_816_958,
            sha256 = "97c434ae8deaad83513fb132b605d5085a3af8ffac2cb15e2aa096815c206172",
        ),
        recognition = ModelFile(
            name = "manga_rec.onnx",
            url = "$OCR_URL/rec/manga_rec.onnx",
            size = 21_334_702,
            sha256 = "5288bd221a9a047c6b7d1ff56bb98de8c875fb613df98ebe8754946448bda540",
        ),
        keys = ModelFile(
            name = "ppocrv6_dict.txt",
            url = "$OCR_URL/ppocrv6_dict.txt",
            size = 76_327,
            sha256 = "4f0f8971ecb95e3a4d278985d6eaac154413e81fda0b4c941db17389580e9e9b",
        ),
    )

    val galTransl = LlmSpec(
        id = "galtransl-v4-4b",
        name = "GalTransl v4 4B",
        license = "CC BY-NC-SA 4.0",
        file = ModelFile(
            name = "Galtransl-v4-4B-2601-Q5_K_S.gguf",
            url = "https://huggingface.co/SakuraLLM/GalTransl-v4-4B-2601/resolve/" +
                "d56c8770a37d93b2bd408a13ddd24d55c53f8578/Galtransl-v4-4B-2601-Q5_K_S.gguf",
            size = 2_823_707_232,
            sha256 = "2458cd336abc86d91f37df1a4375d59b96d32012fe6382c8265e640e84cea204",
        ),
        format = PromptFormat.GALTRANSL,
        minimumRam = 5 * GIB,
    )

    val hyMt3 = LlmSpec(
        id = "hy-mt3-1.8b",
        name = "Hy-MT3 1.8B",
        license = "Tencent Hunyuan",
        file = ModelFile(
            name = "Hy-MT3-1.8B-Q4_K_M.gguf",
            url = "https://huggingface.co/tencent/Hy-MT3-1.8B-GGUF/resolve/" +
                "02969629feae5b30a9c084179517a5de188f8862/Hy-MT3-1.8B-Q4_K_M.gguf",
            size = 1_348_432_160,
            sha256 = "bae6e591103654ff43ef0de7d1492f6e6df1f955505f6bb2cc52e86fc399a942",
        ),
        format = PromptFormat.HY_MT3,
        minimumRam = 3 * GIB,
    )

    val llms = listOf(galTransl, hyMt3)
    val all: List<ModelSpec> = listOf(ocr) + llms

    fun llm(id: String): LlmSpec = llms.firstOrNull { it.id == id } ?: galTransl
}
