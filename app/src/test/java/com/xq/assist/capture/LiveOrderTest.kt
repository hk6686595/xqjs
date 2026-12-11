package com.xq.assist.capture

import com.xq.assist.core.Board
import com.xq.assist.core.Move
import com.xq.assist.core.Pieces
import com.xq.assist.core.Rules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「我走完一步，对手很快回应」时，一帧里会同时出现两步。
 *
 * 两步互不相干时，「先红后黑」与「先黑后红」的最终棋盘完全一样、整盘分
 * 也完全一样。旧实现允许双方都当第一步，会把唯一正确的解释当成「两种
 * 解释分不清」而拒绝，于是实时跟踪停在旧局面上，只能点「分」重识别。
 *
 * 修复：第一步必须由当前局面的轮走方走。这里用最小合成帧锁住该行为。
 */
class LiveOrderTest {

    /** 一枚棋子的指纹：不同棋子码落在不同维度，保证同码相似、异码不相似。 */
    private fun signature(piece: Int): FloatArray =
        FloatArray(32) { i -> if (i == piece * 2) 1f else 0f }

    private fun warm(piece: Int): Float =
        if (Pieces.sideOf(piece) == Pieces.RED) 0.8f else -0.8f

    /** 按棋盘构造一帧探测结果（空格 pieceDarkRatio=0，有子=0.5）。 */
    private fun probeOf(board: Board): PixelProbe.FrameProbe {
        val cells = arrayOfNulls<PixelProbe.CellProbe>(Board.SIZE)
        for (i in 0 until Board.SIZE) {
            val piece = board.at(i)
            cells[i] = if (piece == Pieces.EMPTY) {
                PixelProbe.CellProbe(0f, 0f, 0f, 0f, FloatArray(32))
            } else {
                PixelProbe.CellProbe(0.5f, 0.5f, warm(piece), 0f, signature(piece))
            }
        }
        return PixelProbe.FrameProbe(cells)
    }

    /** 为开局局面里出现的每种棋子各建一份参考。 */
    private fun refsOf(board: Board): LiveTracker.Refs {
        val map = LinkedHashMap<Int, List<LiveTracker.Ref>>()
        for (i in 0 until Board.SIZE) {
            val piece = board.at(i)
            if (piece == Pieces.EMPTY) continue
            map[piece] = listOf(LiveTracker.Ref(signature(piece), warm(piece)))
        }
        return LiveTracker.Refs(map)
    }

    @Test
    fun `快速两步按轮走方优先解释，不会因同分被拒绝`() {
        val before = Board.initial()
        val redMove = Move.of(1, 9, 2, 7) // 红马
        val blackMove = Move.of(1, 0, 2, 2) // 黑马

        // 实际顺序：红先、黑立刻回应。两步互不相干，反过来也合法。
        val after = Rules.makeMove(Rules.makeMove(before, redMove), blackMove)
        val probe = probeOf(after)

        val located = LiveTracker.locate(
            board = before,
            flipped = false,
            probe = probe,
            refs = refsOf(before),
            source = GameSource.TIAN_TIAN,
            changed = true,
            sideToMove = Pieces.RED,
        )

        assertNotNull("一帧里同时出现两步时应能解释出来", located)
        val moves = located!!.moves
        assertEquals("应该正好解释两步", 2, moves.size)
        assertEquals("第一步必须是红方（轮走方）", Pieces.RED, Pieces.sideOf(before.at(moves[0].from)))
        assertEquals("第二步才是黑方回应", Pieces.BLACK, Pieces.sideOf(before.at(moves[1].from)))

        // 解释出的两步走完必须与画面一致。
        var replay = before
        for (move in moves) replay = Rules.makeMove(replay, move)
        assertEquals("还原出的局面必须与抓帧一致", after, replay)
        assertTrue("整盘分应达到接受线", located.score >= 0.60f)
    }

    @Test
    fun `起点被高亮十字误判为有子时，帧差救援仍能接受这一步`() {
        val before = Board.initial()
        val move = Move.of(1, 9, 2, 7)
        val after = Rules.makeMove(before, move)

        // 模拟游戏在起点画了十字高亮：绝对占用被误判成「还有子」，
        // 正常搜索会因起点剪枝跳过这一步；帧差明确知道这里空了。
        val cells = arrayOfNulls<PixelProbe.CellProbe>(Board.SIZE)
        for (i in 0 until Board.SIZE) {
            cells[i] = when {
                i == move.from -> PixelProbe.CellProbe(
                    0.5f, 0.5f, 0f, 0f,
                    FloatArray(32) { k -> if (k % 2 == 0) 1f else 0f },
                )
                else -> {
                    val piece = after.at(i)
                    if (piece == Pieces.EMPTY) {
                        PixelProbe.CellProbe(0f, 0f, 0f, 0f, FloatArray(32))
                    } else {
                        PixelProbe.CellProbe(
                            0.5f, 0.5f, warm(piece), 0f, signature(piece),
                        )
                    }
                }
            }
        }

        val located = LiveTracker.locate(
            board = before,
            flipped = false,
            probe = PixelProbe.FrameProbe(cells),
            refs = refsOf(before),
            source = GameSource.TIAN_TIAN,
            changed = true,
            sideToMove = Pieces.RED,
            leftCells = setOf(move.from),
            arrivedCells = setOf(move.to),
            changedCells = setOf(move.from, move.to),
        )

        assertNotNull("帧差已指出起点空了、落点有子，应该接受这一步", located)
        assertEquals("应正好解释这一步", listOf(move), located!!.moves)
        assertTrue("这一步应走救援路径", located.rescued)
    }
}
