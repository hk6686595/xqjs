package com.xq.assist.capture

import com.xq.assist.core.Board
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 实时标注的帧差：棋子离开 / 落下必须能和「只是画面轻微变化」区分开。
 */
class FrameDiffTest {

    private fun probe(dark: Map<Int, Float>, sig: Map<Int, Float>): Recognizer.FrameProbe {
        val cells = arrayOfNulls<Recognizer.CellProbe>(Board.SIZE)
        for ((index, value) in dark) {
            val signature = FloatArray(64) { sig[index] ?: 0f }
            cells[index] = Recognizer.CellProbe(
                darkRatio = value,
                pieceDarkRatio = value,
                warm = 0f,
                diskRatio = 0f,
                signature = signature,
            )
        }
        return Recognizer.FrameProbe(cells)
    }

    @Test
    fun `棋子离开与落下能被识别为 left 和 arrived`() {
        val source = 40 // (4,4)
        val target = 41 // (5,4)
        val before = probe(
            mapOf(source to 0.40f, target to 0.02f),
            mapOf(source to 120f, target to 4f),
        )
        val after = probe(
            mapOf(source to 0.05f, target to 0.35f),
            mapOf(source to 20f, target to 130f),
        )

        val diff = Recognizer.diffFrames(before, after)
        assertTrue("起点应判为棋子离开", source in diff.left)
        assertTrue("落点应判为棋子落下", target in diff.arrived)
        assertTrue("两格都应判为有变化", source in diff.changed && target in diff.changed)
    }

    @Test
    fun `轻微高亮变化不算走子`() {
        val cell = 10
        val before = probe(mapOf(cell to 0.30f), mapOf(cell to 100f))
        val after = probe(mapOf(cell to 0.28f), mapOf(cell to 92f))

        val diff = Recognizer.diffFrames(before, after)
        assertTrue("不应判为棋子离开", cell !in diff.left)
        assertTrue("不应判为棋子落下", cell !in diff.arrived)
    }

    @Test
    fun `字形相似度对整体明暗变化不敏感`() {
        val a = FloatArray(256) { (it % 16) * 5f }
        val b = FloatArray(256) { a[it] * 0.7f + 30f }
        assertTrue(
            "同一字形整体变亮/变暗仍应高相似",
            Recognizer.signatureSimilarity(a, b) > 0.99f,
        )

        val c = FloatArray(256) { if (it < 128) 200f else 20f }
        val d = FloatArray(256) { if (it < 128) 20f else 200f }
        assertTrue(
            "上下翻转的图案不应被当成同一字形",
            Recognizer.signatureSimilarity(c, d) < 0.5f,
        )
    }
}
