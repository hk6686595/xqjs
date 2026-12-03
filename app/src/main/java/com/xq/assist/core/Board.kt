package com.xq.assist.core

/**
 * 9 列 × 10 行棋盘（移植自 xq/core/board.py）。
 *
 * index = y * 9 + x；y=0 为黑方底线（屏幕上方），y=9 为红方底线。
 */
class Board(val cells: IntArray = IntArray(SIZE)) {

    companion object {
        const val COLS = 9
        const val ROWS = 10
        const val SIZE = COLS * ROWS

        fun index(x: Int, y: Int): Int = y * COLS + x
        fun xOf(idx: Int): Int = idx % COLS
        fun yOf(idx: Int): Int = idx / COLS
        fun inBoard(x: Int, y: Int): Boolean = x in 0 until COLS && y in 0 until ROWS

        fun empty(): Board = Board()

        fun initial(): Board {
            val b = Board()
            val back = intArrayOf(
                Pieces.ROOK, Pieces.HORSE, Pieces.ELEPHANT,
                Pieces.ADVISOR, Pieces.KING, Pieces.ADVISOR,
                Pieces.ELEPHANT, Pieces.HORSE, Pieces.ROOK,
            )
            for (x in 0 until COLS) {
                b.cells[index(x, 0)] = Pieces.pieceOf(Pieces.BLACK, back[x])
                b.cells[index(x, 9)] = Pieces.pieceOf(Pieces.RED, back[x])
            }
            b.cells[index(1, 2)] = Pieces.pieceOf(Pieces.BLACK, Pieces.CANNON)
            b.cells[index(7, 2)] = Pieces.pieceOf(Pieces.BLACK, Pieces.CANNON)
            b.cells[index(1, 7)] = Pieces.pieceOf(Pieces.RED, Pieces.CANNON)
            b.cells[index(7, 7)] = Pieces.pieceOf(Pieces.RED, Pieces.CANNON)
            for (x in 0 until COLS step 2) {
                b.cells[index(x, 3)] = Pieces.pieceOf(Pieces.BLACK, Pieces.PAWN)
                b.cells[index(x, 6)] = Pieces.pieceOf(Pieces.RED, Pieces.PAWN)
            }
            return b
        }

        fun of(placements: List<Triple<Int, Int, Int>>): Board {
            val b = Board()
            for ((x, y, piece) in placements) b.cells[index(x, y)] = piece
            return b
        }
    }

    fun at(idx: Int): Int = cells[idx]
    fun at(x: Int, y: Int): Int = cells[index(x, y)]

    fun set(x: Int, y: Int, piece: Int) {
        cells[index(x, y)] = piece
    }

    fun setAt(idx: Int, piece: Int) {
        cells[idx] = piece
    }

    fun copy(): Board = Board(cells.copyOf())

    fun findKing(side: Int): Int {
        for (i in cells.indices) {
            val p = cells[i]
            if (p != Pieces.EMPTY &&
                Pieces.sideOf(p) == side &&
                Pieces.typeOf(p) == Pieces.KING
            ) {
                return i
            }
        }
        return -1
    }

    fun pieceCount(): Int = cells.count { it != Pieces.EMPTY }

    override fun toString(): String {
        val sb = StringBuilder()
        for (y in 0 until ROWS) {
            for (x in 0 until COLS) {
                sb.append(Pieces.code(at(x, y)) ?: ".")
                sb.append(' ')
            }
            sb.append('\n')
        }
        return sb.toString()
    }

    override fun equals(other: Any?): Boolean =
        other is Board && cells.contentEquals(other.cells)

    override fun hashCode(): Int = cells.contentHashCode()
}

/** 一步棋，from/to 都是 0..89 的格子索引。 */
data class Move(val from: Int, val to: Int) {
    val fromX: Int get() = Board.xOf(from)
    val fromY: Int get() = Board.yOf(from)
    val toX: Int get() = Board.xOf(to)
    val toY: Int get() = Board.yOf(to)

    companion object {
        fun of(x1: Int, y1: Int, x2: Int, y2: Int): Move =
            Move(Board.index(x1, y1), Board.index(x2, y2))
    }
}
