package mihonai.translation.npu

/**
 * NPU 的供電模式。[mode] 是 GenieX 的 power_mode，只在載入模型時決定，要換就得卸掉重新載入。
 * 越後面的越省電、越不燙。翻譯飯糰在 ROG Phone 9 上量的（GalTransl v4 4B，各翻 3 分鐘），和全速比：
 * 高效能慢 7%、一句少用 18% 的電；平衡慢 13%、少用 25%；省電一句約 1.45 秒（全速的一半快）、只用 4 W、完全不升溫。
 * Sakura 14B 的高效能、平衡、省電差不多快，越省電的一句用的電越少。
 */
enum class NpuPower(val mode: String) {
    FULL("burst"),
    HIGH("high_performance"),
    BALANCED("balanced"),
    SAVER("power_saver"),
    ;

    companion object {
        /** 自動：電池到這個溫度用平衡。 */
        const val BALANCED_AT = 38f

        /** 自動：到這個溫度用省電。 */
        const val SAVER_AT = 40f

        fun of(mode: String?): NpuPower? = entries.firstOrNull { it.mode == mode }

        /**
         * 自動：照電池溫度 [celsius]，平常用高效能，手機熱了就省一點，晚一點才會熱到要休息。
         * 不會用到全速：時脈鎖在最高，快不了多少，卻是最燙的。
         * [big]：很大的模型（見 [NpuPlan.isBig]）一律用平衡。它們各種模式差不多快，重新載入一次卻要很久，不值得照溫度換。
         */
        fun auto(celsius: Float?, big: Boolean): NpuPower = when {
            big -> BALANCED
            celsius == null -> HIGH
            celsius >= SAVER_AT -> SAVER
            celsius >= BALANCED_AT -> BALANCED
            else -> HIGH
        }

        /**
         * 已經用 [loaded] 載入了，現在該用 [wanted]：要不要卸掉重新載入。
         * [chosen]：是使用者自己選的模式，照做。自動的話只在沒有人等這一頁時（[patient]）換成更省的；
         * 降溫之後不特地換回來，下次本來就要載入模型時才用快的。
         */
        fun reloads(loaded: NpuPower, wanted: NpuPower, chosen: Boolean, patient: () -> Boolean): Boolean =
            wanted != loaded && (chosen || (wanted > loaded && patient()))
    }
}
