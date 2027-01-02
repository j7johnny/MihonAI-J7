package mihonai.translation

import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mihonai.translation.layout.Box
import mihonai.translation.model.ModelCatalog
import mihonai.translation.model.ModelFile
import mihonai.translation.model.OcrSpec
import mihonai.translation.ocr.CutText
import mihonai.translation.ocr.LineReader
import mihonai.translation.ocr.OcrLine
import mihonai.translation.ocr.OrtModel
import mihonai.translation.ocr.PaddleKeys
import mihonai.translation.ocr.PaddleOcr
import mihonai.translation.ocr.PaddleReader
import mihonai.translation.ocr.PageReader
import mihonai.translation.ocr.Pixels
import mihonai.translation.ocr.TextBlock
import mihonai.translation.render.Seam
import mihonai.translation.vision.BubbleDetector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.File
import java.security.MessageDigest
import javax.imageio.ImageIO

/**
 * 用真正的辨識模型在電腦上讀一批頁面，和 App 用同一套程式（找字、讀字、找對話框、分段、條漫的接縫），
 * 把結果寫成 JSON，再由 `.github/mihonai/ocr_score.py` 和正確文字比。平常的測試不會執行。
 *
 * `MIHONAI_LAB_OCR` 是工作資料夾：`pages/` 放圖片（`.github/mihonai/ocr_pages.py` 準備），模型下載到 `models/`，
 * 結果寫到 `ocr/`。檔名是 `種類__語言__名稱[__第幾張].jpg`：同一個名稱、連號的幾張是同一條切出來的，相鄰的兩張會試著接起來。
 * 每個語言用 [ModelCatalog] 裡讀得懂它的每一個 PP-OCR 各讀一次；下載時核對大小和 SHA-256，所以也驗證了清單寫的對不對。
 */
@EnabledIfEnvironmentVariable(named = "MIHONAI_LAB_OCR", matches = ".+")
class OcrLabTest {

