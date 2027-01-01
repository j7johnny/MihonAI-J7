package mihonai.translation

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import mihonai.translation.npu.NpuPower
import org.junit.jupiter.api.Test

class HeatTest {

    private val limits = HeatSettings.STANDARD.background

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
    fun `a low battery only stops chapter translation while the phone is not charging`() {
        batteryTooLow(level = 19, charging = false, minimum = 20) shouldBe true
        batteryTooLow(level = 20, charging = false, minimum = 20) shouldBe false
        // 插著電：電量只會往上，不用停
        batteryTooLow(level = 5, charging = true, minimum = 20) shouldBe false
        // 0 是不看電量
        batteryTooLow(level = 1, charging = false, minimum = 0) shouldBe false
        // 讀不到電量就沒有根據停；讀不到有沒有插電當成沒插
        batteryTooLow(level = null, charging = false, minimum = 20) shouldBe false
        batteryTooLow(level = 19, charging = null, minimum = 20) shouldBe true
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
        var settings = HeatSettings.STANDARD
        val governor = HeatGovernor({ settings.background }, { HeatReading(celsius) }, { time }) {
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
    fun `raising the limits lets a stopped job go on at once`() {
        runBlocking {
            val phone = Phone(42f)
            // 停著的時候把設定放寬：不用等下一次量溫度，也不用降到原本的 39°C
            phone.onSleep = { settings = HeatSettings.RELAXED }
            phone.governor.rest() shouldBe HeatGovernor.STOP_WAIT_MS
            phone.governor.state.level shouldBe HeatLevel.HOT
        }
    }

    @Test
    fun `changing another limit does not let a stopped job go on early`() {
        runBlocking {
            // 42°C 停下來，降到 40.5°C（還沒到繼續的 39°C）時只改了「開始放慢」
            val phone = Phone(42f)
            phone.onSleep = {
                celsius = 40.5f
                settings = HeatSettings.STANDARD.with(HeatSettings.Item.SLOW, 36.5f)
                if (time == 3 * HeatGovernor.STOP_WAIT_MS) throw CancellationException()
            }
            shouldThrow<CancellationException> { phone.governor.rest() }
            phone.governor.state.level shouldBe HeatLevel.STOP
            // 把「降到幾度繼續」從 39°C 調高到 40°C，電池也降到 40°C：照新的溫度放行，不用等下一次量
            phone.onSleep = {}
            phone.celsius = 40f
            phone.settings = phone.settings.with(HeatSettings.Item.RESUME, 40f)
            phone.governor.rest() shouldBe 0L
            phone.governor.state.level shouldBe HeatLevel.HOT
        }
    }

    @Test
    fun `the standard settings are the limits measured on the phone`() {
        HeatSettings.STANDARD.background shouldBe HeatLimits(slow = 37f, half = 40f, stop = 41.5f, resume = 39f)
        HeatSettings.STANDARD.reading shouldBe HeatLimits(slow = 40f, half = 41f, stop = 42f, resume = 40.5f)
        HeatSettings.RELAXED.background shouldBe HeatLimits(slow = 39f, half = 42f, stop = 43.5f, resume = 41f)
    }

    @Test
    fun `changing one temperature keeps the others in order and in range`() {
        val standard = HeatSettings.STANDARD
        // 半度一格
        standard.with(HeatSettings.Item.SLOW, 36.26f).slow shouldBe 36.5f
        // 放慢調到比「更慢」還高：後面的一起往上推
        standard.with(HeatSettings.Item.SLOW, 42f).let { listOf(it.slow, it.half, it.stop) } shouldBe
            listOf(42f, 43f, 44f)
        // 停下來的溫度調低：前面的和「降到幾度繼續」一起往下
        standard.with(HeatSettings.Item.STOP, 38f).let { listOf(it.slow, it.half, it.stop, it.resume) } shouldBe
            listOf(36f, 37f, 38f, 36.5f)
        // 不管怎麼調都不超過 45°C
        standard.with(HeatSettings.Item.STOP, 60f).stop shouldBe HeatSettings.MAX_C
        standard.with(HeatSettings.Item.RESUME, 60f).let { it.resume to it.stop } shouldBe (43.5f to 45f)
        standard.with(HeatSettings.Item.READ_SLOW, 44f).let { it.readSlow to it.readStop } shouldBe (44f to 45f)
        standard.with(HeatSettings.Item.READ_STOP, 39f).let { it.readSlow to it.readStop } shouldBe (38f to 39f)
        standard.with(HeatSettings.Item.BALANCED_AT, 41f).let { it.balancedAt to it.saverAt } shouldBe (41f to 42f)
        standard.with(HeatSettings.Item.SAVER_AT, 36f).let { it.balancedAt to it.saverAt } shouldBe (35f to 36f)
    }

    @Test
    fun `saved settings come back the same and broken ones are repaired`() {
        val custom = HeatSettings.STANDARD.with(HeatSettings.Item.STOP, 43f).with(HeatSettings.Item.SAVER_AT, 44.5f)
        HeatSettings.decode(custom.encode()) shouldBe custom
        HeatSettings.decode(null) shouldBe null
        HeatSettings.decode("37,40") shouldBe null
        HeatSettings.decode("a,b,c,d,e,f,g,h") shouldBe null
        HeatSettings.decode("37,40,Infinity,39,40,42,38,40") shouldBe null
        HeatSettings.decode("37,40,NaN,39,40,42,38,40") shouldBe null
        // 順序顛倒、超出範圍的：往安全的那邊修
        val broken = HeatSettings.decode("50,30,99,99,60,10,90,20")!!
        (broken.slow < broken.half && broken.half < broken.stop) shouldBe true
        (broken.stop <= HeatSettings.MAX_C && broken.resume <= broken.stop - 1.5f) shouldBe true
        (broken.readSlow < broken.readStop && broken.balancedAt < broken.saverAt) shouldBe true
    }

    @Test
    fun `automatic npu power follows the battery and big models stay balanced`() {
        fun auto(celsius: Float?, big: Boolean = false) = NpuPower.auto(celsius, big, balancedAt = 38f, saverAt = 40f)
        auto(30f) shouldBe NpuPower.HIGH
        auto(38f) shouldBe NpuPower.BALANCED
        auto(40f) shouldBe NpuPower.SAVER
        auto(null) shouldBe NpuPower.HIGH
        auto(30f, big = true) shouldBe NpuPower.BALANCED
        auto(45f, big = true) shouldBe NpuPower.BALANCED
        // 界線可以自己調
        NpuPower.auto(38f, big = false, balancedAt = 40f, saverAt = 42f) shouldBe NpuPower.HIGH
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
