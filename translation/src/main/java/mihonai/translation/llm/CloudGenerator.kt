package mihonai.translation.llm

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URISyntaxException
import java.net.URL

/**
 * 雲端翻譯服務的設定。[url]：OpenAI 相容介面的位址，寫到 `/v1` 那一層（例如 `https://api.openai.com/v1`）；
 * [key]：API 金鑰，自己架的伺服器不用的話留空；[model]：那個服務上的模型名稱。
 */
data class CloudConfig(val url: String = "", val key: String = "", val model: String = "") {
    /** 填好了，可以拿來翻。 */
    val isComplete: Boolean get() = endpoint != null && model.isNotBlank()

    /** 金鑰會不加密地傳出去（http://）。連自己區域網路裡的伺服器才該這樣。 */
    val isPlain: Boolean get() = url.trim().startsWith("http://", ignoreCase = true)

    /** 實際連的位址；[url] 不像網址（不是 http、https，或沒有主機名稱）的話是 null。 */
    val endpoint: String?
        get() {
            val base = url.trim().trimEnd('/')
            val uri = try {
                URI(base)
            } catch (_: URISyntaxException) {
                return null
            }
            if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrBlank()) return null
            // 已經寫到底、或後面帶著參數的（有些服務要 ?api-version=）照填的用
            return if (base.endsWith(PATH) || uri.query != null) base else base + PATH
        }

    // 金鑰不能出現在紀錄、錯誤訊息或當機報告裡
    override fun toString() = "CloudConfig(url=$url, model=$model)"

    private companion object {
        const val PATH = "/chat/completions"
    }
}

/** 雲端服務回報的錯誤，或連不上。[message] 可以直接給使用者看。 */
class CloudException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * 把提示送到 OpenAI 相容的 `/chat/completions`，拿回譯文。只送文字（原文、前幾句、人名對照），圖片不會送出去。
 * 不佔手機的記憶體，也不用載入。
 */
internal class CloudGenerator(private val config: CloudConfig) : TextGenerator {

    override var lastStats: RequestStats? = null
        private set

    /** 有些模型不接受指定 temperature：被拒絕過一次就不再送。 */
    private var sendsTemperature = true

    override suspend fun generate(prompt: String, maxTokens: Int, format: PromptFormat): String {
        lastStats = null
        val endpoint = config.endpoint ?: throw CloudException("The cloud API is not set up")
        val started = System.nanoTime()
        var attempt = 0
        while (true) {
            val reply = post(endpoint, body(prompt, format))
            if (reply.code in 200..299) {
                val (text, stats) = read(reply.text, (System.nanoTime() - started) / 1_000_000)
                lastStats = stats
                return text
            }
            // 伺服器把金鑰寫在錯誤訊息裡的話，不要跟著顯示、寫進紀錄
            val reason = error(reply).let { if (config.key.isBlank()) it else it.replace(config.key.trim(), "***") }
            when {
                // 不接受 temperature 的模型：拿掉再送一次
                reply.code == 400 && sendsTemperature && "temperature" in reply.text -> sendsTemperature = false
                (reply.code == 429 || reply.code >= 500) && attempt < RETRY_MS.size -> delay(RETRY_MS[attempt++])
                else -> throw CloudException(reason)
            }
        }
    }

    private fun body(prompt: String, format: PromptFormat): String {
        val system = prompt.substringBefore(CLOUD_SPLIT, "")
        val user = prompt.substringAfter(CLOUD_SPLIT)
        return buildJsonObject {
            put("model", config.model.trim())
            putJsonArray("messages") {
                if (system.isNotEmpty()) {
                    addJsonObject {
                        put("role", "system")
                        put("content", system)
                    }
                }
                addJsonObject {
                    put("role", "user")
                    put("content", user)
                }
            }
            if (sendsTemperature) put("temperature", format.temperature)
            put("stream", false)
        }.toString()
    }

    private class Reply(val code: Int, val text: String)

