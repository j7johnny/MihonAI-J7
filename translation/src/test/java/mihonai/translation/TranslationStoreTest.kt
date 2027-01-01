package mihonai.translation

import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import mihonai.translation.model.ModelCatalog
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class TranslationStoreTest {

    private val first = "a".repeat(64)
    private val second = "b".repeat(64)

    @Test
    fun `every setup name can be taken apart again`() {
        for (model in ModelCatalog.translators) {
            for (ocr in ModelCatalog.ocrs) {
                for (language in SourceLanguage.entries) {
                    for (reread in listOf(false, true)) {
                        for (plain in listOf(false, true)) {
                            val setup = TranslationEngine.setup(model.id, ocr, reread, plain, language)
                            SetupInfo.parse(setup) shouldBe SetupInfo(model.id, ocr, reread, plain, language, 1)
                        }
                    }
                }
            }
        }
        // 已經不在清單裡的舊模型也拆得開；不是這個 App 存的名字就算了
        SetupInfo.parse("some-old-model-ml-kit-reread-v1")?.model shouldBe "some-old-model"
        SetupInfo.parse("-v1") shouldBe null
        SetupInfo.parse("galtransl-v4-4b") shouldBe null
    }

    @Test
    fun `it finds what is on disk and keeps up with saving and deleting`(@TempDir directory: File) {
        File(directory, "$first-model-a-v1.json").writeText("12345")
        File(directory, "$first-model-a-v1.patches").writeText("1234567")
        File(directory, "$first-model-b-plain-v1.json").writeText("1")
        // 條漫接縫的紀錄和沒寫完的暫存檔不算一頁
        File(directory, "seam-0123.json").writeText("1")
        File(directory, "$second-model-a-v1.tmp").writeText("1")
        val store = TranslationStore(directory)

        store.keys(first) shouldContainExactlyInAnyOrder listOf("$first-model-a-v1", "$first-model-b-plain-v1")
        store.keys(second) shouldBe emptyList()
        val entry = store.entries().single { it.setup == "model-a-v1" }
        entry.hash shouldBe first
        entry.bytes shouldBe 5L
        entry.repairBytes shouldBe 7L

        File(directory, "$second-model-a-v1.json").writeText("1")
        store.saved("$second-model-a-v1")
        store.saved("seam-0123")
        store.keys(second) shouldBe listOf("$second-model-a-v1")

        File(directory, "$second-model-a-v1.top").writeText("1")
        File(directory, "$second-model-a-v1.patches").writeText("1")
        store.delete(listOf("$first-model-a-v1", "../outside"))
        store.keys(first) shouldBe listOf("$first-model-b-plain-v1")
        File(directory, "$first-model-a-v1.patches").exists() shouldBe false
        // 接縫是上下兩頁一起決定的：刪了任何一頁，紀錄和每一頁換上的字都清掉、之後重接
        File(directory, "seam-0123.json").exists() shouldBe false
        File(directory, "$second-model-a-v1.top").exists() shouldBe false
        // 沒被刪的頁，譯文和補好的背景都還在
        File(directory, "$second-model-a-v1.patches").exists() shouldBe true
        store.keys(second) shouldBe listOf("$second-model-a-v1")
    }

    @Test
    fun `it remembers which chapter saw which image across restarts`(@TempDir directory: File) {
        val store = TranslationStore(directory)
        store.note(chapter = 7, manga = 3, key = "$first-model-a-v1")
        store.note(chapter = 7, manga = 3, key = "$first-model-b-v1")
        store.note(chapter = 7, manga = 3, key = "$second-model-a-v1")
        store.note(chapter = 8, manga = 3, key = "seam-0123")

        // 同一張圖只記一次
        File(directory, "chapters.log").readLines().size shouldBe 2
        val again = TranslationStore(directory).chapters()
        again.keys shouldBe setOf(7L)
        again.getValue(7).manga shouldBe 3L
        again.getValue(7).hashes shouldBe setOf(first, second)

        store.clear()
        TranslationStore(directory).chapters() shouldBe emptyMap()
    }
}
