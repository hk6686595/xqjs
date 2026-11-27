package com.xq.assist.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 坐标与记谱方向的回归钉。
 *
 * 这一组断言是整个项目最强的方向闸门：ICCS 的 `h2e2` 与中文记谱的
 * 「炮二平五」必须同时成立。任何一边把行列写反、或把 y 轴上下颠倒，
 * 这里立刻就会红。
 */
class NotationTest {

    @Test
    fun `炮二平五 与 ICCS h2e2 必须一一对应`() {
        val board = Board.initial()
        val move = Iccs.parse("h2e2")
        assertNotNull("h2e2 应当能解析", move)

        // 红方炮原位在 (7,7)，即 ICCS h2；平到 (4,7) 即 e2。
        assertEquals(7, move!!.fromX)
        assertEquals(7, move.fromY)
        assertEquals(4, move.toX)
        assertEquals(7, move.toY)

        assertEquals("炮二平五", Notation.notate(board, move))
        assertTrue("这一手必须合法", Rules.isLegalMove(board, move, Pieces.RED))
    }

    @Test
    fun `马二进三 与 ICCS h0g2 必须一一对应`() {
        val board = Board.initial()
        val move = Iccs.parse("h0g2")
        assertNotNull(move)
        // 红马位 (7,9) -> (6,7)：红方 x=7 记作二路，走到 x=6 即三路。
        assertEquals(7, move!!.fromX)
        assertEquals(9, move.fromY)
        assertEquals(6, move.toX)
        assertEquals(7, move.toY)
        assertEquals("马二进三", Notation.notate(board, move))
        assertTrue(Rules.isLegalMove(board, move, Pieces.RED))
    }

    @Test
    fun `马八进七 对应 ICCS b0c2`() {
        // 红方 x 越小路数越大：x=1 是八路，x=2 是七路。这条用例钉住
        // 「红方文件号 = 9 - x」，防止有人把方向反过来。
        val board = Board.initial()
        val move = Iccs.parse("b0c2")
        assertNotNull(move)
        assertEquals("马八进七", Notation.notate(board, move!!))
    }

    @Test
    fun `红黑双方的文件号方向相反`() {
        val board = Board.initial()
        // 红方最左（x=0）是「九路」，最右（x=8）是「一路」。
        val redLeft = Notation.notate(board, Move.of(0, 9, 0, 8))
        assertTrue("红方 x=0 应记作九路：$redLeft", redLeft.contains("九"))
        val redRight = Notation.notate(board, Move.of(8, 9, 8, 8))
        assertTrue("红方 x=8 应记作一路：$redRight", redRight.contains("一"))
        // 黑方相反：x=0 是一路。
        val blackLeft = Notation.notate(board, Move.of(0, 0, 0, 1))
        assertTrue("黑方 x=0 应记作 1 路：$blackLeft", blackLeft.contains("1"))
        val blackRight = Notation.notate(board, Move.of(8, 0, 8, 1))
        assertTrue("黑方 x=8 应记作 9 路：$blackRight", blackRight.contains("9"))
    }

    @Test
    fun `进退平 三个方向都要正确`() {
        val board = Board.initial()
        // 红方：y 减小是「进」，y 增大是「退」，同行是「平」。
        // 开局红车在 (0,9)，向上走即「进」。
        val rook = board.at(0, 9)
        assertTrue("红方向上应当是进", Notation.notate(board, Move.of(0, 9, 0, 8)).contains("进"))
        // 红兵在 (0,6)，向后退到 (0,7) 即「退」。
        assertTrue("红兵向下应当是退", Notation.notate(board, Move.of(0, 6, 0, 7)).contains("退"))
        // 红车横移到 (1,9) 即「平」。
        assertTrue("红车横走应当是平", Notation.notate(board, Move.of(0, 9, 1, 9)).contains("平"))

        // 黑方方向相反：y 增大是「进」，y 减小是「退」。
        // 黑方底线在 y=0，走到 y=1 即「进」。
        assertTrue("黑方向下应当是进", Notation.notate(board, Move.of(0, 0, 0, 1)).contains("进"))
        // 黑炮在 (1,2)，退回 y=1 即「退」。（兵不能后退，所以这里用炮。）
        assertTrue("黑炮向上应当是退", Notation.notate(board, Move.of(1, 2, 1, 1)).contains("退"))
        assertEquals("棋子存在性自检", rook, board.at(0, 9))
    }

    @Test
    fun `同列四个兵中间位必须能区分`() {
        // 红兵四个挤在同一列：标准写法是 前/二/三/后，绝不能出现两个「中」。
        val board = Board()
        for (y in intArrayOf(9, 8, 7, 6)) {
            board.set(0, y, Pieces.pieceOf(Pieces.RED, Pieces.PAWN))
        }
        // 红方 y 越小越靠前，所以 6 是「前」、9 是「后」。
        val prefixes = intArrayOf(6, 7, 8, 9).map { y ->
            Notation.notate(board, Move.of(0, y, 1, y)).substringBefore('兵')
        }
        assertEquals("前/二/三/后", prefixes.joinToString("/"))
        assertEquals("四者互不相同", 4, prefixes.toSet().size)
    }

    @Test
    fun `同列三个兵仍用 前中后`() {
        val board = Board()
        for (y in intArrayOf(9, 8, 7)) {
            board.set(0, y, Pieces.pieceOf(Pieces.RED, Pieces.PAWN))
        }
        val prefixes = intArrayOf(7, 8, 9).map { y ->
            Notation.notate(board, Move.of(0, y, 1, y)).substringBefore('兵')
        }
        assertEquals("前/中/后", prefixes.joinToString("/"))
    }

    @Test
    fun `ICCS round-trip 对所有格子都成立`() {
        for (y in 0 until Board.ROWS) {
            for (x in 0 until Board.COLS) {
                val move = Move.of(x, y, x, y)
                val text = Iccs.toIccs(move)
                val back = Iccs.parse(text)
                assertEquals("$text 应当能还原 ($x,$y)", move, back)
            }
        }
    }

    @Test
    fun `ICCS 拒绝非法输入`() {
        assertFalse(Iccs.parse("h2e2") == null)
        assertEquals(null, Iccs.parse(""))
        assertEquals(null, Iccs.parse("h2e"))
        assertEquals(null, Iccs.parse("z2e2"))
        assertEquals(null, Iccs.parse("h2eX"))
    }
}
