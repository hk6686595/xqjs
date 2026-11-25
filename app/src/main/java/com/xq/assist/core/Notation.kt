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

        // 同列同类棋子的 前/中/后（基于落子前的棋盘）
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
            prefix = when (rank) {
                0 -> "前"
                ordered.size - 1 -> "后"
                else -> "中"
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
