package com.xq.assist.capture

import android.graphics.Bitmap
import com.xq.assist.core.Board
import com.xq.assist.core.Fen
import com.xq.assist.core.Pieces
import com.xq.assist.core.Rules
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 整盘识别（移植自 xq/capture/recognize.py）。
 *
 * 两条独立证据：整图灰度 NCC + 笔画级字形 OCR；阵营靠字色（R−B）。
 * 这里保留了 PC 版实测出来的全部门槛，不要随手改：
 * 取样半径 0.34 格、判空 8%、NCC 0.30、OCR 救援 0.70、颜色 0.18/60。
 */
object Recognizer {

    const val SAMPLE_RADIUS = 0.34f

    /** 轮走方/玩家方「自动」哨兵值。 */
    const val SIDE_AUTO = -1

    private const val DARK_LUM = 120f

    /** 默认判空门槛；按游戏来源可覆盖（见 [GameSource.emptyDarkRatioMax]）。 */
    private const val EMPTY_DARK_RATIO_MAX = 0.08f
    private const val OCR_RESCUE_MIN_CONF = 0.70f
    private const val WEAK_MATCH_CONF = 0.20f

    /**
     * 低于此置信度时，在同一格内尝试「平移取样窗」重算一次。
     *
     * 取 0.55，与界面标橙色的阈值一致：用户能察觉到的低置信才值得多花时间，
     * 而正常帧里这种格子通常为 0（实测满盘 32 子时一次都不触发）。
     */
    private const val LOW_CONF_RETRY = 0.55f

    /** 重试时的取样窗平移量（像素）。±1 覆盖亚像素误差，±2 兜住 1.5px 的情况。 */
    private val RETRY_SHIFTS = arrayOf(
        1 to 0, -1 to 0, 0 to 1, 0 to -1,
        1 to 1, -1 to -1, 1 to -1, -1 to 1,
        2 to 0, -2 to 0, 0 to 2, 0 to -2,
    )
    private const val MAX_PIECES = 32
    private const val MAX_PIECES_TOLERANCE = 4
    private const val ILLEGAL_DROP_CONF = 0.80f

    /**
     * 增量识别的格子指纹尺寸（8×8）与「视为没变化」的平均像素差上限。
     *
     * 8×8 是在「能区分棋子进出」和「容忍抗锯齿/1px 渲染抖动」之间的折中：
     * 一颗棋子出现或消失会让均差远超 10，而轻微描边变化通常在 2–4。
     * 宁可把变化格多判几次，也不要把真变化当成没变。
     */
    private const val SIGNATURE_SIZE = 8
    private const val SIGNATURE_DIFF_MAX = 10f

    /**
     * 实时标注的「走了 / 落子」暗像素变化门槛。
     *
     * 取 0.07：天天象棋空格暗占比 0–0.03、棋子 ≥0.2，JJ 空格 ≤0.156、
     * 棋子 ≥0.26，真实走子至少变化 0.1；而棋盘高亮/动画渐变通常只有 0.02–0.04。
     * 悬浮层自己的标注在两帧之间若没挪动就不影响这个差值。
     */
    private const val LIVE_DARK_DROP = 0.07f
    private const val LIVE_DARK_RISE = 0.07f

    /**
     * 实时帧差用的指纹分辨率。
     *
     * 用 16×16 而不是整盘识别的 8×8：吃子时落点是从「马」变成「车」，
     * 两枚棋子都是深色字形，在 8×8 上平均亮度差很容易低于阈值，于是这步
     * 吃子反推不出来。16×16 能看清字形差异。
     */
    private const val LIVE_SIGNATURE_SIZE = 16

    /**
     * 颜色判定的兜底门槛（正常路径走整盘自适应 [sideSplit]，这里只在
     * 分界不可信时用）。
     *
     * 从 0.12 降到 0.05：实测真实对局页黑棋的 redness 最低只有 -0.11，
     * 而红棋最小 +0.359，两者之间没有重叠。0.12 会把对局页的黑士判成
     * 「颜色不明确」，兵种就默认成红方；0.05 仍远高于噪声，却不再误伤。
     */
    private const val SIDE_COLOR_MIN = 0.05f

    /** 场景亮度自检的取样步长（像素）。2 时约每 4 个点取 1 个，足够判断中位亮度。 */
    private const val SCENE_SAMPLE_STEP = 2

    // ---------------------------------------------------------------- 融合参数

    /** 融合用到的 7 个兵种（红色基准 1..7）。 */
    private val FUSE_CLASSES = intArrayOf(
        Pieces.KING, Pieces.ADVISOR, Pieces.ELEPHANT,
        Pieces.HORSE, Pieces.ROOK, Pieces.CANNON, Pieces.PAWN,
    )

    /**
     * NN 一票与「NCC+OCR 相关组」一票的权重，以及组内两张得分图的温度。
     *
     * 权重与温度在 0.4–0.7 / 0.04–0.10 的整个区间结果几乎一致，
     * 说明这是宽平台的稳定解，不是对数据过拟合。取平台中点。
     */
    private const val FUSE_NN_WEIGHT = 0.55f

    /**
     * 冲突裁决：MLP 与模板组 top1 不一致时，把 MLP 权重压到这两档。
     *
     * 之所以要压：MLP 用旧画风训练，遇到新画风会给出 0.99 级别的错误答案
     * （实测立体木质「象」→「车」），固定 0.55 足以一票压掉正确的 NCC。
     * 但不直接压到 0：模板组偶尔也会错，留一点 MLP 权重做平衡。
     */
    private const val FUSE_NN_WEIGHT_LOW = 0.22f
    private const val FUSE_NN_WEIGHT_MIN = 0.10f

    /** 模板组要「够确信」才进入冲突裁决（归一化后的概率）。 */
    private const val FUSE_CONFLICT_GROUP_MIN = 0.55f

    /** 模板组还要比它对 MLP 答案的概率高这么多倍，才算真的冲突而非摇摆。 */
    private const val FUSE_CONFLICT_RATIO = 2.0f

    /** 模板组对 MLP 答案的概率低于自己答案的这个比例时，判为「决定性」。 */
    private const val FUSE_CONFLICT_DECISIVE = 0.35f
    private const val FUSE_NCC_TEMP = 0.06f
    private const val FUSE_OCR_TEMP = 0.06f

    /**
     * NCC 与 OCR 同时给出同一兵种、且两条都达到这个相似度时直接采纳。
     *
     * 这是「象/马」这类近形字的兜底：NN 在个别格子上会给出 0.92 左右的错判，
     * 而同一格 NCC 与 OCR 能双双饱和到 1.000。实测 0.98 门槛触发 164 次、
     * 全部正确；降到 0.97 会错 1 次。
     */
    private const val FUSE_AGREE_MIN = 0.98f

    /** 翻转判据：支持票至少要这么多，且要领先反对票一个间隔。 */
    private const val FLIP_MIN_SUPPORT = 5
    private const val FLIP_MARGIN = 3
    private const val FLIP_MARGIN_FRAC = 0.25f

    /**
     * 整盘红黑自适应分界的约束。
     *
     * 两个簇必须离得够远、且两侧都占到一定比例，才承认这是真的红黑分界；
     * 否则回退到固定的 [SIDE_COLOR_MIN] 阈值。这样单方残局（只有红子）、
     * 或整盘字色高度一致时不会瞎猜。
     */
    private const val SPLIT_MIN_GAP = 0.25f
    private const val SPLIT_MIN_RATIO = 0.15f
    private const val SPLIT_MIN_SAMPLES = 4

    /**
     * 象/马结构仲裁时只改低于此置信度的棋子。
     *
     * 分类器非常确信的格子优先保留：宁可交给常规修正，也不硬改。
     */
    private const val CONFLICT_FIX_MAX_CONF = 0.85f

    /**
     * 一格取样结果。
     *
     * 只保留像素本身与派生统计：`toPatch` 直接基于 [pixels] 做降采样，
     * 不再回头读原图，所以不需要记 source/left/top。
     */
    private class Sample(
        val pixels: IntArray,
        val width: Int,
        val height: Int,
        val darkRatio: Float,
        /**
         * 取样框内「暖色亮部」像素占比，即木质圆盘的面积占比。
         *
         * 用来挡掉「棋盘上的文字」被读成棋子：JJ 棋盘的楚河汉界、坐标数字、
         * 「JJ象棋」水印都是深色笔画但没有木盘，实测 disk 恒为 0.00，
         * 而真实棋子的圆盘面积占比 ≥0.50（n=216 最小 0.504，中位 0.653）。
         * 天天象棋的浅木底会让空格也接近 1.0，所以这个判据**只在 JJ 启用**。
         */
        val diskRatio: Float,
        /**
         * 每个像素的亮度，与 [pixels] 一一对应、同一遍扫描算出。
         *
         * `toPatch` / `liveFeatures` 都需要逐像素亮度，早期实现是在 `sample`
         * 里算一遍判空、再在它们里面重算一遍。满盘 90 格、每格约 76×76 像素，
         * 等于把同一块像素的亮度算两遍。这里缓存下来直接复用。
         */
        val lum: FloatArray,
    )

