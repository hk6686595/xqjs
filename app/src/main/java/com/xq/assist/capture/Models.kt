package com.xq.assist.capture

import com.xq.assist.core.Board
import com.xq.assist.core.Pieces

/** 单个交叉点的识别结果（对应 Python 的 CellGuess）。 */
data class CellGuess(
    val x: Int,
    val y: Int,
    var piece: Int,
    var confidence: Float,
    var runnerUp: Int = Pieces.EMPTY,
    /**
     * 定标对齐置信度：仍由 NCC + 笔画 OCR 计算，不含 NN。
     *
     * NN 的 softmax 在偏 5px 的半对齐网格上仍可能很自信，不能拿来判断
     * 网格是否像素级对齐；精修/定标择优必须用这个字段。
     */
    var alignmentConfidence: Float = 0f,
    /**
     * 字色红度：取取样框最暗 30% 像素（文字笔画）的 R−B，>0 偏红、<0 偏黑。
     *
     * 由 Recognizer.sideSplit 结合整盘分布使用——不同皮肤下黑棋的暖度
     * 差别很大，用单一全局阈值会翻错阵营。
     */
    var warm: Float = 0f,
    /**
     * 规则层纠正前的原始类别（[Pieces.EMPTY] 表示没被改过）。
     *
     * 界面上把被纠正的格子标成「新←原」，用户就知道**哪一格识别出错了**。
     * 只报「已按规则纠正 2 处」而不给位置，等于让用户去猜。
     */
    var originalPiece: Int = Pieces.EMPTY,
) {
    val code: String get() = Pieces.code(piece) ?: ".."
}

/** 整盘识别结果（对应 Python 的 Recognition）。 */
class Recognition(
    val board: Board,
    val cells: List<CellGuess>,
    val issues: List<String>,
    val flipped: Boolean,
    /** 棋子数/置信度自检判定网格可能没对齐（结构化标记，便于统一压置信度）。 */
    val misaligned: Boolean = false,
    /** 推断出的轮走方（Pieces.RED / Pieces.BLACK）。 */
    val sideToMove: Int = Pieces.RED,
    /** 轮走方的推断依据，界面直接显示。 */
    val sideReason: String = "",
    /**
     * 增量识别用：按**屏幕显示坐标**（未做 180° 翻转）保存的最终格子结果，
     * key = y*9+x。
     *
     * 下一帧只有在「视觉上没有变化」的格子上才会复用它，因此这里存的是
     * 修正（超量修复、象马仲裁）之后的最终值，而不是原始分类值。
     */
    val reuseCells: Map<Int, CellGuess> = emptyMap(),
    /** 增量识别用：每格 8×8 灰度指纹，key 与 [reuseCells] 一致。 */
    val cellSignatures: Map<Int, FloatArray> = emptyMap(),
    /**
     * 归格时拟合出的定标修正。
     *
     * 绘制层必须用同一套变换，否则「识别用的格子」与「画出来的位置」不一致 ——
     * 表现就是圆圈/箭头整体偏离棋子（实测约 9px）。默认单位变换，老调用方不受影响。
     *
     * 注意：放在最后是为了让 [Recognizer] 的位置参数（reuseCells / cellSignatures）
     * 保持在原来的第 8、9 位，无需改动识别核心的构造调用。
     */
    val gridFit: YoloDetector.GridFit = YoloDetector.GridFit(),
) {
    val isTrusted: Boolean get() = issues.isEmpty()

    fun occupied(): List<CellGuess> = cells.filter { it.piece != Pieces.EMPTY }

    fun lowConfidence(threshold: Float = 0.55f): List<CellGuess> =
        cells.filter { it.piece != Pieces.EMPTY && it.confidence < threshold }

    /** 定标对齐用的平均置信度（不含 NN）；没有对齐置信度时回退最终置信度。 */
    fun alignmentMean(): Float {
        var sum = 0f
        var count = 0
        for (cell in cells) {
            if (cell.piece == Pieces.EMPTY) continue
            val value = if (cell.alignmentConfidence > 0f) {
                cell.alignmentConfidence
            } else {
                cell.confidence
            }
            sum += value
            count++
        }
        return if (count > 0) sum / count else 0f
    }

    fun alignmentScores(): List<Float> {
        val out = ArrayList<Float>(cells.size)
        for (cell in cells) {
            if (cell.piece == Pieces.EMPTY) continue
            out.add(
                if (cell.alignmentConfidence > 0f) cell.alignmentConfidence
                else cell.confidence,
            )
        }
        return out
    }
}
