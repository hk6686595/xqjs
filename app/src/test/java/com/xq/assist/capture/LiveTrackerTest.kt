package com.xq.assist.capture

import com.xq.assist.core.Board
import com.xq.assist.core.Move
import com.xq.assist.core.Pieces
import com.xq.assist.core.Rules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 整盘吻合度跟踪：用「本盘已知棋子」的参考去解释新画面。
 *
 * 关键行为：
 * - 走子后能唯一定位那一步；
 * - 单格噪声/缺参考不会让整盘判定崩掉（这是旧帧差方案的老毛病）；
 * - 两种解释都说得通时宁可返回 null，等下一帧。
 */
class LiveTrackerTest {

    private val red = Pieces.RED
    private val black = Pieces.BLACK

    /** 用「棋子码 → 固定字形」的假参考，便于精确构造相似度。 */
    private fun fakeRefs(shapes: Map<Int, FloatArray>): LiveTracker.Refs =
        LiveTracker.Refs(shapes.mapValues { (_, shape) -> listOf(LiveTracker.Ref(shape, 0f)) })

    /** 把棋盘摆成探测结果：有子的格子用该棋子的参考字形，空格近似平坦。 */
    private fun probeFor(
        board: Board,
        shapes: Map<Int, FloatArray>,
        noise: Map<Int, FloatArray> = emptyMap(),
    ): Recognizer.FrameProbe {
        val cells = arrayOfNulls<Recognizer.CellProbe>(Board.SIZE)
        for (i in 0 until Board.SIZE) {
            val piece = board.at(i)
            if (piece == Pieces.EMPTY) {
                cells[i] = Recognizer.CellProbe(
                    darkRatio = 0.01f,
                    pieceDarkRatio = 0.01f,
                    warm = 0f,
                    diskRatio = 0f,
                    signature = FloatArray(64) { 120f },
                )
                continue
            }
            val shape = noise[i] ?: shapes[piece] ?: FloatArray(64) { 120f }
            cells[i] = Recognizer.CellProbe(
                darkRatio = 0.4f,
                pieceDarkRatio = 0.4f,
                warm = 0f,
                diskRatio = 0f,
                signature = shape,
            )
        }
        return Recognizer.FrameProbe(cells)
    }

    private fun baseBoard(): Board = Board().apply {
        set(3, 0, Pieces.pieceOf(black, Pieces.KING))
        set(4, 9, Pieces.pieceOf(red, Pieces.KING))
        set(0, 6, Pieces.pieceOf(red, Pieces.PAWN))
        set(8, 5, Pieces.pieceOf(red, Pieces.ROOK))
    }

    private fun shapesFor(): MutableMap<Int, FloatArray> {
        val map = LinkedHashMap<Int, FloatArray>()
        map[Pieces.pieceOf(black, Pieces.KING)] = FloatArray(64) { 30f + it * 0.5f }
        map[Pieces.pieceOf(red, Pieces.KING)] = FloatArray(64) { 60f + (it % 7) * 9f }
        map[Pieces.pieceOf(red, Pieces.PAWN)] = FloatArray(64) { 140f - (it % 5) * 11f }
        map[Pieces.pieceOf(red, Pieces.ROOK)] = FloatArray(64) { 15f + (it % 11) * 13f }
        return map
    }

    @Test
    fun `走子后能唯一定位那一步`() {
        val start = baseBoard()
        val shapes = shapesFor()
        val refs = fakeRefs(shapes)
        val move = Move.of(0, 6, 0, 5)
        val next = Rules.makeMove(start, move)

        val result = LiveTracker.locate(
            start, false, probeFor(next, shapes), refs, GameSource.TIAN_TIAN, changed = true,
        )
        assertEquals(listOf(move), result?.moves)
    }

    @Test
    fun `单格字形被噪声污染时 整盘吻合度仍然选对`() {
        val start = baseBoard()
        val shapes = shapesFor()
        val refs = fakeRefs(shapes)
        val move = Move.of(8, 5, 8, 4)
        val next = Rules.makeMove(start, move)

        // 落点字形被高亮/标注污染：用一个完全不同的图案。
        val noise = mapOf(move.to to FloatArray(64) { if (it % 3 == 0) 240f else 20f })
        val result = LiveTracker.locate(
            start, false, probeFor(next, shapes, noise), refs, GameSource.TIAN_TIAN, true,
        )
        assertEquals(listOf(move), result?.moves)
    }

