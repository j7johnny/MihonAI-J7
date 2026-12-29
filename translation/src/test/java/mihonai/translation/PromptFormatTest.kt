package mihonai.translation

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import mihonai.translation.llm.LocalLlm
import mihonai.translation.llm.PromptFormat
import org.junit.jupiter.api.Test

class PromptFormatTest {

    @Test
    fun `galtransl gets one bubble per line and the earlier translations`() {
        val prompt = PromptFormat.GALTRANSL.prompt(listOf("行くぞ", "待って"), listOf("早安"))

        prompt shouldContain "历史翻译：早安\n"
        prompt shouldContain "行くぞ\n待って<|im_end|>"
        prompt shouldEndWith "<|im_start|>assistant\n"
        PromptFormat.GALTRANSL.prompt(listOf("行くぞ"), emptyList()) shouldNotContain "历史翻译"
    }

    @Test
    fun `line numbers are removed but numbers in the text stay`() {
        PromptFormat.HY_MT3.parse("1. 走吧\n2. 3 個人\n\n3：等等") shouldContainExactly listOf("走吧", "3 個人", "等等")
        PromptFormat.GALTRANSL.parse("\n走吧\n\n等等 \n") shouldContainExactly listOf("走吧", "等等")
    }

    @Test
    fun `long pages are split without losing or reordering lines`() {
        val lines = List(30) { "$it".repeat(it + 1) }
        val batches = LocalLlm.batches(lines)

        batches.flatten() shouldContainExactly lines
        batches.all { it.size <= 12 } shouldBe true
    }
}
