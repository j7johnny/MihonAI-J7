package mihonai.translation

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import mihonai.translation.model.ModelCatalog
import mihonai.translation.npu.Npu
import mihonai.translation.npu.NpuCompiler
import mihonai.translation.npu.NpuException
import mihonai.translation.npu.NpuOcr
import mihonai.translation.npu.NpuPlan
import mihonai.translation.npu.NpuState
import mihonai.translation.ocr.OcrModel
import mihonai.translation.ocr.Tensor
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class NpuTest {

    @TempDir
    lateinit var directory: File

    private val marker get() = File(directory, "busy")

    /** 假的模型：找字回傳第一個顏色，讀字回傳每一格的位置。記下被叫了幾次、輸入多大。 */
    private class FakeModel(private val offset: Float = 0f, private val broken: Boolean = false) : OcrModel {
        val shapes = ArrayList<List<Int>>()

        override fun run(input: FloatArray, shape: IntArray): Tensor {
            shapes += shape.toList()
            check(!broken) { "broken" }
            return Tensor(intArrayOf(1, 1, shape[2], shape[3]), input.copyOf(shape[2] * shape[3]))
        }

        override fun runArgmax(input: FloatArray, shape: IntArray): Tensor {
            shapes += shape.toList()
            check(!broken) { "broken" }
            val steps = shape[3] / 8
            return Tensor(intArrayOf(shape[0], steps, 2), FloatArray(shape[0] * steps * 2) { it + offset })
        }

        override fun close() = Unit
    }

    private class FakeCompiler(private val create: () -> FakeModel) : NpuCompiler {
        val models = ArrayList<FakeModel>()
        var compiled = 0
        override val version = "1"

        override fun compile(model: File, shape: IntArray, saveTo: File, bestOnly: Boolean): OcrModel {
            compiled++
            saveTo.writeText("ok")
            return create().also { models += it }
        }

        override fun open(saved: File): OcrModel = create().also { models += it }
    }

    private fun ocr(npu: Npu, compiler: NpuCompiler, cpu: FakeModel = FakeModel()) =
        NpuOcr(npu, compiler, File(directory, "ocr"), "model", File("det"), File("rec"), cpu, cpu)

    @Test
    fun `pages are padded to a fixed size and cut back`() {
        val compiler = FakeCompiler { FakeModel() }
        val ocr = ocr(Npu(true, marker), compiler)
        val input = FloatArray(3 * 64 * 32) { it.toFloat() }

        val output = ocr.detection.run(input, intArrayOf(1, 3, 32, 64))

        output.shape.toList() shouldBe listOf(1, 1, 32, 64)
        output.data.toList() shouldBe input.toList().take(64 * 32)
        compiler.models.single().shapes.last() shouldBe listOf(1, 3, 960, 704)
    }

    @Test
    fun `lines use the narrowest compiled width and are compiled once`() {
        val compiler = FakeCompiler { FakeModel() }
        val npu = Npu(true, marker)
        val ocr = ocr(npu, compiler)
        repeat(3) { ocr.recognition.runArgmax(FloatArray(3 * 48 * 200), intArrayOf(1, 3, 48, 200)) }
        compiler.models.single().shapes.toSet() shouldBe setOf(listOf(1, 3, 48, 320))

        // 下次開 App 直接載入存檔
        ocr(npu, compiler).recognition.runArgmax(FloatArray(3 * 48 * 200), intArrayOf(1, 3, 48, 200))
        compiler.compiled shouldBe 1
        npu.state.value.shouldBeInstanceOf<NpuState.Active>()
    }

    @Test
    fun `a model that disagrees with the processor is not used`() {
        val cpu = FakeModel()
        val ocr = ocr(Npu(true, marker), FakeCompiler { FakeModel(offset = 1f) }, cpu)

        val output = ocr.recognition.runArgmax(FloatArray(3 * 48 * 160), intArrayOf(1, 3, 48, 160))

        output.data[0] shouldBe 0f
        ocr.recognition.parallelRuns shouldBe cpu.parallelRuns
    }

    @Test
    fun `failures while running fall back to the processor`() {
        var broken = false
        val compiler = object : NpuCompiler {
            override val version = "1"
            override fun open(saved: File) = error("unused")
            override fun compile(model: File, shape: IntArray, saveTo: File, bestOnly: Boolean) = object : OcrModel {
                val working = FakeModel()
                override fun run(input: FloatArray, shape: IntArray) = working.run(input, shape)
                override fun runArgmax(input: FloatArray, shape: IntArray): Tensor {
                    check(!broken) { "1007" }
                    return working.runArgmax(input, shape)
                }

                override fun close() = Unit
            }
        }
        val npu = Npu(true, marker)
        val ocr = ocr(npu, compiler)
        val shape = intArrayOf(1, 3, 48, 160)
        ocr.recognition.runArgmax(FloatArray(3 * 48 * 160), shape)
        broken = true

        ocr.recognition.runArgmax(FloatArray(3 * 48 * 160), shape).data.size shouldBe 40
        npu.isUsable shouldBe false
    }

    @Test
    fun `the settings page can tell what runs where`() {
        val npu = Npu(true, marker)
        npu.active("OCR")
        npu.active("GalTransl")
        npu.state.value shouldBe NpuState.Active(setOf("OCR", "GalTransl"))
        npu.inactive("GalTransl")
        npu.inactive("OCR")
        npu.state.value shouldBe NpuState.Idle

        ocr(npu, FakeCompiler { FakeModel(offset = 1f) })
            .recognition.runArgmax(FloatArray(3 * 48 * 160), intArrayOf(1, 3, 48, 160))
        npu.problem.value shouldBe "rec-160: agreement 0%"
    }

    @Test
    fun `a stuck npu is given up on`() {
        val npu = Npu(true, marker)
        shouldThrow<NpuException> { npu.run("test", 50) { Thread.sleep(2_000) } }
        npu.isHung shouldBe true
        npu.isUsable shouldBe false
    }

    @Test
    fun `the npu is skipped once after the app was killed while using it`() {
        Npu(true, marker).mark("loading")
        Npu(true, marker).isUsable shouldBe false
        Npu(true, marker).isUsable shouldBe true
    }

    @Test
    fun `translation and recognition never share the npu`() {
        val npu = Npu(true, marker)
        npu.claim(Npu.User.TRANSLATION) shouldBe true
        npu.claim(Npu.User.OCR) shouldBe false
        npu.claim(Npu.User.TRANSLATION) shouldBe true
    }

    @Test
    fun `big models are spread over several sessions`() {
        NpuPlan.devices(2_800_000_000) shouldBe listOf("npu")
        NpuPlan.devices(9_001_751_840) shouldBe listOf("HTP0,HTP1,HTP2,HTP3", "HTP0,HTP1,HTP2", "npu")
        NpuPlan.fits(9_001_751_840, 6_000_000_000) shouldBe false
    }

    @Test
    fun `only formats the npu cannot compute are excluded`() {
        val excluded = ModelCatalog.llms.filterNot { NpuPlan.supportsFormat(it.file.name) }.map { it.id }
        excluded shouldBe listOf("galtransl-7b-v3.7", "sakura-14b-v2")
        NpuPlan.supportsFormat("model-IQ4_NL.gguf") shouldBe true
    }

    @Test
    fun `catalog entries are unique and pinned`() {
        val files = ModelCatalog.all.flatMap { it.files }
        ModelCatalog.all.map { it.id }.toSet().size shouldBe ModelCatalog.all.size
        files.map { it.name }.toSet().size shouldBe files.size
        // 匯入是靠內容認檔案的：兩個檔案的 SHA-256 一樣就分不出是誰的
        files.map { it.sha256 }.toSet().size shouldBe files.size
        files.all { Regex("[0-9a-f]{64}").matches(it.sha256) } shouldBe true
        // 有下載位置的都固定在某個 commit；沒有的（只能匯入）網址是空的，不能是別的寫法
        files.all { it.url.isEmpty() || Regex("^https://huggingface\\.co/.+/resolve/[0-9a-f]{40}/") in it.url } shouldBe
            true
    }
}
