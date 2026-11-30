package com.xq.assist.capture

import android.graphics.Bitmap


/**
 * 支持识别的游戏来源。
 *
 * 每个游戏的棋子画法完全不同（字形、描边、棋子底色、立体感都不一样），
 * 模板集不能混用——所以按来源分成各自的 assets 目录，由用户在主界面选定。
 *
 * 模板必须从**该游戏的实机截图**切出来（`tools/make_templates.py`）：
 * APK 里的美术资源是 Unity 图集原图，未经过游戏内的缩放与描边，
 * 直接拿来当模板会和屏幕上的样子对不上。
 */
enum class GameSource(
    val key: String,
    val label: String,
    /** assets 下的模板目录。 */
    val templateDir: String,
    /**
     * 该游戏的已知应用包名（前缀匹配，可覆盖各渠道包）。
     *
     * 用于判断游戏是否在前台：不在前台就收起悬浮层，回到游戏再自动显示。
     *
     * 列表里放**实测确认过**的包名，不要凭猜测填：填错的表现是「切出游戏
     * 会收起，切回游戏却再也不显示」——因为切回来时包名不在列表里，仍被判
     * 成「不在游戏」继续收起。曾经把天天象棋写成 `com.tencent.tmgp.chess`，
     * 实际是 `com.tencent.qqgame.xq`，就是这么翻车的。
     *
     * 除了这里的清单，运行时还会用「成功识别出棋盘那一刻的前台包名」自动
     * 学习（见 OverlayService.confirmLearnedPackage），两条路互为兜底。
     */
    val packageNames: List<String>,
    /**
     * 判空门槛：取样框内「暗像素占比」低于此值即认为该交叉点没有棋子。
     *
     * 实测两套棋盘的底色差别很大，必须分开标定：
     * - 天天象棋：木色浅底，空格暗占比约 0.00–0.03，取 0.08 很稳；
     * - JJ 象棋：青灰石纹底更暗，空格暗占比 0.02–0.16（中位 0.05），
     *   而棋子最小 0.26。沿用 0.08 会把大片空格当成棋子（实测满盘
     *   读出 50 个棋子），这里取 0.17。
     */
    val emptyDarkRatioMax: Float,
    /**
     * 取样半径（相对格宽）。
     *
     * **必须和切模板时的取值一致**：NCC 对尺度极其敏感，实测同一颗棋子在
     * r=0.34/0.38 时模板相似度 0.70–0.76，换到 0.30/0.42 立刻掉到 0.33–0.41，
     * 于是正常的棋子被判成低置信、再被结构性修正丢掉。
     *
     * 天天象棋的模板一直是按 0.34 切的，所以那边保持 0.34；
     * JJ 的模板按 0.36 切，这里就必须也用 0.36。
     */
    val sampleRadius: Float,
    /**
     * 是否启用兵种分类 MLP。
     *
     * 现有模型是**用天天象棋截图训练**的，对 JJ 的繁体字形（俥/傌/砲/帥/將）
     * 不适应：实测会把「兵」拉成「车」「相」，反而拖低准确率。JJ 这边先用
     * 纯模板 NCC + 笔画 OCR，实测满盘 32 子可以全对。
     *
     * 将来用 JJ 的截图重训模型后，把这里改成 true 即可。
     */
    val usePieceNet: Boolean,
    /**
     * 判空时是否额外要求「木质圆盘」面积达标。
     *
     * JJ 棋盘的楚河汉界、「JJ象棋」水印、坐标数字在取样框里有足够的暗像素，
     * 单靠暗占比会被判成「有子」，再被模板读成车/马/炮（置信度只有 20% 的
     * 兜底值）。这些幽灵子会占用该兵种的配额，把真实棋子挤成「多余的马/
     * 车已丢弃」，进而让整盘被判定为「识别不可靠」而拒绝出招——实测
     * 5.jpg / 7.jpg / 3.jpg 都是这个原因。
     *
     * 实测木盘面积占比：真实棋子 n=216 最小 0.504、中位 0.653；
     * JJ 空格与棋盘文字 95% 分位 0.000、max 0.576（一个离群）。取 0.35。
     *
     * 天天象棋必须关闭：它的空格是浅木色底，实测木盘占比高达 1.00。
     */
    val requireWarmDisk: Boolean,
    /** 启用 [requireWarmDisk] 时，木盘面积占比低于此值即判为空格。 */
    val minDiskRatio: Float,
) {
    /** 天天象棋（腾讯）。现有 175 张模板都是从这里切出来的。 */
    TIAN_TIAN(
        key = "tiantian",
        label = "天天象棋",
        templateDir = "templates",
        // com.tencent.qqgame.xq 是实测确认的包名（2026-11 真机）；
        // 另一个是常见的腾讯手游包名前缀，留着做兜底。
        packageNames = listOf("com.tencent.qqgame.xq", "com.tencent.tmgp.chess"),
        emptyDarkRatioMax = 0.08f,
        sampleRadius = 0.34f,
        usePieceNet = true,
        requireWarmDisk = false,
        minDiskRatio = 0f,
    ),

    /**
     * JJ 象棋（竞技世界）。模板需从 JJ 实机截图另切一套。
     *
     * 阈值 0.17：实测满盘 90 格中有子最小 0.261、空格最大 0.156，
     * 取两者中点可零错分。
     */
    JJ_CHESS(
        key = "jj",
        label = "JJ象棋",
        templateDir = "templates_jj",
        // cn.jj.chess 是主包（前缀匹配可覆盖各渠道包）；
        // nearme.gamecenter 是 OPPO 商店包，实测确认过。
        packageNames = listOf("cn.jj.chess"),
        emptyDarkRatioMax = 0.17f,
        sampleRadius = 0.36f,
        usePieceNet = false,
        requireWarmDisk = true,
        minDiskRatio = 0.35f,
    ),
    ;

    companion object {
        fun fromKey(key: String?): GameSource =
            entries.firstOrNull { it.key == key } ?: TIAN_TIAN

        /** 主界面按钮的循环顺序。 */
        fun cycle(current: GameSource): GameSource {
            val list = entries
            return list[(list.indexOf(current) + 1) % list.size]
        }
    }

    /**
     * [pkg] 是否是本游戏（含各渠道包、应用分身）。
     *
     * 匹配规则：
     * - 相等或「前缀 + 点」：`cn.jj.chess` 命中 `cn.jj.chess.nearme.gamecenter`，
     *   但不会误命中 `cn.jj.chesshelper`。
     * - 冒号后缀：应用分身/双开的前台包名会带 `:sandbox`、`:xxx` 这类进程后缀
     *   （如 `com.tencent.qqgame.xq:sandbox`），先切掉冒号后面的部分再比。
     */
    fun matchesPackage(pkg: String?): Boolean {
        if (pkg.isNullOrEmpty()) return false
        val base = pkg.substringBefore(':')
        return packageNames.any { base == it || base.startsWith("$it.") }
    }

    /** 按本来源的参数识别整盘。
     *
     * 所有识别入口都必须走这里：判空门槛、取样半径、是否用 MLP、木盘判据
     * 是四个强耦合的参数，散在各处调用很容易漏传，漏一个就会让精修选出的
     * 网格与实际识别对不上。
     */
    fun recognize(
        bitmap: android.graphics.Bitmap,
        calibration: Calibration,
        templates: TemplateSet,
        playerSide: Int = Recognizer.SIDE_AUTO,
        forcedSide: Int = Recognizer.SIDE_AUTO,
        checkScene: Boolean = true,
        /** 增量识别：上一帧结果；null 表示整盘识别。 */
        prior: Recognition? = null,
    ): Recognition = Recognizer.recognize(
        bitmap, calibration, templates, playerSide, forcedSide,
        checkScene = checkScene,
        emptyDarkRatioMax = emptyDarkRatioMax,
        sampleRadius = sampleRadius,
        usePieceNet = usePieceNet,
        minDiskRatio = if (requireWarmDisk) minDiskRatio else 0f,
        prior = prior,
    )

    /** 按本来源的取样半径做轻量帧探测（实时标注用，不做兵种分类）。 */
    fun probeFrame(
        bitmap: android.graphics.Bitmap,
        calibration: Calibration,
    ): Recognizer.FrameProbe = Recognizer.probeFrame(bitmap, calibration, sampleRadius)

    /** 某个探测格是否算「有棋子」。与识别主路径的判空规则一致。 */
    fun probeOccupied(cell: Recognizer.CellProbe?): Boolean {
        if (cell == null) return false
        // pieceDarkRatio 排除了右下角标注象限，整体暗占比约比整格低 1/4。
        // 天天象棋仍用原门槛（空格 ≤0.03，余量充足，避免把楚河汉界/坐标数字
        // 误判成有子）；JJ 有木盘判据兜底，可以下调门槛，避免棋子擦边被判成空格。
        val darkThreshold = if (requireWarmDisk) {
            emptyDarkRatioMax * 0.6f
        } else {
            emptyDarkRatioMax
        }
        if (cell.pieceDarkRatio < darkThreshold) return false
        return !requireWarmDisk || cell.diskRatio >= minDiskRatio
    }

    /** 按本来源的规则判断某个交叉点是否为空。 */
    fun isCellEmpty(
        bitmap: android.graphics.Bitmap,
        cx: Float,
        cy: Float,
        radius: Float,
    ): Boolean = Recognizer.isCellEmpty(
        bitmap, cx, cy, radius,
        emptyDarkRatioMax = emptyDarkRatioMax,
        minDiskRatio = if (requireWarmDisk) minDiskRatio else 0f,
    )
}
