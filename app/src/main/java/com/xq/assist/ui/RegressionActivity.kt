package com.xq.assist.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.xq.assist.capture.Calibration
import com.xq.assist.capture.CalibrationRefiner
import com.xq.assist.capture.GameSource
import com.xq.assist.capture.Recognizer
import com.xq.assist.capture.TemplateSet
import com.xq.assist.core.Pieces

/**
 * 识别回归自测：用 PC 版那 8 张实机截图逐格对拍。
 *
 * 截图放在 `src/debug/assets/shots/`，release 包不含；只用于开发期验证
 * Kotlin 识别器与 Python 版结果一致（参数一个都不能改）。
 */
class RegressionActivity : Activity() {

    private data class Case(
        val file: String,
        val tlX: Float, val tlY: Float, val brX: Float, val brY: Float,
        val labels: String,
    )

    private companion object {
        /**
         * JJ 象棋用例。四角是实测的棋盘网格边界（左,上,右,下）像素坐标，
         * 来自最小二乘拟合（见 tools 说明）。图1 是黑方视角，识别器会自动翻转。
         */
        val JJ_CASES = listOf(
            // 满盘对局（红在下）
            Case(
                "2.jpg", 70.22f, 665.24f, 1007.4f, 1685.2f,
                "0,0=br;1,0=bh;2,0=be;3,0=ba;4,0=bk;5,0=ba;6,0=be;7,0=bh;8,0=br;" +
                    "1,2=bc;7,2=bc;0,3=bp;2,3=bp;4,3=bp;6,3=bp;8,3=bp;" +
                    "0,6=rp;2,6=rp;4,6=rp;6,6=rp;8,6=rp;1,7=rc;7,7=rc;" +
                    "0,9=rr;1,9=rh;2,9=re;3,9=ra;4,9=rk;5,9=ra;6,9=re;7,9=rh;8,9=rr",
            ),
            // 满盘对局（黑方视角：屏幕上是红在上，标注写翻转后的标准方向）
            Case(
                "1.jpg", 70.11f, 665.04f, 1007.4f, 1684.6f,
                "0,0=br;1,0=bh;2,0=be;3,0=ba;4,0=bk;5,0=ba;6,0=be;7,0=bh;8,0=br;" +
                    "1,2=bc;7,2=bc;0,3=bp;2,3=bp;4,3=bp;6,3=bp;8,3=bp;" +
                    "0,6=rp;2,6=rp;4,6=rp;6,6=rp;8,6=rp;1,7=rc;7,7=rc;" +
                    "0,9=rr;1,9=rh;2,9=re;3,9=ra;4,9=rk;5,9=ra;6,9=re;7,9=rh;8,9=rr",
            ),
            // 中局
            Case(
                "3.jpg", 70.0f, 665.0f, 1006.8f, 1684.7f,
                "2,0=be;3,0=ba;5,0=ba;6,0=be;7,0=br;4,1=bk;" +
                    "2,2=bh;4,2=bc;6,2=bh;7,2=bc;" +
                    "0,3=bp;2,3=bp;4,3=bp;6,3=bp;8,3=bp;6,5=rp;" +
                    "0,6=rp;1,6=rc;4,6=rp;8,6=rp;" +
                    "0,7=rc;2,7=rh;4,7=re;6,7=rh;" +
                    "2,9=rr;3,9=ra;4,9=rk;5,9=ra;6,9=re;8,9=rr",
            ),
            // 第 1 关（关卡页，棋子明显更小——当前模板会失配，作为已知限制）
            Case(
                "4.jpg", 91.5f, 696.65f, 973.0f, 1681.2f,
                "3,1=bk;3,3=bc;6,2=br;8,2=rc;6,4=rh;6,5=be;" +
                    "2,8=br;4,8=bp;6,8=bp;5,9=rk",
            ),
            // 满盘（红在上，即玩家执黑视角）。这两张用来钉住「木盘判据
            // 不会误伤真实棋子」：满盘 32 子必须一个不少。
            Case(
                "6.jpg", 70.22f, 665.24f, 1007.4f, 1685.2f,
                "0,0=rr;1,0=rh;2,0=re;3,0=ra;4,0=rk;5,0=ra;6,0=re;7,0=rh;8,0=rr;" +
                    "1,2=rc;7,2=rc;0,3=rp;2,3=rp;4,3=rp;6,3=rp;8,3=rp;" +
                    "0,6=bp;2,6=bp;4,6=bp;6,6=bp;8,6=bp;1,7=bc;7,7=bc;" +
                    "0,9=br;1,9=bh;2,9=be;3,9=ba;4,9=bk;5,9=ba;6,9=be;7,9=bh;8,9=br",
            ),
            // 满盘（黑在上）
            Case(
                "8.jpg", 70.22f, 665.24f, 1007.4f, 1685.2f,
                "0,0=br;1,0=bh;2,0=be;3,0=ba;4,0=bk;5,0=ba;6,0=be;7,0=bh;8,0=br;" +
                    "1,2=bc;7,2=bc;0,3=bp;2,3=bp;4,3=bp;6,3=bp;8,3=bp;" +
                    "0,6=rp;2,6=rp;4,6=rp;6,6=rp;8,6=rp;1,7=rc;7,7=rc;" +
                    "0,9=rr;1,9=rh;2,9=re;3,9=ra;4,9=rk;5,9=ra;6,9=re;7,9=rh;8,9=rr",
            ),
            // 中局（红在上）。这两张的棋盘外沿有「楚河/汉界/坐标数字」，
            // 正是之前被误判成车马炮、把真实棋子挤成「多余X已丢弃」的原因；
            // 木盘判据上线后必须做到零「多余」告警。
            Case(
                "5.jpg", 70.22f, 665.24f, 1007.4f, 1685.2f,
                "1,0=rr;2,0=re;3,0=ra;4,0=rk;5,0=ra;6,0=re;8,1=rr;" +
                    "2,2=rh;4,2=rc;8,2=rh;0,3=rp;4,3=rp;8,3=rp;" +
                    "2,4=rp;6,4=rp;5,5=bh;" +
                    "0,6=bp;2,6=rc;4,6=bp;8,6=bp;" +
                    "1,7=bc;2,7=bh;6,7=bc;" +
                    "1,9=br;2,9=be;3,9=ba;4,9=bk;5,9=ba;6,9=be;7,9=br",
            ),
            Case(
                "7.jpg", 70.22f, 665.24f, 1007.4f, 1685.2f,
                "1,0=rr;2,0=re;3,0=ra;5,0=ra;8,0=rr;" +
                    "1,1=bc;4,1=rk;" +
                    "2,2=rh;4,2=rc;6,2=bc;8,2=rh;" +
                    "0,3=rp;4,3=rp;8,3=rp;2,4=rp;6,4=rp;5,5=bh;" +
                    "0,6=bp;2,6=rc;4,6=bp;8,6=bp;2,7=bh;" +
                    "1,9=br;2,9=be;3,9=ba;4,9=bk;5,9=ba;6,9=be;7,9=br",
            ),
        )

        val CASES = listOf(
            Case(
                "level27.png", 67f, 319f, 832f, 1178f,
                "4,0=bk;6,0=bh;7,0=bh;4,1=ba;4,2=be;5,2=ba;6,3=rh;4,5=rc;3,9=rk",
            ),
            Case(
                "daily.png", 68f, 349f, 832f, 1207f,
                "3,0=ba;4,0=bk;7,0=br;3,2=ba;0,3=bp;8,3=bp;3,4=br;5,3=rr;6,4=bp;" +
                    "2,5=rp;4,5=rc;4,6=rp;6,6=bc;4,7=re;6,7=rh;8,6=rp;4,8=ra;" +
                    "1,9=rr;2,9=re;3,9=ra;5,9=rk",
            ),
            Case(
                "opening.png", 67f, 330f, 831f, 1190f,
                "0,0=br;1,0=bh;2,0=be;3,0=ba;4,0=bk;5,0=ba;6,0=be;7,0=bh;8,0=br;" +
                    "1,2=bc;7,2=bc;0,3=bp;2,3=bp;4,3=bp;6,3=bp;8,3=bp;" +
                    "0,6=rp;2,6=rp;4,6=rp;6,6=rp;8,6=rp;1,7=rc;7,7=rc;" +
                    "0,9=rr;1,9=rh;2,9=re;3,9=ra;4,9=rk;5,9=ra;6,9=re;7,9=rh;8,9=rr",
            ),
            Case(
                "match.png", 81.8f, 382.2f, 852.1f, 1255.8f,
                "0,0=br;1,0=bh;2,0=be;3,0=ba;4,0=bk;5,0=ba;6,0=be;7,0=bh;8,0=br;" +
                    "1,2=bc;7,2=bc;0,3=bp;2,3=bp;4,3=bp;6,3=bp;8,3=bp;" +
                    "0,6=rp;2,6=rp;4,6=rp;6,6=rp;8,6=rp;1,7=rc;7,7=rc;4,8=ra;" +
                    "0,9=rr;1,9=rh;2,9=re;4,9=rk;5,9=ra;6,9=re;7,9=rh;8,9=rr",
            ),
            Case(
                "level28.png", 66.4f, 319.6f, 834.4f, 1187.8f,
                "0,0=rc;5,0=ba;5,1=rp;4,2=bk;5,2=ba;3,9=rk",
            ),
            Case(
                "level29.png", 66.4f, 319.9f, 834.4f, 1182.9f,
                "3,0=ba;4,0=bk;2,1=rh;3,1=rh;4,1=ba;4,2=be;2,4=br;6,5=re;" +
                    "4,8=bp;5,9=rk;6,9=re",
            ),
            Case(
                "opening_big.png", 66.9f, 364.0f, 833.1f, 1227.4f,
                "0,0=br;1,0=bh;2,0=be;3,0=ba;4,0=bk;5,0=ba;6,0=be;7,0=bh;8,0=br;" +
                    "1,2=bc;7,2=bc;0,3=bp;2,3=bp;4,3=bp;6,3=bp;8,3=bp;" +
                    "0,6=rp;2,6=rp;4,6=rp;6,6=rp;8,6=rp;1,7=rc;7,7=rc;" +
                    "0,9=rr;1,9=rh;2,9=re;3,9=ra;4,9=rk;5,9=ra;6,9=re;7,9=rh;8,9=rr",
            ),
            Case(
                "start_black.png", 81.8f, 382.2f, 852.1f, 1255.8f,
                "0,0=br;1,0=bh;2,0=be;3,0=ba;4,0=bk;5,0=ba;6,0=be;8,0=br;" +
                    "1,2=bc;6,2=bh;7,2=bc;0,3=bp;2,3=bp;4,3=bp;6,3=bp;8,3=bp;" +
                    "0,6=rp;2,6=rp;4,6=rp;6,6=rp;8,6=rp;2,7=rh;4,7=rc;7,7=rc;" +
                    "0,9=rr;2,9=re;3,9=ra;4,9=rk;5,9=ra;6,9=re;7,9=rh;8,9=rr",
            ),
        )
    }

