package com.xq.assist.capture

import com.xq.assist.core.Board
import com.xq.assist.core.Move
import com.xq.assist.core.Pieces
import com.xq.assist.core.Rules
import kotlin.math.abs

/**
 * 实时局面跟踪：用「整盘吻合度」判断局面，而不是用帧差反推着法。
 *
 * ## 为什么换掉帧差反推
 *
 * 旧做法是「哪几格变了 → 反推唯一合法着法」，两个致命弱点：
 * 1. **会累积**：一步没解释成功，后面的推理全部建立在错位棋盘上；
 * 2. **阈值脆弱**：落点被高亮/箭头/标注染色、边缘格擦边，都会让那一步
 *    判不出来，于是频繁暂停。
 *
 * ## 现在的做法
 *
 * 象棋里棋子**永远不会变兵种**（没有升变），所以整盘可以当成「已知的这批
 * 棋子该摆在哪」来校验：拿每格字形去和**本盘已知棋子**（而不是通用模板）
 * 比对，再看哪个合法着法能解释出吻合度最高的整盘布局。
 *
 * 整盘 90 格的总分让单格噪声几乎不影响结果；而错一步会让起点/落点两格
 * 明显不吻合，代价立刻显现。每帧独立判定，**不会累积**。
 */
object LiveTracker {

    /** 「棋盘说这格有子 / 没子」与实际不符时，扣多少分。 */
    private const val OCCUPANCY_PENALTY = 0.45f

    /** 整盘平均吻合度达到这个值才认为「这一步就是它」。 */
    private const val MATCH_ACCEPT = 0.60f

    /** 最优与次优差距太小说明两种解释都说得通，宁可再等一帧。 */
    private const val MARGIN_MIN = 0.010f

    /** 没有任何参考字形时的中性分（只能要求「这格有子」）。 */
    private const val NEUTRAL = 0.75f

    /** 两层搜索的候选上限与时间上限。 */
    private const val TWO_PLY_BUDGET = 4_000
    private const val TWO_PLY_TIME_NS = 120_000_000L

    /** 一枚棋子的参考：字形指纹 + 字色暖度（区分红黑同形字）。 */
    class Ref(val shape: FloatArray, val warm: Float)

    /**
     * 本盘棋子的参考库。
     *
     * key 是完整棋子码（阵营 + 兵种）。同兵种同阵营的多枚棋子在画面上完全
     * 一样，每个棋子码保留少量参考即可——我们只关心**布局**，同形棋子互换
     * 身份在棋理上等价。
     */
    class Refs(val byCode: Map<Int, List<Ref>>) {
        val codes: IntArray = byCode.keys.toIntArray()
        val isEmpty: Boolean get() = byCode.isEmpty()
    }

    /** 判定结果：这一帧相对 [board] 发生了哪些着法；空列表表示没走子。 */
    class Located(val moves: List<Move>, val score: Float)

    /** 规范化格子 → 屏幕显示格子（翻转视角时 180° 映射）。 */
    fun toDisplay(index: Int, flipped: Boolean): Int {
        if (!flipped) return index
        val x = Board.xOf(index)
        val y = Board.yOf(index)
        return Board.index(Board.COLS - 1 - x, Board.ROWS - 1 - y)
    }

    /** 用一张**干净**（悬浮层已摘掉）的帧为当前局面建立参考库。 */
    fun buildRefs(
        board: Board,
        probe: Recognizer.FrameProbe,
        flipped: Boolean,
    ): Refs {
        val map = LinkedHashMap<Int, MutableList<Ref>>()
        for (i in 0 until Board.SIZE) {
            val piece = board.at(i)
            if (piece == Pieces.EMPTY) continue
            val cell = probe.cells[toDisplay(i, flipped)] ?: continue
            val list = map.getOrPut(piece) { ArrayList(2) }
            // 同码棋子最多留 2 份参考，够用又不浪费。
            if (list.size < 2) list.add(Ref(cell.signature, cell.warm))
        }
        return Refs(map)
    }

