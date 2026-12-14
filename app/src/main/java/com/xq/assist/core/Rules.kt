package com.xq.assist.core

/**
 * 中国象棋规则内核（移植自 xq/core/rules.py）。
 *
 * 保留的关键细节：
 * - 炮吃子必须恰好隔一个炮架，不吃子时不能越子；
 * - 马腿取长边方向的中点，象眼取田字中心；
 * - 相/象不过河；
 * - 兵/卒以起点判断是否过河，永不后退；
 * - 将帅照面视为双方同时被将。
 */
object Rules {

    const val NATURAL_LIMIT_HALF_MOVES = 120

    /**
     * 子力超量时，置信度低于此值的那个判为误检、直接删除。
     *
     * 只用在「超量」场景：此时至少要删一个，删掉低置信的误检比把它改成
     * 另一种棋子安全得多。真棋子被超量误判时通常分数不低（历史真车最低
     * 0.41），而空位白点误检只有 0.11–0.38。
     */
    private const val LOW_CONF_DROP = 0.40f

    private val LINES = arrayOf(
        intArrayOf(1, 0), intArrayOf(-1, 0), intArrayOf(0, 1), intArrayOf(0, -1),
    )

    private val HORSE_OFFSETS = arrayOf(
        intArrayOf(1, 2), intArrayOf(2, 1), intArrayOf(2, -1), intArrayOf(1, -2),
        intArrayOf(-1, -2), intArrayOf(-2, -1), intArrayOf(-2, 1), intArrayOf(-1, 2),
    )

    private val ELEPHANT_POINTS = arrayOf(
        // RED
        setOf(
            2 to 9, 6 to 9, 0 to 7, 4 to 7, 8 to 7, 2 to 5, 6 to 5,
        ),
        // BLACK
        setOf(
            2 to 0, 6 to 0, 0 to 2, 4 to 2, 8 to 2, 2 to 4, 6 to 4,
        ),
    )

    private val MAX_PIECE_COUNT = mapOf(
        Pieces.KING to 1,
        Pieces.ADVISOR to 2,
        Pieces.ELEPHANT to 2,
        Pieces.HORSE to 2,
        Pieces.ROOK to 2,
        Pieces.CANNON to 2,
        Pieces.PAWN to 5,
    )

    private val KIND_NAMES = mapOf(
        Pieces.KING to "帅/将",
        Pieces.ADVISOR to "仕/士",
        Pieces.ELEPHANT to "相/象",
        Pieces.HORSE to "马",
        Pieces.ROOK to "车",
        Pieces.CANNON to "炮",
        Pieces.PAWN to "兵/卒",
    )

    private fun sideName(side: Int) = if (side == Pieces.RED) "红" else "黑"

    fun inPalace(side: Int, x: Int, y: Int): Boolean {
        if (x < 3 || x > 5) return false
        return if (side == Pieces.RED) y in 7..9 else y in 0..2
    }

    fun pieceTypeLimit(kind: Int): Int = MAX_PIECE_COUNT[kind] ?: 99

    /**
     * 该交叉点是否是该方象/相的合法落点（共 7 个）。
     *
     * 识别时用它仲裁「象 vs 马」：象只能在固定点，马可以去任何地方。
     */
    fun isElephantPoint(side: Int, x: Int, y: Int): Boolean =
        (x to y) in ELEPHANT_POINTS[side]

    /** 单个棋子落点是否在合法区域（不考虑数量/照面）。 */
    fun piecePlacementLegal(piece: Int, x: Int, y: Int): Boolean {
        val side = Pieces.sideOf(piece)
        return when (Pieces.typeOf(piece)) {
            Pieces.KING, Pieces.ADVISOR -> inPalace(side, x, y)
            Pieces.ELEPHANT -> (x to y) in ELEPHANT_POINTS[side]
            Pieces.PAWN -> {
                // 底线之后不可能有兵/卒。
                val notBehind = if (side == Pieces.RED) y <= 6 else y >= 3
                // **未过河时只能直走**，所以列号必为偶数。奇数列的兵/卒
                // 只可能是过河后横走过来的 —— 这条以前漏了，导致
                // 「黑车被认成黑卒」时摆出 x=1、y=4 这种不可能的局面，
                // 皮卡鱼直接拒收（BLACK pawn(s) on invalid positions），
                // 界面却只显示「引擎未给出着法 / 0ms」。
                val ownSide = if (side == Pieces.RED) y >= 5 else y <= 4
                notBehind && (!ownSide || x % 2 == 0)
            }
            else -> true
        }
    }

