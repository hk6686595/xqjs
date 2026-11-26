package com.xq.assist.engine.eleeye

/**
 * 象眼（ElephantEye 3.31）的 JNI 声明。
 *
 * 原生实现见 `app/src/main/cpp/eleeye_jni.cpp`，用 `-DCCHESS_A3800` 编译成
 * 嵌入式分支：没有 UCCI 文本协议、没有 stdin/stdout，结果由 `Search.mvResult` 取回。
 *
 * 走法编码：`mv = src | (dst << 8)`，格子编号 `sq = (x+3) | ((y+3) << 4)`。
 *
 * **原生侧是全局单例、不可重入**，所有调用必须串行（见 [EleeyeRunner]）。
 */
internal object EleeyeNative {

    private var loaded = false

    val isAvailable: Boolean get() = loaded

    init {
        loaded = try {
            System.loadLibrary("eleeye_jni")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    external fun nativeInit(hashScale: Int): Boolean

    /**
     * 搜索一步棋。
     *
     * @param fen 局面 FEN（黑顶红底、红大写、`w` 表示红方走）
     * @param thinkMs 思考时长（毫秒）
     * @param knowledge 是否启用局面评价知识（false 时接近弱档）
     * @param randomMask 随机性屏蔽位（0 关闭；1/3/7/15/31 依次增大）
     * @return `mv = src | (dst << 8)`；0 表示无着法
     */
    external fun nativeSearch(fen: String, thinkMs: Int, knowledge: Boolean, randomMask: Int): Int

    external fun nativeRelease()
}

/** 象眼走法编码的源格子 */
internal fun moveSrc(move: Int): Int = move and 0xFF

/** 象眼走法编码的目标格子 */
internal fun moveDst(move: Int): Int = (move shr 8) and 0xFF

/** 象眼格子编号 -> 棋盘列（0..8） */
internal fun squareX(square: Int): Int = (square and 0x0F) - 3

/** 象眼格子编号 -> 棋盘行（0..8→0..9，0 为黑方底线，与本项目 Board 一致） */
internal fun squareY(square: Int): Int = ((square shr 4) and 0x0F) - 3
