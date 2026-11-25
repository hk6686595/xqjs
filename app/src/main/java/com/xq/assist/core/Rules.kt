package com.xq.assist.core

/**
 * 中国象棋规则内核（移植自 xq/core/rules.py）。
 *
 * 保留的关键细节：
 * - 炮吃子必须恰好隔一个炮架，不吃子时不能越子；
 * - 马腿取长边方向的中点，象眼取田字中心；
 * - 相/象不过河；
 * - 兵/卒以起点判断是否过河，永不后退；
 * - 将帅照面视为双方同时被将。
 */
object Rules {

    const val NATURAL_LIMIT_HALF_MOVES = 120

    private val LINES = arrayOf(
        intArrayOf(1, 0), intArrayOf(-1, 0), intArrayOf(0, 1), intArrayOf(0, -1),
    )

    private val HORSE_OFFSETS = arrayOf(
        intArrayOf(1, 2), intArrayOf(2, 1), intArrayOf(2, -1), intArrayOf(1, -2),
        intArrayOf(-1, -2), intArrayOf(-2, -1), intArrayOf(-2, 1), intArrayOf(-1, 2),
    )

    private val ELEPHANT_POINTS = arrayOf(
        // RED
        setOf(
            2 to 9, 6 to 9, 0 to 7, 4 to 7, 8 to 7, 2 to 5, 6 to 5,
        ),
        // BLACK
        setOf(
            2 to 0, 6 to 0, 0 to 2, 4 to 2, 8 to 2, 2 to 4, 6 to 4,
        ),
    )

    private val MAX_PIECE_COUNT = mapOf(
        Pieces.KING to 1,
        Pieces.ADVISOR to 2,
        Pieces.ELEPHANT to 2,
        Pieces.HORSE to 2,
        Pieces.ROOK to 2,
        Pieces.CANNON to 2,
        Pieces.PAWN to 5,
    )

    private val KIND_NAMES = mapOf(
        Pieces.KING to "帅/将",
        Pieces.ADVISOR to "仕/士",
        Pieces.ELEPHANT to "相/象",
        Pieces.HORSE to "马",
        Pieces.ROOK to "车",
        Pieces.CANNON to "炮",
        Pieces.PAWN to "兵/卒",
    )

    private fun sideName(side: Int) = if (side == Pieces.RED) "红" else "黑"

    fun inPalace(side: Int, x: Int, y: Int): Boolean {
        if (x < 3 || x > 5) return false
        return if (side == Pieces.RED) y in 7..9 else y in 0..2
    }

    fun pieceTypeLimit(kind: Int): Int = MAX_PIECE_COUNT[kind] ?: 99

    /**
     * 该交叉点是否是该方象/相的合法落点（共 7 个）。
     *
     * 识别时用它仲裁「象 vs 马」：象只能在固定点，马可以去任何地方。
     */
    fun isElephantPoint(side: Int, x: Int, y: Int): Boolean =
        (x to y) in ELEPHANT_POINTS[side]

    /** 单个棋子落点是否在合法区域（不考虑数量/照面）。 */
    fun piecePlacementLegal(piece: Int, x: Int, y: Int): Boolean {
        val side = Pieces.sideOf(piece)
        return when (Pieces.typeOf(piece)) {
            Pieces.KING, Pieces.ADVISOR -> inPalace(side, x, y)
            Pieces.ELEPHANT -> (x to y) in ELEPHANT_POINTS[side]
            Pieces.PAWN -> if (side == Pieces.RED) y <= 6 else y >= 3
            else -> true
        }
    }

    /** 棋子是否落在合法区域；返回第一个原因或 null。 */
    fun invalidPlacement(board: Board): String? {
        val counts = Array(2) { HashMap<Int, Int>() }
        for (idx in board.cells.indices) {
            val piece = board.cells[idx]
            if (piece == Pieces.EMPTY) continue
            val side = Pieces.sideOf(piece)
            val kind = Pieces.typeOf(piece)
            val x = Board.xOf(idx)
            val y = Board.yOf(idx)
            counts[side][kind] = (counts[side][kind] ?: 0) + 1

            if ((kind == Pieces.KING || kind == Pieces.ADVISOR) &&
                !inPalace(side, x, y)
            ) {
                return "${sideName(side)}方${KIND_NAMES[kind]}在九宫之外"
            }
            if (kind == Pieces.ELEPHANT && (x to y) !in ELEPHANT_POINTS[side]) {
                return "${sideName(side)}方${KIND_NAMES[kind]}在非法位置"
            }
            if (kind == Pieces.PAWN) {
                if (side == Pieces.RED && y > 6) return "红兵退到了己方底线后"
                if (side == Pieces.BLACK && y < 3) return "黑卒退到了己方底线后"
            }
        }
        for (side in intArrayOf(Pieces.RED, Pieces.BLACK)) {
            for ((kind, limit) in MAX_PIECE_COUNT) {
                val n = counts[side][kind] ?: 0
                if (n > limit) {
                    return "${sideName(side)}方${KIND_NAMES[kind]}数量超过 $limit"
                }
            }
        }
        return null
    }

