package com.xq.assist.core

/** 中文记谱（移植自 xq/core/notation.py）。 */
object Notation {
    private val CN_NUM = arrayOf(
        "零", "一", "二", "三", "四", "五", "六", "七", "八", "九", "十",
    )

    private fun cn(n: Int): String =
        if (n in CN_NUM.indices) CN_NUM[n] else n.toString()

    /**
     * 生成中文着法，如「炮八进二」。
     *
     * @param board 走子**之前**的棋盘
     */
    fun notate(board: Board, move: Move): String {
        val piece = board.at(move.from)
        if (piece == Pieces.EMPTY) return ""

        val red = Pieces.sideOf(piece) == Pieces.RED
        val name = Pieces.pieceName(piece)
        val pt = Pieces.typeOf(piece)

        fun fileOf(x: Int): Int = if (red) Board.COLS - x else x + 1

        val fromCol = fileOf(move.fromX)
        val toCol = fileOf(move.toX)

        fun num(value: Int): String = if (red) cn(value) else value.toString()

        val action = when {
            move.fromY == move.toY -> "平"
            red -> if (move.toY < move.fromY) "进" else "退"
            else -> if (move.toY > move.fromY) "进" else "退"
        }

        val isLinear = pt == Pieces.ROOK || pt == Pieces.CANNON ||
            pt == Pieces.PAWN || pt == Pieces.KING
        val number = if (action == "平" || !isLinear) toCol else
            kotlin.math.abs(move.toY - move.fromY)

        // 同列同类棋子的 前/中/后（基于落子前的棋盘）。
        //
        // 车/马/炮/士/象同列最多 2 个，只有兵/卒会超过 3 个：4 个同列时
        // 中间两位若都写「中」，记谱就失去区分度（标准写法是 前/二/三/后）。
        val sameColumn = ArrayList<Int>()
        for (y in 0 until Board.ROWS) {
            val other = board.at(move.fromX, y)
            if (other != Pieces.EMPTY && other == piece) sameColumn.add(y)
        }
        val prefix: String
        if (sameColumn.size >= 2) {
            sameColumn.sort()
            val ordered = if (red) sameColumn else sameColumn.reversed()
            val rank = ordered.indexOf(move.fromY)
            val last = ordered.size - 1
            prefix = when {
                // 只有两个时用「前/后」，三个时用「前/中/后」，
                // 四个及以上中间位用序数（二、三……）区分。
                rank == 0 -> "前"
                rank == last -> "后"
                ordered.size == 3 -> "中"
                else -> num(rank + 1)
            }
        } else {
            prefix = ""
        }

        return if (prefix.isNotEmpty()) {
            "$prefix$name$action${num(number)}"
        } else {
            "$name${num(fromCol)}$action${num(number)}"
        }
    }
}
