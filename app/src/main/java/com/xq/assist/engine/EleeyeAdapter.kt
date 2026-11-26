package com.xq.assist.engine

import com.xq.assist.core.Board
import com.xq.assist.engine.eleeye.EleeyeRunner

/**
 * 象眼适配器（JNI 直调）。
 *
 * 象眼走 JNI，没有进程也没有 NNUE 权重：启动零延迟、内存小（4MB 置换表），
 * 但**无法中途停止**（`Search2.bStop` 是 search.cpp 的 file-static）。
 * [stop] 只能尽力而为——实际表现是「点了取消仍要等当前 movetime 跑完」。
 *
 * 象眼也没有流式 info 输出（`-DCCHESS_A3800` 分支不带 UCCI 文本协议），
 * 所以 [analyse] 不会触发 onInfo，界面会从「思考中」直接跳到结果。
 */
class EleeyeAdapter : AnalysisEngine {

    override val label: String = "象眼"

    override fun isReady(): Boolean = EleeyeRunner.isAvailable

    override fun warmUp() {
        // JNI 初始化很轻（PreGen 查表 + 4MB 置换表），首次搜索时做也可以，
        // 但预热能让第一次点「分」少几百毫秒。
        if (EleeyeRunner.isAvailable) {
            runCatching { EleeyeRunner.bestMove(Board.initial(), com.xq.assist.core.Pieces.RED, 20) }
        }
    }

    override fun analyse(
        board: Board,
        sideToMove: Int,
        movetimeMs: Long,
        onInfo: ((EngineProgress) -> Unit)?,
    ): EngineOutcome {
        val started = System.nanoTime()
        val move = EleeyeRunner.bestMove(board, sideToMove, movetimeMs)
        val elapsed = (System.nanoTime() - started) / 1_000_000.0
        return EngineOutcome(
            bestMove = move,
            elapsedMs = elapsed,
            error = if (move == null) "象眼未给出着法" else null,
        )
    }

    override fun stop() {
        // 原生搜索无法中断，只能等它跑完当前 movetime。
    }

    override fun close() {
        EleeyeRunner.release()
    }
}
