package mihonai.translation

/**
 * 狀聲詞字典：整塊字就是一個認得的狀聲詞時直接換成譯文，不送翻譯模型。
 *
 * 兩層，都不用人維護：
 * - 通用的（[common]）：跟著 App 內建，常見的日文擬聲、擬態語。
 * - 每部漫畫的：翻譯模型把同一個狀聲詞翻成同一個詞兩次之後記下來（見 [Glossary.sounds]），之後照用。
 *   只學對話框外面、樣子像狀聲詞的（見 [isSound]）：對話框裡的是台詞和名字，意思要看前後文。
 *
 * 寫法差一點的算同一個詞（見 [key]）：平假名和片假名、重複幾次、拉多長、標點。
 * 只有日文：韓文、英文的狀聲詞沒有這麼好認。
 */
object SoundEffects {

    /** 每部漫畫最多記幾個，免得對照表的檔案越來越大。 */
    const val MAX_LEARNED = 300

    /** 使用者刪掉的狀聲詞記成這個譯文：不再學，一律交給模型。 */
    const val DISMISSED = ""

    /** 模型翻成同一個詞這麼多次才算數：只看過一次的可能是剛好翻壞的。 */
    private const val ADOPT_AFTER = 2

    private const val MAX_KEY = 12
    private const val MAX_STOPPED = 6
    private const val MAX_TARGET = 8

    private val SAME = Regex("(.)\\1+")
    private val UNIT = Regex("(.{2,3})\\1+")
    private val WHOLE = Regex("(.{1,3})\\1+[ッン]?")
    private val TRIPLE = Regex("(.)\\1\\1")
    private const val SMALL_VOWELS = "ァィゥェォ"
    private const val VOWELS = "アイウエオ"

    /** 外來語的拼法（ファン、ウィンク、ティー、シェフ）：這裡的小母音不是拉長，不能當成大的。 */
    private val LOANWORDS = mapOf(
        'フ' to "ァィェォ", 'ウ' to "ァィェォ", 'ヴ' to "ァィェォ", 'ツ' to "ァィェォ", 'テ' to "ィ", 'デ' to "ィ",
        'ト' to "ゥ", 'ド' to "ゥ", 'シ' to "ェ", 'ジ' to "ェ", 'チ' to "ェ",
    )

    /** 字和字之間有這些的是分開的幾句（ニコ！ニコ！ 是在叫人，不是 ニコニコ）。刪節號不算：ドキ…ドキ… 是同一個詞。 */
    private const val BREAKS = "！？!?、。，,"
    private const val KATAKANA_OFFSET = 0x60
    private const val KEPT_MARKS = "！？…♪♡"

    /**
     * [text] 當成狀聲詞時查字典用的寫法；有漢字、英數字，中間斷成幾句，或沒有假名、太長的不是，回傳 null。
     * 一律片假名；同一個假名連著三個以上都算三個（ドドドドド → ドドド）、同一段重複幾次都算兩次
     * （ドキドキドキ → ドキドキ）、長音和促音連著幾個都算一個、拉長用的小母音當成大的（はぁ → ハア）。
     * 結尾的促音留著：ニコッ、バキッ 是狀聲詞，ニコ、バキ 可能是人名。
     * 兩個的和三個的不算同一個：はは 可能是「母」，ははは 才是笑聲。
     */
    fun key(text: String): String? {
        val letters = StringBuilder()
        var broken = false
        for (char in text) {
            val letter = when {
                char in '\u3041'..'\u3096' -> char + KATAKANA_OFFSET
                char in '\u30A1'..'\u30FA' || char == 'ー' -> char
                char == '〜' || char == '～' -> 'ー'
                // 有別種字的不是單純的狀聲詞
                char.isLetterOrDigit() -> return null
                else -> {
                    if (letters.isNotEmpty() && (char in BREAKS || char.isWhitespace())) broken = true
                    continue
                }
            }
            if (broken) return null
            val small = SMALL_VOWELS.indexOf(letter)
            val loanword = small >= 0 && LOANWORDS[letters.lastOrNull()]?.contains(letter) == true
            letters.append(if (small >= 0 && !loanword) VOWELS[small] else letter)
        }
        val plain = letters.toString().trimStart('ー')
        val once = SAME.replace(plain) { run ->
            run.value.take(if (run.value[0] == 'ー' || run.value[0] == 'ッ') 1 else 3)
        }
        val key = UNIT.replace(once, "$1$1")
        return key.takeIf { it.any { char -> char != 'ー' && char != 'ッ' } && it.length <= MAX_KEY }
    }

