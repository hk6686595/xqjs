package com.xq.assist.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 高亮标记判定回归：吃子动画中间帧双格有子时不能把被吃子当成走子方，
 * 落定后按像素多少猜起点也不可靠，必须用上一帧验证着法。
 *
 * 坐标：显示坐标与棋盘坐标一致（未翻转）时下标相同；翻转用例两者互为映射，
 * 棋子阵营随坐标转换保持。
 */
class MarkerTurnTest {

    private val minPixels = 18

    private fun board(vararg placements: Triple<Int, Int, Int>): Board {
        val withKings = placements.toList() + listOf(
            Triple(4, 0, Pieces.pieceOf(Pieces.BLACK, Pieces.KING)),
            Triple(3, 9, Pieces.pieceOf(Pieces.RED, Pieces.KING)),
        )
        return Board.of(withKings)
    }

    private fun markers(vararg cells: Pair<Int, Int>): IntArray {
        val out = IntArray(Board.SIZE)
        for ((idx, px) in cells) out[idx] = px
        return out
    }

    private val redRook = Pieces.pieceOf(Pieces.RED, Pieces.ROOK)
    private val blackPawn = Pieces.pieceOf(Pieces.BLACK, Pieces.PAWN)
    private val blackRook = Pieces.pieceOf(Pieces.BLACK, Pieces.ROOK)
    private val redPawn = Pieces.pieceOf(Pieces.RED, Pieces.PAWN)

    @Test
    fun `落定吃子：精确匹配优先，不受像素反序影响`() {
        // 红车吃黑卒：起点 (0,0) 在 after 已空、落点 (0,1) 已是红车。
        // 故意把被吃子原格的标记像素给更高，旧的像素排序会判反。
        val prev = board(Triple(0, 0, redRook), Triple(0, 1, blackPawn))
        val after = board(Triple(0, 1, redRook))
        val m = markers(
            Board.index(0, 0) to 100,
            Board.index(0, 1) to 60,
        )
        val r = MarkerTurn.mover(prev, after, m, false, Pieces.RED, minPixels)
        assertEquals(Pieces.RED, r?.mover)
        assertEquals(Board.index(0, 0), r?.from)
        assertEquals(Board.index(0, 1), r?.to)
    }

    @Test
    fun `吃子动画中间帧：双格有子，用上一帧合法性定向`() {
        // 动画中红车还在起点、黑卒还在落点，但已开始判定。
        // (0,1)->(0,0) 是黑卒后退，兵永不后退、且落点红车与黑卒不同阵营，
        // 两条打分都过不了；只有红车吃卒能通过。
        val prev = board(Triple(0, 0, redRook), Triple(0, 1, blackPawn))
        val after = prev.copy()
        val m = markers(
            Board.index(0, 1) to 200,
            Board.index(0, 0) to 40,
        )
        val r = MarkerTurn.mover(prev, after, m, false, Pieces.RED, minPixels)
        assertEquals(Pieces.RED, r?.mover)
        assertEquals(Board.index(0, 0), r?.from)
        assertEquals(Board.index(0, 1), r?.to)
    }

    @Test
    fun `对方吃子用上一手轮走方破同分`() {
        // 两步互不干扰：任一方向在终局上都合法，expectedTurn 应定向到先走方。
        // 红车在红方底线向上走、黑车在黑方底线向下走，两步都合法。
        val rookMove = Move.of(0, 9, 0, 8)
        val pawnMove = Move.of(8, 0, 8, 1)
        val prev = board(
            Triple(0, 9, redRook),
            Triple(8, 0, blackRook),
        )
        val after = Rules.makeMove(Rules.makeMove(prev, rookMove), pawnMove)
        val m = markers(
            Board.index(0, 9) to 100,
            Board.index(0, 8) to 100,
            Board.index(8, 0) to 100,
            Board.index(8, 1) to 100,
        )
        val redFirst = MarkerTurn.mover(prev, after, m, false, Pieces.RED, minPixels)
        assertEquals(Pieces.RED, redFirst?.mover)
        val blackFirst = MarkerTurn.mover(prev, after, m, false, Pieces.BLACK, minPixels)
        assertEquals(Pieces.BLACK, blackFirst?.mover)
    }

    @Test
    fun `翻转坐标：显示标记格先转棋盘坐标再验证`() {
        // 显示坐标 (8,9) 翻转后对应棋盘 (0,0)；(8,8) -> (0,1)。
        val prev = board(Triple(0, 0, redRook), Triple(0, 1, blackPawn))
        val after = board(Triple(0, 1, redRook))
        val m = markers(
            Board.index(8, 9) to 100,
            Board.index(8, 8) to 60,
        )
        val r = MarkerTurn.mover(prev, after, m, true, Pieces.RED, minPixels)
        assertEquals(Pieces.RED, r?.mover)
        assertEquals(Board.index(0, 0), r?.from)
        assertEquals(Board.index(0, 1), r?.to)
    }

    @Test
    fun `上一帧识别错兵种时放宽为合法加同阵营落点`() {
        // prev 把走子方记成普通兵（红兵在 (0,0)），after 实际是红车吃卒。
        // makeMove 终局不会精确相等，但合法步 + 落点同阵营仍可定向。
        val prev = board(
            Triple(0, 0, Pieces.pieceOf(Pieces.RED, Pieces.PAWN)),
            Triple(0, 1, blackPawn),
        )
        val after = board(Triple(0, 1, redRook))
        val m = markers(
            Board.index(0, 0) to 100,
            Board.index(0, 1) to 60,
        )
        val r = MarkerTurn.mover(prev, after, m, false, Pieces.RED, minPixels)
        assertEquals(Pieces.RED, r?.mover)
    }

    @Test
    fun `无上一帧时靠起点为空定向`() {
        val prev: Board? = null
        val after = board(Triple(0, 1, redRook))
        val m = markers(
            Board.index(0, 0) to 100,
            Board.index(0, 1) to 60,
        )
        val r = MarkerTurn.mover(prev, after, m, false, null, minPixels)
        assertEquals(Pieces.RED, r?.mover)
        assertEquals(Board.index(0, 1), r?.to)
    }

    @Test
    fun `标记不足时弃权`() {
        val prev = board(Triple(0, 0, redRook))
        val after = board(Triple(0, 1, redRook))
        val m = markers(Board.index(0, 0) to 100)
        assertNull(MarkerTurn.mover(prev, after, m, false, Pieces.RED, minPixels))
    }

    @Test
    fun `对方车吃子后轮走应交给红方`() {
        val prev = board(Triple(8, 9, blackRook), Triple(8, 8, redRook))
        val after = board(Triple(8, 8, blackRook))
        val m = markers(
            Board.index(8, 9) to 90,
            Board.index(8, 8) to 120,
        )
        val r = MarkerTurn.mover(prev, after, m, false, Pieces.BLACK, minPixels)
        assertEquals(Pieces.BLACK, r?.mover)
        assertEquals(Pieces.RED, r?.let { Pieces.otherSide(it.mover) })
    }
}
