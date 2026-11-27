package com.xq.assist.capture

import android.graphics.Bitmap
import com.xq.assist.core.Board
import com.xq.assist.core.Fen
import com.xq.assist.core.Rules
import kotlin.math.abs
import kotlin.math.min

/**
 * 定标自动精修（移植自 PC 端 xq/capture/calibration.py 的最新流程）。
 *
 * 用户点两个角点必然偏 5–15px，而定标偏 5px 就可能把黑车读成邻格黑马。
 * 现在的顺序是（2026-11 重构，满盘从 5–15 秒降到约 2–5 秒）：
 *
 * 1. 直接对输入定标做**四边快速抛光**（14×14，最便宜，多数点偏直接救回）；
 * 2. 不达标再做 **±32px 快速粗搜 + 抛光**（跨页面 20–40px 偏移）；
 * 3. 仍不达标才从当前最佳做一次小范围（±6px、步长 2、最多 24 个候选）
 *    全分辨率细搜，修 2–4px 残差；
 * 4. 全程受 [maxSeconds] 与 [shouldCancel] 约束。
 *
 * 判据始终是：局面合法 + 对齐平均置信度 ≥0.97、无低置信格。
 * **对齐置信度不含 NN**：NN 在半对齐网格上仍可能很自信。
 */
object CalibrationRefiner {

    const val REFINE_MIN_CONF = 0.97f
    const val REFINE_TARGET_CONF = 0.99f
    const val DEFAULT_MAX_SECONDS = 15.0

    data class Result(val calibration: Calibration, val reason: String?)

    /**
     * 当前精修使用的判空阈值。
     *
     * 精修的调用链很深（refine → search/fastSeed/fastPolish → evaluate/
     * fastAlignment），逐个透传参数会把 8 个私有函数的签名都改一遍。
     * 精修本身是单线程串行的，用 ThreadLocal 传这一个数值最省事。
     */
    private val emptyThreshold = ThreadLocal.withInitial<Float> { 0.08f }

    /** 当前精修使用的取样半径（必须与切模板时一致，见 GameSource.sampleRadius）。 */
    private val sampleRadius = ThreadLocal.withInitial<Float> { 0.34f }

    /** 当前精修对应的游戏来源；判空/取样/融合参数全部由它带出。 */
    private val source = ThreadLocal.withInitial<GameSource> { GameSource.TIAN_TIAN }

    private class Evaluation(
        val count: Int,
        val mean: Float,
        val low: Int,
        val quality: Float,
        val reason: String?,
        val calibration: Calibration,
    )

    fun refine(
        image: Bitmap,
        start: Calibration,
        templates: TemplateSet,
        maxCandidates: Int = 24,
        maxSeconds: Double = DEFAULT_MAX_SECONDS,
        shouldCancel: (() -> Boolean)? = null,
        source: GameSource = GameSource.TIAN_TIAN,
    ): Result {
        this.source.set(source)
        emptyThreshold.set(source.emptyDarkRatioMax)
        sampleRadius.set(source.sampleRadius)
        val deadline = System.nanoTime() +
            (maxSeconds * 1_000_000_000.0).toLong()

        var cancelledFlag = false
        fun isCancelled(): Boolean {
            if (!cancelledFlag && shouldCancel?.invoke() == true) cancelledFlag = true
            if (!cancelledFlag && System.nanoTime() >= deadline) cancelledFlag = true
            return cancelledFlag
        }

        fun timeoutReason(): String =
            if (shouldCancel?.invoke() == true) "已取消自动微调"
            else "自动微调超时，请手动微调或点两点"

        var best = evaluate(image, start, templates)
        if (best.reason == null) return Result(start, null)
        if (isCancelled()) return Result(start, timeoutReason())

        /** 评估一个候选并更新最佳解；返回它是否已达标。 */
        fun adopt(candidate: Calibration): Boolean {
            if (candidate == start) return false
            val evaluated = evaluate(image, candidate, templates)
            if (evaluated.quality > best.quality) best = evaluated
            return evaluated.reason == null
        }

        // 1) 先对输入定标做四边快速抛光。最便宜，实测点偏 5–15px 多数能直接救回。
        val polished = fastPolish(image, start, templates, deadline) { isCancelled() }
        if (polished != null && adopt(polished)) return Result(polished, null)
        if (isCancelled()) return Result(best.calibration, timeoutReason())

        // 2) 跨页面旧定标可能差 20–40px：快速粗搜 + 抛光，再交给全分辨率校验。
        val seed = fastSeed(image, start, templates, deadline = deadline) { isCancelled() }
        if (seed != null && seed != start) {
            // 抛光可能「无变化」返回 null；种子本身也必须做一次全分辨率校验，
            // 否则已经达标的种子会被跳过，白白走到更慢的最终搜索。
            val polishedSeed = fastPolish(image, seed, templates, deadline) { isCancelled() }
                ?: seed
            if (adopt(polishedSeed)) {
                return Result(polishedSeed, null)
            }
        }
        if (isCancelled()) return Result(best.calibration, timeoutReason())

        // 3) 仍差一点：从当前最佳做一次小范围全分辨率细搜，修 2–4px 残差。
        val searched = search(
            image = image,
            start = best.calibration,
            templates = templates,
            budget = maxCandidates.coerceIn(8, 40),
            shift = 6,
            step = 2,
            deadline = deadline,
            shouldCancel = { isCancelled() },
        )
        if (searched.quality > best.quality) best = searched
        if (searched.reason == null) return Result(searched.calibration, null)

        if (best.reason == null) return Result(best.calibration, null)
        return Result(best.calibration, if (isCancelled()) timeoutReason() else best.reason)
    }

