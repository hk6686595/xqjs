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

    /** 微调模式：只画网格与角点，供用户拖动对齐。 */
    var editing: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var onTranslate: ((Float, Float) -> Unit)? = null
    var onScale: ((Float) -> Unit)? = null

    /**
     * 标注/箭头/信息卡内容变化时回调。
     *
     * 实时标注在悬浮层可见时抓帧；我们自己改画面（换标注、清箭头）必须先
     * 作废它的基准帧，否则下一帧会把「我们画的字消失了」误当成棋子走掉。
     */
    var onContentChanged: (() -> Unit)? = null

    private var lastX = 0f
    private var lastY = 0f
    private var lastSpan = 0f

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

    /** 识别用的格坐标 -> 屏幕上应该画的位置（处理黑白视角翻转）。 */
    private fun gridPoint(x: Int, y: Int): PointF? {
        val cal = calibration ?: return null
        val gx = if (flipped) Board.COLS - 1 - x else x
        val gy = if (flipped) Board.ROWS - 1 - y else y
        val (refW, refH) = referenceSize(cal)
        val (px, py) = cal.point(gx, gy, refW, refH)
        // cal.point 给出的是整屏像素坐标；View 坐标要扣掉窗口自己在屏幕上的原点。
        getLocationOnScreen(screenOrigin)
        return PointF(px - screenOrigin[0], py - screenOrigin[1])
    }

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
    ) {
        this.calibration = calibration
        this.flipped = flipped
        this.bestMove = bestMove
        this.pvMoves = pvMoves
        this.scoreText = scoreText
        this.notice = notice
        this.infoLines = infoLines
        this.sideText = sideText
        // 传 null 表示「保留现有标注」，传空列表表示「清空」。
        // 之前依赖 update()/setCells() 两次独立调用，一旦某个分支只调了
        // update()，标注就会停在旧值或空值上。
        if (cells != null) this.cellGuesses = cells.toList()
        android.util.Log.i(
            "XqHint",
            "update notice=$notice view=${width}x${height} " +
                "calImg=${calibration?.imageWidth}x${calibration?.imageHeight} " +
                "cells=${cellGuesses.size} showLabels=$showCellLabels",
        )
        onContentChanged?.invoke()
        invalidate()
    }

    /** 搜索过程中只更新右上角信息卡，不动棋盘上的箭头。 */
    fun setInfo(lines: List<String>, sideText: String = "") {
        this.infoLines = lines
        this.sideText = sideText
        onContentChanged?.invoke()
        invalidate()
    }

    /** 更新棋子右下角的「棋名 + 置信度」标注。 */
    fun setCells(cells: List<CellGuess>) {
        this.cellGuesses = cells.toList()
        onContentChanged?.invoke()
        invalidate()
    }

    /**
     * 实时标注：只把标注挪到新位置，清掉已经过期的箭头/评分。
     *
     * 走子之后，上一轮的推荐着法和评分都不再成立，必须一起清掉，否则用户
     * 会以为箭头仍然是当前局面的建议。
     */
    fun showLiveLabels(
        calibration: Calibration?,
        flipped: Boolean,
        cells: List<CellGuess>,
    ) {
        this.calibration = calibration
        this.flipped = flipped
        this.cellGuesses = cells.toList()
        this.bestMove = null
        this.pvMoves = emptyList()
        this.scoreText = ""
        this.infoLines = emptyList()
        this.sideText = ""
        this.notice = null
        // 不触发 onContentChanged：标注区域本来就被实时指纹排除在外，
        // 「只是标注挪位置」不需要作废基准。清掉箭头/信息卡这件事由
        // OverlayService 在 liveStep 里显式处理。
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
        onContentChanged?.invoke()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        if (editing) {
            drawGridEditor(canvas)
            return
        }

        val cell = calibration?.let { cal ->
            val (refW, refH) = referenceSize(cal)
            val (cw, ch) = cal.cellSize(refW, refH)
            min(cw, ch)
        } ?: (width / 10f)

        drawInfoPanel(canvas, cell)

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
                canvas.drawCircle(start.x, start.y, cell * 0.60f, glowPaint)
                canvas.drawCircle(end.x, end.y, cell * 0.60f, glowPaint)
                ringPaint.strokeWidth = cell * 0.05f
                canvas.drawCircle(start.x, start.y, cell * 0.55f, ringPaint)
                canvas.drawCircle(end.x, end.y, cell * 0.55f, ringPaint)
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
            val name = Pieces.pieceName(piece)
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
        val (refW, refH) = referenceSize(cal)
        getLocationOnScreen(screenOrigin)

        fun p(gx: Int, gy: Int): PointF {
            val (x, y) = cal.point(gx, gy, refW, refH)
            return PointF(x - screenOrigin[0], y - screenOrigin[1])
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
        val right = (width - rightMargin).coerceAtLeast(boxWidth)
        val left = right - boxWidth
        val rect = RectF(left, top, right, top + height)
        canvas.drawRoundRect(rect, pad, pad, pillPaint)

        var baseline = top + pad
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
        val bx = center.x + cell * 0.30f
        val by = center.y - cell * 0.30f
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
