package mihonai.translation

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.File

/**
 * 翻譯預設完全在地端：模組裡能連網的只有兩個地方，下載模型檔的 ModelManager，
 * 和使用者自己選了、自己填了伺服器才會用到的雲端 API（CloudGenerator）。其他檔案不能出現任何網路 API 或網址。
 */
class LocalOnlyTest {

    @Test
    fun `only model downloads and the cloud api the user set up may use the network`() {
        val network = Regex(
            "java\\.net\\.|javax\\.net\\.|okhttp|retrofit|ktor|DownloadManager|WebView|android\\.net\\.(?!Uri)|https?://",
        )
        val offenders = File("src/main").walkTopDown()
            .filter { it.extension in setOf("kt", "java", "cpp", "h") }
            .filter { file -> network.containsMatchIn(file.readText()) }
            .map { it.name }
            .toSet()

        // ModelCatalog 只有模型檔的固定網址；CloudGenerator 連到哪裡是使用者填的，程式裡沒有寫死任何一家
        offenders shouldBe setOf("ModelManager.kt", "ModelCatalog.kt", "CloudGenerator.kt")
    }
}
