package com.xq.assist.ui

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.xq.assist.capture.Calibration
import com.xq.assist.capture.CalibrationRefiner
import com.xq.assist.capture.CalibrationStore
import com.xq.assist.capture.TemplateSet
import com.xq.assist.engine.SettingsStore
import com.xq.assist.service.ScreenCaptureService

/**
 * 定标页：抓一帧当前画面 → 点左上/右下两个交叉点 →（自动微调）→ 保存。
 *
 * 两点放好后仍可拖动角点微调，网格实时更新。自动微调只在「新点完两点」时
 * 触发；拖动不会触发，避免和手动调整互相覆盖。
 *
 * **保存始终可用**：微调可能跑十几秒，不能把保存按钮一起禁掉，否则用户会
 * 以为定标坏了。
 */
class SetupActivity : Activity() {

    private lateinit var view: CalibrationView
    private lateinit var status: TextView
    private lateinit var stepChip: TextView
    private lateinit var btnGrab: TextView
    private lateinit var btnSave: TextView
    private lateinit var btnRefine: TextView
    private lateinit var btnReset: TextView
    private lateinit var btnCancelRefine: TextView
    private lateinit var secondaryBar: LinearLayout

    private var templates: TemplateSet? = null
    private var refining = false
    private var refineStarted = 0L

    @Volatile
    private var refineCancelled = false

    @Volatile
    private var pickGeneration = 0

    private val ui = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            if (!refining) return
            val seconds = ((SystemClock.elapsedRealtime() - refineStarted) / 1000).toInt()
            status.text = "正在自动微调… 已用 ${seconds}s；当前网格随时可以先保存"
            ui.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        view = CalibrationView(this)
        view.onCalibrationChanged = { cal, autoRefine ->
            pickGeneration++
            when {
                cal == null -> {
                    ui.removeCallbacks(tick)
                    setStep("①", "点棋盘【左上角】的交叉点")
                }
                autoRefine -> {
                    setStep("②", "两点已定，正在自动微调…")
                    refineAsync(cal, pickGeneration)
                }
                else -> {
                    // 手动拖动：停掉耗时提示，后台那次精修的结果会被丢弃
                    ui.removeCallbacks(tick)
                    setStep("③", "已手动调整；可直接保存，或重新自动微调")
                }
            }
        }

