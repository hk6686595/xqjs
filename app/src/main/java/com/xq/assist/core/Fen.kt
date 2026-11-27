package com.xq.assist.core

/**
 * 中国象棋 FEN（移植自 xq/core/fen.py）。
 *
 * 黑方底线在前、红方底线在后；红大写黑小写；士=A、相=B、马=N。
 * 走子方 `w` 为红、`b` 为黑；后三段固定 `- - 0 1`。
 */
object Fen {

    /**
     * 开局 FEN。
     *
     * 由 [Board.initial] 序列化得到，**不再手写字符串**：过去这里和
     * `Board.initial()` 各写了一份摆法，改了其中一处另一处会静默过期，
     * 而且没有任何测试能发现（单元测试里用 round-trip 断言钉住这一点）。
     */
    val INITIAL: String get() = serialize(Board.initial(), Pieces.RED)

    private val FEN_BY_TYPE = mapOf(
        Pieces.KING to "k",
        Pieces.ADVISOR to "a",
        Pieces.ELEPHANT to "b",
        Pieces.HORSE to "n",
        Pieces.ROOK to "r",
        Pieces.CANNON to "c",
        Pieces.PAWN to "p",
    )

    private val TYPE_BY_CHAR = mapOf(
        'k' to Pieces.KING,
        'a' to Pieces.ADVISOR,
        'b' to Pieces.ELEPHANT,
        'n' to Pieces.HORSE,
        'h' to Pieces.HORSE,
        'e' to Pieces.ELEPHANT,
        'r' to Pieces.ROOK,
        'c' to Pieces.CANNON,
        'p' to Pieces.PAWN,
    )

    data class Parsed(val board: Board, val sideToMove: Int)

    fun serialize(board: Board, sideToMove: Int): String {
        val rows = ArrayList<String>(Board.ROWS)
        for (y in 0 until Board.ROWS) {
            val sb = StringBuilder()
            var empty = 0
            for (x in 0 until Board.COLS) {
                val piece = board.at(x, y)
                if (piece == Pieces.EMPTY) {
                    empty++
                } else {
                    if (empty > 0) {
                        sb.append(empty)
                        empty = 0
                    }
                    val letter = FEN_BY_TYPE[Pieces.typeOf(piece)]!!
                    sb.append(
                        if (Pieces.sideOf(piece) == Pieces.RED) letter.uppercase() else letter,
                    )
                }
            }
            if (empty > 0) sb.append(empty)
            rows.add(sb.toString())
        }
        val side = if (sideToMove == Pieces.BLACK) "b" else "w"
        return "${rows.joinToString("/")} $side - - 0 1"
    }

    @Throws(IllegalArgumentException::class)
    fun parse(fen: String): Parsed {
        val trimmed = fen.trim()
        require(trimmed.isNotEmpty()) { "FEN 不能为空" }
        val parts = trimmed.split(Regex("\\s+"))
        require(parts.size >= 2) { "FEN 至少要包含局面与走子方" }

        val rows = parts[0].split("/")
        require(rows.size == Board.ROWS) { "FEN 行数应为 ${Board.ROWS}，实际 ${rows.size}" }

        val board = Board.empty()
        for ((y, row) in rows.withIndex()) {
            var x = 0
            for (ch in row) {
                if (ch.isDigit()) {
                    val skip = ch - '0'
                    require(skip in 1..9) { "FEN 空位数字非法：$ch" }
                    x += skip
                } else {
                    val type = TYPE_BY_CHAR[ch.lowercaseChar()]
                        ?: throw IllegalArgumentException("FEN 出现未知棋子：$ch")
                    require(x < Board.COLS) { "FEN 第 $y 行超出 ${Board.COLS} 列" }
                    val side = if (ch.isUpperCase()) Pieces.RED else Pieces.BLACK
                    board.set(x, y, Pieces.pieceOf(side, type))
                    x++
                }
            }
            require(x == Board.COLS) { "FEN 第 $y 行应为 ${Board.COLS} 列，实际 $x" }
        }

        val sideToken = parts[1].lowercase()
        val sideToMove = when (sideToken) {
            "w", "r" -> Pieces.RED
            "b" -> Pieces.BLACK
            else -> throw IllegalArgumentException("FEN 走子方非法：${parts[1]}")
        }
        return Parsed(board, sideToMove)
    }

    /** 局面不可开局时返回原因；合法返回 null。 */
    fun playableReason(board: Board): String? {
        if (board.findKing(Pieces.RED) < 0) return "缺少红帅"
        if (board.findKing(Pieces.BLACK) < 0) return "缺少黑将"

        var redKings = 0
        var blackKings = 0
        for (piece in board.cells) {
            if (piece != Pieces.EMPTY && Pieces.typeOf(piece) == Pieces.KING) {
                if (Pieces.sideOf(piece) == Pieces.RED) redKings++ else blackKings++
            }
        }
        if (redKings != 1) return "红帅数量异常：$redKings"
        if (blackKings != 1) return "黑将数量异常：$blackKings"
        if (Rules.kingsFace(board)) return "将帅照面"

        // 一步棋不可能同时将军两边，所以「双方同时被将军」在真实对局中
        // 不可能出现，是识别错误（通常是某颗子被认错或认到了相邻格）的
        // 强信号。这里必须拦掉，否则这种盘面会被当正常局面喂给引擎。
        val redCheck = Rules.isInCheck(board, Pieces.RED)
        val blackCheck = Rules.isInCheck(board, Pieces.BLACK)
        if (redCheck && blackCheck) return "双方同时被将军（棋盘识别有误）"

        return Rules.invalidPlacement(board)
    }

    fun isPlayablePosition(board: Board): Boolean = playableReason(board) == null
}
