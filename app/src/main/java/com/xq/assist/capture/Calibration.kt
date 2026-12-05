package com.xq.assist.capture

import kotlin.math.abs
import org.json.JSONObject

/**
 * 棋盘定标（移植自 xq/capture/calibration.py）。
 *
 * 用归一化四边表示，换分辨率仍可用。`left/right/top/bottom` 是
 * 9×10 交叉点网格的外框，不是木框。
 */
data class Calibration(
    val left: Float,
    val right: Float,
    val top: Float,
    val bottom: Float,
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
    /**
     * 这份定标属于哪个游戏（[GameSource.key]）。
     *
     * 天天象棋与 JJ 的棋盘布局完全不同（JJ 上方有玩家头像与回合倒计时、
     * 下方有操作栏，棋盘位置与两套模板都对不上），定标必须分开存，
     * 否则切一次游戏就要重新标一次。
     *
     * 空字符串表示「老版本存下来的、还不知道属于哪个游戏」，
     * 读取时按「哪个游戏都能用」处理，避免升级后旧定标直接失效。
     */
    val gameKey: String = "",
) {
    /**
     * 格坐标 -> 像素坐标。
     *
     * 参数是 **Float**：用整数会把定标修正（[YoloDetector.GridFit] 的逆变换，
     * 通常只有零点几格）截断掉，等于没修正，圆圈仍然偏离棋子中心。
     */
    fun point(gridX: Float, gridY: Float, width: Int, height: Int): Pair<Float, Float> {
        val u = left + (right - left) * (gridX / 8f)
        val v = top + (bottom - top) * (gridY / 9f)
        return u * width to v * height
    }

    /** 整数格坐标的便捷重载。 */
    fun point(gridX: Int, gridY: Int, width: Int, height: Int): Pair<Float, Float> =
        point(gridX.toFloat(), gridY.toFloat(), width, height)

    fun cellSize(width: Int, height: Int): Pair<Float, Float> {
        val w = (right - left) * width / 8f
        val h = (bottom - top) * height / 9f
        return w to h
    }

    /**
     * 像素坐标 -> 网格浮点坐标（0..8 / 0..9）。
     *
     * 供 YOLO 把检测框心吸附到交叉点用：返回值取整就是格子下标，
     * 小数部分是「偏离多少格」。**不要求定标像素级精确**的原因就在这——
     * 检测框本身定位到棋子中心，吸附只是最后一次归格。
     */
    fun gridXOfPx(px: Float, width: Int): Float =
        if (right == left) 0f else (px / width - left) / (right - left) * 8f

    fun gridYOfPx(py: Float, height: Int): Float =
        if (bottom == top) 0f else (py / height - top) / (bottom - top) * 9f

    fun isPlausible(): Boolean {
        if (!(0f <= left && left < right && right <= 1f)) return false
        if (!(0f <= top && top < bottom && bottom <= 1f)) return false
        if (imageWidth <= 0 || imageHeight <= 0) return true
        val (cw, ch) = cellSize(imageWidth, imageHeight)
        if (cw <= 0f || ch <= 0f) return false
        val ratio = cw / ch
        return ratio in 0.85f..1.15f
    }

    /**
     * 用检出棋子的交叉点残差精修定标。
     *
     * 手点定标常见的误差是横纵向各自被拉宽/拉高（实测 a.jpg 上左右偏 6–8px、
     * 底部偏 6px）。检测框已经给出了大量贴近交叉点的中心，对它们分别做
     * 「像素 = x0 + gx*dx」「像素 = y0 + gy*dy」的最小二乘，即可得到真实网格。
     *
     * 只采用高置信、且离整数格很近的锚点，避免误检把拟合拉偏。
     * 锚点不足时返回 null，调用方保留原定标。
     */
    fun refined(points: List<Anchor>, width: Int, height: Int): Calibration? {
        val x0 = left * width
        val dxPx = (right - left) * width / 8f
        val y0 = top * height
        val dyPx = (bottom - top) * height / 9f
        // 每个可用锚点记下它离的整数格，拟合时用作「理想位置」
        val ix = ArrayList<Pair<Float, Float>>(points.size)
        val iy = ArrayList<Pair<Float, Float>>(points.size)
        for (p in points) {
            if (p.confidence < REFINE_MIN_CONF) continue
            val gx = (p.px - x0) / dxPx
            val gy = (p.py - y0) / dyPx
            val cx = Math.round(gx)
            val cy = Math.round(gy)
            if (kotlin.math.abs(gx - cx) >= REFINE_TOL_CELLS || kotlin.math.abs(gy - cy) >= REFINE_TOL_CELLS) continue
            if (cx !in 0..8 || cy !in 0..9) continue
            ix.add(cx.toFloat() to p.px)
            iy.add(cy.toFloat() to p.py)
        }
        if (ix.size < REFINE_MIN_ANCHORS) return null

        val (bx, ax) = fitLine(ix)
        val (by, ay) = fitLine(iy)
        // 拟合结果异常（间距为负或过小）说明锚点有问题，不采用
        if (ax <= 0f || ay <= 0f) return null

        val nl = bx / width
        val nr = (bx + ax * 8f) / width
        val nt = by / height
        val nb = (by + ay * 9f) / height
        if (nl < 0f || nr > 1f || nt < 0f || nb > 1f || nl >= nr || nt >= nb) return null
        return Calibration(nl, nr, nt, nb, width, height, gameKey)
    }

    /** 检出框的中心锚点：px/py 为整屏像素中心，confidence 为检测置信度。 */
    data class Anchor(
        val px: Float,
        val py: Float,
        val confidence: Float,
    )

    /** 普通最小二乘：y = intercept + slope * x，返回 (intercept, slope)。 */
    private fun fitLine(pairs: List<Pair<Float, Float>>): Pair<Float, Float> {
        val n = pairs.size.toFloat()
        var sx = 0f
        var sy = 0f
        var sxx = 0f
        var sxy = 0f
        for ((x, y) in pairs) {
            sx += x; sy += y; sxx += x * x; sxy += x * y
        }
        val den = n * sxx - sx * sx
        val slope = (n * sxy - sx * sy) / den
        val intercept = (sy - slope * sx) / n
        return intercept to slope
    }

    /** 在原有定标上平移/缩放（像素单位），用于手势微调。 */
    fun shift(dxPx: Float, dyPx: Float, scale: Float = 1f): Calibration {
        if (imageWidth <= 0 || imageHeight <= 0) return this
        var l = left + dxPx / imageWidth
        var r = right + dxPx / imageWidth
        var t = top + dyPx / imageHeight
        var b = bottom + dyPx / imageHeight
        if (scale != 1f) {
            val cx = (l + r) / 2
            val cy = (t + b) / 2
            val hw = (r - l) / 2 * scale
            val hh = (b - t) / 2 * scale
            l = cx - hw
            r = cx + hw
            t = cy - hh
            b = cy + hh
        }
        return Calibration(l, r, t, b, imageWidth, imageHeight, gameKey)
    }

    /** 复制一份并标注归属游戏。保存前统一调用，避免各处漏传 gameKey。 */
    fun withGame(source: GameSource): Calibration =
        if (gameKey == source.key) this else copy(gameKey = source.key)

    /**
     * 去重用的指纹：把四条边按千分位取整。
     *
     * 同一页面反复微调的差异在千分位以内，取整后完全一致；不同页面差几十
     * 像素（千分位差 30+），不会被误合并。
     */
    fun fingerprint(): String = "$gameKey|" +
        "${Math.round(left * 1000f)}|${Math.round(right * 1000f)}|" +
        "${Math.round(top * 1000f)}|${Math.round(bottom * 1000f)}|" +
        "${imageWidth}x${imageHeight}"

    fun toJson(): JSONObject = JSONObject().apply {
        put("left", left.toDouble())
        put("right", right.toDouble())
        put("top", top.toDouble())
        put("bottom", bottom.toDouble())
        put("image_width", imageWidth)
        put("image_height", imageHeight)
        put("game_key", gameKey)
    }

    companion object {
        /** 参与精修的最低检测置信度。 */
        private const val REFINE_MIN_CONF = 0.85f

        /** 锚点离整数格的最大偏离（格）；超出视为误检。 */
        private const val REFINE_TOL_CELLS = 0.25f

        /** 锚点数量下限；少于此数拟合不稳定，保留原定标。 */
        private const val REFINE_MIN_ANCHORS = 8

        fun fromCorners(
            width: Int, height: Int,
            tlX: Float, tlY: Float, brX: Float, brY: Float,
            gameKey: String = "",
        ): Calibration {
            require(brX > tlX && brY > tlY) { "右下角必须在左上角的右下方" }
            return Calibration(
                left = tlX / width,
                right = brX / width,
                top = tlY / height,
                bottom = brY / height,
                imageWidth = width,
                imageHeight = height,
                gameKey = gameKey,
            )
        }

        fun fromJson(obj: JSONObject): Calibration = Calibration(
            left = obj.getDouble("left").toFloat(),
            right = obj.getDouble("right").toFloat(),
            top = obj.getDouble("top").toFloat(),
            bottom = obj.getDouble("bottom").toFloat(),
            imageWidth = obj.optInt("image_width", 0),
            imageHeight = obj.optInt("image_height", 0),
            // 老版本没有这个字段：留空表示「未知归属」，仍然可用。
            gameKey = obj.optString("game_key", ""),
        )

        /**
         * 判断两份定标是否足够接近（用于去重保存）。
         *
         * 容差取 **1.2%**（1080 宽下约 13px，略多于 0.1 格）。原来的 0.4%
         * 只有 4px，在同一页面上微调几次就会各存一份差十几像素的定标；
         * 这几份在分析时逐份择优，会来回跳，标注网格跟着抖。
         * 真正不同的页面（对局页/关卡页/残局页）棋盘位置差几十像素以上，
         * 不会被误合并。
         */
        fun sameAs(a: Calibration, b: Calibration, tol: Float = 0.012f): Boolean =
            abs(a.left - b.left) < tol &&
                abs(a.right - b.right) < tol &&
                abs(a.top - b.top) < tol &&
                abs(a.bottom - b.bottom) < tol
    }
}
