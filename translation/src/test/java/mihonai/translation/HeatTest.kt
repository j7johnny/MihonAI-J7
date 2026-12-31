package mihonai.translation

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import mihonai.translation.npu.NpuPower
import org.junit.jupiter.api.Test

class HeatTest {

    private val limits = HeatLimits.BACKGROUND

    @Test
    fun `battery temperature decides the level and it takes a cooler battery to go back`() {
        fun level(celsius: Float, previous: HeatLevel) = HeatRule.level(HeatReading(celsius), previous, limits)
        level(36.9f, HeatLevel.COOL) shouldBe HeatLevel.COOL
        level(37f, HeatLevel.COOL) shouldBe HeatLevel.WARM
        // 降回上一級要多低 1 度
        level(36.5f, HeatLevel.WARM) shouldBe HeatLevel.WARM
        level(35.9f, HeatLevel.WARM) shouldBe HeatLevel.COOL
        level(40f, HeatLevel.WARM) shouldBe HeatLevel.HOT
        level(41.5f, HeatLevel.HOT) shouldBe HeatLevel.STOP
        // 停下來之後要降到 resume 才繼續
        level(39.5f, HeatLevel.STOP) shouldBe HeatLevel.STOP
        level(39f, HeatLevel.STOP) shouldBe HeatLevel.HOT
    }

    @Test
    fun `the system saying it is hot counts even when the battery is cool or unreadable`() {
        HeatRule.level(HeatReading(30f, status = 3), HeatLevel.COOL, limits) shouldBe HeatLevel.STOP
        HeatRule.level(HeatReading(null, status = 1), HeatLevel.COOL, limits) shouldBe HeatLevel.WARM
        HeatRule.level(HeatReading(null, headroom = 0.96f), HeatLevel.COOL, limits) shouldBe HeatLevel.HOT
        HeatRule.level(HeatReading(null), HeatLevel.COOL, limits) shouldBe HeatLevel.COOL
        // 停著的時候讀不到溫度：沒有根據就不繼續
        HeatRule.level(HeatReading(null), HeatLevel.STOP, limits) shouldBe HeatLevel.STOP
    }

    /** 假的手機：睡多久，時間就過多久。[onSleep] 在每次睡完之後呼叫，可以改溫度，或丟例外當作被取消。 */
    private class Phone(var celsius: Float, var onSleep: Phone.() -> Unit = {}) {
        var time = 0L
        val slept = ArrayList<Long>()
        val governor = HeatGovernor(HeatLimits.BACKGROUND, { HeatReading(celsius) }, { time }) {
            slept += it
            time += it
            onSleep()
        }
    }

    @Test
    fun `a cool phone never rests and a warm one rests in proportion to the work`() {
        runBlocking {
            val cool = Phone(30f)
            cool.governor.worked(10_000)
            cool.governor.rest() shouldBe 0L
            cool.slept shouldBe emptyList()

            val warm = Phone(38f)
            // 欠的休息不到兩秒先不休息，累積夠了一次休息
            warm.governor.worked(3_000)
            warm.governor.rest() shouldBe 0L
            warm.governor.worked(3_000)
            warm.governor.rest() shouldBe 2_100L
            // 休息過了就不欠
            warm.governor.rest() shouldBe 0L
            // 很久的一頁（載入模型）最多算 60 秒
            warm.governor.worked(90_000)
            warm.governor.rest() shouldBe 21_000L

            val hot = Phone(40.5f)
            hot.governor.worked(5_000)
            hot.governor.rest() shouldBe 5_000L
        }
    }

    @Test
    fun `a rest that is cancelled leaves the unpaid part for next time`() {
        runBlocking {
            val phone = Phone(38f)
            phone.governor.worked(20_000)
            // 該休息 7 秒，休息到第 3 秒被取消
            phone.onSleep = {
                time -= 4_000
                throw CancellationException()
            }
            shouldThrow<CancellationException> { phone.governor.rest() }
            phone.onSleep = {}
            phone.governor.rest() shouldBe 4_000L
        }
    }

    @Test
    fun `a phone that is too hot waits until it has cooled down`() {
        runBlocking {
            // 每等一次降半度：42 → 39 要等六次
            val phone = Phone(42f) { celsius -= 0.5f }
            var stops = 0
            phone.governor.worked(5_000)
            phone.governor.rest { stops++ } shouldBe 6 * HeatGovernor.STOP_WAIT_MS
            stops shouldBe 6
            phone.governor.state.level shouldBe HeatLevel.HOT
        }
    }

