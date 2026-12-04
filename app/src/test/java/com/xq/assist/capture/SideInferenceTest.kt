package com.xq.assist.capture

import com.xq.assist.core.Board
import com.xq.assist.core.Pieces
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 轮走方推断的视角规则：玩家方必须是**屏幕下方那一方**。
 *
 * 这组用例锁住一个曾经出现的 bug：手机上残留的「我执 = 红」「强制轮走方 =
 * 红」（都存成 0）会压过画面方向，导致玩家执黑时引擎去算红方的棋，
 * 「N 步杀」的胜负方也说反。
 */
class SideInferenceTest {

    private val opening = Board.initial()

    @Test
    fun `红在下时玩家执红`() {
        val guess = Recognizer.inferSideToMove(
            opening,
            flipped = false,
            playerSide = -1,
            forcedSide = -1,
        )
        assertEquals(Pieces.RED, guess.side)
    }

    @Test
    fun `红在上时玩家执黑`() {
        val guess = Recognizer.inferSideToMove(
            opening,
            flipped = true,
            playerSide = -1,
            forcedSide = -1,
        )
        assertEquals(Pieces.BLACK, guess.side)
    }

    @Test
    fun `残留的我执红不能覆盖黑方画面`() {
        val guess = Recognizer.inferSideToMove(
            opening,
            flipped = true,
            playerSide = Pieces.RED,
            forcedSide = -1,
        )
        assertEquals(Pieces.BLACK, guess.side)
        assertTrue(guess.reason.contains("不一致"))
    }

    @Test
    fun `残留的强制轮走红不能覆盖黑方画面`() {
        val guess = Recognizer.inferSideToMove(
            opening,
            flipped = true,
            playerSide = -1,
            forcedSide = Pieces.RED,
        )
        assertEquals(Pieces.BLACK, guess.side)
        assertTrue(guess.reason.contains("不一致"))
    }

    @Test
    fun `与画面一致的强制轮走方照常生效`() {
        val guess = Recognizer.inferSideToMove(
            opening,
            flipped = true,
            playerSide = -1,
            forcedSide = Pieces.BLACK,
        )
        assertEquals(Pieces.BLACK, guess.side)
        assertEquals("手动指定黑方走", guess.reason)
    }
}
