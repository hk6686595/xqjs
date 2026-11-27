package com.xq.assist.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 规则内核回归。
 *
 * 这些用例都跑在真实棋盘上，不依赖 Android：`Board / Rules / Fen` 是纯 Kotlin。
 */
class RulesTest {

    private fun place(board: Board, x: Int, y: Int, piece: Int) {
        board.set(x, y, piece)
    }

    private fun red(type: Int) = Pieces.pieceOf(Pieces.RED, type)
    private fun black(type: Int) = Pieces.pieceOf(Pieces.BLACK, type)

    /** 两个将帅各归九宫的最小盘面。红帅放 (4,9) 中路，方便构造纵向将军。 */
    private fun kingsOnly(): Board = Board().apply {
        set(4, 0, black(Pieces.KING))
        set(4, 9, red(Pieces.KING))
    }

    /** 走法是否合规；`pieceType` 由起点棋子推出，避免用例里重复写。 */
    private fun canMove(
        board: Board, fromX: Int, fromY: Int, toX: Int, toY: Int,
    ): Boolean {
        val from = Board.index(fromX, fromY)
        val piece = board.at(from)
        if (piece == Pieces.EMPTY) return false
        return Rules.canPieceMove(
            board, from, Board.index(toX, toY),
            Pieces.sideOf(piece), Pieces.typeOf(piece),
        )
    }

    @Test
    fun `开局红方合法着法数是 44`() {
        // 中国象棋标准值：红方开局共 44 个合法着法（车 2×2 + 马 2×2 +
        // 炮 2×(7+7) + 兵 5）。这个数字同时钉住 genLegalMoves / hasLegalMoves /
        // isLegalMove 三者的一致性。
        val board = Board.initial()
        val moves = Rules.genLegalMoves(board, Pieces.RED)
        assertEquals(44, moves.size)
        assertTrue(Rules.hasLegalMoves(board, Pieces.RED))
        assertTrue(Rules.hasLegalMoves(board, Pieces.BLACK))
        // 每个生成的着法都必须被 isLegalMove 认可。
        for (m in moves) {
            assertTrue("$m 应当合法", Rules.isLegalMove(board, m, Pieces.RED))
        }
    }

    @Test
    fun `将帅照面必须被识别`() {
        val facing = Board().apply {
            set(4, 0, black(Pieces.KING))
            set(4, 9, red(Pieces.KING))
        }
        assertTrue("同列无遮拦应当判照面", Rules.kingsFace(facing))
        assertTrue("隔一行仍照面", Rules.kingsFace(Board().apply {
            set(4, 0, black(Pieces.KING))
            set(4, 8, red(Pieces.KING))
        }))
        assertFalse("不同列不算照面", Rules.kingsFace(Board().apply {
            set(4, 0, black(Pieces.KING))
            set(3, 9, red(Pieces.KING))
        }))
    }

    @Test
    fun `被将军时不能走出送将的着法`() {
        // 红帅 (4,9)，黑车 (4,5) 沿中路将军，中间 (4,6..8) 全空。
        // 红车放在 (0,8)：既不挡将军，又能横走到 (4,8) 去挡。
        val board = kingsOnly()
        place(board, 4, 5, black(Pieces.ROOK))
        place(board, 0, 8, red(Pieces.ROOK))
        assertTrue("红帅正在被将军", Rules.isInCheck(board, Pieces.RED))
        // 红车横着挪到 (1,8)：仍不挡，红帅继续被将 → 非法。
        assertFalse(
            "送将的着法必须非法",
            Rules.isLegalMove(board, Move.of(0, 8, 1, 8), Pieces.RED),
        )
        // 红车横走到 (4,8)，挡在黑车与红帅之间 → 合法。
        assertTrue(
            "挡住将军的着法必须合法",
            Rules.isLegalMove(board, Move.of(0, 8, 4, 8), Pieces.RED),
        )
    }

    @Test
    fun `马腿被蹩住时不能跳`() {
        val board = kingsOnly()
        place(board, 4, 5, red(Pieces.HORSE))
        // 蹩马腿：向上跳需要 (4,4) 为空。
        place(board, 4, 4, black(Pieces.PAWN))
        assertFalse("马腿被蹩，不能跳到 (3,3)", canMove(board, 4, 5, 3, 3))
        assertFalse("马腿被蹩，不能跳到 (5,3)", canMove(board, 4, 5, 5, 3))
        assertTrue("向左的落点 (2,4) 不受 (4,4) 影响", canMove(board, 4, 5, 2, 4))
    }

    @Test
    fun `象眼被塞住时不能飞`() {
        val board = kingsOnly()
        place(board, 2, 9, red(Pieces.ELEPHANT))
        // 塞象眼：(3,8) 是 (2,9)->(4,7) 的田字中心。
        place(board, 3, 8, black(Pieces.PAWN))
        assertFalse("象眼被塞，不能飞到 (4,7)", canMove(board, 2, 9, 4, 7))
    }

    @Test
    fun `象不能过河`() {
        assertFalse(
            "象不能站在河对岸的 (4,3)",
            Rules.piecePlacementLegal(red(Pieces.ELEPHANT), 4, 3),
        )
        assertTrue(
            "象可以站在自己这侧的 (4,7)",
            Rules.piecePlacementLegal(red(Pieces.ELEPHANT), 4, 7),
        )
    }

