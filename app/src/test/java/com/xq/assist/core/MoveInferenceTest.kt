package com.xq.assist.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * 两步同帧时的顺序定向：两步互不干扰时两种顺序终局相同，必须用
 * 上一手轮走方决定谁先走，否则黑先的场景会被误判为红先、轮次判反。
 */
class MoveInferenceTest {

    private fun board(vararg placements: Triple<Int, Int, Int>): Board {
        // 合法性校验需要双方将/帅在场且不照面；补在两端安全位置，
        // 不与测试棋子重叠（测试棋子用边列 (0,*) 与 (8,*)）。
        val withKings = placements.toList() + listOf(
            Triple(4, 0, Pieces.pieceOf(Pieces.BLACK, Pieces.KING)),
            Triple(3, 9, Pieces.pieceOf(Pieces.RED, Pieces.KING)),
        )
        return Board.of(withKings)
    }

    private val redRook = Pieces.pieceOf(Pieces.RED, Pieces.ROOK)
    private val blackRook = Pieces.pieceOf(Pieces.BLACK, Pieces.ROOK)

    @Test
    fun `黑方先走的两步按预期轮走方解释`() {
        val before = board(Triple(0, 0, blackRook), Triple(8, 9, redRook))
        val blackMove = Move.of(0, 0, 0, 1)
        val redMove = Move.of(8, 9, 8, 8)
        val after = Rules.makeMove(Rules.makeMove(before, blackMove), redMove)

        val inferred = MoveInference.infer(before, after, Pieces.BLACK)
        assertNotNull(inferred)
        assertEquals(listOf(blackMove, redMove), inferred)
    }

    @Test
    fun `红方先走时优先红方不影响结果`() {
        val before = board(Triple(0, 0, blackRook), Triple(8, 9, redRook))
        val blackMove = Move.of(0, 0, 0, 1)
        val redMove = Move.of(8, 9, 8, 8)
        val after = Rules.makeMove(Rules.makeMove(before, redMove), blackMove)

        val inferred = MoveInference.infer(before, after, Pieces.RED)
        assertNotNull(inferred)
        assertEquals(listOf(redMove, blackMove), inferred)
    }

    @Test
    fun `一步吃子可被反推`() {
        val blackPawn = Pieces.pieceOf(Pieces.BLACK, Pieces.PAWN)
        val before = board(Triple(0, 0, redRook), Triple(0, 1, blackPawn))
        val move = Move.of(0, 0, 0, 1)
        val after = Rules.makeMove(before, move)
        assertEquals(listOf(move), MoveInference.infer(before, after, Pieces.RED))
    }

    @Test
    fun `吃子加回吃两步按先行方解释`() {
        val blackPawn = Pieces.pieceOf(Pieces.BLACK, Pieces.PAWN)
        val before = board(
            Triple(0, 0, redRook),
            Triple(0, 1, blackPawn),
            Triple(0, 2, blackRook),
        )
        // 红车吃黑卒，黑车立刻沿同列回吃红车：两步同列、终局只剩黑车。
        val redEat = Move.of(0, 0, 0, 1)
        val blackRecapture = Move.of(0, 2, 0, 1)
        val after = Rules.makeMove(
            Rules.makeMove(before, redEat),
            blackRecapture,
        )
        assertEquals(
            listOf(redEat, blackRecapture),
            MoveInference.infer(before, after, Pieces.RED),
        )
    }
}