    fun recognize(
        bitmap: Bitmap,
        calibration: Calibration,
        templates: TemplateSet,
        playerSide: Int = SIDE_AUTO,
        forcedSide: Int = SIDE_AUTO,
        checkScene: Boolean = true,
        emptyDarkRatioMax: Float = EMPTY_DARK_RATIO_MAX,
        sampleRadius: Float = SAMPLE_RADIUS,
        usePieceNet: Boolean = true,
        minDiskRatio: Float = 0f,
        /**
         * 增量识别：上一帧的结果。视觉上没变化的格子直接沿用它的结论，
         * 只对变化的格子重新分类。传 null 就是普通整盘识别。
         *
         * 调用方必须保证两帧同一分辨率、同一份定标、同一套模板；
         * 否则应传 null 走整盘识别。
         */
        prior: Recognition? = null,
    ): Recognition {
        val width = bitmap.width
        val height = bitmap.height
        val (cw, ch) = calibration.cellSize(width, height)
        val radius = min(cw, ch) * sampleRadius
        // 精修会对同一帧评估几十个候选，场景亮度只需在最终识别时看一次。
        val sceneIssues = if (checkScene) sceneIssues(bitmap, calibration) else emptyList()

        val cells = ArrayList<CellGuess>(Board.SIZE)
        val board = Board.empty()
        val signatures = HashMap<Int, FloatArray>(Board.SIZE)

        for (y in 0 until Board.ROWS) {
            for (x in 0 until Board.COLS) {
                val idx = Board.index(x, y)
                val (cx, cy) = calibration.point(x, y, width, height)
                val sample = sample(bitmap, cx, cy, radius, computeDisk = minDiskRatio > 0f)
                if (sample == null) {
                    cells.add(CellGuess(x, y, Pieces.EMPTY, 0f))
                    continue
                }
                val signature = toPatch(sample, SIGNATURE_SIZE)
                if (signature != null) signatures[idx] = signature

                // 增量识别：这一格和上一帧长得一样，就直接沿用上次的结论，
                // 不再跑 175 张模板的 NCC + 笔画 OCR + MLP。
                // 只复用「像素几乎没变」的格子，棋子进出/走子会产生明显差异，
                // 不会被误复用。
                if (prior != null && signature != null) {
                    val previous = prior.reuseCells[idx]
                    val previousSignature = prior.cellSignatures[idx]
                    if (previous != null && previousSignature != null &&
                        signatureClose(signature, previousSignature)
                    ) {
                        // 复用前必须用**当前帧**重新判空，不能只信上一帧的结论。
                        //
                        // 空格的指纹极其稳定（棋盘木纹不动），一旦某一帧把空点
                        // 误判成棋子，后续每一帧都会「指纹相同 → 原样复用」，
                        // 错误就被永久固化。实测出现过 (0,0)/(8,0) 这类空角
                        // 一直带着「车 0.50」的情况，还把这些暖色木纹喂给
                        // sideSplit，把红黑分界一起拉偏。
                        val stillEmpty = sample.darkRatio < emptyDarkRatioMax ||
                            (minDiskRatio > 0f && sample.diskRatio < minDiskRatio)
                        if (previous.piece == Pieces.EMPTY || !stillEmpty) {
                            val reused = CellGuess(
                                x, y, previous.piece, previous.confidence,
                                previous.runnerUp, previous.alignmentConfidence, previous.warm,
                            )
                            cells.add(reused)
                            if (reused.piece != Pieces.EMPTY) board.set(x, y, reused.piece)
                            continue
                        }
                        // 上一帧说「有子」但这一帧明明是空的：不复用，走下面的
                        // 常规判空流程，把幽灵子清掉。
                    }
                }

                if (sample.darkRatio < emptyDarkRatioMax) {
                    cells.add(
                        CellGuess(x, y, Pieces.EMPTY, emptyConfidence(sample.darkRatio, emptyDarkRatioMax)),
                    )
                    continue
                }
                // JJ 专用：棋盘文字有暗像素但没有木盘，必须挡掉，否则这些
                // 幽灵子会占掉兵种配额（见 GameSource.requireWarmDisk）。
                if (minDiskRatio > 0f && sample.diskRatio < minDiskRatio) {
                    cells.add(CellGuess(x, y, Pieces.EMPTY, emptyConfidence(sample.darkRatio, emptyDarkRatioMax)))
                    continue
                }

                var piece = Pieces.EMPTY
                var conf = 0f
                var second = Pieces.EMPTY
                var alignmentConf = 0f
                var sampleWarm = 0f
                if (templates.pieceCount > 0) {
                    var r = classifyCell(
                        bitmap, cx, cy, radius, sample, templates, usePieceNet,
                    )
                    // 低置信时在**同一格**内尝试把取样窗平移 ±1px 重算，取最好的一次。
                    //
                    // 为什么需要：象/将这类字形的笔画离棋子边缘更近，网格只要有
                    // 1px 纵向偏差，NCC 就会从 0.97 掉到 0.44，而车/马/士仍是
                    // 0.97——用户看到的就是「同一行里只有象和将置信度低」。
                    // 实测 opening.png 偏移 (0,1)px 时低置信格从 2 个降到 0，
                    // 且只重试这 2 格（多耗 0.16s），正常帧完全没有额外开销。
                    //
                    // 注意：**不会**把棋子挪到相邻格，只是让比对对亚像素误差更宽容，
                    // 所以不存在「把邻格的棋子认成自己的」风险。
                    if (r.confidence < LOW_CONF_RETRY) {
                        val better = retryCellWithShifts(
                            bitmap, cx, cy, radius, templates, usePieceNet, r.confidence,
                        )
                        if (better != null) r = better
                    }
                    piece = r.piece
                    conf = r.confidence
                    second = r.second
                    alignmentConf = r.alignment
                    sampleWarm = r.warm
                }

                cells.add(CellGuess(x, y, piece, conf, second, alignmentConf, sampleWarm))
                if (piece != Pieces.EMPTY) board.set(x, y, piece)
            }
        }

        // 第二遍：按这一盘自己的字色分布定红黑（见 [sideSplit]）。
        // 融合路径给出的是兵种 1..7、纯模板路径是完整棋子码，这里统一按
        // 「兵种 + 阵营」重建，避免两条路径互相污染。
        val split = sideSplit(cells)
        for (cell in cells) {
            if (cell.piece == Pieces.EMPTY) continue
            val wantRed = if (split != null) {
                cell.warm > split
            } else {
                // 分界不可信（单方残局/字色过于一致）：退回逐格固定阈值。
                // 仍不明确时按红色继续走下面的重建——**不能 continue**：
                // 融合路径的 piece 是兵种码 1..7，而 Pieces.sideOf 对所有
                // <8 的值都返回 RED，直接跳过就等于把它们全判成红方，
                // 正是这里要避免的结果。
                cell.warm > 0
            }
            val kind = Pieces.typeOf(cell.piece)
            val side = if (wantRed) Pieces.RED else Pieces.BLACK
            cell.piece = Pieces.pieceOf(side, kind)
            if (cell.runnerUp != Pieces.EMPTY) {
                cell.runnerUp = Pieces.pieceOf(side, Pieces.typeOf(cell.runnerUp))
            }
        }
        for (cell in cells) {
            if (cell.piece != Pieces.EMPTY) board.set(cell.x, cell.y, cell.piece)
        }

        var resultBoard = board
        var resultCells: List<CellGuess> = cells

        val flipped = needsVerticalFlip(resultBoard)
        if (flipped) {
            resultBoard = flipBoard(resultBoard)
            resultCells = cells.map {
                CellGuess(
                    Board.COLS - 1 - it.x,
                    Board.ROWS - 1 - it.y,
                    it.piece,
                    it.confidence,
                    it.runnerUp,
                    it.alignmentConfidence,
                    it.warm,
                )
            }
        }

        // 网格没对齐时，兵种判定的置信度不可信：把最终置信度压到对齐置信度
        // 以下。否则「错判但很自信」的格子会绕过低置信检查——实测偏 20px 时
        // 新融合仍给出 0.62–0.89，而棋子实际错判 4 个、整盘 issues 为空，
        // 用户会照着错误局面分析。
        for (cell in resultCells) {
            if (cell.piece != Pieces.EMPTY && cell.alignmentConfidence > 0f) {
                cell.confidence = min(cell.confidence, cell.alignmentConfidence)
            }
        }

        // 「某方 3 匹马」在象棋里不可能（上限 2），几乎必然有一个马其实是象。
        val horseFixed = arbitrateHorseOverCount(resultCells)

        // 立体木质棋子的「象」会被 MLP 高置信误判成「车」（实测 0.99），
        // 马超量仲裁管不到（车/马数量都不超）。用象点结构单独纠正。
        val elephantFixed = arbitrateElephantAsRook(resultCells)

        // 位置非法的低置信棋子（多为 UI 文字误检）直接丢掉
        val occupiedBefore = resultCells.count { it.piece != Pieces.EMPTY }
        var dropped = false
        var droppedCount = 0
        val cleaned = ArrayList<CellGuess>(resultCells.size)
        for (c in resultCells) {
            val illegal = c.piece != Pieces.EMPTY &&
                c.confidence < ILLEGAL_DROP_CONF &&
                !Rules.piecePlacementLegal(c.piece, c.x, c.y)
            if (illegal) {
                cleaned.add(CellGuess(c.x, c.y, Pieces.EMPTY, 0f))
                dropped = true
                droppedCount++
            } else {
                cleaned.add(c)
            }
        }
        if (dropped) resultCells = cleaned

        val repair = repairOverCounts(resultCells)
        // 修复可能改了 cells（翻阵营 / runner-up / 静默清掉 UI 按钮），
        // 必须按 cells 重建 board，否则被清掉的子仍留在 board 上。
        if (repair.second || dropped || horseFixed || elephantFixed) {
            val rebuilt = Board.empty()
            for (c in resultCells) {
                if (c.piece != Pieces.EMPTY) rebuilt.set(c.x, c.y, c.piece)
            }
            resultBoard = rebuilt
        }

        val issues = ArrayList<String>()
        issues.addAll(sceneIssues)
        if (droppedCount > 2 && droppedCount * 4 >= occupiedBefore) {
            issues.add(
                "已忽略 $droppedCount 个位置非法的低置信棋子（共 $occupiedBefore 个），网格可能没对齐",
            )
        }
        issues.addAll(repair.first)
        val cellCheck = cellIssues(resultCells)
        issues.addAll(cellCheck.first)
        val misaligned = cellCheck.second

        // 轮走方按「手动指定 → 被将军 → 执子设置/截图方向」推断；
        // 校验也必须用这个方向，否则玩家执黑时会把红方的正常局面误报成
        // 「轮走方无合法着法」。
        val sideGuess = inferSideToMove(resultBoard, flipped, playerSide, forcedSide)
        issues.addAll(validate(resultBoard, sideGuess.side))

        // 已判定网格可能没对齐时，不要再给这些棋子高置信度：界面会画橙圈，
        // 用户一眼能看出整盘都不可信，而不是被 NN 的 softmax 说服。
        if (misaligned) {
            for (cell in resultCells) {
                if (cell.piece != Pieces.EMPTY) {
                    cell.confidence = min(cell.confidence, WEAK_MATCH_CONF)
                }
            }
        }

        // 增量识别快照：把最终结果换算回屏幕显示坐标存起来，下一帧按
        // 格子指纹决定哪些可以复用。步骤：翻转后的坐标再翻一次即可还原。
        val reuseCells = HashMap<Int, CellGuess>(resultCells.size)
        for (c in resultCells) {
            val dx = if (flipped) Board.COLS - 1 - c.x else c.x
            val dy = if (flipped) Board.ROWS - 1 - c.y else c.y
            reuseCells[Board.index(dx, dy)] = CellGuess(
                dx, dy, c.piece, c.confidence,
                c.runnerUp, c.alignmentConfidence, c.warm,
            )
        }

        return Recognition(
            resultBoard,
            resultCells,
            issues,
            flipped,
            misaligned,
            sideGuess.side,
            sideGuess.reason,
            reuseCells,
            signatures,
        )
    }