    /**
     * 判断这一帧对应的是哪一种局面。
     *
     * @param changed 本帧相对当前局面是否有可见变化；false 时直接返回「没走子」
     * @return 最佳解释；无法确定时返回 null（调用方应等下一帧）
     */
    fun locate(
        board: Board,
        flipped: Boolean,
        probe: Recognizer.FrameProbe,
        refs: Refs,
        source: GameSource,
        changed: Boolean,
    ): Located? {
        val evaluator = Evaluator(board, probe, refs, source, flipped)
        val base = evaluator.value()
        if (!changed) return Located(emptyList(), base)

        var bestScore = base
        var best: List<Move> = emptyList()
        var second = -2f

        // 一层：任何一方的一步。起点在画面上仍然有子说明这一步没发生，跳过。
        for (side in intArrayOf(Pieces.RED, Pieces.BLACK)) {
            for (move in Rules.genLegalMoves(board, side)) {
                if (evaluator.occupiedOnScreenAt(move.from)) continue
                val value = evaluator.after(move)
                if (value > bestScore) {
                    second = maxOf(second, bestScore)
                    bestScore = value
                    best = listOf(move)
                } else if (value > second) {
                    second = value
                }
            }
        }

        // 一层不够才试两层（连抓两帧跨了两步、或对手已经连着走完）。
        // 两层只在「一层已经见过线路、但要求更高把握」时使用，且硬性限时，
        // 绝不把实时跟踪卡在这上面。
        if (bestScore < MATCH_ACCEPT || bestScore - second < MARGIN_MIN) {
            val deadline = System.nanoTime() + TWO_PLY_TIME_NS
            var budget = TWO_PLY_BUDGET
            for (side in intArrayOf(Pieces.RED, Pieces.BLACK)) {
                val opponent = Pieces.otherSide(side)
                for (first in Rules.genLegalMoves(board, side)) {
                    if (budget <= 0 || System.nanoTime() >= deadline) break
                    // 第一步的起点必须真的（按画面）空出来；第一步的落点必须在
                    // 画面上有子——两层连用这两条就足以砍掉绝大部分候选。
                    if (evaluator.occupiedOnScreenAt(first.from)) continue
                    if (!evaluator.occupiedOnScreenAt(first.to)) continue
                    val twoPly = evaluator.afterTwo(first, opponent) ?: continue
                    budget -= 1 + evaluator.lastBranchCount
                    if (twoPly.value > bestScore) {
                        second = maxOf(second, bestScore)
                        bestScore = twoPly.value
                        best = twoPly.moves
                    } else if (twoPly.value > second) {
                        second = twoPly.value
                    }
                }
            }
        }

        if (best.isEmpty()) return null
        if (bestScore < MATCH_ACCEPT) return null
        if (bestScore - second < MARGIN_MIN) return null
        return Located(best, bestScore)
    }

    /** 整盘吻合度（全部格子）。供诊断使用。 */
    fun score(
        board: Board,
        flipped: Boolean,
        probe: Recognizer.FrameProbe,
        refs: Refs,
        source: GameSource,
    ): Float = Evaluator(board, probe, refs, source, flipped).value()

