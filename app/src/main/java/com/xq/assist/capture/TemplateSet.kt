package com.xq.assist.capture

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.xq.assist.core.Pieces
import kotlin.math.sqrt

/** 灰度工具（对应 Python 的 0.299R + 0.587G + 0.114B）。 */
object PixelMath {
    fun luminance(color: Int): Float {
        val r = (color shr 16) and 0xFF
        val g = (color shr 8) and 0xFF
        val b = color and 0xFF
        return 0.299f * r + 0.587f * g + 0.114f * b
    }

    fun luminanceInt(color: Int): Int {
        val r = (color shr 16) and 0xFF
        val g = (color shr 8) and 0xFF
        val b = color and 0xFF
        return (299 * r + 587 * g + 114 * b) / 1000
    }

    /**
     * 是否属于棋子那种「亮而偏暖」的木质圆盘。
     *
     * 判据：平均亮度 > 110 且 R−B > 40。JJ 棋盘的青灰石纹底、楚河汉界、
     * 坐标数字都远达不到这个温暖度，实测落在 0.00；棋子圆盘面积占比
     * ≥0.50（见 Recognizer.Sample.diskRatio）。
     */
    fun isWarmDisk(color: Int): Boolean {
        val r = (color shr 16) and 0xFF
        val g = (color shr 8) and 0xFF
        val b = color and 0xFF
        val bright = (r + g + b) / 3f
        return bright > 110f && (r - b) > 40
    }
}

/**
 * 棋子模板集（移植自 xq/capture/recognize.py 的 TemplateSet）。
 *
 * 每个兵种保留多张样本、取最大相似度：士/象、马/车 这类字形相近的棋子
 * 合并成一张后笔画被抹平，反而更容易混淆。
 */