    // ---------------------------------------------------------------- 取样

    /** 单格分类结果（内部分类用，避免多次回传一堆字段）。 */
    private class CellClass(
        val piece: Int,
        val confidence: Float,
        val second: Int,
        val alignment: Float,
        val warm: Float,
    )

    /**
     * 对一个已确认「非空」的格子做兵种分类。
     *
     * 抽出成函数是为了让 [retryCellWithShifts] 能复用完全相同的判断链，
     * 否则重试路径很容易和主路径不一致（历史上就踩过：精修/定标用另一套
     * 判空规则，选出的网格和实际识别对不上）。
     */
    private fun classifyCell(
        bitmap: Bitmap,
        cx: Float,
        cy: Float,
        radius: Float,
        sample: Sample,
        templates: TemplateSet,
        usePieceNet: Boolean,
    ): CellClass {
        val patch = toPatch(sample) ?: return CellClass(Pieces.EMPTY, 0f, Pieces.EMPTY, 0f, 0f)

        // NCC 与 OCR 各只算一次：算出的完整得分图同时供 bestMatch、
        // 概率融合和对齐置信度使用。
        val (nccPieces, nccTypes) = templates.scoreAll(patch)
        val match = templates.bestMatch(patch, allowWeak = true, pieceScores = nccPieces)
        val (glyph, ocrTypes) = templates.glyphOcr.readWithScores(patch)
        val warmth = redness(sample)
        val hasSide = abs(warmth) >= SIDE_COLOR_MIN

        // 定标对齐置信度始终走 NCC + 笔画 OCR，不受 NN 影响。
        // NN 在偏 5px 的网格上仍可能给高 softmax，不能拿来判对齐。
        val classic = classicCombine(
            match.piece, match.confidence, match.second, glyph, hasSide,
        )

        val probs = if (usePieceNet) templates.net?.predictProbabilities(patch) else null
        val fused = if (probs != null) {
            fuseDistributions(probs, nccTypes, ocrTypes, templates.net)
        } else {
            null
        }
        val merged = fused ?: classic
        return CellClass(
            piece = merged.piece,
            confidence = merged.confidence,
            second = merged.second,
            alignment = classic.confidence,
            warm = warmth,
        )
    }

    /**
     * 低置信格重试：在**同一格**内把取样窗平移几个像素，取置信度最高的一次。
     *
     * 这不改变「哪一格的棋子归哪一格」，只是让模板比对对网格的亚像素误差
     * 更宽容。典型场景：网格纵向偏 1px 时，象/将的 NCC 会从 0.97 掉到 0.44，
     * 而车/马/士仍接近 1.0——用户看到「同一行里只有象和将置信度低」。
     *
     * @param baseline 主路径已算出的置信度；重试结果不如它时返回 null。
     */
    private fun retryCellWithShifts(
        bitmap: Bitmap,
        cx: Float,
        cy: Float,
        radius: Float,
        templates: TemplateSet,
        usePieceNet: Boolean,
        baseline: Float,
    ): CellClass? {
        val w = bitmap.width
        val h = bitmap.height
        var best: CellClass? = null
        for ((dx, dy) in RETRY_SHIFTS) {
            val sx = cx + dx
            val sy = cy + dy
            // 取样窗必须完整落在图内，否则边缘格会取到黑边、分数虚高。
            if (sx - radius < 0 || sy - radius < 0 ||
                sx + radius > w || sy + radius > h
            ) {
                continue
            }
            // 这里只做兵种分类，判空在上游已完成，木盘占比用不到。
            val sample = sample(bitmap, sx, sy, radius, computeDisk = false) ?: continue
            val r = classifyCell(bitmap, sx, sy, radius, sample, templates, usePieceNet)
            if (best == null || r.confidence > best.confidence) best = r
        }
        return if (best != null && best.confidence > baseline) best else null
    }

    private fun sample(
        bitmap: Bitmap, cx: Float, cy: Float, radius: Float,
        computeDisk: Boolean = true,
    ): Sample? {
        val w = bitmap.width
        val h = bitmap.height
        val x0 = max(0, (cx - radius).roundToInt())
        val y0 = max(0, (cy - radius).roundToInt())
        val x1 = min(w, (cx + radius).roundToInt())
        val y1 = min(h, (cy + radius).roundToInt())
        if (x1 - x0 < 2 || y1 - y0 < 2) return null

        val cw = x1 - x0
        val ch = y1 - y0
        // 直接从父图读子区域：过去先 createBitmap 再 getPixels，每格一次
        // Bitmap 分配，一次识别 90 格、满盘精修要跑上百次识别，GC 压力很大。
        val px = IntArray(cw * ch)
        bitmap.getPixels(px, 0, cw, x0, y0, cw, ch)
        val lum = FloatArray(cw * ch)
        var dark = 0
        var disk = 0
        var diskTotal = 0
        val r2 = radius * radius
        for (row in 0 until ch) {
            val dy = (y0 + row) - cy
            val rowBase = row * cw
            for (col in 0 until cw) {
                val p = px[rowBase + col]
                // 亮度只算一次，判空与 toPatch 共用（过去要算两遍）。
                val l = PixelMath.luminance(p)
                lum[rowBase + col] = l
                if (l < DARK_LUM) dark++
                // 木盘判据只有 JJ 用得到；天天象棋直接跳过，省掉每像素的
                // 圆内判定与 isWarmDisk 取色，内层循环约快一倍。
                if (computeDisk) {
                    // 木盘占比只统计圆内，方形四角属于棋盘底纹会虚高。
                    val dx = (x0 + col) - cx
                    if (dx * dx + dy * dy <= r2) {
                        diskTotal++
                        if (PixelMath.isWarmDisk(p)) disk++
                    }
                }
            }
        }
        val diskRatio = if (diskTotal > 0) disk.toFloat() / diskTotal else 0f
        return Sample(px, cw, ch, dark.toFloat() / px.size, diskRatio, lum)
    }

    /**
     * 把取样区域缩放到 [size]×[size] 的灰度模板。
     *
     * **不再经过 Bitmap**：`sample` 已经把这块像素拷进 `sample.pixels` 了，
     * 早期实现又 `createBitmap + createScaledBitmap + getPixels` 走一遍，
     * 每格 2 次 Bitmap 分配（满盘 32 子 = 64 次，精修时还要乘上候选数），
     * 而且中途抛 OOM 时 crop 永远不会被回收。
     *
     * 这里用面积平均做降采样：把源矩形按目标格切块，每块内取亮度均值。
     * 与 `createScaledBitmap(filter=true)` 的双线性结果不是逐像素相同，
     * 但对 NCC 归一化之后的相似度影响很小，且顺带让这套逻辑变成纯 JVM
     * 计算、可以脱离 Android 单测。
     */
    private fun toPatch(sample: Sample, size: Int = TemplateSet.TPL_SIZE): FloatArray? {
        val sw = sample.width
        val sh = sample.height
        if (sw < 4 || sh < 4) return null
        // 亮度在 sample() 里已算好，直接复用；不再对同一像素重算一遍亮度。
        val lum = sample.lum
        val out = FloatArray(size * size)

        // 预先算好每行/每列的划分边界，避免在内层循环里反复做浮点乘除。
        val xEdge = IntArray(size + 1)
        val yEdge = IntArray(size + 1)
        for (i in 0..size) {
            xEdge[i] = (i.toLong() * sw / size).toInt()
            yEdge[i] = (i.toLong() * sh / size).toInt()
        }

        for (ty in 0 until size) {
            val y0 = yEdge[ty]
            val y1 = max(yEdge[ty + 1], y0 + 1)
            for (tx in 0 until size) {
                val x0 = xEdge[tx]
                val x1 = max(xEdge[tx + 1], x0 + 1)
                var sum = 0f
                var n = 0
                for (y in y0 until y1) {
                    val rowBase = y * sw
                    for (x in x0 until x1) {
                        sum += lum[rowBase + x]
                        n++
                    }
                }
                out[ty * size + tx] = if (n > 0) sum / n else 0f
            }
        }
        return out
    }

