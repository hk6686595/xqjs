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
) {
    /** 天天象棋（腾讯）。现有 175 张模板都是从这里切出来的。 */
    TIAN_TIAN("tiantian", "天天象棋", "templates", "com.tencent.tmgp.chess"),

    /** JJ 象棋（竞技世界）。模板需从 JJ 实机截图另切一套。 */
    JJ_CHESS("jj", "JJ象棋", "templates_jj", "cn.jj.chess"),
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
