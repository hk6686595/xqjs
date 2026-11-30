package com.xq.assist.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 增量识别的走法反推：差异必须能被 1–2 步合法着法解释。
 */
class MoveInferenceTest {

    @Test
    fun `相同局面返回空列表`() {
        val board = Board.initial()
        assertEquals(emptyList<Move>(), MoveInference.infer(board, Board.initial()))
    }

    @Test
    fun `一步走子可以被反推`() {
        val before = Board.initial()
        val move = Move.of(0, 6, 0, 5) // 红兵九进一
        val after = Rules.makeMove(before, move)
        assertEquals(listOf(move), MoveInference.infer(before, after))
    }

    @Test
    fun `两步走子可以被反推`() {
        val start = Board.initial()
        val red = Move.of(0, 6, 0, 5)
        val mid = Rules.makeMove(start, red)
        val black = Move.of(0, 3, 0, 4)
        val end = Rules.makeMove(mid, black)

        val moves = MoveInference.infer(start, end)
        assertEquals(listOf(red, black), moves)
    }

    @Test
    fun `局面被随意改动时无法反推`() {
        val start = Board.initial()
        val broken = start.copy().apply {
            // 把黑将挪到一个合法着法解释不了的位置，同时不改动其他子。
            set(4, 0, Pieces.EMPTY)
            set(3, 0, Pieces.pieceOf(Pieces.BLACK, Pieces.KING))
        }
        assertNull(MoveInference.infer(start, broken))
    }

    @Test
    fun `吃子同样可以被反推`() {
        // 红车吃黑卒：先摆一个红车与黑卒相邻的局面。
        // 将帅不要放在同一列（照面会让红方根本没有合法着法）。
        val board = Board()
        board.set(3, 0, Pieces.pieceOf(Pieces.BLACK, Pieces.KING))
        board.set(4, 9, Pieces.pieceOf(Pieces.RED, Pieces.KING))
        board.set(0, 5, Pieces.pieceOf(Pieces.RED, Pieces.ROOK))
        board.set(0, 3, Pieces.pieceOf(Pieces.BLACK, Pieces.PAWN))

        val capture = Move.of(0, 5, 0, 3)
        val after = Rules.makeMove(board, capture)
        assertEquals(listOf(capture), MoveInference.infer(board, after))
    }
}
