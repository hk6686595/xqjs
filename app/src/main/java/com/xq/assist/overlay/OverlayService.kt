package com.xq.assist.overlay

import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.HandlerThread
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
import com.xq.assist.capture.CellGuess
import com.xq.assist.capture.GameSource
import com.xq.assist.capture.LiveTracker
import com.xq.assist.capture.Recognition
import com.xq.assist.capture.Recognizer
import com.xq.assist.capture.TemplateSet
import com.xq.assist.core.Board
import com.xq.assist.core.Fen
import com.xq.assist.core.Iccs
import com.xq.assist.core.Move
import com.xq.assist.core.MoveInference
import com.xq.assist.core.Notation
import com.xq.assist.core.Pieces
import com.xq.assist.core.Rules
import com.xq.assist.engine.AnalysisSettings
import com.xq.assist.engine.EngineHolder
import com.xq.assist.engine.EngineOutcome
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
         * 实时标注的轮询间隔。
         *
         * 100ms 只是「看有没有新帧」的频率；抓屏缓存没变化时会直接跳过，
         * 不会真的去扫 90 格，所以静态画面下开销可以忽略。
         */
        private const val LIVE_INTERVAL_MS = 100L

        /** 实时标注期间让抓屏缓存也跟着提到 100ms，否则最快也只有 200ms 的新帧。 */
        private const val LIVE_CAPTURE_INTERVAL_MS = 100L

        /**
         * 棋盘和画面持续对不上多久后，暂停实时跟随并提示用户点「分」。
         *
         * 增量跟随一旦漏/错一手就很难自愈；这里**不做自动整盘识别**，
         * 只停下来交还控制权，避免识别结果擅自改动局面。
         */
        private const val LIVE_UNSYNC_AFTER_MS = 4_000L

        /**
         * 整盘吻合度高于它时，认为「棋盘和画面仍然对得上」。
         *
         * 用于两种情况：这一帧没有可确认的着法（刷新基准继续）、以及暂停后
         * 自动恢复（避免一次误判就永久卡住）。
         */
        private const val LIVE_RECOVER_SCORE = 0.75f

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
    @Volatile
    private var overlayAttached = false
    @Volatile
    private var overlayVisible = true
    private var foregroundWatchRunning = false
    /** 上一次看到的前台包名，仅用于日志去重。 */
    private var lastForegroundPkg: String? = null
    /** 前台当前是否确实是目标游戏（不是助手自己）；实时标注据此决定是否取样。 */
    @Volatile
    private var gameInForeground = false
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
    @Volatile
    private var editing = false
    private var workingCal: Calibration? = null
    private var editStartCal: Calibration? = null

    /** 最近一次分析实际采用的定标；微调时优先从它开始。 */
    @Volatile
    private var lastCalibration: Calibration? = null

    /**
     * 最近一次通过全部闸门的识别结果（增量识别的上一帧基准）。
     *
     * 只保存识别结果与每格指纹，不保存整张 Bitmap：1080×2400 的一帧要
     * 10MB 左右，而增量识别只需要「哪一格变化了」，指纹足够。
     */
    @Volatile
    private var lastSnapshot: Recognition? = null

    /** [lastSnapshot] 是用哪套模板/游戏识别出来的；切游戏后必须作废。 */
    @Volatile
    private var lastAnalyzedSource: GameSource? = null

    /**
     * [lastSnapshot] 是否被实时标注改过（而没有经过整盘识别）。
     *
     * 实时标注抓的帧里带着我们自己的标注，格子指纹被污染，不能拿来给下一次
     * 整盘识别做增量复用；所以只要实时改过一次，下一次「分」就老老实实
     * 走整盘识别，成功后清掉这个标记。
     */
    @Volatile
    private var snapshotFromLive = false

    // ---- 实时标注 ----

    private var liveThread: HandlerThread? = null
    private var liveHandler: Handler? = null

    @Volatile
    private var liveRunning = false

    /** 上一次探测的基准帧（带悬浮层的画面）。跨线程读写，必须 volatile。 */
    @Volatile
    private var liveBaseline: Recognizer.FrameProbe? = null

    /**
     * 悬浮层当前是否还画着箭头/信息卡。
     *
     * 这些东西不在棋盘占位对比能排除的区域内，所以它们可见时只能靠帧差
     * （静态内容会抵消）；等实时标注把它们清掉后，才启用「棋盘 vs 画面」
     * 的占位对比。
     */
    @Volatile
    private var overlayExtra = false

    /** 上一次真正扫描过的抓屏帧序号；同一帧不重复扫。 */
    @Volatile
    private var liveLastProbedSerial = -1L

    /**
     * 只信任序号大于它的帧。
     *
     * 清掉箭头/信息卡后，缓存里可能还是带箭头的旧帧；用序号而不是固定延时，
     * 能精确等到「清掉之后新产生的那一帧」再做棋盘占位对比。
     */
    @Volatile
    private var liveTrustAfterSerial = -1L

    /** 第一次发现棋盘和画面对不上的时刻；持续太久就暂停跟随。 */
    @Volatile
    private var liveFirstMismatchAt = 0L

    /** 跟踪已经不可信，暂停实时跟随/自动分析，等用户点「分」重新识别。 */
    @Volatile
    private var livePaused = false

    /**
     * 本盘棋子的参考库（字形 + 字色），由点「分」时的干净帧建立。
     *
     * 实时跟随靠它把每格字形和「本盘已知的这批棋子」比对，用整盘吻合度
     * 判断局面；单帧读错不会累积成错位。
     */
    @Volatile
    private var liveRefs: LiveTracker.Refs? = null

    // ---- 自动分析（对手走完、轮到玩家时直接用跟踪局面求一手） ----

    /** 每次自动分析递增；局面变了/用户点了「分」就让旧结果作废。 */
    @Volatile
    private var autoAnalysisToken = 0

    /** 最近一次自动分析的局面（FEN），避免同一局面重复跑引擎。 */
    @Volatile
    private var autoAnalysisKey: String? = null

    /** 当前悬浮层上箭头指向的那一着（规范化坐标）；玩家照走时优先采纳。 */
    @Volatile
    private var suggestedMove: Move? = null

    /** 串行化「是否要发起自动分析」的判定，避免同一局面被并发重复发起。 */
    private val autoLock = Any()

    /** 用户正在拖「分」按钮；此时画面变化不是走子，跳过检测。 */
    @Volatile
    private var userTouching = false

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
                        // 模板都换了，旧局面不能再当作增量识别的基准。
                        lastSnapshot = null
                        lastAnalyzedSource = null
                        livePaused = false
                        liveRefs = null
                        suggestedMove = null
                        // 上一份定标可能属于另一个游戏，别再拿它做微调起点。
                        lastCalibration = null
                    }
                    hintView?.showCellLabels = settings.showCellLabels
                    hintView?.invalidate()
                    sideChip?.text = sideChipText(settings.forcedSideToMove)
                    // 标注开关或「实时标注」可能刚被改过，按新设置重启轮询。
                    restartLiveIfNeeded()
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
            // 标注/箭头/信息卡一变，实时标注的基准帧立即作废。
            // 再补一次延迟作废：内容变化后要等一帧真正合成、被抓屏缓存到，
            // 免得基准帧仍是我们改之前的旧画面。
            onContentChanged = {
                liveResetBaseline()
                liveHandler?.postDelayed(
                    { if (liveRunning) liveResetBaseline() },
                    260L,
                )
            }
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
            when {
                !settings.showCellLabels ->
                    "悬浮提示已开启（棋子标注已关闭，可在主界面「标注」里打开）"
                settings.liveLabels -> if (settings.autoAnalyze) {
                    "悬浮提示已开启：实时标注 + 自动分析（轮到你时直接出着法）"
                } else {
                    "悬浮提示已开启：实时标注已开，走子后标注会自动跟随"
                }
                else -> "悬浮提示已开启：点「分」分析"
            },
        )
        if (settings.liveLabels && settings.showCellLabels) startLive()
    }

    private fun hideOverlay() {
        // 关闭悬浮层时尽快停下抓帧/精修/搜索。
        cancelRequested = true
        stopForegroundWatch()
        cancelAutoAnalysis()
        stopLive()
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
        // 关掉悬浮层就作废增量识别的基准：下次重新开启时棋盘可能已经换页。
        lastSnapshot = null
        lastAnalyzedSource = null
        snapshotFromLive = false
        autoAnalysisKey = null
        suggestedMove = null
        livePaused = false
        liveRefs = null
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
        if (nowPkg == packageName) {
            gameInForeground = false
            return true
        }
        // 内置清单（含各渠道包）命中即算在游戏里。
        if (settings.gameSource.matchesPackage(nowPkg)) {
            gameInForeground = true
            return true
        }
        // 再认一次运行时学到的包名。
        val learnedHit = learnedPackage()?.let { nowPkg == it || nowPkg.startsWith("$it.") } == true
        gameInForeground = learnedHit
        return learnedHit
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
        // 显示/隐藏会改变画面，实时标注的基准帧立即作废。
        liveResetBaseline()
        Log.i(TAG, "overlay visible=$visible")
        // 切回游戏时如果正好轮到玩家，也直接补一次自动分析。
        if (visible && liveRunning) {
            val snapshot = lastSnapshot
            val calibration = lastCalibration
            if (snapshot != null && calibration != null) {
                maybeAutoAnalyse(snapshot, calibration)
            }
        }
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

        // 用户主动分析：让正在跑的自动分析让位，上一手的提示也作废。
        cancelAutoAnalysis()
        suggestedMove = null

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
        // 分析结果会画箭头/信息卡，这期间实时跟随只用帧差。
        overlayExtra = true
        liveResetBaseline()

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

                // 增量识别：上一帧可信时，先只重识别「像素有变化」的格子，
                // 再用规则反推这 1–2 步走了什么。反推不成立就回退整盘识别。
                var usedCalibration = candidates.first()
                var recognition: Recognition? = null
                var detectedText: String? = null
                var usedIncremental = false

                val previous = lastSnapshot
                val previousCal = lastCalibration
                if (previous != null && previousCal != null &&
                    !snapshotFromLive &&
                    lastAnalyzedSource == settings.gameSource &&
                    previousCal.imageWidth == frame.width &&
                    previousCal.imageHeight == frame.height &&
                    !previous.misaligned &&
                    previous.reuseCells.isNotEmpty() &&
                    Fen.playableReason(previous.board) == null
                ) {
                    val incremental = try {
                        settings.gameSource.recognize(
                            frame, previousCal, tpl,
                            settings.playerSide, settings.forcedSideToMove,
                            prior = previous,
                        )
                    } catch (t: Throwable) {
                        Log.w(TAG, "incremental recognize failed", t)
                        null
                    }
                    if (incremental != null) {
                        val moves = MoveInference.infer(previous.board, incremental.board)
                        if (moves != null) {
                            recognition = incremental
                            usedCalibration = previousCal
                            usedIncremental = true
                            detectedText = describeMoves(previous.board, moves)
                            Log.i(
                                TAG,
                                "incremental ok pieces=${incremental.occupied().size} " +
                                    "moves=$detectedText",
                            )
                        }
                    }
                }

                if (!usedIncremental) {
                    // 逐份已保存定标识别打分，选最清晰的一份。
                    val evaluated = CalibrationPicker.evaluate(
                        frame,
                        candidates,
                        tpl,
                        settings.playerSide,
                        settings.forcedSideToMove,
                        settings.gameSource,
                    )
                    val chosen = CalibrationPicker.best(evaluated)
                    usedCalibration = chosen?.calibration ?: candidates.first()
                    recognition = chosen?.recognition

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

                    // 只有「真的没法用」才自动校正网格：只要候选可用、且不是
                    // 网格类问题、局面也能开局，就直接分析。
                    //
                    // 过去的判据是「平均对齐置信度 ≥0.97 且 issues 为空」，但
                    // issues 里常常只是「多余的马已丢弃」这种已经被超量修正
                    // 处理干净的良性提示；而 alignmentMean 只取 NCC+OCR（不含
                    // NN），象/将本来就到不了 0.97。于是每次点「分」都被判成
                    // 未对齐，白跑一次最长 8 秒的精修，界面还误报「正在校正网格」。
                    //
                    // 局面不可开局（缺将/照面/双方同时被将）仍要精修：那通常
                    // 就是网格差几个像素造成的，正是精修能救的场景。
                    val needsRefine = chosen == null || !chosen.usable ||
                        gridBroken(chosen.recognition) ||
                        Fen.playableReason(chosen.recognition.board) != null
                    if (needsRefine) {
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
                }

                val result = recognition ?: return@Thread
                if (cancelRequested || token != analysisToken) return@Thread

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

                // 局面通过全部闸门，才把这一帧记为「可信的上一帧」。
                // 放在后面而不是识别一出来就记：否则一次被闸门拒掉的坏帧
                // 会被下一轮的增量识别当成基准继续沿用。
                lastCalibration = usedCalibration
                lastSnapshot = result
                lastAnalyzedSource = settings.gameSource
                snapshotFromLive = false
                // 这个局面已经跑过引擎，别让切前台时的自动分析再重复跑一次。
                autoAnalysisKey = Fen.serialize(result.board, sideGuess.side)
                liveResetBaseline()

                // 用这张干净帧为本盘建立「棋子参考库」：之后实时跟随靠它把
                // 每格字形和本盘已知的这批棋子比对，用整盘吻合度判断局面，
                // 单帧读错不会累积成错位。
                liveRefs = null
                runCatching {
                    val cleanProbe = settings.gameSource.probeFrame(frame, usedCalibration)
                    liveRefs = LiveTracker.buildRefs(
                        result.board, cleanProbe, result.flipped,
                    )
                    Log.i(TAG, "live refs built for ${liveRefs?.codes?.size ?: 0} piece kinds")
                }.onFailure { Log.w(TAG, "build live refs failed", it) }

                // 用户主动点「分」完成了一次干净识别：解除跟踪暂停，恢复跟随。
                livePaused = false
                liveFirstMismatchAt = 0L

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
                val infoLines = ArrayList<String>(5).apply {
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
                    // 增量识别时告诉用户「这盘是怎么变成现在这样的」：
                    // 只重识别变化的格子，再用规则反推出实际走过的着法。
                    detectedText?.let { add("增量：$it") }
                    add(sideText)
                }

                main.post {
                    if (token == analysisToken) {
                        suggestedMove = move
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

    /**
     * 识别结果是否属于「网格类问题」——只有这类才值得花时间自动校正。
     *
     * 「多余的马已丢弃」这种已经被超量修正处理干净的提示不算：棋盘本身
     * 是对的，为它重跑精修既慢又会误报。
     */
    private fun gridBroken(recognition: Recognition): Boolean {
        if (recognition.misaligned) return true
        return recognition.issues.any {
            it.contains("网格可能没对齐") ||
                it.contains("已忽略") ||
                it.contains("置信度过低")
        }
    }

    /** 把反推出来的着法序列写成「红炮二平五，黑马8进7」这种可读文本。 */
    private fun describeMoves(before: Board, moves: List<Move>): String {
        if (moves.isEmpty()) return "局面未变化"
        var board = before
        val parts = ArrayList<String>(moves.size)
        for (move in moves) {
            val piece = board.at(move.from)
            val who = if (Pieces.sideOf(piece) == Pieces.RED) "红" else "黑"
            parts.add("$who${Notation.notate(board, move)}")
            board = Rules.makeMove(board, move)
        }
        return parts.joinToString("，")
    }

    // ------------------------------------------------------------ 实时标注

    /**
     * 启动实时标注轮询。
     *
     * 只在「实时标注 + 棋子标注」都开着时运行；它不跑引擎、不做兵种分类，
     * 只看帧差 + 合法着法，把走掉的那颗棋子的标注挪到落点。
     */
    private fun startLive() {
        if (liveRunning) return
        liveRunning = true
        liveResetBaseline()
        ScreenCaptureService.instance?.frameIntervalMs = LIVE_CAPTURE_INTERVAL_MS
        val thread = HandlerThread("xq-live").also { it.start() }
        liveThread = thread
        val handler = Handler(thread.looper)
        liveHandler = handler
        handler.postDelayed(liveTick, LIVE_INTERVAL_MS)
        Log.i(TAG, "live labels started")
    }

    private fun stopLive() {
        if (!liveRunning) return
        liveRunning = false
        liveHandler?.removeCallbacksAndMessages(null)
        liveThread?.quitSafely()
        liveHandler = null
        liveThread = null
        ScreenCaptureService.instance?.frameIntervalMs =
            ScreenCaptureService.DEFAULT_FRAME_INTERVAL_MS
        liveResetBaseline()
        Log.i(TAG, "live labels stopped")
    }

    private fun restartLiveIfNeeded() {
        stopLive()
        if (!settings.liveLabels || !settings.autoAnalyze) cancelAutoAnalysis()
        if (settings.liveLabels && settings.showCellLabels && hintView != null) {
            startLive()
            // 刚打开实时/自动分析时，如果已经轮到玩家，直接补一次。
            if (settings.autoAnalyze) {
                val snapshot = lastSnapshot
                val calibration = lastCalibration
                if (snapshot != null && calibration != null) {
                    maybeAutoAnalyse(snapshot, calibration)
                }
            }
        }
    }

    private fun liveResetBaseline() {
        liveBaseline = null
        liveLastProbedSerial = -1L
        liveFirstMismatchAt = 0L
    }

    /**
     * 棋盘和画面持续对不上太长时，暂停跟踪并提示用户点「分」。
     *
     * 即使抓屏帧没更新（序号不变）也要检查：错位可能是在一次漏检后产生的，
     * 画面此刻是静止的，等新帧可能永远等不到。
     *
     * **这里不做整盘识别**：识别只由用户点「分」主动触发，避免自动动作
     * 擅自改掉局面。
     */
    private fun maybePauseLive(now: Long): Boolean {
        if (liveFirstMismatchAt == 0L) return false
        val mismatchedFor = now - liveFirstMismatchAt
        if (mismatchedFor < LIVE_UNSYNC_AFTER_MS) return false
        liveFirstMismatchAt = 0L
        livePaused = true
        Log.w(TAG, "live tracking lost ${mismatchedFor}ms, pause")
        main.post {
            if (!isShowing || busy) return@post
            cancelAutoAnalysis()
            overlayExtra = true
            hintView?.setInfo(
                listOf("正在重新对位…", "局面暂时对不上，稍候自动恢复；也可点「分」强制重识别"),
                "实时跟随：暂停中",
            )
        }
        return true
    }

    private val liveTick = object : Runnable {
        override fun run() {
            if (!liveRunning) return
            try {
                val active = settings.liveLabels && settings.showCellLabels &&
                    isShowing && !busy && !editing &&
                    overlayVisible && overlayAttached && gameInForeground &&
                    !userTouching
                if (active && !livePaused) {
                    liveStep()
                } else if (active && livePaused) {
                    // 暂停后仍周期性比对：一旦棋盘和画面重新吻合就自动恢复，
                    // 不必非等用户点「分」。
                    if (maybeResumeLive()) {
                        liveStep()
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "live step failed", t)
            } finally {
                if (liveRunning) liveHandler?.postDelayed(this, LIVE_INTERVAL_MS)
            }
        }
    }

    /** 暂停状态下检查能否恢复；能恢复时清掉暂停标记并返回 true。 */
    private fun maybeResumeLive(): Boolean {
        val capture = ScreenCaptureService.instance ?: return false
        val calibration = lastCalibration ?: return false
        val snapshot = lastSnapshot ?: return false
        val refs = liveRefs ?: return false
        val source = settings.gameSource
        if (lastAnalyzedSource != source) return false
        if (calibration.imageWidth != capture.captureWidth ||
            calibration.imageHeight != capture.captureHeight
        ) {
            return false
        }

        val probe = try {
            capture.withLatestFrame { frame -> source.probeFrame(frame, calibration) }?.second
        } catch (t: Throwable) {
            null
        } ?: return false

        val score = LiveTracker.score(
            snapshot.board, snapshot.flipped, probe, refs, source,
        )
        if (score < LIVE_RECOVER_SCORE) return false

        livePaused = false
        liveFirstMismatchAt = 0L
        liveBaseline = probe
        liveLastProbedSerial = capture.frameSerial
        Log.i(TAG, "live resumed score=$score")
        main.post {
            if (!isShowing || busy) return@post
            overlayExtra = true
            hintView?.showLiveLabels(calibration, snapshot.flipped, snapshot.cells)
            overlayExtra = false
        }
        return true
    }

    /**
     * 一次轻量跟随。
     *
     * 两条证据：
     * 1. **棋盘 vs 当前画面的占位**（主判据）：排除右下角标注区域后，只要
     *    某格「棋盘说有子、画面是空」或反过来，就能发现走子。它不依赖上一帧，
     *    所以漏掉一手也不会永久失联；
     * 2. 与上一帧的指纹差异：用来给「吃子」消歧（落点一直有子，占位看不出变化）。
     *
     * 箭头/信息卡可见时，占位对比会被箭头污染，这时只用帧差（静态箭头互相
     * 抵消）；实时标注清掉它们后再启用占位对比。棋盘和画面持续对不上、又解释
     * 不了，就自动做一次整盘重同步。
     */
    private fun liveStep() {
        val capture = ScreenCaptureService.instance ?: return
        // 抓屏服务可能在 startLive 之后才启动/重启，这里再兜一次。
        if (capture.frameIntervalMs != LIVE_CAPTURE_INTERVAL_MS) {
            capture.frameIntervalMs = LIVE_CAPTURE_INTERVAL_MS
        }
        val calibration = lastCalibration ?: return
        val snapshot = lastSnapshot ?: return
        val source = settings.gameSource
        if (lastAnalyzedSource != source) return
        if (calibration.imageWidth != capture.captureWidth ||
            calibration.imageHeight != capture.captureHeight
        ) {
            return
        }

        val now = SystemClock.elapsedRealtime()

        // 同一张缓存帧不重复扫描：100ms 一次只是「看有没有新帧」。
        // 画面静止时这一步几乎零开销。
        val serialBefore = capture.frameSerial
        if (serialBefore <= liveTrustAfterSerial) return
        if (serialBefore == liveLastProbedSerial) {
            // 帧没变；但如果棋盘早就和画面对不上，仍然要推进「暂停」计时。
            maybePauseLive(now)
            return
        }

        val probed = capture.withLatestFrame { frame -> source.probeFrame(frame, calibration) }
            ?: return
        val serial = probed.first
        if (serial <= liveTrustAfterSerial) return
        liveLastProbedSerial = serial
        val probe = probed.second

        val flipped = snapshot.flipped
        fun normalize(index: Int): Int {
            if (!flipped) return index
            val x = Board.xOf(index)
            val y = Board.yOf(index)
            return Board.index(Board.COLS - 1 - x, Board.ROWS - 1 - y)
        }
        fun displayIndex(index: Int): Int = normalize(index)

        val left = HashSet<Int>()
        val arrived = HashSet<Int>()
        val changed = HashSet<Int>()

        // 1) 棋盘 vs 画面占位：不依赖上一帧，漏掉一步也能自己发现。
        val probeCompare = !overlayExtra
        if (probeCompare) {
            for (display in 0 until Board.SIZE) {
                val norm = normalize(display)
                val expected = snapshot.board.at(norm) != Pieces.EMPTY
                val actual = source.probeOccupied(probe.cells[display])
                if (expected && !actual) {
                    left.add(norm)
                } else if (!expected && actual) {
                    arrived.add(norm)
                }
            }
        }

        // 2) 与上一帧的指纹差异：静态箭头/标注会抵消，主要给吃子消歧。
        val baseline = liveBaseline
        if (baseline != null) {
            val diff = Recognizer.diffFrames(baseline, probe)
            for (i in diff.changed) changed.add(normalize(i))
            for (i in diff.left) left.add(normalize(i))
            for (i in diff.arrived) arrived.add(normalize(i))
        }
        changed.addAll(left)
        changed.addAll(arrived)

        // 棋盘开始变化：先把箭头/信息卡收掉。它们会正好压在落点棋子上，
        // 污染整盘比对；等清掉之后的干净帧再判定这一步。
        if (overlayExtra && (left.isNotEmpty() || arrived.isNotEmpty())) {
            liveBaseline = null
            liveLastProbedSerial = -1L
            liveFirstMismatchAt = 0L
            main.post {
                if (!isShowing || busy) return@post
                hintView?.showLiveLabels(calibration, snapshot.flipped, snapshot.cells)
                overlayExtra = false
                liveBaseline = null
                liveLastProbedSerial = -1L
                liveTrustAfterSerial = ScreenCaptureService.instance?.frameSerial ?: -1L
            }
            return
        }

        if (left.isEmpty() && arrived.isEmpty()) {
            liveBaseline = probe
            liveFirstMismatchAt = 0L
            return
        }

        // 整盘吻合度判定：拿每格字形和**本盘已知的这批棋子**比对，看哪个合法
        // 着法能解释出最吻合的布局。每帧独立判定，单帧读错不会累积。
        val refs = liveRefs ?: return
        val located = LiveTracker.locate(
            board = snapshot.board,
            flipped = snapshot.flipped,
            probe = probe,
            refs = refs,
            source = source,
            changed = true,
        )
        if (located == null || located.moves.isEmpty()) {
            // 这一帧还解释不了（动画中、弹窗、或帧太早）：先看整盘是否其实
            // 仍然吻合——吻合就只是「这帧没有可确认的着法」，不必暂停。
            val best = LiveTracker.score(
                snapshot.board, snapshot.flipped, probe, refs, source,
            )
            if (best >= LIVE_RECOVER_SCORE) {
                liveBaseline = probe
                liveFirstMismatchAt = 0L
                return
            }
            Log.i(TAG, "live pending score=$best changed=${changed.size}")
            if (liveFirstMismatchAt == 0L) liveFirstMismatchAt = now
            maybePauseLive(now)
            return
        }
        val moves = located.moves
        if (busy || lastSnapshot !== snapshot) return

        val updated = applyLiveMoves(snapshot, moves) ?: return
        lastSnapshot = updated
        snapshotFromLive = true
        liveFirstMismatchAt = 0L
        // 这一手已经落地，界面上那条提示不再有效。
        suggestedMove = null

        // 这一帧的棋盘内容已是新局面；标注区域被排除，可以直接当下一轮基准。
        liveBaseline = probe
        val clearedExtra = overlayExtra
        if (clearedExtra) liveBaseline = null

        Log.i(
            TAG,
            "live update: ${describeMoves(snapshot.board, moves)} " +
                "score=${String.format(java.util.Locale.US, "%.3f", located.score)}",
        )
        main.post {
            if (!isShowing || busy) return@post
            hintView?.showLiveLabels(calibration, updated.flipped, updated.cells)
            if (clearedExtra) {
                // 箭头/信息卡已经清掉。只信任这之后新产生的帧：抓屏缓存里可能
                // 还残留带箭头的旧帧，用序号精确挡住，而不是猜一个固定延时。
                overlayExtra = false
                liveBaseline = null
                liveLastProbedSerial = -1L
                liveTrustAfterSerial =
                    ScreenCaptureService.instance?.frameSerial ?: serial
            }
        }

        // 局面变了：上一手的引擎着法作废。如果现在轮到玩家，直接用新局面向
        // 引擎求一手——不再抓帧/识别，识别只留作点「分」时的兜底。
        cancelAutoAnalysis()
        maybeAutoAnalyse(updated, calibration)
    }

    /**
     * 把着法应用到上一帧的棋盘/标注上，生成新的快照。
     *
     * 实时标注不重新分类，直接沿用「起点那枚棋子」的兵种、阵营与置信度，
     * 把它挪到落点；被吃的棋子连标注一起消失。
     */
    private fun applyLiveMoves(snapshot: Recognition, moves: List<Move>): Recognition? {
        val board = snapshot.board.copy()
        val cells = ArrayList<CellGuess>(Board.SIZE)
        val byIndex = HashMap<Int, CellGuess>(Board.SIZE)
        for (cell in snapshot.cells) {
            val copy = CellGuess(
                cell.x, cell.y, cell.piece, cell.confidence,
                cell.runnerUp, cell.alignmentConfidence, cell.warm,
            )
            cells.add(copy)
            byIndex[Board.index(cell.x, cell.y)] = copy
        }
        if (cells.size != Board.SIZE) return null

        var lastMoverSide = -1
        for (move in moves) {
            val source = byIndex[move.from] ?: return null
            val target = byIndex[move.to] ?: return null
            val piece = source.piece
            if (piece == Pieces.EMPTY) return null
            lastMoverSide = Pieces.sideOf(piece)

            target.piece = piece
            target.confidence = source.confidence
            target.runnerUp = source.runnerUp
            target.alignmentConfidence = source.alignmentConfidence
            target.warm = source.warm

            source.piece = Pieces.EMPTY
            source.confidence = 0f
            source.runnerUp = Pieces.EMPTY
            source.alignmentConfidence = 0f

            board.setAt(move.to, piece)
            board.setAt(move.from, Pieces.EMPTY)
        }

        val flipped = snapshot.flipped
        // 轮走方按「实际走子顺序」推进：
        // - 一步：最后走子的另一方；
        // - 两步（当前最多两步）：走完两步仍回到批处理前的同一方，
        //   用奇偶性判断，避免两步着法先后顺序推断错误时把轮走方也带偏。
        val sideToMove = when {
            moves.size == 1 && lastMoverSide >= 0 -> Pieces.otherSide(lastMoverSide)
            moves.size % 2 == 0 -> snapshot.sideToMove
            lastMoverSide >= 0 -> Pieces.otherSide(lastMoverSide)
            else -> snapshot.sideToMove
        }
        val sideReason = "实时标注：按走子顺序推断"

        val reuse = HashMap<Int, CellGuess>(Board.SIZE)
        for (cell in cells) {
            val dx = if (flipped) Board.COLS - 1 - cell.x else cell.x
            val dy = if (flipped) Board.ROWS - 1 - cell.y else cell.y
            reuse[Board.index(dx, dy)] = CellGuess(
                dx, dy, cell.piece, cell.confidence,
                cell.runnerUp, cell.alignmentConfidence, cell.warm,
            )
        }

        return Recognition(
            board,
            cells,
            emptyList(),
            flipped,
            false,
            sideToMove,
            sideReason,
            reuse,
            // 这一帧带着悬浮层，指纹不能用于下一次整盘识别；等下一次
            // 「分」整盘识别成功后才会重新建立干净的基准。
            emptyMap(),
        )
    }

    // ------------------------------------------------------------ 自动分析

    /**
     * 取消当前自动分析。
     *
     * 局面一变（玩家/对手又走了一步）或者用户点了「分」，旧的着法就不再成立；
     * token 让后台线程知道结果已作废，stop 让 UCI 引擎尽快结束搜索。
     * 象眼无法中断，但结果同样会被 token 丢掉。
     */
    private fun cancelAutoAnalysis() {
        synchronized(autoLock) { autoAnalysisToken++ }
        EngineHolder.current?.stop()
    }

    /**
     * 自动分析里的「我方」：**棋盘下方那一方**。
     *
     * 用户明确要求：下方就是自己的棋子，开局按屏幕方向判断执红还是执黑。
     * 这里不复用「我执」设置，避免设置与真实方向不一致时，在对方回合误出招。
     */
    private fun livePlayerSide(recognition: Recognition): Int =
        if (recognition.flipped) Pieces.BLACK else Pieces.RED

    /**
     * 轮到玩家时，直接用**实时跟踪到的局面**跑引擎，不做整盘识别。
     *
     * 识别只在用户点「分」时作为兜底；这里的局面来自逐手验证过的跟踪棋盘。
     */
    private fun maybeAutoAnalyse(recognition: Recognition, calibration: Calibration) {
        if (!settings.liveLabels || !settings.autoAnalyze) return
        if (livePaused) return
        if (busy || editing || !isShowing || !overlayVisible || !gameInForeground) return
        val perspective = livePlayerSide(recognition)
        // 只在「轮到我方（棋盘下方）」时出招；对方回合一律不给提示。
        if (recognition.sideToMove != perspective) return
        if (recognition.issues.isNotEmpty()) return
        if (Fen.playableReason(recognition.board) != null) return
        if (!Rules.hasLegalMoves(recognition.board, recognition.sideToMove)) return
        if (!EngineHolder.isAvailable(this, settings.engineKind)) return

        val key = Fen.serialize(recognition.board, recognition.sideToMove)
        val token = synchronized(autoLock) {
            if (key == autoAnalysisKey) return
            autoAnalysisKey = key
            ++autoAnalysisToken
        }
        Log.i(TAG, "auto analyse side=${recognition.sideToMove} $key")

        main.post {
            if (token != autoAnalysisToken || !isShowing || busy) return@post
            // 马上会画信息卡/箭头，实时跟随这期间只用帧差。
            overlayExtra = true
            val who = if (perspective == Pieces.RED) "红" else "黑"
            hintView?.showCellLabels = settings.showCellLabels
            hintView?.setInfo(
                listOf("思考中…", "自动分析 · 我方执$who"),
                sideSummary(recognition, recognition.sideToMove, perspective) + " · 自动",
            )
        }

        Thread {
            val outcome = try {
                val engine = EngineHolder.get(this, settings)
                engine.analyse(
                    recognition.board,
                    recognition.sideToMove,
                    settings.movetimeMs,
                    null,
                )
            } catch (t: Throwable) {
                if (token == autoAnalysisToken) Log.w(TAG, "auto analyse failed", t)
                null
            }
            if (token != autoAnalysisToken) return@Thread
            main.post {
                if (token != autoAnalysisToken || !isShowing || busy) return@post
                if (outcome == null) {
                    autoAnalysisKey = null
                    overlayExtra = true
                    hintView?.setInfo(
                        listOf("自动分析失败", "点「分」识别兜底"),
                        sideSummary(recognition, recognition.sideToMove, perspective) + " · 自动",
                    )
                } else {
                    showAutoOutcome(recognition, calibration, outcome, perspective)
                }
            }
        }.start()
    }

    /** 把自动分析结果画到悬浮层上（与手动分析的结果卡一致）。 */
    private fun showAutoOutcome(
        recognition: Recognition,
        calibration: Calibration,
        outcome: EngineOutcome,
        perspective: Int,
    ) {
        val sideToMove = recognition.sideToMove
        var move = outcome.bestMove
        var illegal = false
        if (move != null && !Rules.isLegalMove(recognition.board, move, sideToMove)) {
            move = null
            illegal = true
        }
        if (move == null) {
            // 这次没给出可用着法：允许下一次局面检查/切换前台后重试。
            autoAnalysisKey = null
        }

        val score = scoreText(outcome.scoreCp, outcome.mateIn, sideToMove, perspective)
        val notation = move?.let { Notation.notate(recognition.board, it) }
        val sideText = sideSummary(recognition, sideToMove, perspective) + " · 自动"
        val notice = when {
            illegal -> "引擎着法不在合法着法内，已忽略"
            move == null -> "自动分析未给出着法（可点「分」重试）"
            else -> null
        }
        val lines = ArrayList<String>(4).apply {
            add(if (score.isEmpty()) "—" else score)
            add(notation ?: if (illegal) "着法非法" else "未给出着法")
            add(
                buildString {
                    outcome.depth?.let { append("深度 $it") }
                    outcome.nodes?.let {
                        if (isNotEmpty()) append(" · ")
                        append("节点 ${formatNodes(it)}")
                    }
                    if (isNotEmpty()) append(" · ")
                    append("${outcome.elapsedMs.toInt()}ms")
                },
            )
            add(sideText)
        }

        overlayExtra = true
        suggestedMove = move
        hintView?.update(
            calibration,
            recognition.flipped,
            move,
            if (move == null) emptyList() else outcome.pv.drop(1),
            score,
            notice,
            lines,
            sideText,
            cells = recognition.cells,
        )
        Log.i(TAG, "auto result ${notation ?: "none"} cp=${outcome.scoreCp} mate=${outcome.mateIn}")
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
        // 圆片文案变了，实时标注的基准帧需要重取。
        liveResetBaseline()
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
        liveResetBaseline()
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
            // 网格改过了，上一帧的格子指纹对不上当前网格，作废增量基准。
            lastSnapshot = null
            lastAnalyzedSource = null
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
        liveResetBaseline()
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
                    userTouching = true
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
                    userTouching = false
                    if (moved) liveResetBaseline()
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
                MotionEvent.ACTION_CANCEL -> {
                    userTouching = false
                    liveResetBaseline()
                    return true
                }
            }
            return false
        }
    }
}
