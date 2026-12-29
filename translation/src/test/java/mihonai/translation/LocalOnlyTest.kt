package mihonai.translation

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.File

/** 翻譯必須完全在地端：除了下載模型檔的 ModelManager，模組裡不能出現任何網路 API 或網址。 */
class LocalOnlyTest {

    @Test
    fun `only the model manager may use the network`() {
        val network = Regex(
            "java\\.net\\.|javax\\.net\\.|okhttp|retrofit|ktor|DownloadManager|WebView|android\\.net\\.(?!Uri)|https?://",
        )
        val offenders = File("src/main").walkTopDown()
            .filter { it.extension in setOf("kt", "java", "cpp", "h") }
            .filter { file -> network.containsMatchIn(file.readText()) }
            .map { it.name }
            .toSet()

        // ModelCatalog 只有模型檔的固定網址
        offenders shouldBe setOf("ModelManager.kt", "ModelCatalog.kt")
    }
}
