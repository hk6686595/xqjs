package com.xq.assist.engine

/**
 * 支持的引擎清单。
 *
 * | 引擎 | 棋力 | 启动 | 内存 | 权重 |
 * |---|---|---|---|---|
 * | 皮卡鱼 | 最强 | 慢（进程 + 48MB NNUE 加载） | 大 | 需下载 |
 * | 象眼 3.31 | 中等 | 最快（JNI，无进程） | 最小（4MB） | 无 |
 *
 * 两个引擎覆盖两种取舍：最强棋力 / 零启动延迟且不必下权重。
 * 旋风是商业闭源、官方只有 Windows x64，Android 上无可用版本，故不列入。
 *
 * 判断「要不要 NNUE 权重」不再单独存字段：现在只有皮卡鱼是 UCI 引擎，
 * 而 `binaryName != null` 就等价于「皮卡鱼」。多一个布尔字段只会在新增
 * 引擎时多一处可能填错的地方。
 */
enum class EngineKind(
    val key: String,
    val label: String,
    /** 二进制文件名（在 `nativeLibraryDir` 下）；JNI 引擎为 null。 */
    val binaryName: String?,
) {
    PIKAFISH("pikafish", "皮卡鱼", binaryName = "libpikafish.so"),
    ELEEYE("eleeye", "象眼", binaryName = null),
    ;

    /** 是否需要 NNUE 权重：目前所有 UCI 引擎（只有皮卡鱼）都需要。 */
    val needsNnue: Boolean get() = binaryName != null

    companion object {
        fun fromKey(key: String?): EngineKind =
            entries.firstOrNull { it.key == key } ?: PIKAFISH

        /** 主界面按钮 / 悬浮层圆片的循环顺序。 */
        fun cycle(current: EngineKind): EngineKind {
            val list = entries
            return list[(list.indexOf(current) + 1) % list.size]
        }
    }
}
