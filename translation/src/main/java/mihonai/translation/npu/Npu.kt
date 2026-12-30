package mihonai.translation.npu

import android.content.Context
import android.os.Build
import android.system.ErrnoException
import android.system.Os
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** NPU 不能用或中途出錯；呼叫端改用 CPU。 */
class NpuException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** NPU 沒有回應，而且記憶體不夠再用 CPU 載入一份：要重新開啟 App。 */
class NpuStuckException : IllegalStateException("NPU stuck")

sealed interface NpuState {
    /** 不是支援的 Snapdragon。 */
    data object Unsupported : NpuState
    data object Idle : NpuState

    /** 目前有哪些東西在 NPU 上執行。 */
    data class Active(val parts: Set<String>) : NpuState

    /** 這次開 App 期間不再使用。 */
    data class Failed(val reason: String) : NpuState
}

/**
 * NPU（Snapdragon 的 Hexagon）這次開 App 期間能不能用。
 *
 * NPU 只是比較快的替身，任何問題都要能退回 CPU：
 *  - 執行環境等 NPU 回覆時沒有逾時，所以都放在另一條執行緒，太久沒回應就放棄（[hang]）。
 *  - NPU 的驅動程式可能讓整個 App 直接被關掉，接不到例外：容易出事的步驟先留下記號（[guarded]），
 *    下次開啟時看到記號還在，那一次就只用 CPU，不會一打開就又閃退。
 */
class Npu internal constructor(supported: Boolean, private val marker: File) {

    constructor(context: Context) : this(isSupported(context), File(context.filesDir, "npu-busy")) {
        if (state.value == NpuState.Unsupported) return
        try {
            val directory = context.applicationInfo.nativeLibraryDir
            // NPU 那一端的程式也放在 App 裡，要告訴驅動程式去哪裡找
            Os.setenv("ADSP_LIBRARY_PATH", "$directory;/vendor/lib/rfsa/adsp;/vendor/dsp/cdsp;/dsp", true)
            Os.setenv("GGML_HEXAGON_OPPOLL", "0", true)
            Os.setenv("GGML_HEXAGON_DEVICES", "${NpuPlan.MAX_SESSIONS}", true)
        } catch (e: ErrnoException) {
            fail(e.toString())
        }
    }

    private val _state = MutableStateFlow(if (supported) NpuState.Idle else NpuState.Unsupported)
    val state: StateFlow<NpuState> = _state.asStateFlow()

    private val _problem = MutableStateFlow<String?>(null)

    /** 最近一次有哪個部分不能放上 NPU、改用了 CPU，以及原因（原始訊息，顯示在設定頁方便查問題）。 */
    val problem: StateFlow<String?> = _problem.asStateFlow()

    /** 沒有回應過：卡住的執行緒還在用那些模型，不能釋放。 */
    @Volatile
    var isHung = false
        private set

    /** 卡住時 NPU 相關的系統紀錄，讓使用者複製回報。 */
    @Volatile
    var log: String = ""
        private set

    /** 處理器的型號，診斷用。 */
    val chip: String get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else Build.HARDWARE

    private var owner: User? = null

    /**
     * 翻譯（GenieX）和文字辨識（QNN）在 NPU 上會放進同一個 32 位元的工作區，卻不知道對方佔了多少：
     * 先載入文字辨識、再載入 2.8 GB 的翻譯模型，在手機上會等不到回應。所以先用到的那個獨佔，直到重新開啟 App。
     */
    @Synchronized
    internal fun claim(user: User): Boolean {
        if (owner == null) owner = user
        return owner == user
    }

    internal enum class User { TRANSLATION, OCR }

    val isUsable: Boolean get() = when (state.value) {
        NpuState.Unsupported, is NpuState.Failed -> false
        else -> true
    }

    private val runner = Executors.newCachedThreadPool { Thread(it, "mihonai-npu").apply { isDaemon = true } }

    init {
        if (supported && marker.exists()) {
            val step = marker.readText()
            marker.delete()
            fail("closed during: $step")
        }
    }

    internal fun active(part: String) = _state.update {
        when (it) {
            NpuState.Idle -> NpuState.Active(setOf(part))
            is NpuState.Active -> NpuState.Active(it.parts + part)
            else -> it
        }
    }

    internal fun inactive(part: String) = _state.update {
        if (it is NpuState.Active) (it.parts - part).ifEmpty { null }?.let(NpuState::Active) ?: NpuState.Idle else it
    }

    internal fun report(problem: String) {
        _problem.value = problem
    }

    internal fun fail(reason: String) {
        _state.value = NpuState.Failed(reason)
    }

    internal fun hang(step: String): NpuException {
        isHung = true
        log = readLog()
        fail("no response: $step")
        return NpuException("NPU did not respond: $step")
    }

    /** 執行 [block]，最多等 [timeoutMs]。任何失敗都是 [NpuException]。 */
    internal fun <T> run(step: String, timeoutMs: Long, block: () -> T): T {
        if (!isUsable) throw NpuException("NPU unavailable")
        val result = runner.submit(block)
        return try {
            result.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: ExecutionException) {
            throw NpuException("$step: ${e.cause?.message}", e.cause)
        } catch (_: TimeoutException) {
            throw hang(step)
        }
    }

    internal inline fun <T> guarded(step: String, block: () -> T): T {
        mark(step)
        try {
            return block()
        } finally {
            unmark()
        }
    }

    internal fun mark(step: String) = marker.writeText(step)

    internal fun unmark() {
        marker.delete()
    }

    private companion object {
        private val LOG_TAGS =
            Regex("ggml|geniex|llama|dspqueue|fastrpc|adsprpc|cdsp|qnn|MihonAI", RegexOption.IGNORE_CASE)
        private const val LOG_LINES = 80

        /** App 只讀得到自己的紀錄。 */
        fun readLog(): String = try {
            val process = ProcessBuilder("logcat", "-d", "-v", "time", "-t", "2000").redirectErrorStream(true).start()
            process.inputStream.bufferedReader().useLines { lines ->
                // 等不到回應時同一行會一直重複，只留第一次出現的
                lines.filter(LOG_TAGS::containsMatchIn).distinctBy { it.drop(TIMESTAMP) }.toList()
            }.takeLast(LOG_LINES).joinToString("\n")
        } catch (e: IOException) {
            e.toString()
        }

        /** 「月-日 時:分:秒.毫秒」的長度。 */
        private const val TIMESTAMP = 18

        fun isSupported(context: Context): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a" &&
                Build.SOC_MANUFACTURER in setOf("QTI", "Qualcomm") &&
                File(context.applicationInfo.nativeLibraryDir, "libgeniex.so").exists()
    }
}
