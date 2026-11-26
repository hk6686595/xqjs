package com.xq.assist.engine

import com.xq.assist.core.Board
import com.xq.assist.core.Fen
import com.xq.assist.core.Iccs
import com.xq.assist.core.Move

/**
 * 皮卡鱼适配器（UCI 子进程 + NNUE）。
 */
class PikafishAdapter(
    private val engine: PikafishEngine,
) : AnalysisEngine {

    override val label: String = "皮卡鱼"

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
            error = if (move == null) "引擎未给出着法" else null,
        )
    }

    override fun stop() = engine.stop()

    override fun close() = engine.close()
}
