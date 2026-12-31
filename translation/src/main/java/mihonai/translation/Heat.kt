package mihonai.translation

// 這個檔案不依賴 Android，可以直接在電腦上做單元測試。
// 做法和數字來自翻譯飯糰（rice-ball-translator）的影片轉字幕，在 ROG Phone 9 上量過。

/**
 * 各個電池溫度的界線（攝氏）。目標是電池不超過 43°C：停下來之前手上那一頁還要做完，
 * 停了之後熱也還會再傳到電池一下子，所以提早停。
 */
data class HeatLimits(
    /** 開始放慢：約四分之一的時間在休息。 */
    val slow: Float,
    /** 做一半休息一半。 */
    val half: Float,
    /** 完全停下來。 */
    val stop: Float,
    /** 停下來之後，降到這個溫度才繼續。 */
    val resume: Float,
) {
    companion object {
        /** 整話翻譯：在背景連續跑很久，沒有人在等，早一點放慢。 */
        val BACKGROUND = HeatLimits(slow = 37f, half = 40f, stop = 41.5f, resume = 39f)

        /** 閱讀時先翻後面幾頁：讀的人會比較快追上來，晚一點才放慢。眼前那一頁不受限制。 */
        val READING = HeatLimits(slow = 40f, half = 41f, stop = 42f, resume = 40.5f)
    }
}

/** 手機有多熱，要休息多少。 */
enum class HeatLevel(
    /** 每工作 1 毫秒要休息幾毫秒。 */
    val rest: Float,
) {
    COOL(0f),

    /** 開始變熱：約四分之一的時間在休息。 */
    WARM(0.35f),

    /** 熱：一半的時間在休息。 */
    HOT(1f),

    /** 太熱：完全停下來，降溫後自動繼續。 */
    STOP(0f),
}

/** 一次溫度讀數。讀不到的是 null。 */
data class HeatReading(
    /** 電池溫度（攝氏）。 */
    val batteryC: Float?,
    /** 系統的溫度狀態（PowerManager.THERMAL_STATUS_*，0 = 正常，3 = 嚴重）。 */
    val status: Int = 0,
    /** 系統估計的發熱程度，1 = 即將嚴重降速。 */
    val headroom: Float? = null,
)

/**
 * 溫度換成等級。實測過：CPU 滿載 3 分鐘電池就到 42°C，NPU 滿載 10 分鐘到 52.5°C，
 * 而系統的「嚴重」狀態來得很晚，所以主要看電池溫度，早一點就開始放慢。
 */
object HeatRule {
    /** 降回上一級要多低 1 度，免得在交界忽快忽慢。 */
    private const val MARGIN_C = 1f

    fun level(reading: HeatReading, previous: HeatLevel, limits: HeatLimits): HeatLevel {
        fun at(limit: Float, level: HeatLevel): Boolean {
            val celsius = reading.batteryC ?: return false
            return celsius >= if (previous >= level) limit - MARGIN_C else limit
        }
        val head = reading.headroom ?: 0f
        if (previous == HeatLevel.STOP && !cooled(reading, limits)) return HeatLevel.STOP
        return when {
            reading.status >= 3 || head >= 1.1f || (reading.batteryC ?: 0f) >= limits.stop -> HeatLevel.STOP
            reading.status >= 2 || head >= 0.95f || at(limits.half, HeatLevel.HOT) -> HeatLevel.HOT
            reading.status >= 1 || head >= 0.85f || at(limits.slow, HeatLevel.WARM) -> HeatLevel.WARM
            else -> HeatLevel.COOL
        }
    }

    /** 讀不到電池溫度就不算降溫了：不能沒有根據就繼續。等太久的話由 [HeatGovernor] 放行。 */
    private fun cooled(reading: HeatReading, limits: HeatLimits): Boolean {
        val celsius = reading.batteryC ?: return false
        return reading.status < 2 && (reading.headroom ?: 0f) < 0.95f && celsius <= limits.resume
    }
}

/** 現在的溫度狀況。 */
data class HeatState(val level: HeatLevel, val batteryC: Float?)

/**
 * 邊工作邊控制溫度：每做完一頁呼叫 [worked]，做下一頁之前呼叫 [rest]。手機越熱休息越久，太熱就在裡面停到降溫。
 * 休息可以取消（讀者翻到還沒翻的頁時要馬上去翻）：沒休息完的留到下一次。
 * 同一個只給一條工作線用。
 */
