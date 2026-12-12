package com.xq.assist.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 吃子场景的轮走兜底回归。
 *
 * 真实画面里吃子动画会让被吃的子先消失：如果把它当成“被吃方走了一步”，
 * 轮走就会停在吃子方，之后局面不变会一直沿用错误值。
 *
 * 还有一种同帧复合情形：吃子 + 对方普通步数量也只减 1，旧实现按子数
 * 翻转会判错；现在先按同代码配对得出两步、轮次不变。
 */
class TurnFallbackTest {

    private fun board(vararg placements: Triple<Int, Int, Int>): Board =
        Board.of(placements.toList())

    private val redRook = Pieces.pieceOf(Pieces.RED, Pieces.ROOK)
    private val blackPawn = Pieces.pieceOf(Pieces.BLACK, Pieces.PAWN)
    private val blackRook = Pieces.pieceOf(Pieces.BLACK, Pieces.ROOK)
    private val redPawn = Pieces.pieceOf(Pieces.RED, Pieces.PAWN)

    @Test
    fun `吃子中间帧被吃子先消失，轮次仍交给对方`() {
        val before = board(Triple(0, 0, redRook), Triple(0, 1, blackPawn))
        // 动画中：被吃的黑卒已经消失，红车还停在起点
        val after = board(Triple(0, 0, redRook))
        assertEquals(
            Pieces.BLACK,
            TurnFallback.afterUnrecognizedChange(before, after, Pieces.RED),
        )
    }

    @Test
    fun `吃子动画中落点已换子、起点已空，轮次仍是对方`() {
        val before = board(Triple(0, 0, redRook), Triple(0, 1, blackPawn))
        // 动画结束：红车到了落点，黑卒消失
        val after = board(Triple(0, 1, redRook))
        assertEquals(
            Pieces.BLACK,
            TurnFallback.afterUnrecognizedChange(before, after, Pieces.RED),
        )
    }

    @Test
    fun `被吃方先消失的中间帧不会被当成对方走棋`() {
        val before = board(Triple(0, 0, redRook), Triple(0, 1, blackPawn))
        val after = board(Triple(0, 0, redRook))
        val turn = TurnFallback.afterUnrecognizedChange(before, after, Pieces.RED)
        // 旧实现返回 RED（吃子方），导致“我吃完仍提示我走”
        assertEquals(Pieces.BLACK, turn)
    }

    @Test
    fun `无吃子的正常一步按走子方推进`() {
        val before = board(Triple(0, 0, redRook))
        val after = board(Triple(0, 1, redRook))
        assertEquals(
            Pieces.BLACK,
            TurnFallback.afterUnrecognizedChange(before, after, Pieces.RED),
        )
    }

    @Test
    fun `一帧两步且无吃子时轮次回到上一手走子方`() {
        val before = board(Triple(0, 0, redRook), Triple(2, 0, blackPawn))
        val after = board(Triple(0, 1, redRook), Triple(2, 1, blackPawn))
        assertEquals(
            Pieces.RED,
            TurnFallback.afterUnrecognizedChange(before, after, Pieces.RED),
        )
    }

    @Test
    fun `一帧吃子加对方普通步时轮次不变`() {
        // 红车吃黑卒（数量-1）+ 黑车走一步：实际两步，轮次应回 RED。
        // 旧实现只看数量减少会翻到 BLACK。
        val before = board(
            Triple(0, 0, redRook),
            Triple(0, 1, blackPawn),
            Triple(8, 0, blackRook),
        )
        val after = board(
            Triple(0, 1, redRook),
            Triple(8, 1, blackRook),
        )
        assertEquals(
            Pieces.RED,
            TurnFallback.afterUnrecognizedChange(before, after, Pieces.RED),
        )
    }

    @Test
    fun `吃子动画落点异色覆盖但起点未离开时认走子方`() {
        // 红车已出现在落点（黑卒格），起点还留着红车（动画重影/中间帧）。
        val before = board(Triple(0, 0, redRook), Triple(0, 1, blackPawn))
        val after = board(Triple(0, 0, redRook), Triple(0, 1, redRook))
        assertEquals(
            Pieces.BLACK,
            TurnFallback.afterUnrecognizedChange(before, after, Pieces.RED),
        )
    }

    @Test
    fun `对方吃我方中间帧按上一手轮走方翻转`() {
        val before = board(Triple(8, 9, blackRook), Triple(8, 8, redPawn))
        val after = board(Triple(8, 9, blackRook))
        assertEquals(
            Pieces.RED,
            TurnFallback.afterUnrecognizedChange(before, after, Pieces.BLACK),
        )
    }

    @Test
    fun `轮走方未知时不猜`() {
        val before = board(Triple(0, 0, redRook), Triple(0, 1, blackPawn))
        val after = board(Triple(0, 0, redRook))
        assertNull(TurnFallback.afterUnrecognizedChange(before, after, null))
    }

    @Test
    fun `吃子动画重影两个马被判为幽灵帧`() {
        // 红方两个马（天然上限 2，正常），黑方动画重影出第三个马 -> 超量。
        val redHorse = Pieces.pieceOf(Pieces.RED, Pieces.HORSE)
        val blackHorse = Pieces.pieceOf(Pieces.BLACK, Pieces.HORSE)
        val normal = board(
            Triple(1, 2, redHorse), Triple(7, 2, redHorse),
            Triple(1, 7, blackHorse), Triple(7, 7, blackHorse),
        )
        assertEquals(false, TurnFallback.hasAnimationGhost(normal))
        val ghost = board(
            Triple(1, 2, redHorse), Triple(7, 2, redHorse),
            Triple(1, 7, blackHorse), Triple(7, 7, blackHorse),
            Triple(4, 5, blackHorse), // 插值位置的重影
        )
        assertEquals(true, TurnFallback.hasAnimationGhost(ghost))
    }

    @Test
    fun `子数异常增加的重影帧不翻转轮次`() {
        // 25 -> 28：动画重影/误检多出子，没有可靠走子证据，维持上一轮次。
        val before = board(Triple(0, 0, redRook), Triple(0, 1, blackPawn))
        val ghost = board(
            Triple(0, 0, redRook), Triple(0, 1, blackPawn),
            Triple(1, 2, blackRook), Triple(2, 3, blackRook),
            Triple(3, 4, blackRook),
        )
        assertEquals(
            Pieces.RED,
            TurnFallback.afterUnrecognizedChange(before, ghost, Pieces.RED),
        )
    }

    @Test
    fun `一帧骤减多子的抖动帧不翻转轮次`() {
        // 28 -> 25：一帧少 3 子，不可能是一步吃子，维持上一轮次。
        val many = board(
            Triple(0, 0, redRook), Triple(0, 1, blackPawn),
            Triple(1, 2, blackRook), Triple(2, 3, blackRook),
            Triple(3, 4, blackRook),
        )
        val few = board(Triple(0, 0, redRook), Triple(0, 1, blackPawn))
        assertEquals(
            Pieces.BLACK,
            TurnFallback.afterUnrecognizedChange(many, few, Pieces.BLACK),
        )
    }

    @Test
    fun `局面未变时维持轮走`() {
        val before = board(Triple(0, 0, redRook))
        assertEquals(
            Pieces.BLACK,
            TurnFallback.afterUnrecognizedChange(before, before.copy(), Pieces.BLACK),
        )
    }
}
