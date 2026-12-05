package com.xq.assist.capture

import android.content.Context
import org.json.JSONArray

/**
 * 定标持久化：**同一游戏可以存多份**，分析时按识别质量择优。
 *
 * 为什么必须支持多份：同一个游戏里，不同页面的棋盘位置和大小并不一致——
 * 天天象棋的「对局 / 测评 / 残局 / 关卡」四类页面，棋盘的上边距、格子尺寸
 * 能差十几到几十像素。只用一份定标必然有一半页面偏，识别率直接崩。
 *
 * 为什么不是「无限多份」：模板识别按定标取样，每份候选都要完整跑一遍
 * 90 格（还可能触发精修），候选越多「点分」越慢。所以：
 * - 每个游戏的份数上限由 [GameSource.maxCalibrations] 决定（天天象棋 3 份，
 *   对应「对局 / 测评 / 残局」三类页面）；
 * - 保存时按 [Calibration.sameAs] 去重（近似同一页面的反复微调不会累积）；
 * - **分析时优先用「上次成功的那份」**（见 [candidatesFor]），它命中就不用
 *   再试其它候选，常态下一次点「分」仍然只跑一遍识别。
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
     * 该游戏当前可用的定标，按「该先试」的顺序排列。
     *
     * 排序规则：
     * 1. 分辨率完全匹配的优先（分辨率不同时格子像素尺寸不同，识别必然偏）；
     * 2. 同分辨率内按最近保存的优先（用户刚标的那份最可能是当前页面）；
     * 3. 「未标注归属」的老定标排最后，只在前面都不行时才用。
     *
     * @param preferred 上次识别成功的那份；命中时直接排到最前面
     */
    fun candidatesFor(
        source: GameSource,
        width: Int,
        height: Int,
        preferred: Calibration? = null,
    ): List<Calibration> {
        val key = source.key
        val all = loadAll()
        val mine = all.filter { it.gameKey == key }
        val legacy = all.filter { it.gameKey.isEmpty() }

        fun exactFirst(list: List<Calibration>): List<Calibration> {
            val (exact, rest) = list.partition {
                it.imageWidth == width && it.imageHeight == height
            }
            return exact + rest
        }

        val ordered = (exactFirst(mine) + exactFirst(legacy))
            .distinctBy { it.fingerprint() }
            .take(source.maxCalibrations)

        // 上次成功的那份提到最前：它是「当前页面」的最强候选，
        // 命中时调用方只跑一次识别就够。
        val hit = preferred?.let { p ->
            ordered.firstOrNull {
                it.gameKey == p.gameKey && Calibration.sameAs(it, p)
            }
        }
        return if (hit != null) listOf(hit) + ordered.filter { it !== hit } else ordered
    }

    /**
     * 保存一份定标。
     *
     * 同游戏的近似重复（[Calibration.sameAs] 容差内）会被替换掉；明显不同的
     * 页面各留一份。份数上限取该游戏的 [GameSource.maxCalibrations]，
     * 超出时丢最旧的（loadAll 顺序是新的在前，所以保留前面几份即可）。
     */
    fun save(calibration: Calibration) {
        val target = calibration.gameKey
        val max = GameSource.fromKey(target).maxCalibrations
        val kept = ArrayList<Calibration>()
        kept.add(calibration)
        var mineCount = 1
        // 未标注归属的旧数据视为过期垃圾，不再保留——它们会一直占据
        // candidatesFor 的兜底位置，让「到底该用哪份」变得不可预测。
        for (other in loadAll()) {
            if (other.gameKey.isEmpty()) continue
            if (other.gameKey == target) {
                // 同一页面（近似相同）的旧定标被这次保存替换。
                if (Calibration.sameAs(other, calibration)) continue
                if (mineCount >= max) continue
                mineCount++
            }
            kept.add(other)
        }
        write(kept)
    }

    /**
     * 迁移历史数据：每个游戏按 [GameSource.maxCalibrations] 截断，并合并近似重复。
     *
     * 升级后首次打开时调用一次即可。`loadAll()` 的顺序是「新的在前」，
     * 所以按顺序保留前 N 个不同页面即可。
     */
    fun compact() {
        val all = loadAll()
        if (all.isEmpty()) return
        val kept = ArrayList<Calibration>()
        val counts = HashMap<String, Int>()
        var dropped = false
        for (cal in all) {
            if (cal.gameKey.isEmpty()) {
                // 无归属的旧定标迁移给天天象棋（历史默认游戏），
                // 而不是直接丢——否则升级后突然「没有定标」。
                val migrated = cal.copy(gameKey = GameSource.TIAN_TIAN.key)
                val max = GameSource.TIAN_TIAN.maxCalibrations
                val n = counts[migrated.gameKey] ?: 0
                if (n < max &&
                    kept.none { it.gameKey == migrated.gameKey && Calibration.sameAs(it, migrated) }
                ) {
                    kept.add(migrated)
                    counts[migrated.gameKey] = n + 1
                }
                dropped = true
                continue
            }
            val max = GameSource.fromKey(cal.gameKey).maxCalibrations
            val n = counts[cal.gameKey] ?: 0
            if (n >= max) {
                dropped = true
                continue
            }
            if (kept.any { it.gameKey == cal.gameKey && Calibration.sameAs(it, cal) }) {
                dropped = true
                continue
            }
            kept.add(cal)
            counts[cal.gameKey] = n + 1
        }
        if (dropped) write(kept)
    }

    /** 删除某一份定标（界面上「删掉这个错误定标」用）。 */
    fun remove(calibration: Calibration) {
        write(
            loadAll().filterNot {
                it.gameKey == calibration.gameKey &&
                    Calibration.sameAs(it, calibration, tol = 1e-4f)
            },
        )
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
