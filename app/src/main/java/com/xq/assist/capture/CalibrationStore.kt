package com.xq.assist.capture

import android.content.Context
import org.json.JSONArray

/**
 * 定标持久化：按「游戏 + 截图分辨率」存多份。
 *
 * 必须按游戏分开：天天象棋与 JJ 的棋盘在屏幕上的位置、大小都不同
 * （JJ 上方有头像与回合倒计时、下方有操作栏），混在一起会导致
 * 切一次游戏就要重新标一次。
 *
 * 同一游戏同一分辨率也可能存多份（残局页/关卡页与对局页棋盘位置不同），
 * 分析时逐份识别打分择优，而不是直接套用第一份。
 */
class CalibrationStore(context: Context) {

    private val prefs = context.getSharedPreferences("xq_assist", Context.MODE_PRIVATE)

    fun loadAll(): List<Calibration> {
        val raw = prefs.getString(KEY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                runCatching { Calibration.fromJson(arr.getJSONObject(i)) }.getOrNull()
            }.filter { it.isPlausible() }
        } catch (t: Throwable) {
            emptyList()
        }
    }

    /** 某个游戏的所有定标（含「老版本未标注归属」的那些）。 */
    fun loadForGame(source: GameSource): List<Calibration> {
        val key = source.key
        return loadAll().filter { it.gameKey.isEmpty() || it.gameKey == key }
    }

    /**
     * 可用于该游戏该分辨率的定标，分辨率完全匹配的排在前面。
     *
     * 「老版本未标注归属」的定标会排在**本游戏的专属定标之后**：
     * 它们可能属于另一个游戏，只在没有更好选择时才用。
     */
    fun candidatesFor(source: GameSource, width: Int, height: Int): List<Calibration> {
        val key = source.key
        val mine = loadAll().filter { it.gameKey == key }
        val legacy = loadAll().filter { it.gameKey.isEmpty() }
        // 同一份定标不要同时出现在两个池子里（loadAll 各调用一次，需要去重）
        val pool = (mine + legacy).distinctBy {
            "${it.gameKey}|${it.left}|${it.right}|${it.top}|${it.bottom}" +
                "|${it.imageWidth}x${it.imageHeight}"
        }
        if (pool.isEmpty()) return emptyList()
        val exact = pool.filter { it.imageWidth == width && it.imageHeight == height }
        val rest = pool.filterNot { it.imageWidth == width && it.imageHeight == height }
        return (exact + rest).take(4)
    }

    /**
     * 保存一份定标（会写入 [Calibration.gameKey] 标注归属）。
     *
     * 同一游戏同一分辨率的旧定标**保留**：对局页与关卡页的棋盘位置不同，
     * 用户为两种页面各标一次是合理的，分析时择优即可。
     */
    fun save(calibration: Calibration) {
        val kept = ArrayList<Calibration>()
        kept.add(calibration)
        // merged() 已按新容差去掉历史上的近似重复项，所以这次保存会
        // 顺手把「同一页面反复微调」留下的多份一起收拾掉。
        for (other in merged()) {
            if (Calibration.sameAs(other, calibration) &&
                other.gameKey == calibration.gameKey
            ) {
                continue
            }
            kept.add(other)
            // 每个游戏最多留 6 份（对局页/关卡页/残局页等），避免无限增长。
            if (kept.size >= MAX_PER_GAME * GameSource.entries.size) break
        }
        write(kept)
    }

    /**
     * 合并历史遗留的近似重复定标（同游戏、同分辨率、差异小于容差）。
     *
     * 以前容差只有 0.4%（1080 宽下约 4px），用户在同一页面上微调几次就会
     * 留下好几份差十几像素的定标；分析时逐份择优会在它们之间来回跳，
     * 标注网格跟着抖。这里按 1.2% 合并，保留每组里**最新**的那份
     * （[loadAll] 的顺序是新的在前）。
     */
    fun compact() {
        val all = loadAll()
        if (all.size < 2) return
        val kept = merged()
        if (kept.size != all.size) write(kept)
    }

    /** 按 [Calibration.sameAs] 的容差去重后的列表，新的在前。 */
    private fun merged(): List<Calibration> {
        val kept = ArrayList<Calibration>()
        for (cal in loadAll()) {
            val dup = kept.any { it.gameKey == cal.gameKey && Calibration.sameAs(it, cal) }
            if (!dup) kept.add(cal)
        }
        return kept
    }

    private fun write(list: List<Calibration>) {
        val arr = JSONArray()
        for (c in list) arr.put(c.toJson())
        prefs.edit().putString(KEY, arr.toString()).apply()
    }

    /** 清掉某个游戏的定标；不传则清空全部。 */
    fun clear(source: GameSource? = null) {
        if (source == null) {
            prefs.edit().remove(KEY).apply()
            return
        }
        write(loadAll().filter { it.gameKey != source.key })
    }

    private companion object {
        const val KEY = "calibrations"
        const val MAX_PER_GAME = 6
    }
}
