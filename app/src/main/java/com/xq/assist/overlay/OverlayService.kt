package com.xq.assist.overlay

import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import com.xq.assist.capture.Calibration
import com.xq.assist.capture.CalibrationPicker
import com.xq.assist.capture.CalibrationRefiner
import com.xq.assist.capture.CalibrationStore
import com.xq.assist.capture.GameSource
import com.xq.assist.capture.Recognition
import com.xq.assist.capture.Recognizer
import com.xq.assist.capture.TemplateSet
import com.xq.assist.core.Fen
import com.xq.assist.core.Iccs
import com.xq.assist.core.Notation
import com.xq.assist.core.Pieces
import com.xq.assist.core.Rules
import com.xq.assist.engine.AnalysisSettings
import com.xq.assist.engine.EngineHolder
import com.xq.assist.engine.EngineProgress
import com.xq.assist.engine.SettingsStore
import com.xq.assist.engine.Uci
import com.xq.assist.service.ScreenCaptureService
import kotlin.math.abs

/**
 * 悬浮提示服务：全屏透明层画箭头 + 一个可拖动的「分」按钮触发分析。
 *
 * 抓帧前必须先把悬浮层设为不可见，否则箭头会被自己抓进画面污染识别。
 */
class OverlayService : Service() {

    companion object {
        private const val TAG = "XqOverlay"
        const val ACTION_SHOW = "com.xq.assist.overlay.SHOW"
        const val ACTION_HIDE = "com.xq.assist.overlay.HIDE"
        const val ACTION_REFRESH_SETTINGS = "com.xq.assist.overlay.REFRESH_SETTINGS"

        /** 棋盘区域平均亮度差低于该值即认为画面已落定（0–255 尺度）。 */
        private const val BOARD_STABLE_DIFF = 3.0

        /** 流式 info 刷界面最短间隔。 */
        private const val INFO_THROTTLE_MS = 120L

        /** 悬浮层自动精修的时间上限（秒）。 */
        private const val AUTO_REFINE_SECONDS = 8.0

        /**
         * 前台检测周期。
         *
         * 1.2s 是「切走游戏后悬浮层不碍事」和「切回来立刻出现」之间的折中：
         * 再短会白白唤醒 CPU，再长用户会觉得反应迟钝。
         */
        private const val FOREGROUND_CHECK_MS = 1_200L

        @Volatile
        var isShowing = false
            private set

        @Volatile
        var instance: OverlayService? = null
            private set
    }

    private var wm: WindowManager? = null
    private var hintView: HintView? = null
    private var hintParams: WindowManager.LayoutParams? = null
    private var trigger: TextView? = null
    private var triggerParams: WindowManager.LayoutParams? = null
    private var sideChip: TextView? = null
    private var sideChipParams: WindowManager.LayoutParams? = null

    @Volatile
    private var templates: TemplateSet? = null

    /** [templates] 是按哪个游戏加载的；切换游戏后必须重载。 */
    @Volatile
    private var templatesSource: GameSource? = null

    @Volatile
    private var settings = AnalysisSettings()

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var busy = false

    @Volatile
    private var cancelRequested = false

    @Volatile
    private var analysisToken = 0

    /** 当前 worker 的 token；取消只作废 UI 更新，不改变它，保证 finally 能恢复按钮。 */
    @Volatile
    private var activeToken = 0

    private var warmUpRunning = false

    @Volatile
    private var warmUpError: String? = null

    private var lastInfoUiMs = 0L
    private var chipGapPx = 0

    /** 前台联动：窗口是否挂在 WindowManager 上、是否因「游戏不在前台」被隐藏。 */
    private var overlayAttached = false
    private var overlayVisible = true
    private var foregroundWatchRunning = false
    /** 上一次看到的前台包名，仅用于日志去重。 */
    private var lastForegroundPkg: String? = null
    /** 已学习/缓存到的游戏包名，避免每个 tick 都读 SharedPreferences。 */
    private var lastLearnedPackage: String? = null
    /** 抓帧前记下的前台包名，识别确认是棋盘后才转正（见 confirmLearnedPackage）。 */
    @Volatile
    private var pendingLearnedPackage: String? = null
    private val foregroundHandler = Handler(Looper.getMainLooper())

    /** 悬浮层的屏幕宽度（显示时记录，拖拽时用来判断圆片放左边还是右边）。 */
    private var screenWidthPx = 0

    /** 「分」按钮旁边留给轮走圆片的位置：优先贴左侧，贴边时翻到右侧。 */
    private fun chipLeftFor(trigger: WindowManager.LayoutParams): Int {
        val size = chipSizePx()
        val left = trigger.x - chipGapPx - size
        if (left >= 0) return left
        val right = trigger.x + trigger.width + chipGapPx
        return right.coerceAtMost((screenWidthPx - size).coerceAtLeast(0))
    }

    /** 圆片与「分」按钮垂直居中对齐。 */
    private fun chipTopFor(trigger: WindowManager.LayoutParams): Int =
        trigger.y + (trigger.height - chipSizePx()) / 2

    private fun chipSizePx(): Int = (44 * resources.displayMetrics.density).toInt()

    /** 帧差比较复用的像素缓冲（只在分析 worker 线程上用）。 */
    private var diffPixelsA = IntArray(0)
    private var diffPixelsB = IntArray(0)

    /** 微调模式：网格叠在真实游戏画面上，拖动/缩放后保存。 */
    private var editing = false
    private var workingCal: Calibration? = null
    private var editStartCal: Calibration? = null

