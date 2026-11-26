package com.xq.assist.overlay

import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.util.Log

/**
 * 判断「目标游戏是否在前台」，用于自动收起/恢复悬浮层。
 *
 * 两套判据按可靠性排序：
 *
 * 1. [isPackageForegroundByUsage]：读 `UsageStatsManager` 最近 10 秒的事件。
 *    这是唯一**不需要任何权限**、在原生 Android 上就能拿到「当前前台应用」
 *    的途径。缺点是部分厂商 ROM（以及用户关掉「使用情况访问」时）会返回
 *    空列表。
 * 2. [isSelfInForegroundFallback]：拿不到 UsageStats 时退让一步——只要本应用
 *    不在前台，就假定游戏在前台。宁可多显示悬浮层，也不要让提示莫名其妙
 *    消失（用户会以为功能坏了）。
 */
object ForegroundWatch {

    private const val TAG = "XqForeground"

    /** 往前回溯多久的事件算「刚切过去」。切游戏的系统动画约 0.5s。 */
    private const val LOOKBACK_MS = 10_000L

    /**
     * 当前前台应用的包名；拿不到任何信息时返回 null。
     *
     * 返回 null 和「前台是别的应用」必须区分开：前者要回退判据，
     * 后者才能真的收起悬浮层。
     */
    fun foregroundPackage(context: Context): String? {
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE)
            as? UsageStatsManager ?: return null
        val now = System.currentTimeMillis()
        val events = try {
            usm.queryEvents(now - LOOKBACK_MS, now)
        } catch (t: Throwable) {
            Log.w(TAG, "queryEvents failed", t)
            return null
        } ?: return null

        var lastPackage: String? = null
        var lastTime = 0L
        val event = android.app.usage.UsageEvents.Event()
        var sawAny = false
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val type = event.eventType
            val resumed = type == android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED ||
                type == android.app.usage.UsageEvents.Event.MOVE_TO_FOREGROUND
            if (resumed && event.timeStamp >= lastTime) {
                lastTime = event.timeStamp
                lastPackage = event.packageName
                sawAny = true
            }
        }
        // 「使用情况访问」被关掉时 queryEvents 只返回空游标：这时宁可返回
        // null 走回退判据，也不要断言「游戏不在前台」。
        return if (sawAny) lastPackage else null
    }

    /** 本应用是否在前台（用户正看着设置界面）。 */
    fun isSelfForeground(context: Context): Boolean {
        val pkg = foregroundPackage(context) ?: return false
        return pkg == context.packageName
    }

    /**
     * 目标游戏是否在前台。
     *
     * [gamePackages] 用前缀匹配，这样 `cn.jj.chess` 能同时命中
     * `cn.jj.chess.nearme.gamecenter` 这类渠道包。
     *
     * 返回 null 表示「无法判断」，调用方应保持现状而不是收起悬浮层。
     */
    fun isGameForeground(context: Context, gamePackages: List<String>): Boolean? {
        if (gamePackages.isEmpty()) return null
        val pkg = foregroundPackage(context) ?: return null
        // 微信/QQ 小游戏、系统桌面等都对不上，属于明确的「不在前台」。
        return gamePackages.any { pkg == it || pkg.startsWith("$it.") }
    }

    /**
     * 能否可靠地读取前台应用。
     *
     * 「使用情况访问」默认是关闭的；只有用户手动授权后 `queryEvents` 才会
     * 返回事件。这里用一次真实查询来判断，而不是读 AppOps 的恒定状态
     * （后者在部分 ROM 上会误报）。
     */
    fun canDetectForeground(context: Context): Boolean {
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE)
            as? UsageStatsManager ?: return false
        val now = System.currentTimeMillis()
        return try {
            val events = usm.queryEvents(now - LOOKBACK_MS, now) ?: return false
            events.hasNextEvent()
        } catch (t: Throwable) {
            false
        }
    }

    /** iOS 风格的分组：本应用自己的包名（用于回退判据）。 */
    fun selfPackage(context: Context): String = context.packageName
}
