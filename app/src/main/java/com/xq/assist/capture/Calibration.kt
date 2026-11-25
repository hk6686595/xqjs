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
) {
    fun point(gridX: Int, gridY: Int, width: Int, height: Int): Pair<Float, Float> {
        val u = left + (right - left) * (gridX / 8f)
        val v = top + (bottom - top) * (gridY / 9f)
        return u * width to v * height
    }

    fun cellSize(width: Int, height: Int): Pair<Float, Float> {
        val w = (right - left) * width / 8f
        val h = (bottom - top) * height / 9f
        return w to h
    }

    fun isPlausible(): Boolean {
        if (!(0f <= left && left < right && right <= 1f)) return false
        if (!(0f <= top && top < bottom && bottom <= 1f)) return false
        if (imageWidth <= 0 || imageHeight <= 0) return true
        val (cw, ch) = cellSize(imageWidth, imageHeight)
        if (cw <= 0f || ch <= 0f) return false
        val ratio = cw / ch
        return ratio in 0.85f..1.15f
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
        return Calibration(l, r, t, b, imageWidth, imageHeight)
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("left", left.toDouble())
        put("right", right.toDouble())
        put("top", top.toDouble())
        put("bottom", bottom.toDouble())
        put("image_width", imageWidth)
        put("image_height", imageHeight)
    }

    companion object {
        fun fromCorners(
            width: Int, height: Int,
            tlX: Float, tlY: Float, brX: Float, brY: Float,
        ): Calibration {
            require(brX > tlX && brY > tlY) { "右下角必须在左上角的右下方" }
            return Calibration(
                left = tlX / width,
                right = brX / width,
                top = tlY / height,
                bottom = brY / height,
                imageWidth = width,
                imageHeight = height,
            )
        }

        fun fromJson(obj: JSONObject): Calibration = Calibration(
            left = obj.getDouble("left").toFloat(),
            right = obj.getDouble("right").toFloat(),
            top = obj.getDouble("top").toFloat(),
            bottom = obj.getDouble("bottom").toFloat(),
            imageWidth = obj.optInt("image_width", 0),
            imageHeight = obj.optInt("image_height", 0),
        )

        /** 判断两份定标是否足够接近（用于去重保存）。 */
        fun sameAs(a: Calibration, b: Calibration, tol: Float = 0.004f): Boolean =
            abs(a.left - b.left) < tol &&
                abs(a.right - b.right) < tol &&
                abs(a.top - b.top) < tol &&
                abs(a.bottom - b.bottom) < tol
    }
}