    // ---------------------------------------------------------------- 搜索

    private fun search(
        image: Bitmap,
        start: Calibration,
        templates: TemplateSet,
        budget: Int,
        shift: Int,
        step: Int,
        deadline: Long,
        shouldCancel: (() -> Boolean)?,
    ): Evaluation {
        val w = image.width
        val h = image.height
        val tried = HashSet<String>()

        fun isCancelled(): Boolean =
            shouldCancel?.invoke() == true || System.nanoTime() >= deadline

        fun variant(base: Calibration, dl: Int, dt: Int, dr: Int, db: Int): Calibration =
            Calibration(
                left = base.left + dl.toFloat() / w,
                right = base.right + dr.toFloat() / w,
                top = base.top + dt.toFloat() / h,
                bottom = base.bottom + db.toFloat() / h,
                imageWidth = w,
                imageHeight = h,
            )

        fun key(c: Calibration): String {
            val l = Math.round(c.left * w)
            val t = Math.round(c.top * h)
            val r = Math.round(c.right * w)
            val b = Math.round(c.bottom * h)
            return "$l,$t,$r,$b"
        }

        var best = evaluate(image, start, templates)
        if (best.reason == null || isCancelled()) return best

        /** 评估一个候选；返回 (是否达标, 平均置信度)。 */
        fun consider(base: Calibration, dl: Int, dt: Int, dr: Int, db: Int): Pair<Boolean, Float>? {
            if (isCancelled() || tried.size >= budget) return null
            val candidate = variant(base, dl, dt, dr, db)
            if (!tried.add(key(candidate))) return null
            if (!candidate.isPlausible()) return null
            val evaluated = evaluate(image, candidate, templates)
            if (evaluated.quality > best.quality) best = evaluated
            return (evaluated.reason == null) to evaluated.mean
        }

        val coarse = (-shift..shift step step).sortedBy { abs(it) }
        var hit = false

        // 第一轮：整体平移（用户点偏时两端通常同向）
        outer@ for (dy in coarse) {
            for (dx in coarse) {
                if (dx == 0 && dy == 0) continue
                if (consider(start, dx, dy, dx, dy)?.first == true) {
                    hit = true
                    break@outer
                }
                if (tried.size >= budget || isCancelled()) break@outer
            }
        }

        // 第二轮：以当前最佳为基准单独调右下角，修格宽/格高的累积误差
        if (!hit && !isCancelled()) {
            val span = min(12, shift)
            val offsets = listOf(-span, -span / 2, 0, span / 2, span).sortedBy { abs(it) }
            val base = best.calibration
            outer2@ for (db in offsets) {
                for (dr in offsets) {
                    if (dr == 0 && db == 0) continue
                    if (consider(base, 0, 0, dr, db)?.first == true) {
                        hit = true
                        break@outer2
                    }
                    if (tried.size >= budget || isCancelled()) break@outer2
                }
            }
        }

        // 达标后也要继续爬：「合法 + 0.97」可能还差 2–3px，而黑象/黑马只差 0.02
        var stop = false
        for (round in 0 until 2) {
            if (isCancelled()) break
            val snapshot = best.calibration
            for (off in intArrayOf(-1, 1, -2, 2, -3, 3)) {
                for (mode in 0 until 3) {
                    if (tried.size >= budget || isCancelled()) {
                        stop = true
                        break
                    }
                    val result = when (mode) {
                        0 -> consider(snapshot, 0, 0, off, 0)
                        1 -> consider(snapshot, 0, 0, 0, off)
                        else -> consider(snapshot, off, off, off, off)
                    }
                    if (result == null) continue
                    if (result.first || result.second >= REFINE_TARGET_CONF) {
                        stop = true
                        break
                    }
                }
                if (stop) break
            }
            if (stop) break
        }

        // 单轴爬山会卡局部最优：右下角常常需要 x/y 同时微调
        if (!stop && !isCancelled()) {
            val snapshot = best.calibration
            outer3@ for (dr in -3..3) {
                for (db in intArrayOf(-2, 0, 2)) {
                    if (tried.size >= budget || isCancelled()) break@outer3
                    val result = consider(snapshot, 0, 0, dr, db) ?: continue
                    if (result.first || result.second >= REFINE_TARGET_CONF) break@outer3
                }
            }
        }

        return best
    }