    /**
     * 內建的字典裡 [text] 的譯文（台灣的繁體中文），沒有是 null。
     * 原文本身要看起來是狀聲詞（見 [SourceLanguage.isSoundEffect]）：平假名寫的 しゃきん 是「借金」，不是 シャキン。
     */
    fun common(text: String): String? =
        key(text)?.takeIf { SourceLanguage.JAPANESE.isSoundEffect(text) }?.let(COMMON::get)

    /**
     * 鑰匙 [key] 的樣子像狀聲詞，可以自動學：整個詞是同一段重複（メキメキ、ゴゴゴ）、用促音收尾（ズバッ、スッ），
     * 或有拉長（ガオー、ギャアアア）。其他的（サクラ、ハイ、ゴメン）可能是名字或台詞，每次都交給模型。
     */
    fun isSound(key: String): Boolean = when {
        key.endsWith('ッ') -> key.length in 2..MAX_STOPPED
        key.length < 3 -> false
        else -> WHOLE.matches(key) || 'ー' in key || TRIPLE.containsMatchIn(key)
    }

    /** [text] 結尾的驚嘆號、問號、刪節號：字典的譯文沒有標點，照原文的接回去。 */
    fun marks(text: String): String =
        text.takeLastWhile { !it.isLetterOrDigit() && it != 'ー' && it != '〜' && it != '～' }
            .map {
                if (it == '!') {
                    '！'
                } else if (it == '?') {
                    '？'
                } else if (it == '‥') {
                    '…'
                } else {
                    it
                }
            }
            .filter { it in KEPT_MARKS }.joinToString("")

    /**
     * 模型把鑰匙是 [key] 的狀聲詞翻成 [target]：值得記的話，回傳要記的寫法（去掉頭尾的標點）。
     * 只記短短一個中文詞：照抄原文的、翻成一句話的、還留著假名或英文的（多半是翻壞了）都不記。
     */
    fun learnable(key: String, target: String): String? {
        if (!isSound(key)) return null
        val word = target.trim { !it.isLetterOrDigit() }
        return word.takeIf { it.length in 1..MAX_TARGET && it.all { char -> char in '\u4E00'..'\u9FFF' } }
    }

    /**
     * 同一個狀聲詞，模型各種翻法各出現幾次（[counts]）：夠一致的話回傳要採用的那個。
     * 最常見的翻法至少 [ADOPT_AFTER] 次，而且比其他翻法加起來的兩倍還多：
     * 每次翻得不一樣的，多半是意思要看前後文的字，繼續交給模型。
     */
    fun adopted(counts: Map<String, Int>): String? {
        if (DISMISSED in counts) return null
        val best = counts.maxByOrNull { it.value } ?: return null
        val others = counts.values.sum() - best.value
        return best.key.takeIf { best.value >= ADOPT_AFTER && best.value > others * 2 }
    }

