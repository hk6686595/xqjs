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
     * 实时跟随的「占位对比」全靠它：空格 0.00–0.03、棋子 ≥0.2，
     * 阈值取 0.08 有充足余量，不会被棋盘纹理误触发。
     */
    val emptyDarkRatioMax: Float,
    /** 取样半径（相对格宽），与整盘识别保持一致。 */
    val sampleRadius: Float,
    /**
     * 是否启用兵种分类 MLP。
     *
     * 现有模型是**用天天象棋截图训练**的，对 JJ 的繁体字形（俥/傌/砲/帥/將）
     * 不适应：实测会把「兵」拉成「车」「相」，反而拖低准确率。JJ 这边先用
     * 纯模板 NCC + 笔画 OCR，实测满盘 32 子可以全对。
     */
    val usePieceNet: Boolean,
    /** 判空时是否额外要求「木质圆盘」面积达标（JJ 用来挡棋盘文字）。 */
    val requireWarmDisk: Boolean,
    /** 启用 [requireWarmDisk] 时，木盘面积占比低于此值即判为空格。 */
    val minDiskRatio: Float,
    /**
     * 这个游戏最多保留几份定标。
     *
     * 同一个游戏里不同页面的棋盘位置并不一致，必须能各存一份：
     * - 天天象棋：对局页、测评（人机/闯关）、残局页三类，取 3 份。再多也
     *   只是同一页面反复微调留下的近似重复，识别时白白多跑几轮；
     * - JJ：页面差异少，留 3 份足够。
     *
     * 上限按游戏分开，是因为「页面种类」本来就是游戏自身的属性，写成全局
     * 常量会让其中一个游戏要么不够用、要么攒一堆用不上的候选。
     */
    val maxCalibrations: Int,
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
        // 对局 / 测评 / 残局 三类页面的棋盘位置不同，各一份。
        maxCalibrations = 3,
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
        maxCalibrations = 3,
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

    /**
     * 按本来源的取样半径做轻量帧探测（实时跟随用，不做兵种分类）。
     *
     * 木盘占比只在 [requireWarmDisk] 的来源（JJ）计算：这条判据是 JJ 判空的
     * 一半，而天天象棋根本不用它，白算会让 100ms 一轮的跟随多一次内层循环。
     */
    fun probeFrame(
        bitmap: Bitmap,
        calibration: Calibration,
    ): PixelProbe.FrameProbe =
        PixelProbe.probeFrame(bitmap, calibration, sampleRadius, computeDisk = requireWarmDisk)

    /**
     * 某个探测格是否算「有棋子」。与整盘识别的判空规则一致。
     *
     * 用 [PixelProbe.CellProbe.pieceDarkRatio]（已排除右下角标注象限），
     * 否则悬浮层的「棋名 + 置信度」会把刚走掉的格子撑成「有子」。
     */
    fun probeOccupied(cell: PixelProbe.CellProbe?): Boolean {
        if (cell == null) return false
        // pieceDarkRatio 排除了右下角标注象限，整体暗占比约比整格低 1/4。
        // 天天象棋仍用原门槛（空格 ≤0.03，余量充足）；JJ 有木盘判据兜底，
        // 可以下调门槛，避免棋子擦边被判成空格。
        val darkThreshold = if (requireWarmDisk) {
            emptyDarkRatioMax * 0.6f
        } else {
            emptyDarkRatioMax
        }
        if (cell.pieceDarkRatio < darkThreshold) return false
        return !requireWarmDisk || cell.diskRatio >= minDiskRatio
    }

    /**
     * 按本来源的参数识别整盘。
     *
     * 所有识别入口都必须走这里：判空门槛、取样半径、是否用 MLP、木盘判据
     * 是四个强耦合的参数，散在各处调用很容易漏传，漏一个就会让精修选出的
     * 网格与实际识别对不上。
     */
    fun recognize(
        bitmap: Bitmap,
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

    /** 按本来源的规则判断某个交叉点是否为空。 */
    fun isCellEmpty(
        bitmap: Bitmap,
        cx: Float,
        cy: Float,
        radius: Float,
    ): Boolean = Recognizer.isCellEmpty(
        bitmap, cx, cy, radius,
        emptyDarkRatioMax = emptyDarkRatioMax,
        minDiskRatio = if (requireWarmDisk) minDiskRatio else 0f,
    )
}