    private fun evaluate(
        image: Bitmap, calibration: Calibration, templates: TemplateSet,
    ): Evaluation {
        val recognition = try {
            // 精修候选共用同一帧，场景亮度检查在调用方已经做过，没必要每个
            // 候选都重读整块棋盘（满盘约 70 万像素）。
            Recognizer.recognize(
                image, calibration, templates,
                checkScene = false,
                emptyDarkRatioMax = emptyThreshold.get(),
                sampleRadius = sampleRadius.get(),
                usePieceNet = source.get().usePieceNet,
                minDiskRatio = if (source.get().requireWarmDisk) {
                    source.get().minDiskRatio
                } else {
                    0f
                },
            )
        } catch (t: Throwable) {
            return Evaluation(0, 0f, 0, 0f, "识别异常：${t.message}", calibration)
        }
        val occupied = recognition.occupied()
        if (occupied.isEmpty()) {
            return Evaluation(0, 0f, 0, 0f, "只识别出 0 个棋子（取样全落空了）", calibration)
        }

        val count = occupied.size
        // 定标对齐必须用 NCC+OCR 的对齐置信度：NN 的 softmax 在偏 5px 的
        // 半对齐网格上仍可能很高，拿它判断会把半对齐网格当成好网格。
        val scores = recognition.alignmentScores()
        val mean = if (scores.isNotEmpty()) {
            scores.sum() / scores.size
        } else {
            occupied.sumOf { it.confidence.toDouble() }.toFloat() / count
        }
        val low = scores.count { it < 0.55f }

        // 棋子数也计分：只对上 11 个子即使平均更高，也不该赢过 32 子略低的网格
        var quality = mean + 0.01f * min(count, 32) - 0.05f * low
        if (recognition.issues.isNotEmpty()) quality -= 0.60f

        val reason = when {
            recognition.issues.isNotEmpty() -> recognition.issues.first()
            count < 3 -> "只识别出 $count 个棋子"
            !Fen.isPlayablePosition(recognition.board) -> "局面非法（缺将/帅或将帅照面）"
            mean < REFINE_MIN_CONF || low > 0 ->
                "网格还没真正对齐（平均置信度 ${String.format(java.util.Locale.US, "%.2f", mean)}、低置信 $low 格）"
            else -> null
        }
        return Evaluation(count, mean, low, quality, reason, calibration)
    }

    // ---------------------------------------------------------------- 快速粗搜

    /** 用 14×14 模板快速评估对齐程度：返回 (综合分, 子数, 平均相似度)。 */
    private fun fastAlignment(
        image: Bitmap, calibration: Calibration, templates: TemplateSet,
    ): Triple<Float, Int, Float> {
        val w = image.width
        val h = image.height
        val (cw, ch) = calibration.cellSize(w, h)
        val radius = min(cw, ch) * sampleRadius.get()
        val size = TemplateSet.FAST_TPL_SIZE

        var sum = 0.0
        var count = 0
        for (y in 0 until Board.ROWS) {
            for (x in 0 until Board.COLS) {
                val (cx, cy) = calibration.point(x, y, w, h)
                // 一次取样同时拿到判空结果与灰度 patch：过去 isCellEmpty 和
                // patchAt 各调一次 sample()，同一块像素被读两遍。
                val (empty, patch) = Recognizer.probeCell(
                    image, cx, cy, radius, size,
                    emptyThreshold.get(),
                    if (source.get().requireWarmDisk) source.get().minDiskRatio else 0f,
                )
                if (empty || patch == null) continue
                sum += templates.fastBestScore(patch)
                count++
            }
        }
        val mean = if (count > 0) (sum / count).toFloat() else 0f
        val score = mean + 0.005f * min(count, 32)
        return Triple(score, count, mean)
    }

