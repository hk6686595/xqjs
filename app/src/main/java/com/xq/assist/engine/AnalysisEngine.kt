package com.xq.assist.engine

import com.xq.assist.core.Board
import com.xq.assist.core.Move

/**
 * 引擎统一接口。
 *
 * 上层（OverlayService）只认这个接口，不关心背后是 UCI 进程（皮卡鱼）
 * 还是 JNI 直调（象眼）。这样加引擎不需要再动分析流程。
 */
interface AnalysisEngine {

    /** 引擎短名，用于界面显示与日志。 */
    val label: String

    /** 是否已就绪（皮卡鱼要权重就位，象眼要原生库加载成功）。 */
    fun isReady(): Boolean

    /** 预热：加载权重 / 起进程 / 初始化置换表。 */
    fun warmUp()

    /**
     * 分析一个局面。
     *
     * @param onInfo 流式进度回调（可能在任意线程；界面自行切线程）
     */
    fun analyse(
        board: Board,
        sideToMove: Int,
        movetimeMs: Long,
        onInfo: ((EngineProgress) -> Unit)? = null,
    ): EngineOutcome

    /** 请求停止当前搜索（尽力而为）。 */
    fun stop()

    /** 释放资源。 */
    fun close()
}

/** 引擎的流式进度（各引擎字段可能缺失）。 */
data class EngineProgress(
    val depth: Int? = null,
    val nodes: Long? = null,
    val scoreCp: Int? = null,
    val mateIn: Int? = null,
    val pv: String? = null,
)

/** 一次分析的最终结果。 */
data class EngineOutcome(
    val bestMove: Move?,
    val scoreCp: Int? = null,
    val mateIn: Int? = null,
    val depth: Int? = null,
    val nodes: Long? = null,
    val elapsedMs: Double = 0.0,
    val pv: List<Move> = emptyList(),
    /** 失败原因；成功为 null。 */
    val error: String? = null,
)