    /**
     * 按「位置合法性」纠正类别误判，返回纠正了几处。
     *
     * 为什么需要：模板 + MLP 识别会把字形接近的棋子认错 —— 实测高发的是
     * **馬 → 象**、**仕 → 相**。而象只能落在 7 个固定点，一旦把马认成象，
     * 位置就「非法」，导致整个局面被判定为不可分析、直接中断。
     *
     * 这里不直接报错，而是先把非法棋子改成「在该位置合法」的类别：
     * 马/车/炮可以在任何位置，所以它们是安全的兜底。只有当同阵营里
     * 连兜底都不合法时才留原样，交给上层报告。
     *
     * 这个动作是**纯规则推断**，不引入猜测：象到不了的点，那它就不是象。
     */
    /**
     * 一处类别纠正的记录。
     *
     * 这两个修复函数原来只返回「改了几处」，用户在悬浮层看到「已按规则纠正
     * 2 处」却**不知道是哪两格**，没法判断该不该信任这一步的结论。
     * 这里把 (格子, 原类别, 新类别, 原因) 一并带出来，供界面标注与日志用。
     */
    data class Fix(
        /** 规范坐标（黑在上、红在下）下的格下标。 */
        val index: Int,
        val from: Int,
        val to: Int,
        val reason: String,
    )

    fun repairIllegalPlacements(
        board: Board,
        record: MutableList<Fix>? = null,
        /**
         * 该格模型的次优类别（没有就返回 [Pieces.EMPTY]）。
         *
         * 非法类别往往「错得接近」：车被认成卒、马被认成象，次优类别经常
         * 就是真值。优先采用它，比按固定顺序猜（永远先试马）准得多 ——
         * 后者会把一颗车改成马，虽然合法，局面仍然错。
         */
        runnerUp: ((Int) -> Int)? = null,
        /** 该格置信度；配合 [minTrust] 判断「位置非法」是否其实只是误检。 */
        confidence: ((Int) -> Float)? = null,
        /**
         * 低于这个置信度、且位置非法的棋子，**直接判为误检删除**，
         * 而不是改成另一个类别。
         *
         * 用户实测过「空位被认成黑士 0.38」，旧逻辑会把它改成马 —— 于是
         * 平白多出一颗子。空位、走子白点、河界文字都容易触发这种误检，
         * 它们的共同点是**置信度低且落在不可能的位置**；而真棋子掉置信度
         * 时位置通常是合法的（比如边角的车），不该删。
         */
        minTrust: Float = 0.45f,
    ): Int {
        var fixed = 0
        for (idx in board.cells.indices) {
            val piece = board.cells[idx]
            if (piece == Pieces.EMPTY) continue
            val x = Board.xOf(idx)
            val y = Board.yOf(idx)
            if (piecePlacementLegal(piece, x, y)) continue

            // 低置信 + 位置非法 → 大概率是空位/文字被误检，直接删掉
            if (confidence != null && confidence(idx) < minTrust) {
                board.set(x, y, Pieces.EMPTY)
                record?.add(Fix(idx, piece, Pieces.EMPTY, "低置信且位置非法，判为误检"))
                fixed++
                continue
            }

            val side = Pieces.sideOf(piece)
            var replacement = Pieces.EMPTY

            // 1) 模型自己的次优类别：同阵营且在该点合法就直接采用
            val alt = runnerUp?.invoke(idx) ?: Pieces.EMPTY
            if (alt != Pieces.EMPTY && alt != piece &&
                Pieces.sideOf(alt) == side && piecePlacementLegal(alt, x, y)
            ) {
                replacement = alt
            }

            // 2) 退路：在「字形相近」的类别里找合法替代，
            //    避免把象改成炮这种离谱修正
            if (replacement == Pieces.EMPTY) {
                val alternatives = intArrayOf(
                    Pieces.HORSE, Pieces.ROOK, Pieces.CANNON, Pieces.PAWN,
                )
                for (kind in alternatives) {
                    val candidate = Pieces.pieceOf(side, kind)
                    if (piecePlacementLegal(candidate, x, y)) {
                        replacement = candidate
                        break
                    }
                }
            }

            if (replacement != Pieces.EMPTY) {
                board.set(x, y, replacement)
                record?.add(Fix(idx, piece, replacement, "该点不可能是${KIND_NAMES[Pieces.typeOf(piece)]}"))
                fixed++
            }
        }
        return fixed
    }

