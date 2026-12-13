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
import com.xq.assist.capture.CalibrationStore
import com.xq.assist.capture.CellGuess
import com.xq.assist.capture.GameSource
import com.xq.assist.capture.LiveTracker
import com.xq.assist.capture.PixelProbe
import com.xq.assist.capture.Recognition
import com.xq.assist.capture.SideGuess
import com.xq.assist.capture.YoloDetector
import com.xq.assist.capture.YoloRecognizer
import com.xq.assist.core.Board
import com.xq.assist.core.Fen
import com.xq.assist.core.Iccs
import com.xq.assist.core.Move
import com.xq.assist.core.MarkerTurn
import com.xq.assist.core.MoveInference
import com.xq.assist.core.Notation
import com.xq.assist.core.Pieces
import com.xq.assist.core.Rules
import com.xq.assist.core.TurnFallback
import com.xq.assist.engine.AnalysisSettings
import com.xq.assist.engine.EngineHolder
import com.xq.assist.engine.EngineKind
import com.xq.assist.engine.EngineOutcome
import com.xq.assist.engine.EngineProgress
import com.xq.assist.engine.SettingsStore
import com.xq.assist.engine.TrackingMode
import com.xq.assist.engine.Uci
import com.xq.assist.service.ScreenCaptureService
import com.xq.assist.ui.SetupActivity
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

        /**
         * 实时跟随的轮询间隔。
         *
         * 一轮只做 90 格像素采样 + 帧差（几毫秒），**不跑模型**，所以能压到
         * 100ms：走子后标注基本是一拍之内跟上，自动分析也不用再等。
         * 画面静止时这一轮只花「帧序号没变」的一次判断。
         */
        private const val LIVE_INTERVAL_MS = 100L

        /** 「分」旁边并排的圆片数量：轮走方 / 标注 / 引擎 / 暂停 / 对方提示。 */
        private const val CHIP_SLOTS = 5

        /**
         * 按钮底色透明度：50%。
         *
         * 悬浮层压在棋盘上，实心底会把棋子挡死；半透明既看得见下面的棋子，
         * 又足够把「分」这类文字衬出来。128/255 ≈ 50%。
         */
        private const val CHIP_FILL_ALPHA = 128

        /** 诊断帧归档组数上限（每组 png + txt）。 */
        private const val DIAG_ARCHIVE_KEEP = 20

        /**
         * 实时跟随期间抓屏服务的缓存帧间隔。
         *
         * 跟随轮询只做 90 格像素采样（几毫秒），真正的成本在抓屏转 Bitmap；
         * 调到 100ms 才能让「走子 → 标注跟上」落在一拍之内。
         */
        private const val LIVE_CAPTURE_INTERVAL_MS = 100L

        /** 画面连续对不上多久后暂停跟踪，等自动恢复或用户点「分」。 */
        private const val LIVE_UNSYNC_AFTER_MS = 4_000L

        /** 整盘吻合度达到这个值才认为「局面和画面仍然对得上」。 */
        private const val LIVE_RECOVER_SCORE = 0.75f

        /**
         * 多份定标择优时的「够用就停」阈值。
         *
         * 满盘 32 子，认到 30 个且对齐均值 0.9 以上就没有继续试别的定标的
         * 必要了。常态下第一份（上次成功的那份）就能命中，点一次「分」
         * 仍然只跑一遍识别。
         */
        private const val TRUSTED_PIECE_COUNT = 30
        private const val TRUSTED_ALIGN = 0.90f

        /** 两份定标分数差小于它时不换：避免相近候选之间逐帧来回跳。 */
        private const val CAL_SCORE_EPS = 0.5f

        /**
         * 暂停后「能恢复」的阈值，故意比 [LIVE_RECOVER_SCORE] 低一些。
         *
         * 两个方向的要求不对称：确认「这一步就是它」要保守（错了会画错一整盘），
         * 而确认「现在可以重新跟了」只需足够可信。以前两边都用 0.75，
         * 结果是暂停之后稍有遮挡/高亮就永远恢复不了，只能点「分」。
         */
        private const val LIVE_RESUME_SCORE = 0.62f


        /** 流式 info 刷界面最短间隔。 */
        private const val INFO_THROTTLE_MS = 120L

        /** 悬浮层自动精修的时间上限（秒）。 */
        private const val AUTO_REFINE_SECONDS = 8.0

        /** 实时识别：判定画面稳定时，两次抓帧的间隔。 */
        private const val RECOGNITION_STABLE_GAP_MS = 160L

        /** 实时识别：稳定检测最多等几次。 */
        private const val RECOGNITION_STABLE_ATTEMPTS = 3

        /** 实时识别：定标不可靠时自动精修的时间上限（秒）。 */
        private const val RECOGNITION_REFINE_SECONDS = 2.5

        /** 实时识别：提示期间落子监视的轮询间隔。 */
        private const val HINT_WATCH_INTERVAL_MS = 150L

        /** 实时识别：提示停留超过该时长后强制重建一次（防止监视漏检卡死）。 */
        private const val HINT_TIMEOUT_MS = 15_000L

        /** 实时识别：检测到落子后，等画面稳定再重新识别的延时。 */
        private const val RECOGNITION_AFTER_MOVE_MS = 250L

        /** 实时识别模式下抓屏缓存间隔（落子监视需要）。 */
        private const val RECOGNITION_CAPTURE_INTERVAL_MS = 150L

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

    /** 只覆盖 AI 信息卡的透明拖动热区：HintView 整窗触摸穿透，卡片单独可拖。 */
    private var panelDragView: View? = null
    private var panelDragParams: WindowManager.LayoutParams? = null
    private var panelAlignHandler: Handler? = null
    private var panelAlignRunning = false
    private var trigger: TextView? = null
    private var triggerParams: WindowManager.LayoutParams? = null
    private var sideChip: TextView? = null
    private var sideChipParams: WindowManager.LayoutParams? = null

    /**
     * 「棋子标注」开关圆片。
     *
     * 标注（每颗棋子右下角的棋名+置信度）是识别后最主要的核对手段，但它
     * 也会压住棋盘本身。用户经常需要在「看标注核对」和「看干净盘面」之间
     * 来回切，为此切回主界面太打断，所以在悬浮层上直接放一个开关。
     */
    private var labelChip: TextView? = null
    private var labelChipParams: WindowManager.LayoutParams? = null

    /**
     * 「轮」纠错圆片：实时识别模式下与标注共用第 1 个位置。
     * 轮走判错时点一下翻到另一方，同一局面以手动为准，走子后自动失效。
     */
    private var turnChip: TextView? = null
    private var turnChipParams: WindowManager.LayoutParams? = null

    /**
     * 手动轮走纠正：key = 局面（忽略轮走的 FEN），value = 纠正后的轮走方。
     * 只对同一局面生效；棋盘一变化就清除，恢复自动判断。
     */
    @Volatile
    private var manualTurnOverride: Pair<String, Int>? = null

    /**
     * 「切引擎」圆片。
     *
     * 与轮走方/标注并排，跟着「分」一起移动。两个引擎按 皮卡鱼 ↔ 象眼
     * 循环，每次切换都会重建引擎实例（线程/Hash 也随之生效）。
     */
    private var engineChip: TextView? = null
    private var engineChipParams: WindowManager.LayoutParams? = null

    /**
     * 「暂停自动识别」圆片。
     *
     * 点一下停止自动跟随/整盘识别与自动提示，用户可以自己走棋；
     * 再点一下恢复。手动「分」/「识」仍可用。
     */
    private var pauseChip: TextView? = null
    private var pauseChipParams: WindowManager.LayoutParams? = null

    /**
     * 「对方回合也提示」圆片：打开后用引擎算对方最佳着法，橙色显示。
     * 只在实时识别模式显示（高亮跟随不做对方提示）。
     */
    private var opponentChip: TextView? = null
    private var opponentChipParams: WindowManager.LayoutParams? = null

    /** 自动识别/提示是否被用户暂停。 */
    @Volatile
    private var trackingPaused = false

    @Volatile
    private var detector: YoloDetector? = null

    @Volatile
    private var detectorSource: GameSource? = null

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
    private val foregroundHandler = Handler(Looper.getMainLooper())

    /** 当前游戏还没有定标：主按钮显示「标」，点击时先在游戏画面里抓一帧。 */
    private var calibrationNeeded = false

    /** 正在抓取定标画面（防止连点重复进入）。 */
    private var calibrationCapture = false

    // ---- 实时识别 ----

    private var recognitionThread: HandlerThread? = null
    private var recognitionHandler: Handler? = null

    @Volatile
    private var recognitionRunning = false

    private var lastRecognition: Recognition? = null
    private var lastRecognitionBoard: Board? = null
    private var lastRecognizedMoveText: String? = null
    private var lastRecognitionCostMs = 0L

    /** 实时识别跟踪到的轮走方：每次按实际走子推进，不依赖识别器的静态推断。 */
    private var lastTurnSide: Int? = null

    /** 连续不确定帧计数：动画中间帧不提交基线，满 2 次才接受重建。 */
    private var uncertainRecognitionStreak = 0

    /**
     * 时间稳定性闸门的待确认局面：吃子动画/颜色聚类抖动会产生子数跳变的
     * 中间帧，单帧差分在这种帧上不可靠。只有连续两次识别出同一局面才提交。
     * 不更新已提交基线 [lastRecognitionBoard]，避免脏帧污染下一轮差分。
     */
    private var pendingStableBoard: Board? = null

    private var hintWatchThread: HandlerThread? = null
    private var hintWatchHandler: Handler? = null

    @Volatile
    private var hintWatchRunning = false

    private var hintWatchBoard: Board? = null
    private var hintWatchCalibration: Calibration? = null
    private var hintWatchBaseline: PixelProbe.FrameProbe? = null
    private var hintWatchFlipped = false
    private var hintShownAt = 0L

    /** 悬浮层的屏幕高度（识别模式吸附按钮用）。 */
    private var screenHeightPx = 0

    /** 悬浮层的屏幕宽度（显示时记录，拖拽时用来判断圆片放左边还是右边）。 */
    private var screenWidthPx = 0

    /**
     * 「分」按钮旁边留给圆片的位置：优先贴左侧，贴边时整体翻到右侧。
     *
     * [slot] 0 = 轮走方，1 = 棋子标注，2 = 切换引擎。**三个圆片必须落在同一侧**：
     * 一个在左一个在右时手指要跳着找，贴着屏幕边缘拖动时更明显。所以是否
     * 翻边按「最外侧那个槽位放得下吗」判断（预留 [CHIP_SLOTS] 整列），
     * 而不是逐个圆片各判各的 —— 否则会出现前两个在左、第三个翻到右边的割裂。
     */
    private fun chipLeftFor(trigger: WindowManager.LayoutParams, slot: Int = 0): Int {
        val size = chipSizePx()
        val step = size + chipGapPx
        val allLeftFit = trigger.x - chipGapPx - size - (CHIP_SLOTS - 1) * step >= 0
        if (allLeftFit) return trigger.x - chipGapPx - size - slot * step
        val right = trigger.x + trigger.width + chipGapPx + slot * step
        return right.coerceAtMost((screenWidthPx - size).coerceAtLeast(0))
    }

    /** 圆片与「分」按钮垂直居中对齐。 */
    private fun chipTopFor(trigger: WindowManager.LayoutParams): Int =
        trigger.y + (trigger.height - chipSizePx()) / 2

    private fun chipSizePx(): Int = (44 * resources.displayMetrics.density).toInt()

    /**
     * 圆形底 + 50% 透明的按钮背景。
     *
     * 不能用 setBackgroundColor：那是方形，四个按钮并排时会看成一块灰板。
     * 这里统一走 OVAL 形状，圆片在小尺寸下也更像「悬浮按钮」。
     *
     * @param rgb 只取 RGB，透明度统一由 [CHIP_FILL_ALPHA] 决定
     */
    private fun circleBackground(rgb: Int): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(Color.argb(CHIP_FILL_ALPHA, Color.red(rgb), Color.green(rgb), Color.blue(rgb)))
        }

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

    /** 最近一次「分」分析成功后的快照；实时跟随以它为基准。 */
    @Volatile
    private var lastSnapshot: Recognition? = null

    /**
     * 上次分析所用的游戏来源。
     *
     * 增量识别只在「同一游戏、同一分辨率、同一份定标」下才成立：换游戏或换
     * 定标后旧快照的格子指纹与坐标系都不再对应，必须退回整盘识别。
     */
    @Volatile
    private var lastAnalyzedSource: GameSource? = null

    /**
     * 上次分析的快照是否来自实时跟随。
     *
     * 跟随期间画面里有悬浮层标注，指纹被污染，不能用它当增量识别的基准。
     */
    @Volatile
    private var snapshotFromLive = false

    /** 增量识别命中次数 / 整盘识别次数 / 最近一次识别耗时（ms），用于观察性能。 */
    private var incrementalHits = 0
    private var fullRecognitions = 0
    private var lastRecognizeMs = 0L

    /**
     * 画面上是否叠着箭头/信息卡。
     *
     * 箭头会正好压住起点与落点两格，此时「棋盘占位 vs 画面」的对比会失真，
     * 只剩帧差可用。判定确认出新局面后立刻把它清掉，用干净帧继续跟随。
     */
    @Volatile
    private var overlayExtra = false

    // ---- 实时标注 ----

    private var liveThread: HandlerThread? = null
    private var liveHandler: Handler? = null

    @Volatile
    private var liveRunning = false

    /** 棋盘与画面持续对不上：暂停判定，但仍周期性尝试恢复。 */
    private var livePaused = false

    /** 本盘棋子的字形参考库；由一次成功的整盘识别建立。 */
    private var liveRefs: LiveTracker.Refs? = null

    /** 上一帧的逐格探测结果（帧差基准）。 */
    private var liveBaseline: PixelProbe.FrameProbe? = null

    /** 上一次处理过的帧序号，同一张缓存帧不重复扫描。 */
    private var liveLastProbedSerial = -1L

    /** 这个序号之前的帧不信任（刚清过箭头，缓存里可能还有旧帧）。 */
    private var liveTrustAfterSerial = -1L

    /** 失配计时起点（0 = 当前吻合）。 */
    private var liveFirstMismatchAt = 0L

    // ---- 自动分析 ----

    private val autoLock = Any()
    private var autoAnalysisKey: String? = null
    private var autoAnalysisToken = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SHOW -> {
                instance = this
                showOverlay()
                runCatching {
                    com.xq.assist.stats.StatsRepository.recordSessionStart(this, "overlay")
                    com.xq.assist.stats.StatsRepository.recordDeviceInfo(this)
                    com.xq.assist.stats.SyncManager.start(this)
                }
            }
            ACTION_HIDE -> {
                runCatching {
                    com.xq.assist.stats.StatsRepository.recordSessionEnd(this, "hide")
                }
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
                    // 换了识别目标就清掉日志去重缓存（包名按来源固定，互不干扰）。
                    if (settings.gameSource != previousSource) {
                        lastForegroundPkg = null
                    }
                    refreshTriggerLabel()
                    hintView?.showCellLabels = settings.showCellLabels
                    hintView?.invalidate()
                    sideChip?.text = sideChipText(settings.forcedSideToMove)
                    labelChip?.let { applyLabelChipLook(it, settings.showCellLabels) }
                    // 主界面也能切引擎，这里同步圆片文案，避免两处显示不一致。
                    engineChip?.let { applyEngineChipLook(it) }
                    opponentChip?.let { applyOpponentChipLook(it) }
                    // 跟随方式/标注/自动分析可能刚改过，按最新设置重新起停；
                    // 模式切换时按钮位置也要重新吸附。
                    applyTrackingLayout()
                    restartTrackingIfNeeded()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cancelRequested = true
        analysisToken++
        runCatching {
            com.xq.assist.stats.StatsRepository.recordSessionEnd(this, "destroy")
        }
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
        screenHeightPx = screenHeight

        val hint = HintView(this).apply {
            showCellLabels = settings.showCellLabels
            panelOffsetX = settings.infoPanelX
            panelOffsetY = settings.infoPanelY
        }
        val hp = WindowManager.LayoutParams(
            screenWidth,
            screenHeight,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_SECURE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }
        manager.addView(hint, hp)

        // 信息卡拖动热区：透明、可触摸、不抢焦点，位置/尺寸跟随卡片矩形。
        val dragView = View(this)
        val dp = WindowManager.LayoutParams(
            1, 1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }
        dragView.setOnTouchListener(PanelDragTouch(hint))
        manager.addView(dragView, dp)
        panelDragView = dragView
        panelDragParams = dp

        val size = (62 * density).toInt()
        val button = TextView(this).apply {
            text = "预"
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setBackground(circleBackground(Color.rgb(76, 122, 107)))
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
            setBackground(circleBackground(Color.rgb(70, 96, 100)))
            // 拖任意一个按钮都能整体移动；没拖动才算点击。
            setOnTouchListener(ChipDragTouch { cycleForcedSide() })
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

        // 第二个圆片：棋子标注开关。和轮走方片同尺寸、同侧排布，
        // 只是往外多让一格，手指按下去不会点错。
        val label = TextView(this).apply {
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setOnTouchListener(ChipDragTouch { toggleCellLabels() })
            applyLabelChipLook(this, settings.showCellLabels)
        }
        val lp = WindowManager.LayoutParams(
            chipSize, chipSize,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = chipLeftFor(tp, 1)
            y = chipTopFor(tp)
        }
        manager.addView(label, lp)

        // 「轮」纠错圆片：和标注共用第 1 个位置（实时识别显示它，高亮跟随
        // 显示标注）。轮走判错时点一下把当前局面的轮走翻过来，立刻重算。
        val turn = TextView(this).apply {
            text = "轮"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setBackground(circleBackground(Color.rgb(76, 122, 107)))
            setOnTouchListener(ChipDragTouch { flipTrackedTurn() })
        }
        val tcp = WindowManager.LayoutParams(
            chipSize, chipSize,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = chipLeftFor(tp, 1)
            y = chipTopFor(tp)
        }
        manager.addView(turn, tcp)

        // 第三个圆片：切引擎。与轮走方/标注**并排**排在同一侧，跟随「分」
        // 一起移动 —— 三个圆片贴边时同侧翻边，手指不用在两处之间跳。
        val engineBtn = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setOnTouchListener(ChipDragTouch { cycleEngine() })
            applyEngineChipLook(this)
        }
        val ep = WindowManager.LayoutParams(
            chipSize, chipSize,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = chipLeftFor(tp, 2)
            y = chipTopFor(tp)
        }
        manager.addView(engineBtn, ep)

        // 第四个圆片：暂停/恢复自动识别与提示。点「停」后可以自己走棋，
        // 再点「开」恢复；手动「分」/「识」不受影响。
        val pauseBtn = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setOnTouchListener(ChipDragTouch { toggleTrackingPaused() })
            applyPauseChipLook(this)
        }
        val pp = WindowManager.LayoutParams(
            chipSize, chipSize,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = chipLeftFor(tp, 3)
            y = chipTopFor(tp)
        }
        manager.addView(pauseBtn, pp)

        // 第五个圆片：对方回合也用引擎算对方最佳着法，橙色显示。
        // 只在实时识别模式可见（高亮跟随模式不做对方提示）。
        val opponentBtn = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setOnTouchListener(ChipDragTouch { toggleOpponentHints() })
            applyOpponentChipLook(this)
        }
        val op = WindowManager.LayoutParams(
            chipSize, chipSize,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = chipLeftFor(tp, 4)
            y = chipTopFor(tp)
        }
        manager.addView(opponentBtn, op)

        hintView = hint
        hintParams = hp
        trigger = button
        triggerParams = tp
        sideChip = chip
        sideChipParams = cp
        labelChip = label
        labelChipParams = lp
        turnChip = turn
        turnChipParams = tcp
        engineChip = engineBtn
        engineChipParams = ep
        pauseChip = pauseBtn
        pauseChipParams = pp
        opponentChip = opponentBtn
        opponentChipParams = op
        isShowing = true
        overlayAttached = true
        overlayVisible = true
        overlayExtra = false

        startPanelAlignLoop()
        warmUpAsync()
        startForegroundWatch()
        applyTrackingLayout()
        restartTrackingIfNeeded()
        refreshTriggerLabel()
        // 没有定标时按钮就是「标」：它是进入游戏后第一件要做的事。
        // 标注关掉时明确说一声：它是「分」分析后最主要的核对手段，
        // 用户很容易在不知情的情况下把它关了，然后以为功能坏了。
        toast(
            when {
                calibrationNeeded ->
                    "还没有定标：点「标」对着棋盘点左上、右下两个交叉点"
                settings.trackingMode == TrackingMode.RECOGNITION ->
                    "实时识别已开启：棋盘干净时自动重认，轮到你走时给提示"
                !settings.showCellLabels ->
                    "悬浮提示已开启（棋子标注已关闭，点旁边「隐」可打开）"
                settings.liveLabels && lastSnapshot == null ->
                    "实时标注已开：先点一次「分」建立基准，之后走子会自动跟随"
                else -> "悬浮提示已开启：点「分」分析；旁边「注」可关棋子标注"
            },
        )
    }

    private fun hideOverlay() {
        // 关闭悬浮层时尽快停下抓帧/精修/搜索。
        cancelRequested = true
        stopLive()
        stopRecognition()
        stopHintWatch()
        cancelAutoAnalysis()
        // 参考库属于「这一局的这一盘」，悬浮层关掉就作废；下次点「分」
        // 会用新的干净帧重建。
        liveRefs = null
        overlayExtra = false
        stopForegroundWatch()
        stopPanelAlignLoop()
        val manager = wm
        if (manager != null) {
            hintView?.let { runCatching { manager.removeView(it) } }
            panelDragView?.let { runCatching { manager.removeView(it) } }
            trigger?.let { runCatching { manager.removeView(it) } }
            sideChip?.let { runCatching { manager.removeView(it) } }
            labelChip?.let { runCatching { manager.removeView(it) } }
            turnChip?.let { runCatching { manager.removeView(it) } }
            engineChip?.let { runCatching { manager.removeView(it) } }
            pauseChip?.let { runCatching { manager.removeView(it) } }
            opponentChip?.let { runCatching { manager.removeView(it) } }
        }
        hintView = null
        panelDragView = null
        panelDragParams = null
        trigger = null
        hintParams = null
        triggerParams = null
        sideChip = null
        sideChipParams = null
        labelChip = null
        labelChipParams = null
        turnChip = null
        turnChipParams = null
        engineChip = null
        engineChipParams = null
        pauseChip = null
        pauseChipParams = null
        opponentChip = null
        opponentChipParams = null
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
     * 2. 前台命中该游戏的固定包名（前缀匹配各渠道包）→ 显示。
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
                "foreground=$nowPkg builtin=${settings.gameSource.packageNames}",
            )
            lastForegroundPkg = nowPkg
        }
        // 自己：保持显示，别让用户在自己界面里看不到按钮。
        if (nowPkg == packageName) return true
        // 固定包名（含各渠道包前缀）命中即算在游戏里。
        return settings.gameSource.matchesPackage(nowPkg)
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
        val l = labelChip
        if (l != null && l.parent == null && !l.isAttachedToWindow) {
            val lp = labelChipParams
            if (lp != null) runCatching { manager.addView(l, lp) }
        }
        val tc = turnChip
        if (tc != null && tc.parent == null && !tc.isAttachedToWindow) {
            val tcp = turnChipParams
            if (tcp != null) runCatching { manager.addView(tc, tcp) }
        }
        val ec = engineChip
        if (ec != null && ec.parent == null && !ec.isAttachedToWindow) {
            val ep = engineChipParams
            if (ep != null) runCatching { manager.addView(ec, ep) }
        }
        val pc = pauseChip
        if (pc != null && pc.parent == null && !pc.isAttachedToWindow) {
            val pp = pauseChipParams
            if (pp != null) runCatching { manager.addView(pc, pp) }
        }
        val oc = opponentChip
        if (oc != null && oc.parent == null && !oc.isAttachedToWindow) {
            val op = opponentChipParams
            if (op != null) runCatching { manager.addView(oc, op) }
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
        // 实时识别模式的标注只在提示时出现，不在常驻圆片里单独开关
        labelChip?.visibility = if (
            v == View.VISIBLE && settings.trackingMode != TrackingMode.RECOGNITION
        ) {
            View.VISIBLE
        } else {
            View.GONE
        }
        // 「轮」纠错只在实时识别模式显示，和标注共用第 1 个位置。
        turnChip?.visibility = if (
            v == View.VISIBLE && settings.trackingMode == TrackingMode.RECOGNITION
        ) {
            View.VISIBLE
        } else {
            View.GONE
        }
        // 引擎圆片同样跟着收起：游戏切到后台时留一个孤零零的圆片没有意义。
        engineChip?.visibility = v
        pauseChip?.visibility = v
        // 对方提示只在实时识别模式可用。
        opponentChip?.visibility = if (
            v == View.VISIBLE && settings.trackingMode == TrackingMode.RECOGNITION
        ) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    private fun reattachAfterCapture(
        h: HintView?,
        t: TextView?,
        c: TextView?,
        lc: TextView?,
        hp: WindowManager.LayoutParams?,
        tp: WindowManager.LayoutParams?,
        cp: WindowManager.LayoutParams?,
        lp: WindowManager.LayoutParams?,
    ) {
        // 分析期间用户可能关闭了悬浮层
        if (!isShowing || hintView !== h) return
        val manager = wm ?: return
        if (h != null && hp != null) runCatching { manager.addView(h, hp) }
        if (t != null && tp != null) runCatching { manager.addView(t, tp) }
        if (c != null && cp != null) runCatching { manager.addView(c, cp) }
        if (lc != null && lp != null) runCatching { manager.addView(lc, lp) }
        // 引擎圆片是临时摘掉的（抓干净帧），这里按字段挂回，不额外传参。
        val ec = engineChip
        if (ec != null && ec.parent == null && !ec.isAttachedToWindow) {
            engineChipParams?.let { runCatching { manager.addView(ec, it) } }
        }
        val pc = pauseChip
        if (pc != null && pc.parent == null && !pc.isAttachedToWindow) {
            pauseChipParams?.let { runCatching { manager.addView(pc, it) } }
        }
        val oc = opponentChip
        if (oc != null && oc.parent == null && !oc.isAttachedToWindow) {
            opponentChipParams?.let { runCatching { manager.addView(oc, it) } }
        }
        val tc = turnChip
        if (tc != null && tc.parent == null && !tc.isAttachedToWindow) {
            turnChipParams?.let { runCatching { manager.addView(tc, it) } }
        }
        // 抓帧时摘过窗口，这里挂回去要同步状态，否则前台联动会以为还没挂。
        // addView 失败时 runCatching 会静默，因此按「视图已挂载」这一事实
        // 判断，而不是只看参数是否非空。
        overlayAttached = h != null && (h.parent != null || h.isAttachedToWindow)
        // 挂回去的 View 会保留挂起前的可见性；若当时正因「游戏不在前台」
        // 被隐藏，这里再收一次，避免刚抓完就闪出来。
        if (!overlayVisible) setOverlayVisible(false, force = true)
    }

    // ------------------------------------------------------------ 实时标注

    /**
     * 实时跟随的轮询线程。
     *
     * 一轮只做「90 格像素采样 + 帧差」（几毫秒），**不跑 YOLO 模型**，
     * 所以可以做到 100ms 一轮。整盘识别只在用户点「分」时发生一次，
     * 那次识别顺便建立参考库（[liveRefs]），之后逐手判定全靠它。
     *
     * 放在独立 HandlerThread 上：采样虽然便宜，但 100ms 一轮的节拍不能被
     * 主线程的绘制抖动带偏。
     */
    private val liveTick = object : Runnable {
        override fun run() {
            if (!liveRunning) return
            val started = SystemClock.elapsedRealtime()
            try {
                val active = settings.liveLabels && settings.showCellLabels &&
                    isShowing && !busy && !editing &&
                    overlayVisible && overlayAttached
                if (active && !livePaused) {
                    liveStep()
                } else if (active) {
                    // 暂停后仍周期性比对：一旦棋盘和画面重新吻合就自动恢复，
                    // 不必非等用户点「分」。
                    maybeResumeLive()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "live step failed", t)
            } finally {
                if (liveRunning) {
                    // 这一轮可能因为多层搜索/追赶跑了几百毫秒。固定 100ms 补发
                    // 会让事件在队列里堆积——上一轮还没画完下一轮又开始，界面
                    // 反而更卡。这里按「本轮实际耗时」补足到目标节拍；真的超时
                    // 就立刻跑下一轮（至少留 20ms 让主线程画一帧）。
                    val spent = SystemClock.elapsedRealtime() - started
                    val delay = maxOf(20L, LIVE_INTERVAL_MS - spent)
                    liveHandler?.postDelayed(this, delay)
                }
            }
        }
    }

    /** 按最新设置起停实时跟随。设置页 / 标注开关 / 悬浮层开关都会调它。 */
    private fun restartTrackingIfNeeded() {
        stopLive()
        stopRecognition()
        stopHintWatch()
        hintView?.clearBoardOverlay()
        overlayExtra = false
        if (trackingPaused) {
            // 用户手动暂停：保持悬浮层但不再自动识别/提示
            hintView?.clearCard()
            refreshTriggerLabel()
            return
        }
        if (settings.trackingMode == TrackingMode.RECOGNITION) {
            if (hintView != null) {
                hintView?.showCellLabels = settings.showCellLabels
                lastRecognition = null
                lastRecognitionBoard = null
                lastTurnSide = null
                uncertainRecognitionStreak = 0
                pendingStableBoard = null
                autoAnalysisKey = null
                if (hasCalibration()) startRecognition() else refreshTriggerLabel()
            }
        } else if (settings.liveLabels && settings.showCellLabels && hintView != null) {
            startLive()
            // 刚打开时如果已经轮到玩家，直接补一次自动分析。
            if (settings.autoAnalyze) {
                val snapshot = lastSnapshot
                val calibration = lastCalibration
                if (snapshot != null && calibration != null) {
                    maybeAutoAnalyse(snapshot, calibration)
                }
            }
        }
        refreshTriggerLabel()
    }

    private fun startLive() {
        if (liveRunning) return
        liveRunning = true
        livePaused = false
        liveFirstMismatchAt = 0L
        liveResetBaseline()
        // 抓屏按 100ms 缓存帧；跟随轮询才有新帧可看。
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

    /**
     * 一次轻量跟随。
     *
     * 两条证据：
     * 1. **棋盘 vs 当前画面的占位**（主判据）：只要某格「棋盘说有子、画面是空」
     *    或反过来，就能发现走子。它不依赖上一帧，漏掉一手也不会永久失联；
     * 2. 与上一帧的指纹差异：用来给「吃子」消歧（落点一直有子，占位看不出变化）。
     *
     * 箭头/信息卡可见时，占位对比会被箭头污染，这时只用帧差（静态箭头互相
     * 抵消）；判定成功后把箭头清掉，再用干净帧继续。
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
        if (detectorSource != source) return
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
            maybePauseLive(now)
            return
        }

        val probed = capture.withLatestFrame { frame ->
            val p = source.probeFrame(frame, calibration)
            // 悬浮箭头收起时才扫游戏高亮：箭头本身也可能偏绿。
            val markers = if (!overlayExtra) {
                PixelProbe.scanHighlightMarkers(frame, calibration)
            } else {
                null
            }
            p to markers
        } ?: return
        val serial = probed.first
        if (serial <= liveTrustAfterSerial) return
        liveLastProbedSerial = serial
        val probe = probed.second.first
        val markers = probed.second.second

        val flipped = snapshot.flipped
        fun normalize(index: Int): Int {
            if (!flipped) return index
            val x = Board.xOf(index)
            val y = Board.yOf(index)
            return Board.index(Board.COLS - 1 - x, Board.ROWS - 1 - y)
        }

        val left = HashSet<Int>()
        val arrived = HashSet<Int>()
        val changed = HashSet<Int>()

        // 1) 棋盘 vs 画面占位：不依赖上一帧，漏掉一步也能自己发现。
        //    箭头可见时也做：箭头是细线，落子造成的占位变化远大于它；之前
        //    整体跳过会把「落在箭头下的走子」漏掉，随后基线被更新、整盘卡死。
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

        // 2) 与上一帧的指纹差异：静态箭头/标注会抵消，主要给吃子消歧。
        val baseline = liveBaseline
        if (baseline != null) {
            val diff = PixelProbe.diffFrames(baseline, probe)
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
                hintView?.showLiveCells(snapshot.cells)
                overlayExtra = false
                liveBaseline = null
                liveLastProbedSerial = -1L
                liveTrustAfterSerial = ScreenCaptureService.instance?.frameSerial ?: -1L
            }
            return
        }

        // 3) 游戏自己的「最后一步」高亮：绿色十字（起点）+ 绿色圆圈（落点）
        //    直接给出确定性的 from/to，不再靠字形猜。只在悬浮箭头收起时扫描，
        //    避免第一根箭头偏绿造成误判。
        if (!overlayExtra && markers != null) {
            val markerMove = markerMove(markers, snapshot)
            if (markerMove != null) {
                val updated = applyLiveMoves(snapshot, listOf(markerMove)) ?: return
                lastSnapshot = updated
                snapshotFromLive = true
                liveBaseline = probe
                liveLastProbedSerial = serial
                liveFirstMismatchAt = 0L
                livePaused = false
                Log.i(TAG, "live marker from=${markerMove.from} to=${markerMove.to}")
                main.post {
                    if (!isShowing || busy) return@post
                    hintView?.showLiveCells(updated.cells)
                }
                cancelAutoAnalysis()
                maybeAutoAnalyse(updated, calibration)
                return
            }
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
            sideToMove = snapshot.sideToMove,
            leftCells = left,
            arrivedCells = arrived,
            changedCells = changed,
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
            Log.i(
                TAG,
                "live pending score=$best side=${snapshot.sideToMove} " +
                    "changed=${changed.size} left=${left.size} arrived=${arrived.size}",
            )
            if (liveFirstMismatchAt == 0L) liveFirstMismatchAt = now
            maybePauseLive(now)
            return
        }
        val moves = located.moves
        if (busy || lastSnapshot !== snapshot) return

        val updated = applyLiveMoves(snapshot, moves) ?: return
        lastSnapshot = updated
        // 跟随得到的快照来自带标注的画面，不能作为增量识别的基准。
        snapshotFromLive = true
        liveFirstMismatchAt = 0L

        // 判定已经确认：用这一帧给参考库补一份样本（后半盘光照/遮挡不同，
        // 多一份参考能让整盘比对保持宽容）。只补「与现有参考吻合」的格子。
        liveRefs = LiveTracker.absorb(
            updated.board, updated.flipped, probe, refs, source,
        )

        // 这一帧的棋盘内容已是新局面，可以直接当下一轮基准。
        liveBaseline = probe
        val clearedExtra = overlayExtra
        if (clearedExtra) liveBaseline = null

        Log.i(
            TAG,
            "live update moves=${moves.size} " +
                "score=${String.format(java.util.Locale.US, "%.3f", located.score)}" +
                (if (located.rescued) " (hint)" else "") +
                if (moves.size >= 3) " (追上 ${moves.size} 手)" else "",
        )
        // 一次追上多手时给个提示：用户会看到标注「跳着」更新，
        // 不说一声容易以为是识别错了。
        if (moves.size >= 3) {
            main.post {
                if (!isShowing || busy) return@post
                hintView?.flashNotice("已自动追赶上 ${moves.size} 手")
            }
        }
        main.post {
            if (!isShowing || busy) return@post
            hintView?.showLiveCells(updated.cells)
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

    /** 暂停状态下检查能否恢复；能恢复时清掉暂停标记并返回 true。 */
    private fun maybeResumeLive(): Boolean {
        val capture = ScreenCaptureService.instance ?: return false
        val calibration = lastCalibration ?: return false
        val snapshot = lastSnapshot ?: return false
        val refs = liveRefs ?: return false
        val source = settings.gameSource
        if (detectorSource != source) return false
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
        if (score < LIVE_RESUME_SCORE) return false

        livePaused = false
        liveFirstMismatchAt = 0L
        liveBaseline = probe
        liveLastProbedSerial = capture.frameSerial
        Log.i(TAG, "live resumed score=$score")
        main.post {
            if (!isShowing || busy) return@post
            overlayExtra = true
            hintView?.showLiveCells(snapshot.cells)
            overlayExtra = false
        }
        return true
    }

    /**
     * 把着法应用到上一帧的棋盘/标注上，生成新的快照。
     *
     * 实时跟随**不重新分类**：直接把「起点那枚棋子」的兵种、阵营与置信度
     * 挪到落点，被吃的棋子连标注一起消失。这样每步只花一次判定，不用重识别。
     */
    private fun applyLiveMoves(snapshot: Recognition, moves: List<Move>): Recognition? {
        val board = snapshot.board.copy()
        val cells = ArrayList<CellGuess>(Board.SIZE)
        val byIndex = HashMap<Int, CellGuess>(Board.SIZE)
        for (cell in snapshot.cells) {
            val copy = CellGuess(
                cell.x, cell.y, cell.piece, cell.confidence,
                cell.runnerUp, cell.alignmentConfidence, cell.warm,
                // 跟着棋子一起走：被规则纠正过的那一枚，标注要一直带
                // 「马←车」，否则跟随一步之后「哪格认错了」的信息就丢了。
                cell.originalPiece,
            )
            cells.add(copy)
            byIndex[Board.index(cell.x, cell.y)] = copy
        }
        if (cells.size != Board.SIZE) return null

        var lastMoverSide = -1
        for (move in moves) {
            val from = byIndex[move.from] ?: return null
            val to = byIndex[move.to] ?: return null
            val piece = from.piece
            if (piece == Pieces.EMPTY) return null
            lastMoverSide = Pieces.sideOf(piece)

            to.piece = piece
            to.confidence = from.confidence
            to.runnerUp = from.runnerUp
            to.alignmentConfidence = from.alignmentConfidence
            to.warm = from.warm

            from.piece = Pieces.EMPTY
            from.confidence = 0f
            from.runnerUp = Pieces.EMPTY
            from.alignmentConfidence = 0f

            board.setAt(move.to, piece)
            board.setAt(move.from, Pieces.EMPTY)
        }

        // 轮走方按「实际走子顺序」推进：两步时用奇偶性判断，避免两步着法
        // 先后顺序推断错误时把轮走方也带偏。
        val sideToMove = when {
            moves.size == 1 && lastMoverSide >= 0 -> Pieces.otherSide(lastMoverSide)
            moves.size % 2 == 0 -> snapshot.sideToMove
            lastMoverSide >= 0 -> Pieces.otherSide(lastMoverSide)
            else -> snapshot.sideToMove
        }

        return Recognition(
            board = board,
            cells = cells,
            issues = emptyList(),
            flipped = snapshot.flipped,
            misaligned = false,
            sideToMove = sideToMove,
            sideReason = "实时跟随：按走子顺序推断",
            gridFit = snapshot.gridFit,
        )
    }

    /**
     * 从游戏自身的「最后一步」高亮还原这一手。
     *
     * 取绿色标记像素最多的几个交叉点（起点十字 + 落点圆圈），两两组合，
     * 只接受**当前轮走方**的合法着法；多个候选时取标记像素和最大的一对。
     * 这是确定性判定，不再依赖字形相似度，也不会被落点高亮染色影响。
     */
    private fun markerMove(markers: IntArray, snapshot: Recognition): Move? {
        val cells = (0 until Board.SIZE)
            .filter { markers[it] >= PixelProbe.MARK_MIN_PIXELS }
            .sortedByDescending { markers[it] }
            .take(4)
        if (cells.size < 2) return null
        var bestScore = 0
        var best: Move? = null
        for (a in cells) {
            for (b in cells) {
                if (a == b) continue
                val from = displayToBoard(a, snapshot.flipped)
                val to = displayToBoard(b, snapshot.flipped)
                val move = Move(from, to)
                if (!Rules.isLegalMove(snapshot.board, move, snapshot.sideToMove)) continue
                val score = markers[a] + markers[b]
                if (score > bestScore) {
                    bestScore = score
                    best = move
                }
            }
        }
        return best
    }

    private fun displayToBoard(index: Int, flipped: Boolean): Int {
        if (!flipped) return index
        val x = Board.xOf(index)
        val y = Board.yOf(index)
        return Board.index(Board.COLS - 1 - x, Board.ROWS - 1 - y)
    }

    // ------------------------------------------------------------ 实时识别

    /**
     * 实时识别不走增量/字形猜测：固定间隔在**干净棋盘**上整盘重认，
     * 变化、轮走、引擎提示都以识别结果为准。一次识别错误只影响一个周期，
     * 不会累积。
     */
    private fun startRecognition() {
        if (recognitionRunning) return
        if (settings.trackingMode != TrackingMode.RECOGNITION) return
        if (!isShowing || hintView == null) return
        if (!hasCalibration()) {
            refreshTriggerLabel()
            return
        }
        if (ScreenCaptureService.instance == null) {
            toast("请先在主界面「开始抓屏」")
            return
        }
        recognitionRunning = true
        lastRecognition = null
        lastRecognitionBoard = null
        lastRecognizedMoveText = null
        lastRecognitionCostMs = 0L
        lastTurnSide = null
        uncertainRecognitionStreak = 0
        pendingStableBoard = null
        autoAnalysisKey = null
        // 识别期间棋盘上不能有箭头/标注；信息卡在棋盘外，可以保留。
        hintView?.clearBoardOverlay()
        hintView?.showCellLabels = settings.showCellLabels
        overlayExtra = false
        ScreenCaptureService.instance?.frameIntervalMs = RECOGNITION_CAPTURE_INTERVAL_MS
        val thread = HandlerThread("xq-recognition").also { it.start() }
        recognitionThread = thread
        val handler = Handler(thread.looper)
        recognitionHandler = handler
        handler.postDelayed(recognitionTick, 350L)
        hintView?.setInfo(listOf("实时识别已启动", "等待画面…"), "实时识别")
        Log.i(TAG, "recognition started")
    }

    private fun stopRecognition() {
        if (!recognitionRunning) return
        recognitionRunning = false
        recognitionHandler?.removeCallbacksAndMessages(null)
        recognitionThread?.quitSafely()
        recognitionHandler = null
        recognitionThread = null
        ScreenCaptureService.instance?.frameIntervalMs =
            ScreenCaptureService.DEFAULT_FRAME_INTERVAL_MS
        Log.i(TAG, "recognition stopped")
    }

    private val recognitionTick = object : Runnable {
        override fun run() {
            if (!recognitionRunning) return
            var next = settings.recognitionIntervalMs
            try {
                if (settings.trackingMode != TrackingMode.RECOGNITION) {
                    stopRecognition()
                    return
                }
                if (!isShowing || editing || busy || !overlayVisible) {
                    next = 500L
                } else {
                    // 提示还在也照常识别：抓帧前只临时隐藏棋盘图层。
                    // 之前这里跳过识别、只等落子监视，而监视会被我们自己画在
                    // 起点/落点上的箭头干扰，只能等 15s 超时，轮走方长时间
                    // 停在旧值——这就是“走完仍提示轮到你”的根因。
                    next = recognitionStep()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "recognition tick failed", t)
            } finally {
                if (recognitionRunning) {
                    recognitionHandler?.postDelayed(this, next)
                }
            }
        }
    }

    /** 一次实时识别；返回下一次识别前的延时。 */
    private fun recognitionStep(): Long {
        val capture = ScreenCaptureService.instance ?: run {
            setRecognitionInfo(listOf("请先开始抓屏"))
            return 1000L
        }
        val det = ensureDetector() ?: run {
            setRecognitionInfo(listOf("识别模板未就绪"))
            return 1500L
        }
        val candidates = CalibrationStore(this).candidatesFor(
            settings.gameSource,
            capture.captureWidth,
            capture.captureHeight,
            preferred = lastCalibration,
        )
        if (candidates.isEmpty()) {
            setRecognitionInfo(listOf("还没有定标", "点「标」抓取棋盘画面"))
            return 1500L
        }

        // 提示悬浮窗带 FLAG_SECURE：系统录屏/投屏会把助手区域涂黑，但抓屏帧里
        // 本来就不含箭头/圆圈/标注，直接抓帧即可，无需隐藏/恢复（那会闪烁并在
        // 后台线程触发 View 异常）。这是识别最稳的版本。
        val frame = captureStableFrame(capture, candidates.first()) ?: run {
            setRecognitionInfo(listOf("等待画面稳定…"))
            return 300L
        }
        val started = System.nanoTime()
        val recognized = recognizeBoardLoop(frame, det, candidates)
        return recognizeFrameAndAdvance(
            frame, recognized, det, candidates, capture, started,
        )
    }

    /**
     * 抓帧后的识别与轮次推进。frame 的 recycle、marker/probe 扫描都在这里。
     */
    private fun recognizeFrameAndAdvance(
        frame: Bitmap,
        recognized: Pair<Recognition, Calibration>?,
        det: YoloDetector,
        candidates: List<Calibration>,
        capture: ScreenCaptureService,
        started: Long,
    ): Long {
        // 游戏「最后一步」高亮用上一帧局面验证着法（MarkerTurn），不再按
        // 绿色像素多少猜起点/落点——吃子时被吃子格也可能像素更高。
        val marker = recognized?.let { rec ->
            val pixels = PixelProbe.scanHighlightMarkers(frame, rec.second)
            val hit = MarkerTurn.mover(
                prev = lastRecognitionBoard,
                after = rec.first.board,
                markerPixels = pixels,
                flipped = rec.first.flipped,
                expectedTurn = lastTurnSide,
                markMinPixels = PixelProbe.MARK_MIN_PIXELS,
            )
            rec to (hit to pixels)
        }
        // 同一帧的探针：供 LiveTracker 在上一基线上定位着法。
        // 帧已 recycle 前必须取完。
        val probe = recognized?.let { rec ->
            runCatching { settings.gameSource.probeFrame(frame, rec.second) }.getOrNull()
        }
        frame.recycle()
        if (recognized == null) {
            setRecognitionInfo(listOf("识别不可靠", "请检查定标或画面"))
            return 1000L
        }
        val result = recognized.first
        val cal = recognized.second
        lastRecognitionCostMs = (System.nanoTime() - started) / 1_000_000
        lastCalibration = cal
        lastRecognition = result

        // 明显不可信的盘面绝不喂给引擎
        if (result.occupied().isEmpty() ||
            result.alignmentMean() < YoloDetector.MIN_ALIGN ||
            result.misaligned ||
            Fen.playableReason(result.board) != null ||
            !Rules.hasLegalMoves(result.board, result.sideToMove)
        ) {
            val why = result.issues.firstOrNull()
                ?: Fen.playableReason(result.board)
                ?: "识别不可靠"
            setRecognitionInfo(
                listOf("识别不可靠 · $lastRecognitionCostMs ms", why),
            )
            return 1000L
        }

        // 吃子动画重影闸门：移动中的棋子会被识别成第二枚同形子（两个马、
        // 三个车等），子力超量的局面不是真实状态，不能提交基线或推轮次，
        // 否则差分/兜底会把幽灵子当真实走子，轮次判反并锁死。短周期重看，
        // 等动画结束、重影消失。
        if (TurnFallback.hasAnimationGhost(result.board)) {
            Log.i(
                TAG,
                "recognition animation-ghost pieces=${result.occupied().size} " +
                    "prevTurn=$lastTurnSide",
            )
            pendingStableBoard = null
            return 250L
        }

        // 时间稳定性闸门：吃子动画/颜色聚类抖动会产生子数跳变的中间帧，
        // 任何单帧差分（高亮/infer/子数兜底）在这种帧上都不可靠，旧逻辑
        // 正是拿这种帧翻转/锁死了轮次。连续两次识别出同一局面才认为动画
        // 结束；未确认前不推轮次、不更新基线、不弹提示，短周期重看。
        if (!stableGateConfirmed(result.board)) {
            Log.i(
                TAG,
                "recognition pending-stable pieces=${result.occupied().size} " +
                    "prevTurn=$lastTurnSide",
            )
            return 300L
        }

        // 计算变化：先用探针帧在上一基线上做整盘吻合定位（吃子动画中间帧
        // 也能咬住），再退回高亮验证 / MoveInference / TurnFallback。
        // 探针定位是高亮跟随已验证过的路径（LiveTracker.locate），
        // 实时识别只是识别间隔更大，所以第一层就用它。
        val prev = lastRecognitionBoard
        val probeHit = probeLocate(prev, result, cal, probe)
        val markerHit = marker?.second?.first
        val markerPixels = marker?.second?.second
        var lastMoveText: String? = null
        var turnSource = "static"
        var trackedTurn = lastTurnSide ?: result.sideToMove
        var uncertain = false
        if (probeHit != null && prev != null) {
            val moves = probeHit.moves
            var b: Board = prev
            for (m in moves) {
                lastMoveText = Notation.notate(b, m)
                b = Rules.makeMove(b, m)
            }
            // 走子方以终局落点上的存活棋子阵营为准（吃子后该子就在落点），
            // 不依赖记谱/起点棋子/奇偶——翻转视角与双方兜底时那些会反。
            val lastMover = moverFromLanding(result.board, moves.last())
                ?: run {
                    val firstSide = Pieces.sideOf(prev.at(moves.first().from))
                    if (moves.size % 2 == 1) firstSide else Pieces.otherSide(firstSide)
                }
            trackedTurn = Pieces.otherSide(lastMover)
            turnSource = "probe"
        } else if (markerHit != null) {
            trackedTurn = Pieces.otherSide(markerHit.mover)
            turnSource = "marker"
            lastMoveText = Notation.notate(prev ?: result.board, Move(markerHit.from, markerHit.to))
                .takeIf { prev != null }
        } else if (prev != null) {
            val moves = MoveInference.infer(prev, result.board, lastTurnSide)
            if (moves == null) {
                val fallback = TurnFallback.afterUnrecognizedChange(
                    prev, result.board, lastTurnSide,
                )
                if (fallback == null || fallback == lastTurnSide) {
                    // 无新证据：可能正处在吃子动画中间帧。本帧不提交，
                    // 短周期后重看稳定局面；连续两次仍不确定才接受当前轮次，
                    // 并在日志里明确标 rebuilt，后续可定位。
                    uncertain = true
                    trackedTurn = fallback ?: (lastTurnSide ?: result.sideToMove)
                    turnSource = "uncertain"
                } else {
                    trackedTurn = fallback
                    turnSource = "fallback"
                }
            } else if (moves.isNotEmpty()) {
                var b: Board = prev
                for (m in moves) {
                    lastMoveText = Notation.notate(b, m)
                    b = Rules.makeMove(b, m)
                }
                val lastMover = moverFromLanding(result.board, moves.last())
                    ?: run {
                        val firstSide = Pieces.sideOf(prev.at(moves.first().from))
                        if (moves.size % 2 == 1) firstSide else Pieces.otherSide(firstSide)
                    }
                trackedTurn = Pieces.otherSide(lastMover)
                turnSource = "infer"
            } else {
                turnSource = "same"
            }
        } else {
            trackedTurn = result.sideToMove
            turnSource = "static"
        }
        if (uncertain) {
            uncertainRecognitionStreak++
            if (uncertainRecognitionStreak < 2) {
                Log.i(
                    TAG,
                    "recognition uncertain-source prevTurn=$lastTurnSide " +
                        "markers=${markerDebug(markerPixels, result)} infer=null",
                )
                return 300L
            }
            // 连续两帧都不确定：旧实现直接沿用 lastTurnSide，对手明明已走
            // 也会被锁死在我方回合。改为用当前帧的静态推断（玩家视角/将军
            // 规则）重判，并在日志里标 rebuilt-static，便于定位。
            turnSource = "rebuilt"
            trackedTurn = result.sideToMove
        } else {
            uncertainRecognitionStreak = 0
        }
        val rebuilt = turnSource == "rebuilt"
        // 用户手动纠正优先：同一局面以纠正值为准，棋盘一变自动失效。
        val manual = manualTurnOverride
        if (manual != null) {
            if (manual.first == Fen.serialize(result.board, Pieces.RED)) {
                trackedTurn = manual.second
                turnSource = "manual"
            } else {
                manualTurnOverride = null
            }
        }
        lastRecognitionBoard = result.board.copy()
        lastRecognizedMoveText = lastMoveText
        lastTurnSide = trackedTurn

        val perspective = bottomSide(result)
        val myTurn = trackedTurn == perspective
        val change = when {
            lastMoveText != null -> "上一手：$lastMoveText"
            rebuilt -> "局面已重建"
            prev != null -> "局面未变"
            else -> "已建立基准"
        }
        if (myTurn) {
            // 只有轮到我方时才显示提示：上一手 + 轮到我方 + 引擎结果。
            setRecognitionInfo(
                listOf(
                    "识别 ${lastRecognitionCostMs}ms · ${result.occupied().size} 子",
                    change,
                    "轮到你走",
                ),
                "实时识别 · " + sideSummary(result, trackedTurn, perspective),
            )
            Log.i(
                TAG,
                "recognition ${lastRecognitionCostMs}ms pieces=${result.occupied().size} " +
                    "turn=true side=$trackedTurn move=$lastMoveText rebuilt=$rebuilt " +
                    turnLogSuffix(turnSource, markerHit, markerPixels, result, prev),
            )
            if (settings.autoAnalyze) {
                maybeAutoAnalyse(result, cal, trackedTurn)
            }
        } else if (settings.opponentHints) {
            // 对方回合：如果开了「对方提示」，用引擎算对方最佳着法，橙色显示。
            setRecognitionInfo(
                listOf(
                    "识别 ${lastRecognitionCostMs}ms · ${result.occupied().size} 子",
                    change,
                    "轮对方走 · 算对方最佳",
                ),
                "实时识别 · " + sideSummary(result, trackedTurn, perspective),
                orange = true,
            )
            Log.i(
                TAG,
                "recognition ${lastRecognitionCostMs}ms pieces=${result.occupied().size} " +
                    "turn=false side=$trackedTurn move=$lastMoveText rebuilt=$rebuilt opponentHint=true " +
                    turnLogSuffix(turnSource, markerHit, markerPixels, result, prev),
            )
            maybeAutoAnalyse(result, cal, trackedTurn, opponentHint = true)
        } else {
            // 对手回合：不显示卡片/箭头/标注，只在后台继续识别等轮到我方。
            clearRecognitionHint()
            Log.i(
                TAG,
                "recognition ${lastRecognitionCostMs}ms pieces=${result.occupied().size} " +
                    "turn=false side=$trackedTurn move=$lastMoveText rebuilt=$rebuilt " +
                    turnLogSuffix(turnSource, markerHit, markerPixels, result, prev),
            )
        }
        return settings.recognitionIntervalMs
    }

    private fun setRecognitionInfo(
        lines: List<String>,
        side: String = "实时识别",
        orange: Boolean = false,
    ) {
        main.post {
            if (!isShowing) return@post
            hintView?.setInfo(lines, side, orange)
        }
    }

    /**
     * 从终局落点格读最后一步的走子方。
     *
     * 吃子/落定后，移动的那枚棋子一定在最后一步的 `to` 格上（被吃子已消失），
     * 所以该格当前棋子的阵营就是走子方。这比按起点棋子、记谱或步数奇偶反推
     * 更硬：翻转视角、一帧两步、双方兜底选到等价着法时后者都会反。
     * 落点为空（动画中间帧/识别丢子）时返回 null，由调用方退回旧推断。
     */
    private fun moverFromLanding(finalBoard: Board, lastMove: Move): Int? {
        val p = finalBoard.at(lastMove.to)
        return if (p == Pieces.EMPTY) null else Pieces.sideOf(p)
    }

    /**
     * 时间稳定性闸门。
     *
     * @return true 表示当前 [board] 是可提交的稳定局面：首帧、与已提交基线
     *   相同（静止轮询）、或与上一待确认帧相同（连续两次一致，动画已结束）。
     *   false 表示这是变化后的第一帧、可能是动画/识别中间态，调用方应短延时
     *   重看，且**不要**更新 [lastRecognitionBoard] / [lastTurnSide]。
     */
    private fun stableGateConfirmed(board: Board): Boolean {
        val committed = lastRecognitionBoard
        if (committed == null) {
            pendingStableBoard = null
            return true
        }
        if (committed == board) {
            pendingStableBoard = null
            return true
        }
        val pending = pendingStableBoard
        if (pending != null && pending == board) {
            pendingStableBoard = null
            return true
        }
        pendingStableBoard = board.copy()
        return false
    }

    /**
     * 用同帧探针在上一基线上定位着法（复用高亮跟随的 LiveTracker）。
     *
     * 定位成功且着法落到当前识别局面才采用；参考库每轮用当前帧刷新，
     * 保证探针签名与本盘棋子一致。帧差格子按「基线 vs 当前识别」占位算，
     * 吃子时落点不变但字形变，会进 changedCells 供救援消歧。
     */
    private fun probeLocate(
        prev: Board?,
        result: Recognition,
        calibration: Calibration,
        probe: PixelProbe.FrameProbe?,
    ): LiveTracker.Located? {
        if (prev == null || probe == null) return null
        if (prev == result.board) return null
        val refs = liveRefs ?: LiveTracker.buildRefs(result.board, probe, result.flipped)
            .also { liveRefs = it }
        if (refs.isEmpty) return null

        val flipped = result.flipped
        fun normalize(index: Int): Int {
            if (!flipped) return index
            return Board.index(
                Board.COLS - 1 - Board.xOf(index),
                Board.ROWS - 1 - Board.yOf(index),
            )
        }
        val left = HashSet<Int>()
        val arrived = HashSet<Int>()
        val changed = HashSet<Int>()
        val source = settings.gameSource
        for (display in 0 until Board.SIZE) {
            val norm = normalize(display)
            val expected = prev.at(norm) != Pieces.EMPTY
            val actual = source.probeOccupied(probe.cells[display])
            if (expected && !actual) left.add(norm)
            else if (!expected && actual) arrived.add(norm)
            if (prev.at(norm) != result.board.at(norm)) changed.add(norm)
        }
        changed.addAll(left)
        changed.addAll(arrived)

        val located = LiveTracker.locate(
            board = prev,
            flipped = flipped,
            probe = probe,
            refs = refs,
            source = source,
            changed = true,
            sideToMove = lastTurnSide ?: -1,
            leftCells = left,
            arrivedCells = arrived,
            changedCells = changed,
        ) ?: return null
        if (located.moves.isEmpty()) return null
        // 不再要求定位着法精确落到整盘识别局面：整盘识别每轮重认，
        // 任一格兵种认错都会全盘不等，探针会被自己的校验毙掉（真机只
        // 命中 1 次）。定位分数已由 MATCH_ACCEPT/救援增益把关，直接采用。
        // 定位成功：把当前帧补进参考库，后续帧的探针比对更稳。
        liveRefs = LiveTracker.absorb(result.board, flipped, probe, refs, source)
        return located
    }

    /** 轮次判定来源日志：哪一层判的、走子方是谁、标记格像素多少。 */
    private fun turnLogSuffix(
        source: String,
        hit: MarkerTurn.Result?,
        pixels: IntArray?,
        result: Recognition,
        prev: Board?,
    ): String {
        val markers = if (pixels == null) {
            "[]"
        } else {
            (0 until Board.SIZE)
                .filter { pixels[it] >= PixelProbe.MARK_MIN_PIXELS }
                .sortedByDescending { pixels[it] }
                .take(4)
                .joinToString(",") { idx ->
                    val boardIdx = displayToBoard(idx, result.flipped)
                    val piece = result.board.at(boardIdx)
                    val prevPiece = prev?.at(boardIdx) ?: Pieces.EMPTY
                    "${Board.xOf(boardIdx)},${Board.yOf(boardIdx)}:${pixels[idx]}:" +
                        "${Pieces.code(piece) ?: "."}/${Pieces.code(prevPiece) ?: "."}"
                }
        }
        val mover = hit?.mover?.let { if (it == Pieces.RED) "红" else "黑" } ?: "-"
        val fromTo = hit?.let {
            "${Board.xOf(it.from)},${Board.yOf(it.from)}->${Board.xOf(it.to)},${Board.yOf(it.to)}"
        } ?: "-"
        return "turnsrc=$source mover=$mover moveIdx=$fromTo markers=[$markers]"
    }

    private fun markerDebug(pixels: IntArray?, result: Recognition): String =
        turnLogSuffix("uncertain", null, pixels, result, lastRecognitionBoard)

    /** 对手回合：清掉所有提示，不在每一步都弹卡片。 */
    private fun clearRecognitionHint() {
        overlayExtra = false
        main.post {
            if (!isShowing) return@post
            hintView?.clearBoardOverlay()
            hintView?.clearCard()
        }
    }

    /** 两帧亮度差达到稳定阈值才算可以识别；等不到就下一轮重试。 */
    private fun captureStableFrame(
        capture: ScreenCaptureService,
        calibration: Calibration,
    ): Bitmap? {
        var bmp = capture.captureFrame() ?: return null
        var attempts = 0
        while (attempts < RECOGNITION_STABLE_ATTEMPTS) {
            if (!recognitionRunning) {
                bmp.recycle()
                return null
            }
            Thread.sleep(RECOGNITION_STABLE_GAP_MS)
            val next = capture.captureFrame() ?: break
            val diff = boardDiff(bmp, next, calibration)
            bmp.recycle()
            bmp = next
            attempts++
            if (diff < BOARD_STABLE_DIFF) return bmp
        }
        bmp.recycle()
        return null
    }

    /**
     * 多份定标择优的整盘识别（不做增量）。
     *
     * 与手动「分」的区别：这里不接受不可信结果，最多做一次短时精修；
     * 识别失败就返回 null，由下一轮重试。
     */
    private fun recognizeBoardLoop(
        frame: Bitmap,
        det: YoloDetector,
        candidates: List<Calibration>,
    ): Pair<Recognition, Calibration>? {
        var bestScore = -1f
        var best: Recognition? = null
        var used = candidates.first()
        for (cal in candidates) {
            if (!recognitionRunning) return null
            val r = YoloRecognizer.recognize(
                frame, cal, det,
                // 实时识别的轮次由走子变化推进，不再让「强制轮走方」覆盖识别。
                settings.playerSide, AnalysisSettings.SIDE_AUTO,
                checkScene = false,
            )
            val occupied = r.occupied()
            if (occupied.isEmpty()) continue
            val align = occupied.map { it.alignmentConfidence }.average().toFloat()
            val score = occupied.size + align * 4f
            if (best == null || score > bestScore + CAL_SCORE_EPS) {
                bestScore = score
                used = det.lastCalibration ?: cal
                best = r
            }
            if (occupied.size >= TRUSTED_PIECE_COUNT && align >= TRUSTED_ALIGN) break
        }

        val current = best
        val needsRefine = current == null ||
            current.occupied().isEmpty() ||
            current.alignmentMean() < YoloDetector.MIN_ALIGN ||
            current.misaligned ||
            Fen.playableReason(current.board) != null
        if (needsRefine) {
            setRecognitionInfo(listOf("正在校正定标…"))
            val refined = runCatching {
                det.refineCalibration(
                    frame, used,
                    maxSeconds = RECOGNITION_REFINE_SECONDS,
                    shouldCancel = { !recognitionRunning || !isShowing },
                )
            }.getOrNull()
            if (refined != null && refined.reason == null && refined.calibration != used) {
                val r = YoloRecognizer.recognize(
                    frame, refined.calibration, det,
                    settings.playerSide, AnalysisSettings.SIDE_AUTO,
                    checkScene = false,
                )
                if (r.occupied().isNotEmpty() &&
                    (Fen.playableReason(r.board) == null ||
                        r.alignmentMean() > (current?.alignmentMean() ?: 0f))
                ) {
                    used = det.lastCalibration ?: refined.calibration
                    CalibrationStore(this).save(used.withGame(settings.gameSource))
                    return r to used
                }
            }
        }
        return best?.let { it to used }
    }

    /**
     * 提示期间的落子监视：只看“棋盘是否变了”，不解释走子。
     * 一变就清提示，交给下一次整盘识别重建局面。
     */
    private fun startHintWatch(recognition: Recognition, calibration: Calibration) {
        if (settings.trackingMode != TrackingMode.RECOGNITION) return
        if (!isShowing || !overlayVisible) return
        stopHintWatch()
        hintWatchBoard = recognition.board.copy()
        hintWatchCalibration = calibration
        hintWatchBaseline = null
        hintWatchFlipped = recognition.flipped
        hintShownAt = SystemClock.elapsedRealtime()
        hintWatchRunning = true
        val thread = HandlerThread("xq-hint-watch").also { it.start() }
        hintWatchThread = thread
        val handler = Handler(thread.looper)
        hintWatchHandler = handler
        handler.postDelayed(hintWatchTick, HINT_WATCH_INTERVAL_MS)
        Log.i(TAG, "hint watch started")
    }

    private fun stopHintWatch() {
        if (!hintWatchRunning) return
        hintWatchRunning = false
        hintWatchHandler?.removeCallbacksAndMessages(null)
        hintWatchThread?.quitSafely()
        hintWatchHandler = null
        hintWatchThread = null
        hintWatchBaseline = null
        hintWatchBoard = null
        hintWatchCalibration = null
        Log.i(TAG, "hint watch stopped")
    }

    private val hintWatchTick = object : Runnable {
        override fun run() {
            if (!hintWatchRunning) return
            try {
                val board = hintWatchBoard
                val cal = hintWatchCalibration
                val capture = ScreenCaptureService.instance
                if (!isShowing || editing || !overlayVisible ||
                    board == null || cal == null || capture == null
                ) {
                    if (!isShowing || !overlayVisible) stopHintWatch()
                    return
                }
                val probe = runCatching {
                    capture.withLatestFrame { frame ->
                        settings.gameSource.probeFrame(frame, cal)
                    }?.second
                }.getOrNull()
                if (probe != null) {
                    // 提示自己在棋盘上画了箭头/标注，不能再用「占位 vs 棋盘」
                    // 判断（箭头是深色，会把空格撑成有子）。只用两帧指纹差：
                    // 静态箭头/标注互相抵消；落子会让起点暗占比下降、落点上升。
                    val baseline = hintWatchBaseline
                    hintWatchBaseline = probe
                    if (baseline != null) {
                        val diff = PixelProbe.diffFrames(baseline, probe)
                        if (diff.left.isNotEmpty() || diff.arrived.isNotEmpty()) {
                            Log.i(TAG, "hint watch: board changed")
                            onBoardChanged(force = false)
                            return
                        }
                    }
                }
                if (SystemClock.elapsedRealtime() - hintShownAt >= HINT_TIMEOUT_MS) {
                    Log.i(TAG, "hint watch: timeout, rebuild")
                    onBoardChanged(force = true)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "hint watch failed", t)
            } finally {
                if (hintWatchRunning) {
                    hintWatchHandler?.postDelayed(this, HINT_WATCH_INTERVAL_MS)
                }
            }
        }
    }

    private fun onBoardChanged(force: Boolean) {
        stopHintWatch()
        main.post {
            if (!isShowing) return@post
            hintView?.clearBoardOverlay()
            hintView?.clearCard()
            overlayExtra = false
            // 超时但没有新着：清掉引擎去重键，让同一局面能重新提示
            if (force) autoAnalysisKey = null
            cancelAutoAnalysis()
        }
        recognitionHandler?.removeCallbacksAndMessages(null)
        recognitionHandler?.postDelayed(recognitionTick, RECOGNITION_AFTER_MOVE_MS)
    }

    /** 实时识别模式下点「识」（或高亮模式点「分」的分支）。 */
    private fun requestRecognitionNow() {
        if (settings.trackingMode != TrackingMode.RECOGNITION) {
            analyseNow()
            return
        }
        // 手动点「识」视为要一次提示：若之前暂停，顺手恢复自动识别
        if (trackingPaused) {
            trackingPaused = false
            pauseChip?.let { applyPauseChipLook(it) }
            toast("已恢复自动识别")
        }
        stopHintWatch()
        hintView?.clearBoardOverlay()
        overlayExtra = false
        cancelAutoAnalysis()
        autoAnalysisKey = null
        if (!recognitionRunning) {
            startRecognition()
        } else {
            recognitionHandler?.removeCallbacksAndMessages(null)
            recognitionHandler?.post(recognitionTick)
        }
        trigger?.text = "…"
        main.postDelayed({ if (!editing && !busy) refreshTriggerLabel() }, 1200L)
        Log.i(TAG, "recognition forced")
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
     * 「玩家视角」= **屏幕下方那一方**。
     *
     * 这条规则只认画面方向，不读「我执」设置。原因有两个：
     * - 用户实际就是按屏幕下方的棋子走，视角跟着画面走永远不会错；
     * - 「我执」是个持久化设置，一旦是旧版本写下的值（例如 RED=0），
     *   评分与「N 步杀」就会永久按红方算 —— 玩家执黑时显示的胜负方正好反了，
     *   而且与本卡片上「黑方视角」的文案自相矛盾。
     *
     * 画面被翻成「红在上」说明玩家执黑，此时玩家方是黑。
     */
    private fun bottomSide(recognition: Recognition): Int =
        if (recognition.flipped) Pieces.BLACK else Pieces.RED

    /**
     * 轮到玩家时，直接用**实时跟随到的局面**跑引擎，不再抓帧识别。
     *
     * 识别只在用户点「分」时作为兜底；这里的局面来自逐手验证过的跟踪棋盘。
     */
    private fun maybeAutoAnalyse(
        recognition: Recognition,
        calibration: Calibration,
        sideToMove: Int = recognition.sideToMove,
        opponentHint: Boolean = false,
    ) {
        if (trackingPaused) return
        if (opponentHint) {
            if (!settings.opponentHints) return
        } else if (!settings.autoAnalyze) {
            return
        }
        if (settings.trackingMode == TrackingMode.HIGHLIGHT && !settings.liveLabels) return
        if (settings.trackingMode == TrackingMode.HIGHLIGHT && livePaused) return
        if (busy || editing || !isShowing || !overlayVisible) return
        val perspective = bottomSide(recognition)
        // 己方提示只在我方回合；对方提示只在对方回合。
        if (opponentHint) {
            if (sideToMove == perspective) return
        } else if (sideToMove != perspective) {
            return
        }
        if (Fen.playableReason(recognition.board) != null) return
        if (!Rules.hasLegalMoves(recognition.board, sideToMove)) return
        if (!EngineHolder.isAvailable(this, settings.engineKind)) return

        val key = Fen.serialize(recognition.board, sideToMove)
        val token = synchronized(autoLock) {
            if (key == autoAnalysisKey) return
            autoAnalysisKey = key
            ++autoAnalysisToken
        }
        Log.i(TAG, "auto analyse side=$sideToMove opponent=$opponentHint")

        main.post {
            if (token != autoAnalysisToken || !isShowing || busy) return@post
            val who = if (perspective == Pieces.RED) "红" else "黑"
            overlayExtra = true
            hintView?.update(
                calibration,
                recognition.flipped,
                null,
                emptyList(),
                "",
                null,
                if (opponentHint) {
                    listOf("思考中… 对方最佳", "我方执$who")
                } else {
                    listOf("思考中…", "自动分析 · 我方执$who")
                },
                sideSummary(recognition, sideToMove, perspective) +
                    if (opponentHint) " · 对方" else " · 自动",
                cells = recognition.cells,
                fit = recognition.gridFit,
                orange = opponentHint,
            )
            if (settings.trackingMode == TrackingMode.RECOGNITION) {
                startHintWatch(recognition, calibration)
            }
        }

        Thread {
            // 异常消息要留着：自动分析失败时界面只有「自动分析失败」等于没说，
            // 用户需要知道是没装权重还是引擎进程起不来。
            var autoError: String? = null
            val outcome = try {
                val engine = EngineHolder.get(this, settings)
                engine.analyse(
                    recognition.board,
                    sideToMove,
                    settings.movetimeMs,
                    null,
                )
            } catch (t: Throwable) {
                // 局面非法时引擎会拒绝搜索。这不是引擎坏了，也不该重启引擎
                // （反而是白等一次 movetime），直接说明原因更有用。
                val msg = t.message.orEmpty()
                autoError = if (msg.contains("拒绝该局面")) {
                    "当前局面不合法，已跳过（识别可能有误）"
                } else {
                    msg.ifBlank { t.javaClass.simpleName }
                }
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
                        listOf(
                            if (opponentHint) "对方分析失败" else "自动分析失败",
                            autoError?.takeIf { it.isNotBlank() } ?: "点「识」/「分」识别兜底",
                        ),
                        sideSummary(recognition, sideToMove, perspective) +
                            if (opponentHint) " · 对方" else " · 自动",
                        orange = opponentHint,
                    )
                    if (settings.trackingMode == TrackingMode.RECOGNITION) {
                        startHintWatch(recognition, calibration)
                    }
                } else {
                    showAutoOutcome(
                        recognition, calibration, outcome, perspective, token,
                        sideToMove, opponentHint,
                    )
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
        token: Int,
        sideToMove: Int = recognition.sideToMove,
        opponentHint: Boolean = false,
    ) {
        if (token != autoAnalysisToken) return
        var move = outcome.bestMove
        var illegal = false
        if (move != null && !Rules.isLegalMove(recognition.board, move, sideToMove)) {
            move = null
            illegal = true
        }
        // 这次没给出可用着法：允许下一次局面检查后重试。
        if (move == null) autoAnalysisKey = null

        val score = scoreText(outcome.scoreCp, outcome.mateIn, sideToMove, perspective)
        val notation = move?.let { Notation.notate(recognition.board, it) }
        val engineError = outcome.error?.takeIf { it.isNotBlank() }
        runCatching {
            com.xq.assist.stats.StatsRepository.recordAnalysis(
                this@OverlayService,
                com.xq.assist.stats.AnalysisRecord(
                    ts = System.currentTimeMillis(),
                    mode = if (opponentHint) "opponent" else "auto",
                    gameSource = settings.gameSource.key,
                    engineKind = settings.engineKind.key,
                    fen = Fen.serialize(recognition.board, sideToMove),
                    bestMove = move?.let { com.xq.assist.core.Iccs.toIccs(it) },
                    notation = notation,
                    scoreCp = outcome.scoreCp,
                    mateIn = outcome.mateIn,
                    depth = outcome.depth,
                    nodes = outcome.nodes,
                    elapsedMs = outcome.elapsedMs.toLong(),
                    sideToMove = sideToMove,
                    perspective = perspective,
                    flipped = recognition.flipped,
                    pieceCount = recognition.occupied().size,
                    issuesCount = recognition.issues.size,
                    issuesText = recognition.issues.takeIf { it.isNotEmpty() }?.joinToString(";"),
                    confidence = recognition.alignmentMean(),
                ),
            )
        }
        val notice = when {
            illegal -> "引擎着法不在合法着法内，已忽略"
            move == null && engineError != null -> "引擎失败：$engineError"
            move == null -> "引擎未给出着法"
            else -> null
        }
        val infoLines = ArrayList<String>(4).apply {
            add(if (score.isEmpty()) "—" else score)
            add(
                notation ?: when {
                    illegal -> "着法非法"
                    engineError != null -> "引擎失败"
                    else -> "未给出着法"
                },
            )
            add(
                buildString {
                    outcome.depth?.let { append("深度 $it") }
                    outcome.nodes?.let {
                        if (isNotEmpty()) append(" · ")
                        append("节点 ${formatNodes(it)}")
                    }
                    if (isNotEmpty()) append(" · ")
                    append("${outcome.elapsedMs.toInt()}ms")
                    append(if (opponentHint) " · 对方" else " · 自动")
                },
            )
        }
        overlayExtra = true
        hintView?.update(
            calibration,
            recognition.flipped,
            move,
            outcome.pv.drop(1),
            score,
            notice,
            infoLines,
            sideSummary(recognition, sideToMove, perspective) +
                if (opponentHint) " · 对方" else " · 自动",
            cells = recognition.cells,
            fit = recognition.gridFit,
            orange = opponentHint,
        )
        if (settings.trackingMode == TrackingMode.RECOGNITION) {
            startHintWatch(recognition, calibration)
        }
    }

    // ---------------------------------------------------------------- 预热

    /**
     * 取当前游戏的检测器（带缓存）。
     *
     * 与旧版的 `ensureTemplates` 对应，但 YOLO 端每个游戏是一套**模型权重**：
     * 切换游戏必须重载，否则会拿天天象棋的模型去认 JJ 的棋子。
     */
    private fun ensureDetector(): YoloDetector? {
        val source = settings.gameSource
        detector?.let { if (detectorSource == source) return it }
        synchronized(this) {
            detector?.let { if (detectorSource == source) return it }
            // 换游戏时先把旧模型从原生内存里释放，避免两套权重同时驻留。
            detector?.release()
            val loaded = YoloDetector.forSource(this, source)?.also { it.load() }
            detector = loaded
            detectorSource = source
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
                // 模板预热：加载该游戏的模板集与 MLP，
                // 这样第一次点「分」不用等。
                if (ensureDetector() == null) {
                    error = "缺少「${settings.gameSource.label}」的识别模板"
                }
                // 直接取具体原因，不要把「引擎文件缺失」误报成「缺权重」。
                val engineIssue = EngineHolder.unavailableReason(this, settings.engineKind)
                if (engineIssue == null) {
                    EngineHolder.warmUp(this, settings)
                } else {
                    error = engineIssue
                }
            } catch (t: Throwable) {
                error = "预热失败：${t.message}"
            }
            main.post {
                warmUpRunning = false
                warmUpError = error
                if (!isShowing) return@post
                refreshTriggerLabel()
                if (error != null) Log.w(TAG, "warm-up: $error")
            }
        }.start()
    }

    // ---------------------------------------------------------------- 定标

    /** 当前游戏是否有定标（任何分辨率都算；没有才把主按钮切成「标」）。 */
    private fun hasCalibration(): Boolean =
        CalibrationStore(this).loadForGame(settings.gameSource).isNotEmpty()

    /**
     * 结算主按钮文案：没有定标 →「标」。
     *
     * 定标必须在**游戏画面**上取帧，而主界面本身也是屏幕内容；从主界面点
     * 「校准棋盘」只会抓到助手自己。因此把入口放到游戏里的悬浮按钮上：
     * 进入游戏后看到「标」，点一下就能用当前棋盘画面定标。
     */
    private fun refreshTriggerLabel() {
        if (editing || busy) return
        calibrationNeeded = !hasCalibration()
        trigger?.text = when {
            calibrationNeeded -> "标"
            settings.trackingMode == TrackingMode.RECOGNITION -> "识"
            warmUpRunning -> "预"
            else -> "分"
        }
    }

    /**
     * 在游戏画面上抓一帧，存成临时 PNG 后打开定标页。
     *
     * 与 [analyseNow] 一样先把悬浮层从 WindowManager 摘掉，否则「标」/圆片
     * 会被截进定标图；等定标页结束（保存或返回）再由它把悬浮层拉起来。
     */
    private fun startCalibrationCapture() {
        if (calibrationCapture || busy || editing) return
        val capture = ScreenCaptureService.instance ?: run {
            toast("请先在主界面「开始抓屏」")
            return
        }
        if (!isShowing) return
        calibrationCapture = true
        busy = true
        trigger?.text = "…"
        toast("正在抓取游戏画面…")

        val hp = hintParams
        val tp = triggerParams
        val cp = sideChipParams
        val lcp = labelChipParams
        val removedHint = hintView
        val removedTrigger = trigger
        val removedChip = sideChip
        val removedLabel = labelChip
        val manager = wm
        if (manager != null) {
            if (removedHint != null) runCatching { manager.removeView(removedHint) }
            if (removedTrigger != null) runCatching { manager.removeView(removedTrigger) }
            if (removedChip != null) runCatching { manager.removeView(removedChip) }
            if (removedLabel != null) runCatching { manager.removeView(removedLabel) }
            engineChip?.let { runCatching { manager.removeView(it) } }
            pauseChip?.let { runCatching { manager.removeView(it) } }
            opponentChip?.let { runCatching { manager.removeView(it) } }
            turnChip?.let { runCatching { manager.removeView(it) } }
        }
        overlayExtra = false

        Thread {
            try {
                // 等窗口真正从合成里消失，和「分」抓帧保持同样的等待。
                Thread.sleep(140)
                val bmp = capture.captureFrame() ?: run {
                    main.post {
                        reattachAfterCapture(
                            removedHint, removedTrigger, removedChip, removedLabel,
                            hp, tp, cp, lcp,
                        )
                        toast("抓帧失败：${capture.lastError ?: "未知原因"}")
                    }
                    return@Thread
                }
                val outFile = java.io.File(filesDir, "calibration-capture.png")
                java.io.FileOutputStream(outFile).use { out ->
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
                bmp.recycle()
                main.post {
                    if (!isShowing) return@post
                    // 收起悬浮层，避免按钮压在定标页上；定标页结束时负责恢复。
                    hideOverlay()
                    startActivity(
                        Intent(this, SetupActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            putExtra(SetupActivity.EXTRA_IMAGE_PATH, outFile.absolutePath)
                            putExtra(SetupActivity.EXTRA_FROM_OVERLAY, true)
                        },
                    )
                }
            } catch (t: Throwable) {
                Log.w(TAG, "calibration capture failed", t)
                main.post {
                    reattachAfterCapture(
                        removedHint, removedTrigger, removedChip, removedLabel,
                        hp, tp, cp, lcp,
                    )
                    toast("抓帧失败：${t.message}")
                }
            } finally {
                busy = false
                calibrationCapture = false
                // 抓帧失败时视图已挂回，按钮要从「…」恢复成「标」。
                main.post { refreshTriggerLabel() }
            }
        }.start()
    }

    // ---------------------------------------------------------------- 分析

    private fun analyseNow() {
        if (editing) return
        // 手动分析优先：先把可能还在跑的自动分析撤掉，避免两个搜索抢同一个
        // 引擎实例（皮卡鱼会串行化，但自动那一路的结果已经无意义了）。
        cancelAutoAnalysis()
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

        // 当前游戏还没有自己的检测模型时明确拒绝。
        // 绝不能借用另一套权重——两套棋子画法不同，硬套只会读出一盘错子。
        if (ensureDetector() == null) {
            toast(
                "缺少「${settings.gameSource.label}」的识别模板" +
                    "（assets/${settings.gameSource.templateDir}/）",
            )
            return
        }

        // 只取**当前游戏**的定标：两套棋盘位置不同，混用等于没定标。
        // 同一游戏可能有多份（对局/测评/残局/关卡页的棋盘位置不同），
        // 把「上次成功的那份」排在最前，命中它就不必再试别的。
        val candidates = CalibrationStore(this).candidatesFor(
            settings.gameSource,
            capture.captureWidth,
            capture.captureHeight,
            preferred = lastCalibration,
        )
        if (candidates.isEmpty()) {
            Log.w(TAG, "no calibration for ${capture.captureWidth}x${capture.captureHeight}")
            // 还没有定标：直接在游戏画面里抓帧进定标页，比一句「请先定标」
            // 有用——用户此刻就在游戏里，正是取帧的唯一时机。
            startCalibrationCapture()
            return
        }
        // 按引擎分别检查可用性：象眼走 JNI（原生库没加载就是 ABI 不支持），
        // 皮卡鱼要二进制 + NNUE 权重，必须提前拒绝而不是让引擎启动失败。
        if (!EngineHolder.isAvailable(this, settings.engineKind)) {
            toast(
                when {
                    settings.engineKind.key == "eleeye" -> "象眼原生库加载失败（ABI 不支持）"
                    else -> warmUpError ?: "请先在主界面「下载权重」"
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
        val lcp = labelChipParams
        val removedHint = hintView
        val removedTrigger = trigger
        val removedChip = sideChip
        val removedLabel = labelChip
        val manager = wm
        if (manager != null) {
            if (removedHint != null) runCatching { manager.removeView(removedHint) }
            if (removedTrigger != null) runCatching { manager.removeView(removedTrigger) }
            if (removedChip != null) runCatching { manager.removeView(removedChip) }
            if (removedLabel != null) runCatching { manager.removeView(removedLabel) }
            // 引擎圆片贴在屏幕左边缘，会压住棋盘左侧那几列，抓帧前必须一起摘掉。
            engineChip?.let { runCatching { manager.removeView(it) } }
            pauseChip?.let { runCatching { manager.removeView(it) } }
            opponentChip?.let { runCatching { manager.removeView(it) } }
            turnChip?.let { runCatching { manager.removeView(it) } }
        }
        // 悬浮层已从合成里摘掉：这一帧是干净的，跟随可以恢复占位对比。
        overlayExtra = false

        Thread {
            var bitmap: Bitmap? = null
            try {
                Log.i(TAG, "worker start")
                // 等窗口真正从合成里消失
                Thread.sleep(140)
                bitmap = capture.captureFrame() ?: run {
                    main.post {
                        reattachAfterCapture(
                            removedHint, removedTrigger, removedChip, removedLabel,
                            hp, tp, cp, lcp,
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
                        removedHint, removedTrigger, removedChip, removedLabel,
                        hp, tp, cp, lcp,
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
                val det = ensureDetector()
                if (det == null) {
                    toast("识别模板未就绪")
                    return@Thread
                }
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
                //
                // 这一步是常态下的性能关键：整盘要跑 90 格 × (175 模板 NCC +
                // 笔画 OCR + MLP)，而走一步只改动 2–4 格。去掉它之后每次「点分」
                // 都要全量重认，实测明显变慢。
                var usedCalibration = candidates.first()
                var recognition: Recognition? = null
                var usedIncremental = false
                val recognizeStarted = System.nanoTime()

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
                    val incremental = runCatching {
                        YoloRecognizer.recognize(
                            frame, previousCal, det,
                            settings.playerSide, settings.forcedSideToMove,
                            checkScene = false, prior = previous,
                        )
                    }.getOrNull()
                    if (incremental != null) {
                        val moves = MoveInference.infer(previous.board, incremental.board)
                        if (moves != null) {
                            recognition = incremental
                            usedCalibration = det.lastCalibration ?: previousCal
                            usedIncremental = true
                            Log.i(TAG, "incremental ok moves=${moves.size}")
                        }
                    }
                }

                if (!usedIncremental) {
                    // 同一游戏可能存了多份定标（对局 / 测评 / 残局 / 关卡页的
                    // 棋盘位置并不一致）。**逐份识别、按质量择优**：
                    //   · 有子格数优先（漏认整片说明网格根本没对上）；
                    //   · 其次看对齐均值（格子偏一两像素时仍然认得出，只是偏低）。
                    //
                    // 常态下 candidatesFor 已把「上次成功的那份」排在最前，
                    // 它一旦达标就不再试其余候选，所以点一次「分」通常仍然
                    // 只跑一遍识别；只有换了页面（那份定标明显变差）才会多试。
                    var bestScore = -1f
                    for (cal in candidates) {
                        if (cancelRequested || token != analysisToken) return@Thread
                        val r = YoloRecognizer.recognize(
                            frame, cal, det,
                            settings.playerSide, settings.forcedSideToMove,
                            checkScene = false,
                        )
                        val occupied = r.occupied()
                        if (occupied.isEmpty()) continue
                        val align = occupied.map { it.alignmentConfidence }.average().toFloat()
                        // 有子格数占主导，对齐均值做细分（权重 4 相当于
                        // 对齐差 0.1 ≈ 少认 0.4 个子的代价）。
                        val score = occupied.size + align * 4f
                        if (recognition == null || score > bestScore + CAL_SCORE_EPS) {
                            bestScore = score
                            usedCalibration = det.lastCalibration ?: cal
                            recognition = r
                        }
                        // 已经足够好就不再试后面的：够用即可，省下几轮识别。
                        if (occupied.size >= TRUSTED_PIECE_COUNT && align >= TRUSTED_ALIGN) break
                    }
                    Log.i(
                        TAG,
                        "calibration pick: ${candidates.size} candidates, " +
                            "best=${String.format(java.util.Locale.US, "%.2f", bestScore)}",
                    )
                }

                lastRecognizeMs = (System.nanoTime() - recognizeStarted) / 1_000_000
                if (usedIncremental) incrementalHits++ else fullRecognitions++
                Log.i(
                    TAG,
                    "recognize ${lastRecognizeMs}ms incremental=$usedIncremental " +
                        "hits=$incrementalHits full=$fullRecognitions " +
                        "pieces=${recognition?.occupied()?.size ?: 0}",
                )

                // 所有候选定标都不可用：这时才精修网格，而且**只精修一次**。
                //
                // 早期实现是每个候选各触发一次精修，候选留得多时（同一页面
                // 反复微调会攒下好几份）「点分」会被拖到十几秒。模板识别按
                // 定标取样，精修确实是唯一能救回偏网格的手段，但它应该是
                // 最后手段，而不是每次识别的固定成本。
                //
                // 是否精修按「识别质量」判定，不按「棋子数量」：残局天然只有
                // 几个子，按数量判会误触发几秒的精修。
                var first = recognition
                val needsRefine = first == null ||
                    first.occupied().isEmpty() ||
                    first.alignmentMean() < YoloDetector.MIN_ALIGN ||
                    first.misaligned ||
                    Fen.playableReason(first.board) != null
                if (needsRefine) {
                    main.post {
                        if (token == analysisToken) {
                            hintView?.update(
                                usedCalibration, first?.flipped ?: false,
                                null, emptyList(), "",
                                "识别不可靠，正在自动校正网格…",
                            )
                        }
                    }
                    val refined = runCatching {
                        det.refineCalibration(
                            frame, usedCalibration,
                            maxSeconds = AUTO_REFINE_SECONDS,
                            shouldCancel = {
                                cancelRequested || token != analysisToken || !isShowing
                            },
                        )
                    }.getOrNull()
                    if (refined != null && refined.reason == null &&
                        refined.calibration != usedCalibration
                    ) {
                        val r = YoloRecognizer.recognize(
                            frame, refined.calibration, det,
                            settings.playerSide, settings.forcedSideToMove,
                            checkScene = false,
                        )
                        // 精修后必须**真的更好**才采用：局面可开局，或至少质量更高。
                        // 否则保留原结果，并照常把 issues 报给用户，不出错误箭头。
                        if (r.occupied().isNotEmpty() &&
                            (Fen.playableReason(r.board) == null ||
                                r.alignmentMean() > (first?.alignmentMean() ?: 0f))
                        ) {
                            usedCalibration = det.lastCalibration ?: refined.calibration
                            first = r
                            recognition = r
                            // 精修结果属于当前游戏，带上归属存下来，下次直接用。
                            // 每游戏只留一份，所以这里只会替换、不会累积。
                            CalibrationStore(this).save(
                                usedCalibration.withGame(settings.gameSource),
                            )
                            Log.i(TAG, "refined ok pieces=${r.occupied().size}")
                        }
                    }
                }

                if (first == null) {
                    // 把诊断信息带出来：用户能直接告诉我「模板缺失 / 定标不对 /
                    // 画面不是棋盘」，而不是只有一句「没检测到棋子」。
                    val diag = buildString {
                        append("识别不可靠：没有检测到棋子")
                        append("\n模板=").append(settings.gameSource.label)
                        append(" 定标=").append(candidates.size).append(" 份")
                        append(" 帧=").append(frame.width).append("x").append(frame.height)
                    }
                    main.post {
                        if (token == analysisToken) {
                            hintView?.update(
                                candidates.first(), false, null, emptyList(), "", diag,
                            )
                        }
                    }
                    return@Thread
                }

                // 场景检查（偏暗/遮挡）由 YoloRecognizer 写进 issues，
                // 这里不单独再扫一遍整屏像素——下面统一处理 issues。

                val result = recognition ?: return@Thread
                if (cancelRequested || token != analysisToken) return@Thread
                lastCalibration = usedCalibration
                // 这一帧是干净的整盘识别结果，实时跟随从它开始：
                // 快照重置、帧差基准作废（接下来的画面里会有箭头）。
                lastSnapshot = result
                // 记录快照的「适用条件」：增量识别只在这些条件都满足时才可用。
                lastAnalyzedSource = settings.gameSource
                snapshotFromLive = false
                livePaused = false
                liveFirstMismatchAt = 0L
                liveResetBaseline()
                // 这次手动分析已经出过着法，别让跟随立刻又自动跑一遍。
                autoAnalysisKey = Fen.serialize(result.board, result.sideToMove)
                // 用这张干净帧为本盘建立「棋子参考库」：之后逐手判定只比字形，
                // 不再跑 YOLO 模型。这一帧是摘掉悬浮层后抓的，没被标注污染。
                liveRefs = null
                runCatching {
                    val cleanProbe = settings.gameSource.probeFrame(frame, usedCalibration)
                    liveRefs = LiveTracker.buildRefs(result.board, cleanProbe, result.flipped)
                    Log.i(TAG, "live refs built for ${liveRefs?.codes?.size ?: 0} piece kinds")
                }.onFailure { Log.w(TAG, "build live refs failed", it) }
                overlayExtra = false

                dumpDiagnostics(frame, usedCalibration, result, settings)
                // 轮走方由 YoloRecognizer 已经推断好，直接用它的结论。
                val sideGuess = SideGuess(result.sideToMove, result.sideReason)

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
                            fit = result.gridFit,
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
                                fit = result.gridFit,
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
                                fit = result.gridFit,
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
                                fit = result.gridFit,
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
                                fit = result.gridFit,
                            )
                        }
                    }
                    return@Thread
                }

                val perspective = bottomSide(result)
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
                    val reason = t.message.orEmpty()
                    // 「引擎拒绝该局面」是局面本身不合法（识别错子、缺将、
                    // 双方同时被将），重启引擎再算一遍只会白等一次 movetime，
                    // 结果也必然一样。直接把这个原因报给用户更省事。
                    if (reason.contains("拒绝该局面")) {
                        main.post {
                            if (token == analysisToken) {
                                hintView?.update(
                                    lastCalibration ?: Calibration(0f, 1f, 0f, 1f),
                                    result.flipped, null, emptyList(), "",
                                    "当前局面不合法，引擎已跳过（识别可能有误）",
                                )
                            }
                        }
                        return@Thread
                    }
                    // **超时绝不能重启**。引擎多半只是算得慢，进程仍然活着、
                    // 仍在往管道里写；这时再起一个新进程，就会出现两个进程
                    // 抢同一个输出流，老进程的残留行让新实例立刻读到 EOF/串行，
                    // 表现正是「引擎进程已退出，过一会儿又能用」。
                    // 实测短时间内因此堆起过 5–7 个引擎进程。
                    if (reason.contains("超时") || reason.contains("无响应")) {
                        Log.w(TAG, "engine slow, keep the process: $reason")
                        return@Thread
                    }
                    // 只有进程确实没了才重建（"已退出" / "未启动"）。
                    Log.w(TAG, "engine process gone, rebuild once: $reason", t)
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
                // 引擎自己报的失败原因必须显示出来。未加载权重、进程已退出、
                // 无响应、局面被拒……全压成一句「未给出着法」的话，用户只看到
                // 「0ms」和一句话，根本不知道该去做什么。
                val engineError = engineResult.error?.takeIf { it.isNotBlank() }
                val notice = when {
                    illegalBest -> "引擎着法不在合法着法内，已忽略"
                    notation == null && engineError != null -> "引擎失败：$engineError"
                    result.issues.isNotEmpty() -> result.issues.first()
                    notation == null -> "引擎未给出着法"
                    else -> null
                }
                val sideText = sideSummary(result, sideGuess.side, perspective)
                val infoLines = ArrayList<String>(4).apply {
                    add(if (scoreText.isEmpty()) "—" else scoreText)
                    add(
                        notation ?: when {
                            illegalBest -> "着法非法"
                            engineError != null -> "引擎失败"
                            else -> "未给出着法"
                        },
                    )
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
                    // 视角行只由 update() 的 sideText 参数渲染。
                    // 这里再 add 一次会让信息卡把它画两遍（实测截图就是这样）。
                }

                runCatching {
                    com.xq.assist.stats.StatsRepository.recordAnalysis(
                        this@OverlayService,
                        com.xq.assist.stats.AnalysisRecord(
                            ts = System.currentTimeMillis(),
                            mode = "manual",
                            gameSource = settings.gameSource.key,
                            engineKind = settings.engineKind.key,
                            fen = Fen.serialize(result.board, sideGuess.side),
                            bestMove = move?.let { com.xq.assist.core.Iccs.toIccs(it) },
                            notation = notation,
                            scoreCp = engineResult.scoreCp,
                            mateIn = engineResult.mateIn,
                            depth = engineResult.depth,
                            nodes = engineResult.nodes,
                            elapsedMs = engineResult.elapsedMs.toLong(),
                            sideToMove = sideGuess.side,
                            perspective = perspective,
                            flipped = result.flipped,
                            pieceCount = result.occupied().size,
                            issuesCount = result.issues.size,
                            issuesText = result.issues.takeIf { it.isNotEmpty() }?.joinToString(";"),
                            confidence = result.alignmentMean(),
                        ),
                    )
                }

                main.post {
                    if (token == analysisToken) {
                        // 画面上出现了箭头/信息卡：跟随改用帧差判定，避免箭头
                        // 压住起点/落点导致占位对比失真。
                        overlayExtra = true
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
                            fit = result.gridFit,
                        )
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "analyse failed", t)
                if (!cancelRequested) toast("分析失败：${t.message}")
                main.post {
                    reattachAfterCapture(
                        removedHint, removedTrigger, removedChip, removedLabel,
                        hp, tp, cp, lcp,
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
                    main.post { refreshTriggerLabel() }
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

    /**
     * 评分 / 「N 步杀」统一成**屏幕下方那一方**的视角：正分 = 对玩家有利。
     *
     * UCI 的 `score` 永远是「轮走方」视角，所以这里必须先换算到玩家方，
     * 否则执黑时输赢会整个说反。
     *
     * @param sideToMove 局面轮走方（引擎的评估基准）
     * @param perspective 玩家方，必须来自 [bottomSide]
     */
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

    /**
     * 悬浮层上直接开关「棋子标注」。
     *
     * 标注是识别后核对结果的主要手段，但它会盖住棋子右下角那一块盘面。
     * 用户经常需要「先看标注确认认对了，再关掉标注看干净盘面」，
     * 为此切回主界面太打断，所以在「分」旁边放了一个开关。
     *
     * 与主界面里的同名开关是**同一份设置**：这里改完写回 SettingsStore，
     * 主界面 onResume 重新读取时状态是一致的，不会出现两处互相打架。
     */
    private fun toggleCellLabels() {
        // 先读最新设置：用户可能刚在主界面改过思考时间/线程等，
        // 不能拿悬浮层打开时缓存的旧值把它们覆盖回去。
        val latest = SettingsStore.load(this)
        val next = !latest.showCellLabels
        settings = latest.copy(showCellLabels = next)
        SettingsStore.save(this, settings)

        // 立刻生效：已经在画的标注要马上消失/出现，不能等下一次分析。
        hintView?.showCellLabels = next
        hintView?.invalidate()
        labelChip?.let { applyLabelChipLook(it, next) }
        // 实时跟随以「标注显示着」为前提：关掉标注就该停下来省电，
        // 打开时再恢复。
        restartTrackingIfNeeded()
        toast(if (next) "棋子标注：开" else "棋子标注：关")
    }

    /**
     * 圆片文案用「注 / 隐」而不是两种颜色。
     *
     * 悬浮层压在木色棋盘上，单靠底色深浅在强光或深色棋盘上分不出来；
     * 一个字直接说明当前状态，不需要记「实心代表什么」。
     */
    private fun labelChipText(on: Boolean): String = if (on) "注" else "隐"

    private fun labelChipColor(on: Boolean): Int =
        if (on) Color.rgb(70, 96, 100) else Color.rgb(52, 56, 54)

    /**
     * 悬浮层上直接切换引擎：皮卡鱼 ↔ 象眼 循环。
     *
     * 为什么需要它：两个引擎的取舍完全不同（最强棋力 / 零启动延迟且不必
     * 下权重），用户经常要「先用快的看个大概，再换强的细算」。为此切回
     * 主界面会中断对局，所以在「分」旁边放一个圆片。
     *
     * 切换后**立刻重建引擎实例**（[EngineHolder.get] 按 kind 判定配置变化），
     * 并顺手做一次预热；正在跑的分析先取消，否则旧引擎的结果会算到新配置上。
     */
    private fun cycleEngine() {
        val latest = SettingsStore.load(this)
        val next = EngineKind.cycle(latest.engineKind)
        settings = latest.copy(engineKind = next)

        // 引擎不可用时不能悄悄切过去：皮卡鱼缺权重会直接失败。
        val reason = EngineHolder.unavailableReason(this, next)
        if (reason != null) {
            // 配置照常保存，这样主界面能看出用户选了什么；但明确告知不可用。
            SettingsStore.save(this, settings)
            applyEngineChipLook(engineChip ?: return)
            toast("${next.label}不可用：$reason")
            return
        }

        SettingsStore.save(this, settings)
        applyEngineChipLook(engineChip ?: return)
        toast("引擎：${next.label}")
        cancelAutoAnalysis()

        // **关闭旧引擎必须放到后台线程**。
        //
        // PikafishEngine.close() 是 @Synchronized 且内部会 waitFor(2s) 等进程退出；
        // 若后台分析线程此刻正卡在 analyse 的读行上，主线程要连着等两段。
        // 之前这里直接在主线程调 EngineHolder.close()，实测触发过 ANR
        // （Input dispatching timed out，5 秒），系统直接把整个应用杀掉。
        // 现在主线程只更新界面状态，销毁与预热都在后台串行完成。
        Thread {
            runCatching { EngineHolder.close() }
                .onFailure { Log.w(TAG, "close ${latest.engineKind.key} failed", it) }
            // 重建 + 预热同样在后台：皮卡鱼要加载 48MB NNUE。
            runCatching {
                EngineHolder.warmUp(this, settings)
            }.onFailure { Log.w(TAG, "warm up ${next.key} failed", it) }
        }.start()
    }

    /** 圆片文案：单字，和旁边的「注/隐」「红/黑/自」保持一致的视觉语言。 */
    private fun engineChipText(kind: EngineKind): String = when (kind) {
        EngineKind.PIKAFISH -> "鱼"
        EngineKind.ELEEYE -> "象"
    }

    /** 不可用的引擎用灰底，不用点开就知道它当前用不了。 */
    private fun applyEngineChipLook(chip: TextView) {
        val kind = settings.engineKind
        val unavailable = EngineHolder.unavailableReason(this, kind) != null
        chip.text = engineChipText(kind)
        chip.setBackground(
            circleBackground(
                if (unavailable) Color.rgb(52, 56, 54) else Color.rgb(76, 122, 107),
            ),
        )
    }

    /** 暂停圆片：「停」= 自动识别开着；「开」= 已暂停。 */
    private fun applyPauseChipLook(chip: TextView) {
        val paused = trackingPaused
        chip.text = if (paused) "开" else "停"
        chip.setBackground(
            circleBackground(
                if (paused) Color.rgb(120, 92, 64) else Color.rgb(76, 122, 107),
            ),
        )
        chip.alpha = if (paused) 0.72f else 1f
    }

    /** 暂停/恢复自动识别与提示；手动「分」/「识」仍可用。 */
    private fun toggleTrackingPaused() {
        trackingPaused = !trackingPaused
        pauseChip?.let { applyPauseChipLook(it) }
        if (trackingPaused) {
            stopLive()
            stopRecognition()
            stopHintWatch()
            cancelAutoAnalysis()
            overlayExtra = false
            hintView?.clearBoardOverlay()
            hintView?.clearCard()
            toast("已暂停自动识别与提示，可以自己走棋；再点「开」恢复")
        } else {
            toast("已恢复自动识别")
            restartTrackingIfNeeded()
        }
        Log.i(TAG, "tracking paused=$trackingPaused")
    }

    /** 对方提示圆片：开 = 橙色，关 = 灰色。 */
    private fun applyOpponentChipLook(chip: TextView) {
        val on = settings.opponentHints
        chip.text = "敌"
        chip.setBackground(
            circleBackground(
                if (on) Color.rgb(213, 126, 36) else Color.rgb(52, 56, 54),
            ),
        )
        chip.alpha = if (on) 1f else 0.72f
    }

    /** 开关「对方回合也提示」：对方最佳着法用橙色显示。 */
    private fun toggleOpponentHints() {
        settings = settings.copy(opponentHints = !settings.opponentHints)
        SettingsStore.save(this, settings)
        opponentChip?.let { applyOpponentChipLook(it) }
        if (!settings.opponentHints && hintView?.orangeHint == true) {
            // 当前屏幕上是对方提示：立即收起并停掉它的引擎
            stopHintWatch()
            hintView?.clearBoardOverlay()
            hintView?.clearCard()
            overlayExtra = false
            cancelAutoAnalysis()
        }
        toast(
            if (settings.opponentHints) {
                "对方回合也提示：橙色"
            } else {
                "已关闭对方回合提示"
            },
        )
        Log.i(TAG, "opponent hints=${settings.opponentHints}")
    }

    /**
     * 手动纠正轮走：以当前识别局面为准，把轮走方翻到另一方。
     * 同一局面内手动优先于高亮/MoveInference；棋盘一变就自动失效。
     */
    private fun flipTrackedTurn() {
        val rec = lastRecognition ?: run {
            toast("还没有识别结果，点「识」先识别一次")
            return
        }
        val current = lastTurnSide ?: rec.sideToMove
        val next = Pieces.otherSide(current)
        manualTurnOverride = Fen.serialize(rec.board, Pieces.RED) to next
        uncertainRecognitionStreak = 0
        stopHintWatch()
        hintView?.clearBoardOverlay()
        hintView?.clearCard()
        overlayExtra = false
        cancelAutoAnalysis()
        autoAnalysisKey = null
        // 立即按纠正后的轮走再跑一次识别/自动分析
        if (recognitionRunning) {
            recognitionHandler?.removeCallbacksAndMessages(null)
            recognitionHandler?.post(recognitionTick)
        } else {
            startRecognition()
        }
        trigger?.text = "…"
        main.postDelayed({ if (!editing && !busy) refreshTriggerLabel() }, 1200L)
        val mine = bottomSide(rec) == next
        toast(if (mine) "已纠正：轮到你走" else "已纠正：轮到对方走")
        Log.i(TAG, "manual turn override turn=$next")
    }

    private fun applyLabelChipLook(chip: TextView, on: Boolean) {
        chip.text = labelChipText(on)
        chip.setBackground(circleBackground(labelChipColor(on)))
        chip.alpha = if (on) 1f else 0.62f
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
            // 没有定标时「标」会走 startCalibrationCapture；这里兜底同一入口，
            // 避免长按「分」进入一个什么都没有的微调模式。
            startCalibrationCapture()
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
        labelChip?.visibility = View.GONE
        turnChip?.visibility = View.GONE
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
        sideChip?.visibility = if (overlayVisible) View.VISIBLE else View.GONE
        labelChip?.visibility = if (overlayVisible) View.VISIBLE else View.GONE
        turnChip?.visibility = if (
            overlayVisible && settings.trackingMode == TrackingMode.RECOGNITION
        ) {
            View.VISIBLE
        } else {
            View.GONE
        }
        refreshTriggerLabel()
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
                    // 识别性能：最近一次耗时与增量/整盘命中比例。
                    // 增量命中率高说明只重认了变化格；若这里有大量 full，
                    // 说明快照条件（同游戏/同分辨率/非跟随快照）没满足。
                    appendLine(
                        "perf=recog:${lastRecognizeMs}ms " +
                            "incremental:$incrementalHits full:$fullRecognitions",
                    )
                    // 逐格识别明细：直接把这次已有的结果打出来。
                    //
                    // 过去这里是再调一次 detect() 拿「原始检测」，但适配壳的
                    // detect() 会重新跑一遍整盘识别（90 格 NCC+OCR+MLP），
                    // 等于每次分析都多花一倍时间。模板识别的逐格置信度就在
                    // recognition.cells 里，没有必要重算。
                    val lowCells = recognition.cells
                        .filter { it.piece != Pieces.EMPTY }
                        .sortedBy { it.confidence }
                        .take(40)
                    appendLine("cells=${lowCells.size}（按置信度升序）")
                    for (c in lowCells) {
                        appendLine(
                            "  (${c.x},${c.y}) ${Pieces.pieceName(c.piece)} " +
                                String.format("%.2f", c.confidence),
                        )
                    }
                    // 规则纠正的明细：用户报「出现自动纠正」时，这两行直接告诉他
                    // 是哪几格、原来认成什么，不用再去翻 logcat。
                    val fixedCells = recognition.cells.filter { it.originalPiece != Pieces.EMPTY }
                    if (fixedCells.isNotEmpty()) {
                        appendLine(
                            "fixes=" + fixedCells.joinToString("；") { c ->
                                val sx = if (recognition.flipped) Board.COLS - 1 - c.x else c.x
                                val sy = if (recognition.flipped) Board.ROWS - 1 - c.y else c.y
                                "第${sy + 1}行第${sx + 1}列 " +
                                    "${Pieces.pieceName(c.originalPiece)}→${Pieces.pieceName(c.piece)}" +
                                    "（置信度 ${String.format("%.2f", c.confidence)}）"
                            },
                        )
                    }
                    appendLine(
                        "settings=movetime:${settings.movetimeMs} " +
                            "threads:${settings.effectiveThreads()} " +
                            "hash:${settings.hashMb} " +
                            "player:${settings.playerSide} " +
                            "forced:${settings.forcedSideToMove}",
                    )
                },
            )
            // 归档这一份现场：`last-analysis.*` 下次分析就被覆盖了，
            // 用户报「某一局认错了」时往往已经过了几手，拿不到当时的帧和 FEN。
            // 带时间戳留一份，配合 tools/_probe_audit.py 就能批量回放定位。
            runCatching {
                val ts = java.text.SimpleDateFormat("MMdd-HHmmss-SSS", java.util.Locale.US)
                    .format(java.util.Date())
                val txtSrc = java.io.File(dir, "last-analysis.txt")
                if (txtSrc.isFile) {
                    txtSrc.copyTo(java.io.File(dir, "analysis-$ts.txt"), overwrite = true)
                }
                val pngSrc = java.io.File(dir, "last-analysis.png")
                if (pngSrc.isFile) {
                    pngSrc.copyTo(java.io.File(dir, "analysis-$ts.png"), overwrite = true)
                }
                pruneDiagnostics(dir)
            }.onFailure { Log.w(TAG, "archive diagnostics failed", it) }
        } catch (t: Throwable) {
            Log.w(TAG, "dump diagnostics failed", t)
        }
    }

    /**
     * 只保留最近 [DIAG_ARCHIVE_KEEP] 组归档（每组 png + txt）。
     *
     * 不清理的话，每点一次「分」就多 1.5MB，玩一晚上能把手机塞满。
     */
    private fun pruneDiagnostics(dir: java.io.File) {
        val files = dir.listFiles { f -> f.name.startsWith("analysis-") } ?: return
        // png 与 txt 成对，按数量上限的两倍判断
        if (files.size <= DIAG_ARCHIVE_KEEP * 2) return
        files.sortedBy { it.lastModified() }
            .dropLast(DIAG_ARCHIVE_KEEP * 2)
            .forEach { runCatching { it.delete() } }
    }

    /**
     * 把「分」移到新位置，并让它旁边的三个圆片同步重排。
     *
     * 抽出来是因为四个按钮各自都能拖：不论抓的是哪一个，最终都是移动
     * 「分」的坐标、其余圆片按槽位重新算位置 —— 这样它们永远保持并排。
     */
    private fun moveAll(manager: WindowManager) {
        val params = triggerParams ?: return
        // 注意：只能拿「分」自己的 View 去套 triggerParams。拖圆片时若把
        // triggerParams 传给圆片的 updateViewLayout，圆片会被改成「分」的
        // 尺寸与位置，直接错位。
        trigger?.let { runCatching { manager.updateViewLayout(it, params) } }
        sideChipParams?.let { cp ->
            cp.x = chipLeftFor(params, 0)
            cp.y = chipTopFor(params)
            runCatching { sideChip?.let { manager.updateViewLayout(it, cp) } }
        }
        labelChipParams?.let { lp ->
            lp.x = chipLeftFor(params, 1)
            lp.y = chipTopFor(params)
            runCatching { labelChip?.let { manager.updateViewLayout(it, lp) } }
        }
        turnChipParams?.let { tcp ->
            tcp.x = chipLeftFor(params, 1)
            tcp.y = chipTopFor(params)
            runCatching { turnChip?.let { manager.updateViewLayout(it, tcp) } }
        }
        engineChipParams?.let { ep ->
            ep.x = chipLeftFor(params, 2)
            ep.y = chipTopFor(params)
            runCatching { engineChip?.let { manager.updateViewLayout(it, ep) } }
        }
        pauseChipParams?.let { pp ->
            pp.x = chipLeftFor(params, 3)
            pp.y = chipTopFor(params)
            runCatching { pauseChip?.let { manager.updateViewLayout(it, pp) } }
        }
        opponentChipParams?.let { op ->
            op.x = chipLeftFor(params, 4)
            op.y = chipTopFor(params)
            runCatching { opponentChip?.let { manager.updateViewLayout(it, op) } }
        }
    }

    /** 按跟子方式摆放悬浮按钮/圆片：实时识别放棋盘上方，高亮跟随保持右侧中部。 */
    private fun applyTrackingLayout() {
        val manager = wm ?: return
        val tp = triggerParams ?: return
        val density = resources.displayMetrics.density
        val recognition = settings.trackingMode == TrackingMode.RECOGNITION
        if (recognition) {
            tp.x = (12 * density).toInt()
            tp.y = statusBarHeightPx() + (8 * density).toInt()
        } else {
            tp.x = screenWidthPx - tp.width - (10 * density).toInt()
            tp.y = screenHeightPx / 2
        }
        keepTriggerOutOfBoard(tp)
        moveAll(manager)
        // 实时识别模式的标注只在提示时出现，常驻圆片隐藏。
        labelChip?.visibility = if (overlayVisible && !recognition) {
            View.VISIBLE
        } else {
            View.GONE
        }
        // 「轮」纠错只在实时识别模式显示（和标注共用第 1 个位置）。
        turnChip?.visibility = if (overlayVisible && recognition) {
            View.VISIBLE
        } else {
            View.GONE
        }
        // 对方提示圆片只在实时识别模式显示。
        opponentChip?.visibility = if (overlayVisible && recognition) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    /** 实时识别模式：按钮不许压在定标区域内，拖上去就吸附到棋盘上方/下方。 */
    private fun keepTriggerOutOfBoard(tp: WindowManager.LayoutParams) {
        if (settings.trackingMode != TrackingMode.RECOGNITION) return
        if (screenWidthPx <= 0 || screenHeightPx <= 0) return
        val cal = lastCalibration ?: CalibrationStore(this)
            .candidatesFor(settings.gameSource, screenWidthPx, screenHeightPx)
            .firstOrNull() ?: return
        val left = cal.left * screenWidthPx
        val right = cal.right * screenWidthPx
        val top = cal.top * screenHeightPx
        val bottom = cal.bottom * screenHeightPx
        val size = tp.width
        val centerX = tp.x + size / 2f
        val centerY = tp.y + size / 2f
        if (centerX <= left || centerX >= right) return
        if (centerY <= top || centerY >= bottom) return
        val gap = (6 * resources.displayMetrics.density).toInt()
        tp.y = if (centerY < screenHeightPx / 2f) {
            (top - size - gap).toInt().coerceAtLeast(0)
        } else {
            (bottom + gap).toInt().coerceAtMost(screenHeightPx - size)
        }
    }

    private fun statusBarHeightPx(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) {
            resources.getDimensionPixelSize(id)
        } else {
            (24 * resources.displayMetrics.density).toInt()
        }
    }

    /** 「分」按钮的触摸：拖动整体；单击分析；长按（或编辑中单击）进入/保存网格微调。 */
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
                        moveAll(manager)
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
                            // 没有定标时按钮显示「标」：点/长按都是抓游戏画面定标。
                            calibrationNeeded -> startCalibrationCapture()
                            // 实时识别模式：单击强制重认，长按仍是网格微调。
                            settings.trackingMode == TrackingMode.RECOGNITION && held < 600 ->
                                requestRecognitionNow()
                            held >= 600 -> enterEditMode()
                            else -> analyseNow()
                        }
                    } else {
                        keepTriggerOutOfBoard(params)
                        moveAll(manager)
                    }
                    return true
                }
            }
            return false
        }
    }

    /**
     * 圆片的触摸：拖动时**整体移动**（与抓「分」完全一样），没拖动才算点击。
     *
     * 早期只有「分」能拖，三个圆片只能点。用户想把这一排挪个位置时，
     * 手指正好按在圆片上就会触发一次切换（换引擎/换轮走方/关标注），
     * 属于纯粹的误操作。现在四个按钮都是「拖 = 移动、点 = 功能」。
     */
    private inner class ChipDragTouch(
        private val onTap: () -> Unit,
    ) : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        private var moved = false

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            val params = triggerParams ?: return false
            val manager = wm ?: return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    // 圆片本身不动，位移是加到「分」上的，所以起点取「分」的坐标。
                    startX = params.x
                    startY = params.y
                    moved = false
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (abs(dx) > 12f || abs(dy) > 12f) moved = true
                    if (moved) {
                        params.x = startX + dx.toInt()
                        params.y = startY + dy.toInt()
                        moveAll(manager)
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        onTap()
                    } else {
                        keepTriggerOutOfBoard(params)
                        moveAll(manager)
                    }
                    return true
                }
            }
            return false
        }
    }

    /** 信息卡拖动热区对齐：每帧把透明热区贴到 HintView 画出的卡片矩形。 */
    private fun startPanelAlignLoop() {
        if (panelAlignRunning) return
        panelAlignRunning = true
        val h = Handler(Looper.getMainLooper())
        panelAlignHandler = h
        val tick = object : Runnable {
            override fun run() {
                if (!panelAlignRunning) return
                alignPanelDrag()
                h.postDelayed(this, 60L)
            }
        }
        h.post(tick)
    }

    private fun stopPanelAlignLoop() {
        panelAlignRunning = false
        panelAlignHandler?.removeCallbacksAndMessages(null)
        panelAlignHandler = null
    }

    private fun alignPanelDrag() {
        val hv = hintView ?: return
        val dv = panelDragView ?: return
        val dp = panelDragParams ?: return
        val rect = hv.panelRect
        val manager = wm ?: return
        if (rect == null || hv.visibility != View.VISIBLE ||
            rect.width() < 4f || rect.height() < 4f
        ) {
            if (dv.visibility != View.GONE) dv.visibility = View.GONE
            return
        }
        if (dv.visibility != View.VISIBLE) dv.visibility = View.VISIBLE
        val w = rect.width().toInt().coerceAtLeast(8)
        val hgt = rect.height().toInt().coerceAtLeast(8)
        val x = rect.left.toInt()
        val y = rect.top.toInt()
        if (dp.width != w || dp.height != hgt || dp.x != x || dp.y != y) {
            dp.width = w
            dp.height = hgt
            dp.x = x
            dp.y = y
            runCatching { manager.updateViewLayout(dv, dp) }
        }
    }

    /**
     * 拖动 AI 信息卡：位移直接写回 HintView 的 panelOffset 并刷新，
     * 松手持久化到设置。热区窗口本身不移动（它每帧跟随卡片矩形）。
     */
    private inner class PanelDragTouch(private val hint: HintView) : View.OnTouchListener {
        private var downRawX = 0f
        private var downRawY = 0f
        private var startDx = 0f
        private var startDy = 0f
        private var moved = false

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startDx = hint.panelOffsetX
                    startDy = hint.panelOffsetY
                    moved = false
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (abs(dx) > 8f || abs(dy) > 8f) moved = true
                    if (moved) {
                        hint.panelOffsetX = startDx + dx
                        hint.panelOffsetY = startDy + dy
                        hint.invalidate()
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (moved) {
                        settings = settings.copy(
                            infoPanelX = hint.panelOffsetX,
                            infoPanelY = hint.panelOffsetY,
                        )
                        SettingsStore.save(this@OverlayService, settings)
                    }
                    return true
                }
            }
            return false
        }
    }
}