    /**
     * 在 ±32px 范围内用快速分数找种子。
     *
     * 跨页面沿用旧定标差 20–30px 时，全分辨率搜索的 ±14px 够不到；先用
     * 14×14 模板做一次便宜的大范围搜索，把种子拉进 ±8px 再精修。
     */
    private fun fastSeed(
        image: Bitmap,
        calibration: Calibration,
        templates: TemplateSet,
        limit: Int = 0,
        deadline: Long = Long.MAX_VALUE,
        shouldCancel: (() -> Boolean)? = null,
    ): Calibration? {
        val w = image.width
        val h = image.height
        val cache = HashMap<String, Pair<Triple<Float, Int, Float>, Calibration>>()

        fun stopped(): Boolean =
            shouldCancel?.invoke() == true || System.nanoTime() >= deadline

        fun make(base: Calibration, dl: Int, dt: Int, dr: Int, db: Int): Calibration =
            Calibration(
                left = base.left + dl.toFloat() / w,
                right = base.right + dr.toFloat() / w,
                top = base.top + dt.toFloat() / h,
                bottom = base.bottom + db.toFloat() / h,
                imageWidth = w,
                imageHeight = h,
            )

        fun key(c: Calibration): String = "${Math.round(c.left * w)}," +
            "${Math.round(c.top * h)},${Math.round(c.right * w)},${Math.round(c.bottom * h)}"

        fun score(c: Calibration): Pair<Triple<Float, Int, Float>, Calibration> {
            val k = key(c)
            return cache.getOrPut(k) { fastAlignment(image, c, templates) to c }
        }

        val seed = score(calibration)
        // 按棋子数自适应：满盘一次粗搜要几十秒，只取 1 个种子、2 轮下降即可；
        // 残局子少、单次评估便宜，用 3 个种子 3 轮提高稳定性。
        val fullBoard = seed.first.second > 16
        val nStarts = if (fullBoard) 1 else 3
        val rounds = if (fullBoard) 2 else 3
        val budget = when {
            limit > 0 -> limit
            fullBoard -> 220
            else -> 420
        }

        val coarse = intArrayOf(-32, -24, -16, -8, 8, 16, 24, 32)
        for (dy in coarse) {
            if (stopped() || cache.size >= budget) break
            for (dx in coarse) {
                if (stopped() || cache.size >= budget) break
                val candidate = make(calibration, dx, dy, dx, dy)
                if (candidate.isPlausible()) score(candidate)
            }
        }

        val starts = cache.values.sortedByDescending { it.first.first }.take(nStarts)
        for ((_, start) in starts) {
            if (stopped()) break
            var base = start
            for (round in 0 until rounds) {
                if (stopped()) break
                var improved = false
                for (edge in 0 until 4) {
                    if (stopped()) break
                    var bestEdge = score(base)
                    for (off in coarse) {
                        val args = IntArray(4)
                        args[edge] = off
                        val candidate = make(base, args[0], args[1], args[2], args[3])
                        if (!candidate.isPlausible()) continue
                        val item = score(candidate)
                        if (item.first.first > bestEdge.first.first) bestEdge = item
                    }
                    if (bestEdge.second !== base) {
                        base = bestEdge.second
                        improved = true
                    }
                    if (cache.size >= budget) break
                }
                if (!improved || cache.size >= budget) break
            }
            if (cache.size >= budget) break
        }

        val best = cache.values.maxByOrNull { it.first.first } ?: return null
        return if (best.first.first > seed.first.first) best.second else null
    }

    /** 用快速分数做 1–8px 的四边微调，修「已达标但还差几像素」的残差。 */
    private fun fastPolish(
        image: Bitmap,
        calibration: Calibration,
        templates: TemplateSet,
        deadline: Long = Long.MAX_VALUE,
        shouldCancel: (() -> Boolean)? = null,
    ): Calibration? {
        val w = image.width
        val h = image.height
        val cache = HashMap<String, Pair<Float, Calibration>>()

        fun stopped(): Boolean =
            shouldCancel?.invoke() == true || System.nanoTime() >= deadline

        fun make(base: Calibration, dl: Int, dt: Int, dr: Int, db: Int): Calibration =
            Calibration(
                left = base.left + dl.toFloat() / w,
                right = base.right + dr.toFloat() / w,
                top = base.top + dt.toFloat() / h,
                bottom = base.bottom + db.toFloat() / h,
                imageWidth = w,
                imageHeight = h,
            )

        fun key(c: Calibration): String = "${Math.round(c.left * w)}," +
            "${Math.round(c.top * h)},${Math.round(c.right * w)},${Math.round(c.bottom * h)}"

        fun score(c: Calibration): Pair<Float, Calibration> {
            val k = key(c)
            return cache.getOrPut(k) { fastAlignment(image, c, templates).first to c }
        }

        var base = calibration
        var changed = false
        for (round in 0 until 2) {
            if (stopped()) break
            var improved = false
            for (edge in 0 until 4) {
                if (stopped()) break
                var bestEdge = score(base)
                for (off in intArrayOf(-8, -6, -4, -2, 2, 4, 6, 8)) {
                    val args = IntArray(4)
                    args[edge] = off
                    val candidate = make(base, args[0], args[1], args[2], args[3])
                    if (!candidate.isPlausible()) continue
                    val item = score(candidate)
                    if (item.first > bestEdge.first) bestEdge = item
                }
                if (bestEdge.second !== base) {
                    base = bestEdge.second
                    improved = true
                    changed = true
                }
            }
            if (!improved) break
        }
        return if (changed) base else null
    }
}