    /** 最近一次分析实际采用的定标；微调时优先从它开始。 */
    @Volatile
    private var lastCalibration: Calibration? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SHOW -> {
                instance = this
                showOverlay()
            }
            ACTION_HIDE -> {
                hideOverlay()
                stopSelf()
            }
            ACTION_REFRESH_SETTINGS -> {
                // 主界面刚改过标注/轮走方：不重新分析，直接刷新显示。
                if (hintView == null) {
                    // 悬浮层已经关掉，别留下一个空服务。
                    stopSelf()
                } else {
                    val previousSource = settings.gameSource
                    settings = SettingsStore.load(this)
                    // 换了识别目标就要丢掉旧的包名缓存，否则会把 JJ 的包名
                    // 当成天天象棋的来用。
                    if (settings.gameSource != previousSource) {
                        lastLearnedPackage = null
                        lastForegroundPkg = null
                    }
                    hintView?.showCellLabels = settings.showCellLabels
                    hintView?.invalidate()
                    sideChip?.text = sideChipText(settings.forcedSideToMove)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cancelRequested = true
        analysisToken++
        hideOverlay()
        instance = null
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 窗口

    private fun showOverlay() {
        if (hintView != null) return
        settings = SettingsStore.load(this)
        val manager = getSystemService(WINDOW_SERVICE) as WindowManager
        wm = manager
        val density = resources.displayMetrics.density
        // 与抓屏用同一套真实尺寸，保证网格和画面严格对齐
        val (screenWidth, screenHeight) = ScreenCaptureService.realDisplaySize(this)
        screenWidthPx = screenWidth

        val hint = HintView(this).apply {
            showCellLabels = settings.showCellLabels
        }
        val hp = WindowManager.LayoutParams(
            screenWidth,
            screenHeight,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }
        manager.addView(hint, hp)

        val size = (62 * density).toInt()
        val button = TextView(this).apply {
            text = "预"
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(215, 76, 122, 107))
            setOnTouchListener(DragTouch())
        }

        val tp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = screenWidth - size - (10 * density).toInt()
            y = screenHeight / 2
        }
        manager.addView(button, tp)

        chipGapPx = (8 * density).toInt()
        val chipSize = (44 * density).toInt()
        val chip = TextView(this).apply {
            text = sideChipText(settings.forcedSideToMove)
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(200, 70, 96, 100))
            setOnClickListener { cycleForcedSide() }
        }
        val cp = WindowManager.LayoutParams(
            chipSize, chipSize,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // 与「分」并排：圆片贴在左侧、垂直居中，两者随时一起移动。
            x = chipLeftFor(tp)
            y = chipTopFor(tp)
        }
        manager.addView(chip, cp)

        hintView = hint
        hintParams = hp
        trigger = button
        triggerParams = tp
        sideChip = chip
        sideChipParams = cp
        isShowing = true
        overlayAttached = true
        overlayVisible = true

