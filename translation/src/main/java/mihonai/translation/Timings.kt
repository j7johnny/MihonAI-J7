package mihonai.translation

import android.os.SystemClock
import android.util.Log
import java.util.Locale
import kotlin.math.ceil

/**
 * 一頁各階段花的時間（毫秒）和模型用掉的 token。
 * [waitMs] 是讀者實際等的時間：這一頁在眼前、原圖已載入時算起，到譯圖交給閱讀器為止；
 * 提前翻好（[ahead]）或已有快取（[cached]）是 0，等到一半翻走是 [abandoned]。
 * [background] 是整話預先翻譯的頁，不算進閱讀的等待。NPU 拿不到提示的 token 數，產生的數量記在 [estimatedTokens]。
 */
data class PageTiming(
    val background: Boolean = false,
    var key: String = "-",
    var width: Int = 0,
    var height: Int = 0,
    var blocks: Int = 0,
    var lines: Int = 0,

    /** 查狀聲詞字典得到、沒有送翻譯模型的有幾塊（見 SoundEffects）；不算在 [lines] 裡。 */
    var sounds: Int = 0,
    var sourceChars: Int = 0,
    var decodeMs: Long = 0,
    var ocrMs: Long = 0,
    var bubbleMs: Long = 0,
    var llmWaitMs: Long = 0,
    var llmLoadMs: Long = 0,
    var llmMs: Long = 0,
    var backend: String = "-",
    /** NPU 的供電模式（見 NpuPower）；在 CPU 上翻的是「-」。 */
    var power: String = "-",
    var model: String = "-",
    var requests: Int = 0,
    var retries: Int = 0,
    var promptChars: Int = 0,
    var promptTokens: Long = 0,
    var reusedTokens: Long = 0,
    var generatedTokens: Long = 0,
    var estimatedTokens: Long = 0,
    var npuRequests: Int = 0,
    var npuRequestMs: Long = 0,
    var promptDecodeMs: Long = 0,
    var firstTokenMs: Long? = null,
    var generationMs: Long = 0,
    var renderMs: Long = 0,
    var encodeMs: Long = 0,
    var outputBytes: Int = 0,
    var repairMs: Long? = null,
    var patches: Int = 0,
    var waitMs: Long? = null,
    var ahead: Boolean = false,
    var cached: Boolean = false,
    var abandoned: Boolean = false,
    /** 開始翻這一頁之前，為了降溫休息了多久（見 HeatGovernor）。 */
    var restMs: Long = 0,
    /** 翻完這一頁時的電池溫度（攝氏）。 */
    var batteryC: Float? = null,
    var pipelineStart: Long? = null,
    var pipelineEnd: Long? = null,
) {
    internal fun line(): String =
        "key=$key size=${width}x$height blocks=$blocks lines=$lines sounds=$sounds sourceChars=$sourceChars " +
            "decodeMs=$decodeMs ocrMs=$ocrMs bubbleMs=$bubbleMs " +
            "llmWaitMs=$llmWaitMs llmLoadMs=$llmLoadMs llmMs=$llmMs " +
            "backend=$backend power=$power model=$model requests=$requests retries=$retries promptChars=$promptChars " +
            "promptTokens=${promptTokens.takeUnless { npuRequests > 0 && npuRequests == requests } ?: "-"} " +
            "reusedTokens=${reusedTokens.takeUnless { npuRequests > 0 && npuRequests == requests } ?: "-"} " +
            "generatedTokens=$generatedTokens estimatedTokens=$estimatedTokens npuRequests=$npuRequests " +
            "npuRequestMs=$npuRequestMs promptDecodeMs=$promptDecodeMs " +
            "firstTokenMs=${firstTokenMs ?: "-"} generationMs=$generationMs " +
            "tokensPerSec=${decimal(rate(generatedTokens + estimatedTokens, generationMs))} " +
            "renderMs=$renderMs encodeMs=$encodeMs outputBytes=$outputBytes " +
            "repairMs=${repairMs ?: "-"} patches=$patches " +
            "waitMs=${waitMs ?: "-"} ahead=$ahead cached=$cached abandoned=$abandoned background=$background " +
            "restMs=$restMs batteryC=${batteryC ?: "-"}"
}