    private fun sign(n: Int): Int = if (n > 0) 1 else if (n < 0) -1 else 0

    /** 同列/同行两点之间的棋子数；不在直线返回 -1。 */
    private fun countBetween(board: Board, from: Int, to: Int): Int {
        val fx = Board.xOf(from)
        val fy = Board.yOf(from)
        val tx = Board.xOf(to)
        val ty = Board.yOf(to)
        if (fx != tx && fy != ty) return -1
        val dx = sign(tx - fx)
        val dy = sign(ty - fy)
        var x = fx + dx
        var y = fy + dy
        var count = 0
        while (x != tx || y != ty) {
            if (board.at(x, y) != Pieces.EMPTY) count++
            x += dx
            y += dy
        }
        return count
    }

    /** 单个棋子的走法是否合规（不考虑走后是否送将）。 */
    fun canPieceMove(
        board: Board, from: Int, to: Int, side: Int, pieceType: Int,
    ): Boolean {
        if (from == to) return false
        val fx = Board.xOf(from)
        val fy = Board.yOf(from)
        val tx = Board.xOf(to)
        val ty = Board.yOf(to)
        if (!Board.inBoard(tx, ty)) return false

        val target = board.at(to)
        if (target != Pieces.EMPTY && Pieces.sideOf(target) == side) return false

        val dx = tx - fx
        val dy = ty - fy
        val adx = kotlin.math.abs(dx)
        val ady = kotlin.math.abs(dy)

        when (pieceType) {
            Pieces.ROOK -> {
                if (dx != 0 && dy != 0) return false
                return countBetween(board, from, to) == 0
            }
            Pieces.CANNON -> {
                if (dx != 0 && dy != 0) return false
                val between = countBetween(board, from, to)
                return if (target != Pieces.EMPTY) between == 1 else between == 0
            }
            Pieces.HORSE -> {
                if (!((adx == 1 && ady == 2) || (adx == 2 && ady == 1))) return false
                val legX = if (adx == 2) fx + dx / 2 else fx
                val legY = if (ady == 2) fy + dy / 2 else fy
                return board.at(legX, legY) == Pieces.EMPTY
            }
            Pieces.ELEPHANT -> {
                if (adx != 2 || ady != 2) return false
                val crossed = if (side == Pieces.RED) ty < 5 else ty >= 5
                if (crossed) return false
                return board.at(fx + dx / 2, fy + dy / 2) == Pieces.EMPTY
            }
            Pieces.ADVISOR -> {
                if (adx != 1 || ady != 1) return false
                return inPalace(side, tx, ty)
            }
            Pieces.KING -> {
                if (adx + ady != 1) return false
                return inPalace(side, tx, ty)
            }
            Pieces.PAWN -> {
                val forward = if (side == Pieces.RED) -1 else 1
                val crossed = if (side == Pieces.RED) fy <= 4 else fy >= 5
                if (dy == forward && dx == 0) return true
                if (crossed && dy == 0 && adx == 1) return true
                return false
            }
        }
        return false
    }

    fun kingsFace(board: Board): Boolean {
        val redKing = board.findKing(Pieces.RED)
        val blackKing = board.findKing(Pieces.BLACK)
        if (redKing < 0 || blackKing < 0) return false
        val x = Board.xOf(redKing)
        if (x != Board.xOf(blackKing)) return false
        val y1 = Board.yOf(redKing)
        val y2 = Board.yOf(blackKing)
        val low = minOf(y1, y2)
        val high = maxOf(y1, y2)
        for (y in low + 1 until high) {
            if (board.at(x, y) != Pieces.EMPTY) return false
        }
        return true
    }

    /** 全盘扫描版：某方是否被将军（含照面、老将被吃）。 */
    fun isInCheck(board: Board, side: Int): Boolean {
        if (kingsFace(board)) return true
        val king = board.findKing(side)
        if (king < 0) return true
        val opponent = Pieces.otherSide(side)
        for (y in 0 until Board.ROWS) {
            for (x in 0 until Board.COLS) {
                val piece = board.at(x, y)
                if (piece == Pieces.EMPTY || Pieces.sideOf(piece) != opponent) continue
                if (canPieceMove(
                        board, Board.index(x, y), king, opponent, Pieces.typeOf(piece),
                    )
                ) {
                    return true
                }
            }
        }
        return false
    }

