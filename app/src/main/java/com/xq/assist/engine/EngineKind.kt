package com.xq.assist.engine

/**
 * 支持的引擎清单。
 *
 * | 引擎 | 棋力 | 启动 | 内存 | 权重 |
 * |---|---|---|---|---|
 * | 皮卡鱼 | 最强 | 慢（进程 + 48MB NNUE 加载） | 大 | 需下载 |
 * | 佳佳 NewGG 2018 | 中上 | 中（进程，无权重） | 小 | 无 |
 * | 象眼 3.31 | 中等 | 最快（JNI，无进程） | 最小（4MB） | 无 |
 *
 * 三个引擎覆盖三种取舍：棋力 / 不下载权重 / 零启动延迟。
 * 旋风是商业闭源、官方只有 Windows x64，Android 上无可用版本，故不列入。
 */
enum class EngineKind(
    val key: String,
    val label: String,
    /** 是否需要 NNUE 权重文件。 */
    val needsNnue: Boolean,
    /** 二进制文件名（在 `nativeLibraryDir` 下）；JNI 引擎为 null。 */
    val binaryName: String?,
) {
    PIKAFISH("pikafish", "皮卡鱼", needsNnue = true, binaryName = "libpikafish.so"),
    NEWGG("newgg", "佳佳", needsNnue = false, binaryName = "libnewgg.so"),
    ELEEYE("eleeye", "象眼", needsNnue = false, binaryName = null),
    ;

    companion object {
        fun fromKey(key: String?): EngineKind =
            entries.firstOrNull { it.key == key } ?: PIKAFISH

        /** 主界面按钮的循环顺序。 */
        fun cycle(current: EngineKind): EngineKind {
            val list = entries
            return list[(list.indexOf(current) + 1) % list.size]
        }
    }
}
