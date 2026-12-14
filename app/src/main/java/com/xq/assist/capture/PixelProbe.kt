package com.xq.assist.capture

import android.graphics.Bitmap
import com.xq.assist.core.Board
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 实时跟随用的**轻量像素探针**：只回答「这一格有没有变化、棋子是不是走了」，
 * 不做兵种分类。
 *
 * ## 为什么需要它
 *
 * 整盘模板识别（90 格 × NCC + OCR + MLP）一次要数百毫秒，如果每轮跟随都重跑
 * 整盘识别，轮询周期只能做到 700ms 以上，走子后标注要慢一拍，自动分析也跟着
 * 慢。而轻量跟随能 100ms 一轮，是因为它每轮只做 90 格像素采样（几毫秒），
 * 把「有没有变化」和「走了哪一步」分开：
 *
 * - 本文件负责前者：整盘采样 + 帧差，成本与兵种分类无关；
 * - [LiveTracker] 负责后者：拿「整盘吻合度」在合法着法里挑一步。
 *
 * 因此实时跟随期间**不跑整盘 NCC/OCR/MLP 识别**，只在用户点「分」时整盘识别
 * 一次（那次识别顺便建立参考库 [LiveTracker.Refs]）。
 *
 * ## 与整盘识别的取样差别
 *
 * 采样框是 0.34 格（与识别一致），但**右下象限整块不采样**：悬浮层把
 * 「棋名 + 置信度」画在交叉点右下角，正好落在那个象限里。不排除的话，
 * 标注会和棋子字形叠在一起，吃子时「马 → 车」的差异被稀释，而且刚走掉的
 * 格子会被残留标注撑成「有子」。
 *
 * 指纹用 16×16（不是识别的 8×8）：吃子时落点从「马」变成「车」，两枚都是
 * 深色字形，8×8 上平均亮度差很容易低于阈值，16×16 才能看出字形差异。
 */
object PixelProbe {

    /** 取样半径（相对格宽），与整盘识别保持一致。 */
    const val SAMPLE_RADIUS = 0.34f

    /** 判断「暗像素」的亮度上限。 */
    private const val DARK_LUM = 120f

    /** 实时帧差用的指纹边长。 */
    private const val LIVE_SIGNATURE_SIZE = 16

    /** 两张指纹的「算没变化」平均像素差上限。 */
    private const val SIGNATURE_DIFF_MAX = 10f

    /**
     * 走子/落子的暗像素变化门槛。
     *
     * 取 0.07：天天象棋空格暗占比 0–0.03、棋子 ≥0.2，真实走子至少变化 0.1；
     * 而棋盘高亮/动画渐变通常只有 0.02–0.04。
     */
    const val LIVE_DARK_DROP = 0.07f
    const val LIVE_DARK_RISE = 0.07f

    /**
     * 一格的探测结果。
     *
     * @param darkRatio 整个取样框的暗像素占比（含右下角标注，只作参考）
     * @param pieceDarkRatio 排除右下角标注后的暗像素占比；判「有没有棋子」用它
     * @param warm 排除标注区域后的字色暖度（-1..1），用来区分红黑
     * @param diskRatio 木质圆盘面积占比（只在圆内统计）；JJ 用它挡棋盘文字
     * @param signature 16×16 亮度指纹
     */
    class CellProbe(
        val darkRatio: Float,
        val pieceDarkRatio: Float,
        val warm: Float,
        val diskRatio: Float,
        val signature: FloatArray,
    )

    /** 一帧 90 格的探测结果；下标 = y*9+x（屏幕显示坐标）。 */
    class FrameProbe(val cells: Array<CellProbe?>)