    /**
     * 按「子力上限」纠正类别误判，返回纠正了几处。
     *
     * 与 [repairIllegalPlacements] 互补：那一条只能抓「位置非法」，而
     * **车↔马互认在位置上永远合法**（两者都能去任何一点），抓不到。
     * 但每种棋子的数量是硬上限：车马炮各 2 个、仕象各 2 个、兵 5 个。
     * 用户实测遇到过「红车被认成红马」，那一行就会出现 3 个马 —— 这正是
     * 可以纯靠规则发现的矛盾。
     *
     * 修法：某类超量时，把**置信度最低**的那几个改成同阵营里数量还欠缺、
     * 且位置合法的相近兵种（车/马/炮互为近形）。只在同阵营内替换，
     * 绝不跨颜色 —— 颜色判断几乎不会错（实测整盘 100% 正确）。
     *
     * @param confidence 可选的 (格下标 -> 置信度)，用来决定改哪一个
     */
    fun repairOverCount(
        board: Board,
        confidence: (Int) -> Float = { 1f },
        record: MutableList<Fix>? = null,
        /**
         * 该格模型的次优类别（没有就返回 [Pieces.EMPTY]）。
         *
         * 这一步和 [repairIllegalPlacements] 同样关键：原来只按固定顺序猜
         * （车/马/炮里永远先试马），于是「车被认成卒」会被改成**马** ——
         * 从错误的卒改成错误的马，两次都错，而次优类别往往就是车。
         */
        runnerUp: ((Int) -> Int)? = null,
    ): Int {
        var fixed = 0
        val kinds = intArrayOf(
            Pieces.ROOK, Pieces.HORSE, Pieces.CANNON,
            Pieces.ELEPHANT, Pieces.ADVISOR, Pieces.PAWN, Pieces.KING,
        )
        for (side in intArrayOf(Pieces.RED, Pieces.BLACK)) {
            for (kind in kinds) {
                val limit = pieceTypeLimit(kind)
                val at = ArrayList<Int>()
                for (idx in board.cells.indices) {
                    val p = board.cells[idx]
                    if (p == Pieces.EMPTY) continue
                    if (Pieces.sideOf(p) != side || Pieces.typeOf(p) != kind) continue
                    at.add(idx)
                }
                if (at.size <= limit) continue
                // 超出上限的数量，从置信度最低的开始改
                at.sortBy { confidence(it) }
                var excess = at.size - limit
                for (idx in at) {
                    if (excess <= 0) break
                    val x = Board.xOf(idx)
                    val y = Board.yOf(idx)
                    val wrong = board.cells[idx]
                    // 低置信的超量棋子多半是**误检**（空位白点、河界文字），
                    // 直接删掉，而不是「改成另一种棋子」—— 后者会凭空造子：
                    // 实测空位误检成士 0.11、士超量后被改成车，局面里就多了
                    // 一辆根本不存在的车；真马 0.56 被改成车同理。
                    // 真棋子的置信度通常远高于这个门槛。
                    if (confidence(idx) < LOW_CONF_DROP) {
                        board.set(x, y, Pieces.EMPTY)
                        record?.add(Fix(idx, wrong, Pieces.EMPTY, "低置信误检，直接删除"))
                        fixed++
                        excess--
                        continue
                    }
                    fun freeCount(cand: Int): Int {
                        var n = 0
                        for (j in board.cells.indices) if (board.cells[j] == cand) n++
                        return n
                    }
                    // 1) 优先用模型自己的次优类别：车被认成卒时，次优常是车，
                    //    这样能一步改到真值，而不是按固定顺序改成马。
                    var replacement = Pieces.EMPTY
                    val alt = runnerUp?.invoke(idx) ?: Pieces.EMPTY
                    if (alt != Pieces.EMPTY && alt != wrong &&
                        Pieces.sideOf(alt) == side &&
                        piecePlacementLegal(alt, x, y) &&
                        freeCount(alt) < pieceTypeLimit(Pieces.typeOf(alt))
                    ) {
                        replacement = alt
                    }
                    // 2) 退路：同阵营里「还有空位」的相近兵种（车/马/炮优先）
                    if (replacement == Pieces.EMPTY) {
                        for (altKind in intArrayOf(
                            Pieces.HORSE, Pieces.ROOK, Pieces.CANNON, Pieces.PAWN,
                        )) {
                            if (altKind == kind) continue
                            val cand = Pieces.pieceOf(side, altKind)
                            if (!piecePlacementLegal(cand, x, y)) continue
                            if (freeCount(cand) >= pieceTypeLimit(altKind)) continue
                            replacement = cand
                            break
                        }
                    }
                    if (replacement != Pieces.EMPTY) {
                        board.set(x, y, replacement)
                        record?.add(
                            Fix(
                                idx, wrong, replacement,
                                "${KIND_NAMES[kind]}超出上限（${at.size} 个，最多 $limit）",
                            ),
                        )
                        fixed++
                        excess--
                    }
                }
            }
        }
        return fixed
    }

