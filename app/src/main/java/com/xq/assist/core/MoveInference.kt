package com.xq.assist.core

/**
 * 从前后两帧的局面反推实际走过的着法。
 *
 * 增量识别用它做一致性闸门：只有当两帧差异能被 1–2 步合法着法解释时，
 * 才承认「只重识别变化格」得到的局面可信。否则调用方应退回整盘识别，
 * 避免把一次误判固化下来。
 *
 * 一次点「分」通常跨越「玩家落子 + 对手应着」两步，所以最多尝试 2 层。
 *
 * 两步互不干扰时「先红后黑」与「先黑后红」得到同一终局；此时必须用
 * 上一帧轮走方指定先行方，否则红先偏差会让黑先吃子场景轮次判反。
 */
object MoveInference {

    /**
     * @param expectedFirstSide 上一帧已知轮走方；非 null 时先按它找解释，
     *   找不到才试另一方（轮走本身判错时仍能自纠）。
     * @return 能解释差异的着法序列（1–2 步）；局面完全相同返回空列表；
     *         差异无法用合法着法解释时返回 null。
     */
    fun infer(before: Board, after: Board, expectedFirstSide: Int?): List<Move>? {
        if (before == after) return emptyList()

        // 一步棋最多改动 2 格（走空位：起点清空、终点落子），两步最多 4 格。
        // 用 6 留一点余量（例如同一格被吃后又落子），再多的差异直接判为
        // 「不是正常走子造成的」。
        val diff = HashSet<Int>()
        for (i in 0 until Board.SIZE) {
            if (before.cells[i] != after.cells[i]) diff.add(i)
        }
        if (diff.size > 6) return null

        val sides = when (expectedFirstSide) {
            Pieces.RED, Pieces.BLACK ->
                intArrayOf(expectedFirstSide, Pieces.otherSide(expectedFirstSide))
            else -> intArrayOf(Pieces.RED, Pieces.BLACK)
        }

        for (side in sides) {
            for (move in Rules.genLegalMoves(before, side)) {
                if (move.from !in diff || move.to !in diff) continue
                if (Rules.makeMove(before, move) == after) return listOf(move)
            }
        }

        for (side in sides) {
            val opponent = Pieces.otherSide(side)
            for (first in Rules.genLegalMoves(before, side)) {
                if (first.from !in diff || first.to !in diff) continue
                val middle = Rules.makeMove(before, first)
                for (second in Rules.genLegalMoves(middle, opponent)) {
                    if (second.from !in diff || second.to !in diff) continue
                    if (Rules.makeMove(middle, second) == after) {
                        return listOf(first, second)
                    }
                }
            }
        }
        return null
    }

    /** 无轮走先验的旧入口：红先试、黑随后（仅作兜底顺序）。 */
    fun infer(before: Board, after: Board): List<Move>? =
        infer(before, after, null)
}