    private val directory = File(System.getenv("MIHONAI_LAB_OCR").orEmpty())
    private val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)

    private class Page(val file: File) {
        private val parts = file.nameWithoutExtension.split("__")
        val kind = parts[0]
        val language = SourceLanguage.of(parts[1])
        val name = parts[2]
        val part = parts.getOrNull(3)?.toIntOrNull()
    }

    /** 讀好的一張圖。 */
    private class Read(val page: Page, val pixels: Pixels, val blocks: List<TextBlock>, val cut: CutText.Found) {
        fun translation(language: SourceLanguage) = PageTranslation(
            pixels.width,
            pixels.height,
            blocks.map { translated(it, language) },
            cutTop = cut.top,
            cutBottom = cut.bottom,
        )
    }

    @Test
    fun `reads the pages with every recognition model`() {
        val pages = File(directory, "pages").listFiles().orEmpty()
            .filter { it.extension in setOf("jpg", "png") }.sortedBy { it.name }.map(::Page)
        val output = File(directory, "ocr").apply { mkdirs() }
        val bubbles = BubbleDetector(
            OrtModel(File("src/main/assets/vision/ascon-bubble-tiny-int8.onnx").readBytes(), threads),
        )
        for (spec in ModelCatalog.ocrs.filter { it.paddle != null }) {
            val wanted = pages.filter { spec.supports(it.language) }
            if (wanted.isEmpty()) continue
            val models = ArrayList<AutoCloseable>()
            val reader = PageReader(reader(spec, models)) { bubbles.detect(it) }
            var above: Read? = null
            for (page in wanted) {
                val pixels = load(page.file)
                val started = System.nanoTime()
                val blocks = reader.read(pixels)
                val elapsed = (System.nanoTime() - started) / 1_000_000
                val read = Read(page, pixels, blocks, CutText.find(pixels, blocks))
                val previous = above?.takeIf {
                    it.page.kind == page.kind && it.page.name == page.name && it.page.part == (page.part ?: -1) - 1
                }
                val result = buildJsonObject {
                    put("file", page.file.name)
                    put("ocr", spec.id)
                    put("width", pixels.width)
                    put("height", pixels.height)
                    put("ms", elapsed)
                    put("blocks", JsonArray(blocks.map { json(it, page.language) }))
                    put("cutTop", JsonArray(read.cut.top.map(::json)))
                    put("cutBottom", JsonArray(read.cut.bottom.map(::json)))
                    put("seam", previous?.let { seam(it, read, reader) } ?: JsonNull)
                }
                File(output, "${page.file.nameWithoutExtension}__${spec.id}.json").writeText(result.toString())
                println("${spec.id} ${page.file.name}: ${blocks.size} blocks, $elapsed ms")
                above = read
            }
            models.asReversed().forEach { it.close() }
        }
        bubbles.close()
    }

    /**
     * 上下兩張圖之間的接縫，步驟和 `TranslationEngine.band` 一樣。沒有被切到的字（[Seam.isOpen] 是 false）時 App 不會往下做；
     * 這裡仍然把兩張接起來看 [Seam.continues]，才量得出那個門檻對不對。
     */
    private fun seam(above: Read, below: Read, reader: PageReader): JsonElement {
        val language = below.page.language
        val upperPage = above.translation(language)
        val lowerPage = below.translation(language)
        val upper = Seam.Edge.bottom(upperPage)
        val lower = Seam.Edge.top(lowerPage)
        if (upper.width != lower.width) return JsonNull
        val open = Seam.isOpen(upper, lower)
        val (rowsAbove, rowsBelow) = Seam.rows(upper, lower)
        val joined = Seam.join(
            above.pixels.rows(above.pixels.height - rowsAbove, above.pixels.height),
            below.pixels.rows(0, rowsBelow),
        )
        val continues = Seam.continues(joined)
        val blocks = if (open && continues) {
            val read = reader.read(joined.pixels)
            val cut = CutText.find(joined.pixels, read).let { it.top + it.bottom }
            Seam.select(read.filterNot { it.box in cut }, upper, lower, joined.above)
        } else {
            emptyList()
        }
        val replaces = blocks.isNotEmpty() &&
            Seam.replaces(blocks.map { translated(it, language) }, upperPage, lowerPage, joined.above)
        return buildJsonObject {
            put("open", open)
            put("continues", continues)
            put("above", joined.above)
            put("below", rowsBelow)
            put("blocks", JsonArray(blocks.map { json(it, language) }))
            put("replaces", replaces)
        }
    }

    private fun reader(spec: OcrSpec, models: MutableList<AutoCloseable>): LineReader {
        val paddle = spec.paddle!!
        val detection = OrtModel(download(paddle.detection), threads).also(models::add)
        val recognition = OrtModel.recognition(download(paddle.recognition), threads).also(models::add)
        val keys = PaddleKeys.load(paddle.keys.name, download(paddle.keys).readText())
        return PaddleReader(PaddleOcr(detection, recognition, keys, paddle.params))
    }

    /** 下載的檔案要和清單寫的大小、SHA-256 一樣。 */
    private fun download(file: ModelFile): File {
        val target = File(File(directory, "models").apply { mkdirs() }, file.name)
        if (target.length() != file.size) {
            ProcessBuilder("curl", "-sSfL", "-o", target.path, file.url).inheritIO().start().waitFor() shouldBe 0
        }
        target.length() shouldBe file.size
        val digest = MessageDigest.getInstance("SHA-256").digest(target.readBytes())
        digest.joinToString("") { "%02x".format(it) } shouldBe file.sha256
        return target
    }

    private fun load(file: File): Pixels {
        val image = ImageIO.read(file)
        return Pixels(image.width, image.height, image.getRGB(0, 0, image.width, image.height, null, 0, image.width))
    }

    private fun json(block: TextBlock, language: SourceLanguage) = buildJsonObject {
        put("text", block.text(language))
        put("box", json(block.box))
        put("vertical", block.vertical)
        put("bubble", block.bubble?.let(::json) ?: JsonNull)
        put("lines", JsonArray(block.lines.map(::json)))
    }

    private fun json(line: OcrLine) = buildJsonObject {
        put("text", line.text)
        put("confidence", line.confidence)
        put(
            "box",
            buildJsonArray {
                listOf(line.box.left, line.box.top, line.box.right, line.box.bottom).forEach { add(JsonPrimitive(it)) }
            },
        )
    }

    private fun json(box: Box) = buildJsonArray {
        listOf(box.left, box.top, box.right, box.bottom).forEach { add(JsonPrimitive(it)) }
    }

    private companion object {
        /** 接縫的程式吃的是翻譯結果；這裡不翻譯，譯文就放原文。 */
        fun translated(block: TextBlock, language: SourceLanguage) = TranslatedBlock(
            source = block.text(language),
            target = block.text(language),
            box = block.box,
            vertical = block.vertical,
            lines = block.corners,
            bubble = block.bubble,
        )
    }
}
