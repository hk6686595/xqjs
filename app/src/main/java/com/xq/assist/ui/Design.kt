package com.xq.assist.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.CompoundButton
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView

/**
 * 界面配色：低饱和「墨玉」一套，全部同色温（偏冷的灰绿），
 * 避免纯黑/纯白与高饱和撞色。
 *
 * 上一版是暖米底 + 冷青强调，暖冷互相打架、中间还夹一个橘色告警，
 * 整体发灰发脏。现在底色改成中性灰绿，强调色只留一种深玉绿，
 * 告警/危险也压到同一饱和度档位，状态一多也不会花。
 *
 * 关键对比度（相对卡片底 [SURFACE]）：
 * - [INK] 12.6:1、[INK_SOFT] 6.4:1、[INK_FAINT] 3.4:1（只用于辅助小字）
 * - [ACCENT_DEEP] 6.8:1（正文级）、[ON_ACCENT] 对 [ACCENT] 4.9:1（按钮文字）
 */
object Palette {
    /** 页面底：中性灰绿，不用纯白也不发黄。 */
    val BG = Color.parseColor("#E9EBE7")
    /** 卡片面：比底略亮一档，拉开层次但仍是哑光质感。 */
    val SURFACE = Color.parseColor("#F7F8F5")
    /** 凹槽/占位/未选中轨道。 */
    val SUNKEN = Color.parseColor("#DDE1DB")
    val LINE = Color.parseColor("#CFD5CD")
    val INK = Color.parseColor("#2A2E2B")
    val INK_SOFT = Color.parseColor("#5A615B")
    val INK_FAINT = Color.parseColor("#8A918A")
    /** 强调色：深玉绿，唯一的彩色。 */
    val ACCENT = Color.parseColor("#4C7A6B")
    val ACCENT_DEEP = Color.parseColor("#33604F")
    val ACCENT_WASH = Color.parseColor("#DDE8E1")
    /** 需要提醒但不算错误（缺模板、未授权）。 */
    val WARN = Color.parseColor("#8A6A38")
    val DANGER = Color.parseColor("#8E574C")
    val ON_ACCENT = Color.parseColor("#F7FAF8")
    /** 按压涟漪：强调色的低透明度版本。 */
    val RIPPLE = Color.argb(38, 76, 122, 107)
    /** 实心按钮上的涟漪：白色微亮。 */
    val RIPPLE_ON_ACCENT = Color.argb(62, 255, 255, 255)

    /** 显示游戏截图的画布底：中性墨色，不压截图本身的颜色。 */
    val CANVAS = Color.parseColor("#22262A")

    // ---- 画在游戏截图之上的颜色 ----
    // 这些不能直接用 [ACCENT] 一类的界面色：底下是木色/石色棋盘，
    // 深绿会糊进去。同色相提亮 + 加高 alpha，保证在任意盘面上都看得清。

    /**
     * 定标网格线、悬浮层网格：正绿。
     *
     * 原来是青绿 (126,214,186) —— G 和 B 都高，在木色棋盘上偏「水色」，
     * 不够像网格线。改成 G 拉满、B 压低的正绿：与木色是补色，
     * 和红色角点也拉得开，一眼能分清「线」和「点」。
     */
    val GRID_ON_IMAGE = Color.argb(230, 62, 224, 96)
    /**
     * 定标角点：朱红。
     *
     * 原来是暖沙色 (232,176,96)，在木色/石色棋盘上几乎糊进去 —— 用户实测
     * 「沙色看不清」。红与青绿的网格线是补色、对比最强，棋盘上又不会出现
     * 大面积红，两个点一眼就能找到。
     */
    val HANDLE_ON_IMAGE = Color.argb(240, 228, 54, 46)
    /** 悬浮层着法箭头：同色相但更亮，压得住棋盘纹理。 */
    val ARROW_ON_IMAGE = Color.argb(230, 46, 139, 112)
    /** 箭头描边/序号徽标：更深的同色相，用来压边。 */
    val ARROW_EDGE = Color.parseColor("#1F6B54")
}

/**
 * 轻量控件工厂：项目刻意不依赖 AndroidX / Material，界面全部用
 * android.view 组合，所以把圆角、卡片、分段选择这些重复代码收在这里，
 * 各页面只描述结构。
 */
object Design {

    fun dp(context: Context, value: Float): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    fun rounded(
        context: Context,
        color: Int,
        radiusDp: Float,
        strokeColor: Int? = null,
        strokeDp: Float = 0f,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(context, radiusDp).toFloat()
        setColor(color)
        if (strokeColor != null) setStroke(dp(context, strokeDp).coerceAtLeast(1), strokeColor)
    }

    fun ripple(
        context: Context,
        radiusDp: Float,
        color: Int = Palette.RIPPLE,
        content: Drawable? = null,
    ): RippleDrawable {
        val mask = GradientDrawable().apply {
            cornerRadius = dp(context, radiusDp).toFloat()
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(color), content, mask)
    }

    private fun medium(context: Context) =
        Typeface.create("sans-serif-medium", Typeface.NORMAL)

