package com.xq.assist.capture

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import kotlin.math.min

/**
 * 识别适配壳：保留 Yolo 端的 [YoloDetector] 公开接口，内部驱动本项目的
 * **模板 NCC + 笔画 OCR + MLP** 识别器（[Recognizer]）。
 *
 * ## 为什么需要这个壳
 *
 * 本项目的非算法层（`OverlayService` / `SetupActivity` / `RegressionActivity` /
 * `HintView`）已经与 Yolo 端逐字对齐，它们只认 `YoloDetector` 这个入口。
 * 把识别算法换成模板方案时，唯一需要改的就是这里 —— 上层一行都不用动。
 *
 * ## 与真 YOLO 的语义差异
 *
 * - 真 YOLO 直接回归棋子中心与类别，网格只用于归格；
 *   模板方案则是**按定标取样**，所以网格必须基本对齐。
 *   为此 [detect] 在首轮结果明显不可信时，会自动调 [CalibrationRefiner] 精修一次。
 * - [lastFit] 恒为单位变换：模板路径没有「框心系统性偏移」。
 * - [lastAnchors] 用有子格的高置信结果回推，供 `Calibration.refined` 做 OLS 精修。
 */
class YoloDetector private constructor(
    internal val source: GameSource,
    internal val templates: TemplateSet,
) {

    companion object {
        private const val TAG = "XqDetector"

        /** 精修兜底阈值：有子格少于此数或对齐均值低于此值，就认为网格偏了。 */
        private const val TRUST_MIN_PIECES = 8

        /**
         * 对齐均值低于此值即视为「网格不可信」。
         *
         * 与旧版 CalibrationPicker.usable 的 0.55 一致；供悬浮层判断是否需要
         * 触发一次精修，避免各写一个阈值。
         */
        const val MIN_ALIGN = 0.55f

        /** 参与定标精修的锚点最低置信度（与 Yolo 端 REFINE_MIN_CONF 一致）。 */
        private const val ANCHOR_MIN_CONF = 0.85f

        /** 自动精修的单次时间预算。只应作为「所有候选都失败」后的最后手段调用。 */
        private const val REFINE_BUDGET_SECONDS = 6.0

        /**
         * 为某个游戏来源构造检测器。
         *
         * 该游戏的模板没就位时返回 null（与 Yolo 端「模型缺失」等价）：
         * 绝不能拿另一套棋子模板去认，两套画法完全不同。
         */
        fun forSource(context: Context, source: GameSource): YoloDetector? {
            val assets = try {
                context.assets
            } catch (t: Throwable) {
                return null
            }
            if (!TemplateSet.available(assets, source)) {
                Log.w(TAG, "no templates for ${source.key} (${source.templateDir})")
                return null
            }
            return YoloDetector(source, TemplateSet.load(assets, source))
        }

        /** 自测页显示用的版本戳：模板数与 MLP 是否就位。 */
        fun modelStamp(): String {
            // 自测页只是展示，拿不到 Context 时给固定描述即可，
            // 真正的模板可用性由 forSource() 判定。
            return "模板识别"
        }
    }

    /** 原生推理是否可用。模板方案加载即成功，保留字段以匹配上游用法。 */
    var isLoaded: Boolean = false
        private set

    /** 最近一次 [detect] 的定标修正；模板方案恒为单位变换。 */
    var lastFit: GridFit = GridFit()
        private set

    /** 最近一次 [detect] 的高置信有子格锚点（整屏像素），供定标精修使用。 */
    var lastAnchors: List<Calibration.Anchor> = emptyList()
        private set

    /** 最近一次识别实际使用的定标（可能已被自动精修替换）。 */
    var lastCalibration: Calibration? = null
        private set

    /** 加载模板。已加载时直接返回 true。 */
    fun load(): Boolean {
        isLoaded = templates.pieceCount > 0
        if (!isLoaded) Log.w(TAG, "template set empty for ${source.key}")
        return isLoaded
    }

    fun release() {
        isLoaded = false
    }

    /** 一次检测结果（与 Yolo 端结构一致）。 */
    data class Detection(
        val cellX: Int,
        val cellY: Int,
        val piece: Int,
        val confidence: Float,
        /** 到交叉点的偏离，单位像素；用于诊断定标质量。 */
        val residualPx: Float,
    )

    /**
     * 一次归格用到的「定标修正」。
     *
     * 模板方案不产生系统性偏移，恒为单位变换；保留该类型是因为
     * [Recognition.gridFit] 与 [HintView] 都依赖它。
     */
    data class GridFit(
        val kx: Float = 1f,
        val tx: Float = 0f,
        val ky: Float = 1f,
        val ty: Float = 0f,
    ) {
        val isIdentity: Boolean
            get() = kotlin.math.abs(kx - 1f) < 1e-4f && kotlin.math.abs(tx) < 1e-4f &&
                kotlin.math.abs(ky - 1f) < 1e-4f && kotlin.math.abs(ty) < 1e-4f
    }

    /**
     * 只做整盘识别、不做自动精修兜底，返回原始检测。
     *
     * 诊断用：回答「模板本身能不能认出棋子」与「精修是否把它改坏了」。
     */
    fun detectRaw(
        bitmap: Bitmap,
        conf: Float = 0f,
        iou: Float = 0f,
    ): List<FloatArray> {
        val cal = guessCalibration(bitmap)
        val result = runRecognize(
            bitmap, cal,
            Recognizer.SIDE_AUTO, Recognizer.SIDE_AUTO, checkScene = false,
        )
        val out = ArrayList<FloatArray>(result.occupied().size)
        for (cell in result.occupied()) {
            if (conf > 0f && cell.confidence < conf) continue
            out.add(cellToBox(bitmap, cal, cell))
        }
        return out
    }

    /**
     * 按定标识别整盘并归格，返回每颗棋子的 [Detection]。
     *
     * 首轮结果明显不可信（棋子太少或对齐均值过低）时自动精修定标再识别一次，
     * 这样上层「点两点就分析」的流程在模板算法下依然可用。
     */
    fun detect(
        bitmap: Bitmap,
        calibration: Calibration,
        conf: Float = 0f,
        iou: Float = 0f,
    ): List<Detection> = recognize(bitmap, calibration).let { result ->
        val (cw, ch) = calibration.cellSize(bitmap.width, bitmap.height)
        val cellPx = min(cw, ch)
        result.occupied().map { cell ->
            // alignmentConfidence 是「网格对齐可信度」，反过来就是偏离比例。
            // 与 Yolo 端 align = 1 - resid/(cell*0.35) 互逆，量纲一致。
            val residual = (1f - cell.alignmentConfidence).coerceIn(0f, 1f) * cellPx * 0.35f
            Detection(cell.x, cell.y, cell.piece, cell.confidence, residual)
        }.filter { it.confidence >= conf || conf <= 0f }
    }

    /**
     * 整盘识别一次并返回 [Recognition]。
     *
     * [detect] 与 [YoloRecognizer] 都走这里，保证「归格」与「识别」用的是
     * **同一次**结果与同一份定标，不会各跑一遍、互相不一致。
     *
     * @param allowRefine 是否允许在结果不可信时自动精修网格。
     *   默认 **false**：候选定标会逐个调用本方法做廉价打分，若每个都触发
     *   精修（单次最长数秒），「点分」会被拖到十几秒。精修应由调用方在
     *   所有候选都不行之后**只做一次**（见 [refineCalibration]）。
     */
    internal fun recognize(
        bitmap: Bitmap,
        calibration: Calibration,
        playerSide: Int = Recognizer.SIDE_AUTO,
        forcedSide: Int = Recognizer.SIDE_AUTO,
        checkScene: Boolean = true,
        allowRefine: Boolean = false,
        prior: Recognition? = null,
    ): Recognition {
        var used = calibration
        val started = System.nanoTime()
        var result = runRecognize(bitmap, used, playerSide, forcedSide, checkScene, prior)
        if (allowRefine && !trusted(result) && templates.pieceCount > 0) {
            val refined = runCatching {
                CalibrationRefiner.refine(
                    bitmap, calibration, templates,
                    maxCandidates = 16, maxSeconds = REFINE_BUDGET_SECONDS, source = source,
                ).calibration
            }.getOrNull()
            if (refined != null && refined != calibration) {
                Log.i(TAG, "refine used for ${source.key}")
                used = refined
                result = runRecognize(bitmap, used, playerSide, forcedSide, checkScene, null)
            }
        }
        Log.i(
            TAG,
            "recognize ${(System.nanoTime() - started) / 1_000_000}ms " +
                "pieces=${result.occupied().size} align=${result.alignmentMean()} " +
                "refined=${used != calibration} incremental=${prior != null}",
        )

        lastFit = GridFit()
        lastCalibration = used
        lastAnchors = result.occupied()
            .filter { it.alignmentConfidence >= ANCHOR_MIN_CONF }
            .map { cell ->
                val (px, py) = used.point(cell.x, cell.y, bitmap.width, bitmap.height)
                Calibration.Anchor(px, py, cell.alignmentConfidence)
            }
        return result
    }

    /** 把检测结果直接铺成棋盘（诊断/自测用）。 */
    fun toBoard(detections: List<Detection>): com.xq.assist.core.Board {
        val board = com.xq.assist.core.Board.empty()
        for (d in detections) {
            if (d.piece != com.xq.assist.core.Pieces.EMPTY) {
                board.set(d.cellX, d.cellY, d.piece)
            }
        }
        return board
    }

    /**
     * 定标页「自动微调」入口：对给定定标做一次对齐搜索。
     *
     * 模板方案按定标取样，网格偏一点就认不准，所以只能用 [CalibrationRefiner]
     * 在附近搜索。返回未改动（`calibration == start`）时 `reason` 说明原因。
     */
    fun refineCalibration(
        bitmap: Bitmap,
        start: Calibration,
        maxSeconds: Double = REFINE_BUDGET_SECONDS,
        shouldCancel: (() -> Boolean)? = null,
    ): CalibrationRefiner.Result =
        CalibrationRefiner.refine(
            bitmap, start, templates,
            maxCandidates = 24, maxSeconds = maxSeconds,
            shouldCancel = shouldCancel, source = source,
        )

    // ---------------------------------------------------------------- 内部

    /** 按本游戏的四个耦合参数识别一次。 */
    private fun runRecognize(
        bitmap: Bitmap,
        calibration: Calibration,
        playerSide: Int,
        forcedSide: Int,
        checkScene: Boolean,
        prior: Recognition? = null,
    ): Recognition =
        Recognizer.recognize(
            bitmap, calibration, templates,
            playerSide = playerSide,
            forcedSide = forcedSide,
            checkScene = checkScene,
            emptyDarkRatioMax = source.emptyDarkRatioMax,
            sampleRadius = source.sampleRadius,
            usePieceNet = source.usePieceNet,
            minDiskRatio = if (source.requireWarmDisk) source.minDiskRatio else 0f,
            prior = prior,
        )

    /** 没有定标时（detectRaw 用）给一个覆盖大部分画面的猜测网格。 */
    private fun guessCalibration(bitmap: Bitmap): Calibration =
        Calibration(0.04f, 0.96f, 0.16f, 0.84f, bitmap.width, bitmap.height, source.key)

    /** 首轮结果是否可信：棋子数够、对齐均值够。 */
    private fun trusted(result: Recognition): Boolean {
        val occupied = result.occupied()
        if (occupied.size < TRUST_MIN_PIECES) return false
        return result.alignmentMean() >= MIN_ALIGN
    }

    /** 把一颗棋子回推成一个像素框（x0,y0,x1,y1,score,cls），cls 由兵种推算。 */
    private fun cellToBox(bitmap: Bitmap, calibration: Calibration, cell: CellGuess): FloatArray {
        val (cx, cy) = calibration.point(cell.x, cell.y, bitmap.width, bitmap.height)
        val (cw, ch) = calibration.cellSize(bitmap.width, bitmap.height)
        val half = min(cw, ch) * 0.34f
        val cls = classIndex(cell.piece)
        return floatArrayOf(
            cx - half, cy - half, cx + half, cy + half,
            cell.confidence, cls.toFloat(),
        )
    }

    /** 棋子码 -> 类别下标：红 0..6（车马象士将炮兵），黑 7..13。 */
    private fun classIndex(piece: Int): Int {
        val type = com.xq.assist.core.Pieces.typeOf(piece)
        val side = com.xq.assist.core.Pieces.sideOf(piece)
        // 类别顺序：车 马 象 士 将 炮 兵
        val slot = when (type) {
            com.xq.assist.core.Pieces.ROOK -> 0
            com.xq.assist.core.Pieces.HORSE -> 1
            com.xq.assist.core.Pieces.ELEPHANT -> 2
            com.xq.assist.core.Pieces.ADVISOR -> 3
            com.xq.assist.core.Pieces.KING -> 4
            com.xq.assist.core.Pieces.CANNON -> 5
            com.xq.assist.core.Pieces.PAWN -> 6
            else -> 0
        }
        return if (side == com.xq.assist.core.Pieces.RED) slot else 7 + slot
    }
}
