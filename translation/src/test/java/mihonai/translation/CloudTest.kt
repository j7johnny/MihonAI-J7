package mihonai.translation

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import mihonai.translation.llm.CLOUD_SPLIT
import mihonai.translation.llm.CloudConfig
import mihonai.translation.llm.CloudException
import mihonai.translation.llm.CloudGenerator
import mihonai.translation.llm.PromptFormat
import mihonai.translation.llm.Term
import mihonai.translation.llm.TranslatedLine
import mihonai.translation.model.ModelCatalog
import mihonai.translation.npu.NpuPower
import org.junit.jupiter.api.Test

class CloudTest {

    @Test
    fun `the address is completed and anything that is not a web address is refused`() {
        CloudConfig("https://api.openai.com/v1").endpoint shouldBe "https://api.openai.com/v1/chat/completions"
        CloudConfig(" https://example.com/v1/ ").endpoint shouldBe "https://example.com/v1/chat/completions"
        // 已經寫到底的不要再加一次
        CloudConfig("https://example.com/v1/chat/completions").endpoint shouldBe
            "https://example.com/v1/chat/completions"
        CloudConfig("http://192.168.1.5:11434/v1").endpoint shouldBe "http://192.168.1.5:11434/v1/chat/completions"
        // 帶著參數的照填的用
        CloudConfig("https://example.com/deploy/chat/completions?api-version=1").endpoint shouldBe
            "https://example.com/deploy/chat/completions?api-version=1"
        val bad =
            listOf("", "api.openai.com/v1", "ftp://example.com", "https://", "http://", "file:///sdcard/x", "ht tp://x")
        for (bad in bad) {
            CloudConfig(bad).endpoint shouldBe null
        }
    }

    @Test
    fun `it is ready with an address and a model and the key is optional`() {
        CloudConfig("https://example.com/v1", model = "some-model").isComplete shouldBe true
        CloudConfig("https://example.com/v1", key = "k", model = " ").isComplete shouldBe false
        CloudConfig("example.com", key = "k", model = "m").isComplete shouldBe false
        CloudConfig("http://10.0.0.2/v1").isPlain shouldBe true
        CloudConfig("https://example.com/v1").isPlain shouldBe false
    }

    @Test
    fun `the key never shows up when the settings are printed`() {
        CloudConfig("https://example.com/v1", "sk-secret-123", "m").toString() shouldNotContain "sk-secret-123"
    }

    @Test
    fun `the prompt is a system message and the numbered lines`() {
        val prompt = PromptFormat.CLOUD.prompt(
            lines = listOf("行くぞ", "待っ\u0000て"),
            // 前文是模型之前的輸出，裡面夾著分隔的記號也不能把訊息切錯
            history = listOf(TranslatedLine("おはよう", "早\u0000安")),
            terms = listOf(Term("行く", "走")),
        )
        val (system, user) = prompt.split(CLOUD_SPLIT).also { it.size shouldBe 2 }
        user shouldBe "1. 行くぞ\n2. 待って"
        (("Traditional Chinese" in system) && ("行く → 走" in system) && ("おはよう → 早安" in system)) shouldBe true
        PromptFormat.CLOUD.parse("1. 走吧\n2. 等一下", 2) shouldBe listOf("走吧", "等一下")
        // 少了一行：對不回去，交給呼叫端切半重翻
        PromptFormat.CLOUD.parse("1. 走吧", 2) shouldBe null
    }

    @Test
    fun `the answer is read with its token counts and without the model's thinking`() {
        val body = """{"id":"x","choices":[{"index":0,"message":{"role":"assistant",
            "content":"<think>hmm\nok</think>\n1. 走吧\n2. 等一下"},"finish_reason":"stop"}],
            "usage":{"prompt_tokens":120,"completion_tokens":9,"total_tokens":129}}"""
        val (text, stats) = CloudGenerator.read(body, elapsedMs = 800)
        text shouldBe "1. 走吧\n2. 等一下"
        stats.promptTokens shouldBe 120L
        stats.generatedTokens shouldBe 9L
        stats.generationMs shouldBe 800L
        stats.estimated shouldBe false

        // 沒有用量的伺服器也要能用
        CloudGenerator.read("""{"choices":[{"message":{"content":"好"}}]}""", 5).first shouldBe "好"
    }

    @Test
    fun `an answer in another shape is an error the reader can be told about`() {
        val empty = """{"choices":[{"message":{"content":""}}]}"""
        // 只回了思考過程：拿掉之後是空的，不能當成譯文存起來
        val thinking = """{"choices":[{"message":{"content":"<think>...</think>\n"}}]}"""
        val bodies = listOf("<html>502</html>", "{}", """{"choices":[]}""", """{"choices":[{"message":{}}]}""")
        for (body in bodies + empty + thinking) {
            shouldThrow<CloudException> { CloudGenerator.read(body, 1) }
        }
    }

    @Test
    fun `the cloud model can be picked for every language and is never the default`() {
        for (language in SourceLanguage.entries) {
            ModelCatalog.llm("cloud", language) shouldBe ModelCatalog.cloud
            ModelCatalog.defaultLlm(language).remote shouldBe false
            ModelCatalog.defaultOcr(language).supports(language) shouldBe true
        }
        ModelCatalog.cloud.files shouldBe emptyList()
        // 下載、匯入、佔用空間的清單裡沒有它
        (ModelCatalog.cloud in ModelCatalog.all) shouldBe false
    }

    @Test
    fun `back to defaults only touches its own group`() {
        val japanese = SourceLanguage.JAPANESE
        val draft = SettingsDraft(
            models = SourceLanguage.entries.associateWith { ModelCatalog.cloud },
            ocrs = SourceLanguage.entries.associateWith(ModelCatalog::defaultOcr),
            npuPower = NpuPower.SAVER,
            heatMode = HeatMode.CUSTOM,
            customHeat = HeatSettings.STANDARD.with(HeatSettings.Item.STOP, 44f),
            cloud = CloudConfig("https://example.com/v1", "k", "m"),
        )
        draft.heat.stop shouldBe 44f
        draft.with(HeatMode.RELAXED).heat shouldBe HeatSettings.RELAXED
        // 換回自訂，自己調的那一組還在
        draft.with(HeatMode.RELAXED).with(HeatMode.CUSTOM).heat.stop shouldBe 44f
        // 還沒自己調過：第一次選自訂，從原本用的那一組開始
        val fresh = draft.defaultHeat()
        fresh.customHeat shouldBe null
        fresh.with(HeatMode.RELAXED).with(HeatMode.CUSTOM).heat shouldBe HeatSettings.RELAXED
        fresh.with(HeatMode.RELAXED).customHeat shouldBe null
        fresh.with(HeatSettings.Item.STOP, 40f).customHeat?.stop shouldBe 40f

        draft.defaultModels().models.getValue(japanese) shouldBe ModelCatalog.defaultLlm(japanese)
        draft.defaultModels().copy(models = draft.models, ocrs = draft.ocrs) shouldBe draft
        draft.defaultPower() shouldBe draft.copy(npuPower = null)
        draft.defaultHeat().heat shouldBe HeatSettings.STANDARD
        draft.defaultHeat().cloud shouldBe draft.cloud
        draft.defaultCloud().cloud.isComplete shouldBe false

        // 一個語言換模型，其他語言不動
        val changed = draft.with(japanese, ModelCatalog.defaultLlm(japanese))
        changed.models.getValue(SourceLanguage.KOREAN) shouldBe ModelCatalog.cloud
    }
}
