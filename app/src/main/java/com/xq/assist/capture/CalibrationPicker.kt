package com.xq.assist.capture

import android.graphics.Bitmap
import kotlin.math.max
import kotlin.math.min

/**
 * 在已保存的多份定标里挑一份最适合当前画面的。
 *
 * 只按分辨率取第一份会踩两个坑：跨页面误用（棋盘差 20–50px）、把平均置信度
 * 0.958 的半对齐网格固化下来。这里对每份候选跑一次识别，按 PC 端的指标
 * 打分：棋子数、对齐平均置信度、低置信格、是否报错。
 */
object CalibrationPicker {

    /** 认定「像素级对齐」的最低平均对齐置信度。 */
    const val ALIGNED_MEAN = 0.97f

    data class Candidate(
        val calibration: Calibration,
        val recognition: Recognition,
        val count: Int,
        val mean: Float,
        val low: Int,
        val weak: Int,
        val quality: Float,
        val usable: Boolean,
    ) {
        /**
         * 「像素级对齐」只由对齐置信度和网格自检决定。
         *
         * **不再要求 `issues` 为空**：`issues` 里经常只是「多余的马已丢弃」这类
         * 已经被超量修正处理干净的良性提示，棋盘本身是对的；把它算成「未对齐」
         * 会让每次分析都误判成需要自动校正网格。
         */
        val aligned: Boolean
            get() = usable &&
                mean >= ALIGNED_MEAN &&
                !recognition.misaligned
    }

    /**
     * 逐份识别打分。命中「可用 + 已像素级对齐」时提前结束，避免每次都跑满。
     */
    fun evaluate(
        image: Bitmap,
        calibrations: List<Calibration>,
        templates: TemplateSet,
        playerSide: Int = Recognizer.SIDE_AUTO,
        forcedSide: Int = Recognizer.SIDE_AUTO,
        source: GameSource = GameSource.TIAN_TIAN,
    ): List<Candidate> {
        val out = ArrayList<Candidate>(calibrations.size)
        for (calibration in calibrations) {
            // 必须保留场景检查：OverlayService 用这里的 issues 做「偏暗/遮挡」
            // 提前阻断（精修也救不回被弹窗压暗的画面，不该白跑 8 秒）。
            // 关掉它会让那条阻断静默失效。
            val recognition = source.recognize(
                image, calibration, templates, playerSide, forcedSide,
            )
            val candidate = score(calibration, recognition)
            out.add(candidate)
            if (candidate.aligned) break
        }
        return out
    }

    fun score(calibration: Calibration, recognition: Recognition): Candidate {
        val occupied = recognition.occupied()
        val count = occupied.size
        val scores = recognition.alignmentScores()
        val mean = if (scores.isNotEmpty()) {
            scores.sum() / scores.size
        } else {
            occupied.sumOf { it.confidence.toDouble() }.toFloat() / max(1, count)
        }
        val low = scores.count { it < 0.55f }
        val weak = scores.count { it <= 0.20f + 1e-6f }
        val hasIssues = recognition.issues.isNotEmpty()

        val quality = mean + 0.01f * min(count, 32) - 0.05f * low -
            (if (hasIssues) 0.60f else 0f)
        val usable = count in 1..36 &&
            mean >= 0.55f &&
            weak <= max(4, count / 4)

        return Candidate(
            calibration = calibration,
            recognition = recognition,
            count = count,
            mean = mean,
            low = low,
            weak = weak,
            quality = quality,
            usable = usable,
        )
    }

    /** 优先返回可用的最高分；没有可用候选时返回总分最高的一份。 */
    fun best(candidates: List<Candidate>): Candidate? {
        if (candidates.isEmpty()) return null
        val usable = candidates.filter { it.usable }.maxByOrNull { it.quality }
        return usable ?: candidates.maxByOrNull { it.quality }
    }
}