    @Test
    fun `a phone that cannot cool down goes on at half speed after ten minutes`() {
        runBlocking {
            // 邊充電：一直停在 40°C，降不到 39°C，但也不燙
            val phone = Phone(42f) { celsius = 40f }
            phone.governor.rest() shouldBe HeatGovernor.STOP_MAX_MS
            phone.governor.state.level shouldBe HeatLevel.HOT
        }
    }

    @Test
    fun `it keeps waiting past ten minutes while the phone is still too hot`() {
        runBlocking {
            // 一直是 41°C（停下來的溫度只差半度），十五分鐘後才降下來
            val phone = Phone(42f) { celsius = if (time >= 15 * 60_000L) 38f else 41f }
            phone.governor.rest() shouldBe 15 * 60_000L
            phone.governor.state.level shouldBe HeatLevel.WARM
        }
    }

    @Test
    fun `the ten minutes keep counting when the wait is cancelled and started again`() {
        runBlocking {
            // 讀者每翻一頁就取消一次休息：停了多久不能重新算
            val phone = Phone(42f) {
                celsius = 40f
                if (time == 5 * 60_000L) throw CancellationException()
            }
            shouldThrow<CancellationException> { phone.governor.rest() }
            phone.governor.rest() shouldBe 5 * 60_000L
            phone.governor.state.level shouldBe HeatLevel.HOT
        }
    }

    @Test
    fun `waits that never finish still end after ten minutes`() {
        runBlocking {
            // 讀者每 15 秒翻一頁，每次都取消休息到一半的等待
            val phone = Phone(42f) {
                celsius = 40f
                time -= 5_000
                throw CancellationException()
            }
            var cancelled = 0
            while (phone.time < HeatGovernor.STOP_MAX_MS) {
                shouldThrow<CancellationException> { phone.governor.rest() }
                cancelled++
            }
            cancelled shouldBe 40
            phone.governor.rest() shouldBe 0L
            phone.governor.state.level shouldBe HeatLevel.HOT
        }
    }

    @Test
    fun `waiting for the phone to cool counts as rest`() {
        runBlocking {
            // 欠 20 秒的休息，接著太熱停了 20 秒就降溫：不用再休息一次
            val phone = Phone(40.5f)
            phone.governor.worked(20_000)
            phone.celsius = 42f
            phone.time += HeatGovernor.READ_EVERY_MS
            phone.onSleep = { celsius = 39f }
            phone.governor.rest() shouldBe HeatGovernor.STOP_WAIT_MS
            phone.slept shouldBe listOf(HeatGovernor.STOP_WAIT_MS)
        }
    }

    @Test
    fun `how hot it was hours ago does not matter`() {
        runBlocking {
            val phone = Phone(42f) { throw CancellationException() }
            shouldThrow<CancellationException> { phone.governor.rest() }
            phone.governor.state.level shouldBe HeatLevel.STOP
            // 隔天 39.5°C：還沒降到繼續的 39°C，但那是昨天的事
            phone.time += 3_600_000
            phone.celsius = 39.5f
            phone.onSleep = {}
            phone.governor.worked(1_000)
            phone.governor.state.level shouldBe HeatLevel.WARM
        }
    }

    @Test
    fun `automatic npu power follows the battery and big models stay balanced`() {
        NpuPower.auto(30f, big = false) shouldBe NpuPower.HIGH
        NpuPower.auto(38f, big = false) shouldBe NpuPower.BALANCED
        NpuPower.auto(40f, big = false) shouldBe NpuPower.SAVER
        NpuPower.auto(null, big = false) shouldBe NpuPower.HIGH
        NpuPower.auto(30f, big = true) shouldBe NpuPower.BALANCED
        NpuPower.auto(45f, big = true) shouldBe NpuPower.BALANCED
        NpuPower.of("power_saver") shouldBe NpuPower.SAVER
        NpuPower.of(null) shouldBe null
    }

    @Test
    fun `a loaded model is only reloaded for a chosen mode or to save power while nobody waits`() {
        fun reloads(loaded: NpuPower, wanted: NpuPower, chosen: Boolean = false, patient: Boolean = false) =
            NpuPower.reloads(loaded, wanted, chosen) { patient }
        reloads(NpuPower.HIGH, NpuPower.HIGH, chosen = true, patient = true) shouldBe false
        // 自己選的照做
        reloads(NpuPower.SAVER, NpuPower.FULL, chosen = true) shouldBe true
        // 自動：讀者在等的那一頁不換
        reloads(NpuPower.HIGH, NpuPower.SAVER) shouldBe false
        reloads(NpuPower.HIGH, NpuPower.SAVER, patient = true) shouldBe true
        // 降溫了也不特地換回快的
        reloads(NpuPower.SAVER, NpuPower.HIGH, patient = true) shouldBe false
    }
}
