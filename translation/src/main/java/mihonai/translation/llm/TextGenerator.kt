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
import kotlin.math.min

/** 上一次請求用掉的 token 和時間。[estimated]：NPU 上只數得到串流回來幾段，提示的 token 數不知道。 */
internal data class RequestStats(
    val promptTokens: Long = 0,
    val reusedTokens: Long = 0,
    val generatedTokens: Long = 0,
    val promptDecodeMs: Long = 0,
    val firstTokenMs: Long? = null,
    val generationMs: Long = 0,
    val requestMs: Long = 0,
    val estimated: Boolean = false,
)

/** 載入好的語言模型：給提示，產生文字。一次只能跑一個請求。 */
internal interface TextGenerator : AutoCloseable {
    val lastStats: RequestStats? get() = null
    suspend fun generate(prompt: String, maxTokens: Int, format: PromptFormat): String
}

/** llama.cpp，在 CPU 上執行。 */
internal class CpuGenerator private constructor(private val handle: Long) : TextGenerator {

    override var lastStats: RequestStats? = null
        private set

    override suspend fun generate(prompt: String, maxTokens: Int, format: PromptFormat): String {
        lastStats = null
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
                    prompt.toByteArray(),
                    maxTokens,
                    format.temperature,
                    format.topK,
                    format.topP,
                    format.repeatPenalty,
                )
                canceller.cancel()
                val stats = LlamaNative.nativeLastStats(handle)
                lastStats = RequestStats(stats[0], stats[1], stats[2], stats[3], stats[4].takeIf { it >= 0 }, stats[5])
                canceller.join()
                output?.toString(Charsets.UTF_8) ?: throw CancellationException("Translation cancelled")
            }
        }
    }

    override fun close() = LlamaNative.nativeFree(handle)

    companion object {
        /** 很花時間（要從儲存空間讀好幾 GB），不要在主執行緒呼叫。 */
        fun load(file: File, contextSize: Int): CpuGenerator {
            check(LlamaNative.isAvailable) { "Unsupported CPU" }
            val handle = LlamaNative.nativeLoad(file.path, contextSize, threads(coreSpeeds()))
            if (handle == 0L) throw IOException("Cannot load ${file.name}")
            return CpuGenerator(handle)
        }

        /** 每個核心的最高時脈；讀不到的是 null。 */
        private fun coreSpeeds(): List<Long?> = List(Runtime.getRuntime().availableProcessors()) { core ->
            try {
                File("/sys/devices/system/cpu/cpu$core/cpufreq/cpuinfo_max_freq").readText().trim().toLongOrNull()
            } catch (_: IOException) {
                null
            }
        }

        /**
         * 用幾條執行緒。每一步都要等最慢的那條做完，所以慢很多的省電核心不要用；另外留兩個核心給畫面和系統。
         */
        internal fun threads(coreSpeeds: List<Long?>): Int {
            val known = coreSpeeds.filterNotNull()
            val fast = if (known.size < coreSpeeds.size) coreSpeeds.size else known.count { it >= known.max() * 0.68 }
            return min(fast, coreSpeeds.size - 2).coerceIn(2, 6)
        }
    }
}
