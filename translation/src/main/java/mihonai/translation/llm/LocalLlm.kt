package mihonai.translation.llm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** 載入好的翻譯模型。只在本機的 CPU 上執行；不是執行緒安全的，呼叫端要一次只翻一頁。 */
class LocalLlm private constructor(private val handle: Long, private val format: PromptFormat) : AutoCloseable {

    /** 逐句翻譯，回傳和 [lines] 一樣多句。 */
    suspend fun translate(lines: List<String>): List<String> {
        val out = ArrayList<String>(lines.size)
        for (batch in batches(lines)) {
            val together = format.parse(generate(batch, out.takeLast(HISTORY_LINES)))
            if (together.size == batch.size) {
                out += together
                continue
            }
            // 模型把句子合併或拆開了，對不回原本的對話框：改成一句一句翻
            for (line in batch) {
                out += format.parse(generate(listOf(line), out.takeLast(HISTORY_LINES))).joinToString("")
            }
        }
        return out
    }

    private suspend fun generate(lines: List<String>, history: List<String>): String {
        val prompt = format.prompt(lines, history).toByteArray()
        val maxTokens = (lines.sumOf { it.length } * 2 + 32).coerceAtMost(MAX_OUTPUT_TOKENS)
        return withContext(Dispatchers.Default) {
            coroutineScope {
                LlamaNative.nativeCancel(handle, false)
                // 原生運算不會自己檢查協程有沒有被取消，由這個協程轉達（UNDISPATCHED：保證先開始等，才進原生程式）
                val canceller = launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        LlamaNative.nativeCancel(handle, true)
                    }
                }
                val output = LlamaNative.nativeGenerate(
                    handle,
                    prompt,
                    maxTokens,
                    format.temperature,
                    format.topK,
                    format.topP,
                    format.repeatPenalty,
                )
                canceller.cancel()
                canceller.join()
                output?.toString(Charsets.UTF_8) ?: throw CancellationException("Translation cancelled")
            }
        }
    }

    override fun close() = LlamaNative.nativeFree(handle)

    companion object {
        private const val CONTEXT_SIZE = 3072
        private const val MAX_OUTPUT_TOKENS = 1024
        private const val MAX_BATCH_LINES = 12
        private const val MAX_BATCH_CHARS = 400
        private const val HISTORY_LINES = 6

        /** 這支手機的處理器能不能執行（需要 64 位元）。 */
        val isSupported: Boolean get() = LlamaNative.isAvailable

        /** 很花時間（要從儲存空間讀好幾 GB），不要在主執行緒呼叫。 */
        fun load(file: File, format: PromptFormat): LocalLlm {
            check(isSupported) { "Unsupported CPU" }
            // 留兩個核心給畫面和系統
            val threads = (Runtime.getRuntime().availableProcessors() - 2).coerceIn(2, 6)
            val handle = LlamaNative.nativeLoad(file.path, CONTEXT_SIZE, threads)
            if (handle == 0L) throw IOException("Cannot load ${file.name}")
            return LocalLlm(handle, format)
        }

        internal fun batches(lines: List<String>): List<List<String>> {
            val out = ArrayList<MutableList<String>>()
            var chars = 0
            for (line in lines) {
                if (out.isEmpty() || out.last().size >= MAX_BATCH_LINES || chars + line.length > MAX_BATCH_CHARS) {
                    out += mutableListOf<String>()
                    chars = 0
                }
                out.last() += line
                chars += line.length
            }
            return out
        }
    }
}
