package com.xq.assist.engine

/**
 * 支持的引擎清单。
 *
 * 只有两个是真能跑的：
 * - **皮卡鱼 Pikafish**：NNUE，棋力最强，需下载 48MB 权重；
 * - **象眼 ElephantEye 3.31**：传统搜索，JNI 直接调用，零启动延迟、内存小。
 *
 * 佳佳 NewGG 虽然在参考项目里已构建（libnewgg.so，2MB），但它采样自 2018 年
 * 的评估函数，棋力明显弱于象眼，且仓库**没有 LICENSE**（参考项目也只是记录
 * 接入方式、不分发二进制）。所以这里不放进去——两个引擎已经够覆盖
 * 「最强」与「最快」两种需求。
 */
enum class EngineKind(
    val key: String,
    val label: String,
    /** 是否需要 NNUE 权重文件。 */
    val needsNnue: Boolean,
) {
    PIKAFISH("pikafish", "皮卡鱼", needsNnue = true),
    ELEEYE("eleeye", "象眼", needsNnue = false),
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
