package com.xq.assist.capture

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
    /** 该游戏对应的应用包名（用于提示与自动探测；仅作参考，不强制）。 */
    val packageName: String,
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
) {
    /** 天天象棋（腾讯）。现有 175 张模板都是从这里切出来的。 */
    TIAN_TIAN(
        key = "tiantian",
        label = "天天象棋",
        templateDir = "templates",
        packageName = "com.tencent.tmgp.chess",
        emptyDarkRatioMax = 0.08f,
        sampleRadius = 0.34f,
        usePieceNet = true,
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
        packageName = "cn.jj.chess",
        emptyDarkRatioMax = 0.17f,
        sampleRadius = 0.36f,
        usePieceNet = false,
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
}