        warmUpAsync()
        startForegroundWatch()
        // 标注关掉时明确说一声：它是「分」分析后最主要的核对手段，
        // 用户很容易在不知情的情况下把它关了，然后以为功能坏了。
        toast(
            if (settings.showCellLabels) {
                "悬浮提示已开启：点「分」分析"
            } else {
                "悬浮提示已开启（棋子标注已关闭，可在主界面「标注」里打开）"
            },
        )
    }

    private fun hideOverlay() {
        // 关闭悬浮层时尽快停下抓帧/精修/搜索。
        cancelRequested = true
        stopForegroundWatch()
        val manager = wm
        if (manager != null) {
            hintView?.let { runCatching { manager.removeView(it) } }
            trigger?.let { runCatching { manager.removeView(it) } }
            sideChip?.let { runCatching { manager.removeView(it) } }
        }
        hintView = null
        trigger = null
        hintParams = null
        triggerParams = null
        sideChip = null
        sideChipParams = null
        isShowing = false
        overlayAttached = false
        overlayVisible = true
    }

    // ------------------------------------------------------------ 前台联动

    /**
     * 游戏不在前台时自动收起悬浮层，回到游戏再显示。
     *
     * 收起用的是「自己关掉」而不是 stopSelf：服务活着，模板与引擎都还在，
     * 切回游戏能立刻恢复，不用重新预热。
     *
     * 判据拿不到（没开「使用情况访问」）时**不做任何事**：宁可悬浮层一直挂着，
     * 也不能让它莫名其妙消失。
     */
    private fun startForegroundWatch() {
        if (foregroundWatchRunning) return
        foregroundWatchRunning = true
        foregroundHandler.postDelayed(foregroundTick, FOREGROUND_CHECK_MS)
    }

    private fun stopForegroundWatch() {
        foregroundWatchRunning = false
        foregroundHandler.removeCallbacks(foregroundTick)
    }

    private val foregroundTick = object : Runnable {
        override fun run() {
            if (!foregroundWatchRunning) return
            // 整个 tick 必须包在 try 里：一旦抛异常，postDelayed 就永远排不上，
            // 前台联动会静默失效（表现为「退出去会收起，回游戏却再也不显示」）。
            try {
                // 窗口被意外摘掉（例如抓帧后 addView 失败）时，哪怕游戏一直在
                // 前台，也要把它挂回去；否则用户只能重启悬浮层。
                if (isShowing && !editing && !busy && !overlayAttached) {
                    remountOverlayViews()
                }
                if (isShowing && !editing && !busy && overlayAttached) {
                    val decision = decideOverlayVisibility()
                    if (decision != null) setOverlayVisible(decision)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "foreground tick failed", t)
            } finally {
                if (foregroundWatchRunning) {
                    foregroundHandler.postDelayed(this, FOREGROUND_CHECK_MS)
                }
            }
        }
    }

    /**
     * 决定悬浮层该不该显示；返回 null 表示「无法判断，保持现状」。
     *
     * 判据按可靠性从高到低：
     *
     * 1. 前台是**本应用** → 不收起（用户正在看助手界面，可能正要定标）。
     * 2. 前台命中游戏包名（已学习到的优先，其次内置的）→ 显示。
     * 3. 前台是明确的其他应用 → 收起。
     * 4. 读不到前台包名 → **显示**。
     *
     * 第 4 条与之前相反。之前「读不到就保持现状」看着更保守，实际是个陷阱：
     * 一旦某次判断成「不在游戏」把悬浮层收掉，后面只要持续读不到（权限被
     * 回收、厂商 ROM 限制、包名不匹配），就永远显示不回来。宁可多显示。
     */
    private fun decideOverlayVisibility(): Boolean? {
        val nowPkg = ForegroundWatch.foregroundPackage(this) ?: return true
        if (nowPkg != lastForegroundPkg) {
            Log.i(
                TAG,
                "foreground=$nowPkg learned=${learnedPackage()} " +
                    "builtin=${settings.gameSource.packageNames}",
            )
            lastForegroundPkg = nowPkg
        }
        // 自己：保持显示，别让用户在自己界面里看不到按钮。
        if (nowPkg == packageName) return true
        // 内置清单（含各渠道包）命中即算在游戏里。
        if (settings.gameSource.matchesPackage(nowPkg)) return true
        // 再认一次运行时学到的包名。
        return learnedPackage()?.let { nowPkg == it || nowPkg.startsWith("$it.") } ?: false
    }

    /**
     * 抓帧前先记下「此刻的前台包名」，识别出棋盘后（[confirmLearnedPackage]）
     * 才真正采纳。
     *
     * 分两步是因为：抓帧那会儿游戏一定在前台，但识别要跑几百毫秒甚至几秒，
     * 期间用户可能已经切走。所以记录要在抓帧前做，确认要在识别后做。
     */
    private fun rememberForegroundPackage() {
        val pkg = ForegroundWatch.foregroundPackage(this)
        pendingLearnedPackage = if (pkg != null && pkg != packageName) pkg else null
    }

    /** 识别确认是棋盘后调用，把抓帧前记下的包名正式记为游戏包名。 */
    private fun confirmLearnedPackage() {
        val pkg = pendingLearnedPackage ?: return
        if (pkg.startsWith("com.android.") || pkg.startsWith("com.google.android.")) return
        SettingsStore.saveLearnedPackage(this, settings.gameSource, pkg)
        lastLearnedPackage = pkg
        Log.i(TAG, "learned game package $pkg for ${settings.gameSource.key}")
    }

    private fun learnedPackage(): String? {
        lastLearnedPackage?.let { return it }
        val pkg = SettingsStore.loadLearnedPackage(this, settings.gameSource)
        lastLearnedPackage = pkg
        return pkg
    }

    /**
     * 自愈：把窗口重新挂回 WindowManager。
     *
     * 只在检测到 overlayAttached=false 时调用。addView 的失败必须保持 false
     * 让下个 tick 继续重试，而不是像早期版本那样乐观地把状态置成 true 后
     * 再也不管。
     *
     * 注意：抓帧前需要把悬浮层真正从 WindowManager 摘掉（否则会被录进画面），
     * 那条路径仍然是 removeView/addView，见 reattachAfterCapture。
     */
    private fun remountOverlayViews() {
        val manager = wm ?: return
        val h = hintView ?: return
        val t = trigger ?: return
        var ok = true
        if (h.parent == null && !h.isAttachedToWindow) {
            val hp = hintParams
            if (hp != null) {
                ok = runCatching { manager.addView(h, hp) }.isSuccess && ok
            } else {
                ok = false
            }
        }
        if (t.parent == null && !t.isAttachedToWindow) {
            val tp = triggerParams
            if (tp != null) {
                ok = runCatching { manager.addView(t, tp) }.isSuccess && ok
            } else {
                ok = false
            }
        }
        val c = sideChip
        if (c != null && c.parent == null && !c.isAttachedToWindow) {
            val cp = sideChipParams
            if (cp != null) runCatching { manager.addView(c, cp) }
        }
        overlayAttached = ok
        if (ok) {
            applyOverlayVisibility()
            Log.i(TAG, "overlay remounted")
        }
    }

    /**
     * 显示/收起悬浮层，靠**切换 View 可见性**而不是 addView/removeView。
     *
     * 早期版本用 addView/removeView 做这件事：addView 失败时异常被 runCatching
     * 吞掉、状态位却已置成「已挂载」，于是再也不重试——实际表现就是
     * 「切出去会收起，切回游戏再也显示不出来」。可见性切换幂等、不抛异常，
     * 不会把窗口状态搞坏。
     */
    private fun setOverlayVisible(visible: Boolean, force: Boolean = false) {
        if (!force && overlayVisible == visible) return
        overlayVisible = visible
        applyOverlayVisibility()
        Log.i(TAG, "overlay visible=$visible")
    }

    private fun applyOverlayVisibility() {
        val v = if (overlayVisible) View.VISIBLE else View.GONE
        hintView?.visibility = v
        trigger?.visibility = v
        sideChip?.visibility = v
    }

    private fun reattachAfterCapture(
        h: HintView?,
        t: TextView?,
        c: TextView?,
        hp: WindowManager.LayoutParams?,
        tp: WindowManager.LayoutParams?,
        cp: WindowManager.LayoutParams?,
    ) {
        // 分析期间用户可能关闭了悬浮层
        if (!isShowing || hintView !== h) return
        val manager = wm ?: return
        if (h != null && hp != null) runCatching { manager.addView(h, hp) }
        if (t != null && tp != null) runCatching { manager.addView(t, tp) }
        if (c != null && cp != null) runCatching { manager.addView(c, cp) }
        // 抓帧时摘过窗口，这里挂回去要同步状态，否则前台联动会以为还没挂。
        // addView 失败时 runCatching 会静默，因此按「视图已挂载」这一事实
        // 判断，而不是只看参数是否非空。
        overlayAttached = h != null && (h.parent != null || h.isAttachedToWindow)
        // 挂回去的 View 会保留挂起前的可见性；若当时正因「游戏不在前台」
        // 被隐藏，这里再收一次，避免刚抓完就闪出来。
        if (!overlayVisible) setOverlayVisible(false, force = true)
    }

    // ---------------------------------------------------------------- 预热

    private fun ensureTemplates(): TemplateSet {
        val source = settings.gameSource
        templates?.let { if (templatesSource == source) return it }
        synchronized(this) {
            templates?.let { if (templatesSource == source) return it }
            // 切换游戏时必须重载：两套棋子画法完全不同，缓存不能跨游戏复用。
            val loaded = TemplateSet.load(assets, source)
            templates = loaded
            templatesSource = source
            return loaded
        }
    }

    private fun warmUpAsync() {
        if (warmUpRunning) return
        warmUpRunning = true
        warmUpError = null
        Thread {
            var error: String? = null
            try {
                if (TemplateSet.available(assets, settings.gameSource)) {
                    ensureTemplates()
                } else {
                    error = "缺少「${settings.gameSource.label}」的棋子模板"
                }
                // 引擎可用性按类型判断：象眼/佳佳不需要 NNUE 权重。
                if (EngineHolder.isAvailable(this, settings.engineKind)) {
                    EngineHolder.warmUp(this, settings)
                } else {
                    error = when {
                        settings.engineKind.needsNnue ->
                            "缺少 NNUE 权重，请先在主界面「下载权重」"
                        else ->
                            "「${settings.engineKind.label}」在当前设备不可用" +
                                "（仅提供 arm64 版本，模拟器请用象眼）"
                    }
                }
            } catch (t: Throwable) {
                error = "预热失败：${t.message}"
            }
            main.post {
                warmUpRunning = false
                warmUpError = error
                if (!isShowing) return@post
                if (!editing && !busy) trigger?.text = "分"
                if (error != null) Log.w(TAG, "warm-up: $error")
            }
        }.start()
    }

    // ---------------------------------------------------------------- 分析

    private fun analyseNow() {
        if (editing) return
        if (busy) {
            if (!cancelRequested) cancelAnalysis() else toast("正在取消…")
            return
        }

        val capture = ScreenCaptureService.instance
        if (capture == null) {
            Log.w(TAG, "no capture service")
            toast("请先在主界面「开始抓屏」")
            return
        }
        settings = SettingsStore.load(this)

        // 抓帧前记下此刻的前台包名；识别确认是棋盘后再正式记为该游戏的包名。
        // 渠道包名千差万别，实测比写死可靠得多。
        rememberForegroundPackage()

        // 当前选中的游戏还没有自己的模板时，明确拒绝分析。
        // 绝不能退回另一套模板——两套棋子画法不同，硬套只会读出一盘错子。
        if (!TemplateSet.available(assets, settings.gameSource)) {
            toast(
                "缺少「${settings.gameSource.label}」的棋子模板；" +
                    "请先用它的实机截图切模板，或把识别目标切回天天象棋",
            )
            return
        }

        // 只取**当前游戏**的定标：两套棋盘位置不同，混用等于没定标。
        val candidates = CalibrationStore(this)
            .candidatesFor(settings.gameSource, capture.captureWidth, capture.captureHeight)
        if (candidates.isEmpty()) {
            Log.w(TAG, "no calibration for ${capture.captureWidth}x${capture.captureHeight}")
            toast("请先在主界面「定标」")
            return
        }
        // 按引擎分别检查可用性：象眼不需要权重；佳佳只有 arm64 版本，
        // 模拟器（x86_64）上文件不存在，必须提前拒绝而不是让引擎启动失败。
        if (!EngineHolder.isAvailable(this, settings.engineKind)) {
            toast(
                when {
                    // 优先用预热时真正捕获到的原因（exec 失败 / 握手超时等），
                    // 而不是一律让用户去「下载权重」。
                    EngineHolder.lastWarmUpError != null -> EngineHolder.lastWarmUpError!!
                    settings.engineKind.needsNnue -> warmUpError ?: "请先在主界面「下载权重」"
                    settings.engineKind.key == "eleeye" -> "象眼原生库加载失败（ABI 不支持）"
                    else -> "「${settings.engineKind.label}」在当前设备不可用" +
                        "（仅提供 arm64 版本，模拟器请用象眼）"
                },
            )
            return
        }

        busy = true
        cancelRequested = false
        val token = ++analysisToken
        activeToken = token
        lastInfoUiMs = 0L
        // 新一轮分析先清掉上一轮的标注，避免旧结果挂在新画面上。
        hintView?.showCellLabels = settings.showCellLabels
        hintView?.setCells(emptyList())
        trigger?.text = "…"
        toast("分析中…（再点可取消）")

        // 必须在主线程摘窗口；随后在后台等一帧再抓图
        val hp = hintParams
        val tp = triggerParams
        val cp = sideChipParams
        val removedHint = hintView
        val removedTrigger = trigger
        val removedChip = sideChip
        val manager = wm
        if (manager != null) {
            if (removedHint != null) runCatching { manager.removeView(removedHint) }
            if (removedTrigger != null) runCatching { manager.removeView(removedTrigger) }
            if (removedChip != null) runCatching { manager.removeView(removedChip) }
        }

        Thread {
            var bitmap: Bitmap? = null
            try {
                Log.i(TAG, "worker start")
                // 等窗口真正从合成里消失
                Thread.sleep(140)
                bitmap = capture.captureFrame() ?: run {
                    main.post {
                        reattachAfterCapture(
                            removedHint, removedTrigger, removedChip, hp, tp, cp,
                        )
                    }
                    toast("抓帧失败：${capture.lastError ?: "未知"}")
                    return@Thread
                }

                // 走子/吃子动画（墨迹、残影）会被当成棋子，必须在稳定画面上识别：
                // 隔 180ms 连抓，棋盘区域差异够小才算落定，最多等约 1 秒。
                var stable = false
                var attempts = 0
                while (attempts < 6 && !cancelRequested) {
                    Thread.sleep(180)
                    val next = capture.captureFrame() ?: break
                    val current = bitmap ?: break
                    val diff = boardDiff(current, next, candidates.first())
                    current.recycle()
                    bitmap = next
                    attempts++
                    if (diff < BOARD_STABLE_DIFF) {
                        stable = true
                        break
                    }
                }
                main.post {
                    reattachAfterCapture(
                        removedHint, removedTrigger, removedChip, hp, tp, cp,
                    )
                }
                Log.i(
                    TAG,
                    "captured ${bitmap.width}x${bitmap.height} " +
                        "stable=$stable attempts=$attempts",
                )
                if (cancelRequested || token != analysisToken) return@Thread
                if (!stable) {
                    toast("画面还在动（走子/吃子动画），等棋子落定再点分析")
                    return@Thread
                }

                val frame = bitmap ?: return@Thread
                val tpl = ensureTemplates()
                main.post {
                    if (token == analysisToken) {
                        hintView?.update(
                            candidates.first(), false, null, emptyList(), "",
                            "识别中…",
                        )
                    }
                }

                // 逐份已保存定标识别打分，选最清晰的一份。
                val evaluated = CalibrationPicker.evaluate(
                    frame,
                    candidates,
                    tpl,
                    settings.playerSide,
                    settings.forcedSideToMove,
                    settings.gameSource,
                )
                var chosen = CalibrationPicker.best(evaluated)
                var usedCalibration = chosen?.calibration ?: candidates.first()
                var recognition: Recognition? = chosen?.recognition

                // 画面有遮罩/变暗时精修也救不回来，直接拒绝，别浪费 8 秒。
                val earlyScene = chosen?.recognition?.issues?.firstOrNull {
                    it.contains("偏暗") || it.contains("遮挡")
                }
                if (earlyScene != null) {
                    main.post {
                        if (token == analysisToken) {
                            hintView?.update(
                                usedCalibration, chosen.recognition.flipped,
                                null, emptyList(), "",
                                "识别不可靠：$earlyScene",
                            )
                        }
                    }
                    return@Thread
                }

                if (chosen == null || !chosen.aligned) {
                    main.post {
                        if (token == analysisToken) {
                            hintView?.update(
                                usedCalibration, recognition?.flipped ?: false,
                                null, emptyList(), "",
                                "识别不可靠，正在自动校正网格…",
                            )
                        }
                    }
                    val seedCal = chosen?.calibration ?: usedCalibration
                    val refined = try {
                        CalibrationRefiner.refine(
                            image = frame,
                            start = seedCal,
                            templates = tpl,
                            maxSeconds = AUTO_REFINE_SECONDS,
                            source = settings.gameSource,
                            shouldCancel = {
                                cancelRequested || token != analysisToken || !isShowing
                            },
                        )
                    } catch (t: Throwable) {
                        Log.w(TAG, "auto refine failed", t)
                        null
                    }
                    if (refined != null && refined.reason == null) {
                        usedCalibration = refined.calibration
                        // 精修结果属于当前选中的游戏，带上归属再存。
                        CalibrationStore(this).save(
                            usedCalibration.withGame(settings.gameSource),
                        )
                        recognition = settings.gameSource.recognize(
                            frame,
                            usedCalibration,
                            tpl,
                            settings.playerSide,
                            settings.forcedSideToMove,
                        )
                        Log.i(
                            TAG,
                            "refined ok pieces=${recognition.occupied().size} " +
                                "issues=${recognition.issues}",
                        )
                    } else if (chosen == null || !chosen.usable) {
                        val reason = refined?.reason ?: "网格未对齐"
                        main.post {
                            if (token == analysisToken) {
                                hintView?.update(
                                    usedCalibration, false, null, emptyList(), "",
                                    "识别不可靠：$reason；请重新定标或调整网格",
                                )
                            }
                        }
                        return@Thread
                    }
                }

                val result = recognition ?: return@Thread
                if (cancelRequested || token != analysisToken) return@Thread
                lastCalibration = usedCalibration

                // 识别出足够多的棋子 → 刚才那一帧确实是棋盘，说明点「分」时
                // 游戏就在前台。这时再确认一次包名，比单纯信任「点按钮那一刻
                // 的前台应用」可靠：用户若在助手界面误点，识别不出棋盘，
                // 就不会把助手/桌面误记成游戏。
                if (result.occupied().size >= 10) confirmLearnedPackage()

                dumpDiagnostics(frame, usedCalibration, result, settings)
                val sideGuess = Recognizer.inferSideToMove(
                    result.board,
                    result.flipped,
                    settings.playerSide,
                    settings.forcedSideToMove,
                )

                // 先立刻把识别结论画出来：即使后面引擎失败，用户也能看到状态
                val earlyNotice = when {
                    result.issues.isNotEmpty() -> result.issues.first()
                    else -> "识别出 ${result.occupied().size} 个棋子"
                }
                main.post {
                    if (token == analysisToken) {
                        // 识别一出来就带上逐格「棋名 + 置信度」，一次调用完成，
                        // 避免 update()/setCells() 分开调用时被后续重绘覆盖。
                        hintView?.update(
                            usedCalibration, result.flipped, null, emptyList(), "",
                            earlyNotice,
                            cells = result.cells,
                        )
                    }
                }

                // 网格未对齐/丢子/低置信时不要出箭头：这类结果往往「看起来
                // 合法」，但局部棋子已经错位，照着走比不提示更危险。
                //
                // 「多余的X已丢弃」不算：它表示某个兵种超量后已经被修正干净，
                // 棋盘本身是可信的。把它当阻断条件会让整盘直接拒绝出招
                // （JJ 实测 3/5/7 三张都栽在这条上）。
                val gridIssue = result.issues.firstOrNull {
                    it.contains("网格可能没对齐") ||
                        it.contains("已忽略") ||
                        it.contains("置信度过低")
                }
                if (gridIssue != null) {
                    main.post {
                        if (token == analysisToken) {
                            hintView?.update(
                                usedCalibration, result.flipped, null, emptyList(), "",
                                "识别不可靠：$gridIssue",
                                cells = result.cells,
                            )
                        }
                    }
                    return@Thread
                }

                // 画面被弹窗压暗时颜色会整体失真（红棋容易被读成黑棋），
                // 这种「错得很有结构」的结果比识别失败更危险，直接拒绝分析。
                val sceneIssue = result.issues.firstOrNull {
                    it.contains("偏暗") || it.contains("遮挡")
                }
                if (sceneIssue != null) {
                    main.post {
                        if (token == analysisToken) {
                            hintView?.update(
                                usedCalibration, result.flipped, null, emptyList(), "",
                                "识别不可靠：$sceneIssue",
                                cells = result.cells,
                            )
                        }
                    }
                    return@Thread
                }

                // 先确认局面可开局；不能开局说明是识别问题，绝不能当成「死局」
                val playableReason = Fen.playableReason(result.board)
                if (playableReason != null) {
                    main.post {
                        if (token == analysisToken) {
                            hintView?.update(
                                usedCalibration, result.flipped, null, emptyList(), "",
                                "识别不可靠：$playableReason",
                                cells = result.cells,
                            )
                        }
                    }
                    return@Thread
                }
                if (!Rules.hasLegalMoves(result.board, sideGuess.side)) {
                    val who = if (sideGuess.side == Pieces.RED) "红" else "黑"
                    main.post {
                        if (token == analysisToken) {
                            hintView?.update(
                                usedCalibration, result.flipped, null, emptyList(), "",
                                "${who}方无合法着法（死局）",
                                cells = result.cells,
                            )
                        }
                    }
                    return@Thread
                }

                val perspective = playerSide(result)
                main.post {
                    if (token == analysisToken) {
                        hintView?.update(
                            usedCalibration, result.flipped, null, emptyList(), "", null,
                        )
                        hintView?.setInfo(
                            listOf("思考中…", "引擎准备中…"),
                            sideSummary(result, sideGuess.side, perspective),
                        )
                    }
                }
                val engine = EngineHolder.get(this, settings)
                val onInfo: (EngineProgress) -> Unit = { info ->
                    postSearchInfo(token, result, sideGuess.side, perspective, info)
                }

                val engineResult = try {
                    engine.analyse(result.board, sideGuess.side, settings.movetimeMs, onInfo)
                } catch (t: Throwable) {
                    if (cancelRequested || token != analysisToken) return@Thread
                    Log.w(TAG, "engine failed, restart once", t)
                    val fresh = EngineHolder.restart(this, settings)
                    fresh.analyse(result.board, sideGuess.side, settings.movetimeMs, onInfo)
                }
                if (cancelRequested || token != analysisToken) return@Thread

                // 适配器已把 bestmove 解成 Move；这里再校验一次合法性，
                // 绝不能把走到棋盘外的着法画给用户。
                var move = engineResult.bestMove
                var illegalBest = false
                if (move != null && !Rules.isLegalMove(result.board, move, sideGuess.side)) {
                    Log.w(TAG, "engine bestmove illegal: ${move.fromX},${move.fromY}->${move.toX},${move.toY}")
                    move = null
                    illegalBest = true
                }
                val pv = if (move == null) emptyList() else engineResult.pv
                val scoreText = scoreText(
                    engineResult.scoreCp,
                    engineResult.mateIn,
                    sideGuess.side,
                    perspective,
                )
                val notation = move?.let { Notation.notate(result.board, it) }
                // 引擎自己报的失败原因必须显示出来。早期这里完全不读
                // engineResult.error，七种失败（未加载权重/超时/局面被拒/
                // 进程已退出/无响应……）全部被压成一句「引擎未给出着法」，
                // 用户根本没法判断该去做什么。
                val engineError = engineResult.error
                val notice = when {
                    illegalBest -> "引擎着法不在合法着法内，已忽略"
                    result.issues.isNotEmpty() -> result.issues.first()
                    notation == null && engineError != null -> "引擎失败：$engineError"
                    notation == null -> "引擎未给出着法"
                    else -> null
                }
                val sideText = sideSummary(result, sideGuess.side, perspective)
                val infoLines = ArrayList<String>(4).apply {
                    add(if (scoreText.isEmpty()) "—" else scoreText)
                    add(notation ?: if (illegalBest) "着法非法" else "未给出着法")
                    add(
                        buildString {
                            engineResult.depth?.let { append("深度 $it") }
                            engineResult.nodes?.let {
                                if (isNotEmpty()) append(" · ")
                                append("节点 ${formatNodes(it)}")
                            }
                            if (isNotEmpty()) append(" · ")
                            append("${engineResult.elapsedMs.toInt()}ms")
                        },
                    )
                    add(sideText)
                }

                main.post {
                    if (token == analysisToken) {
                        hintView?.update(
                            usedCalibration,
                            result.flipped,
                            move,
                            pv.drop(1),
                            scoreText,
                            notice,
                            infoLines,
                            sideText,
                            // 箭头出来了，逐格「棋名 + 置信度」也一起重设，
                            // 保证任何一条分支都不会把标注弄丢。
                            cells = result.cells,
                        )
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "analyse failed", t)
                if (!cancelRequested) toast("分析失败：${t.message}")
                main.post {
                    reattachAfterCapture(
                        removedHint, removedTrigger, removedChip, hp, tp, cp,
                    )
                }
            } finally {
                bitmap?.recycle()
                busy = false
                cancelRequested = false
                // 取消时 analysisToken 已自增，但 activeToken 仍是本次 worker；
                // 只有「本次 worker 仍是最后一次」时才恢复按钮，避免覆盖新分析。
                if (activeToken == token) {
                    activeToken = 0
                    main.post {
                        if (!editing) trigger?.text = "分"
                    }
                }
            }
        }.start()
    }

    private fun cancelAnalysis() {
        cancelRequested = true
        analysisToken++
        runCatching { EngineHolder.get(this, SettingsStore.load(this)).stop() }
        toast("已取消分析")
    }

    private fun playerSide(recognition: Recognition): Int = when (settings.playerSide) {
        Pieces.RED, Pieces.BLACK -> settings.playerSide
        else -> if (recognition.flipped) Pieces.BLACK else Pieces.RED
    }

    /** 评分统一成「玩家方视角」：正分=对玩家有利。 */
    private fun scoreText(
        scoreCp: Int?,
        mateIn: Int?,
        sideToMove: Int,
        perspective: Int,
    ): String {
        val sign = if (sideToMove == perspective) 1 else -1
        if (mateIn != null) {
            val n = abs(mateIn)
            return if (mateIn * sign > 0) "胜 $n 步杀" else "负 $n 步杀"
        }
        if (scoreCp != null) return String.format("%+.2f", sign * scoreCp / 100.0)
        return ""
    }

    private fun sideSummary(
        recognition: Recognition,
        sideToMove: Int,
        perspective: Int,
    ): String {
        val view = if (recognition.flipped) "黑方视角" else "红方视角"
        val turn = if (sideToMove == perspective) "轮到你走" else "轮对方走"
        val basis = when {
            settings.forcedSideToMove != AnalysisSettings.SIDE_AUTO -> "手动轮走"
            recognition.sideReason.contains("被将军") -> "被将军"
            recognition.sideReason.contains("不一致") -> "设置优先"
            else -> "截图方向"
        }
        return "$view · $turn（$basis）"
    }

    private fun postSearchInfo(
        token: Int,
        recognition: Recognition,
        sideToMove: Int,
        perspective: Int,
        info: EngineProgress,
    ) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastInfoUiMs < INFO_THROTTLE_MS) return
        lastInfoUiMs = now

        val score = scoreText(info.scoreCp, info.mateIn, sideToMove, perspective)
        val firstPv = info.pv?.split(" ")?.firstOrNull()?.let { Iccs.parse(it) }
        val pvText = firstPv?.let { Notation.notate(recognition.board, it) } ?: ""
        val sideText = sideSummary(recognition, sideToMove, perspective)
        val lines = ArrayList<String>(3).apply {
            add("思考中…")
            add(
                buildString {
                    info.depth?.let { append("深度 $it") }
                    if (score.isNotEmpty()) {
                        if (isNotEmpty()) append(" · ")
                        append(score)
                    }
                },
            )
            if (pvText.isNotEmpty()) add("当前 $pvText")
        }
        main.post {
            if (token != analysisToken || !busy) return@post
            hintView?.setInfo(lines, sideText)
        }
    }

    private fun formatNodes(nodes: Long): String = when {
        nodes >= 1_000_000 -> String.format("%.1fM", nodes / 1_000_000.0)
        nodes >= 1_000 -> String.format("%.0fK", nodes / 1_000.0)
        else -> nodes.toString()
    }

    private fun cycleForcedSide() {
        // 先读最新设置：用户可能刚在主界面改了思考时间/线程，不能拿悬浮层
        // 打开时缓存的旧值把那些改动覆盖回去。
        val latest = SettingsStore.load(this)
        settings = latest.copy(
            forcedSideToMove = AnalysisSettings.cycleSide(latest.forcedSideToMove),
        )
        SettingsStore.save(this, settings)
        sideChip?.text = sideChipText(settings.forcedSideToMove)
        toast("轮走方：${AnalysisSettings.sideLabel(settings.forcedSideToMove)}")
    }

    private fun sideChipText(side: Int): String = when (side) {
        Pieces.RED -> "红"
        Pieces.BLACK -> "黑"
        else -> "自"
    }

    // ---------------------------------------------------------------- 微调

    /**
     * 微调模式：把网格直接叠在**真实游戏画面**上。
     *
     * 定标页只能拿到「打开定标时的那一帧」，而真实对局页可能有分析条、
     * 状态栏等布局差异，导致网格差十几像素。这里让用户对着实际棋盘拖动
     * 网格、双指缩放，点「存」写入。
     */
    private fun enterEditMode() {
        if (editing) return
        if (busy) {
            toast("正在分析，请稍候再微调")
            return
        }
        val capture = ScreenCaptureService.instance ?: run {
            toast("请先在主界面「开始抓屏」")
            return
        }
        val hint = hintView ?: return
        val cal = lastCalibration?.takeIf {
            it.imageWidth == capture.captureWidth &&
                it.imageHeight == capture.captureHeight
        } ?: CalibrationStore(this)
            .candidatesFor(
                settings.gameSource,
                capture.captureWidth,
                capture.captureHeight,
            ).firstOrNull() ?: run {
            toast("请先在主界面「定标」")
            return
        }

        editing = true
        workingCal = cal
        editStartCal = cal
        hint.calibration = cal
        hint.editing = true
        hint.onTranslate = { dx, dy ->
            workingCal = workingCal?.shift(dx, dy)
            hint.calibration = workingCal
            hint.invalidate()
        }
        hint.onScale = { factor ->
            workingCal = workingCal?.shift(0f, 0f, factor)
            hint.calibration = workingCal
            hint.invalidate()
        }

        hintParams?.let { params ->
            params.flags = params.flags and
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            runCatching { wm?.updateViewLayout(hint, params) }
        }
        sideChip?.visibility = View.GONE
        trigger?.text = "存"
        toast("拖动网格对齐棋盘（双指缩放），点「存」保存；长按「存」取消")
    }

    private fun saveEditMode() {
        workingCal?.let {
            // 手工微调的结果绑定到当前游戏，切游戏后仍能各自记住。
            CalibrationStore(this).save(it.withGame(settings.gameSource))
            lastCalibration = it
        }
        exitEditMode()
        toast("定标已保存，点「分」分析")
    }

    private fun cancelEditMode() {
        workingCal = editStartCal
        exitEditMode()
        toast("已取消微调，恢复原网格")
    }

    private fun exitEditMode() {
        editing = false
        editStartCal = null
        val hint = hintView
        hint?.editing = false
        hint?.onTranslate = null
        hint?.onScale = null
        hint?.clear()
        hintParams?.let { params ->
            params.flags = params.flags or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            runCatching { wm?.updateViewLayout(hint, params) }
        }
        sideChip?.visibility = View.VISIBLE
        trigger?.text = "分"
    }

    // ---------------------------------------------------------------- 工具

    private fun toast(text: String) {
        main.post { Toast.makeText(this, text, Toast.LENGTH_SHORT).show() }
    }

    /**
     * 棋盘区域的平均亮度差（0–255）。只看棋盘，避开状态栏时钟、头像等会动的 UI。
     * 采样步长 12px，1080×2376 下约一万个点，几十毫秒。
     */
    private fun boardDiff(
        a: Bitmap,
        b: Bitmap,
        cal: Calibration,
    ): Double {
        if (a.width != b.width || a.height != b.height) return 999.0
        val w = a.width
        val h = a.height
        val x0 = (cal.left * w).toInt().coerceIn(0, w - 1)
        val x1 = (cal.right * w).toInt().coerceIn(x0 + 1, w)
        val y0 = (cal.top * h).toInt().coerceIn(0, h - 1)
        val y1 = (cal.bottom * h).toInt().coerceIn(y0 + 1, h)
        val bw = x1 - x0
        val bh = y1 - y0
        val size = bw * bh
        if (diffPixelsA.size < size) diffPixelsA = IntArray(size)
        if (diffPixelsB.size < size) diffPixelsB = IntArray(size)
        // 一次 getPixels 比几万次 getPixel 的 JNI 往返快得多。
        a.getPixels(diffPixelsA, 0, bw, x0, y0, bw, bh)
        b.getPixels(diffPixelsB, 0, bw, x0, y0, bw, bh)

        var sum = 0L
        var count = 0
        var y = 0
        while (y < bh) {
            var x = 0
            while (x < bw) {
                val idx = y * bw + x
                val pa = diffPixelsA[idx]
                val pb = diffPixelsB[idx]
                val la = 299 * ((pa shr 16) and 0xFF) + 587 * ((pa shr 8) and 0xFF) +
                    114 * (pa and 0xFF)
                val lb = 299 * ((pb shr 16) and 0xFF) + 587 * ((pb shr 8) and 0xFF) +
                    114 * (pb and 0xFF)
                sum += abs(la - lb)
                count++
                x += 12
            }
            y += 12
        }
        return if (count == 0) 0.0 else sum.toDouble() / (count * 1000.0)
    }

    /**
     * 每次分析都留一份现场：文本总是写；整屏 PNG 只在 debug 或用户开启时写。
     *
     * 用户报「识别不对」时，直接看 `last-analysis.png / .txt` 就能判断是
     * 定标偏了、页面换了，还是游戏本身有遮罩/动画，不用靠猜。
     */
    private fun dumpDiagnostics(
        bitmap: Bitmap,
        calibration: Calibration,
        recognition: Recognition,
        settings: AnalysisSettings,
    ) {
        try {
            val dir = getExternalFilesDir(null) ?: filesDir
            // 整屏 PNG 默认不写：PNG 编码 + 写盘会给每次分析增加几百毫秒。
            // 需要现场时在主界面把「诊断帧」打开。
            if (settings.saveDiagnosticFrame) {
                java.io.File(dir, "last-analysis.png").outputStream().use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
            }
            val w = bitmap.width
            val h = bitmap.height
            java.io.File(dir, "last-analysis.txt").writeText(
                buildString {
                    appendLine("time=${System.currentTimeMillis()}")
                    appendLine("frame=${w}x${h}")
                    appendLine(
                        "cal=" +
                            "${(calibration.left * w).toInt()}," +
                            "${(calibration.top * h).toInt()}," +
                            "${(calibration.right * w).toInt()}," +
                            "${(calibration.bottom * h).toInt()}",
                    )
                    appendLine(
                        "pieces=${recognition.occupied().size} " +
                            "flipped=${recognition.flipped} " +
                            "misaligned=${recognition.misaligned} " +
                            "align=${String.format("%.3f", recognition.alignmentMean())}",
                    )
                    appendLine(
                        "side=${recognition.sideToMove} " +
                            "reason=${recognition.sideReason}",
                    )
                    appendLine("fen=${Fen.serialize(recognition.board, recognition.sideToMove)}")
                    appendLine("issues=${recognition.issues}")
                    appendLine(
                        "settings=movetime:${settings.movetimeMs} " +
                            "threads:${settings.effectiveThreads()} " +
                            "hash:${settings.hashMb} " +
                            "player:${settings.playerSide} " +
                            "forced:${settings.forcedSideToMove}",
                    )
                },
            )
        } catch (t: Throwable) {
            Log.w(TAG, "dump diagnostics failed", t)
        }
    }

    /** 按住拖动改位置；短按分析；长按进入网格微调；微调模式下点按保存。 */
    private inner class DragTouch : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        private var moved = false
        private var downTime = 0L

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            val params = triggerParams ?: return false
            val manager = wm ?: return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    downTime = SystemClock.elapsedRealtime()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (abs(dx) > 12f || abs(dy) > 12f) moved = true
                    if (moved) {
                        params.x = startX + dx.toInt()
                        params.y = startY + dy.toInt()
                        runCatching { manager.updateViewLayout(view, params) }
                        sideChipParams?.let { cp ->
                            cp.x = chipLeftFor(params)
                            cp.y = chipTopFor(params)
                            runCatching { sideChip?.let { manager.updateViewLayout(it, cp) } }
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        val held = SystemClock.elapsedRealtime() - downTime
                        when {
                            editing -> {
                                if (held >= 600) cancelEditMode() else saveEditMode()
                            }
                            busy -> analyseNow()
                            held >= 600 -> enterEditMode()
                            else -> analyseNow()
                        }
                    }
                    return true
                }
            }
            return false
        }
    }
}