    /**
     * 低置信的兵/卒，若**次优类别是车**，改回车。
     *
     * 楚河汉界四个字压在格子上时，模板 + MLP 识别会把「車」认成「卒」且分数极低
     * （实测同一格同时有 卒 0.17 / 车 0.24 两个框，归格取错了低的那个）。
     * 这类错误既不超子力上限、位置也合法，前面三条规则都抓不到。
     *
     * 条件故意收得很窄，避免误伤真卒：
     * - 置信度 < [maxConf]（真卒通常 0.6 以上）
     * - 次优类别必须是**同阵营的车**（不是马/炮/象）
     * - 车在该点合法、且该方车数没到 2 个
     */
    fun repairLowConfidencePawn(
        board: Board,
        confidence: (Int) -> Float,
        runnerUp: (Int) -> Int,
        record: MutableList<Fix>? = null,
        maxConf: Float = 0.30f,
    ): Int {
        var fixed = 0
        for (idx in board.cells.indices) {
            val pawn = board.cells[idx]
            if (pawn == Pieces.EMPTY || Pieces.typeOf(pawn) != Pieces.PAWN) continue
            if (confidence(idx) >= maxConf) continue
            val rook = runnerUp(idx)
            if (rook == Pieces.EMPTY || Pieces.typeOf(rook) != Pieces.ROOK) continue
            if (Pieces.sideOf(rook) != Pieces.sideOf(pawn)) continue
            val x = Board.xOf(idx)
            val y = Board.yOf(idx)
            if (!piecePlacementLegal(rook, x, y)) continue
            var count = 0
            for (j in board.cells.indices) if (board.cells[j] == rook) count++
            if (count >= pieceTypeLimit(Pieces.ROOK)) continue
            board.set(x, y, rook)
            record?.add(Fix(idx, pawn, rook, "低置信卒，次优为车"))
            fixed++
        }
        return fixed
    }

    /** 棋子是否落在合法区域；返回第一个原因或 null。 */
    fun invalidPlacement(board: Board): String? {
        val counts = Array(2) { HashMap<Int, Int>() }
        for (idx in board.cells.indices) {
            val piece = board.cells[idx]
            if (piece == Pieces.EMPTY) continue
            val side = Pieces.sideOf(piece)
            val kind = Pieces.typeOf(piece)
            val x = Board.xOf(idx)
            val y = Board.yOf(idx)
            counts[side][kind] = (counts[side][kind] ?: 0) + 1

            if ((kind == Pieces.KING || kind == Pieces.ADVISOR) &&
                !inPalace(side, x, y)
            ) {
                return "${sideName(side)}方${KIND_NAMES[kind]}在九宫之外"
            }
            if (kind == Pieces.ELEPHANT && (x to y) !in ELEPHANT_POINTS[side]) {
                return "${sideName(side)}方${KIND_NAMES[kind]}在非法位置"
            }
            if (kind == Pieces.PAWN) {
                if (side == Pieces.RED && y > 6) return "红兵退到了己方底线后"
                if (side == Pieces.BLACK && y < 3) return "黑卒退到了己方底线后"
                // 未过河只能直走 → 奇数列不可能。与 piecePlacementLegal 一致。
                val ownSide = if (side == Pieces.RED) y >= 5 else y <= 4
                if (ownSide && x % 2 != 0) {
                    return "${sideName(side)}方${KIND_NAMES[kind]}在不可能的位置（未过河却在奇数列）"
                }
            }
        }
        for (side in intArrayOf(Pieces.RED, Pieces.BLACK)) {
            for ((kind, limit) in MAX_PIECE_COUNT) {
                val n = counts[side][kind] ?: 0
                if (n > limit) {
                    return "${sideName(side)}方${KIND_NAMES[kind]}数量超过 $limit"
                }
            }
        }
        return null
    }

