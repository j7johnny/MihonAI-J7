package mihonai.translation

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class TimingsTest {

    @Test
    fun `ring keeps recent pages and updates a page without adding a duplicate`() {
        val logged = mutableListOf<String>()
        val timings = Timings(capacity = 2, log = { logged += it })
        val first = timings.record()
        first.publish()
        val second = timings.record()
        second.update { key = "second" }
        second.publish(logNow = false)
        timings.record().publish()
        second.update { repairMs = 12 }
        second.publish()
        second.publish()

        timings.snapshot().map { it.key } shouldBe listOf("second", "-")
        timings.snapshot().first().repairMs shouldBe 12L
        logged.size shouldBe 3

        timings.clear()
        second.publish()
        timings.snapshot() shouldBe emptyList()
    }

    @Test
    fun `wait summary excludes background and unviewed pages`() {
        val summary = Timings.summarize(
            listOf(
                PageTiming(waitMs = 0, cached = true),
                PageTiming(waitMs = 0, ahead = true),
                PageTiming(waitMs = 10),
                PageTiming(waitMs = 20),
                PageTiming(waitMs = 30),
                PageTiming(waitMs = 100),
                PageTiming(abandoned = true),
                PageTiming(background = true, waitMs = 900),
                PageTiming(),
            ),
            firstPageMs = 120,
        )
        summary.pages shouldBe 7
        summary.zeroWait shouldBe 2
        summary.zeroWaitShare shouldBe 2.0 / 7
        summary.abandoned shouldBe 1
        summary.medianMs shouldBe 25.0
        summary.p90Ms shouldBe 100L
        summary.firstPageMs shouldBe 120L
    }
}
