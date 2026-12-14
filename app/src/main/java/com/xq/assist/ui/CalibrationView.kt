package com.xq.assist.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import com.xq.assist.capture.Calibration
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * 定标视图：显示截图，点两个交叉点（左上、右下）得到 9×10 网格。
 *
 * 两点放好之后仍可**单独拖动角点**微调，网格实时跟着变；只有新点完两点
 * 才触发自动精修（[onCalibrationChanged] 的 autoRefine=true），拖动只更新
 * 网格，避免自动精修和手动调整互相打架。
 */
class CalibrationView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density

    /**
     * 抓取角点的半径。
     *
     * 不能太大：手指按住要能精确落在交叉点上，半径过大会让「想拖 A 却抓到 B」。
     * 也不能太小：太小手指按不准。22dp 在实测里是折中值。
     */
    private val grabRadius = 22f * density

    /**
     * 放大倍数。
     *
     * 截图 1080 宽显示到约 400dp 的屏幕上，是 **0.37 倍缩小**。
     * 也就是说手指 1px 的落点误差，对应原图约 2.7px —— 格子才 114px，
     * 点两点很容易偏 0.2 格以上，而模板按格取样、归格依赖这个精度。
     * 放大到 1:1 以上能让指尖对准交叉点，代价是要滑动查看。
     */
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var pinching = false
    private var pinchStartDist = 0f
    private var pinchStartZoom = 1f

    /** 缩放/平移变化时通知外部更新按钮状态。 */
    var onZoomChanged: ((Float) -> Unit)? = null

    var bitmap: Bitmap? = null
        set(value) {
            field = value
            first = null
            second = null
            calibration = null
            selected = 0
            dragIndex = 0
            invalidate()
        }

    var calibration: Calibration? = null
        private set

    /** 应用精修后的网格；同时把两个角点移到精修后的位置，便于继续拖动。 */
    fun applyCalibration(value: Calibration?) {
        calibration = value
        val b = bitmap
        if (value != null && b != null) {
            first = PointF(value.left * b.width, value.top * b.height)
            second = PointF(value.right * b.width, value.bottom * b.height)
            selected = 0
        }
        invalidate()
    }

    /** 重新选：清空两个点。 */
    fun resetPicks() {
        first = null
        second = null
        calibration = null
        selected = 0
        dragIndex = 0
        invalidate()
        onCalibrationChanged?.invoke(null, false)
    }

    /** (定标, 是否应自动精修)。拖动调整时 autoRefine=false。 */
    var onCalibrationChanged: ((Calibration?, Boolean) -> Unit)? = null

    private var first: PointF? = null
    private var second: PointF? = null
    private var selected = 0      // 0 无、1 左上、2 右下
    private var dragIndex = 0

    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.GRID_ON_IMAGE
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }
    private val pointPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.HANDLE_ON_IMAGE
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
    }
    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.HANDLE_ON_IMAGE
        style = Paint.Style.FILL
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 15f * density
        textAlign = Paint.Align.CENTER
    }

    private fun destRect(): RectF {
        val b = bitmap ?: return RectF()
        if (width == 0 || height == 0) return RectF()
        val base = min(width.toFloat() / b.width, height.toFloat() / b.height)
        val scale = base * zoom
        val w = b.width * scale
        val h = b.height * scale
        // 放大后以视图中心为基准，再叠加平移，并把平移限制在图片范围内，
        // 避免把画面拖出可视区域后「找不到棋盘」。
        val maxPanX = max(0f, (w - width) / 2f)
        val maxPanY = max(0f, (h - height) / 2f)
        panX = panX.coerceIn(-maxPanX, maxPanX)
        panY = panY.coerceIn(-maxPanY, maxPanY)
        val left = (width - w) / 2f + panX
        val top = (height - h) / 2f + panY
        return RectF(left, top, left + w, top + h)
    }

    /** 设置缩放倍数（1 = 适应屏幕），并同步通知外部。 */
    fun setZoom(value: Float) {
        val v = value.coerceIn(1f, 4f)
        if (v == zoom) return
        zoom = v
        if (v == 1f) {
            panX = 0f
            panY = 0f
        }
        onZoomChanged?.invoke(zoom)
        invalidate()
    }

    fun currentZoom(): Float = zoom

    /** 以视图中心为锚点放大/缩小。 */
    fun zoomBy(factor: Float) = setZoom(zoom * factor)

    private fun toView(p: PointF, dest: RectF): PointF {
        val b = bitmap ?: return PointF()
        return PointF(
            dest.left + p.x / b.width * dest.width(),
            dest.top + p.y / b.height * dest.height(),
        )
    }

    private fun toImage(x: Float, y: Float): PointF? {
        val b = bitmap ?: return null
        val dest = destRect()
        if (!dest.contains(x, y)) return null
        return PointF(
            ((x - dest.left) / dest.width() * b.width).coerceIn(0f, b.width.toFloat()),
            ((y - dest.top) / dest.height() * b.height).coerceIn(0f, b.height.toFloat()),
        )
    }

    private fun distanceInView(p: PointF, x: Float, y: Float): Float {
        val dest = destRect()
        val v = toView(p, dest)
        return hypot(v.x - x, v.y - y)
    }

    private fun rebuildCalibration() {
        val b = bitmap
        val a = first
        val c = second
        calibration = if (b != null && a != null && c != null && c.x > a.x && c.y > a.y) {
            Calibration.fromCorners(b.width, b.height, a.x, a.y, c.x, c.y)
        } else {
            null
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val b = bitmap ?: run {
            canvas.drawText("等待截图…", width / 2f, height / 2f, hintPaint)
            return
        }
        val dest = destRect()
        canvas.drawBitmap(b, null, dest, bitmapPaint)

        val cal = calibration
        if (cal != null) {
            fun gridPoint(nx: Float, ny: Float): PointF =
                PointF(dest.left + nx * dest.width(), dest.top + ny * dest.height())

            for (x in 0..8) {
                val nx = cal.left + (cal.right - cal.left) * x / 8f
                val a = gridPoint(nx, cal.top)
                val c = gridPoint(nx, cal.bottom)
                canvas.drawLine(a.x, a.y, c.x, c.y, gridPaint)
            }
            for (y in 0..9) {
                val ny = cal.top + (cal.bottom - cal.top) * y / 9f
                val a = gridPoint(cal.left, ny)
                val c = gridPoint(cal.right, ny)
                canvas.drawLine(a.x, a.y, c.x, c.y, gridPaint)
            }
        }

        fun drawPick(p: PointF?, index: Int) {
            if (p == null) return
            val v = toView(p, dest)
            if (selected == index || dragIndex == index) {
                canvas.drawCircle(v.x, v.y, 11f * density, activePaint)
                canvas.drawCircle(v.x, v.y, 15f * density, pointPaint)
            } else {
                canvas.drawCircle(v.x, v.y, 10f * density, pointPaint)
            }
            canvas.drawCircle(
                v.x, v.y, 2f * density,
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    style = Paint.Style.FILL
                },
            )
        }
        drawPick(first, 1)
        drawPick(second, 2)

        // drawText **不会自动换行**：15sp 的长句在窄画布上会被左右各裁掉
        // 几个字（用户实测「拖动两个角点可微调（沙色高亮）；也可点「自动
        // 微调」」显示不全）。改成按行画，最多两行，底部对齐向上排。
        val tips = when {
            first == null -> listOf("点棋盘【左上角】的交叉点")
            second == null -> listOf("再点【右下角】的交叉点")
            dragIndex != 0 -> listOf("拖动中：网格会实时更新")
            else -> listOf(
                "拖动两个角点可微调（红色高亮）",
                "也可点「自动微调」自动对齐",
            )
        }
        var baseline = height - 12f * density
        for (line in tips.asReversed()) {
            canvas.drawText(line, width / 2f, baseline, hintPaint)
            baseline -= hintPaint.textSize * 1.45f
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // ---- 双指缩放 ----
        if (event.pointerCount >= 2) {
            val d = hypot(
                event.getX(0) - event.getX(1),
                event.getY(0) - event.getY(1),
            )
            when (event.actionMasked) {
                MotionEvent.ACTION_POINTER_DOWN -> {
                    pinching = true
                    pinchStartDist = d
                    pinchStartZoom = zoom
                    dragIndex = 0
                }
                MotionEvent.ACTION_MOVE -> {
                    if (pinching && pinchStartDist > 1f) {
                        setZoom(pinchStartZoom * (d / pinchStartDist))
                    }
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    pinching = false
                }
            }
            return true
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouchX = event.x
                lastTouchY = event.y

                if (first != null && second != null) {
                    val d1 = distanceInView(first!!, event.x, event.y)
                    val d2 = distanceInView(second!!, event.x, event.y)
                    when {
                        d1 <= grabRadius && d1 <= d2 -> {
                            selected = 1
                            dragIndex = 1
                        }
                        d2 <= grabRadius -> {
                            selected = 2
                            dragIndex = 2
                        }
                        // 点空白处：放大状态下意味着「拖动画布」，
                        // 适应屏幕时忽略，避免误把选好的两点清掉。
                        else -> {
                            if (zoom > 1f) dragIndex = -1
                        }
                    }
                    invalidate()
                } else if (zoom > 1f) {
                    // 还没点完两点时，放大状态下也允许拖动查看
                    dragIndex = -1
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (dragIndex == -1) {
                    // 拖动画布（平移）
                    panX += event.x - lastTouchX
                    panY += event.y - lastTouchY
                    lastTouchX = event.x
                    lastTouchY = event.y
                    invalidate()
                } else if (dragIndex != 0) {
                    val img = toImage(event.x, event.y) ?: return true
                    if (dragIndex == 1) first = img else second = img
                    rebuildCalibration()
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (dragIndex == -1) {
                    dragIndex = 0
                    return true
                }
                if (dragIndex != 0) {
                    dragIndex = 0
                    rebuildCalibration()
                    invalidate()
                    // 手动调整：只更新网格，不触发自动精修
                    onCalibrationChanged?.invoke(calibration, false)
                    return true
                }

                val img = toImage(event.x, event.y) ?: return true
                when {
                    first == null -> {
                        first = img
                        invalidate()
                    }
                    second == null -> {
                        val a = first!!
                        if (img.x > a.x && img.y > a.y) {
                            second = img
                        } else {
                            // 顺序点反了：交换，保证第一个点始终是左上
                            first = img
                            second = a
                        }
                        selected = 2
                        rebuildCalibration()
                        invalidate()
                        // 新点完两点：交给界面自动精修
                        onCalibrationChanged?.invoke(calibration, true)
                    }
                    else -> {
                        // 两点已存在时，单击空白处不再重置（用「重选」按钮）
                    }
                }
                return true
            }
        }
        return true
    }
}
