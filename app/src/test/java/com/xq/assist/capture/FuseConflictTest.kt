package com.xq.assist.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MLP 与模板组冲突时的权重裁决。
 *
 * 现场故障（2026-12-04 真机）：一帧里两个「象」被 MLP 以 0.991/0.992 的概率
 * 判成「车」，而同一格的 NCC 明确给出 be=0.900 vs br=0.588。固定 0.55 的
 * MLP 权重让那个高概率的错误答案压过了正确的模板匹配，于是屏幕上两个黑象
 * 都变成了黑车。
 *
 * 这些用例锁住「冲突时压低 MLP 权重」的行为，同时保证「两边一致时不动」。
 */
class FuseConflictTest {

    /** 反射调用私有的 adaptiveNnWeight，避免为了测试把它改成 public。 */
    private fun weight(nn: FloatArray, group: FloatArray): Float {
        val m = Recognizer::class.java.getDeclaredMethod(
            "adaptiveNnWeight", FloatArray::class.java, FloatArray::class.java,
        )
        m.isAccessible = true
        return m.invoke(Recognizer, nn, group) as Float
    }

    @Test
    fun `两边一致时权重保持不变`() {
        // 都指向「象」（索引 2）。正常局面 MLP 应该照常贡献 0.55。
        val nn = floatArrayOf(0.01f, 0.01f, 0.95f, 0.01f, 0.01f, 0.01f, 0.01f)
        val group = floatArrayOf(0.01f, 0.01f, 0.90f, 0.02f, 0.03f, 0.02f, 0.01f)
        assertEquals(0.55f, weight(nn, group), 1e-4f)
    }

    @Test
    fun `MLP 误判为车而模板组确信是象时压低 MLP`() {
        // 复刻现场：MLP 近乎确定地给「车」(索引 4) 0.991；
        // 模板组给「象」(索引 2) 0.90，只给车 0.02。
        val nn = floatArrayOf(0f, 0f, 0f, 0f, 0.991f, 0.005f, 0.004f)
        val group = floatArrayOf(0.01f, 0.01f, 0.90f, 0.02f, 0.02f, 0.03f, 0.01f)
        val w = weight(nn, group)
        assertTrue("冲突时必须压低 MLP 权重，实际=$w", w <= 0.10f + 1e-4f)
    }

    @Test
    fun `模板组也含糊时不压权重`() {
        // 模板组对自己的答案只有 0.30、对 MLP 的答案也有 0.28：没有把握，
        // 这时不该单方面推翻 MLP。
        val nn = floatArrayOf(0f, 0f, 0.05f, 0f, 0.90f, 0.04f, 0.01f)
        val group = floatArrayOf(0.05f, 0.05f, 0.30f, 0.05f, 0.28f, 0.20f, 0.07f)
        assertEquals(0.55f, weight(nn, group), 1e-4f)
    }
}
