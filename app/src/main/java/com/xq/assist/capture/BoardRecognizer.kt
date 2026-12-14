package com.xq.assist.capture

import android.graphics.Bitmap

/**
 * 整盘识别的薄入口：转调 [TemplateDetector.recognize]，产出 [Recognition]。
 *
 * 历史上这一层是为了与另一套端的调用入口保持同名而保留的适配壳；识别算法
 * （阵营聚类、180° 翻转、象马仲裁、超量/非法位置修复、增量复用）全部在
 * [Recognizer] 内部完成，这里不重复任何修复，只做参数透传与哨兵归一。
 */
object BoardRecognizer {

    /**
     * 识别整盘。
     *
     * @param detector 已加载模板的检测器
     * @param calibration 归格用的定标；网格偏差过大时 detector 会自动精修
     * @param playerSide 我执方（[AnalysisSide.AUTO] 表示自动）
     * @param forcedSide 强制轮走方（[AnalysisSide.AUTO] 表示自动）
     */
    fun recognize(
        bitmap: Bitmap,
        calibration: Calibration,
        detector: TemplateDetector,
        playerSide: Int = AnalysisSide.AUTO,
        forcedSide: Int = AnalysisSide.AUTO,
        checkScene: Boolean = true,
        prior: Recognition? = null,
    ): Recognition = detector.recognize(
        bitmap,
        calibration,
        playerSide = normaliseSide(playerSide),
        forcedSide = normaliseSide(forcedSide),
        checkScene = checkScene,
        prior = prior,
    )

    /**
     * 把外部的 AUTO 哨兵统一到 [Recognizer.SIDE_AUTO]。
     *
     * 目前 [AnalysisSide.AUTO] 与 [Recognizer.SIDE_AUTO] 都是 -1，本函数实际是
     * 恒等转换；保留它是为了让两个哨兵来源在语义上仍显式对齐，避免将来某一侧
     * 改值时静默错位。
     */
    private fun normaliseSide(side: Int): Int =
        if (side == AnalysisSide.AUTO) Recognizer.SIDE_AUTO else side
}

/** 轮走方/执子方的「自动」哨兵，避免与 Recognizer 的常量重复定义。 */
object AnalysisSide {
    const val AUTO = -1
}

/** 轮走方推断结果。与 Recognizer 内部结构一致，方便调用方复用。 */
data class SideGuess(val side: Int, val reason: String)