    /**
     * 实时跟随用的格子特征：字形指纹 + 排除右下角标注后的暗占比。
     *
     * 与整盘识别的 [toPatch] 最大的区别：**右下象限整块不采样**。悬浮层
     * 把「棋名 + 置信度」标注画在交叉点右下角，正好落在这个象限里；如果不
     * 排除，标注会和棋子字形叠在一起，吃子时「马 → 车」的差异会被大幅稀释，
     * 而且棋子刚走掉的格子会被残留标注撑成「有子」。
     *
     * 指纹和暗占比在同一次扫描里算完，避免 400ms 轮询时重复遍历像素。
     */
    private class LiveFeatures(val signature: FloatArray, val darkRatio: Float)

    private fun liveFeatures(
        sample: Sample,
        size: Int = LIVE_SIGNATURE_SIZE,
    ): LiveFeatures? {
        val sw = sample.width
        val sh = sample.height
        if (sw < 4 || sh < 4) return null
        // 复用 sample() 已算好的逐像素亮度，避免同一块像素再扫一遍。
        val lum = sample.lum
        val out = FloatArray(size * size)
        val halfX = sw / 2
        val halfY = sh / 2
        var dark = 0
        var total = 0

        val xEdge = IntArray(size + 1)
        val yEdge = IntArray(size + 1)
        for (i in 0..size) {
            xEdge[i] = (i.toLong() * sw / size).toInt()
            yEdge[i] = (i.toLong() * sh / size).toInt()
        }

        for (ty in 0 until size) {
            val y0 = yEdge[ty]
            val y1 = max(yEdge[ty + 1], y0 + 1)
            for (tx in 0 until size) {
                val x0 = xEdge[tx]
                val x1 = max(xEdge[tx + 1], x0 + 1)
                var sum = 0f
                var n = 0
                for (y in y0 until y1) {
                    val rowBase = y * sw
                    // 右下象限（标注所在处）逐像素排除，避免标注污染字形差异。
                    val end = if (y >= halfY) min(x1, halfX) else x1
                    var x = x0
                    while (x < end) {
                        val value = lum[rowBase + x]
                        sum += value
                        if (value < DARK_LUM) dark++
                        n++
                        x++
                    }
                }
                out[ty * size + tx] = if (n > 0) sum / n else 0f
                total += n
            }
        }
        val darkRatio = if (total > 0) dark.toFloat() / total else 0f
        return LiveFeatures(out, darkRatio)
    }

    /**
     * 排除右下角标注区域后的字色暖度（与 [redness] 同一归一化，范围 -1..1）。
     *
     * 红方字色 R−B 明显为正，黑方为负；车/马这类红黑字形完全相同的棋子，
     * 仅靠灰度指纹分不出阵营，靠这个值一起校验落点上的棋子是不是起点那颗。
     */
    private fun maskedWarm(sample: Sample): Float {
        val sw = sample.width
        val sh = sample.height
        val px = sample.pixels
        val halfX = sw / 2
        val halfY = sh / 2
        // 只看中央区域：去掉箭头序号/圆环边角与棋盘纹理对字色的干扰。
        val marginX = sw / 8
        val marginY = sh / 8

        val hist = IntArray(256)
        var total = 0
        for (y in marginY until sh - marginY) {
            val rowBase = y * sw
            val end = if (y >= halfY) min(sw - marginX, halfX) else sw - marginX
            var x = marginX
            while (x < end) {
                hist[PixelMath.luminanceInt(px[rowBase + x])]++
                total++
                x++
            }
        }
        if (total == 0) return 0f

        val target = total * 3 / 10
        var acc = 0
        var cut = 255
        for (level in 0..255) {
            acc += hist[level]
            if (acc >= target) {
                cut = level
                break
            }
        }

        var rSum = 0L
        var bSum = 0L
        var count = 0
        for (y in marginY until sh - marginY) {
            val rowBase = y * sw
            val end = if (y >= halfY) min(sw - marginX, halfX) else sw - marginX
            var x = marginX
            while (x < end) {
                val p = px[rowBase + x]
                if (PixelMath.luminanceInt(p) <= cut) {
                    rSum += (p shr 16) and 0xFF
                    bSum += p and 0xFF
                    count++
                }
                x++
            }
        }
        if (count == 0) return 0f
        val rMean = rSum.toFloat() / count
        val bMean = bSum.toFloat() / count
        return ((rMean - bMean - 60f) / 40f).coerceIn(-1f, 1f)
    }

    /** 两张格子指纹是否近似相同（平均像素差在阈值内）。 */
    private fun signatureClose(a: FloatArray, b: FloatArray): Boolean {
        if (a.size != b.size || a.isEmpty()) return false
        var sum = 0f
        for (i in a.indices) sum += abs(a[i] - b[i])
        return sum / a.size <= SIGNATURE_DIFF_MAX
    }

