package com.xq.assist.capture

import android.graphics.Bitmap

/**
 * 整盘识别适配壳：保留 Yolo 端的 [YoloRecognizer] 入口，内部转调本项目的
 * [Recognizer]（模板 NCC + 笔画 OCR + MLP）。
 *
 * 产出与原模板匹配版**完全相同的 [Recognition] 结构**，所以悬浮层、分析流程
 * 那边一行都不用改 —— 只是把「怎么识别」换掉了。
 *
 * ## 为什么不再重做一遍规则修复
 *
 * Yolo 端在 [YoloRecognizer] 里做了三遍修复（朝向归一化 / 位置合法性 /
 * 子力上限 / 楚河低置信卒）。本项目的 [Recognizer] 内部**已经完整做过**
 * 阵营聚类、180° 翻转、象马仲裁、超量修复与自检，这里再补一遍只会让两次
 * 纠正互相打架，所以只做字段映射。
 */
object YoloRecognizer {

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
        detector: YoloDetector,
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

    /** 把 Yolo 端的 SIDE_AUTO（-1）统一到 Recognizer 的哨兵。 */
    private fun normaliseSide(side: Int): Int =
        if (side == AnalysisSide.AUTO) Recognizer.SIDE_AUTO else side
}

/** 轮走方/执子方的「自动」哨兵，避免与 Recognizer 的常量重复定义。 */
object AnalysisSide {
    const val AUTO = -1
}

/** 轮走方推断结果。与 Recognizer 内部结构一致，方便调用方复用。 */
data class SideGuess(val side: Int, val reason: String)