    private fun sign(n: Int): Int = if (n > 0) 1 else if (n < 0) -1 else 0

    /** 同列/同行两点之间的棋子数；不在直线返回 -1。 */
    private fun countBetween(board: Board, from: Int, to: Int): Int {
        val fx = Board.xOf(from)
        val fy = Board.yOf(from)
        val tx = Board.xOf(to)
        val ty = Board.yOf(to)
        if (fx != tx && fy != ty) return -1
        val dx = sign(tx - fx)
        val dy = sign(ty - fy)
        var x = fx + dx
        var y = fy + dy
        var count = 0
        while (x != tx || y != ty) {
            if (board.at(x, y) != Pieces.EMPTY) count++
            x += dx
            y += dy
        }
        return count
    }

    /** 单个棋子的走法是否合规（不考虑走后是否送将）。 */
    fun canPieceMove(
        board: Board, from: Int, to: Int, side: Int, pieceType: Int,
    ): Boolean {
        if (from == to) return false
        val fx = Board.xOf(from)
        val fy = Board.yOf(from)
        val tx = Board.xOf(to)
        val ty = Board.yOf(to)
        if (!Board.inBoard(tx, ty)) return false

        val target = board.at(to)
        if (target != Pieces.EMPTY && Pieces.sideOf(target) == side) return false

        val dx = tx - fx
        val dy = ty - fy
        val adx = kotlin.math.abs(dx)
        val ady = kotlin.math.abs(dy)

        when (pieceType) {
            Pieces.ROOK -> {
                if (dx != 0 && dy != 0) return false
                return countBetween(board, from, to) == 0
            }
            Pieces.CANNON -> {
                if (dx != 0 && dy != 0) return false
                val between = countBetween(board, from, to)
                return if (target != Pieces.EMPTY) between == 1 else between == 0
            }
            Pieces.HORSE -> {
                if (!((adx == 1 && ady == 2) || (adx == 2 && ady == 1))) return false
                val legX = if (adx == 2) fx + dx / 2 else fx
                val legY = if (ady == 2) fy + dy / 2 else fy
                return board.at(legX, legY) == Pieces.EMPTY
            }
            Pieces.ELEPHANT -> {
                if (adx != 2 || ady != 2) return false
                val crossed = if (side == Pieces.RED) ty < 5 else ty >= 5
                if (crossed) return false
                return board.at(fx + dx / 2, fy + dy / 2) == Pieces.EMPTY
            }
            Pieces.ADVISOR -> {
                if (adx != 1 || ady != 1) return false
                return inPalace(side, tx, ty)
            }
            Pieces.KING -> {
                if (adx + ady != 1) return false
                return inPalace(side, tx, ty)
            }
            Pieces.PAWN -> {
                val forward = if (side == Pieces.RED) -1 else 1
                val crossed = if (side == Pieces.RED) fy <= 4 else fy >= 5
                if (dy == forward && dx == 0) return true
                if (crossed && dy == 0 && adx == 1) return true
                return false
            }
        }
        return false
    }

    fun kingsFace(board: Board): Boolean {
        val redKing = board.findKing(Pieces.RED)
        val blackKing = board.findKing(Pieces.BLACK)
        if (redKing < 0 || blackKing < 0) return false
        val x = Board.xOf(redKing)
        if (x != Board.xOf(blackKing)) return false
        val y1 = Board.yOf(redKing)
        val y2 = Board.yOf(blackKing)
        val low = minOf(y1, y2)
        val high = maxOf(y1, y2)
        for (y in low + 1 until high) {
            if (board.at(x, y) != Pieces.EMPTY) return false
        }
        return true
    }

    /** 全盘扫描版：某方是否被将军（含照面、老将被吃）。 */
    fun isInCheck(board: Board, side: Int): Boolean {
        if (kingsFace(board)) return true
        val king = board.findKing(side)
        if (king < 0) return true
        val opponent = Pieces.otherSide(side)
        for (y in 0 until Board.ROWS) {
            for (x in 0 until Board.COLS) {
                val piece = board.at(x, y)
                if (piece == Pieces.EMPTY || Pieces.sideOf(piece) != opponent) continue
                if (canPieceMove(
                        board, Board.index(x, y), king, opponent, Pieces.typeOf(piece),
                    )
                ) {
                    return true
                }
            }
        }
        return false
    }