    @Test
    fun `炮吃子必须隔一个炮架 不吃子必须不隔`() {
        val board = kingsOnly()
        place(board, 0, 5, red(Pieces.CANNON))
        place(board, 0, 3, black(Pieces.PAWN)) // 炮架
        place(board, 0, 1, black(Pieces.ROOK)) // 目标
        assertTrue("隔一个子可以吃", canMove(board, 0, 5, 0, 1))
        assertFalse("不隔子不能吃", canMove(board, 0, 5, 0, 3))
        assertTrue("不隔子可以走空格", canMove(board, 0, 5, 0, 4))
        assertFalse("隔子不能走空格", canMove(board, 0, 5, 0, 2))
    }

    @Test
    fun `兵过河后才能横走`() {
        // 红方过河线是 y<=4：兵在 (0,4) 已过河，在 (0,5)/(0,6) 还没过河。
        val crossed = kingsOnly()
        place(crossed, 0, 4, red(Pieces.PAWN))
        assertTrue("过河兵可以横走", canMove(crossed, 0, 4, 1, 4))
        assertTrue("过河兵可以向前", canMove(crossed, 0, 4, 0, 3))
        assertFalse("过河兵不能后退", canMove(crossed, 0, 4, 0, 5))

        val home = kingsOnly()
        place(home, 0, 6, red(Pieces.PAWN))
        assertFalse("未过河的兵不能横走", canMove(home, 0, 6, 1, 6))
        assertTrue("未过河的兵可以向前", canMove(home, 0, 6, 0, 5))
        assertFalse("兵不能后退", canMove(home, 0, 6, 0, 7))
    }

    @Test
    fun `士和将都不能出九宫`() {
        assertTrue(Rules.inPalace(Pieces.RED, 4, 9))
        assertTrue(Rules.inPalace(Pieces.RED, 3, 7))
        assertFalse("红方九宫是 y=7..9，(3,6) 在宫外", Rules.inPalace(Pieces.RED, 3, 6))
        assertTrue(Rules.inPalace(Pieces.BLACK, 4, 0))
        assertTrue("黑方九宫是 y=0..2，(4,2) 在宫内", Rules.inPalace(Pieces.BLACK, 4, 2))
        assertFalse("黑方 (4,3) 在宫外", Rules.inPalace(Pieces.BLACK, 4, 3))
        assertFalse(
            "士不能走到九宫外",
            Rules.piecePlacementLegal(red(Pieces.ADVISOR), 2, 9),
        )
    }
}

/** FEN 序列化/解析。`parse` 此前是从未被调用的死代码，round-trip 没有任何验证。 */
class FenTest {

    @Test
    fun `开局 FEN 与 Board initial 必须一致`() {
        assertEquals(
            "rnbakabnr/9/1c5c1/p1p1p1p1p/9/9/P1P1P1P1P/1C5C1/9/RNBAKABNR w - - 0 1",
            Fen.serialize(Board.initial(), Pieces.RED),
        )
    }

    @Test
    fun `Fen INITIAL 由 Board initial 派生 不会各写一份`() {
        // INITIAL 现在是 serialize(Board.initial(), RED)，这条断言防的是
        // 「有人把它改回手写常量」——那会重新变成两份互相漂移的真相。
        assertEquals(Fen.serialize(Board.initial(), Pieces.RED), Fen.INITIAL)
    }

    @Test
    fun `FEN round-trip 可靠还原棋盘与走子方`() {
        for (side in listOf(Pieces.RED, Pieces.BLACK)) {
            val text = Fen.serialize(Board.initial(), side)
            val parsed = Fen.parse(text)
            assertNotNull("$text 应当能解析", parsed)
            assertEquals("棋盘必须完全还原", Board.initial(), parsed!!.board)
            assertEquals("走子方必须还原", side, parsed.sideToMove)
        }
    }

    @Test
    fun `空盘 FEN 可以被解析`() {
        val empty = Board()
        val text = Fen.serialize(empty, Pieces.RED)
        assertEquals("9/9/9/9/9/9/9/9/9/9 w - - 0 1", text)
        assertEquals(empty, Fen.parse(text)!!.board)
    }

    @Test
    fun `playableReason 拦掉双方同时被将军`() {
        // 一步棋不可能同时将军两边，这种盘面一定是识别错了。
        val board = Board()
        board.set(4, 0, Pieces.pieceOf(Pieces.BLACK, Pieces.KING))
        board.set(4, 9, Pieces.pieceOf(Pieces.RED, Pieces.KING))
        // 黑车沿底线横向将军红帅。
        board.set(0, 9, Pieces.pieceOf(Pieces.BLACK, Pieces.ROOK))
        // 红车沿中路竖向将军黑将。
        board.set(4, 5, Pieces.pieceOf(Pieces.RED, Pieces.ROOK))

        assertTrue("红帅被将", Rules.isInCheck(board, Pieces.RED))
        assertTrue("黑将被将", Rules.isInCheck(board, Pieces.BLACK))
        val reason = Fen.playableReason(board)
        assertNotNull("双方同时被将军必须被判为不可开局", reason)
        assertTrue("原因应指认同时被将军：$reason", reason!!.contains("同时被将军"))
    }

    @Test
    fun `正常开局局面可以开局`() {
        assertNull(Fen.playableReason(Board.initial()))
        assertTrue(Fen.isPlayablePosition(Board.initial()))
    }

    @Test
    fun `缺少将帅的局面不可开局`() {
        val noBlackKing = Board.initial()
        noBlackKing.set(4, 0, Pieces.EMPTY)
        assertNotNull(Fen.playableReason(noBlackKing))
    }
}
