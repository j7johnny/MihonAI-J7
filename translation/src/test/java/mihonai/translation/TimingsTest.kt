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
    fun `seam work is totalled apart from the pages and cleared with them`() {
        val timings = Timings(log = {})
        timings.seamRead(30)
        timings.seamRead(50)
        timings.seamTranslated(400)
        val page = timings.record()
        page.publish()

        val seams = "seamReads=2 seamReadMs=80 seamTranslations=1 seamTranslateMs=400"
        timings.report("device").lines()[2] shouldBe seams
        // 不算進哪一頁
        timings.snapshot().single().llmMs shouldBe 0L

        timings.clear()
        timings.report("device").lines()[2] shouldBe "seamReads=0 seamReadMs=0 seamTranslations=0 seamTranslateMs=0"
    }

    @Test
    fun `each page line ends with how long it rested and how hot the battery was`() {
        val timings = Timings(log = {})
        timings.record().publish()
        val page = timings.record()
        page.update {
            restMs += 4000
            batteryC = 40.5f
        }
        page.publish()

        val lines = timings.report("device").lines()
        lines[3].endsWith(" restMs=0 batteryC=-") shouldBe true
        lines[4].endsWith(" restMs=4000 batteryC=40.5") shouldBe true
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