    private suspend fun post(endpoint: String, body: String): Reply = withContext(Dispatchers.IO) {
        val connection = try {
            URL(endpoint).openConnection() as HttpURLConnection
        } catch (e: IOException) {
            throw CloudException("Cannot connect: ${e.message}", e)
        } catch (e: ClassCastException) {
            throw CloudException("Not an http(s) address", e)
        }
        coroutineScope {
            // 等回應時不會自己檢查協程有沒有被取消（讀者翻走了）：由這個協程把連線切斷
            val canceller = launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    connection.disconnect()
                }
            }
            try {
                connection.requestMethod = "POST"
                // 被轉到別的位址時不要跟過去：金鑰會一起送到那裡，而且 POST 會變成 GET
                connection.instanceFollowRedirects = false
                connection.connectTimeout = CONNECT_MS
                connection.readTimeout = READ_MS
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                if (config.key.isNotBlank()) {
                    connection.setRequestProperty(
                        "Authorization",
                        "Bearer ${config.key.trim()}",
                    )
                }
                connection.outputStream.use { it.write(body.toByteArray()) }
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                Reply(code, stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty())
            } catch (_: IllegalArgumentException) {
                // 金鑰裡有不能放進標頭的字（例如複製時夾帶的看不見的字元）。原本的訊息會帶著金鑰，不能往外傳
                throw CloudException("The API key has characters that cannot be sent; type it again")
            } catch (e: IOException) {
                connection.disconnect()
                // 是自己切斷的（被取消了）就照取消處理，不要當成連線失敗
                ensureActive()
                throw CloudException("Cannot reach the server: ${e.message ?: e.javaClass.simpleName}", e)
            } finally {
                // 讀完就好，不主動切斷：下一批可以沿用同一條連線，不用重新交握
                canceller.cancel()
            }
        }
    }

    override fun close() = Unit

    companion object {
        private const val CONNECT_MS = 15_000
        private const val READ_MS = 120_000

        /** 伺服器忙（429、5xx）時隔這麼久再試，試完還不行就放棄。 */
        private val RETRY_MS = listOf(2_000L, 6_000L)
        private const val MAX_ERROR_CHARS = 200

        private val json = Json { ignoreUnknownKeys = true }

        /** 有些服務把模型的思考過程包在 think 標籤裡一起回來。 */
        private val THINKING = Regex("<think>[\\s\\S]*?</think>")

        private fun JsonElement?.at(key: String): JsonElement? = (this as? JsonObject)?.get(key)

        private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun JsonElement?.long(): Long = (this as? JsonPrimitive)?.content?.toLongOrNull() ?: 0

        /** 回應 → 譯文和用掉的 token。[elapsedMs]：整個請求花的時間。 */
        internal fun read(response: String, elapsedMs: Long): Pair<String, RequestStats> {
            val root = try {
                json.parseToJsonElement(response)
            } catch (e: SerializationException) {
                throw CloudException("The server did not answer in the expected format", e)
            }
            val choice = (root.at("choices") as? JsonArray)?.firstOrNull()
            val content = choice.at("message").at("content").text()
                ?: throw CloudException("The server's answer has no text")
            val usage = root.at("usage")
            val stats = RequestStats(
                promptTokens = usage.at("prompt_tokens").long(),
                generatedTokens = usage.at("completion_tokens").long(),
                generationMs = elapsedMs,
                requestMs = elapsedMs,
            )
            // 空的不能當成譯文存起來（被內容過濾擋掉、或只回了思考過程）：讓這一頁失敗，之後可以重來
            val text = content.replace(THINKING, "").trim()
            if (text.isEmpty()) throw CloudException("The server's answer is empty")
            return text to stats
        }

        /** 伺服器拒絕時給使用者看的原因：狀態碼加上它說的話（截短）。 */
        private fun error(reply: Reply): String {
            val said = try {
                val error = json.parseToJsonElement(reply.text).at("error")
                error.at("message").text() ?: error.text()
            } catch (_: SerializationException) {
                null
            } ?: reply.text
            val moved = " (the address redirects elsewhere; enter the final address)".takeIf { reply.code in 300..399 }
            return "HTTP ${reply.code}${moved.orEmpty()}: ${said.trim().take(MAX_ERROR_CHARS)}".trimEnd(':', ' ')
        }
    }
}