    @Test
    fun `无法用合法着法解释的画面返回 null`() {
        // 画面上一枚兵凭空消失（没有落到任何格）：任何合法着法都解释不了，
        // 这时必须返回 null 等下一帧，而不是硬套一步棋。
        val start = Board().apply {
            set(3, 0, Pieces.pieceOf(black, Pieces.KING))
            set(4, 9, Pieces.pieceOf(red, Pieces.KING))
            set(0, 6, Pieces.pieceOf(red, Pieces.PAWN))
        }
        val shapes = shapesFor()
        val refs = fakeRefs(shapes)

        val vanished = Board().apply {
            set(3, 0, Pieces.pieceOf(black, Pieces.KING))
            set(4, 9, Pieces.pieceOf(red, Pieces.KING))
        }
        val result = LiveTracker.locate(
            start, false, probeFor(vanished, shapes), refs, GameSource.TIAN_TIAN, true,
        )
        assertNull("解释不了的局面必须放弃，等下一帧", result)
    }

    @Test
    fun `局面没有变化时不会凭空走子`() {
        val start = baseBoard()
        val shapes = shapesFor()
        val refs = fakeRefs(shapes)
        val result = LiveTracker.locate(
            start, false, probeFor(start, shapes), refs, GameSource.TIAN_TIAN, changed = false,
        )
        assertTrue("没变化时应返回空着法", result != null && result.moves.isEmpty())
    }

    @Test
    fun `切出去回来跨了三手也能自己追上`() {
        // 三层兜底：红兵、黑将、红兵连着走三步，两层搜索够不到，
        // 三层应该能把局面重新对上，不必让用户点「分」。
        val start = Board().apply {
            set(3, 0, Pieces.pieceOf(black, Pieces.KING))
            set(4, 9, Pieces.pieceOf(red, Pieces.KING))
            set(0, 6, Pieces.pieceOf(red, Pieces.PAWN))
            set(2, 6, Pieces.pieceOf(red, Pieces.PAWN))
        }
        val shapes = shapesFor()
        val refs = fakeRefs(shapes)

        val first = Move.of(0, 6, 0, 5)
        val second = Move.of(3, 0, 3, 1)
        val third = Move.of(2, 6, 2, 5)
        val next = Rules.makeMove(Rules.makeMove(Rules.makeMove(start, first), second), third)

        val result = LiveTracker.locate(
            start, false, probeFor(next, shapes), refs, GameSource.TIAN_TIAN, true,
        )
        assertEquals(listOf(first, second, third), result?.moves)
    }

    @Test
    fun `参考会被补充但不会无限增长`() {
        val board = Board().apply {
            set(3, 0, Pieces.pieceOf(black, Pieces.KING))
            set(4, 9, Pieces.pieceOf(red, Pieces.KING))
            set(0, 6, Pieces.pieceOf(red, Pieces.PAWN))
        }
        val shapes = shapesFor()
        var refs = fakeRefs(shapes)
        val piece = Pieces.pieceOf(red, Pieces.PAWN)

        // 同一字形反复补充：不应重复占用名额。
        repeat(5) {
            refs = LiveTracker.absorb(
                board, false, probeFor(board, shapes), refs, GameSource.TIAN_TIAN,
            )
        }
        assertEquals(1, refs.byCode[piece]?.size)

        // 略有差异的字形会被补进来，但有上限。
        repeat(6) { round ->
            val variant = FloatArray(64) { i ->
                (shapes[piece]?.get(i) ?: 0f) + (round + 1) * (i % 2).toFloat() * 6f
            }
            val probe = probeFor(
                board, shapes, mapOf(Board.index(0, 6) to variant),
            )
            refs = LiveTracker.absorb(board, false, probe, refs, GameSource.TIAN_TIAN)
        }
        val size = refs.byCode[piece]?.size ?: 0
        assertTrue("参考数量必须有上限，实际 $size", size <= 3)
        assertTrue("有差异的样本应该被吸收", size >= 2)
    }

    @Test
    fun `翻转视角时格子映射是 180 度`() {
        val index = Board.index(2, 3)
        val display = LiveTracker.toDisplay(index, flipped = true)
        assertEquals(Board.COLS - 1 - 2, Board.xOf(display))
        assertEquals(Board.ROWS - 1 - 3, Board.yOf(display))
        assertEquals(index, LiveTracker.toDisplay(display, flipped = true))
    }
}
