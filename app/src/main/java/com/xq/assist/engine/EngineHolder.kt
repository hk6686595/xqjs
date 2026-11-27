package com.xq.assist.engine

import android.content.Context
import android.util.Log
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
     * 引擎实例与其配置。
     *
     * 两者放在**同一个不可变对象**里，用一个 @Volatile 字段发布。
     * 早期是两个独立的 @Volatile 字段，快速路径「先读 engine、再读 config」
     * 之间没有原子性：线程 A 可能读到旧的 engine、却读到新的 config，
     * 于是把已经被 close 掉的实例当成可用的返回出去，后续 analyse 会在
     * 那个实例上重新 start 一个不再被任何人持有的进程（进程泄漏）。
     */
    private data class Held(val engine: AnalysisEngine, val config: Config)

    @Volatile
    private var held: Held? = null

    /**
     * 最近一次预热失败的原因。
     *
     * 早期 `warmUp` 用 `runCatching` 把启动失败整个吞掉，于是对话框里
     * 永远拿不到真实原因，用户看到的只是「请先下载权重」这种误导文案。
     */
    @Volatile
    var lastWarmUpError: String? = null
        private set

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

        // 快速路径：一次读取，engine 与 config 必然是同一次发布的配对。
        held?.let { if (it.config == desired) return it.engine }

        synchronized(this) {
            held?.let { if (it.config == desired) return it.engine }
            held?.engine?.close()

            val created = create(context.applicationContext, desired)
            held = Held(created, desired)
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
    fun isAvailable(context: Context, kind: EngineKind): Boolean = when {
        kind.binaryName == null -> {
            // 象眼：看 JNI 库能否加载。
            com.xq.assist.engine.eleeye.EleeyeRunner.isAvailable
        }
        kind.needsNnue -> {
            val bin = File(context.applicationInfo.nativeLibraryDir, kind.binaryName)
            bin.isFile && NnueAssets.isReady(context)
        }
        else -> File(context.applicationInfo.nativeLibraryDir, kind.binaryName).isFile
    }

    /** 后台预热：启动进程并加载权重，避免第一次点「分」等 1–3 秒。 */
    fun warmUp(context: Context, settings: AnalysisSettings = SettingsStore.load(context)) {
        if (!isAvailable(context, settings.engineKind)) {
            lastWarmUpError = when {
                settings.engineKind.needsNnue -> "缺少 NNUE 权重"
                else -> "「${settings.engineKind.label}」在当前设备不可用"
            }
            return
        }
        val target = get(context, settings)
        if (target.isReady()) {
            lastWarmUpError = null
            return
        }
        // 不再静默吞掉：启动失败（缺二进制 / exec 失败 / 握手超时）必须能被
        // 界面拿到，否则用户只会看到「请先下载权重」这种与真实原因无关的提示。
        try {
            target.warmUp()
            lastWarmUpError = null
        } catch (t: Throwable) {
            val reason = t.message ?: t.javaClass.simpleName
            lastWarmUpError = reason
            Log.w("XqEngine", "warm-up failed: $reason", t)
        }
    }

    /** 引擎异常退出后重建。 */
    fun restart(
        context: Context,
        settings: AnalysisSettings = SettingsStore.load(context),
    ): AnalysisEngine {
        synchronized(this) {
            held?.engine?.close()
            held = null
        }
        return get(context, settings)
    }

    fun close() {
        synchronized(this) {
            held?.engine?.close()
            held = null
        }
    }
}
