package com.xq.assist.capture

import com.xq.assist.core.Board
import com.xq.assist.core.Move
import com.xq.assist.core.Pieces
import com.xq.assist.core.Rules
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 三层搜索的耗时上限：实时跟随每 100ms 轮询一次，单帧判定必须够快。
 */
class LiveTrackerTimingTest {

    private fun farApartBoard(): Board = Board().apply {
        set(3, 0, Pieces.pieceOf(Pieces.BLACK, Pieces.KING))
        set(4, 9, Pieces.pieceOf(Pieces.RED, Pieces.KING))
        set(0, 6, Pieces.pieceOf(Pieces.RED, Pieces.PAWN))
        set(2, 6, Pieces.pieceOf(Pieces.RED, Pieces.PAWN))
        set(8, 3, Pieces.pieceOf(Pieces.BLACK, Pieces.ROOK))
        set(0, 2, Pieces.pieceOf(Pieces.BLACK, Pieces.CANNON))
    }

    /** 让局面和画面完全对不上，强制走满三层搜索。 */
    private fun unrelatedProbe(): Recognizer.FrameProbe {
        val cells = arrayOfNulls<Recognizer.CellProbe>(Board.SIZE)
        for (i in 0 until Board.SIZE) {
            cells[i] = Recognizer.CellProbe(
                darkRatio = if (i % 7 == 0) 0.45f else 0.01f,
                pieceDarkRatio = if (i % 7 == 0) 0.45f else 0.01f,
                warm = if (i % 3 == 0) 0.8f else -0.8f,
                diskRatio = 0f,
                signature = FloatArray(64) { v -> ((i * 31 + v * 17) % 256).toFloat() },
            )
        }
        return Recognizer.FrameProbe(cells)
    }

    private fun refsFor(): LiveTracker.Refs {
        val shapes = mapOf(
            Pieces.pieceOf(Pieces.RED, Pieces.KING) to FloatArray(64) { 60f + it },
            Pieces.pieceOf(Pieces.BLACK, Pieces.KING) to FloatArray(64) { 30f + it },
            Pieces.pieceOf(Pieces.RED, Pieces.PAWN) to FloatArray(64) { 140f - it },
            Pieces.pieceOf(Pieces.BLACK, Pieces.ROOK) to FloatArray(64) { 90f - it * 2 },
            Pieces.pieceOf(Pieces.BLACK, Pieces.CANNON) to FloatArray(64) { 20f + it * 3 },
        )
        return LiveTracker.Refs(
            shapes.mapValues { (_, s) -> listOf(LiveTracker.Ref(s, 0f)) },
        )
    }

    @Test
    fun `局面完全对不上时 单帧判定不会超时`() {
        val board = farApartBoard()
        val started = System.nanoTime()
        LiveTracker.locate(
            board, false, unrelatedProbe(), refsFor(), GameSource.TIAN_TIAN, true,
        )
        val ms = (System.nanoTime() - started) / 1_000_000
        // 三层搜索有 180ms 的硬上限；这里留余量，只保证不会失控到秒级。
        assertTrue("单帧判定耗时 ${ms}ms 过长", ms < 700)
    }

    @Test
    fun `正常一步的判定很快`() {
        val board = farApartBoard()
        val shapes = mapOf(
            Pieces.pieceOf(Pieces.RED, Pieces.KING) to FloatArray(64) { 60f + it },
            Pieces.pieceOf(Pieces.BLACK, Pieces.KING) to FloatArray(64) { 30f + it },
            Pieces.pieceOf(Pieces.RED, Pieces.PAWN) to FloatArray(64) { 140f - it },
            Pieces.pieceOf(Pieces.BLACK, Pieces.ROOK) to FloatArray(64) { 90f - it * 2 },
            Pieces.pieceOf(Pieces.BLACK, Pieces.CANNON) to FloatArray(64) { 20f + it * 3 },
        )
        val refs = LiveTracker.Refs(
            shapes.mapValues { (_, s) -> listOf(LiveTracker.Ref(s, 0f)) },
        )
        val move = Move.of(0, 6, 0, 5)
        val next = Rules.makeMove(board, move)

        val cells = arrayOfNulls<Recognizer.CellProbe>(Board.SIZE)
        for (i in 0 until Board.SIZE) {
            val piece = next.at(i)
            cells[i] = if (piece == Pieces.EMPTY) {
                Recognizer.CellProbe(0.01f, 0.01f, 0f, 0f, FloatArray(64) { 120f })
            } else {
                Recognizer.CellProbe(
                    0.4f, 0.4f, 0f, 0f,
                    shapes[piece] ?: FloatArray(64) { 120f },
                )
            }
        }
        val started = System.nanoTime()
        val located = LiveTracker.locate(
            board, false, Recognizer.FrameProbe(cells), refs, GameSource.TIAN_TIAN, true,
        )
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue("一步判定耗时 ${ms}ms 过长", ms < 200)
        assertTrue("应当定位到这一步", located?.moves == listOf(move))
    }
}
