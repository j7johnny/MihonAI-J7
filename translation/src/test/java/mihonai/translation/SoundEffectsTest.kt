package mihonai.translation

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class SoundEffectsTest {

    @Test
    fun `spellings of the same sound share one key`() {
        listOf("ドキドキ", "どきどき", "ドキドキドキ", "ドキ…ドキ…", "ドキドキ！？").map(SoundEffects::key).distinct() shouldContainExactly
            listOf("ドキドキ")
        listOf("ドドド", "ドドドドドドド", "どどどど").map(SoundEffects::key).distinct() shouldContainExactly listOf("ドドド")
        listOf("はぁはぁ", "ハアハア", "はぁ…はぁ…").map(SoundEffects::key).distinct() shouldContainExactly listOf("ハアハア")
        listOf("キャー", "きゃーーー", "キャ〜").map(SoundEffects::key).distinct() shouldContainExactly listOf("キャー")
        listOf("ガタッ", "ガタッッ").map(SoundEffects::key).distinct() shouldContainExactly listOf("ガタッ")
    }

    @Test
    fun `different words keep different keys`() {
        // 結尾的促音留著：ニコ、バキ 可能是人名
        SoundEffects.key("ニコッ") shouldBe "ニコッ"
        SoundEffects.key("ニコ") shouldBe "ニコ"
        // 兩個的可能是別的字（はは 是「母」）
        SoundEffects.key("はは") shouldBe "ハハ"
        SoundEffects.key("ははは") shouldBe "ハハハ"
        // 有漢字、英數字的不是單純的狀聲詞；只有標點的也不是
        listOf("ドキドキする心", "OK", "ドン3", "！？", "…", "ーー", "").mapNotNull(SoundEffects::key).shouldBeEmpty()
        // 太長的不查
        SoundEffects.key("ワタシハニホンゴガワカリマセン") shouldBe null
        // 中間斷開的是分開的幾句：叫了三次 ニコ，不是 ニコニコ
        SoundEffects.key("ニコ！ニコ！ニコ！") shouldBe null
        SoundEffects.key("ドキ…ドキ…") shouldBe "ドキドキ"
        // 外來語的小母音不是拉長：ファン（粉絲）和 フアン（人名）不一樣
        SoundEffects.key("ファン") shouldBe "ファン"
        SoundEffects.key("フアン") shouldBe "フアン"
        SoundEffects.key("ドォォン") shouldBe "ドオオン"
    }

    @Test
    fun `every built-in entry can be looked up and none is written twice`() {
        val keys = SoundEffects.ENTRIES.map { (source, _) -> source to SoundEffects.key(source) }
        keys.filter { it.second == null }.shouldBeEmpty()
        keys.groupBy({ it.second }, { it.first }).filter { it.value.size > 1 }.values.toList().shouldBeEmpty()
        // 譯文是短短的中文，沒有假名
        SoundEffects.ENTRIES.filter { (_, target) ->
            target.isEmpty() || target.length > 6 || target.any { it in '\u3041'..'\u30FA' }
        }.shouldBeEmpty()
    }

    @Test
    fun `common sounds are found however they are written`() {
        SoundEffects.common("ドキドキ") shouldBe "怦怦"
        SoundEffects.common("どきどきどき…") shouldBe "怦怦"
        SoundEffects.common("にこにこ") shouldBe "笑咪咪"
        SoundEffects.common("はははは！") shouldBe "哈哈哈"
        SoundEffects.common("ゴゴゴゴゴゴゴ") shouldBe "轟隆隆"
        SoundEffects.common("シーン…") shouldBe "一片寂靜"
        // 要看前後文、或也是別的字的不收
        listOf("はい", "ああ", "はは", "パン", "じゅう", "じゃー", "コンコン", "こんにちは", "ざわざわ", "バクバク", "だっ…")
            .mapNotNull(SoundEffects::common).shouldBeEmpty()
        // 平假名寫的普通名詞剛好和狀聲詞同音（借金、馬車）；分開叫了幾次的名字
        listOf("しゃきん？", "ばしゃ", "ニコ！ニコ！ニコ！").mapNotNull(SoundEffects::common).shouldBeEmpty()
    }

    @Test
    fun `punctuation at the end is kept`() {
        SoundEffects.marks("ドキッ！？") shouldBe "！？"
        SoundEffects.marks("ドキドキ...") shouldBe ""
        SoundEffects.marks("ドキドキ……") shouldBe "……"
        SoundEffects.marks("ハハハ!!") shouldBe "！！"
        SoundEffects.marks("キャー") shouldBe ""
        SoundEffects.marks("ドン♪") shouldBe "♪"
    }

    @Test
    fun `only what is shaped like a sound is learned`() {
        for (sound in listOf("メキメキ", "ゴゴゴ", "ドキドキッ", "ズバッ", "スッ", "ガオー", "ギャアアア", "ドーン")) {
            SoundEffects.isSound(sound) shouldBe true
        }
        // 名字、台詞、要看前後文的短字
        for (word in listOf("サクラ", "マリア", "ハイ", "アレ", "ゴメン", "イイデス", "ズキュン", "ママ", "ッ")) {
            SoundEffects.isSound(word) shouldBe false
        }
    }

    @Test
    fun `only a short chinese word is learned`() {
        SoundEffects.learnable("ガオー", "吼——！") shouldBe "吼"
        SoundEffects.learnable("ズバッ", "唰！") shouldBe "唰"
        SoundEffects.learnable("メキメキ", "嘎吱嘎吱") shouldBe "嘎吱嘎吱"
        // 照抄、留著假名或英文、翻成一句話的不記
        SoundEffects.learnable("メキメキ", "メキメキ") shouldBe null
        SoundEffects.learnable("メキメキ", "嘎吱メキ") shouldBe null
        SoundEffects.learnable("メキメキ", "BANG") shouldBe null
        SoundEffects.learnable("メキメキ", "啊，是這樣嗎") shouldBe null
        SoundEffects.learnable("メキメキ", "！？") shouldBe null
        // 樣子不像狀聲詞的不記，就算譯文像樣
        SoundEffects.learnable("ハイ", "好的") shouldBe null
        SoundEffects.learnable("サクラ", "櫻花") shouldBe null
        SoundEffects.learnable("イイデス", "不用了") shouldBe null
    }

    @Test
    fun `a sound is adopted once the model agrees with itself`() {
        SoundEffects.adopted(mapOf("吼" to 1)) shouldBe null
        SoundEffects.adopted(mapOf("吼" to 2)) shouldBe "吼"
        SoundEffects.adopted(mapOf("吼" to 1, "嗷" to 1)) shouldBe null
        SoundEffects.adopted(mapOf("吼" to 2, "嗷" to 1)) shouldBe null
        SoundEffects.adopted(mapOf("吼" to 3, "嗷" to 1)) shouldBe "吼"
        SoundEffects.adopted(emptyMap()) shouldBe null
    }

    @Test
    fun `a manga learns its own sounds`() {
        val once = Glossary().learned(listOf("ガオー" to "吼"))
        once.sound("ガオー") shouldBe null
        once.learnedSounds.shouldBeEmpty()
        // 同一頁出現兩次只算一次
        once.learned(emptyList()).learned(listOf("メキメキ" to "嘎吱", "メキメキ" to "嘎吱")).sound("メキメキ") shouldBe null
        val twice = once.learned(listOf("ガオー" to "吼", "メキメキ" to "嘎吱"))
        twice.sound("ガオー") shouldBe "吼"
        twice.learnedSounds shouldContainExactly listOf("ガオー" to "吼")
        // 清空人名時留著：它們不是人名，有自己的刪除
        twice.cleared(now = 1).sound("ガオー") shouldBe "吼"
        // 刪掉的不再用，也不再學
        val dismissed = twice.dismissed("ガオー").learned(listOf("ガオー" to "吼")).learned(listOf("ガオー" to "吼"))
        dismissed.sound("ガオー") shouldBe null
        dismissed.learnedSounds.shouldBeEmpty()
        // 記滿了：最早記下、還沒採用的讓出來；已經有的照樣累計
        val full = (1..SoundEffects.MAX_LEARNED).fold(Glossary()) { glossary, index ->
            glossary.learned(listOf("キー$index" to "詞"))
        }
        val next = full.learned(listOf("ガオー" to "吼"))
        next.sounds.size shouldBe SoundEffects.MAX_LEARNED
        listOf("キー1" in next.sounds, "ガオー" in next.sounds) shouldContainExactly listOf(false, true)
        full.learned(listOf("キー1" to "詞")).sound("キー1") shouldBe "詞"
        // 全都採用了就不再記新的
        val adopted = (1..SoundEffects.MAX_LEARNED).fold(Glossary()) { glossary, index ->
            glossary.learned(listOf("キー$index" to "詞")).learned(listOf("キー$index" to "詞"))
        }
        adopted.learned(listOf("ガオー" to "吼")).sounds.containsKey("ガオー") shouldBe false
    }
}
