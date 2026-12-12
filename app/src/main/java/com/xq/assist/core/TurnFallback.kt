package com.xq.assist.core

/**
 * 反推不出着法时的轮走兜底。
 *
 * 吃子是轮走最容易判错的场景：被吃的子在动画里可能先消失。若把
 * “有子变成空”直接当成该子一方走了一步，轮走就会判反，而且局面不变时
 * 会一直沿用错误值。这里先用棋子数量判断是否发生吃子：
 *  - 有子被吃（数量减少）：走子方就是上一手该走的一方，轮次交给对方；
 *  - 没有吃子：只有上一手轮走方自己的棋子“离开”才算它走；
 *  - 双方都离开（两步）或没有离开：轮次不变。
 */
object TurnFallback {

    fun afterUnrecognizedChange(
        before: Board,
        after: Board,
        previousTurn: Int?,
    ): Int? {
        if (previousTurn == null) return null

        // 吃子：被吃子消失只是结果，不能把被吃方当成走子方。
        // 走子方就是上一手轮走的一方，吃子后轮到它的对方。
        if (after.pieceCount() < before.pieceCount()) {
            return Pieces.otherSide(previousTurn)
        }

        val leftSides = HashSet<Int>(2)
        for (i in 0 until Board.SIZE) {
            val b = before.at(i)
            if (b == Pieces.EMPTY) continue
            if (after.at(i) == Pieces.EMPTY) leftSides.add(Pieces.sideOf(b))
        }
        return when {
            leftSides.size == 1 -> {
                val left = leftSides.first()
                // 只认上一手轮走方的离开；另一方棋子消失是吃子中间帧
                // （被吃子先消失）或识别噪声，不能当成它走了一步。
                if (left == previousTurn) Pieces.otherSide(left) else previousTurn
            }
            // 双方都动过（两步）：轮次回到变化前的走子方。
            else -> previousTurn
        }
    }
}
