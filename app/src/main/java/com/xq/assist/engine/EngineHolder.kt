package com.xq.assist.engine

import android.content.Context
import java.io.File

/**
 * 引擎单例：按用户选中的引擎返回对应实现，并复用实例。
 *
 * - 皮卡鱼 / 佳佳：避免每次分析都重新起进程；
 * - 象眼：JNI 全局状态本来就只有一份，进程内天然复用。
 *
 * 切换引擎或线程/Hash 变化时自动重建。
 */
object EngineHolder {

    private data class Config(
        val kind: EngineKind,
        val threads: Int,
        val hashMb: Int,
    )

    /**
     * 引擎实例与它对应的配置，**必须成对出现**。
     *
     * 早先这里是两个独立的 @Volatile 字段（engine / config），无锁快路径
     * 会读到撕裂的组合：拿旧 engine 配新 config 判定「配置没变」，于是把
     * 一个正在被销毁的实例返回给调用方。实测后果是同一时刻起了 5–7 个
     * pikafish/newgg 进程，输出流互相串，表现为「引擎进程已退出，
     * 但过一会儿又能用」。
     *
     * 合成一个不可变对象后，读到的一定是某个时刻的完整配对。
     */
    private data class Held(val engine: AnalysisEngine, val config: Config)

    @Volatile
    private var held: Held? = null

    /** 当前生效的引擎；未创建时返回 null。 */
    val current: AnalysisEngine? get() = held?.engine

    fun get(
        context: Context,
        settings: AnalysisSettings = SettingsStore.load(context),
    ): AnalysisEngine {
        val desired = Config(
            kind = settings.engineKind,
            threads = settings.effectiveThreads(),
            hashMb = settings.hashMb,
        )

        // 快路径：一次读到一个完整配对，不会撕裂。
        held?.let { if (it.config == desired) return it.engine }

        synchronized(this) {
            held?.let { if (it.config == desired) return it.engine }
            // 先把旧配对接管下来（并立刻让 held 为空），再在锁外关闭它：
            // close() 可能要等进程退出，不该在持锁期间做。
            val stale = held
            held = null

            val created = create(context.applicationContext, desired)
            held = Held(created, desired)

            // 旧实例在锁外销毁。上面的 held=null 已经保证并发 get() 不会
            // 再拿到它，这里晚一点关不会影响别人。
            if (stale != null) runCatching { stale.engine.close() }
            return created
        }
    }

    private fun create(app: Context, desired: Config): AnalysisEngine {
        val kind = desired.kind
        // JNI 引擎没有二进制文件；UCI 引擎必须能在 nativeLibraryDir 找到。
        if (kind.binaryName == null) return EleeyeAdapter()

        val binary = File(app.applicationInfo.nativeLibraryDir, kind.binaryName)
        return PikafishAdapter(
            engine = PikafishEngine(
                binary = binary,
                // 佳佳没有 NNUE；传 null 会跳过 EvalFile 与权重校验。
                nnue = if (kind.needsNnue) NnueAssets.nnueFile(app) else null,
                threads = desired.threads,
                hashMb = desired.hashMb,
                tag = kind.key,
            ),
            label = kind.label,
        )
    }

    /**
     * 某个引擎在当前设备上是否可用。
     *
     * 佳佳只随包提供 arm64 版本（参考项目也没构建 x86_64），所以模拟器上
     * 文件存在但 ABI 不对，必须实际检查文件是否存在来判断。
     */
    fun isAvailable(context: Context, kind: EngineKind): Boolean =
        unavailableReason(context, kind) == null

    /**
     * 引擎不可用的**具体**原因；可用时返回 null。
     *
     * 之前只返回 Boolean，界面就把所有失败都归成「缺少 NNUE 权重」。
     * 但最常见的情况其实是**引擎二进制没打进 APK**（jniLibs 为空），
     * 权重下再多也没用 —— 用户照着提示重复下载，问题却一直不变。
     */
    fun unavailableReason(context: Context, kind: EngineKind): String? {
        if (kind.binaryName == null) {
            return if (com.xq.assist.engine.eleeye.EleeyeRunner.isAvailable) {
                null
            } else {
                "象眼内核未能加载（libeleeye_jni.so 缺失或 ABI 不匹配）"
            }
        }
        val bin = File(context.applicationInfo.nativeLibraryDir, kind.binaryName)
        if (!bin.isFile) {
            return "缺少「${kind.label}」引擎文件（${kind.binaryName}）" +
                "—— 打包时未放入 jniLibs，重新下载权重无法解决"
        }
        if (kind.needsNnue && !NnueAssets.isReady(context)) {
            val f = NnueAssets.nnueFile(context)
            return if (f.isFile) {
                "NNUE 权重文件不完整（${f.length()} 字节，应 >10MB）：${f.absolutePath}"
            } else {
                "缺少 NNUE 权重，请先点「下载」"
            }
        }
        return null
    }

    /** 后台预热：启动进程并加载权重，避免第一次点「分」等 1–3 秒。 */
    fun warmUp(context: Context, settings: AnalysisSettings = SettingsStore.load(context)) {
        if (!isAvailable(context, settings.engineKind)) return
        val target = get(context, settings)
        if (!target.isReady()) runCatching { target.warmUp() }
    }

    /**
     * 引擎异常退出后重建。
     *
     * 只在**确实需要**重建时才有意义：调用方应先确认当前实例已经不可用。
     * 无脑调用会和并发的 [get] 抢着建新实例，实测会短时间内堆出好几个进程。
     */
    fun restart(
        context: Context,
        settings: AnalysisSettings = SettingsStore.load(context),
    ): AnalysisEngine {
        val stale = synchronized(this) {
            val old = held
            held = null
            old
        }
        // 锁外关闭：close() 可能要等进程退出，不能持锁做。
        if (stale != null) runCatching { stale.engine.close() }
        return get(context, settings)
    }

    /**
     * 关闭并清空当前引擎。
     *
     * **不要在 UI 线程调用**：`PikafishEngine.close()` 内部会等引擎进程退出，
     * 主线程阻塞超过 5 秒就会触发 ANR（系统直接杀应用）。悬浮层切引擎已经
     * 改成在后台线程调这里。
     *
     * 先把引用摘掉再关，保证并发调用 `get()` 的线程不会拿到正在销毁的实例。
     */
    fun close() {
        val old = synchronized(this) {
            val e = held
            held = null
            e
        }
        runCatching { old?.engine?.close() }
    }
}
