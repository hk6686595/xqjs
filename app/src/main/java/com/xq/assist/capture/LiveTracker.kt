package com.xq.assist.capture

import com.xq.assist.core.Board
import com.xq.assist.core.Move
import com.xq.assist.core.Pieces
import com.xq.assist.core.Rules
import kotlin.math.abs

/**
 * 实时局面跟踪：用「整盘吻合度」判断局面，而不是用帧差反推着法。
 *
 * ## 为什么不用「哪几格变了 → 反推着法」
 *
 * 旧做法有两个致命弱点：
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
 *
 * ## 与识别算法的关系
 *
 * 这里**不认棋子类别**，只做「这格长得像不像本盘那枚棋子」。字形指纹来自
 * [PixelProbe]（不依赖兵种分类的纯像素特征），参考库由一次成功的整盘识别
 * 建立（[buildRefs]）。所以实时跟随期间不再跑模板 NCC / OCR / MLP 整盘识别，
 * 每轮只有 90 格像素采样 + 几次增量求分。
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

    /**
     * 三层搜索：只在「画面明显已经过去好几手」时启用。
     *
     * 典型场景是切出去回微信再切回来、或开局的连续快走；两层够不到，但用户
     * 完全不想为此点「分」重新识别。三层只做「每层起点必须按画面空出来」的
     * 强剪枝，配合硬时间上限，保证不会拖慢实时轮询。
     */
    private const val THREE_PLY_TIME_NS = 180_000_000L
    private const val THREE_PLY_BUDGET = 900

    /**
     * 追上多手的贪心串联：三层还不够时，用「逐层贪心 + 整盘校验」继续往前推。
     *
     * 为什么需要：对手快走（限时赛里常见）或用户切走一会儿，画面可能已经
     * 过去了 4–8 手。固定层数的全搜索会组合爆炸，但**贪心**只要每层挑当前
     * 整盘分最高的那一步、然后以新局面对下一层重新打分即可，每层成本
     * 与一层搜索相当。
     *
     * 安全性靠两道闸：每层仍要求「起点在画面上已空、落点在画面上有子」
     * 的强剪枝；整体最多追加 [CATCHUP_MAX_PLIES] 手，且总耗时受
     * [CATCHUP_TIME_NS] 约束。追不上就返回 null，由调用方走暂停流程。
     */
    private const val CATCHUP_MAX_PLIES = 6
    private const val CATCHUP_TIME_NS = 220_000_000L

    /** 贪心每层至少要达到的整盘分，避免把噪声当成着法一路串下去。 */
    private const val CATCHUP_MIN_STEP_SCORE = 0.55f

    /**
     * 帧差救援的最低增益与绝对分。
     *
     * 正常判定要求整盘分 ≥ [MATCH_ACCEPT]，但游戏高亮/落点字形差异会把
     * 一步正确着法压到 0.5 左右；此时只要帧差明确指出「哪些格空了、哪些格
     * 落了子」，就该按画面证据接受，而不是等 4 秒暂停。增益要求保证这一步
     * 确实让整盘更吻合，绝对分兜住纯噪声。
     */
    private const val RESCUE_MIN_GAIN = 0.03f
    private const val RESCUE_ABS_MIN = 0.25f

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

        /**
         * 补充一份参考（同一棋子码最多留 [MAX_REFS_PER_CODE] 份）。
         *
         * 后半盘的光照、遮挡与开局不同，多留几份参考能让字形的比对更宽容；
         * 但也不能无限增长，否则单格比对会变慢。
         */
        fun withSample(piece: Int, sample: Ref): Refs {
            val existing = byCode[piece]
            if (existing == null) {
                val map = LinkedHashMap(byCode)
                map[piece] = listOf(sample)
                return Refs(map)
            }
            if (existing.size >= MAX_REFS_PER_CODE) return this
            // 已经和现有参考几乎一样就不重复占用名额。
            for (ref in existing) {
                val s = PixelProbe.signatureSimilarity(ref.shape, sample.shape)
                if (s >= 0.98f) return this
            }
            val map = LinkedHashMap(byCode)
            map[piece] = existing + sample
            return Refs(map)
        }
    }

    private const val MAX_REFS_PER_CODE = 3

    /** 判定结果：这一帧相对 [board] 发生了哪些着法；空列表表示没走子。 */
    class Located(
        val moves: List<Move>,
        val score: Float,
        /** true = 正常整盘分没达标，按帧差格子的救援路径接受。 */
        val rescued: Boolean = false,
    )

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
        probe: PixelProbe.FrameProbe,
        flipped: Boolean,
    ): Refs {
        val map = LinkedHashMap<Int, MutableList<Ref>>()
        for (i in 0 until Board.SIZE) {
            val piece = board.at(i)
            if (piece == Pieces.EMPTY) continue
            val cell = probe.cells[toDisplay(i, flipped)] ?: continue
            val list = map.getOrPut(piece) { ArrayList(MAX_REFS_PER_CODE) }
            if (list.size < MAX_REFS_PER_CODE) list.add(Ref(cell.signature, cell.warm))
        }
        return Refs(map)
    }

    /**
     * 判断这一帧对应的是哪一种局面。
     *
     * @param changed 本帧相对当前局面是否有可见变化；false 时直接返回「没走子」
     * @param sideToMove 当前局面的轮走方；已知时**第一步只能由它走**。
     *   对手很快回应时，一帧里会同时出现两步；如果允许双方都当第一步，
     *   「先你后对手」与「先对手后你」会得到完全相同的最终棋盘和整盘分，
     *   [MARGIN_MIN] 会把唯一正确的解释当成「分不清」而拒绝，跟踪从此卡死。
     * @param leftCells / [arrivedCells] / [changedCells] 帧差定位到的格子
     *   （规范化棋盘坐标）：起点空了 / 落点有子 / 指纹变化。正常判定因高亮
     *   或落点字形差异被卡住时，用这些画面证据做救援。
     * @return 最佳解释；无法确定时返回 null（调用方应等下一帧）
     */
    fun locate(
        board: Board,
        flipped: Boolean,
        probe: PixelProbe.FrameProbe,
        refs: Refs,
        source: GameSource,
        changed: Boolean,
        sideToMove: Int = -1,
        leftCells: Set<Int> = emptySet(),
        arrivedCells: Set<Int> = emptySet(),
        changedCells: Set<Int> = emptySet(),
    ): Located? {
        val strictSides = when (sideToMove) {
            Pieces.RED, Pieces.BLACK -> intArrayOf(sideToMove)
            else -> null
        }
        if (strictSides != null) {
            val strict = locateInternal(
                board, flipped, probe, refs, source, changed, strictSides,
                leftCells, arrivedCells, changedCells,
            )
            if (strict != null) return strict
        }
        // 轮走方推断错误时仍退回「双方都试」的旧兜底，避免一个错误的轮走方
        // 把整盘跟踪直接卡死。
        return locateInternal(
            board, flipped, probe, refs, source, changed,
            intArrayOf(Pieces.RED, Pieces.BLACK),
            leftCells, arrivedCells, changedCells,
        )
    }

    private fun locateInternal(
        board: Board,
        flipped: Boolean,
        probe: PixelProbe.FrameProbe,
        refs: Refs,
        source: GameSource,
        changed: Boolean,
        firstSides: IntArray,
        leftCells: Set<Int>,
        arrivedCells: Set<Int>,
        changedCells: Set<Int>,
    ): Located? {
        val evaluator = Evaluator(board, probe, refs, source, flipped)
        val base = evaluator.value()
        if (!changed) return Located(emptyList(), base)

        var bestScore = base
        var best: List<Move> = emptyList()
        var second = -2f

        // 一层：只考虑轮走方（未知时双方都试）。起点在画面上仍然有子说明
        // 这一步没发生，跳过。
        for (side in firstSides) {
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
        // 第一步仍必须由轮走方走，第二步由对手走；两层只在「一层已经见过
        // 线路、但要求更高把握」时使用，且硬性限时，绝不把实时跟踪卡在这上面。
        if (bestScore < MATCH_ACCEPT || bestScore - second < MARGIN_MIN) {
            val deadline = System.nanoTime() + TWO_PLY_TIME_NS
            var budget = TWO_PLY_BUDGET
            for (side in firstSides) {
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

        // 两层仍解释不了：多半是切出去又回来、或开局快走了好几手。用三层
        // 兜一次，让跟踪自己追上，而不是让用户点「分」重新识别。
        if (bestScore < MATCH_ACCEPT || bestScore - second < MARGIN_MIN) {
            val three = searchThreePly(evaluator, board, firstSides)
            if (three != null && three.value > bestScore) {
                second = maxOf(second, bestScore)
                bestScore = three.value
                best = three.moves
            }
        }

        // 三层还追不上（对手快走 / 切走较久）：逐层贪心继续往前推。
        // 这是「偶尔标注跟不上」最直接的解法——以前只能等 4 秒暂停再点「分」。
        if (bestScore < MATCH_ACCEPT || bestScore - second < MARGIN_MIN) {
            val catchUp = catchUpGreedy(board, refs, probe, source, flipped, firstSides)
            if (catchUp != null && catchUp.value > bestScore) {
                second = maxOf(second, bestScore)
                bestScore = catchUp.value
                best = catchUp.moves
            }
        }

        val accepted = best.isNotEmpty() &&
            bestScore >= MATCH_ACCEPT &&
            bestScore - second >= MARGIN_MIN
        if (accepted) return Located(best, bestScore)

        // 正常整盘判定被高亮/落点字形卡住：用帧差格子的画面证据救援。
        return rescueFromHints(
            board, probe, refs, source, flipped, firstSides,
            leftCells, arrivedCells, changedCells, base,
        )
    }

    /**
     * 帧差救援：正常整盘分没达标时，只在「画面明确空出来的起点」和
     * 「画面明确有子的落点」里找合法着法。
     *
     * 为什么需要：游戏的最后一步高亮（起点十字、落点圆环）会让同一枚
     * 棋子的字形指纹变化，正确着法的整盘分被压到 0.5 左右，达不到
     * [MATCH_ACCEPT]；但「哪格空了、哪格有子」是直接看到的，比字形更硬。
     * 这里只接受让整盘分相对 [base] 不明显变差的候选；起点已被帧差确认
     * 空出来时允许极小的回落（绝对占用判断可能被高亮误导）。
     */
    private fun rescueFromHints(
        board: Board,
        probe: PixelProbe.FrameProbe,
        refs: Refs,
        source: GameSource,
        flipped: Boolean,
        firstSides: IntArray,
        leftCells: Set<Int>,
        arrivedCells: Set<Int>,
        changedCells: Set<Int>,
        base: Float,
    ): Located? {
        if (leftCells.isEmpty() && arrivedCells.isEmpty() && changedCells.isEmpty()) {
            return null
        }
        fun fromHinted(index: Int): Boolean =
            index in leftCells || index in arrivedCells || index in changedCells

        fun toHinted(index: Int): Boolean =
            index in arrivedCells || index in leftCells || index in changedCells

        val evaluator = Evaluator(board, probe, refs, source, flipped)
        var bestScore = -2f
        var best: List<Move> = emptyList()

        // 一层：起点/落点都必须有画面变化的证据。快速两步时先接受其中
        // 一步，下一帧再接受另一步，标注最多慢 100ms，不会整盘卡死。
        for (side in firstSides) {
            for (move in Rules.genLegalMoves(board, side)) {
                if (!fromHinted(move.from)) continue
                if (!toHinted(move.to)) continue
                val value = evaluator.after(move)
                if (value > bestScore) {
                    bestScore = value
                    best = listOf(move)
                }
            }
        }

        // 两层：对手很快回应时，一步救援会因另一步未解释而分数不够，
        // 这里按同一组帧差格子把两步一起解释。
        for (side in firstSides) {
            val opponent = Pieces.otherSide(side)
            for (first in Rules.genLegalMoves(board, side)) {
                if (!fromHinted(first.from)) continue
                if (!toHinted(first.to)) continue
                val middle = Rules.makeMove(board, first)
                for (second in Rules.genLegalMoves(middle, opponent)) {
                    if (!fromHinted(second.from)) continue
                    if (!toHinted(second.to)) continue
                    val value = evaluator.valueAfter(board, listOf(first, second))
                    if (value > bestScore) {
                        bestScore = value
                        best = listOf(first, second)
                    }
                }
            }
        }

        if (best.isEmpty()) return null
        // 起点被帧差确认「空出来」时，绝对占用可能把起点十字误判成棋子；
        // 此时允许整盘分比 base 略低，否则要求明确提升。
        val sourceCell = best.first().from
        val sourceConfirmed = sourceCell in leftCells ||
            sourceCell in arrivedCells ||
            sourceCell in changedCells
        val minGain = if (sourceConfirmed) -0.05f else RESCUE_MIN_GAIN
        if (bestScore < base + minGain) return null
        if (bestScore < RESCUE_ABS_MIN) return null
        return Located(best, bestScore, rescued = true)
    }

    /**
     * 逐层贪心追赶：每一步只挑当前整盘分最高的合法着法，走出后继续。
     *
     * 与全搜索的区别是**不做回溯**——代价是可能错过「先弃子再吃回」这类
     * 组合，收益是层数可以做到 6 手而不爆炸。实时跟随的目标是「跟上画面」，
     * 不是求最优解释；只要最终整盘分够高，就说明这一串着法确实能还原画面。
     *
     * @return 追上时的着法序列与最终整盘分；追不上返回 null
     */
    private fun catchUpGreedy(
        board: Board,
        refs: Refs,
        probe: PixelProbe.FrameProbe,
        source: GameSource,
        flipped: Boolean,
        firstSides: IntArray,
    ): Evaluator.TwoPly? {
        val deadline = System.nanoTime() + CATCHUP_TIME_NS
        val moves = ArrayList<Move>(CATCHUP_MAX_PLIES)
        var current = board
        var lastStepScore = -2f
        // 已知轮走方时严格交替：两层/多层序列的最后一步决定下一步该谁走，
        // 让双方都能当「当前层」会推出「同方连走」的非法序列，把轮走方带偏。
        var side = if (firstSides.size == 1) firstSides[0] else -1

        for (step in 0 until CATCHUP_MAX_PLIES) {
            if (System.nanoTime() >= deadline) break
            val evaluator = Evaluator(current, probe, refs, source, flipped)
            if (evaluator.value() >= MATCH_ACCEPT) break

            var stepBest: Move? = null
            var stepValue = -2f
            val sides = if (side == -1) {
                intArrayOf(Pieces.RED, Pieces.BLACK)
            } else {
                intArrayOf(side)
            }
            for (s in sides) {
                for (move in Rules.genLegalMoves(current, s)) {
                    // 起点画面上还有子 → 这一步还没发生；落点画面上没子 →
                    // 这一步不可能发生。两条强剪枝，与单层搜索一致。
                    if (evaluator.occupiedOnScreenAt(move.from)) continue
                    if (!evaluator.occupiedOnScreenAt(move.to)) continue
                    val value = evaluator.after(move)
                    if (value > stepValue) {
                        stepValue = value
                        stepBest = move
                    }
                }
            }
            val move = stepBest ?: break
            // 这一层的最佳解释都没达到门槛，说明再往下推只是在拟合噪声。
            if (stepValue < CATCHUP_MIN_STEP_SCORE) break
            moves.add(move)
            lastStepScore = stepValue
            current = Rules.makeMove(current, move)
            if (side != -1) side = Pieces.otherSide(side)
        }

        if (moves.isEmpty()) return null
        // 用最终局面的整盘分做验收，而不是信任中间任何一步的分数：
        // 贪心可能一路挑到局部最优却与原画面不符，这一步是唯一的闸门。
        val finalScore = score(current, flipped, probe, refs, source)
        if (finalScore < MATCH_ACCEPT) return null
        return Evaluator.TwoPly(maxOf(finalScore, lastStepScore), moves)
    }

    /**
     * 三层搜索（带强剪枝与硬上限）。
     *
     * 只考虑「每一层起点在画面上确实空出来、落点在画面上确实有子」的分支：
     * 已经走掉的格子在最终画面里一定空着，这条约束能把绝大多数分支砍掉。
     */
    private fun searchThreePly(
        evaluator: Evaluator,
        board: Board,
        firstSides: IntArray,
    ): Evaluator.TwoPly? {
        val deadline = System.nanoTime() + THREE_PLY_TIME_NS
        var budget = THREE_PLY_BUDGET
        var bestValue = -2f
        var bestMoves: List<Move> = emptyList()

        fun tooSlow(): Boolean =
            budget <= 0 || System.nanoTime() >= deadline

        outer@ for (side in firstSides) {
            val side2 = Pieces.otherSide(side)
            for (first in Rules.genLegalMoves(board, side)) {
                if (tooSlow()) break@outer
                if (evaluator.occupiedOnScreenAt(first.from)) continue
                if (!evaluator.occupiedOnScreenAt(first.to)) continue

                val middle1 = Rules.makeMove(board, first)
                for (second in Rules.genLegalMoves(middle1, side2)) {
                    if (tooSlow()) break@outer
                    if (evaluator.occupiedOnScreenAt(second.from)) continue
                    if (!evaluator.occupiedOnScreenAt(second.to)) continue

                    val middle2 = Rules.makeMove(middle1, second)
                    for (third in Rules.genLegalMoves(middle2, side)) {
                        if (tooSlow()) break@outer
                        if (evaluator.occupiedOnScreenAt(third.from)) continue
                        if (!evaluator.occupiedOnScreenAt(third.to)) continue
                        budget--

                        val value = evaluator.valueAfter(
                            board, listOf(first, second, third),
                        )
                        if (value > bestValue) {
                            bestValue = value
                            bestMoves = listOf(first, second, third)
                        }
                    }
                }
            }
        }
        if (bestMoves.isEmpty()) return null
        return Evaluator.TwoPly(bestValue, bestMoves)
    }

    /** 整盘吻合度（全部格子）。供诊断与「是否仍然对得上」的判断使用。 */
    fun score(
        board: Board,
        flipped: Boolean,
        probe: PixelProbe.FrameProbe,
        refs: Refs,
        source: GameSource,
    ): Float = Evaluator(board, probe, refs, source, flipped).value()

    /**
     * 用一帧（已确认与 [board] 吻合）补充参考库。
     *
     * 后半盘的光照、遮挡、棋子密集度与开局不同；随着对局推进补充少量参考，
     * 能让整盘比对保持宽容。只在**判定成功后**调用，避免把错误局面写进参考。
     *
     * @return 新的参考库；没有需要补充的样本时原样返回
     */
    fun absorb(
        board: Board,
        flipped: Boolean,
        probe: PixelProbe.FrameProbe,
        refs: Refs,
        source: GameSource,
    ): Refs {
        var out = refs
        for (i in 0 until Board.SIZE) {
            val piece = board.at(i)
            if (piece == Pieces.EMPTY) continue
            val cell = probe.cells[toDisplay(i, flipped)] ?: continue
            if (!source.probeOccupied(cell)) continue
            // 只补充「已经确认吻合」的格子：和现有参考差太远的可能是误判，
            // 留着也不加分，反而会稀释判据。
            val existing = out.byCode[piece]
            val similar = existing?.any { ref ->
                PixelProbe.signatureSimilarity(ref.shape, cell.signature) >= 0.80f
            } ?: false
            if (similar) {
                out = out.withSample(piece, Ref(cell.signature, cell.warm))
            }
        }
        return out
    }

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
        private val probe: PixelProbe.FrameProbe,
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
         * 依次走完 [moves] 之后的整盘分（不改变自身状态）。
         *
         * 多层搜索用：把整条着法序列临时应用到局面上算一次分，再逐格还原。
         * 中间被吃掉的棋子也在栈里，还原顺序反过来就是。
         */
        fun valueAfter(board: Board, moves: List<Move>): Float {
            val undo = ArrayList<IntArray>(moves.size * 2)
            for (move in moves) {
                undo.add(intArrayOf(move.from, pieces[move.from]))
                undo.add(intArrayOf(move.to, pieces[move.to]))
                val moving = pieces[move.from]
                setCell(move.from, Pieces.EMPTY)
                setCell(move.to, moving)
            }
            val value = value()
            for (i in undo.indices.reversed()) {
                setCell(undo[i][0], undo[i][1])
            }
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
                    val shape = PixelProbe.signatureSimilarity(ref.shape, cell.signature)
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
