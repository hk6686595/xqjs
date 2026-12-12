package com.xq.assist.core

/**
 * 由游戏「最后一步」高亮判断走子方。
 *
 * 旧实现按绿色像素多少猜起点/落点：落点圆环被棋子遮挡时像素未必更多，
 * 吃子动画中间帧里两个标记格都有子（起点=走子方、落点=被吃子），
 * 取到被吃子那格就会判反。这里不再猜像素顺序：把标记格两两组成候选
 * 着法，用上一帧局面验证Exact终局或合法性，吃子时只有从走到吃的那条
 * 能通过。
 */
object MarkerTurn {

    data class Result(
        val mover: Int,
        val from: Int,
        val to: Int,
        val score: Int,
    )

    /**
     * @param prev 上一帧已提交的局面；null 表示首帧
     * @param after 当前帧识别局面
     * @param markerPixels 每个交叉点的标记像素数（屏幕显示坐标下标）
     * @param flipped 是否 180° 翻转（黑方在下）
     * @param expectedTurn 上一帧的轮走方；同分时用它定向（一帧两步）
     */
    fun mover(
        prev: Board?,
        after: Board,
        markerPixels: IntArray,
        flipped: Boolean,
        expectedTurn: Int?,
        markMinPixels: Int,
    ): Result? {
        val cells = (0 until Board.SIZE)
            .filter { markerPixels[it] >= markMinPixels }
            .sortedByDescending { markerPixels[it] }
            .take(4)
        if (cells.size < 2) return null

        var best: Result? = null
        for (a in cells) {
            for (b in cells) {
                if (a == b) continue
                val from = displayToBoard(a, flipped)
                val to = displayToBoard(b, flipped)
                if (from == to) continue

                val moverSide = when {
                    prev != null -> {
                        val p = prev.at(from)
                        if (p == Pieces.EMPTY) continue
                        Pieces.sideOf(p)
                    }
                    else -> {
                        // 首帧没有上一局面：用当前局面定向。落子后起点应为空、
                        // 落点应是走子方阵营的棋子。
                        val atTo = after.at(to)
                        if (atTo == Pieces.EMPTY) continue
                        if (after.at(from) != Pieces.EMPTY) continue
                        Pieces.sideOf(atTo)
                    }
                }

                // 精确匹配优先：prev 上这一步恰好得到 after（吃子被吃掉、
                // 走子方落位都在等式里，像素多少不再参与定向）。
                val exact = prev != null && Rules.makeMove(prev, Move(from, to)) == after
                val legal = prev != null &&
                    Rules.isLegalMove(prev, Move(from, to), moverSide)
                // 动画中间帧：after 还等于 prev，落点仍是被吃子，只能凭
                // 上一帧合法性定向；合法步的落点在当前帧尚未变成走子方。
                val landedSameSide = after.at(to).let {
                    it != Pieces.EMPTY && Pieces.sideOf(it) == moverSide
                }
                val sameAsPrev = prev != null && prev == after
                // 上一帧把兵种认错时（车认成兵），按错兵种算不合法；但落点阵营
                // 对得上、起点确实空了/变了，仍可作最低档定向。只在没有
                // 精确/合法候选时才轮到它（分数档位低于合法档）。
                val plausible = prev != null && landedSameSide &&
                    (after.at(from) == Pieces.EMPTY || after.at(from) != prev.at(from))
                if (prev != null) {
                    if (!exact && !(legal && (landedSameSide || sameAsPrev)) && !plausible) continue
                } else if (!landedSameSide) {
                    continue
                }

                val pixelScore = markerPixels[a] + markerPixels[b]
                val score = when {
                    exact -> 1_000_000 + pixelScore
                    legal && landedSameSide -> 500_000 + pixelScore
                    legal -> 250_000 + pixelScore
                    else -> pixelScore
                } + if (expectedTurn == moverSide) 100_000 else 0

                if (best == null || score > best.score) {
                    best = Result(moverSide, from, to, score)
                }
            }
        }
        return best
    }

    private fun displayToBoard(index: Int, flipped: Boolean): Int {
        if (!flipped) return index
        return Board.index(
            Board.COLS - 1 - Board.xOf(index),
            Board.ROWS - 1 - Board.yOf(index),
        )
    }
}
