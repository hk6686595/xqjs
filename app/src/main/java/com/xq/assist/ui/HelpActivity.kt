package com.xq.assist.ui

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 应用内使用说明查看页。
 *
 * 文档以 Markdown 原文打包在 assets/help/usage.md（由项目根《使用说明.md》复制）。
 * 这里用可滚动、可选择复制的 TextView 原样展示，不引入 WebView/Markdown 第三方库，
 * 与设置/定标等页面一致，全部用代码式 View 构建。
 */
class HelpActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Palette.BG)
        }
        root.addView(buildToolbar())

        val scroll = ScrollView(this).apply {
            isFillViewport = true
        }
        val body = TextView(this).apply {
            text = loadHelp()
            textSize = 13f
            setTextColor(Palette.INK)
            setLineSpacing(Design.dp(this@HelpActivity, 2f).toFloat(), 1.08f)
            setPadding(
                Design.dp(this@HelpActivity, 16f),
                Design.dp(this@HelpActivity, 6f),
                Design.dp(this@HelpActivity, 16f),
                Design.dp(this@HelpActivity, 28f),
            )
            setTextIsSelectable(true)
        }
        scroll.addView(
            body,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        root.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f,
            ),
        )

        setContentView(root)
        Design.padForSystemBars(root)
    }

    private fun buildToolbar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                Design.dp(this@HelpActivity, 8f),
                Design.dp(this@HelpActivity, 8f),
                Design.dp(this@HelpActivity, 16f),
                Design.dp(this@HelpActivity, 4f),
            )
        }
        bar.addView(Design.chip(this, "‹ 返回").apply {
            setOnClickListener { finish() }
        })
        bar.addView(Design.title(this, "使用说明", 18f).apply {
            setPadding(Design.dp(this@HelpActivity, 12f), 0, 0, 0)
        })
        return bar
    }

    private fun loadHelp(): String =
        try {
            assets.open(HELP_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (t: Throwable) {
            "帮助文档加载失败：${t.message}\n\n请确认安装包内存在 $HELP_ASSET。"
        }

    companion object {
        const val HELP_ASSET = "help/usage.md"
    }
}