    fun makeMove(board: Board, move: Move): Board {
        val next = board.copy()
        next.setAt(move.to, board.at(move.from))
        next.setAt(move.from, Pieces.EMPTY)
        return next
    }

    /** 从将/帅反向找攻击者，语义与 isInCheck 一致但更快。 */
    fun isAttacked(board: Board, side: Int): Boolean {
        if (kingsFace(board)) return true
        val king = board.findKing(side)
        if (king < 0) return true
        val opponent = Pieces.otherSide(side)
        val kx = Board.xOf(king)
        val ky = Board.yOf(king)

        for (dir in LINES) {
            val dx = dir[0]
            val dy = dir[1]
            var x = kx + dx
            var y = ky + dy
            var distance = 1
            var screenFound = false
            while (Board.inBoard(x, y)) {
                val p = board.at(x, y)
                if (p != Pieces.EMPTY) {
                    val isOpponent = Pieces.sideOf(p) == opponent
                    if (!screenFound) {
                        if (isOpponent) {
                            when (Pieces.typeOf(p)) {
                                Pieces.ROOK -> return true
                                Pieces.KING -> if (distance == 1) return true
                                Pieces.PAWN -> {
                                    if (distance == 1) {
                                        val forward = if (opponent == Pieces.RED) -1 else 1
                                        val forwardAttack = dy == -forward && dx == 0
                                        val crossed = if (opponent == Pieces.RED) {
                                            y <= 4
                                        } else {
                                            y >= 5
                                        }
                                        if (forwardAttack || (dy == 0 && crossed)) return true
                                    }
                                }
                            }
                        }
                        screenFound = true
                    } else {
                        if (isOpponent && Pieces.typeOf(p) == Pieces.CANNON) return true
                        break
                    }
                }
                x += dx
                y += dy
                distance++
            }
        }

        for (off in HORSE_OFFSETS) {
            val dx = off[0]
            val dy = off[1]
            val hx = kx + dx
            val hy = ky + dy
            if (!Board.inBoard(hx, hy)) continue
            val p = board.at(hx, hy)
            if (p == Pieces.EMPTY || Pieces.sideOf(p) != opponent) continue
            if (Pieces.typeOf(p) != Pieces.HORSE) continue
            val legX = if (kotlin.math.abs(dx) == 2) hx - dx / 2 else hx
            val legY = if (kotlin.math.abs(dy) == 2) hy - dy / 2 else hy
            if (board.at(legX, legY) == Pieces.EMPTY) return true
        }
        return false
    }

    /** 单个着法是否完全合法（含走后不送将）。引擎返回的着法必须过这一关。 */
    fun isLegalMove(board: Board, move: Move, side: Int): Boolean {
        if (!Board.inBoard(move.fromX, move.fromY) ||
            !Board.inBoard(move.toX, move.toY)
        ) {
            return false
        }
        val piece = board.at(move.from)
        if (piece == Pieces.EMPTY || Pieces.sideOf(piece) != side) return false
        if (!canPieceMove(board, move.from, move.to, side, Pieces.typeOf(piece))) {
            return false
        }
        return !isAttacked(makeMove(board, move), side)
    }

    fun genLegalMoves(board: Board, side: Int): List<Move> {
        val moves = ArrayList<Move>()
        for (from in 0 until Board.SIZE) {
            val piece = board.at(from)
            if (piece == Pieces.EMPTY || Pieces.sideOf(piece) != side) continue
            val pt = Pieces.typeOf(piece)
            for (to in 0 until Board.SIZE) {
                if (to == from) continue
                if (!canPieceMove(board, from, to, side, pt)) continue
                if (isAttacked(makeMove(board, Move(from, to)), side)) continue
                moves.add(Move(from, to))
            }
        }
        return moves
    }

    fun hasLegalMoves(board: Board, side: Int): Boolean {
        for (from in 0 until Board.SIZE) {
            val piece = board.at(from)
            if (piece == Pieces.EMPTY || Pieces.sideOf(piece) != side) continue
            val pt = Pieces.typeOf(piece)
            for (to in 0 until Board.SIZE) {
                if (to == from) continue
                if (!canPieceMove(board, from, to, side, pt)) continue
                if (!isAttacked(makeMove(board, Move(from, to)), side)) return true
            }
        }
        return false
    }
}
