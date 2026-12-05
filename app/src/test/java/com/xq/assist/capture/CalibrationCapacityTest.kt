package com.xq.assist.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 多份定标的容量与排序规则。
 *
 * 需求：同一个游戏里不同页面的棋盘位置不同（天天象棋的对局页 / 测评 /
 * 残局页能差十几到几十像素），必须能各存一份，识别时择优；但份数不能
 * 无限增长，否则每点一次「分」就要多跑几轮 90 格识别。
 */
class CalibrationCapacityTest {

    private fun cal(left: Float, top: Float, key: String = "tiantian") =
        Calibration(
            left = left,
            right = left + 0.84f,
            top = top,
            bottom = top + 0.44f,
            imageWidth = 1080,
            imageHeight = 2376,
            gameKey = key,
        )

    @Test
    fun `天天象棋最多三份`() {
        assertEquals("天天象棋对应 对局/测评/残局 三类页面", 3, GameSource.TIAN_TIAN.maxCalibrations)
    }

    @Test
    fun `jj 也有份数上限`() {
        assertTrue(GameSource.JJ_CHESS.maxCalibrations in 1..8)
    }

    @Test
    fun `近似相同的定标指纹一致`() {
        // 同一页面反复微调，差异在千分位以内 —— 视为同一份。
        val a = cal(0.0755f, 0.2905f)
        val b = cal(0.0756f, 0.2906f)
        assertEquals(a.fingerprint(), b.fingerprint())
    }

    @Test
    fun `明显不同的页面指纹不同`() {
        // 对局页与残局页的棋盘上边距差几十像素（≈0.02×2376）。
        val duel = cal(0.0755f, 0.2905f)
        val endgame = cal(0.0755f, 0.3150f)
        assertTrue(duel.fingerprint() != endgame.fingerprint())
    }

    @Test
    fun `指纹包含游戏归属`() {
        // 两套棋盘位置相近也不能互相混淆。
        val a = cal(0.0755f, 0.2905f, "tiantian")
        val b = cal(0.0755f, 0.2905f, "jj")
        assertTrue(a.fingerprint() != b.fingerprint())
    }
}
