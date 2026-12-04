package com.xq.assist.capture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 实时跟随的「这一格有没有棋子」判据。
 *
 * 锁住的 bug：`PixelProbe.probeFrame` 曾经把 `diskRatio` 恒置 0，而 JJ 的
 * 判据要求 `diskRatio >= 0.35`，于是 JJ 的实时跟随每一格都被判成空格 ——
 * 走子后既不更新标注也不触发自动分析。天天象棋不走这条判据，所以一直没暴露。
 */
class ProbeOccupiedTest {

    private fun cell(
        pieceDarkRatio: Float,
        diskRatio: Float,
        darkRatio: Float = pieceDarkRatio,
    ) = PixelProbe.CellProbe(
        darkRatio = darkRatio,
        pieceDarkRatio = pieceDarkRatio,
        warm = 0f,
        diskRatio = diskRatio,
        signature = FloatArray(4),
    )

    @Test
    fun `天天象棋按暗占比判断有子`() {
        val source = GameSource.TIAN_TIAN
        assertTrue(source.probeOccupied(cell(pieceDarkRatio = 0.25f, diskRatio = 0f)))
        assertFalse(source.probeOccupied(cell(pieceDarkRatio = 0.02f, diskRatio = 0f)))
    }

    @Test
    fun `天天象棋不看木盘占比`() {
        // 空格在浅木底上 diskRatio 接近 1，但暗占比很低 → 仍然是空格。
        val source = GameSource.TIAN_TIAN
        assertFalse(source.probeOccupied(cell(pieceDarkRatio = 0.02f, diskRatio = 1f)))
    }

    @Test
    fun `jj 真实棋子有木盘时判为有子`() {
        val source = GameSource.JJ_CHESS
        // 实测真实棋子：暗占比 ≥0.26、木盘占比 ≥0.50。
        assertTrue(source.probeOccupied(cell(pieceDarkRatio = 0.30f, diskRatio = 0.60f)))
    }

    @Test
    fun `jj 棋盘文字没有木盘时判为空`() {
        val source = GameSource.JJ_CHESS
        // 楚河汉界的字有暗像素、但没有木盘 → 必须是空格。
        assertFalse(source.probeOccupied(cell(pieceDarkRatio = 0.30f, diskRatio = 0.00f)))
    }

    @Test
    fun `jj 木盘判据不能因 diskRatio 恒为零而全线失效`() {
        val source = GameSource.JJ_CHESS
        // 这条就是原 bug：如果 probeFrame 永远给 0，任何格子都判不成有子。
        val alwaysZero = (0 until 90).map { cell(pieceDarkRatio = 0.40f, diskRatio = 0f) }
        assertFalse(alwaysZero.any { source.probeOccupied(it) })

        // 修好之后同样的格子（带木盘）应当全部判为有子。
        val real = (0 until 90).map { cell(pieceDarkRatio = 0.40f, diskRatio = 0.60f) }
        assertTrue(real.all { source.probeOccupied(it) })
    }
}
