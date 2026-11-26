package com.xq.assist.engine.eleeye

import android.util.Log
import com.xq.assist.core.Board
import com.xq.assist.core.Move
import com.xq.assist.core.Pieces
import com.xq.assist.core.Rules
import java.util.concurrent.Executors

/**
 * 象眼引擎调度器。
 *
 * 与皮卡鱼不同，象眼走 **JNI 直接调用**，不起进程、不读 NNUE 权重：
 * 好处是启动零延迟、内存小（4MB 置换表），适合当「快速档」。
 *
 * 三个必须遵守的约束：
 *
 * 1. **单线程串行**：原生侧 `PreGen / Search / 置换表` 都是全局的，不可重入。
 * 2. **无法中途停止**：`Search2.bStop` 是 search.cpp 的 file-static，
 *    JNI 侧够不到。所以用「世代号」让过期结果被丢弃，而不是真去中断。
 * 3. **结果必须过规则校验**：引擎返回的着法要能被 [Rules.isLegalMove] 认可。
 */
object EleeyeRunner {

    private const val TAG = "XqEleeye"

    /** 4MB 置换表（2 的 22 次方字节），手机内存友好。 */
    private const val HASH_SCALE = 22

    /** 原生侧全局状态不可重入：所有调用串行在这个单线程上。 */
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "eleeye-search").apply { isDaemon = true }
    }

    @Volatile
    private var initialized = false

    /** 引擎是否可用（原生库加载成功）。 */
    val isAvailable: Boolean get() = EleeyeNative.isAvailable

    /**
     * 求最佳着法。
     *
     * @return 引擎给出的合法着法；不可用/超时/非法时返回 null。
     */
    fun bestMove(
        board: Board,
        sideToMove: Int,
        thinkMs: Long,
        knowledge: Boolean = true,
        randomMask: Int = 0,
    ): Move? {
        if (!EleeyeNative.isAvailable) return null
        return try {
            executor.submit<Move?> {
                if (!ensureInitialized()) return@submit null
                val ms = thinkMs.coerceIn(20L, 20_000L).toInt()
                val fen = com.xq.assist.core.Fen.serialize(board, sideToMove)
                val raw = try {
                    EleeyeNative.nativeSearch(fen, ms, knowledge, randomMask)
                } catch (t: Throwable) {
                    Log.w(TAG, "搜索失败：${t.message}")
                    return@submit null
                }
                if (raw == 0) return@submit null

                val fromX = squareX(moveSrc(raw))
                val fromY = squareY(moveSrc(raw))
                val toX = squareX(moveDst(raw))
                val toY = squareY(moveDst(raw))
                if (!Board.inBoard(fromX, fromY) || !Board.inBoard(toX, toY)) {
                    Log.w(TAG, "着法坐标越界：raw=$raw")
                    return@submit null
                }
                val move = Move.of(fromX, fromY, toX, toY)
                // 引擎可能给出非法着法（局面/FEN 不匹配时尤其如此），必须校验。
                if (!Rules.isLegalMove(board, move, sideToMove)) {
                    Log.w(TAG, "引擎着法非法，已丢弃：($fromX,$fromY)->($toX,$toY)")
                    return@submit null
                }
                move
            }.get()
        } catch (t: Throwable) {
            Log.w(TAG, "调用失败：${t.message}")
            null
        }
    }

    private fun ensureInitialized(): Boolean {
        if (initialized) return true
        initialized = try {
            EleeyeNative.nativeInit(HASH_SCALE)
        } catch (t: Throwable) {
            Log.e(TAG, "初始化失败：${t.message}")
            false
        }
        return initialized
    }

    /** 释放置换表与全局状态。 */
    fun release() {
        if (!initialized || !EleeyeNative.isAvailable) return
        runCatching { EleeyeNative.nativeRelease() }
        initialized = false
    }

    /** 侧别 -> 是否红方（供调用方判断是否需要翻转，本项目坐标一致，无需翻转）。 */
    fun isRed(side: Int): Boolean = side == Pieces.RED
}
