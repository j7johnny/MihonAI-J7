package mihonai.translation.npu

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import androidx.core.content.getSystemService
import com.geniex.sdk.GenieXSdk
import com.geniex.sdk.LlmWrapper
import com.geniex.sdk.bean.GenerationConfig
import com.geniex.sdk.bean.LlmCreateInput
import com.geniex.sdk.bean.LlmStreamResult
import com.geniex.sdk.bean.ModelConfig
import com.geniex.sdk.bean.SamplerConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import mihonai.translation.Timings
import mihonai.translation.llm.LlamaNative
import mihonai.translation.llm.PromptFormat
import mihonai.translation.llm.RequestStats
import mihonai.translation.llm.TextGenerator
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** 在 NPU 上跑同一個 GGUF 檔：Qualcomm GenieX 內附的 llama.cpp（Hexagon 後端）。 */
internal class GenieXGenerator private constructor(
    private val npu: Npu,
    private val llm: LlmWrapper,
    private val name: String,
    private val bytes: Long,
) : TextGenerator {

    private sealed interface Event {
        class Token(val text: String, val arrived: Long) : Event
        class End(val error: Throwable?, val finished: Long) : Event
    }

    private var proven = false

    override var lastStats: RequestStats? = null
        private set

    override suspend fun generate(prompt: String, maxTokens: Int, format: PromptFormat): String {
        lastStats = null
        if (npu.isHung) throw NpuException("NPU stuck")
        // 載入之後第一次執行最容易出事，留下記號
        if (!proven) npu.mark("first run of $name")
        try {
            return stream(prompt, maxTokens, format).also { proven = true }
        } finally {
            npu.unmark()
        }
    }

    private suspend fun stream(prompt: String, maxTokens: Int, format: PromptFormat): String {
        val config = GenerationConfig().apply {
            this.maxTokens = maxTokens
            samplerConfig = SamplerConfig(
                format.temperature, format.topP, format.topK, 0f, format.repeatPenalty, 0f, 0f, 42, null, null, null,
            )
        }
        val events = LinkedBlockingQueue<Event>()
        LlamaNative.nativeNpuSleepWait()
        val started = Timings.now()
        val job = generating.launch {
            var error: Throwable? = null
            try {
                llm.reset()
                llm.generateStreamFlow(prompt = prompt, config = config).collect { result ->
                    when (result) {
                        is LlmStreamResult.Token -> events.put(Event.Token(result.text, Timings.now()))
                        is LlmStreamResult.Error -> error = result.throwable
                        is LlmStreamResult.Completed -> {}
                    }
                }
            } catch (t: Throwable) {
                error = t
            }
            events.put(Event.End(error, Timings.now()))
        }

        val out = StringBuilder()
        var tokens = 0L
        var first: Long? = null
        var finished: Long? = null
        try {
            while (true) {
                val limit = if (out.isEmpty()) NpuPlan.firstTokenTimeout(bytes) else NpuPlan.nextTokenTimeout(bytes)
                when (val event = events.await(limit) ?: throw npu.hang("generating with $name")) {
                    is Event.Token -> {
                        if (first == null) first = event.arrived
                        tokens++
                        out.append(event.text)
                    }
                    is Event.End -> {
                        finished = event.finished
                        event.error?.let { throw NpuException("$name: ${it.message}", it) }
                        return out.toString()
                    }
                }
            }
        } catch (e: CancellationException) {
            // 讀者翻走了：叫停之後要等它真的結束，才能開始下一次
            withContext(NonCancellable) {
                generating.launch { llm.stopStream() }
                if (!awaitIdle(STOP_TIMEOUT_MS) { job.isCompleted }) npu.hang("stopping $name")
            }
            throw e
        } finally {
            val end = finished ?: Timings.now()
            lastStats = RequestStats(
                generatedTokens = tokens,
                firstTokenMs = first?.minus(started),
                generationMs = first?.let { end - it } ?: 0,
                requestMs = end - started,
                estimated = true,
            )
        }
    }

    private suspend fun LinkedBlockingQueue<Event>.await(limitMs: Long): Event? {
        var event: Event? = null
        awaitIdle(limitMs) {
            event = runInterruptible(Dispatchers.IO) { poll(SLICE_MS, TimeUnit.MILLISECONDS) }
            event != null
        }
        return event
    }

    /**
     * 反覆檢查 [done]，最多等 [limitMs]，回傳有沒有等到。App 在背景被系統凍結時時鐘照走，解凍後一次跳很多：
     * 每一小段最多只算一秒，才不會誤以為 NPU 沒有回應。
     */
    private suspend inline fun awaitIdle(limitMs: Long, done: () -> Boolean): Boolean {
        var idle = 0L
        while (idle < limitMs) {
            val started = System.nanoTime()
            if (done()) return true
            delay(1)
            idle += ((System.nanoTime() - started) / 1_000_000).coerceIn(0, 1_000)
        }
        return false
    }

    override fun close() {
        // 沒有回應時，卡住的執行緒還在用它，釋放會當掉
        if (!npu.isHung) llm.close()
    }

    companion object {
        private const val TAG = "MihonAI-NPU"
        private const val THREADS = 4
        private const val INIT_TIMEOUT_MS = 60_000L
        private const val STOP_TIMEOUT_MS = 8_000L
        private const val SLICE_MS = 250L
        private const val MEMORY_WAIT_MS = 8_000L
        private const val MEMORY_POLL_MS = 500L

        private val generating = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** 不能用時丟 [NpuException]。 */
        fun load(context: Context, npu: Npu, file: File, contextSize: Int, power: NpuPower): GenieXGenerator {
            val bytes = file.length()
            if (!NpuPlan.supportsFormat(file.name)) throw NpuException("Unsupported format: ${file.name}")
            // 剛卸掉上一份（換供電模式、換模型）時，記憶體要一下子才會還回來：等一等再說不夠
            val memory = ActivityManager.MemoryInfo()
            var waited = 0L
            while (true) {
                context.getSystemService<ActivityManager>()!!.getMemoryInfo(memory)
                if (NpuPlan.fits(bytes, memory.availMem)) break
                if (waited >= MEMORY_WAIT_MS) {
                    throw NpuException("Not enough free memory for the NPU: ${memory.availMem / 1_000_000} MB free")
                }
                Thread.sleep(MEMORY_POLL_MS)
                waited += MEMORY_POLL_MS
            }

            return npu.guarded("loading ${file.name}") {
                npu.run("GenieX init", INIT_TIMEOUT_MS) { initialize(context) }
                val config = ModelConfig(
                    nCtx = contextSize,
                    nThreads = THREADS,
                    nThreadsBatch = THREADS,
                    nBatch = 512,
                    nUBatch = NpuPlan.microBatch(bytes),
                    nSeqMax = 1,
                    nGpuLayers = 999,
                    power_mode = power.mode,
                )
                var error: NpuException? = null
                for (device in NpuPlan.devices(bytes)) {
                    try {
                        val started = System.nanoTime()
                        val llm = npu.run("loading ${file.name}", NpuPlan.loadTimeout(bytes)) {
                            runBlocking {
                                LlmWrapper.builder()
                                    .llmCreateInput(
                                        LlmCreateInput(
                                            file.path,
                                            null,
                                            config,
                                            GenieXSdk.PLUGIN_ID_LLAMA_CPP,
                                            device,
                                        ),
                                    )
                                    .build()
                                    .getOrThrow()
                            }
                        }
                        Log.i(TAG, "${file.name} on $device: ${(System.nanoTime() - started) / 1_000_000} ms")
                        return@guarded GenieXGenerator(npu, llm, file.name, bytes)
                    } catch (e: NpuException) {
                        Log.w(TAG, "Cannot load ${file.name} on $device", e)
                        if (npu.isHung) throw e
                        error = e
                    }
                }
                throw error!!
            }
        }

        private fun initialize(context: Context) {
            var failure: String? = null
            // 這一版的 init 是同步的：回來時已經呼叫過 callback，重複呼叫也沒有關係
            GenieXSdk.getInstance().init(
                context,
                object : GenieXSdk.InitCallback {
                    override fun onSuccess() = Unit

                    override fun onFailure(reason: String) {
                        failure = reason
                    }
                },
            )
            failure?.let { error(it) }
        }
    }
}
