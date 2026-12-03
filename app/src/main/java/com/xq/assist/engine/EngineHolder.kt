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

    @Volatile
    private var engine: AnalysisEngine? = null

    @Volatile
    private var config: Config? = null

    /** 当前生效的引擎；未创建时返回 null。 */
    val current: AnalysisEngine? get() = engine

    fun get(
        context: Context,
        settings: AnalysisSettings = SettingsStore.load(context),
    ): AnalysisEngine {
        val desired = Config(
            kind = settings.engineKind,
            threads = settings.effectiveThreads(),
            hashMb = settings.hashMb,
        )

        engine?.let { current ->
            if (config == desired) return current
        }

        synchronized(this) {
            val existing = engine
            if (existing != null && config == desired) return existing
            existing?.close()

            val created = create(context.applicationContext, desired)
            engine = created
            config = desired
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

    /** 引擎异常退出后重建。 */
    fun restart(
        context: Context,
        settings: AnalysisSettings = SettingsStore.load(context),
    ): AnalysisEngine {
        synchronized(this) {
            engine?.close()
            engine = null
            config = null
        }
        return get(context, settings)
    }

    fun close() {
        synchronized(this) {
            engine?.close()
            engine = null
            config = null
        }
    }
}
