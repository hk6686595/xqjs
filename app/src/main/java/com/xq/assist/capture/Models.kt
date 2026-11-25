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
