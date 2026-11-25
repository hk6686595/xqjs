package com.xq.assist.core

/**
 * 棋子与阵营基础常量（移植自 xq/core/pieces.py）。
 *
 * 0 空；1..7 红（帅仕相马车炮兵）；9..15 黑（同序 +8）。
 */
object Pieces {
    const val RED = 0
    const val BLACK = 1

    const val EMPTY = 0
    const val KING = 1
    const val ADVISOR = 2
    const val ELEPHANT = 3
    const val HORSE = 4
    const val ROOK = 5
    const val CANNON = 6
    const val PAWN = 7

    private const val BLACK_OFFSET = 8

    private val CODE = arrayOf(
        null, "rk", "ra", "re", "rh", "rr", "rc", "rp", null,
        "bk", "ba", "be", "bh", "br", "bc", "bp",
    )

    private val NAMES = arrayOf(
        "", "帅", "仕", "相", "马", "车", "炮", "兵", "",
        "将", "士", "象", "马", "车", "炮", "卒",
    )

    fun otherSide(side: Int): Int = if (side == RED) BLACK else RED

    /** 空位调用无意义，但与原实现一致返回红。 */
    fun sideOf(piece: Int): Int = if (piece >= BLACK_OFFSET) BLACK else RED

    fun typeOf(piece: Int): Int = piece and 7

    fun pieceOf(side: Int, type: Int): Int =
        if (side == BLACK) type + BLACK_OFFSET else type

    fun code(piece: Int): String? =
        if (piece in 1..15) CODE[piece] else null

    fun pieceFromCode(text: String): Int {
        val i = CODE.indexOf(text)
        require(i > 0) { "未知棋子编码：$text" }
        return i
    }

    fun pieceName(piece: Int): String =
        if (piece in 1..15) NAMES[piece] else ""
}