/**
 * 速度紀錄：留著最近 [capacity] 頁，每頁在 logcat（MihonAI-T）印一行，設定頁可以複製整份報告。
 * 只記在記憶體裡，不存檔也不傳出去。手機上沒有量過就談不上變快，改速度之前先用這個量基準。
 */
class Timings(
    private val capacity: Int = 200,
    private val log: (String) -> Unit = { Log.i("MihonAI-T", it) },
) {
    init {
        require(capacity > 0)
    }

    private val records = ArrayDeque<Record>(capacity)
    private var epoch = 0L
    private var sessionStart: Long? = null
    private var firstPageMs: Long? = null
    private var seamReads = 0
    private var seamReadMs = 0L
    private var seamTranslations = 0
    private var seamTranslateMs = 0L

    inner class Record internal constructor(internal val epoch: Long, background: Boolean) {
        internal val page = PageTiming(background)
        internal var published = false
        internal var logged = false

        fun update(edit: PageTiming.() -> Unit) = synchronized(this@Timings) { page.edit() }

        // 先收進報告，交給閱讀器或修補結束時才印出，免得同一頁印好幾次。
        fun publish(logNow: Boolean = true) = synchronized(this@Timings) {
            if (epoch != this@Timings.epoch) return@synchronized
            if (!published) {
                published = true
                if (records.size == capacity) records.removeFirst()
                records.addLast(this)
            }
            if (logNow && !logged) {
                logged = true
                log(page.line())
            }
        }

        fun current(): Boolean = synchronized(this@Timings) { epoch == this@Timings.epoch }

        fun delivered(now: Long) = synchronized(this@Timings) {
            if (epoch == this@Timings.epoch && firstPageMs == null) {
                firstPageMs = sessionStart?.let { now - it }
            }
        }
    }

    @Synchronized
    fun record(background: Boolean = false): Record = Record(epoch, background)

    @Synchronized
    fun startReading(now: Long) {
        if (sessionStart == null) sessionStart = now
    }

    /**
     * 條漫的接縫多讀一次字（見 TranslationEngine.join）。不算進哪一頁，但做的時候後面的頁要等：
     * 這裡另外加總，才看得出那些等待是花在哪裡。
     */
    @Synchronized
    fun seamRead(ms: Long) {
        seamReads++
        seamReadMs += ms
    }

    /** 接縫上讀到被切開的字，多翻的那一次。 */
    @Synchronized
    fun seamTranslated(ms: Long) {
        seamTranslations++
        seamTranslateMs += ms
    }

    @Synchronized
    fun clear() {
        records.clear()
        epoch++
        sessionStart = null
        firstPageMs = null
        seamReads = 0
        seamReadMs = 0
        seamTranslations = 0
        seamTranslateMs = 0
    }

    @Synchronized
    fun snapshot(): List<PageTiming> = records.map { it.page.copy() }

    @Synchronized
    fun summary(): Summary = summarize(snapshot(), firstPageMs)

    @Synchronized
    fun report(device: String): String = buildString {
        appendLine(device)
        appendLine(summary().text())
        appendLine(
            "seamReads=$seamReads seamReadMs=$seamReadMs " +
                "seamTranslations=$seamTranslations seamTranslateMs=$seamTranslateMs",
        )
        records.forEach { appendLine(it.page.line()) }
    }

    data class Summary(
        val pages: Int,
        val zeroWait: Int,
        val abandoned: Int,
        val medianMs: Double?,
        val p90Ms: Long?,
        val firstPageMs: Long?,
        val details: String,
    ) {
        val zeroWaitShare: Double get() = if (pages == 0) 0.0 else zeroWait.toDouble() / pages

        fun text(): String =
            "readingPages=$pages zeroWait=$zeroWait zeroWaitShare=${decimal(zeroWaitShare)} " +
                "abandoned=$abandoned medianWaitMs=${medianMs?.let(::decimal) ?: "-"} p90WaitMs=${p90Ms ?: "-"} " +
                "firstPageMs=${firstPageMs ?: "-"} $details"
    }

    companion object {
        fun now(): Long = SystemClock.elapsedRealtime()

        internal fun summarize(records: List<PageTiming>, firstPageMs: Long?): Summary {
            val reading = records.filter { !it.background && (it.waitMs != null || it.abandoned) }
            val waited = reading.mapNotNull { it.waitMs }.filter { it > 0 }.sorted()
            val middle = waited.size / 2
            val median = if (waited.isEmpty()) null else (waited[middle].toDouble() + waited[(waited.size - 1) / 2]) / 2
            val p90 = if (waited.isEmpty()) null else waited[ceil(waited.size * 0.9).toInt() - 1]
            val pipeline = records.filter { !it.background && it.pipelineEnd != null && it.pipelineStart != null }
            // 頁與頁會一起跑，不能把各頁花的時間加起來當分母。
            val span = (pipeline.maxOfOrNull { it.pipelineEnd!! } ?: 0) -
                (pipeline.minOfOrNull { it.pipelineStart!! } ?: 0)
            val requests = pipeline.sumOf { it.requests }.toLong()
            val retryRate = if (requests == 0L) 0.0 else pipeline.sumOf { it.retries }.toDouble() / requests
            val generated = pipeline.sumOf { it.generatedTokens + it.estimatedTokens }
            val generationMs = pipeline.sumOf { it.generationMs }
            fun mean(value: (PageTiming) -> Long) =
                decimal(if (pipeline.isEmpty()) 0.0 else pipeline.sumOf(value).toDouble() / pipeline.size)
            val cpuOnly = pipeline.filter { it.requests > 0 && it.npuRequests == 0 }
            fun cpuMean(value: (PageTiming) -> Long) =
                if (cpuOnly.isEmpty()) "-" else decimal(cpuOnly.sumOf(value).toDouble() / cpuOnly.size)
            val repairs = pipeline.mapNotNull { it.repairMs }
            val details = "pipelinePages=${pipeline.size} meanDecodeMs=${mean { it.decodeMs }} " +
                "meanOcrMs=${mean { it.ocrMs }} meanBubbleMs=${mean { it.bubbleMs }} " +
                "meanLlmWaitMs=${mean { it.llmWaitMs }} meanLlmLoadMs=${mean { it.llmLoadMs }} " +
                "meanLlmMs=${mean { it.llmMs }} " +
                "meanRenderMs=${mean { it.renderMs }} meanEncodeMs=${mean { it.encodeMs }} " +
                "meanRepairMs=${if (repairs.isEmpty()) "-" else decimal(repairs.average())} " +
                "meanPromptTokens=${cpuMean { it.promptTokens }} " +
                "meanGeneratedTokens=${cpuMean { it.generatedTokens }} " +
                "meanEstimatedTokens=${mean { it.estimatedTokens }} npuRequests=${pipeline.sumOf { it.npuRequests }} " +
                "tokensPerSec=${decimal(rate(generated, generationMs))} retryRate=${decimal(retryRate)} " +
                "pagesPerMinute=${decimal(rate(pipeline.size.toLong(), span) * 60)}"
            return Summary(
                reading.size,
                reading.count { it.waitMs == 0L },
                reading.count { it.abandoned },
                median,
                p90,
                firstPageMs,
                details,
            )
        }
    }
}

private fun rate(count: Long, ms: Long) = if (ms > 0) count * 1000.0 / ms else 0.0

private fun decimal(value: Double) = String.format(Locale.ROOT, "%.2f", value)
