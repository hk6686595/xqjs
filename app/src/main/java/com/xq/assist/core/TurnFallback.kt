package com.xq.assist.core

/**
 * 反推不出着法时的轮走兜底。
 *
 * 吃子动画中间帧里，被吃的子先消失、走子方未落位，本帧与上一帧的差异
 * 配不出完整着法。旧实现只看子数减少就翻转轮次：一帧里“吃子+对方
 * 非吃子步”数量也减 1，但实际走了两步；且 previousTurn 判错时会把错
 * 放大。现在先按棋子代码配对“离开格 ↔ 出现同代码格”：
 *  - 配出唯一走子方：轮次交给对方；
 *  - 配出双方各一步（一帧两步）：轮次回到 previousTurn；
 *  - 配不出（动画中间帧）：只有被吃子消失、且被吃那方恰是
 *    otherSide(previousTurn) 时才判 previousTurn 吃子、翻转；其余不动。
 */
object TurnFallback {

    /**
     * 吃子动画重影检测：移动中的棋子会在插值位置被识别成第二枚同形子，
     * 表现为同一方同兵种超过象棋天然数量上限（例如两个马、三个车）。
     * 这种局面不是真实对局状态，不能提交基线或推轮次，否则差分/兜底会
     * 把幽灵子当成真实走子，轮次判反并锁死。
     *
     * 上限取宽松的天然最大值；正常对局（含升变不存在）永远不会超过。
     * 兵卒未过河/过河都不升变，上限 5；王每方恰好 1。
     */
    fun hasAnimationGhost(board: Board): Boolean {
        val counts = HashMap<Int, Int>()
        for (i in 0 until Board.SIZE) {
            val p = board.at(i)
            if (p == Pieces.EMPTY) continue
            val key = Pieces.sideOf(p) * 16 + Pieces.typeOf(p)
            counts[key] = (counts[key] ?: 0) + 1
        }
        for ((key, n) in counts) {
            val kind = key % 16
            val limit = when (kind) {
                Pieces.KING -> 1
                Pieces.ADVISOR, Pieces.ELEPHANT, Pieces.HORSE,
                Pieces.ROOK, Pieces.CANNON -> 2
                Pieces.PAWN -> 5
                else -> 9
            }
            if (n > limit) return true
        }
        return false
    }

    fun afterUnrecognizedChange(
        before: Board,
        after: Board,
        previousTurn: Int?,
    ): Int? {
        if (previousTurn == null) return null

        // 子数异常跳变是吃子动画重影/识别抖动的强信号：真实一步吃子只让
        // 总数 -1，绝不可能增加（25→28）或一帧骤减多子（28→25）。这种帧
        // 没有可靠走子证据，维持上一轮次等稳定终局，绝不据此翻转。
        val delta = after.pieceCount() - before.pieceCount()
        if (delta > 0 || delta < -1) {
            return previousTurn
        }

        // before 有、after 空的格（离开）；after 有、before 空的格（新出现）。
        // 吃子落点 before 是对方子、after 是走子方子，两边都不算“离开/出现”，
        // 靠下面的同代码配对（走子方起点离开 ↔ 落点变色）识别。
        val left = ArrayList<Int>(4)
        val appeared = ArrayList<Int>(4)
        val changedPiece = ArrayList<Int>(4)
        for (i in 0 until Board.SIZE) {
            val b = before.at(i)
            val a = after.at(i)
            if (b == a) continue
            when {
                b != Pieces.EMPTY && a == Pieces.EMPTY -> left.add(i)
                a != Pieces.EMPTY && b == Pieces.EMPTY -> appeared.add(i)
                else -> changedPiece.add(i)
            }
        }

        // 同代码配对：同一枚棋子离开一格、在另一格以同一代码出现。
        // 吃子落点 changedPiece 里 after 的代码就是走子方棋子。
        val movers = HashSet<Int>(2)
        val usedAppeared = HashSet<Int>()
        for (cell in left) {
            val code = before.at(cell)
            val match = appeared.firstOrNull {
                it !in usedAppeared && after.at(it) == code
            }
            if (match != null) {
                usedAppeared.add(match)
                movers.add(Pieces.sideOf(code))
            }
        }
        for (cell in changedPiece) {
            val a = after.at(cell)
            val b = before.at(cell)
            if (a != Pieces.EMPTY && Pieces.sideOf(a) != Pieces.sideOf(b)) {
                // 异色覆盖：走子方落在这个被吃格上。起点离开应已配对；
                // 若起点还留着子（动画未完成），这是唯一的走子证据。
                movers.add(Pieces.sideOf(a))
            }
        }

        return when (movers.size) {
            1 -> Pieces.otherSide(movers.first())
            2 -> previousTurn
            else -> {
                // 配对不出：吃子动画中间帧——只有被吃子消失（left 唯一阵营）
                // 且数量确实减少。若被吃那方正是 otherSide(previousTurn)，
                // 说明 previousTurn 刚吃掉它，轮次翻转；否则维持不变，
                // 等下一帧稳定终局再定，不把中间帧固化为轮次结论。
                val captured = after.pieceCount() < before.pieceCount()
                val leftSides = left.map { Pieces.sideOf(before.at(it)) }.toSet()
                if (captured &&
                    leftSides.size == 1 &&
                    leftSides.first() == Pieces.otherSide(previousTurn)
                ) {
                    Pieces.otherSide(previousTurn)
                } else {
                    previousTurn
                }
            }
        }
    }
}