    /** 一张分组卡片：白面 + 细边 + 20dp 圆角。 */
    fun card(context: Context): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(context, Palette.SURFACE, 20f, Palette.LINE, 1f)
        setPadding(dp(context, 18f), dp(context, 18f), dp(context, 18f), dp(context, 18f))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(context, 12f) }
    }

    /** 卡片内的小节标题（字号小、字距宽、浅色）。 */
    fun label(context: Context, text: String): TextView = TextView(context).apply {
        this.text = text
        textSize = 11f
        letterSpacing = 0.10f
        setTextColor(Palette.INK_FAINT)
        typeface = medium(context)
        setPadding(dp(context, 2f), 0, 0, dp(context, 4f))
    }

    fun title(context: Context, text: String, size: Float = 15f): TextView =
        TextView(context).apply {
            this.text = text
            textSize = size
            setTextColor(Palette.INK)
            typeface = medium(context)
            includeFontPadding = false
        }

    fun subtitle(context: Context, text: String): TextView = TextView(context).apply {
        this.text = text
        textSize = 12f
        setTextColor(Palette.INK_SOFT)
        setLineSpacing(dp(context, 3f).toFloat(), 1f)
    }

    fun divider(context: Context): View = View(context).apply {
        setBackgroundColor(Palette.LINE)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 1,
        ).apply {
            topMargin = dp(context, 14f)
            bottomMargin = dp(context, 14f)
        }
    }

    /** 主按钮：实心墨玉；次按钮：描边。都做成 48dp 高的大圆角块。 */
    fun button(context: Context, text: String, primary: Boolean = true): TextView {
        val radius = 14f
        return TextView(context).apply {
            this.text = text
            textSize = 15f
            gravity = Gravity.CENTER
            typeface = medium(context)
            setPadding(dp(context, 16f), dp(context, 13f), dp(context, 16f), dp(context, 13f))
            isClickable = true
            isFocusable = true
            if (primary) {
                setTextColor(Palette.ON_ACCENT)
                background = ripple(context, radius, Palette.RIPPLE_ON_ACCENT,
                    rounded(context, Palette.ACCENT, radius))
            } else {
                setTextColor(Palette.ACCENT_DEEP)
                background = ripple(context, radius, Palette.RIPPLE,
                    rounded(context, Palette.SURFACE, radius, Palette.LINE, 1.2f))
            }
        }
    }

    /** 小号胶囊按钮，用在工具条/页头。 */
    fun chip(context: Context, text: String, filled: Boolean = false): TextView {
        val radius = 999f
        return TextView(context).apply {
            this.text = text
            textSize = 13f
            gravity = Gravity.CENTER
            typeface = medium(context)
            setPadding(dp(context, 14f), dp(context, 8f), dp(context, 14f), dp(context, 8f))
            isClickable = true
            if (filled) {
                setTextColor(Palette.ON_ACCENT)
                background = ripple(context, radius, Palette.RIPPLE_ON_ACCENT,
                    rounded(context, Palette.ACCENT, radius))
            } else {
                setTextColor(Palette.INK)
                background = ripple(context, radius, Palette.RIPPLE,
                    rounded(context, Palette.SUNKEN, radius))
            }
        }
    }

    /**
     * 可点设置行：左标题（可带副标题），右侧状态值 + 箭头。
     * 用 foreground 涟漪，整行都能点。
     */
    class Row(context: Context) : LinearLayout(context) {
        /** 右侧状态值，页面在 [render] 里直接改它。 */
        val valueView = TextView(context).apply {
            textSize = 13f
            setTextColor(Palette.INK_SOFT)
            setPadding(Design.dp(context, 8f), 0, 0, 0)
        }

        init {
            // 标题列带 weight(1)，行本身必须是 MATCH_PARENT，
            // 否则放进竖向卡片时会收缩成只有右侧状态值那么宽。
            layoutParams = LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT,
            )
        }
    }

    fun row(
        context: Context,
        title: String,
        value: String? = null,
        subtitle: String? = null,
        onClick: (() -> Unit)? = null,
    ): Row {
        val row = Row(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 2f), dp(context, 12f), dp(context, 2f), dp(context, 12f))
            foreground = ripple(context, 10f)
        }
        val text = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(title(context, title))
            if (subtitle != null) {
                addView(subtitle(context, subtitle).apply {
                    setPadding(0, dp(context, 3f), dp(context, 8f), 0)
                })
            }
        }
        row.addView(text)
        row.valueView.text = value ?: ""
        row.addView(row.valueView)
        if (onClick != null) {
            row.addView(TextView(context).apply {
                this.text = "›"
                textSize = 18f
                setTextColor(Palette.INK_FAINT)
                setPadding(dp(context, 8f), 0, 0, 0)
            })
            row.isClickable = true
            row.setOnClickListener { onClick() }
        }
        return row
    }

    /** 开关行。返回行本身，用 [SwitchRow.bind] 更新状态。 */
    class SwitchRow(context: Context) : LinearLayout(context) {
        private val titleView = Design.title(context, "")
        private val subtitleView = Design.subtitle(context, "")
        val toggle = Switch(context).apply {
            showText = false
            // 滑块始终保持近白，只有轨道随选中变成浅青，避免整个开关糊成一块青。
            thumbTintList = ColorStateList(
                arrayOf(
                    intArrayOf(android.R.attr.state_checked),
                    intArrayOf(),
                ),
                intArrayOf(Color.WHITE, Palette.SURFACE),
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Palette.ACCENT, Palette.SUNKEN),
            )
            layoutParams = LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
            )
        }
        private var onChange: ((Boolean) -> Unit)? = null

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Design.dp(context, 2f), Design.dp(context, 8f), 0, Design.dp(context, 8f))
            // 同 Row：内部文字列带 weight(1)，必须占满可用宽度。
            layoutParams = LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT,
            )
            val texts = LinearLayout(context).apply {
                orientation = VERTICAL
                layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
                addView(titleView)
                addView(subtitleView.apply {
                    setPadding(0, Design.dp(context, 3f), Design.dp(context, 8f), 0)
                })
            }
            addView(texts)
            addView(toggle)
        }

        fun bind(
            title: String,
            subtitle: String?,
            checked: Boolean,
            listener: (Boolean) -> Unit,
        ) {
            titleView.text = title
            if (subtitle.isNullOrEmpty()) {
                subtitleView.visibility = View.GONE
            } else {
                subtitleView.visibility = View.VISIBLE
                subtitleView.text = subtitle
            }
            onChange = listener
            toggle.setOnCheckedChangeListener(null)
            toggle.isChecked = checked
            toggle.setOnCheckedChangeListener { _: CompoundButton, value: Boolean ->
                onChange?.invoke(value)
            }
        }
    }

    /**
     * 分段选择器：一个凹槽里排几个选项，选中项浮成白块。
     * 比一排按钮更清楚地表达「几选一」，也省掉按钮文案里的状态前缀。
     */
    class SegmentedControl(context: Context) : LinearLayout(context) {
        private var labels: List<String> = emptyList()
        private var selected = 0
        private var listener: ((Int) -> Unit)? = null

        init {
            orientation = HORIZONTAL
            background = Design.rounded(context, Palette.SUNKEN, 13f)
            setPadding(
                Design.dp(context, 4f), Design.dp(context, 4f),
                Design.dp(context, 4f), Design.dp(context, 4f),
            )
        }

        fun submit(
            labels: List<String>,
            selected: Int,
            onChange: ((Int) -> Unit)? = null,
        ) {
            this.labels = labels
            this.selected = selected.coerceIn(0, (labels.size - 1).coerceAtLeast(0))
            if (onChange != null) listener = onChange
            render()
        }

        private fun render() {
            removeAllViews()
            labels.forEachIndexed { index, label ->
                val active = index == selected
                val item = TextView(context).apply {
                    text = label
                    textSize = 13f
                    gravity = Gravity.CENTER
                    typeface = if (active) {
                        Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    } else {
                        Typeface.DEFAULT
                    }
                    setTextColor(if (active) Palette.ACCENT_DEEP else Palette.INK_SOFT)
                    setPadding(0, Design.dp(context, 9f), 0, Design.dp(context, 9f))
                    background = if (active) {
                        Design.rounded(context, Palette.SURFACE, 10f, Palette.LINE, 1f)
                    } else {
                        Design.ripple(context, 10f)
                    }
                    isClickable = true
                    setOnClickListener {
                        if (index != selected) {
                            selected = index
                            render()
                            listener?.invoke(index)
                        }
                    }
                }
                addView(item, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            }
        }
    }

    /**
     * edge-to-edge（targetSdk 35+ 强制）下给根视图补系统栏内边距。
     * 不能用 `android:fitsSystemWindows`：它会把整棵布局压扁。
     */
    fun padForSystemBars(
        view: View,
        left: Int = 0,
        top: Int = 0,
        right: Int = 0,
        bottom: Int = 0,
        padBottom: Boolean = true,
    ) {
        val baseBottom = bottom
        view.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                v.setPadding(
                    left + bars.left,
                    top + bars.top,
                    right + bars.right,
                    baseBottom + if (padBottom) bars.bottom else 0,
                )
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(
                    left + insets.systemWindowInsetLeft,
                    top + insets.systemWindowInsetTop,
                    right + insets.systemWindowInsetRight,
                    baseBottom + if (padBottom) insets.systemWindowInsetBottom else 0,
                )
            }
            insets
        }
    }

    /** 只把导航栏高度补到某个控件底部（用于贴底的操作条）。 */
    fun padBottomInset(view: View, extraDp: Float = 12f) {
        val base = dp(view.context, extraDp)
        val startLeft = view.paddingLeft
        val startTop = view.paddingTop
        val startRight = view.paddingRight
        view.setOnApplyWindowInsetsListener { v, insets ->
            val bottom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(WindowInsets.Type.systemBars()).bottom
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetBottom
            }
            v.setPadding(startLeft, startTop, startRight, base + bottom)
            insets
        }
    }
}
