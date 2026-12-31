package mihonai.translation.npu

import kotlin.math.ceil

/**
 * 一個模型檔要怎麼放上 NPU。數字來自 jp-translator 在 Snapdragon 8 Elite 上的實測。
 *
 * Hexagon NPU 的一個工作區只有 32 位元的位址，大約放得下 3.3 GB。更大的模型要分成幾個工作區，每區固定放幾層；
 * 只用一區也能跑，但每產生一個字都要把整個模型輪流搬進搬出，很慢。
 */
internal object NpuPlan {

    /** 登記幾個工作區。用到才會真的開。 */
    const val MAX_SESSIONS = 4
    private const val ONE_SESSION_BYTES = 3_000_000_000L
    private const val PER_SESSION_BYTES = 2_400_000_000.0
    private const val EXTRA_BYTES = 700_000_000L

    fun isBig(bytes: Long): Boolean = bytes > ONE_SESSION_BYTES

    /** 照順序試的裝置清單：開不了那麼多區就少分一區，最後只用一區。 */
    fun devices(bytes: Long): List<String> {
        if (!isBig(bytes)) return listOf("npu")
        val count = ceil((bytes + EXTRA_BYTES) / PER_SESSION_BYTES).toInt().coerceIn(2, MAX_SESSIONS)
        return listOf(count, count - 1).filter { it >= 2 }
            .map { n -> (0 until n).joinToString(",") { "HTP$it" } } + "npu"
    }

    /** 載入最久等多久：小模型正常 2～10 秒，剛下載完、手機在忙時會久一點。 */
    fun loadTimeout(bytes: Long): Long = 60_000L + (bytes - ONE_SESSION_BYTES).coerceAtLeast(0) / 1_000_000 * 20
    fun firstTokenTimeout(bytes: Long): Long = if (isBig(bytes)) 60_000 else 15_000
    fun nextTokenTimeout(bytes: Long): Long = if (isBig(bytes)) 20_000 else 8_000
    fun microBatch(bytes: Long): Int = if (isBig(bytes)) 256 else 512

    /**
     * 放上 NPU 的記憶體系統不能暫時收回，不夠時整個 App 會被關掉，所以載入前先看夠不夠。
     * 可用量是系統估的，還能關掉別的 App 騰一點，所以容許少 15%。
     */
    fun fits(bytes: Long, availableBytes: Long): Boolean =
        !isBig(bytes) || availableBytes >= (bytes + EXTRA_BYTES) * 0.85

    /**
     * NPU 是不是給日文的文字辨識用。翻譯和文字辨識不能一起放上 NPU（見 [Npu.claim]），翻譯花的時間多得多，
     * 所以日文的翻譯模型（[japaneseModel]）能上 NPU 就給翻譯；不能上時才給文字辨識（要是 PP-OCR：[paddle]）。
     * 給了文字辨識之後，其他語言的翻譯也不去搶，改用 CPU：誰用 NPU 才不會看哪個語言的漫畫先打開。
     * [japaneseReady]：日文的模型還沒裝好時沒有人要跟翻譯搶。
     */
    fun ocrOwnsNpu(japaneseReady: Boolean, enabled: Boolean, paddle: Boolean, japaneseModel: String): Boolean =
        japaneseReady && enabled && paddle && !supportsFormat(japaneseModel)

    /** NPU 不會算 IQ4_XS 這類壓縮格式，硬放上去幾乎每一步都會退回 CPU。 */
    fun supportsFormat(fileName: String): Boolean = !IQ_FORMAT.containsMatchIn(fileName)

    private val IQ_FORMAT = Regex("iq\\d_?(?!nl)[a-z]", RegexOption.IGNORE_CASE)
}