class TemplateSet private constructor(
    private val templates: Map<Int, List<FloatArray>>,
    /** PC 端训练好的兵种分类器；模型缺失时为 null，识别自动回退模板路径。 */
    val net: PieceNet?,
) {
    private class Stats(val centered: FloatArray, val norm: Float)

    private val stats: Map<Int, List<Stats>> = templates.mapValues { (_, samples) ->
        samples.map { data ->
            var sum = 0.0
            for (v in data) sum += v
            val mean = (sum / data.size).toFloat()
            val centered = FloatArray(data.size) { data[it] - mean }
            var sq = 0.0
            for (v in centered) sq += v * v
            Stats(centered, sqrt(sq).toFloat())
        }
    }

    /** 14×14 降采样模板，仅用于定标粗搜（比 28×28 快约 4 倍）。 */
    private val fastStats: Map<Int, List<Stats>> = templates.mapValues { (_, samples) ->
        samples.map { data ->
            val small = downsample(data, TPL_SIZE, FAST_TPL_SIZE)
            var sum = 0.0
            for (v in small) sum += v
            val mean = (sum / small.size).toFloat()
            val centered = FloatArray(small.size) { small[it] - mean }
            var sq = 0.0
            for (v in centered) sq += v * v
            Stats(centered, sqrt(sq).toFloat())
        }
    }

    private val statList: List<Pair<Int, List<Stats>>> = stats.entries.map { it.key to it.value }

    val pieceCount: Int get() = templates.size
    val sampleCount: Int get() = templates.values.sumOf { it.size }

    /** 是否启用了神经网络分类器（回归自测会显示）。 */
    val hasNet: Boolean get() = net != null

    /**
     * 用内置模板图直接跑 MLP，验证权重解析/推理是否正常。
     *
     * 模板本身参与过训练，命中率通常 >90%；如果转换脚本的字节序或层布局
     * 写错，这里会立刻掉到随机水平（约 1/7 ≈ 14%）。
     *
     * @return (命中数, 总数)；模型未启用时返回 (0, 0)。
     */
    fun netSelfTest(): Pair<Int, Int> {
        val pieceNet = net ?: return 0 to 0
        var total = 0
        var hit = 0
        for ((piece, samples) in templates) {
            val expected = Pieces.typeOf(piece)
            for (sample in samples) {
                val vote = pieceNet.predict(sample) ?: continue
                total++
                if (vote.pieceType == expected) hit++
            }
        }
        return hit to total
    }

    /** 笔画级字形字典（懒加载，供整盘识别复用）。 */
    val glyphOcr: GlyphOcr by lazy { GlyphOcr.fromTemplates(templates) }

    data class Match(val piece: Int, val confidence: Float, val second: Int)

    /**
     * 一次算出「全棋子码得分」和「按兵种合并的得分」。
     *
     * 识别每格要同时用两者（bestMatch 判阵营前的兵种、typeScores 供融合）。
     * 分成两次调用会把 175 张模板的 NCC 跑两遍，满盘耗时翻倍。
     */
    fun scoreAll(patch: FloatArray): Pair<Map<Int, Float>, Map<Int, Float>> {
        val n = patch.size
        if (n == 0) return emptyMap<Int, Float>() to emptyMap()
        var sum = 0.0
        for (v in patch) sum += v
        val mean = (sum / n).toFloat()
        val centered = FloatArray(n) { patch[it] - mean }
        var sq = 0.0
        for (v in centered) sq += v * v
        val norm = sqrt(sq)
        if (norm == 0.0) return emptyMap<Int, Float>() to emptyMap()

        val pieces = LinkedHashMap<Int, Float>(statList.size)
        val merged = LinkedHashMap<Int, Float>(7)
        for ((piece, list) in statList) {
            var best = -1f
            for (s in list) {
                if (s.norm == 0f) continue
                var dot = 0f
                for (i in 0 until n) dot += centered[i] * s.centered[i]
                val sim = dot / (norm.toFloat() * s.norm)
                if (sim > best) best = sim
            }
            pieces[piece] = best
            val kind = Pieces.typeOf(piece)
            if (best > (merged[kind] ?: -1f)) merged[kind] = best
        }
        return pieces to merged
    }

    /** 按兵种合并的 NCC 得分（红黑同兵种取最大），供概率融合使用。 */
    fun typeScores(patch: FloatArray): Map<Int, Float> = scoreAll(patch).second

    /**
     * 模板匹配，返回 (棋子码, 置信度, 次优棋子码)。
     *
     * 绝对相似度门槛比「最优 vs 次优」更重要：棋盘木纹之类的假棋子与任何
     * 模板的 NCC 都很低。`allowWeak=true` 时低于门槛也返回最高分候选，
     * 交给 OCR/颜色再判断——否则大字棋子会被整盘读空。
     */
    fun bestMatch(
        patch: FloatArray,
        allowWeak: Boolean = false,
        pieceScores: Map<Int, Float>? = null,
    ): Match {
        val n = patch.size
        if (n == 0) return Match(Pieces.EMPTY, 0f, Pieces.EMPTY)

        var sum = 0.0
        for (v in patch) sum += v
        val mean = (sum / n).toFloat()
        val centered = FloatArray(n) { patch[it] - mean }
        var sq = 0.0
        for (v in centered) sq += v * v
        val norm = sqrt(sq)
        if (norm == 0.0) return Match(Pieces.EMPTY, 0f, Pieces.EMPTY)

        val scores: MutableList<Pair<Int, Float>> = if (pieceScores != null) {
            // 调用方已算好（scoreAll），这里不再重复跑 175 张模板的 NCC。
            ArrayList(pieceScores.entries.map { it.key to it.value })
        } else {
            val out = ArrayList<Pair<Int, Float>>(statList.size)
            for ((piece, list) in statList) {
                var best = -1f
                for (s in list) {
                    if (s.norm == 0f) continue
                    var dot = 0f
                    for (i in 0 until n) dot += centered[i] * s.centered[i]
                    val sim = dot / (norm.toFloat() * s.norm)
                    if (sim > best) best = sim
                }
                out.add(piece to best)
            }
            out
        }
        if (scores.isEmpty()) return Match(Pieces.EMPTY, 0f, Pieces.EMPTY)

        scores.sortByDescending { it.second }
        var bestPiece = scores[0].first
        var bestScore = scores[0].second

        // 定标差几像素时字形整体错位 2px 左右，细笔画的 NCC 会断崖下跌
        // （实测同一枚红兵偏 2px 从 1.00 掉到 0.12）。可疑格把取样图平移
        // ±2px 重比一遍：对回来就能恢复判别力，且必须够可信才采纳。
        if (bestScore < SHIFT_SEARCH_BELOW && n == TPL_SIZE * TPL_SIZE) {
            val base = scores.toList()
            for ((varCentered, varNorm) in shiftedVariants(patch)) {
                for (i in scores.indices) {
                    val list = stats[scores[i].first] ?: continue
                    var best = scores[i].second
                    for (s in list) {
                        if (s.norm == 0f) continue
                        var dot = 0f
                        for (j in 0 until n) dot += varCentered[j] * s.centered[j]
                        val sim = dot / (varNorm * s.norm)
                        if (sim > best) best = sim
                    }
                    scores[i] = scores[i].first to best
                }
            }
            if (scores.maxOf { it.second } >= SHIFT_ACCEPT_MIN) {
                scores.sortByDescending { it.second }
                bestPiece = scores[0].first
                bestScore = scores[0].second
            } else {
                scores.clear()
                scores.addAll(base)
            }
        }

        val secondPiece = if (scores.size > 1) scores[1].first else Pieces.EMPTY
        val secondScore = if (scores.size > 1) scores[1].second else 0f

        if (bestScore < NCC_MIN) {
            return if (allowWeak) {
                Match(bestPiece, 0f, secondPiece)
            } else {
                Match(Pieces.EMPTY, 0f, Pieces.EMPTY)
            }
        }

        val margin = bestScore - maxOf(secondScore, 0f)
        val conf = (0.35f + 0.45f * bestScore + 1.5f * margin).coerceIn(0f, 1f)
        return Match(bestPiece, conf, secondPiece)
    }

    /**
     * 14×14 降采样模板的最高 NCC，仅用于定标粗搜。
     *
     * 不需要知道具体兵种；返回全兵种全样本的最高相似度。
     */
    fun fastBestScore(patch: FloatArray): Float {
        if (fastStats.isEmpty()) return 0f
        val n = patch.size
        if (n != FAST_TPL_SIZE * FAST_TPL_SIZE) return 0f
        var sum = 0.0
        for (v in patch) sum += v
        val mean = (sum / n).toFloat()
        val centered = FloatArray(n) { patch[it] - mean }
        var sq = 0.0
        for (v in centered) sq += v * v
        val norm = sqrt(sq)
        if (norm == 0.0) return 0f

        var best = -1f
        for (list in fastStats.values) {
            for (s in list) {
                if (s.norm == 0f) continue
                var dot = 0f
                for (i in 0 until n) dot += centered[i] * s.centered[i]
                val sim = dot / (norm.toFloat() * s.norm)
                if (sim > best) best = sim
            }
        }
        return maxOf(0f, best)
    }

    companion object {
        /** 模板比较的归一化尺寸。 */
        const val TPL_SIZE = 28

        /** 定标粗搜用的降采样尺寸。 */
        const val FAST_TPL_SIZE = 14

        /** 绝对 NCC 门槛；正确棋子实测 0.38–0.60，木纹假棋子通常 <0.30。 */
        const val NCC_MIN = 0.30f

        /** 正常匹配分低于此值时，做 ±2px 平移重比。 */
        const val SHIFT_SEARCH_BELOW = 0.55f

        /** 平移后的最高分必须达到此门槛才采纳（平移取最大值会抬高木纹分数）。 */
        const val SHIFT_ACCEPT_MIN = 0.50f

        /** 平移步长（28×28 归一化图上），覆盖 5–10px 的定标偏差。 */
        private val SHIFT_STEPS = intArrayOf(-2, 0, 2)

        /** 取样图的平移版本（中心化 + 范数），跳过零位移。 */
        private fun shiftedVariants(patch: FloatArray): List<Pair<FloatArray, Float>> {
            val size = TPL_SIZE
            val out = ArrayList<Pair<FloatArray, Float>>(8)
            for (dx in SHIFT_STEPS) {
                for (dy in SHIFT_STEPS) {
                    if (dx == 0 && dy == 0) continue
                    val shifted = FloatArray(size * size)
                    for (y in 0 until size) {
                        val sy = (y - dy).coerceIn(0, size - 1) * size
                        for (x in 0 until size) {
                            val sx = (x - dx).coerceIn(0, size - 1)
                            shifted[y * size + x] = patch[sy + sx]
                        }
                    }
                    var sum = 0.0
                    for (v in shifted) sum += v
                    val mean = (sum / shifted.size).toFloat()
                    val centered = FloatArray(shifted.size) { shifted[it] - mean }
                    var sq = 0.0
                    for (v in centered) sq += v * v
                    val norm = sqrt(sq).toFloat()
                    if (norm > 0f) out.add(centered to norm)
                }
            }
            return out
        }

        /** 双线性缩放（对应 Python 模板的 LANCZOS 降采样）。 */
        private fun downsample(src: FloatArray, sw: Int, dw: Int): FloatArray {
            val sh = src.size / sw
            val dh = dw
            val out = FloatArray(dw * dh)
            val sx = sw.toFloat() / dw
            val sy = sh.toFloat() / dh
            for (y in 0 until dh) {
                val fy = ((y + 0.5f) * sy - 0.5f).coerceIn(0f, (sh - 1).toFloat())
                val y0 = fy.toInt()
                val y1 = minOf(y0 + 1, sh - 1)
                val wy = fy - y0
                for (x in 0 until dw) {
                    val fx = ((x + 0.5f) * sx - 0.5f).coerceIn(0f, (sw - 1).toFloat())
                    val x0 = fx.toInt()
                    val x1 = minOf(x0 + 1, sw - 1)
                    val wx = fx - x0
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

        /** 从 assets 加载模板（文件名 `<code>_<n>.png` 或 `<code>.png`）。 */
        fun load(assets: AssetManager, dir: String = "templates"): TemplateSet {
            val map = LinkedHashMap<Int, MutableList<FloatArray>>()
            val files = try {
                assets.list(dir) ?: emptyArray()
            } catch (t: Throwable) {
                emptyArray()
            }
            for (name in files.sorted()) {
                if (!name.endsWith(".png", ignoreCase = true)) continue
                val code = name.substringBeforeLast('.').substringBefore('_')
                if (code.length != 2) continue
                val piece = try {
                    Pieces.pieceFromCode(code)
                } catch (t: Throwable) {
                    continue
                }
                val data = loadGray(assets, "$dir/$name") ?: continue
                map.getOrPut(piece) { ArrayList() }.add(data)
            }
            return TemplateSet(map, PieceNet.load(assets))
        }

        /** 按游戏来源加载它自己的模板目录。 */
        fun load(assets: AssetManager, source: GameSource): TemplateSet =
            load(assets, source.templateDir)

        /**
         * 某来源的模板是否已经就位（assets 里至少有模板图）。
         *
         * JJ 象棋的模板需要从实机截图另切一套；还没切时不能悄悄退回天天象棋的
         * 模板——两套棋子画法完全不同，硬套只会读出一盘乱子。
         */
        fun available(assets: AssetManager, source: GameSource): Boolean {
            val files = try {
                assets.list(source.templateDir) ?: emptyArray()
            } catch (t: Throwable) {
                return false
            }
            return files.any { it.endsWith(".png", ignoreCase = true) }
        }

        private fun loadGray(assets: AssetManager, path: String): FloatArray? {
            val decoded = try {
                assets.open(path).use { BitmapFactory.decodeStream(it) }
            } catch (t: Throwable) {
                null
            } ?: return null

            val argb = if (decoded.config == Bitmap.Config.ARGB_8888) {
                decoded
            } else {
                decoded.copy(Bitmap.Config.ARGB_8888, false) ?: return null
            }
            val scaled = if (argb.width == TPL_SIZE && argb.height == TPL_SIZE) {
                argb
            } else {
                Bitmap.createScaledBitmap(argb, TPL_SIZE, TPL_SIZE, true)
            }
            val px = IntArray(TPL_SIZE * TPL_SIZE)
            scaled.getPixels(px, 0, TPL_SIZE, 0, 0, TPL_SIZE, TPL_SIZE)
            return FloatArray(px.size) { PixelMath.luminance(px[it]) }
        }
    }
}