    /**
     * 两帧之间的差异。
     *
     * - [changed]：指纹明显变化的格子
     * - [left]：暗像素明显减少（棋子离开）
     * - [arrived]：暗像素明显增加（棋子落到空格）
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
        /** 是否需要木盘占比。只有 JJ 的判空规则用到，天天象棋可以省掉。 */
        computeDisk: Boolean = false,
    ): FrameProbe {
        val width = bitmap.width
        val height = bitmap.height
        val (cw, ch) = calibration.cellSize(width, height)
        val radius = min(cw, ch) * sampleRadius
        val out = arrayOfNulls<CellProbe>(Board.SIZE)
        for (y in 0 until Board.ROWS) {
            for (x in 0 until Board.COLS) {
                val (cx, cy) = calibration.point(x, y, width, height)
                val sample = sample(bitmap, cx, cy, radius, computeDisk) ?: continue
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
     * 游戏「最后一步」高亮的绿色判定。
     *
     * 天天象棋在起点画绿色十字、落点画绿色圆圈。实测高亮核心约
     * RGB(64,138,108)～(87,133,102)：绿通道明显高于红、蓝；而悬浮层的
     * PV 箭头偏浅青（R>110，G−R<40），会被这组阈值排除。
     */
    private const val MARK_G_R = 28
    private const val MARK_G_B = 8
    private const val MARK_G_MIN = 95

    /** 一个交叉点至少命中多少标记像素才认为是高亮标记（2px 步进扫描）。 */
    const val MARK_MIN_PIXELS = 18

    /**
     * 扫描棋盘上的「最后一步」高亮，返回**屏幕显示坐标**下每个交叉点的
     * 绿色标记像素数（下标 = y*9+x）。
     *
     * 这是实时跟随的确定性信号：起点十字 + 落点圆圈直接给出 from/to，
     * 不需要字形相似度、也不受落点高亮染色影响。调用方只应在悬浮层
     * 箭头已收起时扫描（箭头虽然颜色更浅，但第一根箭头仍可能偏绿）。
     */
    fun scanHighlightMarkers(bitmap: Bitmap, calibration: Calibration): IntArray {
        val out = IntArray(Board.SIZE)
        val w = bitmap.width
        val h = bitmap.height
        val left = (calibration.left * w).toInt().coerceIn(0, w - 1)
        val right = (calibration.right * w).toInt().coerceIn(left + 1, w)
        val top = (calibration.top * h).toInt().coerceIn(0, h - 1)
        val bottom = (calibration.bottom * h).toInt().coerceIn(top + 1, h)
        val bw = right - left
        val bh = bottom - top
        if (bw < 16 || bh < 16) return out
        val px = IntArray(bw * bh)
        bitmap.getPixels(px, 0, bw, left, top, bw, bh)
        val stepX = bw / (Board.COLS - 1).toFloat()
        val stepY = bh / (Board.ROWS - 1).toFloat()

        // 每格最绿像素的 G-R：高亮十字/圆圈即使被压缩偏色，
        // 在它所在格里 G-R 也应明显高于木纹背景（背景 G-R≈-40）。
        // 阈值扫描零命中时用这个相对信号兜底，而不是直接放弃。
        val bestGr = IntArray(Board.SIZE) { Int.MIN_VALUE }
        var y = 0
        while (y < bh) {
            val row = y * bw
            val ny = (y / stepY).roundToInt().coerceIn(0, Board.ROWS - 1)
            var x = 0
            while (x < bw) {
                val p = px[row + x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val nx = (x / stepX).roundToInt().coerceIn(0, Board.COLS - 1)
                val idx = Board.index(nx, ny)
                val gr = g - r
                if (gr > bestGr[idx]) bestGr[idx] = gr
                if (gr >= MARK_G_R && g - b >= MARK_G_B && g >= MARK_G_MIN) {
                    out[idx]++
                }
                x += 2
            }
            y += 2
        }

        // 绝对阈值零命中：退回相对绿。前两名格子（按最绿像素）直接当作
        // 标记格计数，避免游戏高亮偏色/偏暗时整层失效。
        if (out.all { it == 0 }) {
            val order = (0 until Board.SIZE).sortedByDescending { bestGr[it] }
            for (i in 0 until minOf(2, order.size)) {
                val idx = order[i]
                if (bestGr[idx] >= 6) out[idx] = MARK_MIN_PIXELS
            }
        }
        return out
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
        val changed = HashSet<Int>(8)
        val left = HashSet<Int>(4)
        val arrived = HashSet<Int>(4)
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

    /**
     * 两格字形指纹的相似度（中心化余弦），范围约 -1..1。
     *
     * 用来确认「落点上出现的棋子」就是「起点那颗棋子」：同一枚棋子的字形
     * 在任意交叉点都应该高度相似；不同兵种/阵营的字形差距明显。中心化后
     * 对棋盘高亮、整体明暗变化不敏感。
     *
     * @return 相似度；任一指纹为空时返回 -1（表示不可用）
     */
    fun signatureSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.size < 4) return -1f
        // 只比较中央区域：边缘的箭头序号、棋盘纹理、高亮边角不参与。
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

    // ---------------------------------------------------------------- 取样

    /** 一格取样结果：像素本身 + 派生统计。 */
    private class Sample(
        val pixels: IntArray,
        val width: Int,
        val height: Int,
        val darkRatio: Float,
        /**
         * 木质圆盘面积占比，只在取样圆内统计。
         *
         * JJ 棋盘的楚河汉界、坐标数字、「JJ象棋」水印都有暗像素但没有木盘，
         * 只靠暗占比会把它们读成棋子，进而占掉兵种配额。真实棋子实测
         * 木盘占比 ≥0.50（n=216 最小 0.504、中位 0.653），而棋盘文字 ≤0.05。
         */
        val diskRatio: Float,
    )

    private class LiveFeatures(val signature: FloatArray, val darkRatio: Float)

    private fun sample(
        bitmap: Bitmap,
        cx: Float,
        cy: Float,
        radius: Float,
        computeDisk: Boolean,
    ): Sample? {
        val w = bitmap.width
        val h = bitmap.height
        val x0 = max(0, (cx - radius).roundToInt())
        val y0 = max(0, (cy - radius).roundToInt())
        val x1 = min(w, (cx + radius).roundToInt())
        val y1 = min(h, (cy + radius).roundToInt())
        if (x1 - x0 < 4 || y1 - y0 < 4) return null

        val cw = x1 - x0
        val ch = y1 - y0
        // 直接从父图读子区域，不做 createBitmap：跟随每 100ms 一轮，90 格
        // 各分配一次 Bitmap 会造成明显的 GC 抖动。
        val px = IntArray(cw * ch)
        bitmap.getPixels(px, 0, cw, x0, y0, cw, ch)
        var dark = 0
        var disk = 0
        var diskTotal = 0
        val r2 = radius * radius
        for (row in 0 until ch) {
            val dy = (y0 + row) - cy
            val rowBase = row * cw
            for (col in 0 until cw) {
                val p = px[rowBase + col]
                if (luminance(p) < DARK_LUM) dark++
                // 只在圆内统计木盘，方形四角属于棋盘底纹会虚高。
                // 天天象棋用不到这个判据，跳过可以省掉每像素的圆心距离计算。
                if (computeDisk) {
                    val dx = (x0 + col) - cx
                    if (dx * dx + dy * dy <= r2) {
                        diskTotal++
                        if (PixelMath.isWarmDisk(p)) disk++
                    }
                }
            }
        }
        val diskRatio = if (diskTotal > 0) disk.toFloat() / diskTotal else 0f
        return Sample(px, cw, ch, dark.toFloat() / px.size, diskRatio)
    }

    private fun liveFeatures(
        sample: Sample,
        size: Int = LIVE_SIGNATURE_SIZE,
    ): LiveFeatures? {
        val sw = sample.width
        val sh = sample.height
        if (sw < 4 || sh < 4) return null
        val px = sample.pixels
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
                        val value = luminance(px[rowBase + x])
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
     * 排除右下角标注区域后的字色暖度（范围 -1..1）。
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
        val marginX = sw / 8
        val marginY = sh / 8

        val hist = IntArray(256)
        var total = 0
        for (y in marginY until sh - marginY) {
            val rowBase = y * sw
            val end = if (y >= halfY) min(sw - marginX, halfX) else sw - marginX
            var x = marginX
            while (x < end) {
                hist[luminanceInt(px[rowBase + x])]++
                total++
                x++
            }
        }
        if (total == 0) return 0f

        // 取最暗的 30% 作为「笔画像素」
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
                if (luminanceInt(p) <= cut) {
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

    private fun luminance(p: Int): Float =
        0.299f * ((p shr 16) and 0xFF) +
            0.587f * ((p shr 8) and 0xFF) +
            0.114f * (p and 0xFF)

    private fun luminanceInt(p: Int): Int {
        val r = (p shr 16) and 0xFF
        val g = (p shr 8) and 0xFF
        val b = p and 0xFF
        return (77 * r + 150 * g + 29 * b) shr 8
    }
}
