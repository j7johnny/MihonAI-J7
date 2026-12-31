package mihonai.translation

import kotlinx.serialization.Serializable
import mihonai.translation.layout.Box
import mihonai.translation.llm.Term

/**
 * 一頁的翻譯結果。只存文字和位置，不存圖片；顯示時再畫到原圖上。
 * [terms] 是翻譯時套用的人名對照：對照表改了，只有用到那些名字的頁要重翻。
 * [cutTop]、[cutBottom] 是被圖片上緣、下緣切到的字（條漫的一句話常被切成兩張圖）是哪幾塊，記的是它們的 box。
 * 它們照樣在 [blocks] 裡；隔壁那張圖接得上時，才換成兩張接起來翻的那一句。
 */
@Serializable
data class PageTranslation(
    val width: Int,
    val height: Int,
    val blocks: List<TranslatedBlock>,
    val terms: List<Term> = emptyList(),
    val cutTop: List<Box> = emptyList(),
    val cutBottom: List<Box> = emptyList(),
)

/**
 * 一塊（通常是一個對話框）。[raw] 是模型原本的輸出（還沒轉成台灣用語），翻下一頁時當作前文。
 * [lines] 是原文每一行（直排是每一欄）的外框四角：x0, y0, x1, y1…。[bubble] 是偵測到的對話框。
 */
@Serializable
data class TranslatedBlock(
    val source: String,
    val target: String,
    val box: Box,
    val vertical: Boolean,
    val lines: List<List<Float>>,
    val raw: String = target,
    val bubble: Box? = null,
)