class HeatGovernor(
    private val limits: HeatLimits,
    private val read: () -> HeatReading,
    private val now: () -> Long,
    private val sleep: suspend (Long) -> Unit,
) {
    @Volatile
    var state = HeatState(HeatLevel.COOL, null)
        private set

    private var reading = HeatReading(null)
    private var readAt = Long.MIN_VALUE / 2

    /** 從什麼時候開始停的；沒有停著是 null。休息被取消再進來也接著算。 */
    private var stoppedAt: Long? = null
    private var owedMs = 0f

    /** 剛做完 [workMs] 毫秒的工作：照現在多熱記下該休息多久。 */
    @Synchronized
    fun worked(workMs: Long) {
        val level = check().level
        owedMs = if (level == HeatLevel.COOL) 0f else owedMs + workMs.coerceIn(0, MAX_WORK_MS) * level.rest
    }

    /**
     * 把欠的休息休完；太熱的話停到降溫。[onStop]：整個停下來時，每隔一陣子呼叫（顯示正在降溫）。
     * @return 這次休息了多久
     */
    suspend fun rest(onStop: () -> Unit = {}): Long {
        val started = now()
        var current = check()
        while (current.level == HeatLevel.STOP) {
            // 天氣熱或邊充電時，電池可能一直降不到 [HeatLimits.resume]：停夠久而且已經不燙了，就用一半的速度繼續。
            // 睡之前就看：等待一再被取消的話，睡不完一次也要放行
            current = giveUpWaiting(current)
            if (current.level != HeatLevel.STOP) break
            onStop()
            pause(STOP_WAIT_MS)
            current = check()
        }
        val rest = synchronized(this) {
            if (current.level == HeatLevel.COOL) owedMs = 0f
            owedMs.toLong()
        }
        if (rest >= MIN_REST_MS) pause(rest)
        return now() - started
    }

    /** 停下來等降溫的時間也算休息過了；被取消的話，沒休息完的留著。 */
    private suspend fun pause(ms: Long) {
        val began = now()
        try {
            sleep(ms)
        } finally {
            synchronized(this) { owedMs = (owedMs - (now() - began)).coerceAtLeast(0f) }
        }
    }

    /** 現在太熱、要停下來（[rest] 會在裡面等到降溫）。等了很久才要開始工作時，開始之前再看一次。 */
    fun isStopped(): Boolean = check().level == HeatLevel.STOP

    @Synchronized
    private fun check(): HeatState {
        val time = now()
        val every = if (state.level == HeatLevel.STOP) STOP_WAIT_MS / 2 else READ_EVERY_MS
        if (time - readAt < every) return state
        // 很久沒量了（上次是昨天翻的）：當時多熱和現在沒有關係
        val stale = time - readAt > STALE_MS
        val previous = if (stale) HeatLevel.COOL else state.level
        if (stale) stoppedAt = null
        readAt = time
        reading = read()
        return publish(HeatState(HeatRule.level(reading, previous, limits), reading.batteryC), time)
    }

    /** 用 [check] 剛讀到的那一次：馬上再問一次，系統可能不給發熱指數。 */
    @Synchronized
    private fun giveUpWaiting(stopped: HeatState): HeatState {
        val time = now()
        if (time - (stoppedAt ?: time) < STOP_MAX_MS) return stopped
        val headroom = reading.headroom ?: 0f
        val stillTooHot = reading.status >= 3 || headroom >= 1.1f || (reading.batteryC ?: 0f) >= limits.stop - 1f
        return if (stillTooHot) stopped else publish(HeatState(HeatLevel.HOT, reading.batteryC), time)
    }

    private fun publish(next: HeatState, time: Long): HeatState {
        stoppedAt = if (next.level == HeatLevel.STOP) stoppedAt ?: time else null
        state = next
        return next
    }

    companion object {
        const val READ_EVERY_MS = 10_000L
        const val STOP_WAIT_MS = 20_000L
        const val STOP_MAX_MS = 10 * 60_000L
        const val STALE_MS = 5 * 60_000L

        /** 欠的休息累積到這麼久才休息一次（太零碎的休息，晶片來不及降下來）。 */
        const val MIN_REST_MS = 2_000f

        /** 一頁最多算這麼久（例如第一次載入很大的模型）。 */
        private const val MAX_WORK_MS = 60_000L
    }
}
