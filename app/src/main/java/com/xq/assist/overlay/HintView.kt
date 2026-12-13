package com.xq.assist.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import com.xq.assist.capture.Calibration
import com.xq.assist.capture.CellGuess
import com.xq.assist.capture.YoloDetector
import com.xq.assist.core.Board
import com.xq.assist.core.Move
import com.xq.assist.core.Pieces
import com.xq.assist.ui.Palette
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * 悬浮提示层：把引擎着法画到屏幕上的棋盘位置。
 *
 * 定标是相对**截图**的归一化坐标，本视图就是全屏，所以直接用视图尺寸换算。
 * 玩家执黑时识别结果被翻了 180°，画箭头前要翻回去（[flipped]）。
 */
class HintView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density

    var calibration: Calibration? = null
    var flipped: Boolean = false
    var bestMove: Move? = null
    var pvMoves: List<Move> = emptyList()
    var scoreText: String = ""
    var notice: String? = null

    /** 右上角信息卡：第一行评分，其余为着法/深度/视角。 */
    var infoLines: List<String> = emptyList()
    var sideText: String = ""

    /** 是否在每颗棋子右下角显示「棋名 + 置信度」。 */
    var showCellLabels: Boolean = true
    var cellGuesses: List<CellGuess> = emptyList()

    /** 暂时隐藏/恢复棋盘图层（箭头、圆圈、序号、标注、提示条），信息卡不动。 */
    fun setBoardOverlayVisible(visible: Boolean) {
        if (boardOverlayHidden == !visible) return
        boardOverlayHidden = !visible
        invalidate()
    }

    /** 对方回合的分析提示用橙色，和己方回合的青色区分开。 */
    var orangeHint: Boolean = false

    /**
     * 实时识别抓帧前把棋盘上的箭头/圆圈/标注临时藏起来，信息卡保留。
     * 只影响绘制，不清数据；识别完还能原样恢复。
     */
    @Volatile
    private var boardOverlayHidden = false

    val isBoardOverlayVisible: Boolean get() = !boardOverlayHidden

    /** 微调模式：只画网格与角点，供用户拖动对齐。 */
    var editing: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var onTranslate: ((Float, Float) -> Unit)? = null
    var onScale: ((Float) -> Unit)? = null

    /**
     * 信息卡相对默认右上角位置的偏移（像素）。由卡片拖动热区写回，
     * [drawInfoPanel] 绘制时叠加；null/0 表示默认位置。
     */
    var panelOffsetX: Float = 0f
    var panelOffsetY: Float = 0f

    /** 最近一次信息卡的屏幕矩形（含偏移），供外部拖动热区对齐。无内容时为 null。 */
    var panelRect: RectF? = null
        private set

    private var lastX = 0f
    private var lastY = 0f
    private var lastSpan = 0f

    private val gridLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.GRID_ON_IMAGE
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.HANDLE_ON_IMAGE
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
    }

    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.ARROW_ON_IMAGE
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val altPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        // 后续着法比主箭头淡一档，用 ARROW_ON_IMAGE 的 alpha 压下来。
        color = Color.argb(145, 46, 139, 112)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(58, 46, 139, 112)
        style = Paint.Style.FILL
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.ARROW_EDGE
        style = Paint.Style.STROKE
    }
    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.ARROW_ON_IMAGE
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 15f * density
        typeface = Typeface.DEFAULT_BOLD
    }
    private val scorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 20f * density
        typeface = Typeface.DEFAULT_BOLD
    }
    private val detailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(225, 240, 234, 222)
        textSize = 12f * density
    }
    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(195, 24, 21, 17)
        style = Paint.Style.FILL
    }
    private val labelBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val labelNamePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFF3DD")
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val labelConfPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#D8CFC0")
        textAlign = Paint.Align.CENTER
    }
    private val labelRect = RectF()
    private val borderRed = Color.parseColor("#D87562")
    private val borderBlack = Color.parseColor("#BFB6A4")
    private val borderLow = Color.parseColor("#C98A4B")
    private val confLowColor = Color.parseColor("#E0B583")
    private val confNormalColor = Color.parseColor("#D8CFC0")
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.ARROW_EDGE
        style = Paint.Style.FILL
    }
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(185, 33, 31, 28)
        style = Paint.Style.FILL
    }
    private val noticePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFE7B8")
        textSize = 15f * density
        typeface = Typeface.DEFAULT_BOLD
    }

    fun update(
        calibration: Calibration?,
        flipped: Boolean,
        bestMove: Move?,
        pvMoves: List<Move>,
        scoreText: String,
        notice: String?,
        infoLines: List<String> = emptyList(),
        sideText: String = "",
        cells: List<CellGuess>? = null,
        /**
         * 本次识别拟合出的定标修正；传 null 表示「沿用上一次」。
         *
         * 一次分析里 update() 会被调用很多次（识别中、思考中、出招…），
         * 只有识别成功那几次拿得到 fit。若每次都重置成单位变换，后面那些
         * 调用又会把圆圈画偏回去 —— 所以缺省是保持，不是清空。
         */
        fit: YoloDetector.GridFit? = null,
        /** 对方回合的提示：箭头/圆圈/评分用橙色。 */
        orange: Boolean = false,
    ) {
        this.calibration = calibration
        this.flipped = flipped
        this.bestMove = bestMove
        this.pvMoves = pvMoves
        this.scoreText = scoreText
        this.notice = notice
        this.infoLines = infoLines
        this.sideText = sideText
        this.orangeHint = orange
        // 新提示出现，棋盘图层重新可见
        this.boardOverlayHidden = false
        // 定标修正只在识别成功时才有新值，其余调用沿用上一次
        if (fit != null) this.gridFit = fit
        // 传 null 表示「保留现有标注」，传空列表表示「清空」。
        // 之前依赖 update()/setCells() 两次独立调用，一旦某个分支只调了
        // update()，标注就会停在旧值或空值上。
        if (cells != null) this.cellGuesses = cells.toList()
        overlayDirty = this.bestMove != null ||
            this.infoLines.isNotEmpty() || this.scoreText.isNotEmpty()
        android.util.Log.i(
            "XqHint",
            "update notice=$notice view=${width}x${height} " +
                "calImg=${calibration?.imageWidth}x${calibration?.imageHeight} " +
                "cells=${cellGuesses.size} showLabels=$showCellLabels",
        )
        invalidate()
    }

    /** 搜索过程中只更新右上角信息卡，不动棋盘上的箭头。 */
    fun setInfo(lines: List<String>, sideText: String = "", orange: Boolean = false) {
        this.infoLines = lines
        this.sideText = sideText
        this.orangeHint = orange
        overlayDirty = lines.isNotEmpty() || this.bestMove != null
        invalidate()
    }

    /** 更新棋子右下角的「棋名 + 置信度」标注。 */
    fun setCells(cells: List<CellGuess>) {
        this.cellGuesses = cells.toList()
        invalidate()
    }

    /**
     * 实时跟随：只把标注挪到新局面，**箭头与信息卡保持不动**。
     *
     * 走子之后上一手的箭头已经失效，但清掉它要走完整条 update 流程；
     * 实时跟随每帧都在调，不能每帧都重置一遍画布状态。
     */
    fun showLiveCells(cells: List<CellGuess>) {
        this.cellGuesses = cells.toList()
        invalidate()
    }

    /**
     * 短暂提示一行字（例如「已自动追赶上 3 手」），几秒后自动消失。
     *
     * 与 [setInfo] 的区别：这里不动信息卡的其余内容，也不改 [overlayDirty] ——
     * 它是纯提示，不该影响「箭头是否可见」的判断（那会影响抓帧时摘窗口的逻辑）。
     */
    fun flashNotice(text: String) {
        val token = ++flashToken
        notice = text
        invalidate()
        postDelayed({
            // 期间若又来了新提示，别把后来的那条一起清掉。
            if (token == flashToken) {
                notice = null
                invalidate()
            }
        }, 2_500L)
    }

    private var flashToken = 0

    /**
     * 画面上是否有箭头/信息卡这类会污染抓帧的内容。
     *
     * 用一个 volatile 标记而不是直接读 [bestMove]/[infoLines]：实时跟随在
     * 后台线程判断它、主线程写它，直接读普通字段没有可见性保证，可能
     * 一直读到旧值。
     */
    @Volatile
    private var overlayDirty = false

    val hasOverlayContent: Boolean get() = overlayDirty

    /**
     * 棋盘上是否有箭头或逐格标注。
     *
     * 与 [hasOverlayContent] 的区别：右上信息卡在棋盘外，实时识别模式可以
     * 保留它；只有压在棋盘上的箭头/标注会污染识别，必须清掉。
     */
    val hasBoardOverlay: Boolean
        get() = bestMove != null ||
            (showCellLabels && cellGuesses.isNotEmpty()) ||
            notice != null

    /** 只清棋盘上的箭头/逐格标注/浮字，保留右上信息卡。 */
    fun clearBoardOverlay() {
        bestMove = null
        pvMoves = emptyList()
        cellGuesses = emptyList()
        notice = null
        overlayDirty = infoLines.isNotEmpty() || scoreText.isNotEmpty() || sideText.isNotEmpty()
        invalidate()
    }

    /** 清掉右上信息卡（评分/着法/轮走），保留定标与棋盘状态。 */
    fun clearCard() {
        scoreText = ""
        notice = null
        infoLines = emptyList()
        sideText = ""
        overlayDirty = bestMove != null || (showCellLabels && cellGuesses.isNotEmpty())
        invalidate()
    }

    /** 只收掉箭头与信息卡，保留逐格标注。 */
    fun clearArrows() {
        bestMove = null
        pvMoves = emptyList()
        scoreText = ""
        notice = null
        infoLines = emptyList()
        sideText = ""
        overlayDirty = false
        invalidate()
    }

    fun clear() {
        calibration = null
        bestMove = null
        pvMoves = emptyList()
        scoreText = ""
        notice = null
        infoLines = emptyList()
        sideText = ""
        cellGuesses = emptyList()
        invalidate()
    }

    /** 识别时的定标修正（由 YoloDetector 拟合，见 GridFit 的说明）。 */
    var gridFit: YoloDetector.GridFit = YoloDetector.GridFit()

    /** 复用的数组，避免每次 onDraw 分配；getLocationOnScreen 需要它。 */
    private val screenOrigin = IntArray(2)

    /**
     * 定标坐标所在的参考分辨率。
     *
     * **必须用截图分辨率，而不是 View 的宽高**：定标是相对 MediaProjection
     * 抓到的整屏图片标定的。悬浮窗若因状态栏/导航栏、厂商 ROM 限制而没有
     * 铺满整屏，用 View 宽高去乘归一化坐标会把整张网格压扁，越靠下越偏。
     * 老版本定标没有记录分辨率时，才退回 View 自身尺寸。
     */
    private fun referenceSize(cal: Calibration): Pair<Int, Int> {
        val w = if (cal.imageWidth > 0) cal.imageWidth else width
        val h = if (cal.imageHeight > 0) cal.imageHeight else height
        return w to h
    }

    /** 识别用的格坐标 -> 屏幕上应该画的位置（处理黑白视角翻转 + 定标修正）。 */
    private fun gridPoint(x: Int, y: Int): PointF? {
        val cal = calibration ?: return null
        val gx = if (flipped) Board.COLS - 1 - x else x
        val gy = if (flipped) Board.ROWS - 1 - y else y
        // 检测器归格时用的是 grid ≈ k*raw + t；要让画的位置与识别一致，
        // 必须做逆变换 raw ≈ (gx - t) / k，再乘回原始定标。
        // 不做这一步，圆圈会整体偏 —— 实测用户截图上偏了约 9px。
        val fit = gridFit
        val rawX = if (fit.kx != 0f) (gx - fit.tx) / fit.kx else gx.toFloat()
        val rawY = if (fit.ky != 0f) (gy - fit.ty) / fit.ky else gy.toFloat()
        val (refW, refH) = referenceSize(cal)
        val (px, py) = cal.point(rawX, rawY, refW, refH)
        // cal.point 给出的是整屏像素坐标；View 坐标要扣掉窗口自己在屏幕上的原点。
        getLocationOnScreen(screenOrigin)
        return PointF(px - screenOrigin[0], py - screenOrigin[1])
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        if (editing) {
            drawGridEditor(canvas)
            return
        }

        applyHintTone()

        val cell = calibration?.let { cal ->
            val (cw, ch) = cal.cellSize(width, height)
            min(cw, ch)
        } ?: (width / 10f)

        drawInfoPanel(canvas, cell)

        if (!boardOverlayHidden) {
            val move = bestMove
            if (move != null) {
                val start = gridPoint(move.fromX, move.fromY)
                val end = gridPoint(move.toX, move.toY)
                if (start != null && end != null) {
                    for ((index, pv) in pvMoves.take(3).withIndex()) {
                        val a = gridPoint(pv.fromX, pv.fromY) ?: continue
                        val b = gridPoint(pv.toX, pv.toY) ?: continue
                        altPaint.strokeWidth = cell * (0.045f - index * 0.005f)
                        drawArrow(canvas, a, b, altPaint, cell * 0.03f, null)
                    }

                    arrowPaint.strokeWidth = cell * 0.075f
                    // 圈只负责「套住」棋子，不要留出一圈明显的环。
                    // 实测棋子直径约 1.10 格宽（圆盘几乎贴着格子边）。原来半径
                    // 0.62 时圈比棋子大 13%，再叠上 0.05 的描边外扩到 1.29 格，
                    // 视觉上像是给棋子加了个粗框，还会擦到相邻格的边。
                    // 收到 0.56（直径 1.12）：描边一半压在棋子边缘上，紧贴又不
                    // 越格；光晕只比环大一点点，保持原来的柔和感。
                    canvas.drawCircle(start.x, start.y, cell * 0.60f, glowPaint)
                    canvas.drawCircle(end.x, end.y, cell * 0.60f, glowPaint)
                    ringPaint.strokeWidth = cell * 0.045f
                    canvas.drawCircle(start.x, start.y, cell * 0.56f, ringPaint)
                    canvas.drawCircle(end.x, end.y, cell * 0.56f, ringPaint)
                    drawArrow(canvas, start, end, arrowPaint, cell * 0.05f, headPaint)

                    drawStepBadge(canvas, end, cell, "1")
                    for ((index, pv) in pvMoves.take(3).withIndex()) {
                        val p = gridPoint(pv.toX, pv.toY) ?: continue
                        drawStepBadge(canvas, p, cell, (index + 2).toString())
                    }
                }
            }

            // 棋子右下角的「棋名 + 置信度」标注（与 PC 端截图标注一致）
            drawCellLabels(canvas, cell)

            notice?.let { drawNotice(canvas, it, cell) }
        }
    }

    /**
     * 每颗已识别棋子的右下角显示两行小字：上行中文棋名、下行置信度。
     *
     * 单行「车 98%」在相邻棋子之间太宽，后一个标签的底会把前一个盖住，
     * 所以和 PC 端一样分两行。低置信标签的边框/数字转橙，红黑按阵营着色。
     */
    private fun drawCellLabels(canvas: Canvas, cell: Float) {
        if (!showCellLabels || cellGuesses.isEmpty() || calibration == null) return
        if (cell <= 0f) return

        val fontPx = (cell * 0.21f).coerceIn(12f, 26f)
        labelNamePaint.textSize = fontPx
        labelConfPaint.textSize = max(10f, fontPx - 2f)

        val nameFm = labelNamePaint.fontMetrics
        val confFm = labelConfPaint.fontMetrics
        val nameH = nameFm.descent - nameFm.ascent
        val confH = confFm.descent - confFm.ascent
        val padX = max(1.5f, fontPx * 0.18f)
        val padY = max(1f, fontPx * 0.10f)
        val radius = max(3f, fontPx * 0.25f)

        for (guess in cellGuesses) {
            val piece = guess.piece
            if (piece == Pieces.EMPTY) continue
            // 被规则层改过类别的格子标成「马←车」：用户要能一眼看出哪一格
            // 是模型认错、规则救回来的，而不是只看到一句「已纠正 2 处」。
            val correctedFrom = guess.originalPiece
            val name = if (correctedFrom != Pieces.EMPTY) {
                "${Pieces.pieceName(piece)}←${Pieces.pieceName(correctedFrom)}"
            } else {
                Pieces.pieceName(piece)
            }
            if (name.isEmpty()) continue
            val point = gridPoint(guess.x, guess.y) ?: continue

            val confidence = guess.confidence.coerceIn(0f, 1f)
            val confText = String.format("%.0f%%", confidence * 100f)
            val textW = max(
                labelNamePaint.measureText(name),
                labelConfPaint.measureText(confText),
            )
            val boxW = textW + padX * 2
            val boxH = nameH + confH + padY * 2

            // PC 端：标签中心在交叉点右下 step*0.36 处
            val cx = point.x + cell * 0.36f
            val cy = point.y + cell * 0.36f
            var left = cx - boxW / 2
            var top = cy - boxH / 2
            // 棋盘边缘的标签不要跑出屏幕
            left = left.coerceIn(0f, max(0f, width - boxW))
            top = top.coerceIn(0f, max(0f, height - boxH))
            labelRect.set(left, top, left + boxW, top + boxH)

            canvas.drawRoundRect(labelRect, radius, radius, labelBgPaint)

            labelBorderPaint.color = when {
                // 被规则纠正过的格子优先用橙色：它是「这一格模型认错了」的信号，
                // 比置信度高低更值得注意。
                correctedFrom != Pieces.EMPTY -> borderLow
                confidence < 0.55f -> borderLow
                Pieces.sideOf(piece) == Pieces.RED -> borderRed
                else -> borderBlack
            }
            canvas.drawRoundRect(labelRect, radius, radius, labelBorderPaint)

            val centerX = left + boxW / 2
            canvas.drawText(
                name,
                centerX,
                top + padY - nameFm.ascent,
                labelNamePaint,
            )
            labelConfPaint.color = if (confidence < 0.55f) confLowColor else confNormalColor
            canvas.drawText(
                confText,
                centerX,
                top + padY + nameH - confFm.ascent,
                labelConfPaint,
            )
        }
    }

    private fun drawGridEditor(canvas: Canvas) {
        val cal = calibration ?: return

        fun p(gx: Int, gy: Int): PointF {
            val (x, y) = cal.point(gx, gy, width, height)
            return PointF(x, y)
        }

        for (x in 0..8) {
            val a = p(x, 0)
            val b = p(x, 9)
            canvas.drawLine(a.x, a.y, b.x, b.y, gridLinePaint)
        }
        for (y in 0..9) {
            val a = p(0, y)
            val b = p(8, y)
            canvas.drawLine(a.x, a.y, b.x, b.y, gridLinePaint)
        }

        for ((gx, gy) in listOf(0 to 0, 8 to 0, 0 to 9, 8 to 9)) {
            val c = p(gx, gy)
            canvas.drawCircle(c.x, c.y, 12f * density, handlePaint)
            canvas.drawCircle(c.x, c.y, 3f * density, handlePaint)
        }

        val tip = "拖动网格对齐棋盘；双指缩放；点「存」保存"
        canvas.drawText(tip, width / 2f, height - 100f * density, noticePaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!editing) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = event.x
                lastY = event.y
                lastSpan = 0f
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                lastSpan = 0f
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount >= 2) {
                    val dx = event.getX(0) - event.getX(1)
                    val dy = event.getY(0) - event.getY(1)
                    val span = hypot(dx, dy)
                    if (lastSpan > 0f && span > 0f) {
                        onScale?.invoke(span / lastSpan)
                    }
                    lastSpan = span
                } else {
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    if (dx != 0f || dy != 0f) onTranslate?.invoke(dx, dy)
                    lastX = event.x
                    lastY = event.y
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                lastSpan = 0f
                return true
            }
        }
        return true
    }

    /**
     * 对方回合的提示统一用橙色：箭头、圆圈、序号、评分都和己方回合的
     * 青色区分。onDraw 每帧按当前 [orangeHint] 复位这些共享 Paint。
     */
    private fun applyHintTone() {
        if (orangeHint) {
            val main = Color.rgb(213, 126, 36)
            val edge = Color.rgb(235, 162, 72)
            arrowPaint.color = main
            altPaint.color = Color.argb(150, 213, 126, 36)
            glowPaint.color = Color.argb(62, 213, 126, 36)
            ringPaint.color = edge
            headPaint.color = main
            badgePaint.color = edge
            scorePaint.color = Color.rgb(255, 182, 96)
        } else {
            arrowPaint.color = Palette.ARROW_ON_IMAGE
            altPaint.color = Color.argb(145, 46, 139, 112)
            glowPaint.color = Color.argb(58, 46, 139, 112)
            ringPaint.color = Palette.ARROW_EDGE
            headPaint.color = Palette.ARROW_ON_IMAGE
            badgePaint.color = Palette.ARROW_EDGE
            scorePaint.color = Color.WHITE
        }
    }

    private fun drawInfoPanel(canvas: Canvas, cell: Float) {
        val lines = when {
            infoLines.isNotEmpty() -> infoLines
            scoreText.isNotEmpty() -> listOf(scoreText)
            else -> emptyList()
        }
        if (lines.isEmpty() && sideText.isEmpty()) return

        val pad = max(8f * density, cell * 0.16f)
        val gap = 3f * density
        // 信息卡放右上角：左上是玩家的头像/昵称，常驻结果卡会把它们挡住。
        val top = cell * 0.22f
        val rightMargin = cell * 0.22f

        var maxWidth = 0f
        for ((index, line) in lines.withIndex()) {
            val paint = if (index == 0) scorePaint else detailPaint
            maxWidth = max(maxWidth, paint.measureText(line))
        }
        if (sideText.isNotEmpty()) {
            maxWidth = max(maxWidth, detailPaint.measureText(sideText))
        }
        if (maxWidth <= 0f) return

        var height = pad * 2
        for ((index, _) in lines.withIndex()) {
            val paint = if (index == 0) scorePaint else detailPaint
            height += paint.textSize
            if (index != lines.lastIndex) height += gap
        }
        if (sideText.isNotEmpty()) {
            if (lines.isNotEmpty()) height += gap
            height += detailPaint.textSize
        }

        val boxWidth = maxWidth + pad * 2
        val baseRight = (width - rightMargin).coerceAtLeast(boxWidth)
        val baseLeft = baseRight - boxWidth
        // 叠加用户拖动偏移，并整体夹在 View 边界内，避免拖出屏幕找不回。
        val maxDx = (width - boxWidth - baseLeft).coerceAtLeast(0f)
        val minDx = -baseLeft
        // 纵向：默认卡片占 [top, top+height]。向下最多让底边贴 View 底，
        // 向上最多让顶边贴 View 顶（dy=-top）。旧公式 height-height-top
        // 恒为 -top 再被 coerceAtLeast(0) 夹成 0，导致向下完全锁死。
        val maxDy = (this.height - (top + height)).coerceAtLeast(0f)
        val minDy = -top
        val dx = panelOffsetX.coerceIn(minDx, maxDx)
        val dy = panelOffsetY.coerceIn(minDy, maxDy)
        if (dx != panelOffsetX || dy != panelOffsetY) {
            panelOffsetX = dx
            panelOffsetY = dy
        }
        val left = baseLeft + dx
        val right = baseRight + dx
        val rect = RectF(left, top + dy, right, top + height + dy)
        panelRect = RectF(rect)
        canvas.drawRoundRect(rect, pad, pad, pillPaint)

        var baseline = top + dy + pad
        for ((index, line) in lines.withIndex()) {
            val paint = if (index == 0) scorePaint else detailPaint
            baseline += paint.textSize
            canvas.drawText(line, left + pad, baseline, paint)
            baseline += gap
        }
        if (sideText.isNotEmpty()) {
            baseline += detailPaint.textSize
            canvas.drawText(sideText, left + pad, baseline, detailPaint)
        }
    }

    private fun drawNotice(canvas: Canvas, text: String, cell: Float) {
        val pad = cell * 0.30f
        val textW = noticePaint.measureText(text)
        val cx = width / 2f
        val cy = height / 2f
        val rect = RectF(
            cx - textW / 2 - pad, cy - noticePaint.textSize,
            cx + textW / 2 + pad, cy + noticePaint.textSize,
        )
        canvas.drawRoundRect(rect, pad, pad, pillPaint)
        canvas.drawText(text, rect.left + pad, rect.bottom - pad * 0.7f, noticePaint)
    }

    private fun drawStepBadge(canvas: Canvas, center: PointF, cell: Float, text: String) {
        val r = cell * 0.13f
        // 徽标放在圈的**外侧**右上角。
        // 原来偏移量是 0.30 格，而圈半径 0.55 格 —— 徽标整个压在圈上，
        // 把右半边遮掉，看起来就像「圈偏到了左边」。
        // 0.64 是跟 0.56 半径配套的：对角距离 0.905 格，减去自身半径 0.13
        // 得内缘 0.775，刚好落在环外一点点，不遮圈也不飘得太远。
        val bx = center.x + cell * 0.64f
        val by = center.y - cell * 0.64f
        canvas.drawCircle(bx, by, r, badgePaint)
        val paint = Paint(textPaint).apply {
            textSize = r * 1.1f
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText(text, bx, by + r * 0.38f, paint)
    }

    private fun drawArrow(
        canvas: Canvas,
        start: PointF,
        end: PointF,
        paint: Paint,
        headSize: Float,
        headFill: Paint?,
    ) {
        val dx = end.x - start.x
        val dy = end.y - start.y
        val len = hypot(dx, dy)
        if (len < 1f) return
        val trim = min(len * 0.22f, paint.strokeWidth * 5f)
        val ux = dx / len
        val uy = dy / len
        val sx = start.x + ux * trim
        val sy = start.y + uy * trim
        val ex = end.x - ux * trim
        val ey = end.y - uy * trim
        canvas.drawLine(sx, sy, ex, ey, paint)

        if (headFill != null) {
            val head = headSize * 3.2f
            val path = Path()
            path.moveTo(ex, ey)
            path.lineTo(ex - ux * head - uy * head * 0.55f, ey - uy * head + ux * head * 0.55f)
            path.lineTo(ex - ux * head + uy * head * 0.55f, ey - uy * head - ux * head * 0.55f)
            path.close()
            canvas.drawPath(path, headFill)
        }
    }
}
