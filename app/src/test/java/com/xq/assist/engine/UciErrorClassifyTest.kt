package com.xq.assist.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * UCI 错误行的分类。
 *
 * 这组断言对应「下棋过程中引擎突然报退出」那次故障：
 * - 局面非法（`CRITICAL ERROR`）只该放弃**这一次**搜索，不能杀进程；
 * - 权重缺失才是启动期的永久故障，进程本来也会自己退出。
 *
 * 两者混为一谈时，识别错一个子就会让引擎被杀掉，随后每一次分析都报
 * 「引擎进程已退出」。
 */
class UciErrorClassifyTest {

    @Test
    fun `CRITICAL ERROR 是局面被拒而不是进程故障`() {
        val line = "CRITICAL ERROR: (2, 8) in position 0x1234"
        assertTrue(Uci.isCriticalError(line))
        // 局面非法不能顺带被当成「权重缺失」处理，否则会走杀进程那条路。
        assertFalse(Uci.isMissingNetwork(line))
    }

    @Test
    fun `权重缺失单独识别`() {
        assertTrue(Uci.isMissingNetwork("info string Error loading network file"))
        assertTrue(Uci.isMissingNetwork("Network evaluation parameters are invalid"))
    }

    @Test
    fun `普通 info 行不误判`() {
        val line = "info depth 12 score cp 35 pv h2e2 h9g7"
        assertFalse(Uci.isCriticalError(line))
        assertFalse(Uci.isMissingNetwork(line))
        val info = Uci.parseInfo(line)
        assertEquals(12, info?.depth)
        assertEquals(35, info?.scoreCp)
    }

    @Test
    fun `bestmove none 解析为空着法`() {
        assertEquals(null, Uci.parseBestMove("bestmove (none)"))
        assertEquals(null, Uci.parseBestMove("bestmove 0000"))
        assertEquals("h2e2", Uci.parseBestMove("bestmove h2e2 ponder h9g7"))
    }
}