    private lateinit var output: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        output = TextView(this).apply {
            text = "正在加载模板并跑回归…"
            textSize = 12f
            setTextColor(Palette.INK)
            setTextIsSelectable(true)
            gravity = Gravity.START
            setLineSpacing(Design.dp(this@RegressionActivity, 2f).toFloat(), 1f)
            typeface = android.graphics.Typeface.MONOSPACE
        }
        val card = Design.card(this).apply {
            addView(output)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Design.dp(this@RegressionActivity, 16f), 0,
                Design.dp(this@RegressionActivity, 16f), Design.dp(this@RegressionActivity, 24f))
            addView(card)
        }
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Design.dp(this@RegressionActivity, 8f),
                Design.dp(this@RegressionActivity, 8f),
                Design.dp(this@RegressionActivity, 16f),
                Design.dp(this@RegressionActivity, 4f))
            addView(Design.chip(this@RegressionActivity, "‹ 返回").apply {
                setOnClickListener { finish() }
            })
            addView(Design.title(this@RegressionActivity, "识别自测", 18f).apply {
                setPadding(Design.dp(this@RegressionActivity, 12f), 0, 0, 0)
            })
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Palette.BG)
            addView(toolbar)
            addView(ScrollView(this@RegressionActivity).apply {
                isFillViewport = true
                addView(content)
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
            ))
        }
        Design.padForSystemBars(root)
        setContentView(root)

        Thread {
            val text = runAll()
            runOnUiThread { output.text = text }
        }.start()
    }

    private fun parseLabels(text: String): Map<Pair<Int, Int>, Int> {
        val out = LinkedHashMap<Pair<Int, Int>, Int>()
        for (chunk in text.split(";")) {
            if (chunk.isBlank()) continue
            val (coord, name) = chunk.split("=", limit = 2)
            val (x, y) = coord.split(",")
            out[x.toInt() to y.toInt()] = Pieces.pieceFromCode(name.trim())
        }
        return out
    }

    /**
     * JJ 象棋回归：用 4 张实机截图逐格对拍。
     *
     * 每张图的棋盘几何不同（关卡页棋子更小），所以这里直接给出各自实测的
     * 四角像素坐标，而不是复用同一个定标。
     *
     * 已知：对局页（2/1/3）逐格全对；第 1 关那种关卡页盘子更小，
     * 按对局页切的模板会整盘失配（下面会如实显示 FAIL）。
     */
    private fun appendJjSection(sb: StringBuilder) {
        val jjTemplates = TemplateSet.load(assets, GameSource.JJ_CHESS)
        if (jjTemplates.pieceCount == 0) {
            sb.append("\n【JJ 象棋】缺少模板（assets/templates_jj）\n")
            return
        }
        sb.append(
            "\n【JJ 象棋】模板 ${jjTemplates.pieceCount} 类 / " +
                "${jjTemplates.sampleCount} 张，NN=关闭（模型只用天天象棋训练过）\n",
        )

        var passed = 0
        for (case in JJ_CASES) {
            val bmp = try {
                assets.open("shots_jj/${case.file}").use { BitmapFactory.decodeStream(it) }
            } catch (t: Throwable) {
                null
            }
            if (bmp == null) {
                sb.append("SKIP ${case.file}（缺少截图）\n")
                continue
            }
            val cal = Calibration.fromCorners(
                bmp.width, bmp.height, case.tlX, case.tlY, case.brX, case.brY,
            )
            val result = GameSource.JJ_CHESS.recognize(
                bmp, cal, jjTemplates,
            )
            val expected = parseLabels(case.labels)
            val actual = result.cells
                .filter { it.piece != Pieces.EMPTY }
                .associate { c -> (c.x to c.y) to c.piece }
            val missing = expected.filterKeys { it !in actual }
            val wrong = expected.filter { (k, v) -> actual[k] != null && actual[k] != v }
            val extra = actual.filterKeys { it !in expected }
            val ok = missing.isEmpty() && wrong.isEmpty() && extra.isEmpty()
            if (ok) passed++

            sb.append("${if (ok) "PASS" else "FAIL"} ${case.file}  ")
            sb.append("子=${actual.size} 翻转=${result.flipped}\n")
            if (missing.isNotEmpty()) {
                sb.append("  漏检: ")
                sb.append(
                    missing.entries.take(5).joinToString {
                        "(${it.key.first},${it.key.second})=${Pieces.code(it.value)}"
                    },
                )
                sb.append('\n')
            }
            if (wrong.isNotEmpty()) {
                sb.append("  错判: ")
                sb.append(
                    wrong.entries.take(5).joinToString {
                        "(${it.key.first},${it.key.second}) 期望=${Pieces.code(it.value)}" +
                            " 实际=${Pieces.code(actual[it.key] ?: 0)}"
                    },
                )
                sb.append('\n')
            }
            if (extra.isNotEmpty()) {
                sb.append("  多检: ")
                sb.append(
                    extra.entries.take(5).joinToString {
                        "(${it.key.first},${it.key.second})=${Pieces.code(it.value)}"
                    },
                )
                sb.append('\n')
            }
            bmp.recycle()
        }
        sb.append("JJ 通过 $passed/${JJ_CASES.size}\n")
    }

    private fun runAll(): String {
        val sb = StringBuilder()
        val tplStart = System.nanoTime()
        // 自测永远针对天天象棋那套模板（回归截图就是它），
        // 与主界面当前选的「识别目标」无关。
        val templates = TemplateSet.load(assets, GameSource.TIAN_TIAN)
        val tplMs = (System.nanoTime() - tplStart) / 1_000_000
        sb.append(
            "模板 ${templates.pieceCount} 类 / ${templates.sampleCount} 张，" +
                "NN=${if (templates.hasNet) "启用" else "未启用（回退模板）"}，" +
                "加载 ${tplMs}ms\n",
        )
        val (netHit, netTotal) = templates.netSelfTest()
        if (netTotal > 0) {
            sb.append(
                "NN 模板自检：$netHit/$netTotal" +
                    "（通常 >90%；接近 1/7 说明模型转换有误）\n",
            )
        }
        sb.append('\n')

        var passed = 0
        for (case in CASES) {
            val bmp = try {
                assets.open("shots/${case.file}").use { BitmapFactory.decodeStream(it) }
            } catch (t: Throwable) {
                null
            }
            if (bmp == null) {
                sb.append("SKIP ${case.file}（缺少截图，release 包不含）\n")
                continue
            }

            val cal = Calibration.fromCorners(
                bmp.width, bmp.height, case.tlX, case.tlY, case.brX, case.brY,
            )
            val started = System.nanoTime()
            val result = Recognizer.recognize(bmp, cal, templates)
            val ms = (System.nanoTime() - started) / 1_000_000

            val expected = parseLabels(case.labels)
            val actual = result.cells
                .filter { it.piece != Pieces.EMPTY }
                .associate { c -> (c.x to c.y) to c.piece }

            val missing = expected.filterKeys { it !in actual }
            val wrong = expected.filter { (k, v) -> actual[k] != null && actual[k] != v }
            val extra = actual.filterKeys { it !in expected }
            val ok = missing.isEmpty() && wrong.isEmpty() && extra.isEmpty()
            if (ok) passed++

            sb.append("${if (ok) "PASS" else "FAIL"} ${case.file}  ${ms}ms  ")
            sb.append(
                "子=${actual.size} 翻转=${result.flipped} " +
                    "对齐=${String.format("%.3f", result.alignmentMean())} " +
                    "轮走=${if (result.sideToMove == Pieces.RED) "红" else "黑"}\n",
            )
            if (!ok) {
                if (missing.isNotEmpty()) {
                    sb.append("  漏检: ")
                    sb.append(missing.entries.joinToString { "(${it.key.first},${it.key.second})=${Pieces.code(it.value)}" })
                    sb.append('\n')
                }
                if (wrong.isNotEmpty()) {
                    sb.append("  错判: ")
                    sb.append(wrong.entries.joinToString {
                        "(${it.key.first},${it.key.second}) 期望=${Pieces.code(it.value)} 实际=${Pieces.code(actual[it.key] ?: 0)}"
                    })
                    sb.append('\n')
                }
                if (extra.isNotEmpty()) {
                    sb.append("  多检: ")
                    sb.append(extra.entries.joinToString { "(${it.key.first},${it.key.second})=${Pieces.code(it.value)}" })
                    sb.append('\n')
                }
            }
            if (result.issues.isNotEmpty()) {
                sb.append("  issues: ${result.issues.joinToString("；")}\n")
            }
            bmp.recycle()
        }
        sb.append("\n通过 $passed/${CASES.size}\n")

        appendJjSection(sb)

        // 定标精修回归：把开局页定标故意偏 (12,8)px，看能否收敛回真值
        val refineShot = try {
            assets.open("shots/opening.png").use { BitmapFactory.decodeStream(it) }
        } catch (t: Throwable) {
            null
        }
        if (refineShot != null) {
            val w = refineShot.width
            val h = refineShot.height
            val truth = Calibration.fromCorners(w, h, 67f, 330f, 831f, 1190f)
            val offset = Calibration(
                truth.left + 12f / w,
                truth.right + 12f / w,
                truth.top + 8f / h,
                truth.bottom + 8f / h,
                imageWidth = w,
                imageHeight = h,
            )
            val started = System.nanoTime()
            val refined = CalibrationRefiner.refine(refineShot, offset, templates)
            val ms = (System.nanoTime() - started) / 1_000_000

            val expected = floatArrayOf(
                truth.left * w, truth.top * h, truth.right * w, truth.bottom * h,
            )
            val actual = floatArrayOf(
                refined.calibration.left * w,
                refined.calibration.top * h,
                refined.calibration.right * w,
                refined.calibration.bottom * h,
            )
            val maxDiff = (0 until 4).maxOf { kotlin.math.abs(actual[it] - expected[it]) }
            val check = Recognizer.recognize(refineShot, refined.calibration, templates)

            sb.append("\n精修回归（开局页偏 12,8px）\n")
            sb.append("  用时 ${ms}ms，与真值最大偏差 ${String.format("%.1f", maxDiff)}px\n")
            sb.append("  结果：${refined.reason ?: "已对齐"}；识别 ${check.occupied().size} 子\n")
            if (check.issues.isNotEmpty()) {
                sb.append("  issues：${check.issues.joinToString("；")}\n")
            }
            refineShot.recycle()
        }

        return sb.toString()
    }
}
