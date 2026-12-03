package com.xq.assist.engine

import com.xq.assist.core.Board
import com.xq.assist.core.Fen
import com.xq.assist.core.Iccs
import com.xq.assist.core.Move

/**
 * 通用 UCI 引擎适配器（皮卡鱼 / 佳佳共用）。
 *
 * 两者除「有没有 NNUE 权重」之外行为一致，所以不拆成两个类：
 * 权重由 [PikafishEngine] 的 nnue 参数决定，这里只需要一个显示名。
 */
class PikafishAdapter(
    private val engine: PikafishEngine,
    override val label: String = "皮卡鱼",
) : AnalysisEngine {

    override fun isReady(): Boolean = engine.isRunning

    override fun warmUp() {
        if (!engine.isRunning) engine.start()
    }

    override fun analyse(
        board: Board,
        sideToMove: Int,
        movetimeMs: Long,
        onInfo: ((EngineProgress) -> Unit)?,
    ): EngineOutcome {
        val fen = Fen.serialize(board, sideToMove)
        val result = try {
            engine.analyse(fen, movetimeMs) { info ->
                onInfo?.invoke(
                    EngineProgress(
                        depth = info.depth,
                        nodes = info.nodes,
                        scoreCp = info.scoreCp,
                        mateIn = info.mateIn,
                        pv = info.pv,
                    ),
                )
            }
        } catch (t: Throwable) {
            return EngineOutcome(bestMove = null, error = t.message ?: "引擎异常")
        }
        val move = result.bestMove?.let { Iccs.parse(it) }
        val pv = result.pv?.split(" ")?.mapNotNull { Iccs.parse(it) } ?: emptyList()
        return EngineOutcome(
            bestMove = move,
            scoreCp = result.scoreCp,
            mateIn = result.mateIn,
            depth = result.depth,
            nodes = result.nodes,
            elapsedMs = result.elapsedMs,
            pv = pv,
            // 「引擎没给」和「给了但解析不了」是两种完全不同的故障：
            // 前者是引擎/局面问题，后者是 UCI 着法格式或解析器问题。
            // 以前都压成一句「未给出着法」，等于把线索扔了。
            error = when {
                result.bestMove == null -> "引擎未返回着法（bestmove 为空）"
                move == null -> "着法无法解析：${result.bestMove}"
                else -> null
            },
        )
    }

    override fun stop() = engine.stop()

    override fun close() = engine.close()
}
