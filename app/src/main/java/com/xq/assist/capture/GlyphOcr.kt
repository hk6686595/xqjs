package com.xq.assist.capture

import com.xq.assist.core.Pieces
import kotlin.math.sqrt

/**
 * 限定字集的笔画级字形识别（移植自 xq/capture/ocr.py）。
 *
 * 只认 14 个棋子字：按亮度分位数把深色笔画从浅色棋面剥出来，归一化到
 * 24×24，与从实机模板学出的 7 类兵种字典做余弦相似度比对。红黑阵营仍由
 * 字色决定（同兵种字形相同）。
 */
class GlyphOcr private constructor(
    private val samples: Map<Int, List<Sample>>,
) {
    private class Sample(val feature: FloatArray, val norm: Float)

    data class GlyphMatch(
        val pieceType: Int,
        val confidence: Float,
        val runnerUp: Int = 0,
    )

    fun read(patch: FloatArray): GlyphMatch = readWithScores(patch).first

    /**
     * 一次算出字形识别结果和完整兵种得分图。
     *
     * 融合环节需要完整分布而不是只有 top1：OCR 与 NCC 的字典同源，
     * 只有分布才能体现「两条证据高度相关」这件事。
     * `features` 与 `rank` 都是热点，`read` 和 `typeScores` 分开调会算两遍。
     */
    fun readWithScores(patch: FloatArray): Pair<GlyphMatch, Map<Int, Float>> {
        val f = features(patch)
        var ink = 0.0
        for (v in f) ink += v * v
        if (sqrt(ink) < 0.5) return GlyphMatch(0, 0f) to emptyMap()

        val ranked = rank(f)
        val scores = LinkedHashMap<Int, Float>(ranked.size)
        for ((type, value) in ranked) scores[type] = value

        if (ranked.isEmpty() || ranked[0].second < MIN_SIMILARITY) {
            return GlyphMatch(0, 0f) to scores
        }
        val best = ranked[0].second
        val second = if (ranked.size > 1) ranked[1].second else 0f
        val conf = (0.20f + 0.55f * best + 1.4f * (best - second)).coerceIn(0f, 1f)
        return GlyphMatch(
            ranked[0].first,
            conf,
            if (ranked.size > 1) ranked[1].first else 0,
        ) to scores
    }

    private fun rank(features: FloatArray): List<Pair<Int, Float>> {
        var sq = 0.0
        for (v in features) sq += v * v
        val norm = sqrt(sq)
        if (norm == 0.0) return emptyList()

        val out = ArrayList<Pair<Int, Float>>(samples.size)
        for ((type, list) in samples) {
            var best = 0f
            for (s in list) {
                if (s.norm == 0f) continue
                var dot = 0f
                for (i in features.indices) dot += features[i] * s.feature[i]
                val sim = dot / (norm.toFloat() * s.norm)
                if (sim > best) best = sim
            }
            out.add(type to best)
        }
        out.sortByDescending { it.second }
        return out
    }

    companion object {
        const val GLYPH_SIZE = 24
        private const val CENTER_CROP = 0.14f
        private const val MIN_SIMILARITY = 0.42f

        // 实机截图实测：有棋子 face−stroke 113..158、暗像素占比 0.28..0.38；
        // 空格 19..49 / 0.17..0.23。空格若硬拉分位数会把木纹认成字。
        private const val MIN_CONTRAST = 70f
        private const val MIN_INK_RATIO = 0.24f
        private const val MAX_INK_RATIO = 0.60f

        private const val SRC_SIZE = TemplateSet.TPL_SIZE

        fun fromTemplates(templates: Map<Int, List<FloatArray>>): GlyphOcr {
            val map = LinkedHashMap<Int, MutableList<Sample>>()
            for ((piece, images) in templates) {
                val bucket = map.getOrPut(Pieces.typeOf(piece)) { ArrayList() }
                for (data in images) {
                    val f = features(data)
                    var sq = 0.0
                    for (v in f) sq += v * v
                    bucket.add(Sample(f, sqrt(sq).toFloat()))
                }
            }
            return GlyphOcr(map)
        }

        /** 提取 576 维（24×24）笔画特征，0..1；没有真实笔画时返回全 0。 */
        fun features(patch: FloatArray): FloatArray {
            val empty = FloatArray(GLYPH_SIZE * GLYPH_SIZE)
            if (patch.size != SRC_SIZE * SRC_SIZE) return empty

            val m = (SRC_SIZE * CENTER_CROP).toInt()
            val size = SRC_SIZE - 2 * m
            if (size <= 0) return empty

            val hist = IntArray(256)
            for (y in m until SRC_SIZE - m) {
                for (x in m until SRC_SIZE - m) {
                    val v = patch[y * SRC_SIZE + x].toInt().coerceIn(0, 255)
                    hist[v]++
                }
            }
            val face = quantile(hist, 0.55f).toFloat()
            val stroke = quantile(hist, 0.10f).toFloat()
            val contrast = face - stroke
            val span = maxOf(12f, contrast)

            val total = size * size
            val src = FloatArray(total)
            var ink = 0
            for (y in 0 until size) {
                for (x in 0 until size) {
                    val v = patch[(y + m) * SRC_SIZE + (x + m)]
                    src[y * size + x] = v
                    if (v < face - 0.5f * span) ink++
                }
            }
            val inkRatio = ink.toFloat() / total
            if (contrast < MIN_CONTRAST || inkRatio !in MIN_INK_RATIO..MAX_INK_RATIO) {
                return empty
            }

            val glyph = FloatArray(total) {
                ((face - src[it]) / span).coerceIn(0f, 1f)
            }
            return bilinear(glyph, size, size, GLYPH_SIZE, GLYPH_SIZE)
        }

        private fun quantile(hist: IntArray, q: Float): Int {
            var total = 0
            for (v in hist) total += v
            if (total == 0) return 0
            val target = total * q
            var acc = 0
            for (level in 0..255) {
                acc += hist[level]
                if (acc >= target) return level
            }
            return 255
        }

        /** 双线性缩放（对应 Python 的 Image.BILINEAR）。 */
        private fun bilinear(
            src: FloatArray, sw: Int, sh: Int, dw: Int, dh: Int,
        ): FloatArray {
            val out = FloatArray(dw * dh)
            if (sw <= 0 || sh <= 0) return out
            val scaleX = sw.toFloat() / dw
            val scaleY = sh.toFloat() / dh
            for (y in 0 until dh) {
                val sy = ((y + 0.5f) * scaleY - 0.5f).coerceIn(0f, (sh - 1).toFloat())
                val y0 = sy.toInt()
                val y1 = minOf(y0 + 1, sh - 1)
                val wy = sy - y0
                for (x in 0 until dw) {
                    val sx = ((x + 0.5f) * scaleX - 0.5f).coerceIn(0f, (sw - 1).toFloat())
                    val x0 = sx.toInt()
                    val x1 = minOf(x0 + 1, sw - 1)
                    val wx = sx - x0
                    val v00 = src[y0 * sw + x0]
                    val v01 = src[y0 * sw + x1]
                    val v10 = src[y1 * sw + x0]
                    val v11 = src[y1 * sw + x1]
                    val top = v00 + (v01 - v00) * wx
                    val bottom = v10 + (v11 - v10) * wx
                    out[y * dw + x] = top + (bottom - top) * wy
                }
            }
            return out
        }
    }
}
