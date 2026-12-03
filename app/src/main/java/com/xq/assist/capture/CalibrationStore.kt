package com.xq.assist.capture

import android.content.Context
import org.json.JSONArray

/**
 * 定标持久化：**每个游戏只保留一份**（共两份：天天象棋 / JJ）。
 *
 * 必须按游戏分开：天天象棋与 JJ 的棋盘在屏幕上的位置、大小都不同
 * （JJ 上方有头像与回合倒计时、下方有操作栏），混在一起会导致
 * 切一次游戏就要重新标一次。
 *
 * 早期版本允许同游戏存多份（对局页/关卡页各一份），分析时逐份识别择优。
 * 但模板识别按定标取样，每份候选都要完整跑一遍（还可能触发精修），
 * 多份定标会直接把「点分」拖慢到十几秒。实测同一页面反复微调留下的
 * 多份差异只有十几像素，择优收益很小、代价很大，所以收敛为每游戏一份：
 * 重新保存即替换，读取时只取最新的一份。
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
     * 该游戏当前可用的定标，**最多一份**。
     *
     * 分辨率完全匹配的优先；否则退而求其次用「老版本未标注归属」的那份。
     * 返回列表是为了让调用方保持既有写法，长度恒为 0 或 1。
     */
    fun candidatesFor(source: GameSource, width: Int, height: Int): List<Calibration> {
        val key = source.key
        val mine = loadAll().filter { it.gameKey == key }
        val legacy = loadAll().filter { it.gameKey.isEmpty() }
        val exact = mine.firstOrNull { it.imageWidth == width && it.imageHeight == height }
            ?: legacy.firstOrNull { it.imageWidth == width && it.imageHeight == height }
        val chosen = exact ?: mine.firstOrNull() ?: legacy.firstOrNull()
        return if (chosen == null) emptyList() else listOf(chosen)
    }

    /**
     * 保存一份定标：**替换该游戏的旧定标**，其它游戏不受影响。
     *
     * 早先的实现会保留同游戏的多份历史定标，导致每次分析都要逐份识别，
     * 把「点分」拖慢数倍。现在每游戏只留一份。
     */
    fun save(calibration: Calibration) {
        val target = calibration.gameKey
        val kept = ArrayList<Calibration>()
        kept.add(calibration)
        // 其它游戏的定标原样保留；同游戏的旧定标被这次保存替换掉。
        // 未标注归属（游戏键为空）的旧数据视为过期垃圾，一并清掉，
        // 否则它们会一直占据 candidatesFor 的兜底位置。
        for (other in merged()) {
            if (other.gameKey.isEmpty()) continue
            if (other.gameKey == target) continue
            kept.add(other)
        }
        write(kept)
    }

    /**
     * 迁移历史数据：**每个游戏只留最新一份**。
     *
     * 升级后首次打开时调用一次即可。早期版本最多攒到 6 份/游戏，
     * 这些重复项会让分析变慢，且没有使用价值（差异只有十几像素）。
     *
     * 「未标注归属」的旧定标（gameKey 为空）不能直接丢：如果天天象棋还没有
     * 自己的定标，就把最新那份迁移过去，避免升级后突然「没有定标」。
     */
    fun compact() {
        val all = loadAll()
        if (all.isEmpty()) return
        val kept = ArrayList<Calibration>()
        val seen = LinkedHashSet<String>()
        // loadAll 的顺序是「新的在前」，所以每个游戏第一次出现的就是最新的。
        for (cal in all) {
            if (cal.gameKey.isEmpty()) continue
            if (seen.add(cal.gameKey)) kept.add(cal)
        }
        // 无归属的旧定标：迁移给「天天象棋」（历史默认游戏），但仅当它还没有定标。
        val legacy = all.firstOrNull { it.gameKey.isEmpty() }
        if (legacy != null && GameSource.TIAN_TIAN.key !in seen) {
            kept.add(legacy.copy(gameKey = GameSource.TIAN_TIAN.key))
            seen.add(GameSource.TIAN_TIAN.key)
        }
        if (kept.size != all.size || all.any { it.gameKey.isEmpty() }) write(kept)
    }

    /** 按游戏键去重（同游戏只留最新一份）。 */
    private fun merged(): List<Calibration> {
        val kept = ArrayList<Calibration>()
        val seen = HashSet<String>()
        for (cal in loadAll()) {
            if (seen.add(cal.gameKey)) kept.add(cal)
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
    }
}
