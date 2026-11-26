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
        return Calibration(l, r, t, b, imageWidth, imageHeight, gameKey)
    }

    /** 复制一份并标注归属游戏。保存前统一调用，避免各处漏传 gameKey。 */
    fun withGame(source: GameSource): Calibration =
        if (gameKey == source.key) this else copy(gameKey = source.key)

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

        /** 判断两份定标是否足够接近（用于去重保存）。 */
        fun sameAs(a: Calibration, b: Calibration, tol: Float = 0.004f): Boolean =
            abs(a.left - b.left) < tol &&
                abs(a.right - b.right) < tol &&
                abs(a.top - b.top) < tol &&
                abs(a.bottom - b.bottom) < tol
    }
}