    /**
     * 原文照平常的寫法寫，載入時才轉成 [key] 的寫法。寧可少收：
     * 有好幾種意思、要看前後文的不收（はい、ああ、コンコン 是敲門也是咳嗽、ガタガタ 是搖晃也是發抖、
     * ザワザワ 是人群也是樹葉、バクバク 是心跳也是大口吃、だっ 是腳步聲也是講到一半的「だって」），
     * 也是普通名詞、常見名字的也不收（パン、ワン、じゅう、リンリン）。
     */
    internal val ENTRIES: List<Pair<String, String>> = listOf(
        // 心情、表情
        "ドキドキ" to "怦怦", "ドキッ" to "怦", "ドキン" to "怦咚", "ドクン" to "怦咚",
        "キュン" to "揪心", "ワクワク" to "滿心期待", "ソワソワ" to "坐立不安",
        "イライラ" to "煩躁", "モジモジ" to "扭扭捏捏", "ニコニコ" to "笑咪咪", "ニコッ" to "微笑",
        "ニヤニヤ" to "賊笑", "ニヤリ" to "咧嘴一笑", "ジーッ" to "盯——", "ジロジロ" to "上下打量", "ジロッ" to "瞪",
        "キョロキョロ" to "東張西望", "ウルウル" to "淚眼汪汪", "シクシク" to "啜泣",
        "ガーン" to "震驚", "ゾクッ" to "寒顫", "ゾクゾク" to "渾身發顫", "ビクッ" to "嚇一跳",
        "ギクッ" to "心頭一驚", "ムカッ" to "火大", "プンプン" to "氣呼呼",
        "シーン" to "一片寂靜", "ポカーン" to "目瞪口呆", "ボーッ" to "發呆", "ドヨーン" to "陰沉",
        "ショボーン" to "沮喪", "ホッ" to "鬆了口氣", "ムスッ" to "悶悶不樂", "プイッ" to "撇頭", "フン" to "哼",
        "チッ" to "嘖", "ケッ" to "呿", "ドヤァ" to "得意", "テヘ" to "欸嘿", "デレデレ" to "一臉癡笑",
        "ウトウト" to "打瞌睡", "スヤスヤ" to "熟睡", "ムニャムニャ" to "喃喃夢囈",
        // 笑、哭、叫、喘
        "ハハハ" to "哈哈哈", "アハハ" to "啊哈哈", "アハハハ" to "啊哈哈哈", "ワハハ" to "哇哈哈", "ワハハハ" to "哇哈哈哈",
        "フフフ" to "呵呵呵", "ウフフ" to "呵呵呵", "ウフフフ" to "呵呵呵", "クスクス" to "竊笑", "クスッ" to "噗哧",
        "ケラケラ" to "咯咯笑", "ゲラゲラ" to "哈哈大笑", "ヒヒヒ" to "嘻嘻嘻", "イヒヒ" to "嘿嘿嘿", "ヘヘヘ" to "嘿嘿嘿",
        "エヘヘ" to "欸嘿嘿", "エヘヘヘ" to "欸嘿嘿", "ククク" to "哼哼哼", "ムフフ" to "嘿嘿嘿",
        "グスッ" to "抽泣", "グスグス" to "抽抽噎噎", "ウワーン" to "嗚哇——", "エーン" to "嗚嗚——", "ウウウ" to "嗚嗚嗚",
        "ワーッ" to "哇——", "キャー" to "呀啊——", "キャーッ" to "呀啊——", "ギャー" to "嗚啊——", "ギャーッ" to "嗚啊——",
        "ハァハァ" to "哈啊、哈啊", "ゼェゼェ" to "氣喘吁吁", "フウ" to "呼", "ゴクリ" to "咕嚕", "ゴクッ" to "咕嘟",
        "ゴホッ" to "咳", "ゴホゴホ" to "咳咳", "ケホッ" to "咳", "ケホケホ" to "咳咳", "コホン" to "咳咳",
        "ハクション" to "哈啾", "クシュン" to "哈啾", "ウッ" to "唔", "ゲッ" to "呃", "ウゲ" to "嘔", "オエ" to "嘔",
        // 人群
        "ガヤガヤ" to "鬧哄哄", "ワイワイ" to "吵吵鬧鬧", "ヒソヒソ" to "竊竊私語",
        // 撞擊、爆炸、門
        "ドン" to "咚", "ドーン" to "咚——", "ドカン" to "轟隆", "ドカーン" to "轟隆——", "ドッカン" to "轟隆",
        "ドッカーン" to "轟隆——", "ドドド" to "轟轟轟", "ゴゴゴ" to "轟隆隆", "ズン" to "咚", "ズシン" to "轟咚", "ズドン" to "砰",
        "バタン" to "砰", "バタッ" to "啪噠", "ガタッ" to "喀噠", "ガタン" to "喀噹", "ガシャン" to "哐啷",
        "ガチャッ" to "喀嚓", "カチャッ" to "喀嚓", "カチッ" to "喀", "ガラッ" to "喀啦", "ピンポーン" to "叮咚——",
        "ゴツン" to "叩", "ガツン" to "哐", "ボコッ" to "砰", "バキッ" to "啪嚓", "バキバキ" to "劈哩啪啦", "ボキッ" to "喀嚓",
        "ベキッ" to "啪嚓", "ドサッ" to "噗咚", "ドスッ" to "咚", "ドスン" to "咚", "ストン" to "咚", "ドテッ" to "啪噠",
        "バシッ" to "啪", "バシバシ" to "啪啪", "ビシッ" to "啪", "パシッ" to "啪", "ペチッ" to "啪", "ペチペチ" to "啪啪",
        "パチッ" to "啪", "バチバチ" to "劈啪",
        // 動作
        "ギュッ" to "緊緊", "ギュウ" to "緊緊", "ガシッ" to "抓", "ナデナデ" to "摸摸",
        "ペコッ" to "鞠躬", "ペコリ" to "鞠躬", "コクッ" to "點頭", "コクコク" to "連連點頭", "コクリ" to "點頭",
        "ピタッ" to "停", "ピクッ" to "抽動", "チラッ" to "偷瞄", "チラチラ" to "頻頻偷看", "ジトー" to "死盯",
        "パチクリ" to "眨眼", "ズルッ" to "滑", "ツルッ" to "滑", "ポイッ" to "丟", "ポトッ" to "掉",
        "ガクガク" to "顫抖", "プルプル" to "顫抖", "フラフラ" to "搖搖晃晃", "ヨロヨロ" to "踉踉蹌蹌",
        "コロコロ" to "滾啊滾", "クルクル" to "轉啊轉", "グルグル" to "轉圈圈", "ゴソゴソ" to "窸窸窣窣",
        // 腳步、移動、風
        "ザッ" to "唰", "ザザザ" to "唰唰唰", "ダダダ" to "噠噠噠", "タタタ" to "噠噠噠",
        "スタスタ" to "快步走", "テクテク" to "走啊走", "トコトコ" to "小碎步", "ドタドタ" to "咚咚咚", "ドタバタ" to "乒乒乓乓",
        "ヒュッ" to "咻", "ヒュー" to "咻——", "ヒュウ" to "咻——", "ヒュン" to "咻", "ビュッ" to "呼", "ビュー" to "呼——",
        "ビュン" to "咻", "シュッ" to "咻", "シュー" to "嘶——", "ゴォォ" to "轟——", "ゴォォォ" to "轟——",
        "バサッ" to "啪沙", "バサバサ" to "啪沙啪沙", "ヒラヒラ" to "飄啊飄", "ガサッ" to "沙", "ガサガサ" to "沙沙",
        "カサカサ" to "沙沙",
        // 刀劍、金屬
        "カキン" to "鏘", "ガキン" to "鏘", "チャキッ" to "喀嚓", "シャキン" to "唰鏘",
        "ズバッ" to "唰", "ザシュッ" to "唰", "ザクッ" to "唰嚓", "グサッ" to "噗滋",
        // 光、火、水
        "ピカッ" to "閃", "ピカピカ" to "閃亮亮", "キラッ" to "閃", "キラキラ" to "亮晶晶", "ギラッ" to "閃",
        "ギラギラ" to "閃耀", "メラメラ" to "熊熊燃燒", "ザー" to "嘩——", "ザァァ" to "嘩啦啦", "ザァァァ" to "嘩啦啦",
        "ポツッ" to "滴", "ポツポツ" to "滴滴答答", "ポタッ" to "滴", "ポタポタ" to "滴答滴答", "ピチャ" to "啪嚓",
        "バシャ" to "嘩啦", "ザバ" to "嘩啦", "ゴボッ" to "咕嚕", "ゴボゴボ" to "咕嚕咕嚕", "ブクブク" to "咕嘟咕嘟",
        "グツグツ" to "咕嘟咕嘟",
        // 吃喝、親
        "モグモグ" to "嚼嚼", "パクッ" to "啊姆", "ムシャムシャ" to "狼吞虎嚥",
        "ゴクゴク" to "咕嘟咕嘟", "チュッ" to "啾", "ペロッ" to "舔", "ペロペロ" to "舔舔",
        // 質感
        "フワッ" to "輕飄飄", "フワフワ" to "軟綿綿", "モフモフ" to "毛茸茸", "プニプニ" to "軟嫩嫩", "ツルツル" to "滑溜溜",
        "ベタベタ" to "黏答答", "ネバネバ" to "黏呼呼", "ヌルヌル" to "滑溜溜", "ゴシゴシ" to "刷刷",
        // 動物、機器
        "ワンワン" to "汪汪", "ニャー" to "喵——", "ニャッ" to "喵", "ニャン" to "喵", "チュンチュン" to "啾啾",
        "カーカー" to "嘎嘎", "ブーン" to "嗡——", "チリン" to "叮鈴", "ジリリリ" to "鈴鈴鈴",
        "ピピピ" to "嗶嗶嗶", "ピー" to "嗶——", "プルルル" to "嘟嚕嚕",
    )

    private val COMMON: Map<String, String> =
        ENTRIES.mapNotNull { (source, target) -> key(source)?.let { it to target } }.toMap()
}