    /**
     * 两格字形指纹的相似度（中心化余弦），范围约 -1..1。
     *
     * 用来确认「落点上出现的棋子」就是「起点那颗棋子」：同一枚棋子的字形
     * 在任意交叉点都应该高度相似；不同兵种/阵营的字形差距明显。中心化后
     * 对棋盘高亮、整体明暗变化不敏感。
     *
     * @return 相似度；任一指纹为空时返回 -1（表示不可用）。
     */
    fun signatureSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.size < 4) return -1f
        // 只比较中央区域：边缘的箭头序号、棋盘纹理、高亮边角不参与，
        // 同一枚棋子在不同落点/带不同覆盖物时更稳定。
        val side = sqrt(a.size.toFloat()).toInt()
        val square = side * side == a.size
        val border = if (square && side >= 8) side / 8 else 0
        val lo = border
        val hi = side - border

        var meanA = 0f
        var meanB = 0f
        var count = 0
        for (y in lo until hi) {
            val row = y * side
            for (x in lo until hi) {
                meanA += a[row + x]
                meanB += b[row + x]
                count++
            }
        }
        if (count == 0) return -1f
        meanA /= count
        meanB /= count

        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (y in lo until hi) {
            val row = y * side
            for (x in lo until hi) {
                val i = row + x
                val va = a[i] - meanA
                val vb = b[i] - meanB
                dot += va * vb
                normA += va * va
                normB += vb * vb
            }
        }
        if (normA <= 1e-6 || normB <= 1e-6) return -1f
        return (dot / sqrt(normA * normB)).toFloat()
    }

    /**
     * 供定标精修使用的取样接口。
     *
     * 精修要评估几十到几百组候选网格，必须走和整盘识别完全相同的取样
     * 半径/判空规则，否则精修选出来的网格和真正识别时对不上。
     */
    fun isCellEmpty(
        bitmap: Bitmap, cx: Float, cy: Float, radius: Float,
        emptyDarkRatioMax: Float = EMPTY_DARK_RATIO_MAX,
        minDiskRatio: Float = 0f,
    ): Boolean {
        val sample = sample(bitmap, cx, cy, radius, computeDisk = minDiskRatio > 0f) ?: return true
        return isSampleEmpty(sample, emptyDarkRatioMax, minDiskRatio)
    }

    /**
     * 一次取样同时给出「是否空格」和「灰度 patch」。
     *
     * 精修原来先调 [isCellEmpty]、再调 [patchAt]，两个函数各自 [sample] 一次，
     * 同一块像素被 `getPixels` 读了两遍。精修要评估 220–420 组候选 × 90 格，
     * 双读是它耗时 2–5 秒的主要来源。
     *
     * @return (是否空格, 灰度 patch)；空格时 patch 为 null。
     */
    fun probeCell(
        bitmap: Bitmap, cx: Float, cy: Float, radius: Float, size: Int,
        emptyDarkRatioMax: Float = EMPTY_DARK_RATIO_MAX,
        minDiskRatio: Float = 0f,
    ): Pair<Boolean, FloatArray?> {
        val sample = sample(bitmap, cx, cy, radius, computeDisk = minDiskRatio > 0f)
            ?: return true to null
        if (isSampleEmpty(sample, emptyDarkRatioMax, minDiskRatio)) return true to null
        return false to toPatch(sample, size)
    }

    /** 判空规则只此一份：识别主路径、精修、悬浮层都必须走它。 */
    private fun isSampleEmpty(
        sample: Sample, emptyDarkRatioMax: Float, minDiskRatio: Float,
    ): Boolean {
        if (sample.darkRatio < emptyDarkRatioMax) return true
        // 与 recognize() 保持一致：漏了这一步，精修会按「文字也算棋子」的
        // 旧规则挑网格，选出来的定标和真正识别时对不上。
        return minDiskRatio > 0f && sample.diskRatio < minDiskRatio
    }

    // ------------------------------------------------------------ 实时帧差

    /**
     * 单格的轻量探测结果：判空统计 + 8×8 指纹，不做兵种分类。
     *
     * 实时标注只需要回答「这一格有没有变化、棋子是不是走了」，不需要知道
     * 走成了什么，所以这里刻意不跑 175 张模板的 NCC / OCR / MLP。
     */
    class CellProbe(
        /** 整个取样框的暗像素占比（含右下角标注，仅供判空参考）。 */
        val darkRatio: Float,
        /** 排除右下角标注区域后的暗像素占比；判断「这里有没有棋子」用它。 */
        val pieceDarkRatio: Float,
        /**
         * 排除标注区域后的字色暖度（同 [redness] 的归一化），
         * 用来区分红黑——车/马这类字形相同、只有颜色不同的棋子靠它区分。
         */
        val warm: Float,
        val diskRatio: Float,
        val signature: FloatArray,
    )

    /** 一帧 90 格的探测结果；数组下标 = y*9+x（屏幕显示坐标）。 */
    class FrameProbe(val cells: Array<CellProbe?>)

    /**
     * 两帧之间的差异。
     *
     * - [changed]：指纹明显变化的格子；
     * - [left]：暗像素明显减少的格子（棋子离开）；
     * - [arrived]：暗像素明显增加的格子（棋子落到空格）。
     */
    class FrameDiff(
        val changed: Set<Int>,
        val left: Set<Int>,
        val arrived: Set<Int>,
    )

    /** 轻量探测整盘（只算判空统计与格子指纹）。 */
    fun probeFrame(
        bitmap: Bitmap,
        calibration: Calibration,
        sampleRadius: Float = SAMPLE_RADIUS,
    ): FrameProbe {
        val width = bitmap.width
        val height = bitmap.height
        val (cw, ch) = calibration.cellSize(width, height)
        val radius = min(cw, ch) * sampleRadius
        val out = arrayOfNulls<CellProbe>(Board.SIZE)
        for (y in 0 until Board.ROWS) {
            for (x in 0 until Board.COLS) {
                val (cx, cy) = calibration.point(x, y, width, height)
                val sample = sample(bitmap, cx, cy, radius) ?: continue
                val features = liveFeatures(sample) ?: continue
                out[Board.index(x, y)] = CellProbe(
                    darkRatio = sample.darkRatio,
                    pieceDarkRatio = features.darkRatio,
                    warm = maskedWarm(sample),
                    diskRatio = sample.diskRatio,
                    signature = features.signature,
                )
            }
        }
        return FrameProbe(out)
    }

    /**
     * 比较两帧，找出变化的格子。
     *
     * 悬浮层可见时抓到的帧里包含我们自己的标注和箭头，但只要它们在这两帧
     * 之间没动过，就不会产生差异；棋子走掉/落下的格子则会有明显的暗像素
     * 变化，足以定位走子。
     */
    fun diffFrames(
        previous: FrameProbe,
        current: FrameProbe,
        leftDrop: Float = LIVE_DARK_DROP,
        arriveRise: Float = LIVE_DARK_RISE,
    ): FrameDiff {
        val changed = HashSet<Int>()
        val left = HashSet<Int>()
        val arrived = HashSet<Int>()
        for (i in 0 until Board.SIZE) {
            val before = previous.cells[i] ?: continue
            val after = current.cells[i] ?: continue
            if (!signatureClose(before.signature, after.signature)) changed.add(i)
            val delta = after.pieceDarkRatio - before.pieceDarkRatio
            if (delta <= -leftDrop) left.add(i)
            if (delta >= arriveRise) arrived.add(i)
        }
        return FrameDiff(changed, left, arrived)
    }

    fun patchAt(
        bitmap: Bitmap, cx: Float, cy: Float, radius: Float, size: Int,
    ): FloatArray? {
        val sample = sample(bitmap, cx, cy, radius) ?: return null
        return toPatch(sample, size)
    }

    private fun emptyConfidence(ratio: Float, threshold: Float = EMPTY_DARK_RATIO_MAX): Float {
        if (ratio < threshold) {
            return min(1f, 0.5f + 0.5f * (1f - ratio / threshold))
        }
        val span = max(0.05f, 0.40f - threshold)
        val t = (ratio - threshold) / span
        return max(0.5f, min(1f, 0.5f + 0.5f * t))
    }

    /** 红度：取最暗 30% 像素（文字笔画）的 R−B，>0 为红、<0 为黑。 */
    private fun redness(sample: Sample): Float {
        val px = sample.pixels
        if (px.isEmpty()) return 0f
        val hist = IntArray(256)
        for (p in px) hist[PixelMath.luminanceInt(p)]++
        val target = px.size * 3 / 10
        var acc = 0
        var cut = 255
        for (level in 0..255) {
            acc += hist[level]
            if (acc >= target) {
                cut = level
                break
            }
        }
        var rSum = 0L
        var bSum = 0L
        var cnt = 0
        for (p in px) {
            if (PixelMath.luminanceInt(p) <= cut) {
                rSum += (p shr 16) and 0xFF
                bSum += p and 0xFF
                cnt++
            }
        }
        if (cnt == 0) return 0f
        val rMean = rSum.toFloat() / cnt
        val bMean = bSum.toFloat() / cnt
        return ((rMean - bMean - 60f) / 40f).coerceIn(-1f, 1f)
    }

    /**
     * 按这一盘棋自己的字色分布找红黑分界，返回阈值（大于它算红方）；
     * 找不到可信分界时返回 null，调用方退回固定阈值。
     *
     * **为什么不能用一个全局阈值**：实测同一套代码在不同页面上，黑棋的
     * redness 差别极大——残局页在 -0.8..-1.0，真实对局页只有 -0.11..-0.52
     * （对局页棋子是立体木纹风格，字色更暖）。固定阈值 0.12 会把对局页的
     * 黑士（-0.112）判成「颜色不明确」，兵种默认按红色处理，于是整盘出现
     * 「兵种对、阵营反」的错误——实测这类错误占了全部错误的绝大多数。
     *
     * 用一维二分聚类（k=2）在整盘的 redness 上找分界：红黑两种字色天然分成
     * 两簇，取两簇质心的中点。三道保险避免在不可靠的分布上瞎猜：样本太少、
     * 两簇太近、或某一侧占比过低时，一律返回 null 走固定阈值。
     */
    private fun sideSplit(cells: List<CellGuess>): Float? {
        val values = ArrayList<Float>(cells.size)
        for (cell in cells) {
            if (cell.piece != Pieces.EMPTY) values.add(cell.warm)
        }
        if (values.size < SPLIT_MIN_SAMPLES) return null

        var centerLo = values.min()
        var centerHi = values.max()
        if (centerHi - centerLo < SPLIT_MIN_GAP) return null

        var countLo = 0
        var countHi = 0
        for (round in 0 until 32) {
            val mid = (centerLo + centerHi) / 2f
            var sumLo = 0f
            var sumHi = 0f
            countLo = 0
            countHi = 0
            for (v in values) {
                if (v <= mid) {
                    sumLo += v
                    countLo++
                } else {
                    sumHi += v
                    countHi++
                }
            }
            if (countLo == 0 || countHi == 0) return null
            val nextLo = sumLo / countLo
            val nextHi = sumHi / countHi
            val converged = abs(nextLo - centerLo) < 1e-6f &&
                abs(nextHi - centerHi) < 1e-6f
            centerLo = nextLo
            centerHi = nextHi
            if (converged) break
        }

        if (centerHi - centerLo < SPLIT_MIN_GAP) return null
        if (min(countLo, countHi).toFloat() / values.size < SPLIT_MIN_RATIO) return null
        return (centerLo + centerHi) / 2f
    }

    private data class Merged(val piece: Int, val confidence: Float, val second: Int)

    /**
     * 原有 NCC + 笔画 OCR 的融合（不含 NN）。
     *
     * 它的置信度同时作为「网格是否像素级对齐」的判据：NN 在半对齐网格上
     * 仍可能很自信，而 NCC/OCR 会明显掉分。
     */
    private fun classicCombine(
        nccPiece: Int,
        nccConf: Float,
        nccSecond: Int,
        glyph: GlyphOcr.GlyphMatch,
        hasSide: Boolean,
    ): Merged {
        var piece = nccPiece
        var conf = nccConf
        var second = nccSecond

        if (conf <= 0f) {
            // NCC 不可信：优先让笔画 OCR 单独定兵种
            if (glyph.pieceType != 0 &&
                glyph.confidence >= OCR_RESCUE_MIN_CONF &&
                hasSide
            ) {
                piece = glyph.pieceType
                conf = max(WEAK_MATCH_CONF, glyph.confidence * 0.70f)
                second = Pieces.EMPTY
            } else if (piece != Pieces.EMPTY) {
                // 两条证据都弱，但该格确实有棋子：保留并压置信度
                conf = WEAK_MATCH_CONF
            }
        } else if (glyph.pieceType != 0) {
            if (glyph.pieceType == Pieces.typeOf(piece)) {
                conf = min(1f, conf + 0.12f * glyph.confidence)
            } else if (glyph.confidence > conf + 0.15f) {
                piece = glyph.pieceType
                conf = glyph.confidence * 0.7f
            } else {
                // 分歧：压置信度，界面画橙圈请人工复核
                conf *= 0.55f
            }
        }
        return Merged(piece, conf, second)
    }

    /**
     * NN 与「NCC + 笔画 OCR」的概率分布融合（移植自 PC 端 `_fuse_distributions`）。
     *
     * **为什么 NCC 与 OCR 要合成一组**：GlyphOCR 的字形字典就是从 TemplateSet
     * 的同一批模板学出来的，两条证据高度相关，并不独立。旧版把三条证据的
     * top1 置信度直接相加，等于让同源的 NCC + OCR 以两票压过 NN 一票——
     * 实测兵种准确率反而从 NN 单独的 0.9429 掉到 0.9029，象/马 这类近形字
     * 就是这样被翻错的（NN 说象、NCC 与 OCR 同声说马 → 判成马）。
     *
     * PC 端实测（8 页实机截图 × 偏移 0/1/2/3px，700 个有子格）：
     *     NN 单独 0.9429 / 旧「置信度相加」0.9029 / 现融合 0.9443
     *
     * 返回的兵种是 1..7（红色基准），阵营仍由调用方按字色决定。
     */
    /**
     * 根据「MLP 与 NCC+OCR 是否冲突、以及模板组有多确信」决定 MLP 权重。
     *
     * 背景：MLP 是在旧画风的截图上训的。换画风后它仍会给出 0.99 级别的
     * 高概率，但答案可能是错的（实测立体木质棋子的「象」被认成「车」）。
     * 固定 0.55 权重等于让一个分布外模型的确定性压过像素级模板匹配。
     *
     * 因此加一层**冲突裁决**：
     * - 两边 top1 一致 → 权重不变，MLP 照常贡献 [FUSE_NN_WEIGHT]；
     * - 冲突且模板组明显更确信 → 把 MLP 权重压低，让模板匹配说了算；
     * - 冲突但模板组也没把握 → 权重不变，维持原来的平衡。
     *
     * 只影响**冲突**的格子。正常识别（两边一致）行为完全不变，
     * 所以既有的准确率不会被这次改动拖累。
     */
    private fun adaptiveNnWeight(nnVec: FloatArray, groupVec: FloatArray): Float {
        var nnTop = 0
        var groupTop = 0
        for (i in nnVec.indices) {
            if (nnVec[i] > nnVec[nnTop]) nnTop = i
            if (groupVec[i] > groupVec[groupTop]) groupTop = i
        }
        if (nnTop == groupTop) return FUSE_NN_WEIGHT

        val groupBest = groupVec[groupTop]
        val groupOnNnPick = groupVec[nnTop]
        val groupConfident = groupBest >= FUSE_CONFLICT_GROUP_MIN &&
            groupBest >= groupOnNnPick * FUSE_CONFLICT_RATIO
        if (!groupConfident) return FUSE_NN_WEIGHT

        // 模板组很确信而 MLP 选的是别人。MLP 的绝对概率没有参考价值
        // （分布外时它一样给 0.99），所以这里按模板组的把握程度分两档，
        // 而不是拿 MLP 的 softmax 差做判据。
        val decisive = groupOnNnPick < groupBest * FUSE_CONFLICT_DECISIVE
        return if (decisive) FUSE_NN_WEIGHT_MIN else FUSE_NN_WEIGHT_LOW
    }

    private fun fuseDistributions(
        nn: PieceNet.Probabilities,
        nccScores: Map<Int, Float>,
        ocrScores: Map<Int, Float>,
        net: PieceNet?,
    ): Merged? {
        val net = net ?: return null

        // 近形字兜底：NCC 与 OCR 同时饱和到同一兵种时，直接采纳。
        // 实测 0.98 门槛在 700 个格子上触发 164 次、全部正确；降到 0.97 会错 1 次。
        if (nccScores.isNotEmpty() && ocrScores.isNotEmpty()) {
            val nccTop = nccScores.maxByOrNull { it.value }?.key ?: 0
            val ocrTop = ocrScores.maxByOrNull { it.value }?.key ?: 0
            val nccBest = nccScores[nccTop] ?: 0f
            val ocrBest = ocrScores[ocrTop] ?: 0f
            if (nccTop != 0 && nccTop == ocrTop &&
                nccBest >= FUSE_AGREE_MIN && ocrBest >= FUSE_AGREE_MIN
            ) {
                return Merged(nccTop, min(1f, nccBest), 0)
            }
        }

        // NN 概率按兵种重排到 FUSE_CLASSES 顺序。
        val nnVec = FloatArray(FUSE_CLASSES.size)
        var nnTotal = 0f
        for ((i, kind) in FUSE_CLASSES.withIndex()) {
            val idx = net.indexOfPieceType(kind)
            val value = if (idx >= 0 && idx < nn.probs.size) nn.probs[idx] else 0f
            nnVec[i] = value
            nnTotal += value
        }
        val hasNn = nnTotal > 0f

        val group = ArrayList<FloatArray>(2)
        normalizeScores(nccScores, FUSE_NCC_TEMP)?.let { group.add(it) }
        normalizeScores(ocrScores, FUSE_OCR_TEMP)?.let { group.add(it) }

        val merged: FloatArray? = if (group.isNotEmpty()) {
            val out = FloatArray(FUSE_CLASSES.size)
            for (vec in group) {
                for (i in out.indices) out[i] += vec[i] / group.size
            }
            out
        } else {
            null
        }

        if (!hasNn && merged == null) return null

        // MLP 权重按「它和 NCC 是否冲突且 NCC 有多确信」动态收缩。
        //
        // MLP 是用**旧画风**截图训练的。碰到没见过的画风（例如立体木质棋子）
        // 它会输出近乎确定性的错误答案：实测某一帧的两个「象」被 MLP 判成
        // 「车」且概率 0.991/0.992，而同一格的 NCC 明确给出 be=0.900 vs br=0.588。
        // 固定 0.55 的权重会让 MLP 一票压掉正确的 NCC。
        //
        // 判据只针对「冲突 + NCC 高确信」这一种情况：
        // - NCC 与 MLP 一致时不动权重（正常局面 MLP 仍然贡献 55%）；
        // - NCC 不确信时也不动，因为那时确实该听 MLP 的。
        val nnWeight = if (merged != null && hasNn) {
            adaptiveNnWeight(nnVec, merged)
        } else {
            FUSE_NN_WEIGHT
        }

        val combined: FloatArray = when {
            merged == null -> nnVec
            !hasNn -> merged
            else -> FloatArray(FUSE_CLASSES.size) {
                nnWeight * nnVec[it] + (1f - nnWeight) * merged[it]
            }
        }

        var bestIdx = 0
        var secondIdx = -1
        for (i in 1 until combined.size) {
            when {
                combined[i] > combined[bestIdx] -> {
                    secondIdx = bestIdx
                    bestIdx = i
                }
                secondIdx < 0 || combined[i] > combined[secondIdx] -> secondIdx = i
            }
        }
        val best = combined[bestIdx]
        val runner = if (secondIdx >= 0) combined[secondIdx] else 0f
        var conf = best
        val margin = best - runner
        if (margin < 0.10f) {
            conf *= 0.60f
        } else if (margin < 0.25f) {
            conf *= 0.80f
        }
        // 只有一条证据支持（典型是 NN 单独认出 UI 按钮/文字）时压低置信度，
        // 让非法落点清理能把它挡掉；合法格子仍保留并画橙圈。
        if (group.isEmpty() || !hasNn) conf *= 0.70f

        return Merged(
            FUSE_CLASSES[bestIdx],
            conf.coerceIn(0f, 1f),
            if (secondIdx >= 0) FUSE_CLASSES[secondIdx] else 0,
        )
    }

    /**
     * 把任意得分图压成 7 类分布（softmax 到温度）。
     *
     * 只用于把启发式证据放到同一量纲再平均，绝对值没有校准意义；
     * 真正被校准过的是 NN 的概率（训练时做过温度校准）。
     */
    private fun normalizeScores(scores: Map<Int, Float>, temperature: Float): FloatArray? {
        if (scores.isEmpty()) return null
        val raw = FloatArray(FUSE_CLASSES.size)
        var any = false
        for ((i, kind) in FUSE_CLASSES.withIndex()) {
            val value = scores[kind]
            if (value != null) {
                raw[i] = value / max(temperature, 1e-6f)
                any = true
            }
        }
        if (!any) return null
        val top = raw.max()
        var total = 0f
        for (i in raw.indices) {
            raw[i] = exp((raw[i] - top).toDouble()).toFloat()
            total += raw[i]
        }
        if (total <= 0f) return null
        for (i in raw.indices) raw[i] /= total
        return raw
    }

    // ---------------------------------------------------------------- 自检

    /**
     * 截图是不是「玩家执黑」的上下颠倒视角。
     *
     * 优先看将/帅的相对上下：正常视角红帅在下（y 大）、黑将在上（y 小）。
     * 残局只有几个子时，「上半场红子多」的判据会失效，而将帅一定在。
     * 找不到将帅才回退棋子分布，且用**票数间隔**而不是硬阈值：定标偏一
     * 两像素时总会有一两个子的阵营读反，硬阈值会被这一两个子整体推翻，
     * 而票数间隔要求反对票多到接近支持票才改判。
     */
    private fun needsVerticalFlip(board: Board): Boolean {
        val redKing = board.findKing(Pieces.RED)
        val blackKing = board.findKing(Pieces.BLACK)
        if (redKing >= 0 && blackKing >= 0) {
            val redY = Board.yOf(redKing)
            val blackY = Board.yOf(blackKing)
            if (redY > blackY) return false
            if (redY < blackY) return true
        }

        // 只有一个将/帅时也不能直接按「是否在下半区」判断：残局里帅可能被
        // 认成别的子，那个孤零零的「将」在哪一行并不足以说明整盘朝向。
        // 只要还有第二种独立证据（两王相对位置）就优先用，否则继续往下走
        // 投票，让「上半场红子多」这种整体证据也参与判断。

        var topRed = 0
        var topBlack = 0
        var bottomRed = 0
        var bottomBlack = 0
        for (y in 0 until Board.ROWS) {
            for (x in 0 until Board.COLS) {
                val p = board.at(x, y)
                if (p == Pieces.EMPTY) continue
                if (y < 3) {
                    if (Pieces.sideOf(p) == Pieces.RED) topRed++ else topBlack++
                } else if (y > 6) {
                    if (Pieces.sideOf(p) == Pieces.RED) bottomRed++ else bottomBlack++
                }
            }
        }
        val support = topRed + bottomBlack
        val against = topBlack + bottomRed
        if (support < FLIP_MIN_SUPPORT) return false
        val need = against + max(FLIP_MARGIN.toFloat(), FLIP_MARGIN_FRAC * support)
        return support >= need
    }

    private fun flipBoard(board: Board): Board {
        val out = Board.empty()
        for (y in 0 until Board.ROWS) {
            for (x in 0 until Board.COLS) {
                val p = board.at(x, y)
                if (p != Pieces.EMPTY) {
                    out.set(Board.COLS - 1 - x, Board.ROWS - 1 - y, p)
                }
            }
        }
        return out
    }

    /** 返回 (说明, 是否判定网格未对齐)。 */
    private fun cellIssues(cells: List<CellGuess>): Pair<List<String>, Boolean> {
        val issues = ArrayList<String>()
        val occupied = cells.filter { it.piece != Pieces.EMPTY }
        if (occupied.size > MAX_PIECES + MAX_PIECES_TOLERANCE) {
            issues.add("识别出 ${occupied.size} 个棋子（超过 $MAX_PIECES），网格可能没对齐")
            return issues to true
        }
        val weak = occupied.count { it.confidence <= WEAK_MATCH_CONF + 1e-6f }
        val misaligned = weak >= max(6, occupied.size / 3)
        if (misaligned) {
            issues.add("大量棋子置信度过低（$weak/${occupied.size}），网格可能没对齐")
        }
        return issues to misaligned
    }

    /**
     * 某方某兵种数量超限时的修正：先翻阵营（保留棋子），再试备用兵种，
     * 都不行才丢弃。旧版直接丢弃会把角上真实存在的车无声删掉。
     */
    private fun repairOverCounts(cells: List<CellGuess>): Pair<List<String>, Boolean> {
        val notes = ArrayList<String>()
        var changed = false

        fun countOf(side: Int, kind: Int): Int = cells.count {
            it.piece != Pieces.EMPTY &&
                Pieces.sideOf(it.piece) == side &&
                Pieces.typeOf(it.piece) == kind
        }

        val kingsOk = countOf(Pieces.RED, Pieces.KING) == 1 &&
            countOf(Pieces.BLACK, Pieces.KING) == 1

        for (side in intArrayOf(Pieces.RED, Pieces.BLACK)) {
            while (true) {
                val counts = HashMap<Int, Int>()
                for (c in cells) {
                    if (c.piece == Pieces.EMPTY || Pieces.sideOf(c.piece) != side) continue
                    val kind = Pieces.typeOf(c.piece)
                    counts[kind] = (counts[kind] ?: 0) + 1
                }
                val over = counts.entries
                    .firstOrNull { it.value > Rules.pieceTypeLimit(it.key) }
                    ?.key ?: break

                val group = cells.filter {
                    it.piece != Pieces.EMPTY &&
                        Pieces.sideOf(it.piece) == side &&
                        Pieces.typeOf(it.piece) == over
                }

                // 将帅数量正常、只是多出一个落在非法位置的子：最可能是 UI
                // 按钮/文字被 NN 高置信误认。静默清掉，不制造「多余子」告警。
                if (kingsOk) {
                    val illegal = group.filter {
                        !Rules.piecePlacementLegal(it.piece, it.x, it.y)
                    }
                    if (illegal.isNotEmpty()) {
                        val victim = illegal.minByOrNull { it.confidence } ?: break
                        victim.piece = Pieces.EMPTY
                        victim.confidence = 0f
                        changed = true
                        continue
                    }
                }

                val victim = group.minByOrNull { it.confidence } ?: break
                if (victim.confidence >= ILLEGAL_DROP_CONF) break

                val other = Pieces.otherSide(side)
                val flipped = Pieces.pieceOf(other, over)
                if (countOf(other, over) < Rules.pieceTypeLimit(over) &&
                    Rules.piecePlacementLegal(flipped, victim.x, victim.y)
                ) {
                    victim.piece = flipped
                    victim.confidence = min(victim.confidence, 0.5f)
                    changed = true
                    continue
                }

                val alt = victim.runnerUp
                if (alt != Pieces.EMPTY &&
                    Pieces.sideOf(alt) == side &&
                    Rules.piecePlacementLegal(alt, victim.x, victim.y) &&
                    (counts[Pieces.typeOf(alt)] ?: 0) <
                    Rules.pieceTypeLimit(Pieces.typeOf(alt))
                ) {
                    victim.piece = alt
                    victim.confidence = min(victim.confidence, 0.75f)
                } else {
                    notes.add(
                        "(${victim.x},${victim.y}) 多余的" +
                            Pieces.pieceName(Pieces.pieceOf(side, over)) + "已丢弃",
                    )
                    victim.piece = Pieces.EMPTY
                    victim.confidence = 0f
                }
                changed = true
            }
        }
        return notes to changed
    }

    /**
     * 用象棋的结构性约束仲裁「象/相 ↔ 马」，返回是否改动。
     *
     * 象与马在 28×28 下只差约 0.02 相似度，定标差 2px 就会互相翻转，
     * 单靠分类器再准也压不住。但两者有一条分类器不知道的硬约束：
     *
     * - 每方**最多 2 匹马、2 只象**；
     * - 象/相只能站在 **7 个固定落点**上；
     * - 马可以在任意位置。
     *
     * 所以出现下面两种情况时，必然是分类错了：
     *
     * 1. 某方有 3 匹马（不可能）且象还不到 2 只 → 其中一匹其实是象。
     *    这正是「黑象被读成黑马」的现场。必须在超量修正之前处理，
     *    否则修正会把它翻成对面的马，凭空造出一个敌方棋子。
     * 2. 某方象超过 2 只，或象落在了非法点 → 其中一只其实是马。
     *    这条也要抢在「非法低置信棋子直接丢弃」之前，否则真实存在的马
     *    会被无声删掉。
     *
     * 只在候选格**置信度不高**时动手：分类器非常确信的结果优先保留，
     * 宁可留给下面的常规修正，也不硬改一个高置信棋子。
     */
    private fun arbitrateHorseOverCount(cells: List<CellGuess>): Boolean {
        var changed = false

        fun count(side: Int, kind: Int): Int = cells.count {
            it.piece != Pieces.EMPTY &&
                Pieces.sideOf(it.piece) == side &&
                Pieces.typeOf(it.piece) == kind
        }

        fun group(side: Int, kind: Int): List<CellGuess> = cells.filter {
            it.piece != Pieces.EMPTY &&
                Pieces.sideOf(it.piece) == side &&
                Pieces.typeOf(it.piece) == kind
        }

        /** 候选排序：先看次优兵种是不是目标兵种，再看置信度。 */
        fun pick(victims: List<CellGuess>, kind: Int): CellGuess? {
            if (victims.isEmpty()) return null
            val sorted = victims.sortedWith(
                compareBy(
                    {
                        val alt = it.runnerUp
                        Pieces.typeOf(alt) != kind
                    },
                    { it.confidence },
                ),
            )
            return sorted.first().takeIf { it.confidence < CONFLICT_FIX_MAX_CONF }
        }

        for (side in intArrayOf(Pieces.RED, Pieces.BLACK)) {
            // 1) 马超量 → 其中一匹其实是象（必须站在该方的象点上）
            while (true) {
                val horses = count(side, Pieces.HORSE)
                if (horses <= Rules.pieceTypeLimit(Pieces.HORSE)) break
                if (count(side, Pieces.ELEPHANT) >= Rules.pieceTypeLimit(Pieces.ELEPHANT)) {
                    break
                }
                val candidates = group(side, Pieces.HORSE).filter {
                    Rules.isElephantPoint(side, it.x, it.y)
                }
                val victim = pick(candidates, Pieces.ELEPHANT) ?: break
                victim.piece = Pieces.pieceOf(side, Pieces.ELEPHANT)
                victim.confidence = min(victim.confidence, CONFLICT_FIX_MAX_CONF)
                changed = true
            }

            // 2) 象超量或象在非法点 → 其中一只其实是马
            while (true) {
                val elephants = group(side, Pieces.ELEPHANT)
                val illegal = elephants.filter {
                    !Rules.isElephantPoint(side, it.x, it.y)
                }
                val over = elephants.size > Rules.pieceTypeLimit(Pieces.ELEPHANT)
                if (illegal.isEmpty() && !over) break
                if (count(side, Pieces.HORSE) >= Rules.pieceTypeLimit(Pieces.HORSE)) break
                val victim = pick(illegal.ifEmpty { elephants }, Pieces.HORSE) ?: break
                victim.piece = Pieces.pieceOf(side, Pieces.HORSE)
                victim.confidence = min(victim.confidence, CONFLICT_FIX_MAX_CONF)
                changed = true
                if (!over) break
            }
        }
        return changed
    }

    /**
     * 纠正「象/相被高置信误判成车」。
     *
     * 立体木质棋子的象会被 MLP 以 0.99 级别错判成车，而 NCC/OCR 融合未必
     * 拉得回；此时车、马数量都不超，[arbitrateHorseOverCount] 不会触发。
     * 用象棋结构硬约束兜底：
     *
     * - 候选是被认成**车**的子，且站在该方 7 个固定象/相点之一；
     * - 该方象/相不足 2 只（若已有 2 象，象点上的车更可能是真车，不动）；
     * - 车数量不超过 2（真车超量交给 repairOverCounts，避免重复改）；
     * - 置信度不高或次优是象/相才动手，避免硬改分类器非常确信的结果。
     *
     * 满足时把它改回象/相并压到冲突修复置信度。返回是否改动。
     */
    private fun arbitrateElephantAsRook(cells: List<CellGuess>): Boolean {
        var changed = false
        for (side in intArrayOf(Pieces.RED, Pieces.BLACK)) {
            fun count(kind: Int): Int = cells.count {
                it.piece != Pieces.EMPTY &&
                    Pieces.sideOf(it.piece) == side &&
                    Pieces.typeOf(it.piece) == kind
            }
            val elephants = count(Pieces.ELEPHANT)
            val rooks = count(Pieces.ROOK)
            if (elephants >= Rules.pieceTypeLimit(Pieces.ELEPHANT)) continue
            if (rooks > Rules.pieceTypeLimit(Pieces.ROOK)) continue

            val candidates = cells.filter { c ->
                c.piece != Pieces.EMPTY &&
                    Pieces.sideOf(c.piece) == side &&
                    Pieces.typeOf(c.piece) == Pieces.ROOK &&
                    Rules.isElephantPoint(side, c.x, c.y)
            }
            for (c in candidates) {
                val runnerIsElephant = c.runnerUp != Pieces.EMPTY &&
                    Pieces.typeOf(c.runnerUp) == Pieces.ELEPHANT
                val lowConf = c.confidence < CONFLICT_FIX_MAX_CONF
                if (!runnerIsElephant && !lowConf) continue
                c.piece = Pieces.pieceOf(side, Pieces.ELEPHANT)
                c.confidence = min(c.confidence, CONFLICT_FIX_MAX_CONF)
                changed = true
            }
        }
        return changed
    }

    private fun validate(board: Board, sideToMove: Int): List<String> {
        val issues = ArrayList<String>()
        var redKings = 0
        var blackKings = 0
        for (p in board.cells) {
            if (p != Pieces.EMPTY && Pieces.typeOf(p) == Pieces.KING) {
                if (Pieces.sideOf(p) == Pieces.RED) redKings++ else blackKings++
            }
        }
        if (redKings != 1) issues.add("红帅数量异常：$redKings（应为 1）")
        if (blackKings != 1) issues.add("黑将数量异常：$blackKings（应为 1）")

        if (issues.isEmpty()) {
            val reason = Fen.playableReason(board)
            if (reason != null) issues.add("局面非法：$reason")
        }
        if (issues.isEmpty() && !Rules.hasLegalMoves(board, sideToMove)) {
            issues.add("轮走方无合法着法（可能是将死或识别错误）")
        }
        return issues
    }

    /** 场景自检：棋盘区域整体偏暗通常意味着有弹窗遮罩。 */
    private fun sceneIssues(bitmap: Bitmap, calibration: Calibration): List<String> {
        val issues = ArrayList<String>()
        val w = bitmap.width
        val h = bitmap.height
        val x0 = (calibration.left * w).toInt().coerceIn(0, w)
        val x1 = (calibration.right * w).toInt().coerceIn(0, w)
        val y0 = (calibration.top * h).toInt().coerceIn(0, h)
        val y1 = (calibration.bottom * h).toInt().coerceIn(0, h)
        if (x1 - x0 <= 20 || y1 - y0 <= 20) return issues

        val bw = x1 - x0
        val bh = y1 - y0

        // 逐行读取、行内按 step 取样：过去分配整块棋盘尺寸的 IntArray
        // （1440×2400 的棋盘区约 13.8 MB），而统计只用四分之一的点。
        // 现在内存从 O(棋盘面积) 降到 O(棋盘宽度)。
        val step = SCENE_SAMPLE_STEP
        if (bw <= 0 || bh <= 0) return issues
        val rowBuf = IntArray(bw)
        val hist = IntArray(256)
        var n = 0
        var y = 0
        while (y < bh) {
            bitmap.getPixels(rowBuf, 0, bw, x0, y0 + y, bw, 1)
            var x = 0
            while (x < bw) {
                hist[PixelMath.luminanceInt(rowBuf[x])]++
                n++
                x += step
            }
            y += step
        }
        if (n == 0) return issues
        var acc = 0
        var median = 0
        for (level in 0..255) {
            acc += hist[level]
            if (acc >= n / 2) {
                median = level
                break
            }
        }
        if (median < 140) {
            issues.add("棋盘区域偏暗（中位亮度 $median），可能有弹窗遮挡")
        }
        return issues
    }

    data class SideGuess(val side: Int, val reason: String)

    /**
     * 轮走方推断。
     *
     * 静态局面本身不能唯一确定轮走方。**玩家方永远是屏幕下方那一方**
     * （由 [flipped] 决定），「我执 / 强制轮走方」只在不与画面矛盾时采纳：
     *
     * 1. 强制轮走方，且与画面一致 → 直接用；
     * 2. 只有一方被将军时，取被将方（规则确定，与画面无关）；
     * 3. 其余情况 → 屏幕下方那一方。
     *
     * 为什么矛盾的设置要被忽略：这些设置是持久化值，旧版本写入的 `RED`
     * 就是 0，极容易长期残留。若让它压过画面，玩家执黑时引擎会去算红方的
     * 着法，「N 步杀」的胜负方也会说反 —— 用户看到的就是「总是按红方算」。
     */
    fun inferSideToMove(
        board: Board,
        flipped: Boolean,
        playerSide: Int = SIDE_AUTO,
        forcedSide: Int = SIDE_AUTO,
    ): SideGuess {
        // 玩家方 = 屏幕下方那一方。截图方向是硬事实，「我执 / 强制轮走方」
        // 都只是持久化设置，可能是旧版本写下的默认值（RED 就是 0，很容易
        // 被当成"未设置"）。与画面矛盾时按画面算，否则执黑时引擎会去算
        // 红方的着法，「N 步杀」的胜负方也跟着说反。
        val screenSide = if (flipped) Pieces.BLACK else Pieces.RED
        val screenName = if (screenSide == Pieces.RED) "红" else "黑"

        if (forcedSide == Pieces.RED || forcedSide == Pieces.BLACK) {
            if (forcedSide == screenSide) {
                val who = if (forcedSide == Pieces.RED) "红" else "黑"
                return SideGuess(forcedSide, "手动指定${who}方走")
            }
            // 与画面矛盾：玩家在下方却让别人走，引擎会算对方的棋。
            return SideGuess(
                screenSide,
                "手动轮走方与画面不一致（设的是" +
                    (if (forcedSide == Pieces.RED) "红" else "黑") +
                    "），已按画面${screenName}方走",
            )
        }

        if (playerSide == Pieces.RED || playerSide == Pieces.BLACK) {
            if (playerSide != screenSide) {
                // 我执设置与画面矛盾：同样以画面为准，不再早返回。
                // 继续往下走将军判断，只是把 reason 交给下面的统一文案。
            }
        }

        val redCheck = Rules.isInCheck(board, Pieces.RED)
        val blackCheck = Rules.isInCheck(board, Pieces.BLACK)
        if (redCheck && blackCheck) {
            // 双方同时被将：一步棋不可能同时将军两边，这是识别错误。
            // 此时任何轮走方推断都不可信，交给上层按「局面非法」处理，
            // 而不是默默按玩家设置猜一个方向继续算下去。
            return SideGuess(Pieces.RED, "双方同时被将军（棋盘识别有误）")
        }
        if (redCheck != blackCheck) {
            val side = if (redCheck) Pieces.RED else Pieces.BLACK
            val who = if (side == Pieces.RED) "红" else "黑"
            return SideGuess(side, "${who}方被将军，只能${who}方走")
        }

        // 走到这里：没有被将军，也没有与画面一致的强制轮走方 → 玩家方走。
        val conflict = (playerSide == Pieces.RED && screenSide == Pieces.BLACK) ||
            (playerSide == Pieces.BLACK && screenSide == Pieces.RED)
        val source = when {
            conflict -> "截图方向"
            playerSide == Pieces.RED || playerSide == Pieces.BLACK -> "按你的执子设置"
            flipped -> "按截图方向（黑方视角）"
            else -> "按截图方向"
        }
        val suffix = if (conflict) "；我执设置与画面不一致，已按画面" else ""
        return SideGuess(screenSide, "${source}默认${screenName}方走（玩家在下方）$suffix")
    }
}