    /**
     * 增量求分器。
     *
     * 维护当前局面的 (总分和, 棋子数, 惩罚数)，支持临时把某格改成另一枚棋子
     * 后取值、再还原。这样评估一个候选只需改两格，不必重算 90 格。
     *
     * 单格分数按 (棋子码, 格子) 缓存——同一枚棋子在同一个位置，无论它从哪
     * 儿来的，分数都一样。
     */
    private class Evaluator(
        board: Board,
        private val probe: Recognizer.FrameProbe,
        private val refs: Refs,
        private val source: GameSource,
        private val flipped: Boolean,
    ) {
        private val occupies = BooleanArray(Board.SIZE) { i ->
            source.probeOccupied(probe.cells[toDisplay(i, flipped)])
        }

        private val codeIndex: Map<Int, Int> =
            refs.codes.withIndex().associate { (i, code) -> code to i }

        /** (棋子码 × 格子) 的单格分数缓存；NaN 表示还没算。 */
        private val cache = FloatArray(refs.codes.size * Board.SIZE) { Float.NaN }

        /** 当前（可变）局面，用于增量替换与还原。 */
        private val pieces = IntArray(Board.SIZE) { board.at(it) }

        private var sum = 0f
        private var count = 0
        private var penalty = 0

        /** 上一次 [afterTwo] 的分支数（给外层预算用）。 */
        var lastBranchCount: Int = 0
            private set

        init {
            for (i in 0 until Board.SIZE) addContribution(pieces[i], i)
        }

        fun value(): Float {
            val mean = if (count > 0) sum / count else 0f
            return mean - OCCUPANCY_PENALTY * penalty
        }

        /** 走完一步之后的整盘分（不改变自身状态）。 */
        fun after(move: Move): Float {
            val fromPiece = pieces[move.from]
            val toPiece = pieces[move.to]
            setCell(move.from, Pieces.EMPTY)
            setCell(move.to, fromPiece)
            val value = value()
            // 还原
            setCell(move.to, toPiece)
            setCell(move.from, fromPiece)
            return value
        }

        /**
         * 走完两步之后的最佳整盘分。
         *
         * @param opponent 第二步的走子方
         */
        fun afterTwo(
            first: Move,
            opponent: Int,
        ): TwoPly? {
            val fromPiece = pieces[first.from]
            val toPiece = pieces[first.to]
            setCell(first.from, Pieces.EMPTY)
            setCell(first.to, fromPiece)

            val middle = Board(pieces.copyOf())
            var bestValue: Float? = null
            var bestMoves: List<Move> = emptyList()
            var branches = 0

            for (second in Rules.genLegalMoves(middle, opponent)) {
                branches++
                val secondFrom = pieces[second.from]
                val secondTo = pieces[second.to]
                setCell(second.from, Pieces.EMPTY)
                setCell(second.to, secondFrom)
                val value = value()
                setCell(second.to, secondTo)
                setCell(second.from, secondFrom)

                if (bestValue == null || value > bestValue) {
                    bestValue = value
                    bestMoves = listOf(first, second)
                }
            }

            setCell(first.to, toPiece)
            setCell(first.from, fromPiece)
            lastBranchCount = branches
            val value = bestValue ?: return null
            return TwoPly(value, bestMoves)
        }

        class TwoPly(val value: Float, val moves: List<Move>)

        /**
         * 这一格在**画面上**看起来还有棋子吗？
         *
         * 剪枝用：某一步的起点在画面上仍有棋子，说明这一步还没发生（多半是
         * 抓到了动画中间帧），不必为它评估。
         */
        fun occupiedOnScreenAt(index: Int): Boolean = occupies[index]

        // ---------------------------------------------------------------- 增量

        private fun setCell(index: Int, newPiece: Int) {
            val old = pieces[index]
            if (old == newPiece) return
            removeContribution(old, index)
            pieces[index] = newPiece
            addContribution(newPiece, index)
        }

        private fun addContribution(piece: Int, index: Int) {
            if (piece == Pieces.EMPTY) {
                if (occupies[index]) penalty++
                return
            }
            if (!occupies[index]) {
                penalty++
                return
            }
            sum += cellScore(piece, index)
            count++
        }

        private fun removeContribution(piece: Int, index: Int) {
            if (piece == Pieces.EMPTY) {
                if (occupies[index]) penalty--
                return
            }
            if (!occupies[index]) {
                penalty--
                return
            }
            sum -= cellScore(piece, index)
            count--
        }

        private fun cellScore(piece: Int, index: Int): Float {
            val ci = codeIndex[piece] ?: return NEUTRAL
            val slot = ci * Board.SIZE + index
            val cached = cache[slot]
            if (!cached.isNaN()) return cached

            val cell = probe.cells[toDisplay(index, flipped)]
            val refsForPiece = refs.byCode[piece]
            val value = if (cell == null || refsForPiece.isNullOrEmpty()) {
                NEUTRAL
            } else {
                var best = -1f
                for (ref in refsForPiece) {
                    val shape = Recognizer.signatureSimilarity(ref.shape, cell.signature)
                    if (shape < 0f) continue
                    val v = shape * colorFactor(ref.warm, cell.warm)
                    if (v > best) best = v
                }
                if (best < 0f) NEUTRAL else best
            }
            cache[slot] = value
            return value
        }

        /**
         * 红黑同形字（车/马/炮/兵…）只能靠字色区分。
         *
         * 差值 ≤0.30 视为同色不扣分；≥0.60 视为异色，压到 0.35；
         * 中间线性过渡，容忍高亮/标注造成的轻度色偏。
         */
        private fun colorFactor(refWarm: Float, cellWarm: Float): Float {
            val d = abs(refWarm - cellWarm)
            return when {
                d <= 0.30f -> 1f
                d >= 0.60f -> 0.35f
                else -> 1f - (d - 0.30f) / 0.30f * 0.65f
            }
        }
    }
}