        setContentView(build())
    }

    // ------------------------------------------------------------------ 布局

    private fun build(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Palette.BG)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Design.dp(this@SetupActivity, 8f),
                Design.dp(this@SetupActivity, 8f),
                Design.dp(this@SetupActivity, 16f),
                Design.dp(this@SetupActivity, 4f))
        }
        header.addView(Design.chip(this, "‹ 返回").apply {
            setOnClickListener { finish() }
        })
        header.addView(Design.title(this, "校准棋盘", 18f).apply {
            setPadding(Design.dp(this@SetupActivity, 12f), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        stepChip = TextView(this).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Palette.ACCENT_DEEP)
            background = Design.rounded(this@SetupActivity, Palette.ACCENT_WASH, 999f)
            setPadding(Design.dp(this@SetupActivity, 11f), Design.dp(this@SetupActivity, 5f),
                Design.dp(this@SetupActivity, 11f), Design.dp(this@SetupActivity, 5f))
        }
        header.addView(stepChip)
        root.addView(header)

        status = TextView(this).apply {
            text = "正在抓取画面…"
            textSize = 12.5f
            setTextColor(Palette.INK_SOFT)
            setPadding(Design.dp(this@SetupActivity, 20f), 0,
                Design.dp(this@SetupActivity, 20f), Design.dp(this@SetupActivity, 10f))
        }
        root.addView(status)

        // 棋盘画面占据主要空间，操作全部沉到底部。
        val frameHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Design.dp(this@SetupActivity, 12f), 0,
                Design.dp(this@SetupActivity, 12f), 0)
            addView(view, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
            ))
        }
        view.setBackgroundColor(Palette.CANVAS)
        root.addView(frameHost, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
        ))

        val actions = buildActions()
        root.addView(actions)
        // 底部操作条贴着导航栏，内边距要补到它身上，而不是留一条背景色带。
        Design.padForSystemBars(root, padBottom = false)
        Design.padBottomInset(actions)
        return root
    }

    private fun buildActions(): View {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Palette.SURFACE)
            setPadding(Design.dp(this@SetupActivity, 16f),
                Design.dp(this@SetupActivity, 12f),
                Design.dp(this@SetupActivity, 16f),
                Design.dp(this@SetupActivity, 12f))
        }

        // 次级操作收成一行小胶囊，主操作单独一行占满宽度。
        secondaryBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        btnGrab = Design.chip(this, "重新抓取").apply { setOnClickListener { capture() } }
        btnRefine = Design.chip(this, "自动微调").apply {
            setOnClickListener {
                val cal = view.calibration ?: return@setOnClickListener
                pickGeneration++
                refineAsync(cal, pickGeneration)
            }
        }
        btnReset = Design.chip(this, "重选").apply {
            setOnClickListener {
                pickGeneration++
                ui.removeCallbacks(tick)
                view.resetPicks()
                setStep("①", "点棋盘【左上角】的交叉点")
            }
        }
        btnCancelRefine = Design.chip(this, "取消微调", filled = true).apply {
            visibility = View.GONE
            setOnClickListener {
                refineCancelled = true
                visibility = View.GONE
                status.text = "正在取消自动微调…（当前网格保持不变）"
            }
        }
        for (chip in listOf(btnGrab, btnRefine, btnReset, btnCancelRefine)) {
            secondaryBar.addView(chip, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = Design.dp(this@SetupActivity, 8f) })
        }
        panel.addView(secondaryBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = Design.dp(this@SetupActivity, 10f) })

        btnSave = Design.button(this, "保存定标").apply { setOnClickListener { save() } }
        panel.addView(btnSave, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        return panel
    }

    private fun setStep(marker: String, text: String) {
        stepChip.text = marker
        status.text = text
    }

    override fun onResume() {
        super.onResume()
        if (view.bitmap == null) capture()
    }

    override fun onDestroy() {
        refineCancelled = true
        pickGeneration++
        ui.removeCallbacks(tick)
        super.onDestroy()
    }

    private fun capture() {
        val service = ScreenCaptureService.instance
        if (service == null) {
            status.text = "请先回主界面「开始抓屏」并允许录屏"
            return
        }
        status.text = "正在抓取画面…"
        Thread {
            val bmp = service.captureFrame()
            runOnUiThread {
                if (bmp == null) {
                    status.text = "抓帧失败：${service.lastError ?: "未知原因"}"
                } else {
                    view.bitmap = bmp
                    btnRefine.isEnabled = false
                    btnRefine.alpha = 0.45f
                    setStep("①", "点棋盘【左上角】的交叉点")
                }
            }
        }.start()
    }

    /**
     * 后台自动精修；期间「保存」保持可用，只禁用抓取/微调/重选。
     *
     * 80 组全分辨率识别在手机上约 5–15 秒（PC 版 10–35 秒），所以必须放后台。
     */
    private fun refineAsync(start: Calibration, generation: Int) {
        if (refining) {
            status.text = "已有一次自动微调在进行，请稍候（或直接保存）"
            return
        }
        val bitmap = view.bitmap ?: return
        refining = true
        refineCancelled = false
        refineStarted = SystemClock.elapsedRealtime()
        disable(btnGrab, true)
        disable(btnRefine, true)
        disable(btnReset, true)
        btnCancelRefine.visibility = View.VISIBLE
        // 保存不禁用：用户随时可以把当前网格定下来
        ui.post(tick)

        Thread {
            var result: CalibrationRefiner.Result? = null
            var error: String? = null
            try {
                val source = SettingsStore.load(this@SetupActivity).gameSource
                val tpl = templates ?: TemplateSet.load(assets, source).also { templates = it }
                result = CalibrationRefiner.refine(
                    image = bitmap,
                    start = start,
                    templates = tpl,
                    source = source,
                    maxSeconds = CalibrationRefiner.DEFAULT_MAX_SECONDS,
                    shouldCancel = {
                        refineCancelled || generation != pickGeneration
                    },
                )
            } catch (t: Throwable) {
                error = t.message
            }

            runOnUiThread {
                refining = false
                ui.removeCallbacks(tick)
                disable(btnGrab, false)
                disable(btnRefine, false)
                disable(btnReset, false)
                btnCancelRefine.visibility = View.GONE

                // 期间用户重选/拖动/保存过：丢弃这次结果，不要把界面改回去
                if (generation != pickGeneration) return@runOnUiThread

                val r = result
                if (r == null) {
                    setStep("!", "自动微调失败：${error ?: "未知原因"}；可保留两点直接保存")
                    return@runOnUiThread
                }
                // 先取到局部变量：r.reason 是跨模块的 public 属性，
                // Kotlin 不允许对它做智能转换（编译器会报 Smart cast impossible）。
                val reason = r.reason
                if (reason == null) {
                    view.applyCalibration(r.calibration)
                    setStep("✓", "网格已对齐，点「保存定标」")
                } else if (reason.startsWith("已取消")) {
                    setStep("③", "已取消自动微调；当前网格不变，可直接保存")
                } else {
                    // 精修未达标时**绝对不能**改网格：它会收敛到「整体错一行」
                    // 的候选（棋子还在、但都标错行，红帅/黑将随之消失），
                    // 应用后就会表现成「红方死局」。
                    setStep("!", "微调未达标（$reason），保留你点的两点")
                }
            }
        }.start()
    }

    private fun disable(target: TextView, disabled: Boolean) {
        target.isEnabled = !disabled
        target.alpha = if (disabled) 0.4f else 1f
    }

    private fun save() {
        val cal = view.calibration
        if (cal == null) {
            status.text = "请先点棋盘左上角与右下角两个交叉点"
            return
        }
        // 保存即定稿：作废还在跑的自动微调
        pickGeneration++
        ui.removeCallbacks(tick)
        // 定标要绑定到当前选中的游戏：两套棋盘位置不同，各自记一份，
        // 切游戏就不用重新标了。
        val source = SettingsStore.load(this).gameSource
        CalibrationStore(this).save(cal.withGame(source))
        finish()
    }
}
