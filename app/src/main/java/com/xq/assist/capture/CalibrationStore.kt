package com.xq.assist.capture

import android.content.Context
import org.json.JSONArray

/**
 * 定标持久化：按截图分辨率存多份（残局页与对局页棋盘位置不同）。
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

    /** 优先取分辨率完全匹配的一份；没有则退回最近保存的一份。 */
    fun loadFor(width: Int, height: Int): Calibration? = candidatesFor(width, height).firstOrNull()

    /**
     * 所有可用于该分辨率的定标，分辨率完全匹配的排在前面。
     *
     * 同一分辨率也可能存了多份（残局页/对局页棋盘位置不同），分析时应逐份
     * 识别打分择优，而不是直接套用第一份。
     */
    fun candidatesFor(width: Int, height: Int): List<Calibration> {
        val all = loadAll()
        if (all.isEmpty()) return emptyList()
        val exact = all.filter { it.imageWidth == width && it.imageHeight == height }
        val rest = all.filterNot { it.imageWidth == width && it.imageHeight == height }
        return (exact + rest).take(4)
    }

    fun save(calibration: Calibration) {
        val kept = ArrayList<Calibration>()
        kept.add(calibration)
        for (other in loadAll()) {
            if (Calibration.sameAs(other, calibration)) continue
            kept.add(other)
            if (kept.size >= 4) break
        }
        val arr = JSONArray()
        for (c in kept) arr.put(c.toJson())
        prefs.edit().putString(KEY, arr.toString()).apply()
    }

    fun clear() {
        prefs.edit().remove(KEY).apply()
    }

    private companion object {
        const val KEY = "calibrations"
    }
}
