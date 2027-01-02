package mihonai.translation

import android.app.DownloadManager
import android.content.Context
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import mihonai.translation.model.LlmSpec
import mihonai.translation.model.ModelCatalog
import mihonai.translation.model.ModelManager
import mihonai.translation.model.ModelState
import mihonai.translation.npu.NpuPlan
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** 沒有下載位置、只能從檔案匯入的模型（GalTransl v4 4B J7 蒸餾版），和它在清單裡的設定。 */
class ModelManagerTest {

    private val original = ModelCatalog.llms.single { it.id == "galtransl-v4-4b" }
    private val distilled = ModelCatalog.llms.single { it.id == "galtransl-v4-4b-j7" }

    @Test
    fun `only the distilled model has no download address`() {
        ModelCatalog.all.filter { it.importOnly }.map { it.id } shouldBe listOf("galtransl-v4-4b-j7")
        distilled.file.url shouldBe ""
        // 雲端 API、包在 App 裡的 ML Kit 沒有檔案，不算「只能匯入」
        ModelCatalog.cloud.importOnly shouldBe false
        ModelCatalog.mlKitOcr.importOnly shouldBe false
    }

    @Test
    fun `a model without a download address is never handed to the download manager`(@TempDir directory: File) {
        val downloads = mockk<DownloadManager>(relaxed = true)
        val context = mockk<Context>()
        every { context.getSystemService(any<String>()) } returns downloads
        every { context.getSystemService(any<Class<DownloadManager>>()) } returns downloads
        every { context.getExternalFilesDir(null) } returns directory
        val scope = CoroutineScope(Dispatchers.IO)
        try {
            val models = ModelManager(context, scope)

            models.download(distilled)

            verify(exactly = 0) { downloads.enqueue(any()) }
            // 不是下載中、也不是失敗：還是「沒有」，等使用者匯入
            models.states.value[distilled.id] shouldBe ModelState.Missing
            models.isInstalled(distilled) shouldBe false
            File(directory, "ai-models").listFiles().orEmpty().toList() shouldBe emptyList()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `an imported file is recognised by its content`() {
        ModelCatalog.owner("6436b9c61047149fdf3dcc2f67e325c2e3c75e7ff4c3ffa80691dc846d17ae27") shouldBe distilled
        ModelCatalog.owner(original.file.sha256) shouldBe original
        // 每個檔案都認得出是哪個模型的；清單裡沒有的認不出來
        for (spec in ModelCatalog.all) {
            for (file in spec.files) {
                ModelCatalog.owner(file.sha256) shouldBe spec
            }
        }
        ModelCatalog.owner("0".repeat(64)) shouldBe null
        ModelCatalog.owner("") shouldBe null
        distilled.file.name shouldBe "galtransl4b-distill5-x-e1-Q5_K_S.gguf"
        distilled.file.size shouldBe 2_823_714_656L
    }

    @Test
    fun `the distilled model runs like the original under its own name`() {
        // 只有代號、名稱、說明和檔案不一樣；提示格式、授權、最低記憶體都照原版
        val same: LlmSpec = distilled.copy(
            id = original.id,
            name = original.name,
            description = original.description,
            file = original.file,
        )
        same shouldBe original
        distilled.name shouldBe "GalTransl v4 4B J7 蒸餾版"
        for (language in SourceLanguage.entries) {
            distilled.supports(language) shouldBe original.supports(language)
        }

        // 排在原版後面，不是預設
        ModelCatalog.llms.map { it.id }.take(2) shouldBe listOf("galtransl-v4-4b", "galtransl-v4-4b-j7")
        ModelCatalog.defaultLlm(SourceLanguage.JAPANESE) shouldBe original
        ModelCatalog.llm("") shouldBe original
        ModelCatalog.llm("galtransl-v4-4b-j7") shouldBe distilled
        ModelCatalog.llm("galtransl-v4-4b-j7", SourceLanguage.ENGLISH).id shouldBe "hy-mt3-1.8b"

        // NPU：格式能算、放得進一個工作區，等多久、一次算幾個都和原版一樣
        NpuPlan.supportsFormat(distilled.file.name) shouldBe true
        NpuPlan.isBig(distilled.file.size) shouldBe false
        NpuPlan.devices(distilled.file.size) shouldBe NpuPlan.devices(original.file.size)
        NpuPlan.loadTimeout(distilled.file.size) shouldBe NpuPlan.loadTimeout(original.file.size)
        NpuPlan.firstTokenTimeout(distilled.file.size) shouldBe NpuPlan.firstTokenTimeout(original.file.size)
        NpuPlan.nextTokenTimeout(distilled.file.size) shouldBe NpuPlan.nextTokenTimeout(original.file.size)
        NpuPlan.microBatch(distilled.file.size) shouldBe NpuPlan.microBatch(original.file.size)
        // 日文選它時 NPU 給翻譯，不給文字辨識（和原版一樣）
        NpuPlan.ocrOwnsNpu(japaneseReady = true, enabled = true, paddle = true, distilled.file.name) shouldBe false

        // 翻好的頁記在自己的名字底下，不和原版混在一起
        val setup = TranslationEngine.setup(distilled.id, ModelCatalog.mangaOcr, false, false, SourceLanguage.JAPANESE)
        setup shouldBe "galtransl-v4-4b-j7-v1"
        SetupInfo.parse(setup)?.model shouldBe "galtransl-v4-4b-j7"
        SetupInfo.parse("galtransl-v4-4b-v1")?.model shouldBe "galtransl-v4-4b"
    }
}