    fun makeMove(board: Board, move: Move): Board {
        val next = board.copy()
        next.setAt(move.to, board.at(move.from))
        next.setAt(move.from, Pieces.EMPTY)
        return next
    }

    /** 从将/帅反向找攻击者，语义与 isInCheck 一致但更快。 */
    fun isAttacked(board: Board, side: Int): Boolean {
        if (kingsFace(board)) return true
        val king = board.findKing(side)
        if (king < 0) return true
        val opponent = Pieces.otherSide(side)
        val kx = Board.xOf(king)
        val ky = Board.yOf(king)

        for (dir in LINES) {
            val dx = dir[0]
            val dy = dir[1]
            var x = kx + dx
            var y = ky + dy
            var distance = 1
            var screenFound = false
            while (Board.inBoard(x, y)) {
                val p = board.at(x, y)
                if (p != Pieces.EMPTY) {
                    val isOpponent = Pieces.sideOf(p) == opponent
                    if (!screenFound) {
                        if (isOpponent) {
                            when (Pieces.typeOf(p)) {
                                Pieces.ROOK -> return true
                                Pieces.KING -> if (distance == 1) return true
                                Pieces.PAWN -> {
                                    if (distance == 1) {
                                        val forward = if (opponent == Pieces.RED) -1 else 1
                                        val forwardAttack = dy == -forward && dx == 0
                                        val crossed = if (opponent == Pieces.RED) {
                                            y <= 4
                                        } else {
                                            y >= 5
                                        }
                                        if (forwardAttack || (dy == 0 && crossed)) return true
                                    }
                                }
                            }
                        }
                        screenFound = true
                    } else {
                        if (isOpponent && Pieces.typeOf(p) == Pieces.CANNON) return true
                        break
                    }
                }
                x += dx
                y += dy
                distance++
            }
        }

        for (off in HORSE_OFFSETS) {
            val dx = off[0]
            val dy = off[1]
            val hx = kx + dx
            val hy = ky + dy
            if (!Board.inBoard(hx, hy)) continue
            val p = board.at(hx, hy)
            if (p == Pieces.EMPTY || Pieces.sideOf(p) != opponent) continue
            if (Pieces.typeOf(p) != Pieces.HORSE) continue
            val legX = if (kotlin.math.abs(dx) == 2) hx - dx / 2 else hx
            val legY = if (kotlin.math.abs(dy) == 2) hy - dy / 2 else hy
            if (board.at(legX, legY) == Pieces.EMPTY) return true
        }
        return false
    }

    /** 单个着法是否完全合法（含走后不送将）。引擎返回的着法必须过这一关。 */
    fun isLegalMove(board: Board, move: Move, side: Int): Boolean {
        if (!Board.inBoard(move.fromX, move.fromY) ||
            !Board.inBoard(move.toX, move.toY)
        ) {
            return false
        }
        val piece = board.at(move.from)
        if (piece == Pieces.EMPTY || Pieces.sideOf(piece) != side) return false
        if (!canPieceMove(board, move.from, move.to, side, Pieces.typeOf(piece))) {
            return false
        }
        return !isAttacked(makeMove(board, move), side)
    }

    fun genLegalMoves(board: Board, side: Int): List<Move> {
        val moves = ArrayList<Move>()
        for (from in 0 until Board.SIZE) {
            val piece = board.at(from)
            if (piece == Pieces.EMPTY || Pieces.sideOf(piece) != side) continue
            val pt = Pieces.typeOf(piece)
            for (to in 0 until Board.SIZE) {
                if (to == from) continue
                if (!canPieceMove(board, from, to, side, pt)) continue
                if (isAttacked(makeMove(board, Move(from, to)), side)) continue
                moves.add(Move(from, to))
            }
        }
        return moves
    }

    fun hasLegalMoves(board: Board, side: Int): Boolean {
        for (from in 0 until Board.SIZE) {
            val piece = board.at(from)
            if (piece == Pieces.EMPTY || Pieces.sideOf(piece) != side) continue
            val pt = Pieces.typeOf(piece)
            for (to in 0 until Board.SIZE) {
                if (to == from) continue
                if (!canPieceMove(board, from, to, side, pt)) continue
                if (!isAttacked(makeMove(board, Move(from, to)), side)) return true
            }
        }
        return false
    }
}
